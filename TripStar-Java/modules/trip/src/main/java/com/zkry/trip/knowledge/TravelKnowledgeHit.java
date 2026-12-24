package com.zkry.trip.knowledge;

import java.util.List;

/**
 * 旅游非结构化玩法知识单条命中结果。
 */
public record TravelKnowledgeHit(
    String chunkUid,
    String city,
    String topic,
    List<String> relatedPois,
    String season,
    String content,
    String sourceType,
    double trustScore,
    double finalScore,
    double bm25Score,
    double vectorScore,
    double entityBoost
) {

    public TravelKnowledgeHit {
        chunkUid = chunkUid == null ? "" : chunkUid;
        city = city == null ? "" : city;
        topic = topic == null ? "" : topic;
        relatedPois = relatedPois == null ? List.of() : List.copyOf(relatedPois);
        season = season == null ? "all" : season;
        content = content == null ? "" : content;
        sourceType = sourceType == null ? "curated_seed" : sourceType;
    }

    /** 中文主题标签，用于 Prompt 紧凑呈现与前端来源溯源。 */
    public String topicLabel() {
        return switch (topic) {
            case "timing_crowd" -> "错峰时段";
            case "route_flow" -> "顺路动线";
            case "food_pitfall" -> "美食避坑";
            case "weather_rain" -> "雨天备选";
            case "crowd_elder_kid" -> "亲子长辈";
            case "night_show" -> "夜游灯光";
            case "booking_rule" -> "预约闭馆";
            default -> "本地贴士";
        };
    }

    /** 面向 Prompt 与审核风险备注的带溯源标签摘要行。 */
    public String toCitedLine(int maxChars) {
        String prefix = "[本地攻略参考·" + topicLabel() + "] ";
        String body = content.trim();
        int bodyLimit = Math.max(24, maxChars - prefix.length());
        if (body.length() > bodyLimit) {
            body = body.substring(0, bodyLimit - 1) + "…";
        }
        return prefix + body;
    }
}
