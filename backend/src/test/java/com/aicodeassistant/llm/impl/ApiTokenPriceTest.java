package com.aicodeassistant.llm.impl;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ApiTokenPriceTest {
    @Test
    void theCatalogSharesPricesAcrossSubscriptionAndDirectRoutes() {
        for (String pair : List.of("deepseek-flash deepseek-v4.1-flash", "glm-5.4 bailian/glm-5.4",
                "qwen4-max dashscope/qwen4-max", "kimi-k3.1-pro-highspeed k3.1-pro-highspeed",
                "MiniMax-M4 minimax-plan/MiniMax-M4", "gpt-6.3-astra openai/gpt-6.3-astra")) {
            var ids = pair.split(" ");
            assertThat(ApiTokenPrice.lookup(ids[0], 100)).isNotNull().isEqualTo(ApiTokenPrice.lookup(ids[1], 100));
        }
        for (String id : List.of("anthropic/claude-fable-5.2", "anthropic/claude-opus-5.5",
                "anthropic/claude-sonnet-5.5", "anthropic/claude-haiku-5.5", "google/gemini-4-neon",
                "x-ai/grok-4.7", "meta/muse-wonder-1.0")) {
            assertThat(ApiTokenPrice.lookup(id, 100)).as(id).isNotNull();
        }
        assertThat(ApiTokenPrice.lookup("openrouter/anthropic/claude-fable-5.2", 100)).isNull();
    }

    @Test
    void tiersApplyToWholeRequestsInBeijingTime() {
        for (var entry : java.util.Map.of("gpt-6.3-astra", 272001, "anthropic/claude-haiku-5.5", 100001,
                "x-ai/grok-4.7", 200000).entrySet()) {
            int start = entry.getValue();
            assertThat(ApiTokenPrice.lookup(entry.getKey(), start - 1).minInput()).isZero();
            assertThat(ApiTokenPrice.lookup(entry.getKey(), start).minInput()).isEqualTo(start);
        }
        var monday = LocalDateTime.of(2026, 12, 14, 9, 0);
        assertThat(ApiTokenPrice.lookup("deepseek-flash", 100, monday).peakOnly()).isTrue();
        assertThat(ApiTokenPrice.lookup("deepseek-flash", 100, monday.withHour(12)).peakOnly()).isFalse();
        assertThat(ApiTokenPrice.lookup("deepseek-flash", 100, monday.minusDays(1)).peakOnly()).isFalse();
    }

    @Test
    void ordinaryReadsAndBothWriteDurationsAreDisjoint() {
        var rate = new ApiTokenPrice(List.of(), 0, false, 10, 1, 12, 20, 30);
        assertThat(rate.estimate(100, 5, 50, 30, 10)).isEqualTo((200 + 50 + 240 + 200 + 150) / 1_000_000d);
        assertThat(rate.estimate(100, 5, 80, 30, 0)).isNull();
        assertThat(rate.estimate(100, 5, 40, 30, 31)).isNull();
    }
}
