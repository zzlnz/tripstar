package com.zkry.planning.planning;

import java.util.HashMap;
import java.util.Map;

/**
 * POI 名称的轻量语义向量相似度：字符二元组词频向量 + 余弦。
 *
 * <p>不依赖外部 embedding 服务，用于识别「越秀公园 / 越秀山公园」这类同义变体；
 * 是否合并仍由父子景区的类型族、距离与名称词缀共同决定。
 */
public final class PoiNameSimilarity {

    private PoiNameSimilarity() {
    }

    public static double cosine(String nameA, String nameB) {
        String left = PoiParentChildMerger.normalizeName(nameA);
        String right = PoiParentChildMerger.normalizeName(nameB);
        if (left.isEmpty() || right.isEmpty()) {
            return 0;
        }
        Map<String, Integer> a = vector(left);
        Map<String, Integer> b = vector(right);
        double dot = 0;
        for (Map.Entry<String, Integer> entry : a.entrySet()) {
            Integer other = b.get(entry.getKey());
            if (other != null) {
                dot += entry.getValue() * other;
            }
        }
        double normA = Math.sqrt(a.values().stream().mapToDouble(value -> value * value).sum());
        double normB = Math.sqrt(b.values().stream().mapToDouble(value -> value * value).sum());
        if (normA == 0 || normB == 0) {
            return 0;
        }
        return dot / (normA * normB);
    }

    private static Map<String, Integer> vector(String text) {
        Map<String, Integer> vector = new HashMap<>();
        if (text.length() < 2) {
            vector.put(text, 1);
            return vector;
        }
        for (int i = 0; i + 1 < text.length(); i++) {
            vector.merge(text.substring(i, i + 2), 1, Integer::sum);
        }
        return vector;
    }
}
