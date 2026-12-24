package com.zkry.trip.knowledge;

import java.util.List;

/**
 * 旅游非结构化知识检索抽象接口。
 *
 * <p>默认由 {@link HybridTravelKnowledgeRetriever} 基于 MySQL + 按城市分片的内存混合索引（BM25 + 向量 RRF）提供实现；
 * 未来数据规模扩展时可无痛切换至 pgvector / Redis Stack / Milvus。
 */
public interface TravelKnowledgeRetriever {

    /** RAG 检索特性开关是否启用。 */
    boolean isEnabled();

    /**
     * 按城市强隔离执行混合检索并应用相关性拒答阈值。
     */
    List<TravelKnowledgeHit> retrieve(TravelKnowledgeQuery query);

    /**
     * 将命中的知识片段格式化为受字符预算硬限制的紧凑文本（带 {@code [本地攻略参考]} 溯源标记）。
     */
    String formatForPrompt(List<TravelKnowledgeHit> hits, int maxTotalChars);

    /**
     * 刷新内存检索索引（用于新游记导入沉淀或向量回写后生效）。
     */
    void refreshIndex();
}
