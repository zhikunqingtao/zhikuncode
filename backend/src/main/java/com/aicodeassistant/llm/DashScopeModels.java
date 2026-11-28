package com.aicodeassistant.llm;

/**
 * Provider-qualified IDs keep the pay-as-you-go DashScope models separate from the
 * Bailian Token Plan channel, which registers the same upstream model IDs.
 */
public final class DashScopeModels {
    public static final String QWEN4_MAX = "dashscope/qwen4-max";
    // 能力与目录价格沿用 Qwen 3.8 Max 0902 的应用预算（65536 输出 / 1M 上下文 / 4 张图片），
    // 待官方 Qwen 4 Max 按量价目核对后再调整。
    private static final ModelCapabilities QWEN4_MAX_CAPABILITIES = new ModelCapabilities(
            QWEN4_MAX, "Qwen 4 Max（DashScope）", 65536, 1000000,
            true, true, true, 4, true, 0.009, 0.054, 3.5);

    private DashScopeModels() {}

    public static String localId(String model) {
        return "qwen4-max".equals(model) ? QWEN4_MAX : model;
    }

    public static String upstreamId(String model) {
        return QWEN4_MAX.equals(model) ? "qwen4-max" : model;
    }

    public static ModelCapabilities capabilities(String model) {
        return QWEN4_MAX.equals(model) ? QWEN4_MAX_CAPABILITIES : null;
    }
}
