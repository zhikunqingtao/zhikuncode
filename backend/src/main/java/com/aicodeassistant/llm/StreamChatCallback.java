package com.aicodeassistant.llm;

/**
 * 流式聊天回调接口 — 替代 Reactor Flux 的事件通知机制。
 * <p>
 * 【架构裁决 #1】Spring MVC + Virtual Threads 下，
 * 使用回调模式接收 SSE 事件，方法阻塞直到流结束。
 *
 */
public interface StreamChatCallback {

    /** 收到流式事件（TextDelta/ToolUseStart/ThinkingDelta 等） */
    void onEvent(LlmStreamEvent event);

    /** 同一次响应读取中的事件共享正数批次标识，0 表示没有批次信息。 */
    default void onEvent(LlmStreamEvent event, long readBatch) {
        onEvent(event);
    }

    /** 流正常结束 */
    void onComplete();

    /** 从首次读取响应体到流正常结束的纳秒数，0 表示无有效计时。 */
    default void onComplete(long streamNanos) {
        onComplete();
    }

    /** 流异常终止 */
    void onError(Throwable error);
}
