import { useMemo } from 'react';
import { Gauge } from 'lucide-react';
import { useMessageStore } from '@/store/messageStore';
import { recordedTokens } from '@/store/selectors/turnProjection';

const compact = new Intl.NumberFormat('en-US', { notation: 'compact', maximumFractionDigits: 1 });
const rate = new Intl.NumberFormat('en-US', { style: 'percent', maximumFractionDigits: 1 });
const cny = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const detailedCny = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 8 });
const icon = 'hidden min-[375px]:max-md:block lg:block';

function contextPercent(percent: number | null) {
    if (percent === null) return '—';
    if (percent > 0 && percent < 0.1) return '<0.1%';
    if (percent > 99.9 && percent < 100) return '>99.9%';
    return rate.format(percent / 100);
}

function estimatedPrice(cost: number) {
    if (cost > 0 && cost < 0.01) return '<¥0.01';
    return `≈¥${cost >= 1000 ? compact.format(cost) : cny.format(cost)}`;
}

function UsageRow({ label, tokens, cost }: { label: string; tokens: number; cost: number | null }) {
    return (
        <span className="contents">
            <span className="col-start-1 text-t2">{label}</span>
            <span className="text-right" title={tokens ? `${label}已记录 ${tokens.toLocaleString()} tok（输入与输出合计）` : '尚无已报告用量'}>
                {tokens ? `${compact.format(tokens)} tok` : '—'}
            </span>
            {cost !== null && (
                <span className="text-right" title={`${label}已上报用量按官方 API 价格估算 ¥${detailedCny.format(cost)}（含订阅调用）`}>
                    <span className="sr-only">预估费用</span>{estimatedPrice(cost)}
                </span>
            )}
        </span>
    );
}

/** 用量来自当前会话的消息，速度和窗口只显示本次运行收到的读数。 */
export function UsageSummary({ sessionId }: { sessionId: string }) {
    const messages = useMessageStore(s => s.messages);
    const steering = useMessageStore(s => s.steeringMessageIds[sessionId]);
    const speed = useMessageStore(s => s.runOutputTps);
    const context = useMessageStore(s => s.tokenWarning);
    const { turn, session, turnCostCny, sessionCostCny, cacheHitRate } = useMemo(
        () => recordedTokens(messages, new Set(steering)), [messages, steering],
    );
    if (messages.length === 0) return null;
    const percent = context ? Math.min(100, Math.max(0, context.usagePercent)) : null;
    const contextTitle = context
        ? `最近一次成功请求上报的输入量 / 当次模型配置窗口\n${context.currentTokens.toLocaleString()} / ${context.maxTokens.toLocaleString()} tok`
        : '等待模型上报输入量';

    return (
        <div role="group" aria-label="模型用量"
            className="flex w-full items-center justify-around whitespace-nowrap border-hairline py-1.5 text-xs leading-4 tabular-nums text-t1
                max-md:border-t min-[375px]:max-md:text-[13px] md:w-auto md:gap-1 md:border-l md:py-0 md:px-1
                md:max-lg:grid md:max-lg:grid-cols-[auto_auto] md:max-lg:gap-y-0
                md:max-[820px]:text-[11px] lg:gap-2 lg:px-2 xl:gap-4 xl:px-3 xl:text-[13px]">
            <div className="grid gap-y-1 md:max-lg:flex md:max-lg:gap-1.5">
                <span className="flex items-center gap-1" title="本轮平均输出速度，按有效流式请求的输出总量和接收总时长估算（从响应体首字节到流结束）">
                    <span className="sr-only">输出速度</span>
                    <Gauge size={14} aria-hidden="true" className={`${icon} text-t2`} />
                    <span>{speed == null ? '— tok/s' : `${compact.format(speed)} tok/s`}</span>
                </span>
                <span className="flex items-center gap-1" title={contextTitle}>
                    {percent !== null && <svg className={icon} width="14" height="14" viewBox="0 0 16 16" aria-hidden="true" fill="none" stroke="currentColor" strokeWidth="2.5">
                        <circle cx="8" cy="8" r="6" opacity=".16" />
                        <circle cx="8" cy="8" r="6" className="text-accent2-ink" pathLength="100" strokeDasharray={`${percent} 100`} transform="rotate(-90 8 8)" />
                    </svg>}
                    <span className="text-t2">上下文</span>
                    <span>{contextPercent(percent)}</span>
                </span>
            </div>
            <div className="grid gap-y-1 border-x border-hairline px-1.5 text-center
                md:max-lg:flex md:max-lg:gap-1 md:max-lg:border-x-0 md:max-lg:px-0 lg:px-2 xl:px-4"
                title={cacheHitRate === null ? '本轮暂无完整缓存数据' : '本轮缓存读取量占已上报输入量的比例'}>
                <span className="text-t2"><span className="md:max-lg:sr-only">缓存</span>命中</span>
                <span>{cacheHitRate === null ? '—' : cacheHitRate > 0 && cacheHitRate < 0.001 ? '<0.1%' : rate.format(cacheHitRate)}</span>
            </div>
            <div className="grid grid-cols-[auto_auto_auto] gap-x-1.5 gap-y-1
                md:max-lg:col-span-2 md:max-lg:gap-x-1 md:max-lg:gap-y-0 lg:gap-x-2 xl:gap-x-3">
                <UsageRow label="本轮" tokens={turn} cost={turnCostCny} />
                <UsageRow label="会话" tokens={session} cost={sessionCostCny} />
            </div>
        </div>
    );
}
