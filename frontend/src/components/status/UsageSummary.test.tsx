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
const answer = (uuid: string, inputTokens: number, estimatedCostCny?: number | null) => ({
    type: 'assistant' as const, uuid, timestamp: 2, stopReason: 'end_turn', content: [],
    usage: { inputTokens, outputTokens: 10, cacheReadInputTokens: 20, cacheCreationInputTokens: 0,
        cacheReadReported: true, estimatedCostCny },
});
const context = { type: 'token_warning' as const, currentTokens: 400, maxTokens: 10000, usagePercent: 4, warningLevel: 'normal' };

beforeEach(() => {
    useMessageStore.getState().clearMessages();
    useNotificationStore.setState({ notifications: [] });
});

it('updates on settled steps and retains the weighted speed and window after reconciliation', async () => {
    const previous = [user('q1'), answer('a1', 9990, 1)];
    const request = user('q2');
    const step = answer('a2', 90, 0.003);
    const last = answer('a3', 190, 0.013);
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
    expect(turn).toHaveTextContent('<¥0.01');
    expect(session).toHaveTextContent('≈¥1.00');
    expect(screen.getByText('22.2%')).toBeInTheDocument();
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
    expect(turn).toHaveTextContent('≈¥0.02');
    expect(session).toHaveTextContent('≈¥1.02');
    expect(screen.getByText('14.3%')).toBeInTheDocument();
    expect(screen.getByText('162 tok/s')).toBeInTheDocument();
    expect(screen.getByText('4%')).toBeInTheDocument();
    act(() => useMessageStore.getState().addMessage(user('q3')));
    expect(screen.queryByText('162 tok/s')).toBeNull();
    expect(screen.queryByText('4%')).toBeNull();
    expect(turn).toHaveTextContent('—');
    expect(session).toHaveTextContent('10.3K tok');
    expect(screen.queryByText('14.3%')).toBeNull();
    expect(turn).not.toHaveTextContent('¥');
    expect(session).toHaveTextContent('≈¥1.02');
});

it('shows the last reported input share without rounding a nearly full window to 100%', () => {
    useMessageStore.getState().restoreSessionSnapshot([user('q')], []);
    render(<UsageSummary sessionId="s" />);
    expect(screen.getByTitle('等待模型上报输入量')).toHaveTextContent('—');
    const report = (currentTokens: number) => act(() => {
        dispatch({ ...context, currentTokens, maxTokens: 1_000_000, usagePercent: currentTokens / 10_000 });
    });
    report(998_150);
    expect(screen.getByTitle(/最近一次成功请求上报的输入量/)).toHaveTextContent('99.8%');
    report(999_999);
    expect(screen.getByText('>99.9%')).toBeInTheDocument();
    report(1_000_000);
    expect(screen.getByText('100%')).toBeInTheDocument();
    report(100);
    expect(screen.getByText('<0.1%')).toBeInTheDocument();
});

it('restores the current estimate independently of incomplete session pricing', () => {
    const latest = answer('a2', 100, 0.32);
    useMessageStore.getState().restoreSessionSnapshot([
        user('q1'), answer('a1', 100, null), user('q2'), latest,
    ], []);
    render(<UsageSummary sessionId="s" />);
    expect(screen.getByText('本轮').parentElement).toHaveTextContent('≈¥0.32');
    expect(screen.getByText('会话').parentElement).not.toHaveTextContent('¥');
    expect(screen.getByText('20%')).toBeInTheDocument();
    act(() => useMessageStore.getState().restoreSessionSnapshot([user('q3'), {
        ...answer('a3', 100), usage: { ...latest.usage, cacheReadInputTokens: 0, cacheReadReported: false, estimatedCostCny: null },
    }], []));
    expect(screen.getByTitle('本轮暂无完整缓存数据')).toBeInTheDocument();
    expect(screen.queryByText('0%')).toBeNull();
    expect(screen.queryByText('预估费用')).toBeNull();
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
