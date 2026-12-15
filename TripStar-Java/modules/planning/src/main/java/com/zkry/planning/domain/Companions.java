package com.zkry.planning.domain;

/** 同行人信息：用于调整节奏与每日强度。 */
public record Companions(String type, Integer count) {

    public static Companions unknown() {
        return new Companions("", null);
    }

    public String safeType() {
        return type == null ? "" : type.trim();
    }

    public int safeCount() {
        return count == null || count < 1 ? 1 : count;
    }

    public boolean hasElderly() {
        return safeType().contains("老人") || safeType().contains("父母") || safeType().contains("长辈");
    }

    public boolean hasChild() {
        String value = safeType();
        return value.contains("亲子") || value.contains("娃") || value.contains("儿童") || value.contains("宝宝");
    }
}
