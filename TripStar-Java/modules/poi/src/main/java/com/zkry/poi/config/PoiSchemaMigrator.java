package com.zkry.poi.config;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 活水知识库表结构幂等迁移器。
 *
 * <p>兼容已有本地 MySQL 实例与测试 H2 库：启动时检查 {@code t_poi} 是否缺少活水语义/TTL/反馈列，
 * 仅对缺失列执行 {@code ALTER TABLE t_poi ADD COLUMN ...}，避免老库因未手工跑 DDL 而报错。
 */
@Component
@Order(10)
public class PoiSchemaMigrator implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PoiSchemaMigrator.class);

    private static final Map<String, String> REQUIRED_COLUMNS = new LinkedHashMap<>();

    static {
        REQUIRED_COLUMNS.put("sub_category", "VARCHAR(32) DEFAULT ''");
        REQUIRED_COLUMNS.put("vibe_tags", "VARCHAR(255) DEFAULT ''");
        REQUIRED_COLUMNS.put("audience_tags", "VARCHAR(255) DEFAULT ''");
        REQUIRED_COLUMNS.put("best_time_slots", "VARCHAR(64) DEFAULT ''");
        REQUIRED_COLUMNS.put("highlights", "VARCHAR(512) DEFAULT ''");
        REQUIRED_COLUMNS.put("avoid_tips", "VARCHAR(255) DEFAULT ''");
        REQUIRED_COLUMNS.put("popularity_score", "DECIMAL(5, 2) DEFAULT 50.00");
        REQUIRED_COLUMNS.put("feedback_accept", "INT DEFAULT 0");
        REQUIRED_COLUMNS.put("feedback_reject", "INT DEFAULT 0");
        REQUIRED_COLUMNS.put("source_type", "VARCHAR(32) DEFAULT 'seed'");
        REQUIRED_COLUMNS.put("verified_at", "DATETIME DEFAULT NULL");
        REQUIRED_COLUMNS.put("expire_at", "DATETIME DEFAULT NULL");
    }

    private final DataSource dataSource;

    @Autowired(required = false)
    public PoiSchemaMigrator(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (dataSource == null) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            Set<String> existing = readExistingColumns(meta, conn.getCatalog());
            if (existing.isEmpty()) {
                return;
            }
            int added = 0;
            try (Statement stmt = conn.createStatement()) {
                for (Map.Entry<String, String> entry : REQUIRED_COLUMNS.entrySet()) {
                    String col = entry.getKey();
                    if (!existing.contains(col)) {
                        String ddl = "ALTER TABLE t_poi ADD COLUMN " + col + " " + entry.getValue();
                        stmt.execute(ddl);
                        added++;
                        log.info("[PoiSchemaMigrator] 已为 t_poi 补齐活水知识列: {}", col);
                    }
                }
            }
            if (added > 0) {
                log.info("[PoiSchemaMigrator] t_poi 活水知识库表结构迁移完成，共补齐 {} 列", added);
            }
            relaxRefPriceNullableAndCleanUnverified(conn, meta);
        } catch (Exception ex) {
            log.warn("[PoiSchemaMigrator] 检查/补齐 t_poi 列时跳过 reason={}", ex.getMessage());
        }
    }

    /**
     * 允许 t_poi.ref_price 为 NULL（无准确价格时不展示虚假价格），
     * 并幂等清理历史自动拉取写入的未证实「系统估算价 / 50元」假价与对应假 SKU。
     */
    private void relaxRefPriceNullableAndCleanUnverified(Connection conn, DatabaseMetaData meta) {
        try (Statement stmt = conn.createStatement()) {
            String product = meta.getDatabaseProductName() == null ? "" : meta.getDatabaseProductName().toLowerCase(Locale.ROOT);
            if (product.contains("h2")) {
                stmt.execute("ALTER TABLE t_poi ALTER COLUMN ref_price SET NULL");
            } else {
                stmt.execute("ALTER TABLE t_poi MODIFY COLUMN ref_price DECIMAL(10, 2) DEFAULT NULL");
            }
        } catch (Exception ex) {
            log.debug("[PoiSchemaMigrator] 调整 ref_price 可空跳过 reason={}", ex.getMessage());
        }
        try (Statement stmt = conn.createStatement()) {
            int delTicket = stmt.executeUpdate(
                "DELETE FROM t_poi_sku WHERE sku_type = 'TICKET' AND price = 50.00 "
                    + "AND poi_id IN (SELECT id FROM t_poi WHERE description LIKE '%系统估算价%')");
            int delRoom = stmt.executeUpdate(
                "DELETE FROM t_poi_sku WHERE sku_type = 'ROOM' AND price IN (260.00, 420.00, 880.00) "
                    + "AND poi_id IN (SELECT id FROM t_poi WHERE description LIKE '%系统估算价%')");
            int cleanedDesc = stmt.executeUpdate(
                "UPDATE t_poi SET ref_price = NULL, description = REPLACE(description, '系统估算价', '高德实时数据') "
                    + "WHERE description LIKE '%系统估算价%'");
            int cleanedAuto = stmt.executeUpdate(
                "UPDATE t_poi SET ref_price = NULL "
                    + "WHERE category = 'ATTRACTION' AND ref_price = 50.00 "
                    + "AND source_type IN ('amap', 'web_search', 'user_import') "
                    + "AND id NOT IN (SELECT DISTINCT poi_id FROM t_poi_sku WHERE status = 1 AND deleted = 0)");
            if (delTicket + delRoom + cleanedDesc + cleanedAuto > 0) {
                log.info("[PoiSchemaMigrator] 已清理未证实自动估算假价：delTicketSku={} delRoomSku={} cleanedEst={} cleanedAuto50={}",
                    delTicket, delRoom, cleanedDesc, cleanedAuto);
            }
        } catch (Exception ex) {
            log.debug("[PoiSchemaMigrator] 清理历史未证实假价跳过 reason={}", ex.getMessage());
        }
    }

    private Set<String> readExistingColumns(DatabaseMetaData meta, String catalog) throws Exception {
        Set<String> cols = new HashSet<>();
        for (String tableName : new String[] {"t_poi", "T_POI"}) {
            try (ResultSet rs = meta.getColumns(catalog, null, tableName, null)) {
                while (rs.next()) {
                    String name = rs.getString("COLUMN_NAME");
                    if (name != null) {
                        cols.add(name.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (!cols.isEmpty()) {
                break;
            }
        }
        return cols;
    }
}
