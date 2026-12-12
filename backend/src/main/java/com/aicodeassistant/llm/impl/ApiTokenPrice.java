package com.aicodeassistant.llm.impl;

import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** 原厂 API 单次请求估价，单位为元 / 百万 Token。仅用于消息展示。 */
record ApiTokenPrice(List<String> models, int minInput, boolean peakOnly,
                     double input, double read, double shortWrite, double longWrite, double output) {
    private static final List<ApiTokenPrice> PRICES = load();
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    static ApiTokenPrice lookup(String model, int tokens) {
        return lookup(model, tokens, LocalDateTime.now(BEIJING));
    }

    static ApiTokenPrice lookup(String model, int tokens, LocalDateTime beijing) {
        if (model == null) return null;
        int hour = beijing.getHour();
        boolean peak = beijing.getDayOfWeek().getValue() <= 5
                && ((hour >= 9 && hour < 12) || (hour >= 14 && hour < 18));
        ApiTokenPrice selected = null;
        for (ApiTokenPrice price : PRICES) {
            if (!price.models.contains(model) || tokens < price.minInput || (price.peakOnly && !peak)) continue;
            if (selected == null || price.peakOnly || price.minInput > selected.minInput) selected = price;
        }
        return selected;
    }

    Double estimate(int inputTokens, int outputTokens, int cached, int written, int longWritten) {
        long ordinary = (long) inputTokens - cached - written;
        if (ordinary < 0 || outputTokens < 0 || cached < 0 || longWritten < 0 || longWritten > written) return null;
        return (ordinary * input + cached * read + (written - longWritten) * shortWrite
                + longWritten * longWrite + outputTokens * output) / 1_000_000;
    }

    private static List<ApiTokenPrice> load() {
        var prices = new ArrayList<ApiTokenPrice>();
        try (var stream = ApiTokenPrice.class.getResourceAsStream("/model-prices.md")) {
            if (stream == null) throw new IOException("缺少 model-prices.md");
            var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            for (String line; (line = reader.readLine()) != null;) {
                line = line.strip();
                if (!line.startsWith("|")) continue;
                String[] fields = line.substring(1).split("\\s*\\|\\s*");
                String ids = fields[0].strip();
                if (ids.equals("模型 ID") || ids.startsWith("---")) continue;
                if (fields.length != 7 || ids.isEmpty()) throw new IllegalArgumentException(line);
                boolean peak = fields[1].equals("忙时");
                int min = peak ? 0 : Integer.parseInt(fields[1]);
                double input = price(fields[2]);
                prices.add(new ApiTokenPrice(List.of(ids.split("\\s*,\\s*")), min, peak, input, price(fields[3]),
                        fields[4].equals("-") ? input : price(fields[4]),
                        fields[5].equals("-") ? input : price(fields[5]), price(fields[6])));
            }
            return List.copyOf(prices);
        } catch (IOException | RuntimeException e) {
            LoggerFactory.getLogger(ApiTokenPrice.class).warn("无法读取 model-prices.md，暂停费用估算", e);
            return List.of();
        }
    }

    private static double price(String value) {
        double amount = Double.parseDouble(value);
        if (!Double.isFinite(amount) || amount < 0) throw new IllegalArgumentException(value);
        return amount;
    }
}
