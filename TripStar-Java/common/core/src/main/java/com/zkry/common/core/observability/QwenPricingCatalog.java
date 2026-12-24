package com.zkry.common.core.observability;

import java.util.Locale;

/**
 * 千问（Qwen）系列模型单价目录与费用折算工具（单位：人民币元 / 千 Token，即 CNY / 1K tokens）。
 *
 * <p>严格依据 SPEC §2.4 千问单价折算表进行前缀匹配与兜底折算。
 */
public final class QwenPricingCatalog {

    private static final ModelPricing QWEN_MAX_PRICING = new ModelPricing(0.0024, 0.0096);
    private static final ModelPricing QWEN_PLUS_PRICING = new ModelPricing(0.0008, 0.0020);
    private static final ModelPricing QWEN_FLASH_PRICING = new ModelPricing(0.00015, 0.0015);
    private static final ModelPricing QWEN_VL_MAX_PRICING = new ModelPricing(0.0030, 0.0090);
    private static final ModelPricing EMBEDDING_PRICING = new ModelPricing(0.0005, 0.0);
    private static final ModelPricing FALLBACK_PRICING = new ModelPricing(0.0010, 0.0040);

    private QwenPricingCatalog() {
    }

    public record ModelPricing(double inputCnyPer1K, double outputCnyPer1K) {
    }

    /**
     * 按模型名称前缀（小写匹配）解析输入/输出单价（CNY / 1K tokens）。
     */
    public static ModelPricing resolvePricing(String model) {
        if (model == null || model.isBlank()) {
            return FALLBACK_PRICING;
        }
        String normalized = model.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("qwen-vl-max")) {
            return QWEN_VL_MAX_PRICING;
        }
        if (normalized.startsWith("qwen4-max") || normalized.startsWith("qwen-max")) {
            return QWEN_MAX_PRICING;
        }
        if (normalized.startsWith("qwen-plus")) {
            return QWEN_PLUS_PRICING;
        }
        if (normalized.startsWith("qwen3.8-flash")
            || normalized.startsWith("qwen-flash")
            || normalized.startsWith("qwen-turbo")) {
            return QWEN_FLASH_PRICING;
        }
        if (normalized.startsWith("text-embedding-v3") || normalized.startsWith("text-embedding-v4")) {
            return EMBEDDING_PRICING;
        }
        return FALLBACK_PRICING;
    }

    /**
     * 依据千问单价估算本次调用人民币费用（CNY）。负数 Token 按 0 处理。
     */
    public static double estimateCostCny(String model, long promptTokens, long completionTokens) {
        ModelPricing pricing = resolvePricing(model);
        long safePrompt = Math.max(0L, promptTokens);
        long safeCompletion = Math.max(0L, completionTokens);
        return (safePrompt * pricing.inputCnyPer1K() + safeCompletion * pricing.outputCnyPer1K()) / 1000.0;
    }
}
