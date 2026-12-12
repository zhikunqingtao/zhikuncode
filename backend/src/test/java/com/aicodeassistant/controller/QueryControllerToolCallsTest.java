package com.aicodeassistant.controller;

import com.aicodeassistant.model.ContentBlock.ToolResultBlock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QueryControllerToolCallsTest {
    @Test
    void parallelResultsMatchCallIdsAndKeepStartOrder() {
        var handler = new QueryController.ResultCollectingHandler();
        handler.onToolUseStart("a", "Read");
        handler.onToolUseStart("b", "Read");
        handler.onToolUseStart("c", "Grep");
        handler.onToolResult("b", new ToolResultBlock("b", "missing", true));
        handler.onToolResult("c", new ToolResultBlock("c", "found", false));
        handler.onToolResult("a", new ToolResultBlock("a", "file", false));
        handler.onToolResult("unknown", new ToolResultBlock("unknown", "unrelated", true));
        handler.onToolResult("b", new ToolResultBlock("b", "duplicate", false));

        assertThat(handler.getToolCalls()).containsExactly(
                new QueryController.ToolCallSummary("Read", null, "file", false),
                new QueryController.ToolCallSummary("Read", null, "missing", true),
                new QueryController.ToolCallSummary("Grep", null, "found", false));
    }
}
