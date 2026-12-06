package com.aicodeassistant.controller;

import com.aicodeassistant.mcp.McpCapabilityDefinition;
import com.aicodeassistant.mcp.McpCapabilityRegistryService;
import com.aicodeassistant.mcp.McpClientManager;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * toggleCapability 的 404 只允许表示"ID 不存在"。
 * 归一化同名冲突（MCP_SERVER_NAME_CONFLICT）必须继续上抛，由 GlobalExceptionHandler 映射为 400。
 */
class McpCapabilityControllerToggleTest {

    private static McpCapabilityDefinition definition(String id, String serverKey) {
        return new McpCapabilityDefinition(id, id, "tool", serverKey, null, null, null, null,
                null, null, null, null, null, null, null, 30_000, false, false);
    }

    @Test
    void unknownCapabilityIdReturns404() {
        McpCapabilityRegistryService registry = mock(McpCapabilityRegistryService.class);
        McpClientManager manager = mock(McpClientManager.class);
        // toggleEnabled 自身判定 ID 不存在（含查询后被并发删除的情况），控制器据此返回 404
        when(registry.toggleEnabled("missing", true))
                .thenThrow(new IllegalArgumentException("MCP capability not found: missing"));
        McpCapabilityController controller = new McpCapabilityController(registry, manager);

        ResponseEntity<Map<String, Object>> response = controller.toggleCapability("missing", true);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        verify(manager, never()).enableFromRegistry(any());
    }

    @Test
    void nameConflictWhileEnablingSurfacesInsteadOfBeingReportedAs404() {
        McpCapabilityRegistryService registry = mock(McpCapabilityRegistryService.class);
        McpClientManager manager = mock(McpClientManager.class);
        McpCapabilityDefinition def = definition("zhipu-websearch", "zhipu");
        when(registry.toggleEnabled("zhipu-websearch", true)).thenReturn(def);
        when(registry.isServiceEnabled("zhipu")).thenReturn(true);
        when(manager.enableFromRegistry(def)).thenThrow(new IllegalArgumentException(
                "MCP_SERVER_NAME_CONFLICT: 'zhipu.websearch' conflicts with connected server 'zhipu_websearch'"));
        McpCapabilityController controller = new McpCapabilityController(registry, manager);

        assertThatThrownBy(() -> controller.toggleCapability("zhipu-websearch", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("MCP_SERVER_NAME_CONFLICT");
    }
}
