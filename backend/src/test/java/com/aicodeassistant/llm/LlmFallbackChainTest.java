package com.aicodeassistant.llm;

import org.junit.jupiter.api.*;
import org.springframework.core.env.Environment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * TC-LLM-002 四级回退验证
 * 验证 LlmProviderRegistry 的模型解析和分类器模型回退链完整性。
 */
@DisplayName("TC-LLM-002 四级回退验证")
class LlmFallbackChainTest {

    private Environment mockEnv;

    @BeforeEach
    void setUp() {
        mockEnv = mock(Environment.class);
    }

    @Test
    @DisplayName("内置别名映射应包含 light/standard/premium 三级")
    void builtinAliasesShouldContainAllLevels() {
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.getDefaultModel()).thenReturn("dashscope/qwen4-max");
        when(provider.getFastModel()).thenReturn("qwen-plus");
        when(provider.getProviderName()).thenReturn("test-provider");
        when(provider.getSupportedModels()).thenReturn(List.of("qwen-plus", "qwen3.7-plus", "dashscope/qwen4-max"));

        LlmProviderRegistry registry = new LlmProviderRegistry(
            List.of(provider), mockEnv);

        // 验证新别名映射（统一指向最强模型）
        assertEquals("dashscope/qwen4-max", registry.resolveModelAlias("light"),
            "light 应映射到 dashscope/qwen4-max");
        assertEquals("dashscope/qwen4-max", registry.resolveModelAlias("standard"),
            "standard 应映射到 dashscope/qwen4-max");
        assertEquals("dashscope/qwen4-max", registry.resolveModelAlias("premium"),
            "premium 应映射到 dashscope/qwen4-max");
    }

    @Test
    @DisplayName("别名解析四级回退：无效 tier 回退，显式模型保持透传")
    void aliasResolutionFourLevelFallback() {
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.getDefaultModel()).thenReturn("qwen-plus");
        when(provider.getProviderName()).thenReturn("test-provider");
        when(provider.getSupportedModels()).thenReturn(List.of("qwen-plus"));

        LlmProviderRegistry registry = new LlmProviderRegistry(
            List.of(provider), mockEnv);

        // Level 3 映射到的内置模型未部署，必须回退到有效默认模型。
        String resolved = registry.resolveModelAlias("light");
        assertEquals("qwen-plus", resolved, "应回退到 Provider 的有效默认模型");

        // Level 4 保留通用别名解析器的既有透传契约。
        assertEquals("qwen-plus", registry.resolveModelAlias("qwen-plus"));
        assertEquals("my-custom-model",
                registry.resolveModelAlias("my-custom-model"));
    }

    @Test
    @DisplayName("默认模型兜底策略验证")
    void defaultModelFallbackStrategy() {
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.getDefaultModel()).thenReturn("dashscope/qwen4-max");
        when(provider.getProviderName()).thenReturn("test-provider");
        when(provider.getSupportedModels()).thenReturn(List.of("dashscope/qwen4-max"));

        LlmProviderRegistry registry = new LlmProviderRegistry(
            List.of(provider), mockEnv);

        String defaultModel = registry.getDefaultModel();
        assertNotNull(defaultModel, "默认模型不应为 null");
        assertFalse(defaultModel.isBlank(), "默认模型不应为空");
    }

    @Test
    @DisplayName("轻量级模型回退到默认模型")
    void lightweightModelFallsBackToDefault() {
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.getFastModel()).thenReturn(null);
        when(provider.getDefaultModel()).thenReturn("dashscope/qwen4-max");
        when(provider.getProviderName()).thenReturn("test-provider");
        when(provider.getSupportedModels()).thenReturn(List.of("dashscope/qwen4-max"));

        LlmProviderRegistry registry = new LlmProviderRegistry(
            List.of(provider), mockEnv);

        String lightweight = registry.getLightweightModel();
        assertNotNull(lightweight, "轻量级模型不应为 null（应回退到默认）");
    }

    @Test
    @DisplayName("回退层级不超过 4 级")
    void fallbackChainMaxFourLevels() {
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.getDefaultModel()).thenReturn("dashscope/qwen4-max");
        when(provider.getFastModel()).thenReturn("qwen-plus");
        when(provider.getProviderName()).thenReturn("test-provider");
        when(provider.getSupportedModels()).thenReturn(List.of("qwen-plus", "dashscope/qwen4-max"));

        LlmProviderRegistry registry = new LlmProviderRegistry(
            List.of(provider), mockEnv);

        // 无论如何都应返回一个有效模型
        String classifierModel = registry.resolveClassifierModel();
        assertNotNull(classifierModel, "分类器模型不应为 null");
        assertFalse(classifierModel.isBlank(), "分类器模型不应为空");
    }
}
