package com.zkry.trip.knowledge;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 旅游非结构化知识片段 Mapper（{@code t_travel_knowledge_chunk}）。
 */
@Mapper
public interface TravelKnowledgeChunkMapper extends BaseMapper<TravelKnowledgeChunkEntity> {

    @Select("SELECT chunk_uid FROM t_travel_knowledge_chunk WHERE deleted = 0")
    List<String> selectAllChunkUidList();

    default Set<String> selectAllChunkUids() {
        List<String> list = selectAllChunkUidList();
        if (list == null || list.isEmpty()) {
            return Collections.emptySet();
        }
        return new LinkedHashSet<>(list);
    }

    default List<TravelKnowledgeChunkEntity> selectAllActive() {
        return selectList(Wrappers.<TravelKnowledgeChunkEntity>lambdaQuery()
            .eq(TravelKnowledgeChunkEntity::getStatus, 1)
            .orderByAsc(TravelKnowledgeChunkEntity::getId));
    }

    default List<TravelKnowledgeChunkEntity> selectActiveByCity(String city) {
        if (city == null || city.isBlank()) {
            return List.of();
        }
        return selectList(Wrappers.<TravelKnowledgeChunkEntity>lambdaQuery()
            .eq(TravelKnowledgeChunkEntity::getCity, city.trim())
            .eq(TravelKnowledgeChunkEntity::getStatus, 1)
            .orderByDesc(TravelKnowledgeChunkEntity::getTrustScore)
            .orderByAsc(TravelKnowledgeChunkEntity::getId));
    }

    default TravelKnowledgeChunkEntity selectByChunkUid(String chunkUid) {
        if (chunkUid == null || chunkUid.isBlank()) {
            return null;
        }
        return selectOne(Wrappers.<TravelKnowledgeChunkEntity>lambdaQuery()
            .eq(TravelKnowledgeChunkEntity::getChunkUid, chunkUid.trim())
            .last("LIMIT 1"));
    }

    default TravelKnowledgeChunkEntity selectByCityAndContentHash(String city, String contentHash) {
        if (city == null || city.isBlank() || contentHash == null || contentHash.isBlank()) {
            return null;
        }
        return selectOne(Wrappers.<TravelKnowledgeChunkEntity>lambdaQuery()
            .eq(TravelKnowledgeChunkEntity::getCity, city.trim())
            .eq(TravelKnowledgeChunkEntity::getContentHash, contentHash.trim())
            .last("LIMIT 1"));
    }

    @Select("""
        SELECT * FROM t_travel_knowledge_chunk
        WHERE deleted = 0 AND status = 1 AND (embedding_json IS NULL OR embedding_json = '')
        ORDER BY id ASC
        LIMIT #{limit}
        """)
    List<TravelKnowledgeChunkEntity> selectMissingEmbedding(@Param("limit") int limit);
}
