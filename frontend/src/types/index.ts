/**
 * 前端 TypeScript 类型定义 — 从 Java 后端 record/enum 对齐
 * 
 * SPEC: §8.3 前端状态管理
 * 文件位置: frontend/src/types/index.ts (统一导出)
 */

// ==================== 消息类型 — 对齐 §5.1 Java sealed interface Message ====================

export type Message =
    | { type: 'user';      uuid: string; timestamp: number; content: ContentBlock[]; toolUseResult?: string;
        /** 通用元数据（后端持久化并在历史/快照中原样回传）：steering=true 表示
         *  运行中追加的干预指令，供轮次投影（store/selectors/turnProjection）
         *  识别，不作为新一轮边界 */
        meta?: Record<string, unknown> }
    | { type: 'assistant';  uuid: string; timestamp: number; content: ContentBlock[]; stopReason: string; usage: Usage }
    | { type: 'system';     uuid: string; timestamp: number; content: string; subtype?: string;
        errorCode?: string; retryable?: boolean;
        metadata?: Record<string, unknown> }
    | { type: 'attachment'; uuid: string; timestamp: number;
        filePath: string; fileName: string; mimeType: string; size: number }
    | { type: 'grouped_tool_use'; uuid: string; timestamp: number;
        toolCalls: Array<{ toolUseId: string; toolName: string; status: string }> }
    | { type: 'collapsed_read_search'; uuid: string; timestamp: number;
        operations: Array<{ type: string; path?: string; query?: string }> }
    // 差异化升级 v1.5 §4.5 C: visualization 作为 Message union 独立分支（非 ContentBlock）
    // v1.4 BLK-R4-1 校准：ContentBlock 是封闭 union，无法增加分支
    | { type: 'visualization'; uuid: string; timestamp: number;
        viewType: string; props: Record<string, unknown> };

export type ContentBlock =
    | { type: 'text'; text: string }
    | { type: 'tool_use'; toolUseId: string; toolName: string; input: Record<string, unknown>;
        result?: ToolResult }
    | { type: 'tool_result'; toolUseId: string; content: string; isError: boolean;
        metadata?: Record<string, unknown> }
    | { type: 'thinking'; thinking: string }
    | { type: 'redacted_thinking' }
    | { type: 'server_tool_use'; toolUseId: string; toolName: string }
    | { type: 'image'; mediaType: string; base64Data?: string; url?: string };

/** Token 用量 — 对齐 §5.1 Java record Usage */
export interface Usage {
    inputTokens: number;
    outputTokens: number;
    cacheReadInputTokens: number;
    cacheCreationInputTokens: number;
    /** 供应商是否报告了缓存读取量，区分未上报和确认未命中。 */
    cacheReadReported?: boolean;
    /** 按本次调用的官方 API 单价估算，未定价时留空。 */
    estimatedCostCny?: number | null;
}

// ==================== ServerMessage 25 种类型 — 对齐 §8.5.1a ====================

export interface StreamDeltaPayload { type: 'stream_delta'; delta: string; messageId: string }
export interface ThinkingDeltaPayload { type: 'thinking_delta'; delta: string; messageId: string }
export interface ToolUseStartPayload { type: 'tool_use_start'; toolUseId: string; toolName: string; input: Record<string, unknown> }
export interface ToolUseInputPayload { type: 'tool_use_input'; toolUseId: string; toolName: string; input: Record<string, unknown>; ts?: number }
export interface ToolUseProgressPayload { type: 'tool_use_progress'; toolUseId: string; progress: string }
export interface ToolResultPayload { type: 'tool_result'; toolUseId: string; content: string; isError: boolean; schemaVersion?: 2; executionStatus?: 'succeeded'|'failed'|'timed_out'|'cancelled'; failureType?: string; failureCode?: string; retryability?: string; effectState?: string; exitCode?: number; outputPreview?: string; outputTruncated?: boolean }
export interface CompactStartPayload { type: 'compact_start'; sessionId: string }
export interface CompactCompletePayload { type: 'compact_complete'; sessionId: string; removedCount: number; summary: string }
export interface RateLimitPayload { type: 'rate_limit'; retryAfterMs: number; limitType: string }
export interface PermissionRequestPayload { type: 'permission_request'; interactionId?: string; toolUseId: string; toolName: string; input: Record<string, unknown>; riskLevel: 'low' | 'medium' | 'high'; reason: string; source?: 'subagent' | string; childSessionId?: string; decisionDeadlineAt?: number; scopeOptions?: PermissionRememberScope[] }
export interface CostUpdatePayload { type: 'cost_update'; sessionCost: number; totalCost: number; usage: Usage; runOutputTps?: number }
export interface TaskUpdatePayload { type: 'task_update'; taskId: string; status: string; progress?: unknown; result?: unknown }
export interface AgentSpawnPayload { type: 'agent_spawn'; taskId: string; agentName: string; agentType: string }
export interface AgentUpdatePayload { type: 'agent_update'; taskId: string; progress: unknown }
export interface AgentCompletePayload { type: 'agent_complete'; taskId: string; result: unknown }
export interface ElicitationPayload { type: 'elicitation'; requestId: string; question: string; options: unknown }
export interface PromptSuggestionPayload { type: 'prompt_suggestion'; text: string; promptId: string; generationRequestId: string }
export interface BridgeStatusPayload { type: 'bridge_status'; status: string; url: string }
export interface NotificationPayload { type: 'notification'; key: string; level: 'info' | 'success' | 'warning' | 'error'; message: string; priority?: NotificationPriority; timeout?: number }
export interface TeammateMessagePayload { type: 'teammate_message'; fromId: string; content: string }
export interface McpToolUpdatePayload { type: 'mcp_tool_update'; serverId: string; tools: McpTool[] }
export interface McpToolProgressPayload {
    type: 'mcp_tool_progress';
    progressToken: string;
    serverName: string;
    toolName: string;
    progress: number;
    total: number;
    message: string;
}
export interface SessionRestoredPayload {
    type: 'session_restored';
    bindRequestId: string;
    bindingEpoch: number;
    protocolVersion: number;
    messages: Message[];
    metadata: { sessionId: string; model: string; permissionMode: string; status: string };
    totalCount?: number;
    hasMore?: boolean;
    compactSummary?: string | null;
    oldestLoadedUuid?: string;
    snapshotEventSeq?: number;
    activeToolCalls?: Array<{ toolUseId: string; toolName: string; input?: Record<string, unknown> }>;
    runSnapshot?: Record<string, unknown> | null;
    costSummary?: { totalCost?: number };
}
export interface ProtocolErrorPayload { type: 'protocol_error'; code: string; supportedVersion: number; bindRequestId?: string; bindingEpoch?: number }
export interface MessageCompletePayload {
    type: 'message_complete';
    messageId?: string;
    usage: Usage;
    stopReason: string;
    sessionId?: string;
    runId?: string;
    replaceAfterMessageId?: string | null;
    committedMessages?: Message[];
}
export interface AssistantSegmentCompletePayload {
    type: 'assistant_segment_complete';
    message: Extract<Message, { type: 'assistant' }>;
}
export interface SystemMessagePayload {
    type: 'system_message';
    message: Extract<Message, { type: 'system' }>;
}
export interface PongPayload { type: 'pong'; timestamp: number }
/**
 * 任务边界事件 — TodoWrite 任务首次进入 in_progress 时后端持久化一条
 * task_boundary 系统消息并通过 WS/STOMP 下发。字段名防御性兼容驼峰/下划线。
 */
export interface TaskBoundaryPayload {
    type: 'task_boundary';
    message_id?: string;
    messageId?: string;
    ts?: number;
    taskId?: string;
    task_id?: string;
    title?: string;
    seq?: number;
    turnIndex?: number;
    turn_index?: number;
}
/** Provider 错误码 — 与后端 error 事件契约约定的 errorCode 取值 */
export type ProviderErrorCode = 'PROVIDER_PAYMENT_REQUIRED' | 'PROVIDER_FORBIDDEN' | 'PROVIDER_RATE_LIMITED' | 'PROVIDER_ERROR' | 'PROVIDER_UNREACHABLE';
export interface ErrorPayload { type: 'error'; code?: string; message: string; retryable?: boolean; errorCode?: ProviderErrorCode | 'MODEL_RESPONSE_INTERRUPTED'; httpStatus?: number; upstreamOutcome?: 'unknown'; usageStatus?: 'unknown' }
export interface CompactEventPayload { type: 'compact_event'; phase: string; usagePercent: number; currentTokens: number }
export interface TokenWarningPayload { type: 'token_warning'; currentTokens: number; maxTokens: number; usagePercent: number; warningLevel: string }
export interface InterruptAckPayload { type: 'interrupt_ack'; reason: string }
export interface RunInputQueuedPayload {
    type: 'run_input_queued';
    requestId: string;
    submittedAt: number;
}
export interface RunInputAppliedPayload {
    type: 'run_input_applied';
    requestId: string;
    text: string;
    appliedAt: number;
}
export interface RunInputRejectedPayload {
    type: 'run_input_rejected';
    requestId: string;
    code: string;
    message: string;
    rejectedAt: number;
}
export interface ModelChangedPayload { type: 'model_changed'; model: string }
export interface ModelRoutedPayload {
    type: 'model_routed';
    originalModel: string;
    routedModel: string;
    routedModelName: string;
    reason: string;
}
export interface PermissionModeChangedPayload { type: 'permission_mode_changed'; mode: string; previous?: string }
export interface CommandResultPayload { type: 'command_result'; command: string; resultType: 'text' | 'jsx' | 'prompt'; output?: string; data?: Record<string, unknown> }
export interface RewindCompletePayload { type: 'rewind_complete'; messageId: string; files: string[] }
export interface TokenBudgetNudgePayload { type: 'token_budget_nudge'; pct: number; currentTokens: number; budgetTokens: number }
export interface PlanUpdatePayload { type: 'plan_update'; isPlanMode: boolean; planName?: string; planOverview?: string; steps?: Array<{ id: string; title: string; status: string }>; currentStepId?: string }

// ==================== Swarm 消息类型 (#38-#40) ====================

export interface SwarmStateUpdatePayload {
    type: 'swarm_state_update';
    swarmId: string;
    phase: 'INITIALIZING' | 'RUNNING' | 'IDLE' | 'SHUTTING_DOWN' | 'TERMINATED';
    activeWorkers: number;
    totalWorkers: number;
    completedTasks: number;
    totalTasks: number;
    workers: Record<string, WorkerSnapshot>;
}

export interface WorkerSnapshot {
    workerId: string;
    status: 'STARTING' | 'WORKING' | 'IDLE' | 'TERMINATED';
    currentTask: string;
    toolCallCount: number;
    tokenConsumed: number;
}

export interface WorkerProgressPayload {
    type: 'worker_progress';
    swarmId: string;
    workerId: string;
    status: 'STARTING' | 'WORKING' | 'IDLE' | 'TERMINATED';
    currentTask: string;
    toolCallCount: number;
    tokenConsumed: number;
    recentToolCalls: string[];
    // Phase 2 新增
    progressPercent: number | null;
    totalSteps: number | null;
    completedSteps: number | null;
    errorMessage: string | null;
    currentStepDescription: string | null;
    terminationReason: 'completed' | 'error' | 'aborted' | null;
}

export interface ToolPermissionDeniedPayload {
    type: 'tool_permission_denied';
    toolUseId: string;
    toolName: string;
}

export type ServerMessage =
    | StreamDeltaPayload
    | ThinkingDeltaPayload
    | ToolUseStartPayload
    | ToolUseInputPayload
    | ToolUseProgressPayload
    | ToolResultPayload
    | CompactStartPayload
    | CompactCompletePayload
    | RateLimitPayload
    | PermissionRequestPayload
    | CostUpdatePayload
    | TaskUpdatePayload
    | AgentSpawnPayload
    | AgentUpdatePayload
    | AgentCompletePayload
    | ElicitationPayload
    | PromptSuggestionPayload
    | BridgeStatusPayload
    | NotificationPayload
    | TeammateMessagePayload
    | McpToolUpdatePayload
    | McpToolProgressPayload
    | SessionRestoredPayload
    | ProtocolErrorPayload
    | MessageCompletePayload
    | PongPayload
    | ErrorPayload
    | CompactEventPayload
    | TokenWarningPayload
    | InterruptAckPayload
    | RunInputQueuedPayload
    | RunInputAppliedPayload
    | RunInputRejectedPayload
    | ModelChangedPayload
    | ModelRoutedPayload
    | PermissionModeChangedPayload
    | CommandResultPayload
    | RewindCompletePayload
    | TokenBudgetNudgePayload
    | SwarmStateUpdatePayload
    | WorkerProgressPayload
    | ToolPermissionDeniedPayload
    | WorkflowPhaseUpdatePayload
    | AssistantSegmentCompletePayload
    | SystemMessagePayload
    | TaskBoundaryPayload;

// ==================== 工具相关类型 ====================

/** 工具结果 — 对齐 §3.3 Java record ToolResult */
export interface ToolResult {
    content: string;
    isError: boolean;
    metadata?: Record<string, unknown>;
}

/** Generic authoritative resource returned by a tool for deterministic UI rendering. */
export interface ExternalResourceResult {
    schema: 'external-resource/v1';
    kind: 'download';
    provider: string;
    artifactId?: string;
    url: string;
    label: string;
    size: number;
    sha256: string;
    objectKey: string;
    mimeType: string;
    permanentlyPublic: boolean;
    downloadExpected: boolean;
}

/** 工具调用状态 — MessageStore 内部状态 */
export interface ToolCallState {
    toolName: string;
    input: unknown;
    status: 'pending' | 'running' | 'completed' | 'error' | 'permission_needed';
    /** 非 tool_result 路径的失败原因（如 run_failed/error 事件终止 run 时写入） */
    error?: string;
    result?: ToolResult;
    progress?: string;
    progressHistory?: string[];
    startTime: number;
    duration?: number;
}

// ==================== 通知类型 ====================

export type NotificationPriority = 'low' | 'normal' | 'high' | 'urgent';

export interface NotificationItem {
    key: string;
    level: 'info' | 'success' | 'warning' | 'error';
    message: string;
    priority: NotificationPriority;
    timeout: number;
    createdAt: number;
    /** §10.7-②：错误 Toast 的可执行重试动作（有则渲染"重试"主钮） */
    onRetry?: () => void;
}

// ==================== 收件箱消息 ====================

export interface InboxMessage {
    id: string;
    fromId: string;
    content: string;
    timestamp: number;
    read: boolean;
}

// ==================== MCP 工具 ====================

export interface McpTool {
    name: string;
    description: string;
    inputSchema: Record<string, unknown>;
    serverId: string;
}

// ==================== MCP Prompt 类型 ====================

/** MCP Prompt 参数定义 */
export interface McpPromptArgument {
    name: string;
    description: string;
    required: boolean;
}

/** MCP Prompt 模板定义 */
export interface McpPrompt {
    name: string;
    description: string;
    serverName: string;
    arguments: McpPromptArgument[];
}

/** MCP Prompt 执行结果 */
export interface McpPromptExecuteResult {
    success: boolean;
    serverName: string;
    promptName: string;
    messages?: Array<{ role: string; content: string }>;
    error?: string;
    details?: string[];
}

// ==================== MCP 资源 ====================

/** MCP 资源定义 — 对齐后端 McpServerConnection.McpResourceDefinition */
export interface McpResource {
    uri: string;
    name: string;
    description: string;
    mimeType: string;
    serverName: string;
}

/** MCP 资源内容 — 对齐 GET /api/mcp/resources/read 响应 */
export interface McpResourceContent {
    uri: string;
    serverName: string;
    content: string;
}

/** MCP Prompt 定义 — 对齐后端 McpServerConnection.McpPromptDefinition */
export interface McpPrompt {
    name: string;
    description: string;
    serverName: string;
    arguments: McpPromptArgument[];
}

/** MCP Prompt 参数 */
export interface McpPromptArgument {
    name: string;
    description: string;
    required: boolean;
}

// ==================== AI 反向提问 ====================

export interface ElicitationRequest {
    requestId: string;
    interactionId?: string;
    version?: number;
    question: string;
    options: unknown;
    multiSelect?: boolean;
    decisionDeadlineAt?: number;
}

// ==================== 提示建议 ====================

export interface PromptSuggestion {
    text: string;
    promptId: string;
    shownAt: number | null;
    acceptedAt: number | null;
    generationRequestId: string;
}

// ==================== 任务状态 ====================

export interface TaskState {
    taskId: string;
    status: 'pending' | 'running' | 'completed' | 'failed' | 'cancelled';
    progress?: unknown;
    result?: unknown;
    isCoordinator?: boolean;
    agentName?: string;
    agentType?: string;
    parentTaskId?: string;
    createdAt: number;
}

// ==================== 桥接 ====================

export interface BridgeHandle {
    sessionId: string;
    url: string;
    status: 'connected' | 'disconnected' | 'reconnecting';
}

export interface BridgeConfig {
    url: string;
    authToken: string;
    reconnectDelay?: number;
}

// ==================== 附件 ====================

export interface Attachment {
    type: 'file' | 'image' | 'url';
    name: string;
    base64Data?: string;
    mediaType?: string;
    path?: string;
    url?: string;
}

// ==================== 权限相关 ====================

export const PERMISSION_MODES = [
    'default',
    'plan',
    'accept_edits',
    'dont_ask',
    'auto_approve',
] as const;
export type PermissionMode = typeof PERMISSION_MODES[number];
export function isPermissionMode(value: unknown): value is PermissionMode {
    return typeof value === 'string'
        && (PERMISSION_MODES as readonly string[]).includes(value);
}
export type PermissionRememberScope = 'run' | 'session' | 'workspace';

export interface PermissionDecision {
    toolUseId: string;
    decision: 'allow' | 'deny';
    remember?: boolean;
    scope?: string;
    optionId: string;
    operationHash: string;
    deliveryGeneration: number;
}

export interface DenialTrackingState {
    consecutiveDenials: number;
    totalDenials: number;
}

export interface PermissionRequest {
    interactionId?: string;
    version?: number;
    deliveryGeneration?: number;
    toolUseId: string;
    toolName: string;
    input: Record<string, unknown>;
    riskLevel: 'low' | 'medium' | 'high';
    reason: string;
    source?: 'subagent' | string;
    childSessionId?: string;
    actorRunId?: string;
    actorType?: 'direct' | 'descendant' | string;
    decisionDeadlineAt?: number;
    scopeOptions?: PermissionRememberScope[];
    rememberScopeDescription?: string;
    operationHash?: string;
    options?: Array<{
        optionId: string;
        decision: 'allow' | 'deny';
        scope: 'once' | PermissionRememberScope;
    }>;
}

// ==================== 配置相关 ====================

/** 星舰 HUD 主题专属特效开关（仅 mode='spaceship' 时生效） */
export interface SpaceshipFxConfig {
    /** 电影级视觉：雷达/框架/刻度尺等装饰层 */
    cinematic: boolean;
    /** 事件特效：TOKEN 警告/开机自检/DRIFT 同步 */
    eventFx: boolean;
    /** 动效档：full 完整 / reduced 精简 / off 关闭 */
    motion: 'full' | 'reduced' | 'off';
}

/** 大闹天宫重彩戏曲风主题专属特效开关（仅 mode='ink-havoc'/'ink-havoc-night' 时生效） */
export interface InkHavocFxConfig {
    /** 浓郁档：描金纹样/角标装饰层显现（html class fx-ink-rich） */
    cinematic: boolean;
    /** 动效档：full 完整 / reduced 精简 / off 关闭（语义复用星舰三档） */
    motion: 'full' | 'reduced' | 'off';
    /** 闭关模式：装饰层全部退场专注书写（html class ink-retreat；功能反馈保留） */
    retreat: boolean;
}

/** 果冻主题专属特效开关（仅 mode='jelly' 时生效） */
export interface JellyFxConfig {
    /** 浓郁档：Q 弹与金箔装饰拉满（html class fx-jelly-rich）；克制档=配色+质感无弹动 */
    cinematic: boolean;
    /** 动效档：full 完整 / reduced 精简 / off 关闭（语义复用星舰三档） */
    motion: 'full' | 'reduced' | 'off';
}

export interface ThemeConfig {
    mode: 'light' | 'dark' | 'glass' | 'spaceship' | 'ink-havoc' | 'ink-havoc-night' | 'jelly' | 'spider' | 'galaxy';
    accentColor: string;
    fontSize?: string;
    fontFamily?: string;
    borderRadius?: string;
    spaceshipFx?: SpaceshipFxConfig;
    inkHavocFx?: InkHavocFxConfig;
    jellyFx?: JellyFxConfig;
}

export interface OutputStyleDef {
    name: string;
    description: string;
    keepCodingInstructions: boolean;
    content: string;
}

export interface Config {
    theme: ThemeConfig;
    locale: string;
    autoCompact: { enabled: boolean; threshold: number };
    verbose: boolean;
    expandedView: boolean;
    outputStyle: { availableStyles: OutputStyleDef[]; activeStyleName: string | null };
    defaultModel: string;
}

// ==================== 命令 ====================

/** Slash 命令定义 — 对齐 §8.2.6a CommandPalette */
export interface Command {
    name: string;
    description: string;
    group?: string;
    hidden?: boolean;
    /** Canonical Skill identity; name remains the user-facing command label. */
    skillId?: string;
}

/** 输入提交事件 — 对齐 §8.2.6a.7 SubmitEvent */
export interface SubmitEvent {
    text: string;
    attachments: Attachment[];
    references: Map<string, string>;
    isFastMode: boolean;
    effortLevel?: 'low' | 'medium' | 'high';
}

/** 粘贴图片经后端 OSS 发布后的元信息 */
export interface PublishedPastedImage {
    name: string;
    size: number;
    mediaType: string;
    url: string;
}

/**
 * 粘贴图片发布结果:
 * - oss: OSS 已配置，图片已上传并返回可信 URL
 * - base64: OSS 未配置（或状态查询失败），降级为与按钮上传一致的 Base64 直传
 */
export type PastePublishResult =
    | { mode: 'oss'; items: PublishedPastedImage[] }
    | { mode: 'base64' };

export interface FileReferenceCapability {
    mode: 'native_path' | 'oss_upload' | 'unavailable';
    maxFileBytes?: number;
    error?: string;
}

export interface PublishedLocalFile {
    artifactId: string;
    name: string;
    size: number;
    sha256: string;
    url: string;
    mediaType: string;
}

/** native 文件选择器返回的本地路径引用（仅路径元信息，不上传内容） */
export interface PickedLocalFile {
    path: string;
    name: string;
    size: number;
}

/** 本地附件 (含 File 对象，用于上传) */
export interface LocalAttachment {
    id: string;
    name: string;
    size: number;
    type: string;
    file: File;
    /** 图片附件的纯 base64 内容（不含 data:URL 前缀），由 FileReader 异步生成 */
    base64Content?: string;
    /** 浏览器粘贴后由后端直接发布到 OSS 的可信地址。 */
    remoteUrl?: string;
    /** 图片附件的本地预览 URL（URL.createObjectURL 创建，需在移除时 revoke） */
    previewUrl?: string;
}

// ==================== 输入路由目标 ====================

export type InputTarget =
    | { type: 'main' }
    | { type: 'agent'; taskId: string }
    | { type: 'coordinator'; taskId: string };

// ==================== Coordinator 工作流类型 (#41) ====================

export type WorkflowPhaseName = 'Research' | 'Synthesis' | 'Implementation' | 'Verification';
export type WorkflowStatus = 'NOT_STARTED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';

export interface WorkflowPhaseUpdatePayload {
    type: 'workflow_phase_update';
    workflowId: string;
    phaseName: WorkflowPhaseName | '';
    status: WorkflowStatus;
    phaseIndex: number;      // 0-3, -1 when completed
    totalPhases: number;     // 4
    phasePrompt: string;
    objective: string;
}

export interface WorkflowPhaseState {
    name: WorkflowPhaseName;
    index: number;
    status: 'pending' | 'active' | 'completed' | 'skipped';
    prompt: string;
    startTime?: number;
    endTime?: number;
}

export interface WorkflowState {
    workflowId: string;
    objective: string;
    status: WorkflowStatus;
    currentPhaseIndex: number;
    phases: WorkflowPhaseState[];
    startTime: number;
}

// ==================== Coordinator 实时事件流 — 方案 B（55） ====================
// 后端 CoordinatorEventBus 推送到独立 topic /user/queue/coordinator/{sessionId}，
// 包络格式：{ type: 'coordinator_event', ts, uuid, sessionId, workflowId, eventType, payload }

export type CoordinatorEventType = 'phase_transition' | 'mailbox_write' | 'mailbox_broadcast';

export interface CoordinatorEventEnvelope {
    type: 'coordinator_event';
    ts: number;
    uuid: string;
    sessionId: string;
    workflowId: string;
    eventType: CoordinatorEventType;
    payload: Record<string, unknown>;
}

export interface DelegationWarning {
    id: string;
    message: string;
    timestamp: number;
    dismissed: boolean;
}

export interface AgentTask {
    taskId: string;
    agentName: string;
    agentType: string;
    description: string;
    status: 'running' | 'completed' | 'failed';
    progress?: string;
    result?: string;
    startTime: number;
    // Phase 2 新增
    parentTaskId?: string;
    dependencies?: string[];
}

// ==================== Swarm 状态类型 ====================

export interface SwarmInfo {
    swarmId: string;
    teamName: string;
    phase: 'INITIALIZING' | 'RUNNING' | 'IDLE' | 'SHUTTING_DOWN' | 'TERMINATED';
    activeWorkers: number;
    totalWorkers: number;
    completedTasks: number;
    totalTasks: number;
    workers: Record<string, WorkerInfo>;
}

export interface WorkerInfo {
    workerId: string;
    status: 'STARTING' | 'WORKING' | 'IDLE' | 'TERMINATED';
    currentTask: string;
    toolCallCount: number;
    tokenConsumed: number;
    recentToolCalls: string[];
    // Phase 2 新增
    progressPercent: number | null;
    totalSteps: number | null;
    completedSteps: number | null;
    errorMessage: string | null;
    currentStepDescription: string | null;
    terminationReason: 'completed' | 'error' | 'aborted' | null;
}

export interface SwarmLogEntry {
    id: string;
    timestamp: number;
    type: 'worker_start' | 'worker_complete' | 'worker_error' | 'task_assigned' | 'message';
    workerId?: string;
    content: string;
}

/** Server-owned publication result; independent of the OSS download contract. */
export interface SitePublicationResult {
    schema: 'site-publication/v1';
    provider: 'meoo';
    publicationId: string;
    label: string;
    runtime: 'static' | 'image';
    state: 'public_verified' | 'deployed_unverified' | 'failed' | 'unknown';
    projectId?: string;
    projectUrl?: string;
    version?: string;
    url?: string;
    errorCode?: string;
    guidance?: string;
}
