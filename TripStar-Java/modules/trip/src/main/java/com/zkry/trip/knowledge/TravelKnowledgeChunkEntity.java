package com.zkry.trip.knowledge;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import java.math.BigDecimal;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 旅游非结构化知识库片段实体，对应 {@code t_travel_knowledge_chunk} 表。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_travel_knowledge_chunk")
public class TravelKnowledgeChunkEntity extends BaseEntity {

    /**
     * 业务唯一标识，如 {@code tkc-hz-001} 或用户攻略沉淀生成的唯一 ID。
     */
    private String chunkUid;

    /**
     * 所属城市（标准化简称，如 杭州 / 成都 / 北京 / 西安 / 苏州 / 深圳）。
     */
    private String city;

    /**
     * 知识主题：{@code timing_crowd} / {@code route_flow} / {@code food_pitfall} /
     * {@code weather_rain} / {@code crowd_elder_kid} / {@code night_show} / {@code booking_rule}。
     */
    private String topic;

    /**
     * 关联真实 POI 名称列表（JSON 数组字符串）。
     */
    private String relatedPoisJson;

    /**
     * 适用季节/天气：{@code all} / {@code spring} / {@code summer} / {@code autumn} / {@code winter} / {@code rainy}。
     */
    private String season;

    /**
     * 精炼玩法/错峰/动线/避坑正文（严禁捏造未核验价格或虚假 POI）。
     */
    private String content;

    /**
     * 可信度权重（如 0.85~0.95；用户攻略沉淀默认 0.72）。
     */
    private BigDecimal trustScore;

    /**
     * 来源类型：{@code curated_seed} / {@code user_guide_import}。
     */
    private String sourceType;

    /**
     * 已生成的向量模型名（如 {@code text-embedding-v3}）。
     */
    private String embeddingModel;

    /**
     * 预计算向量浮点数组 JSON。
     */
    private String embeddingJson;

    /**
     * {@code city + "|" + content} 的 SHA-256 摘要，用于幂等去重。
     */
    private String contentHash;

    /**
     * 状态：1 启用，0 停用。
     */
    private Integer status;
}
