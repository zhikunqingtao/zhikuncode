package com.aicodeassistant.coordinator;

import com.aicodeassistant.config.FeatureFlagService;
import com.aicodeassistant.security.SystemScratchpadPathPolicy;
import com.aicodeassistant.tool.Tool;
import com.aicodeassistant.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * @see CoordinatorWorkflowEngine 四阶段工作流编排引擎
 * @see CoordinatorWorkflow 工作流实例
 * @see WorkflowPhase 工作流阶段定义
 */

/**
 * Coordinator 服务 — 多代理协作模式核心。
 * <p>
 * Coordinator 模式让主 LLM 扮演协调者角色，
 * 通过 AgentTool 委派复杂任务；实际工具可用性由请求定义和权限控制。
 * <p>
 * 激活条件：
 * 1. FeatureFlag COORDINATOR_MODE = true
 * 2. 环境变量 ZHIKUN_COORDINATOR_MODE = '1' (可选，用于运行时切换)
 */
@Service
public class CoordinatorService {

    private static final Logger log = LoggerFactory.getLogger(CoordinatorService.class);

    private final FeatureFlagService featureFlags;
    private final ToolRegistry toolRegistry;
    private final CoordinatorWorkflowEngine workflowEngine;
    private final SystemScratchpadPathPolicy scratchpadPaths;

    /**
     * 运行时环境变量存储 — 替代 System.getenv()/System.setProperty()。
     * <p>
     * 修复原 getenv() vs setProperty() 命名空间不匹配 bug：
     * Java 中 System.getenv() 返回只读 OS 环境变量 Map，
     * System.setProperty() 操作的是 JVM 系统属性，二者完全独立。
     * 使用会话级 ConcurrentHashMap 统一读写，初始化时回退读取 System.getenv()。
     */
    private final ConcurrentHashMap<String, String> runtimeEnv = new ConcurrentHashMap<>();

    /** 进程环境变量查找；生产为 System::getenv，测试可注入以隔离宿主环境。 */
    private final UnaryOperator<String> systemEnv;

    /**
     * 环境参考中省略的工具；只影响提示词里列出的清单，不参与 worker 实际工具过滤。
     * <ul>
     *   <li>Agent、TaskCreate、TeamCreate、TeamDelete、VerifyPlanExecution：
     *       与 SubAgentExecutor.assembleToolPool 对所有子代理禁用的工具保持一致。</li>
     *   <li>SendMessage：general-purpose、explore、plan、verification 的工具池里有它，
     *       但 worker 从未注册为消息目标，发送不会送达（与提示词中的说明一致）。</li>
     *   <li>SyntheticOutput：上述四种角色可以使用，有意不向 coordinator 列出。</li>
     * </ul>
     * guide 角色只有 Glob / Grep / Read / WebFetch / WebSearch，拿不到后两者。
     */
    private static final Set<String> INTERNAL_WORKER_TOOLS = Set.of(
            "Agent", "TaskCreate", "TeamCreate", "TeamDelete", "VerifyPlanExecution",
            "SendMessage", "SyntheticOutput"
    );

    /**
     * 协调相关工具的声明，不是实际请求工具集的过滤器。
     * <p>
     * SendMessage/TaskStop 当前对 worker 不可用——SendMessage 没有可达的送达目标，
     * TaskStop 只管理 TaskCoordinator 登记的任务；待能力接线后恢复声明。
     */
    private static final Set<String> COORDINATOR_ALLOWED_TOOLS = Set.of(
            "Agent", "SyntheticOutput"
    );

    @Autowired
    public CoordinatorService(FeatureFlagService featureFlags,
                              @Lazy ToolRegistry toolRegistry,
                              @Lazy CoordinatorWorkflowEngine workflowEngine,
                              SystemScratchpadPathPolicy scratchpadPaths) {
        this(featureFlags, toolRegistry, workflowEngine, scratchpadPaths, System::getenv);
    }

    /** 测试用：注入进程环境查找，避免宿主 ZHIKUN_COORDINATOR_MODE 影响结果。 */
    CoordinatorService(FeatureFlagService featureFlags,
                       ToolRegistry toolRegistry,
                       CoordinatorWorkflowEngine workflowEngine,
                       SystemScratchpadPathPolicy scratchpadPaths,
                       UnaryOperator<String> systemEnv) {
        this.featureFlags = featureFlags;
        this.toolRegistry = toolRegistry;
        this.workflowEngine = workflowEngine;
        this.scratchpadPaths = scratchpadPaths;
        this.systemEnv = systemEnv;
    }

    /** Backwards-compatible constructor for direct unit construction. */
    public CoordinatorService(FeatureFlagService featureFlags,
                              ToolRegistry toolRegistry,
                              CoordinatorWorkflowEngine workflowEngine) {
        this(featureFlags, toolRegistry, workflowEngine,
                SystemScratchpadPathPolicy.defaultPolicy());
    }

    // ============ 模式检测 ============

    /**
     * 检查是否处于 Coordinator 模式。
     */
    public boolean isCoordinatorMode() {
        return featureFlags.isEnabled("COORDINATOR_MODE")
                && isEnvTruthy(runtimeEnv.getOrDefault(
                        "ZHIKUN_COORDINATOR_MODE",
                        systemEnv.apply("ZHIKUN_COORDINATOR_MODE")));
    }

    /**
     * ERR-2 fix: 检查当前是否处于 Coordinator 顶层模式（非子代理）。
     * 适用于需要区分"协调者"与"工人代理"的场景。
     *
     * @param agentDefinition 当前代理定义，null 表示顶层协调者
     * @return true 仅当 Coordinator 模式启用且当前不是子代理
     */
    public boolean isCoordinatorTopLevel(Object agentDefinition) {
        return isCoordinatorMode() && agentDefinition == null;
    }

    /**
     * 自动检测任务复杂度决定是否建议启用 Coordinator。
     * 基础版：基于用户消息中的关键词启发式判断。
     */
    public boolean shouldSuggestCoordinator(String userMessage) {
        if (!featureFlags.isEnabled("COORDINATOR_MODE")) return false;
        if (userMessage == null) return false;
        String lower = userMessage.toLowerCase();
        int signals = 0;
        if (lower.contains("refactor") || lower.contains("重构")) signals++;
        if (lower.contains("migrate") || lower.contains("迁移")) signals++;
        if (lower.contains("test") && lower.contains("implement")) signals++;
        if (lower.contains("multiple files") || lower.contains("多个文件")) signals++;
        if (lower.contains("parallel") || lower.contains("并行")) signals++;
        if (lower.contains("comprehensive") || lower.contains("全面")) signals++;
        return signals >= 2;
    }

    /**
     * 会话恢复时同步模式。
     *
     * @param sessionMode 存储的会话模式 ("coordinator" | "normal" | null)
     * @return 切换提示消息，或 null 如果无需切换
     */
    public String matchSessionMode(String sessionMode) {
        if (sessionMode == null) return null;
        boolean current = isCoordinatorMode();
        boolean target = "coordinator".equals(sessionMode);
        if (current == target) return null;

        if (target) {
            runtimeEnv.put("ZHIKUN_COORDINATOR_MODE", "1");
        } else {
            runtimeEnv.remove("ZHIKUN_COORDINATOR_MODE");
        }

        return target
                ? "Entered coordinator mode to match resumed session."
                : "Exited coordinator mode to match resumed session.";
    }

    // ============ 工人工具上下文 ============

    /**
     * 构建环境部分工具参考，不保证具体工人可用。
     */
    public Map<String, String> getWorkerToolsContext(String sessionId) {
        if (!isCoordinatorMode()) return Map.of();

        List<String> workerTools = toolRegistry.getEnabledTools(sessionId).stream()
                .map(Tool::getName)
                .filter(name -> !INTERNAL_WORKER_TOOLS.contains(name))
                .sorted()
                .toList();

        String content = "Partial environment tool reference: " + String.join(", ", workerTools)
                + ". Availability for a specific worker depends on its role, actual tool definitions, and permissions.";

        return Map.of("workerToolsContext", content);
    }

    /**
     * 获取协调相关工具声明；不据此过滤实际请求工具集或授予权限。
     */
    public Set<String> getCoordinatorAllowedTools() {
        return COORDINATOR_ALLOWED_TOOLS;
    }

    // ============ 四阶段工作流集成 ============

    /**
     * 使用四阶段工作流引擎执行复杂任务。
     * <p>
     * 创建并启动 Research → Synthesis → Implementation → Verification 工作流。
     * 通过 SwarmService 委派各阶段的实际工作给 Worker。
     *
     * @param sessionId 会话 ID
     * @param objective 任务目标描述
     * @return CoordinatorWorkflow 工作流实例
     */
    public CoordinatorWorkflow executeWithWorkflow(String sessionId, String objective) {
        if (!isCoordinatorMode()) {
            log.warn("executeWithWorkflow called but Coordinator mode is not enabled");
            return null;
        }
        return workflowEngine.executeWorkflow(sessionId, objective);
    }

    /**
     * 推进当前会话的工作流到下一阶段。
     *
     * @param sessionId     会话 ID
     * @param resultSummary 当前阶段结果摘要
     * @return 下一阶段，若已完成返回 null
     */
    public WorkflowPhase advanceWorkflow(String sessionId, String resultSummary) {
        return workflowEngine.advanceWorkflow(sessionId, resultSummary);
    }

    /**
     * 获取当前会话的活跃工作流。
     */
    public CoordinatorWorkflow getActiveWorkflow(String sessionId) {
        return workflowEngine.getActiveWorkflow(sessionId);
    }

    /**
     * 验证 Agent 派发指令质量（"不委派理解"原则）。
     *
     * @param sessionId   会话 ID
     * @param phase       当前阶段
     * @param agentPrompt Agent 任务 prompt
     * @return 验证结果
     */
    public CoordinatorWorkflowEngine.ValidationResult validateDelegation(
            String sessionId, WorkflowPhase phase, String agentPrompt) {
        return workflowEngine.validateAndNotify(sessionId, phase, agentPrompt);
    }

    /**
     * 获取工作流引擎（供外部直接访问高级 API）。
     */
    public CoordinatorWorkflowEngine getWorkflowEngine() {
        return workflowEngine;
    }

    // ============ Scratchpad ============

    /**
     * sessionId 白名单：字母/数字/下划线/中划线，长度 1–128。
     * <p>与 {@code SwarmController.TEAM_NAME_PATTERN} 策略对齐：
     * 禁止 {@code ../}、路径分隔符、空白等用于构造路径穿越的字符。
     * 深度防御：即使未来新端点允许 JSON 注入 {@code sessionId}（绕过 Tomcat URI 拦截），
     * 本处白名单仍然决定最终落盘目录安全。
     */
    private static final Pattern SAFE_SESSION_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");

    /**
     * 获取会话的 scratchpad 目录（Worker 间共享文件交换区）。
     * 自动创建，位于 .zhikun/scratchpad/{sessionId}/
     * <p><b>安全（CWE-22）</b>：{@code sessionId} 必须匹配
     * {@link #SAFE_SESSION_ID_PATTERN}，否则回退到 {@code "default"}，
     * 防止 {@code ../} 等路径穿越将目录创建到 workspace 以外。
     */
    public Path getScratchpadDir(String sessionId) {
        String safeSessionId = (sessionId != null && SAFE_SESSION_ID_PATTERN.matcher(sessionId).matches())
                ? sessionId
                : "default";
        if (sessionId != null && !safeSessionId.equals(sessionId)) {
            log.warn("getScratchpadDir: rejected unsafe sessionId (path traversal prevention), falling back to 'default'");
        }
        Path dir = scratchpadPaths.resolveChild(safeSessionId);
        try {
            Files.createDirectories(dir);
            if (!scratchpadPaths.contains(dir)) {
                throw new SecurityException("Scratchpad root changed while creating " + dir);
            }
            return dir.toRealPath();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to create scratchpad dir: " + dir, e);
        }
    }

    // ============ 辅助方法 ============

    private boolean isEnvTruthy(String value) {
        return "1".equals(value) || "true".equalsIgnoreCase(value);
    }
}
