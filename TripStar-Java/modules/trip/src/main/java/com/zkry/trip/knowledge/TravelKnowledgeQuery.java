package com.zkry.trip.knowledge;

import java.util.List;
import java.util.Set;

/**
 * 旅游非结构化玩法知识检索请求。
 *
 * <p>城市字段 {@code city} 作为硬隔离过滤键，严格防止跨城知识串味。
 */
public record TravelKnowledgeQuery(
    String city,
    String queryText,
    List<String> poiNames,
    Set<String> preferredTopics,
    String season,
    int topK,
    int maxTotalChars,
    double minScoreThreshold
) {

    public static final int DEFAULT_TOP_K = 4;
    public static final int DEFAULT_MAX_CHARS = 360;
    /** 默认相关性拒答硬阈值（低于此值直接返回空列表，防止给 Prompt 注入无关噪音）。 */
    public static final double DEFAULT_MIN_SCORE_THRESHOLD = 0.32;

    public TravelKnowledgeQuery {
        city = TravelKnowledgeSeeder.normalizeCityName(city);
        queryText = queryText == null ? "" : queryText.trim();
        poiNames = poiNames == null ? List.of() : List.copyOf(poiNames);
        preferredTopics = preferredTopics == null ? Set.of() : Set.copyOf(preferredTopics);
        season = season == null ? "" : season.trim().toLowerCase();
        topK = topK <= 0 ? DEFAULT_TOP_K : Math.min(topK, 12);
        maxTotalChars = maxTotalChars <= 0 ? DEFAULT_MAX_CHARS : maxTotalChars;
        minScoreThreshold = minScoreThreshold < 0 ? DEFAULT_MIN_SCORE_THRESHOLD : minScoreThreshold;
    }

    public static TravelKnowledgeQuery forPlanning(
        String city,
        String queryText,
        List<String> poiNames,
        Set<String> preferredTopics,
        String season
    ) {
        return new TravelKnowledgeQuery(
            city, queryText, poiNames, preferredTopics, season,
            4, 360, DEFAULT_MIN_SCORE_THRESHOLD
        );
    }

    public static TravelKnowledgeQuery forReview(
        String city,
        String queryText,
        List<String> poiNames,
        Set<String> preferredTopics,
        String season
    ) {
        return new TravelKnowledgeQuery(
            city, queryText, poiNames, preferredTopics, season,
            5, 420, DEFAULT_MIN_SCORE_THRESHOLD
        );
    }

    public static TravelKnowledgeQuery forTool(String city, String queryText) {
        return new TravelKnowledgeQuery(
            city, queryText, List.of(), Set.of(), "",
            4, 480, DEFAULT_MIN_SCORE_THRESHOLD
        );
    }
}
