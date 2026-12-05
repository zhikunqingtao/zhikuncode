package com.aicodeassistant.llm;

/**
 * MiniMax M Plan 订阅渠道的模型 ID 映射。
 * <p>
 * 订阅 Key 与按量计费 Key 相互独立，但上游模型 ID 相同（MiniMax-M4）；
 * 用 {@code minimax-plan/} 前缀区分路由，避免与按量渠道的模型 ID 冲突。
 * 订阅按套餐计费，不做按量折算，金额记 0。
 */
public final class MinimaxTokenPlanModels {
    public static final String M4 = "minimax-plan/MiniMax-M4";

    private static final ModelCapabilities M4_CAPABILITIES = new ModelCapabilities(
            M4, "MiniMax M4（订阅）", 65536, 1000000,
            true, true, true, 4, true, 0.0, 0.0, 3.5, false);

    private MinimaxTokenPlanModels() {}

    public static String localId(String model) {
        return "MiniMax-M4".equals(model) ? M4 : model;
    }

    public static String upstreamId(String model) {
        return M4.equals(model) ? "MiniMax-M4" : model;
    }

    public static ModelCapabilities capabilities(String model) {
        return M4.equals(model) ? M4_CAPABILITIES : null;
    }
}