import { SessionTitle } from './SessionTitle';
import { useMessageStore } from '@/store/messageStore';
import { BrandLogo } from '@/components/ui/BrandLogo';
import { GlassMaterial } from '@/components/theme/GlassMaterial';
/**
 * Header — 顶部导航栏组件
 * SPEC: §8.6.1
 *
 * 会话标题、模型用量、运行状态与工具入口。
 */

import { useEffect } from 'react';
import { Menu, Sun, Moon, Sparkles, Rocket, Flower2, Landmark, Candy, Bug, Orbit, Keyboard, ChevronDown, Loader2, Flag } from 'lucide-react';
import { useSessionStore } from '@/store/sessionStore';
import { useAppUiStore } from '@/store/appUiStore';
import { UsageSummary } from '@/components/status/UsageSummary';
import { useDialogStore } from '@/store/dialogStore';
import { defaultInkHavocFx, normalizeThemeMode, useConfigStore } from '@/store/configStore';
import { useModelStore } from '@/store/modelStore';
import { useBridgeStore } from '@/store/bridgeStore';
import { clearSessionSelection } from '@/services/sessionActivation';
import { McpIcon } from '@/components/mcp/McpIcon';
import { MemoryIcon } from '@/components/memory/MemoryIcon';
import { SkillIcon } from '@/components/skills/SkillIcon';
import { SessionStatusCapsule } from '@/components/status/SessionStatusCapsule';
import { DriftSyncBadge } from '@/components/theme/DriftSyncBadge';

/** §7.4 头部按钮共性：hover/active/焦点环（ring-accent2-ring） */
const HEADER_BUTTON_CLASS =
    'hidden md:inline-flex lg:px-2 h-7 items-center justify-center max-lg:min-h-11 max-lg:min-w-11 rounded-[10px] hover:bg-hover2 hover:text-t1 active:scale-95 active:shadow-pressed transition-interactive duration-fast text-t2 ' +
    'focus-visible:outline-none focus-visible:ring-[3px] focus-visible:ring-accent2-ring';

/** 会话状态展示规则（颜色/脉冲/旋转/文案/胶囊语气）已抽取至
 *  status/sessionStatusMeta——Header 状态胶囊、输入区 SessionStatusCapsule、
 *  SessionStatusIcon 共用同款视觉约定；此处保留再导出兼容既有引用
 *  （Header.test、SessionStatusIcon 等）。 */
export { getSessionStatusMeta, getSessionStatusLabel } from '@/components/status/sessionStatusMeta';

interface HeaderProps {
    onMenuClick?: () => void;
    showMenuButton?: boolean;
}

export function Header({ onMenuClick, showMenuButton = false }: HeaderProps) {
    const { sessionId, model, setModel } = useSessionStore();
    const browsing = useAppUiStore(s => showMenuButton && !!s.mobileNavTab);
    const { bridgeStatus } = useBridgeStore();
    const { openDialog } = useDialogStore();
    const { theme, setTheme } = useConfigStore();
    // 波次3② 闭关令旗：仅 ink 双主题显示（normalizeTheme 保证 fx 恒有值，瞬态默认兜底）
    const isInkMode = theme.mode === 'ink-havoc' || theme.mode === 'ink-havoc-night';
    const inkFx = theme.inkHavocFx ?? defaultInkHavocFx();

    // 动态加载可用模型列表（统一从 modelStore 缓存读取；移动端头部展示当前模型名）
    const {
        models: availableModels,
        defaultModel,
        loaded,
        fetchModels,
    } = useModelStore();

    useEffect(() => {
        if (loaded) return;
        void fetchModels();
    }, [loaded, fetchModels]);

    useEffect(() => {
        // 模型列表加载完成且当前未选模型时，使用后端默认模型
        if (loaded && !model && defaultModel) {
            setModel(defaultModel);
        }
    }, [loaded, defaultModel, model, setModel]);

    const status = useSessionStore(s => s.status);
    const sessionTitle = useMessageStore(s => {
        const block = s.messages.find(m => m.type === 'user')?.content.find(b => b.type === 'text');
        return block?.type === 'text' ? block.text : '任务';
    });
    const currentTheme = {
        light: { label: '浅色', icon: Sun },
        dark: { label: '深色', icon: Moon },
        glass: { label: '液态玻璃', icon: Sparkles },
        spaceship: { label: '星舰', icon: Rocket },
        'ink-havoc': { label: '花果晨', icon: Flower2 },
        'ink-havoc-night': { label: '灵霄夜', icon: Landmark },
        jelly: { label: '果冻', icon: Candy },
        spider: { label: '蜘蛛爬虫', icon: Bug },
        galaxy: { label: '璀璨银河', icon: Orbit },
    }[normalizeThemeMode(theme.mode)];
    const ThemeIcon = currentTheme.icon;
    const currentModelName = availableModels.find(item => item.id === model)?.displayName ?? model ?? '';
    // Compact presentation only; option labels, ids and model requests remain unchanged.
    const compactModelName = currentModelName.replace(/\s*[（(][^）)]*[）)]\s*$/, '');
    const streaming = bridgeStatus === 'connected' && status === 'streaming';

    const mobileStatus = bridgeStatus !== 'connected'
        ? ({ disconnected: '连接已断开', reconnecting: '连接中', error: '连接异常' }[bridgeStatus])
        : ({ idle: '', streaming: '运行中', waiting_permission: '待审批', compacting: '压缩中' }[status]);
    const mobileStatusTone = bridgeStatus === 'error' || bridgeStatus === 'disconnected'
        ? 'border-errsoft bg-errsoft text-err'
        : status === 'waiting_permission'
            ? 'border-warnsoft bg-warnsoft text-warn'
            : 'border-accent2-ring bg-accent2-soft text-accent2-ink';

    return (
        <header className="app-header glass-surface relative flex shrink-0 flex-col items-center border-b border-hairline bg-surface2 px-2 md:h-14 md:flex-row lg:px-4">
            <GlassMaterial interactive />
            <div className="flex h-14 md:hidden min-w-0 w-full items-center gap-3 px-1" aria-label="当前会话信息">
                <button type="button" onClick={onMenuClick} aria-label="打开会话列表" title="打开会话列表" className="flex min-h-11 min-w-11 shrink-0 items-center justify-center rounded-[10px] text-t2 hover:bg-hover2 focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent2-ink"><Menu size={20} /></button>
                <div className="min-w-0 flex-1">
                    <div className="truncate text-sm font-medium text-t1" title={sessionTitle}>{sessionTitle}</div>
                    <div className="mt-0.5 flex min-w-0 items-center gap-2">
                        <span className="truncate text-[13px] text-t2" title={currentModelName}>{compactModelName || '模型加载中'}</span>
                        {mobileStatus && (
                            <span role="status" className={`inline-flex shrink-0 items-center gap-1.5 rounded-full border px-2 py-0.5 text-[13px] font-medium leading-5 ${mobileStatusTone}`}>
                                {streaming
                                    ? <Loader2 className="h-3 w-3 animate-spin" aria-hidden="true" />
                                    : <span className="h-1.5 w-1.5 rounded-full bg-current motion-safe:animate-pulse" aria-hidden="true" />}
                                {mobileStatus}
                            </span>
                        )}
                    </div>
                </div>
                <button type="button" onClick={clearSessionSelection} aria-label="返回首页" title="返回首页"
                    className="flex min-h-11 min-w-11 shrink-0 items-center justify-center rounded-[10px] hover:bg-hover2 focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent2-ink">
                    <BrandLogo className="h-8 w-8" />
                </button>
            </div>
            {/* Left: Menu Button (mobile) + Logo */}
            <div className="hidden md:flex shrink-0 items-center gap-1 lg:gap-3">
                {showMenuButton && (
                    <button
                        onClick={onMenuClick}
                        className={`panel-control ${HEADER_BUTTON_CLASS} lg:hidden`}
                        aria-label="打开会话列表"
                    >
                        <Menu className="w-5 h-5" />
                    </button>
                )}
                <button type="button" onClick={clearSessionSelection} aria-label="返回首页" title="返回首页"
                    className="hidden md:flex min-h-11 min-w-11 items-center justify-center gap-2 rounded-[10px] hover:bg-hover2 focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent2-ink">
                    <BrandLogo />
                    <span className="font-semibold text-t1 hidden lg:block">
                        zhikuncode
                    </span>
                </button>
            </div>

            {/* Center: Session Title */}
            <div className="hidden md:flex flex-1 items-center justify-center gap-1.5 md:gap-3 min-w-0">
                <SessionTitle title={sessionTitle} sessionId={sessionId} connection={bridgeStatus === 'connected' ? '已连接' : ({disconnected: '连接已断开', reconnecting: '连接中', error: '连接异常'}[bridgeStatus])} />
            </div>

            {/* 手机上用量独占标题下方一行，平板和桌面紧随会话状态。 */}
            <div className="contents md:flex shrink-0 items-center gap-0.5 lg:gap-2">
                <div className="hidden md:flex flex-col items-center gap-0.5 min-[1400px]:flex-row min-[1400px]:gap-2">
                    <SessionStatusCapsule />
                    <DriftSyncBadge />
                </div>
                {sessionId && !browsing && <UsageSummary sessionId={sessionId} />}

                {/* 波次3② 闭关令旗（ink 双主题限定）：挂匾收起装饰专注书写 / 摘匾装饰回归；
                    仪式动画由 App 挂载的 InkRetreatCeremony 订阅 retreat 翻转驱动 */}
                {isInkMode && (
                    <button
                        type="button"
                        onClick={() => setTheme({ inkHavocFx: { ...inkFx, retreat: !inkFx.retreat } })}
                        className={`panel-control ${HEADER_BUTTON_CLASS}${inkFx.retreat ? ' text-accent2-ink' : ''}`}
                        title="闭关 · 收起装饰，专注书写"
                        aria-label="闭关 · 收起装饰，专注书写"
                        aria-pressed={inkFx.retreat}
                    >
                        <Flag className="w-4 h-4" aria-hidden="true" />
                    </button>
                )}

                {/* 显示当前主题；点击选择，不再循环切换。 */}
                <button
                    onClick={() => openDialog('settings')}
                    className={`panel-control gap-1.5 border border-hairline bg-surfacev2 shadow-raised hover:shadow-raised-hover ${HEADER_BUTTON_CLASS}`}
                    title="外观设置"
                    aria-label="外观设置"
                    aria-haspopup="dialog"
                >
                    <ThemeIcon className="w-4 h-4" aria-hidden="true" />
                    <span className="hidden xl:inline text-sm whitespace-nowrap">{currentTheme.label}</span>
                    <ChevronDown className="hidden xl:block w-3.5 h-3.5" aria-hidden="true" />
                </button>

                {/* Settings */}
                <button
                    onClick={() => openDialog('mcp')}
                    className={`panel-control ${HEADER_BUTTON_CLASS}`}
                    title="MCP 管理"
                    aria-label="MCP 管理"
                >
                    <McpIcon className="h-6 lg:h-7 w-auto" />
                </button>

                {/* Memory */}
                <button
                    onClick={() => openDialog('memory')}
                    className={`panel-control ${HEADER_BUTTON_CLASS}`}
                    title="记忆"
                    aria-label="记忆"
                >
                    <MemoryIcon className="h-6 lg:h-7 w-auto" />
                </button>

                <button
                    onClick={() => openDialog('skills')}
                    className={`panel-control ${HEADER_BUTTON_CLASS} min-h-11 min-w-11`}
                    title="Skill 管理"
                    aria-label="Skill 管理"
                    aria-haspopup="dialog"
                >
                    <SkillIcon className="h-6 lg:h-7 w-auto" />
                </button>

                <button
                    onClick={() => openDialog('keybindings')}
                    className={`panel-control ${HEADER_BUTTON_CLASS}`}
                    title="快捷键帮助"
                    aria-label="快捷键帮助"
                >
                    <Keyboard className="w-6 h-6" />
                </button>

            </div>
        </header>
    );
}
