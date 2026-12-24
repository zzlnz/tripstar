package com.zkry.trip.knowledge;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 旅游非结构化知识库表结构幂等迁移器（{@code t_travel_knowledge_chunk}）。
 *
 * <p>兼容已有本地 MySQL 8.4 实例与 H2 测试库：启动时检查表是否存在，不存在时执行对应兼容 DDL；
 * 若当前环境未配置 DataSource 或数据库连接不可用，则仅打印 warn 日志并优雅降级，不阻断启动。
 */
@Component
@Order(15)
public class KnowledgeSchemaMigrator implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSchemaMigrator.class);

    private static final String TABLE_NAME = "t_travel_knowledge_chunk";

    private static final String MYSQL_CREATE_TABLE_DDL = """
        CREATE TABLE IF NOT EXISTS t_travel_knowledge_chunk (
            id BIGINT NOT NULL PRIMARY KEY,
            chunk_uid VARCHAR(64) NOT NULL,
            city VARCHAR(64) NOT NULL,
            topic VARCHAR(32) NOT NULL,
            related_pois_json VARCHAR(512) NOT NULL DEFAULT '[]',
            season VARCHAR(32) NOT NULL DEFAULT 'all',
            content TEXT NOT NULL,
            trust_score DECIMAL(4, 2) NOT NULL DEFAULT 0.85,
            source_type VARCHAR(32) NOT NULL DEFAULT 'curated_seed',
            embedding_model VARCHAR(64) DEFAULT '',
            embedding_json LONGTEXT DEFAULT NULL,
            content_hash VARCHAR(64) NOT NULL DEFAULT '',
            status TINYINT NOT NULL DEFAULT 1,
            create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
            update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
            deleted TINYINT NOT NULL DEFAULT 0,
            UNIQUE KEY uk_tkc_uid (chunk_uid),
            KEY idx_tkc_city_status (city, status, deleted),
            KEY idx_tkc_topic (city, topic)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
        """;

    private static final String H2_CREATE_TABLE_DDL = """
        CREATE TABLE IF NOT EXISTS t_travel_knowledge_chunk (
            id BIGINT NOT NULL PRIMARY KEY,
            chunk_uid VARCHAR(64) NOT NULL,
            city VARCHAR(64) NOT NULL,
            topic VARCHAR(32) NOT NULL,
            related_pois_json VARCHAR(512) NOT NULL DEFAULT '[]',
            season VARCHAR(32) NOT NULL DEFAULT 'all',
            content TEXT NOT NULL,
            trust_score DECIMAL(4, 2) NOT NULL DEFAULT 0.85,
            source_type VARCHAR(32) NOT NULL DEFAULT 'curated_seed',
            embedding_model VARCHAR(64) DEFAULT '',
            embedding_json LONGTEXT DEFAULT NULL,
            content_hash VARCHAR(64) NOT NULL DEFAULT '',
            status TINYINT NOT NULL DEFAULT 1,
            create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
            update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
            deleted TINYINT NOT NULL DEFAULT 0,
            CONSTRAINT uk_tkc_uid UNIQUE (chunk_uid)
        )
        """;

    private static final String H2_INDEX_CITY_STATUS =
        "CREATE INDEX IF NOT EXISTS idx_tkc_city_status ON t_travel_knowledge_chunk (city, status, deleted)";

    private static final String H2_INDEX_TOPIC =
        "CREATE INDEX IF NOT EXISTS idx_tkc_topic ON t_travel_knowledge_chunk (city, topic)";

    private final DataSource dataSource;

    @Autowired(required = false)
    public KnowledgeSchemaMigrator(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureSchema();
    }

    /**
     * 幂等确保 {@code t_travel_knowledge_chunk} 表结构就绪。
     *
     * @return true 表示表已存在或建表成功；false 表示无数据源或连接跳过
     */
    public boolean ensureSchema() {
        if (dataSource == null) {
            return false;
        }
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            if (tableExists(meta, conn.getCatalog())) {
                return true;
            }
            String product = meta.getDatabaseProductName() == null
                ? ""
                : meta.getDatabaseProductName().toLowerCase(Locale.ROOT);
            try (Statement stmt = conn.createStatement()) {
                if (product.contains("h2")) {
                    stmt.execute(H2_CREATE_TABLE_DDL);
                    stmt.execute(H2_INDEX_CITY_STATUS);
                    stmt.execute(H2_INDEX_TOPIC);
                    log.info("[KnowledgeSchemaMigrator] 已在 H2 创建知识表 {}", TABLE_NAME);
                } else {
                    stmt.execute(MYSQL_CREATE_TABLE_DDL);
                    log.info("[KnowledgeSchemaMigrator] 已在 MySQL 创建知识表 {}", TABLE_NAME);
                }
            }
            return true;
        } catch (Exception ex) {
            log.warn("[KnowledgeSchemaMigrator] 检查/创建 {} 跳过 reason={}", TABLE_NAME, ex.getMessage());
            return false;
        }
    }

    private boolean tableExists(DatabaseMetaData meta, String catalog) throws Exception {
        for (String name : new String[] {TABLE_NAME, TABLE_NAME.toUpperCase(Locale.ROOT)}) {
            try (ResultSet rs = meta.getTables(catalog, null, name, new String[] {"TABLE"})) {
                if (rs.next()) {
                    return true;
                }
            }
        }
        return false;
    }
}
