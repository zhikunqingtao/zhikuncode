package com.aicodeassistant.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 单次请求保留缓存命中是否已上报和当时的人民币估价。汇总费用按助手消息计算。
 */
public record Usage(
        int inputTokens,
        int outputTokens,
        int cacheReadInputTokens,
        int cacheCreationInputTokens,
        @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean cacheReadReported,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double estimatedCostCny
) {
    public Usage(int inputTokens, int outputTokens, int cacheReadInputTokens, int cacheCreationInputTokens) {
        this(inputTokens, outputTokens, cacheReadInputTokens, cacheCreationInputTokens, false, null);
    }

    public Usage {
        cacheReadReported |= cacheReadInputTokens > 0;
        if (estimatedCostCny != null && (!Double.isFinite(estimatedCostCny) || estimatedCostCny < 0)) {
            estimatedCostCny = null;
        }
    }

    public int totalTokens() {
        return inputTokens + outputTokens;
    }

    public static Usage zero() {
        return new Usage(0, 0, 0, 0);
    }

    public Usage add(Usage other) {
        return new Usage(
                inputTokens + other.inputTokens,
                outputTokens + other.outputTokens,
                cacheReadInputTokens + other.cacheReadInputTokens,
                cacheCreationInputTokens + other.cacheCreationInputTokens
        );
    }
}
