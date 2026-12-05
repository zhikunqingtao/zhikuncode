package com.aicodeassistant.llm;

import com.aicodeassistant.controller.ModelController;
import com.aicodeassistant.llm.impl.OpenAiCompatibleProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MiniMax M4 两个渠道的路由与请求协议回归：
 * 按量渠道（minimax / MiniMax-M4）与订阅渠道（minimax-token-plan / minimax-plan/MiniMax-M4）
 * 密钥、端点、模型 ID 分开；两者请求都固定最高推理档并使用上游 ID MiniMax-M4。
 */
class MinimaxTokenPlanIntegrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LlmHttpProperties HTTP = new LlmHttpProperties(
            new LlmHttpProperties.PoolProperties(2, 1), 5, 5, false);
    private static final String SUBSCRIPTION_ID = "minimax-plan/MiniMax-M4";
    private static final String PAYG_ID = "MiniMax-M4";

    @Test
    void actualConfigurationKeepsSubscriptionAndPaygRoutesIndependent() throws Exception {
        var configs = config("subscription-key");
        var subscription = configs.providers().get("minimax-token-plan");
        var payg = configs.providers().get("minimax");
        assertThat(subscription.baseUrl()).isEqualTo("https://api.minimax.cn/v1");
        assertThat(subscription.defaultModel()).isEqualTo(SUBSCRIPTION_ID);
        assertThat(subscription.models()).containsExactly(SUBSCRIPTION_ID);
        assertThat(payg.baseUrl()).isEqualTo("https://api.minimax.chat/v1");
        assertThat(payg.defaultModel()).isEqualTo(PAYG_ID);
        assertThat(payg.models()).containsExactly(PAYG_ID);
        assertThat(payg.apiKey()).isEqualTo("payg-key");

        var providers = providers(configs);
        assertThat(providers).hasSize(2);
        var reversed = new ArrayList<>(providers.reversed());
        for (var order : List.of(providers, reversed)) {
            var routes = new LlmProviderRegistry(order, new MockEnvironment());
            assertThat(routes.getProvider(PAYG_ID).getProviderName()).isEqualTo("minimax");
            assertThat(routes.getProvider(SUBSCRIPTION_ID).getProviderName()).isEqualTo("minimax-token-plan");
            assertThat(routes.getProvider(PAYG_ID).supportsThinking(PAYG_ID)).isTrue();
            assertThat(routes.getProvider(SUBSCRIPTION_ID).supportsThinking(SUBSCRIPTION_ID)).isTrue();

            var models = new ModelRegistry(routes);
            assertThat(models.getCapabilities(PAYG_ID).displayName()).isEqualTo("MiniMax M4");
            assertThat(models.getCapabilities(PAYG_ID).costPer1kInput()).isEqualTo(0.0007);
            assertThat(models.getCapabilities(PAYG_ID).costPer1kOutput()).isEqualTo(0.0028);

            var response = new ModelController(routes, models).listModels(null).getBody();
            assertThat(response).isNotNull();
            assertThat(response.models()).filteredOn(m -> SUBSCRIPTION_ID.equals(m.id())).singleElement().satisfies(m -> {
                assertThat(m.displayName()).isEqualTo("MiniMax M4（订阅）");
                assertThat(m.contextWindow()).isEqualTo(1_000_000);
                assertThat(m.maxOutputTokens()).isEqualTo(65_536);
                assertThat(m.supportsThinking()).isTrue();
                assertThat(m.supportsStreaming()).isTrue();
                assertThat(m.supportsToolUse()).isTrue();
                assertThat(m.supportsImages()).isTrue();
                assertThat(m.maxImages()).isEqualTo(4);
                assertThat(m.costPer1kInput()).isZero();
                assertThat(m.costPer1kOutput()).isZero();
            });
        }
    }

    @Test
    void missingSubscriptionKeyDoesNotExposeSubscriptionModel() throws Exception {
        var routes = new LlmProviderRegistry(providers(config("")), new MockEnvironment());
        assertThat(routes.listAvailableModels()).contains(PAYG_ID).doesNotContain(SUBSCRIPTION_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"minimax", "minimax-token-plan"})
    void streamingAlwaysUsesMaxEffortAndUpstreamModelId(String providerName) throws Exception {
        String localId = "minimax-token-plan".equals(providerName) ? SUBSCRIPTION_ID : PAYG_ID;
        try (var server = new MockWebServer()) {
            server.start();
            var messages = List.<Map<String, Object>>of(
                    Map.of("role", "user", "content", "Reply OK"),
                    Map.of("role", "assistant", "content", List.of(
                            Map.of("type", "thinking", "thinking", "The user wants a short reply."),
                            Map.of("type", "text", "text", "OK"))),
                    Map.of("role", "user", "content", "Again"));
            for (ThinkingConfig mode : new ThinkingConfig[]{null, new ThinkingConfig.Disabled(),
                    new ThinkingConfig.Adaptive(), new ThinkingConfig.Enabled(2000)}) {
                server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                        "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Thinking.\"}}]}\n\n"
                                + "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\n"
                                + "data: [DONE]\n\n"));
                var capture = new Capture();
                provider(server, providerName, localId).streamChat(localId, messages, "", List.of(), 65536, mode,
                        LlmCallContext.unscoped(), capture);
                assertThat(capture.error).isNull();
                assertThat(capture.complete).isTrue();
                assertThat(capture.events).contains(new LlmStreamEvent.TextDelta("OK"),
                        new LlmStreamEvent.ThinkingDelta("Thinking."));
                var request = server.takeRequest(2, TimeUnit.SECONDS);
                assertThat(request).isNotNull();
                assertThat(request.getPath()).isEqualTo("/v1/chat/completions");
                JsonNode body = MAPPER.readTree(request.getBody().readUtf8());
                assertMaxRequest(body);
                assertThat(body.path("stream").asBoolean()).isTrue();
                assertThat(body.path("messages").get(1).path("reasoning_content").asText())
                        .isEqualTo("The user wants a short reply.");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"minimax", "minimax-token-plan"})
    void synchronousRequestsAlsoUseMaxEffortAndUpstreamModelId(String providerName) throws Exception {
        String localId = "minimax-token-plan".equals(providerName) ? SUBSCRIPTION_ID : PAYG_ID;
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}"));
            String reply = provider(server, providerName, localId)
                    .chatSync(localId, "Coding test", "Reply OK", 65536, null, 5000);
            assertThat(reply).isEqualTo("OK");
            var request = server.takeRequest(2, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            JsonNode body = MAPPER.readTree(request.getBody().readUtf8());
            assertMaxRequest(body);
            assertThat(body.path("stream").asBoolean()).isFalse();
        }
    }

    private static void assertMaxRequest(JsonNode body) {
        assertThat(body.path("model").asText()).isEqualTo(PAYG_ID);
        assertThat(body.path("reasoning_effort").asText()).isEqualTo("max");
        // M4 思考不可关闭：不下发 Anthropic 协议的 thinking 对象
        assertThat(body.has("thinking")).isFalse();
        assertThat(body.path("max_tokens").asInt()).isEqualTo(65536);
        assertThat(body.has("max_completion_tokens")).isFalse();
    }

    private LlmProvidersProperties config(String subscriptionKey) throws Exception {
        var env = new MockEnvironment()
                .withProperty("LLM_PROVIDER_MINIMAX_TOKEN_PLAN_API_KEY", subscriptionKey)
                .withProperty("LLM_PROVIDER_MINIMAX_API_KEY", "payg-key");
        for (var source : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env).bind("llm", Bindable.of(LlmProvidersProperties.class)).get();
    }

    private List<LlmProvider> providers(LlmProvidersProperties configs) {
        return new MultiProviderConfiguration().openAiCompatibleProviders(configs, HTTP,
                MAPPER, "", "https://api.openai.com/v1", "unused", List.of(), null);
    }

    private OpenAiCompatibleProvider provider(MockWebServer server, String name, String model) {
        return new OpenAiCompatibleProvider(name, MAPPER, HTTP, new ApiKeyRotationManager("test-key"),
                "test-key", server.url("/v1").toString(), model, List.of(model));
    }

    private static class Capture implements StreamChatCallback {
        final List<LlmStreamEvent> events = new ArrayList<>();
        boolean complete;
        Throwable error;
        public void onEvent(LlmStreamEvent event) { events.add(event); }
        public void onComplete() { complete = true; }
        public void onError(Throwable error) { this.error = error; }
    }
}
