import { useMemo } from 'react';
import { Gauge } from 'lucide-react';
import { useMessageStore } from '@/store/messageStore';
import { recordedTokens } from '@/store/selectors/turnProjection';

const compact = new Intl.NumberFormat('en-US', { notation: 'compact', maximumFractionDigits: 1 });
const metric = 'flex flex-col items-center gap-0.5 md:flex-row md:gap-1';
const metricLabel = 'text-[11px] leading-4 text-t2 md:text-xs xl:text-[13px]';

function TokenCount({ label, tokens }: { label: string; tokens: number }) {
    return (
        <span className={metric} title={tokens ? `${label}已记录 ${tokens.toLocaleString()} tok（输入与输出合计）` : '尚无已报告用量'}>
            <span className={metricLabel}>{label}<span className="md:hidden">用量</span></span>
            <span>{tokens ? `${compact.format(tokens)} tok` : '—'}</span>
        </span>
    );
}

/** 用量来自当前会话的消息，速度和窗口只显示本次运行收到的读数。 */
export function UsageSummary({ sessionId }: { sessionId: string }) {
    const messages = useMessageStore(s => s.messages);
    const steering = useMessageStore(s => s.steeringMessageIds[sessionId]);
    const speed = useMessageStore(s => s.runOutputTps);
    const context = useMessageStore(s => s.tokenWarning);
    const { turn, session } = useMemo(() => recordedTokens(messages, new Set(steering)), [messages, steering]);
    if (messages.length === 0) return null;
    const percent = context ? Math.min(100, Math.max(0, context.usagePercent)) : null;
    const contextTitle = context
        ? `最近一次请求的上下文估算\n已用 ${context.currentTokens.toLocaleString()} / ${context.maxTokens.toLocaleString()} tok\n剩余 ${Math.max(0, context.maxTokens - context.currentTokens).toLocaleString()} tok`
        : '等待模型请求';

    return (
        <div role="group" aria-label="模型用量"
            className="grid w-full grid-cols-4 items-center whitespace-nowrap border-hairline py-1.5 text-xs leading-4 tabular-nums text-t1
                max-md:divide-x max-md:divide-hairline max-md:border-t min-[375px]:max-md:text-[13px]
                md:w-auto md:grid-cols-[auto_auto] md:gap-x-3 md:gap-y-1 md:border-l md:py-0 md:px-2
                xl:flex xl:gap-4 xl:px-3 xl:text-[13px]">
            <span className={metric} title="本轮平均输出速度，按已完成的流式请求统计">
                <span className={`${metricLabel} md:sr-only`}>输出速度</span>
                <Gauge size={14} aria-hidden="true" className="hidden md:block text-t2" />
                <span>{speed == null ? <>—<span className="hidden md:inline"> tok/s</span></> : `${compact.format(speed)} tok/s`}</span>
            </span>
            <TokenCount label="本轮" tokens={turn} />
            <TokenCount label="会话" tokens={session} />
            <span className={`${metric} md:max-xl:col-start-1 md:max-xl:row-start-2`} title={contextTitle}>
                <span className={metricLabel}>上下文</span>
                <span className="inline-flex items-center gap-1">
                    {percent !== null && <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true" fill="none" stroke="currentColor" strokeWidth="2.5">
                        <circle cx="8" cy="8" r="6" opacity=".16" />
                        <circle cx="8" cy="8" r="6" className="text-accent2-ink" pathLength="100" strokeDasharray={`${percent} 100`} transform="rotate(-90 8 8)" />
                    </svg>}
                    {percent === null ? '—' : percent > 0 && percent < 1 ? '<1%' : `${Math.round(percent)}%`}
                </span>
            </span>
        </div>
    );
}
