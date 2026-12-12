import { act, render, screen } from '@testing-library/react';
import { beforeEach, expect, it } from 'vitest';
import { dispatch } from '@/api/dispatch';
import { useMessageStore } from '@/store/messageStore';
import { useNotificationStore } from '@/store/notificationStore';
import type { Message } from '@/types';
import { UsageSummary } from './UsageSummary';

const user = (uuid: string): Message => ({
    type: 'user', uuid, timestamp: 1, content: [{ type: 'text', text: '问题' }],
});
const answer = (uuid: string, inputTokens: number) => ({
    type: 'assistant' as const, uuid, timestamp: 2, stopReason: 'end_turn', content: [],
    usage: { inputTokens, outputTokens: 10, cacheReadInputTokens: 20, cacheCreationInputTokens: 0 },
});
const context = { type: 'token_warning' as const, currentTokens: 400, maxTokens: 10000, usagePercent: 4, warningLevel: 'normal' };

beforeEach(() => {
    useMessageStore.getState().clearMessages();
    useNotificationStore.setState({ notifications: [] });
});

it('updates on settled steps and retains the weighted speed and window after reconciliation', async () => {
    const previous = [user('q1'), answer('a1', 9990)];
    const request = user('q2');
    const step = answer('a2', 90);
    const last = answer('a3', 190);
    useMessageStore.getState().restoreSessionSnapshot(previous, []);
    useMessageStore.getState().addMessage(request);
    render(<UsageSummary sessionId="s" />);
    const turn = screen.getByText('本轮').parentElement;
    const session = screen.getByText('会话').parentElement;
    expect(turn).toHaveTextContent('—');
    expect(session).toHaveTextContent('10K tok');
    act(() => {
        dispatch(context);
        dispatch({ type: 'stream_delta', messageId: 'temp', delta: 'hi' });
        dispatch({ type: 'assistant_segment_complete', message: step });
        dispatch({ type: 'assistant_segment_complete', message: step });
        dispatch({ type: 'cost_update', usage: step.usage, runOutputTps: 162, sessionCost: 0, totalCost: 0 });
    });
    expect(useNotificationStore.getState().notifications).toHaveLength(0);
    expect(turn).toHaveTextContent('100 tok');
    expect(session).toHaveTextContent('10.1K tok');
    const steering = { ...user('u'), meta: { steering: true } };
    const retry = { ...user('retry'), meta: { internalContinuation: true } };
    await act(async () => {
        useMessageStore.getState().addMessage(steering);
        dispatch({ type: 'assistant_segment_complete', message: last });
        dispatch({ type: 'message_complete', stopReason: 'end_turn', usage: { ...last.usage, inputTokens: 280, outputTokens: 20 },
            replaceAfterMessageId: 'a1', committedMessages: [request, step, steering, retry, last] });
    });
    expect(turn).toHaveTextContent('300 tok');
    expect(session).toHaveTextContent('10.3K tok');
    expect(screen.getByText('162 tok/s')).toBeInTheDocument();
    expect(screen.getByText('4%')).toBeInTheDocument();
    act(() => useMessageStore.getState().addMessage(user('q3')));
    expect(screen.queryByText('162 tok/s')).toBeNull();
    expect(screen.queryByText('4%')).toBeNull();
    expect(turn).toHaveTextContent('—');
    expect(session).toHaveTextContent('10.3K tok');
});

it('invalidates stale readings on model change, compaction and session restore', () => {
    dispatch(context);
    dispatch({ type: 'model_changed', model: 'other' });
    expect(useMessageStore.getState().tokenWarning).toBeNull();
    dispatch(context);
    dispatch({ type: 'compact_complete', sessionId: 's', removedCount: 1, summary: '' });
    expect(useMessageStore.getState().tokenWarning).toBeNull();
    dispatch(context);
    dispatch({ type: 'cost_update', sessionCost: 0, totalCost: 0, usage: answer('a', 90).usage, runOutputTps: 80 });
    useMessageStore.getState().restoreSessionSnapshot([user('q'), answer('a', 90)], []);
    expect(useMessageStore.getState()).toMatchObject({ runOutputTps: null, tokenWarning: null });
});
