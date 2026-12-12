package com.aicodeassistant.websocket;

import com.aicodeassistant.engine.QueryMessageHandler;
import com.aicodeassistant.model.*;
import com.aicodeassistant.service.CostTrackerService;
import com.aicodeassistant.service.PublicMessageProjection;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AssistantSegmentContractTest {
    private final WebSocketController controller = mock(WebSocketController.class, CALLS_REAL_METHODS);
    private final WebSocketSessionManager sessions = mock(WebSocketSessionManager.class);
    private final SimpMessagingTemplate messaging = mock(SimpMessagingTemplate.class);
    private QueryMessageHandler handler;
    @BeforeEach void setUp() throws Exception {
        ReflectionTestUtils.setField(controller, "wsSessionManager", sessions);
        ReflectionTestUtils.setField(controller, "messaging", messaging);
        when(sessions.getPrincipalsForSession("session", true)).thenReturn(Set.of("principal"));
        when(sessions.getBindingEpochForPrincipal("principal")).thenReturn(3L);
        Class<?> handlerType = Arrays.stream(WebSocketController.class.getDeclaredClasses())
                .filter(type -> type.getSimpleName().equals("WsMessageHandler")).findFirst().orElseThrow();
        var constructor = handlerType.getDeclaredConstructor(WebSocketController.class, String.class);
        constructor.setAccessible(true);
        handler = (QueryMessageHandler) constructor.newInstance(controller, "session");
    }
    @Test void segmentUsesHistoryWireShapeAndBoundarySharesStoredUuidAndEnvelopeTimestamp() {
        Message.AssistantMessage assistant = new Message.AssistantMessage("assistant", Instant.ofEpochMilli(123),
                List.of(new ContentBlock.ToolUseBlock("tool", "Read", JsonNodeFactory.instance.objectNode().put("path", "file"))),
                "tool_use", new Usage(1, 2, 0, 0));
        Message.SystemMessage boundary = new Message.SystemMessage("boundary", Instant.now(), "", SystemMessageType.INFO,
                "task_boundary", Map.of("task_id", "A", "title", "Task A", "seq", 1, "turn_index", 2));
        handler.onAssistantMessage(assistant);
        handler.onTaskBoundary(boundary);
        ArgumentCaptor<Object> payloads = ArgumentCaptor.forClass(Object.class);
        verify(messaging, times(2)).convertAndSendToUser(eq("principal"), eq("/queue/messages"), payloads.capture());
        Map<?, ?> segmentFrame = (Map<?, ?>) payloads.getAllValues().getFirst();
        assertThat(segmentFrame.get("type")).isEqualTo("assistant_segment_complete");
        assertThat(segmentFrame.get("ts")).isInstanceOf(Long.class);
        assertThat(segmentFrame.get("_sessionId")).isEqualTo("session");
        assertThat(segmentFrame.get("_bindingEpoch")).isEqualTo(3L);
        Map<?, ?> wireMessage = (Map<?, ?>) segmentFrame.get("message");
        assertThat(wireMessage.get("uuid")).isEqualTo("assistant");
        assertThat(wireMessage.get("timestamp")).isEqualTo(123L);
        assertThat(wireMessage.get("usage")).isEqualTo(Map.of("inputTokens", 1, "outputTokens", 2,
                "cacheReadInputTokens", 0, "cacheCreationInputTokens", 0));
        Map<?, ?> tool = (Map<?, ?>) ((List<?>) wireMessage.get("content")).getFirst();
        assertThat(tool.get("toolUseId")).isEqualTo("tool");
        assertThat(tool.get("toolName")).isEqualTo("Read");
        Map<?, ?> boundaryFrame = (Map<?, ?>) payloads.getAllValues().get(1);
        assertThat(boundaryFrame.get("message_id")).isEqualTo(boundary.uuid());
        assertThat(boundaryFrame.get("task_id")).isEqualTo("A");
        assertThat(boundaryFrame.get("ts")).isInstanceOf(Long.class);
        verify(sessions, times(2)).getPrincipalsForSession("session", true);
    }

    @Test void segmentAndCommittedUsageMatchPublicHistoryForReportedMisses() {
        Usage usage = new Usage(12, 4, 0, 0, true, 0.012);
        var assistant = new Message.AssistantMessage("assistant", Instant.EPOCH, List.of(), "end_turn", usage);
        handler.onAssistantMessage(assistant);
        controller.sendMessageComplete("session", usage, "end_turn", "run", null, List.of(assistant));

        var payloads = ArgumentCaptor.forClass(Object.class);
        verify(messaging, times(2)).convertAndSendToUser(eq("principal"), eq("/queue/messages"), payloads.capture());
        var segment = (Map<?, ?>) ((Map<?, ?>) payloads.getAllValues().getFirst()).get("message");
        var completion = (Map<?, ?>) payloads.getAllValues().getLast();
        var committed = (Map<?, ?>) ((List<?>) completion.get("committedMessages")).getFirst();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var history = mapper.valueToTree(new PublicMessageProjection().project(assistant)).path("usage");
        assertThat(history.path("cacheReadReported").booleanValue()).isTrue();
        assertThat(history.path("estimatedCostCny").doubleValue()).isEqualTo(0.012);
        assertThat(history).isEqualTo(mapper.valueToTree(segment.get("usage")));
        assertThat(committed.get("usage")).isEqualTo(segment.get("usage"));
    }

    @Test void contextAndTimeWeightedSpeedKeepResponseAndRunUsageSeparate() {
        when(sessions.getPrincipalsForSession("session", false)).thenReturn(Set.of("principal"));
        var costs = mock(CostTrackerService.class);
        when(costs.getSessionCost("session")).thenReturn(CostTrackerService.CostSummary.ZERO);
        when(costs.getGlobalCost()).thenReturn(CostTrackerService.CostSummary.ZERO);
        ReflectionTestUtils.setField(controller, "costTrackerService", costs);

        handler.onContextUsage(125, 1000);
        handler.onUsage(new Usage(10, 50, 0, 0), 0);
        handler.onUsage(new Usage(20, 30, 0, 0), 1_000_000_000L);
        handler.onUsage(new Usage(30, 10, 0, 0), 3_000_000_000L);
        handler.onUsage(new Usage(10, 300, 0, 0), 0);
        controller.sendMessageComplete("session", new Usage(70, 390, 0, 0), "end_turn");

        var payloads = ArgumentCaptor.forClass(Object.class);
        verify(messaging, times(6)).convertAndSendToUser(eq("principal"), eq("/queue/messages"), payloads.capture());
        var frames = payloads.getAllValues().stream().map(value -> (Map<?, ?>) value).toList();
        var context = frames.getFirst();
        assertThat(context.get("type")).isEqualTo("token_warning");
        assertThat(context.get("currentTokens")).isEqualTo(125);
        assertThat(context.get("maxTokens")).isEqualTo(1000);
        assertThat(context.get("usagePercent")).isEqualTo(12.5);
        assertThat(context.get("warningLevel")).isEqualTo("normal");
        assertThat(frames.get(1).containsKey("runOutputTps")).isFalse();
        assertThat(frames.get(2).get("runOutputTps")).isEqualTo(30.0);
        assertThat(frames.get(3).get("type")).isEqualTo("cost_update");
        assertThat(frames.get(3).get("runOutputTps")).isEqualTo(10.0);
        assertThat(((Map<?, ?>) frames.get(3).get("usage")).get("outputTokens")).isEqualTo(10);
        assertThat(frames.get(4).get("runOutputTps")).isEqualTo(10.0);
        assertThat(((Map<?, ?>) frames.get(4).get("usage")).get("outputTokens")).isEqualTo(300);
        assertThat(frames.getLast().get("type")).isEqualTo("message_complete");
        assertThat(((Map<?, ?>) frames.getLast().get("usage")).get("outputTokens")).isEqualTo(390);
    }

    @Test void segmentPushFailureDoesNotAbortRun() {
        doThrow(new IllegalStateException("offline")).when(messaging).convertAndSendToUser(anyString(), anyString(), any(Object.class));
        handler.onAssistantMessage(new Message.AssistantMessage("assistant", Instant.now(), List.of(), "end_turn", new Usage(0, 0, 0, 0)));
        verify(messaging).convertAndSendToUser(anyString(), anyString(), any(Object.class));
    }

    @Test void imageNoticeIsPushedButLegacyThinkingNoticeIsNot() {
        when(sessions.getPrincipalsForSession("session", false)).thenReturn(Set.of("principal"));
        handler.onSystemMessage(new Message.SystemMessage("thinking", Instant.now(),
                "Extended thinking disabled: model kimi-k3 on moonshot does not support it",
                SystemMessageType.WARNING));
        verifyNoInteractions(messaging);

        handler.onSystemMessage(new Message.SystemMessage("image", Instant.ofEpochMilli(123),
                "历史图片本轮已省略", SystemMessageType.WARNING, "image_notice", Map.of()));
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(messaging).convertAndSendToUser(eq("principal"), eq("/queue/messages"), payload.capture());
        Map<?, ?> frame = (Map<?, ?>) payload.getValue();
        assertThat(frame.get("type")).isEqualTo("system_message");
        assertThat(frame.get("_sessionId")).isEqualTo("session");
        Map<?, ?> message = (Map<?, ?>) frame.get("message");
        assertThat(message.get("uuid")).isEqualTo("image");
        assertThat(message.get("content")).isEqualTo("历史图片本轮已省略");
        assertThat(message.get("timestamp")).isEqualTo(123L);
    }
}
