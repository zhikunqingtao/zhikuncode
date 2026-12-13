package com.aicodeassistant.tool.agent;

import com.aicodeassistant.llm.LlmProviderRegistry;
import com.aicodeassistant.tool.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;

/**
 * AgentTool — 子代理系统核心工具。
 * <p>
 * 创建子代理执行独立任务，复用 QueryEngine 核心循环。
 * 子代理继承父代理权限，但工具集受限（禁止 Agent/Team/Task 工具防止递归）。
 * <p>
 * 输入 Schema:
 * <ul>
 *   <li>{@code prompt} (必需) - 子代理任务描述</li>
 *   <li>{@code description} (可选) - 3-5 词任务简述</li>
 *   <li>{@code subagent_type} (可选) - 代理类型: explore/verification/plan/general-purpose/guide</li>
 *   <li>{@code model} (可选) - 模型覆盖: light/standard/premium</li>
 *   <li>{@code run_in_background} (可选) - 后台运行标志</li>
 *   <li>{@code isolation} (可选) - 隔离模式: none/worktree</li>
 * </ul>
 * <p>
 * 并发控制委托给 {@link AgentConcurrencyController}:
 * 全局≤30 / 会话≤10 / 嵌套≤3。
 *
 */
@Component
public class AgentTool implements Tool {

    private static final Logger log = LoggerFactory.getLogger(AgentTool.class);

    /** 单个子代理 5 分钟超时 */
    private static final Duration PER_AGENT_TIMEOUT = Duration.ofMinutes(5);

    private final SubAgentExecutor subAgentExecutor;
    private final LlmProviderRegistry providerRegistry;  // ★ 新增: 动态模型枚举 ★

    public AgentTool(SubAgentExecutor subAgentExecutor,
                     LlmProviderRegistry providerRegistry) {
        this.subAgentExecutor = subAgentExecutor;
        this.providerRegistry = providerRegistry;
    }

    @Override
    public String getName() {
        return "Agent";
    }

    @Override
    public String getDescription() {
        return "Launch a sub-agent to work on a specific task independently. " +
                "The sub-agent has its own conversation with the LLM and can use tools. " +
                "Use this when a task can be broken down into independent subtasks.";
    }

    @Override
    public String prompt() {
        return """
                Launch a new agent to handle complex, multi-step tasks autonomously.
                
                The Agent tool launches specialized agents (subprocesses) that autonomously \
                handle complex tasks. Each agent type has specific capabilities and tools \
                available to it.
                
                When NOT to use the Agent tool:
                - If you want to read a specific file path, use the Read tool or Glob tool \
                instead, to find the match more quickly
                - If you are searching for a specific class definition like "class Foo", use \
                the Glob tool instead, to find the match more quickly
                - If you are searching for code within a specific file or set of 2-3 files, \
                use the Read tool instead, to find the match more quickly
                - Other tasks that are not related to the agent descriptions above
                
                Usage notes:
                - Always include a short description (3-5 words) summarizing what the agent will do
                - Launch multiple agents concurrently whenever possible, to maximize performance; \
                to do that, use a single message with multiple tool uses
                - A foreground agent returns a single message back to you when it is done. The result \
                returned by the agent is not visible to the user. To show the user the result, \
                you should send a text message back to the user with a concise summary of the result.
                - With `run_in_background: true` the call returns immediately with the agent ID and \
                the path where the result will be saved. That file is written only when the agent \
                finishes, so do not Sleep, poll, or Read it while the agent runs. Continue any independent work; when only waiting remains, give \
                a short progress note and end your turn: completed results are delivered to you \
                automatically. If your next step depends on one agent's result and you have nothing \
                else to do, run it in the foreground instead.
                - Each Agent invocation starts fresh \u2014 provide a complete task description.
                - Treat the agent's output as evidence: check key claims against the goal and verify them before reporting them as fact
                - Clearly tell the agent whether you expect it to write code or just to do \
                research (search, file reads, web fetches, etc.), since it is not aware of \
                the user's intent
                - If the agent description mentions that it should be used proactively, then \
                you should try your best to use it without the user having to ask for it first.
                - If the user specifies that they want you to run agents "in parallel", you MUST \
                send a single message with multiple Agent tool use content blocks.
                - You can optionally set `isolation: "worktree"` to run the agent in a temporary \
                git worktree based on the committed HEAD snapshot; parent uncommitted changes are \
                not copied. Successful work is automatically merged back only after safe delivery \
                checks; failed or uncertain work is retained with recovery locations in the result. \
                Git hook descendants may finish naturally after the foreground command exits; \
                cleanup waits for confirmed termination. Existing permissions still apply.
                
                ## Writing the prompt
                
                Brief the agent like a smart colleague who just walked into the room \u2014 it hasn't \
                seen this conversation, doesn't know what you've tried, doesn't understand why \
                this task matters.
                - Explain what you're trying to accomplish and why.
                - Describe what you've already learned or ruled out.
                - Give enough context about the surrounding problem that the agent can make \
                judgment calls rather than just following a narrow instruction.
                - If you need a short response, say so ("report in under 200 words").
                - Lookups: hand over the exact command. Investigations: hand over the question.
                
                **Never delegate understanding.** Don't write "based on your findings, fix the \
                bug" or "based on the research, implement it." Write prompts that prove you \
                understood: include file paths, line numbers, what specifically to change.
                """;
    }

    @Override
    public Map<String, Object> getInputSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "prompt", Map.of(
                                "type", "string",
                                "description", "Complete task description for the sub-agent"),
                        "description", Map.of(
                                "type", "string",
                                "description", "Short 3-5 word description of the task"),
                        "subagent_type", Map.of(
                                "type", "string",
                                "enum", List.of("explore", "verification", "plan",
                                        "general-purpose", "guide"),
                                "description", "Type of sub-agent to use"),
                        "model", Map.of(
                                "type", "string",
                                "enum", getAvailableModelAliases(),
                                "description", "Model override for the sub-agent. "
                                        + "Use aliases (light/standard/premium) or actual model names."),
                        "run_in_background", Map.of(
                                "type", "boolean",
                                "description", "Run the agent in the background"),
                        "isolation", Map.of(
                                "type", "string",
                                "enum", List.of("none", "worktree"),
                                "description", "Isolation mode for the sub-agent")
                ),
                "required", List.of("prompt")
        );
    }

    @Override
    public String getGroup() {
        return "agent";
    }

    @Override
    public PermissionRequirement getPermissionRequirement() {
        return PermissionRequirement.NONE;  // 子代理继承父代理权限
    }

    @Override
    public ToolResult call(ToolInput input, ToolUseContext context) {
        String prompt = input.getString("prompt");
        String agentType = input.getString("subagent_type", null);
        String model = input.getString("model", null);
        boolean runInBackground = input.getBoolean("run_in_background", false);
        String isolationStr = input.getString("isolation", "none");

        // 解析隔离模式
        SubAgentExecutor.IsolationMode isolation = switch (isolationStr.toLowerCase()) {
            case "worktree" -> SubAgentExecutor.IsolationMode.WORKTREE;
            case "remote" -> SubAgentExecutor.IsolationMode.REMOTE;
            default -> SubAgentExecutor.IsolationMode.NONE;
        };

        // 生成代理 ID
        String agentId = "agent-" + UUID.randomUUID().toString().substring(0, 8);

        log.info("AgentTool creating sub-agent: id={}, type={}, bg={}, isolation={}",
                agentId, agentType, runInBackground, isolation);

        // 构建请求
        SubAgentExecutor.AgentRequest request = new SubAgentExecutor.AgentRequest(
                agentId, prompt, agentType, model, isolation, runInBackground);

        try {
            SubAgentExecutor.AgentResult result;

            if (runInBackground) {
                result = subAgentExecutor.executeAsync(request, context);
                // 异步模式: 返回启动信息，不回显模型提供的 prompt/description。
                // "Output file: <path>" 必须保持独立一行且格式不变：MergePackageService
                // 以首个 ^Output file: 行采集后台代理产物，回执中在它之前只能出现固定文本，
                // 否则模型可控文本可伪造路径行；自动送达关闭时它也是唯一的取回途径。
                // 文件在代理结束后才写入，说明文字明确禁止运行期间 Sleep + Read 轮询。
                return ToolResult.success(
                        "Agent launched in background.\n" +
                        "Agent ID: " + agentId + "\n" +
                        "Status: running. The output file below is written only after the agent " +
                        "finishes; do not Sleep, poll, or Read it meanwhile. Continue independent " +
                        "work, or end your turn with a short progress note so tracked results can " +
                        "be delivered automatically.\n" +
                        "Output file: " + result.outputFile());
            } else {
                result = subAgentExecutor.executeSync(request, context);
                // 根据 Agent 状态返回对应类型的 ToolResult
                return switch (result.status()) {
                    case SubAgentExecutor.AgentResult.STATUS_COMPLETED ->
                            ToolResult.success(result.result() != null
                                    ? result.result()
                                    : "Sub-agent completed without response.");
                    case SubAgentExecutor.AgentResult.STATUS_TIMEOUT ->
                            ToolResult.timedOut("SUBAGENT_DEADLINE_EXCEEDED", result.result(), null, false, ToolResult.EffectState.UNKNOWN);
                    case SubAgentExecutor.AgentResult.STATUS_INTERRUPTED ->
                            ToolResult.cancelled("SUBAGENT_INTERRUPTED",
                                    result.result() != null ? result.result() : "Sub-agent was interrupted.",
                                    ToolResult.EffectState.UNKNOWN);
                    case SubAgentExecutor.AgentResult.STATUS_MAX_TURNS ->
                            ToolResult.internalError("SUBAGENT_MAX_TURNS",
                                    result.result() != null ? result.result() : "Sub-agent reached max turns limit without completing.",
                                    ToolResult.EffectState.UNKNOWN);
                    case SubAgentExecutor.AgentResult.STATUS_FAILED ->
                            ToolResult.internalError("SUBAGENT_EXECUTION_FAILED",
                                    result.result() != null ? result.result() : "Sub-agent execution failed.",
                                    ToolResult.EffectState.UNKNOWN);
                    default ->
                            ToolResult.internalError("SUBAGENT_UNKNOWN_STATUS",
                                    "Unknown agent status: " + result.status() + ". Result: " + result.result(),
                                    ToolResult.EffectState.UNKNOWN);
                };
            }
        } catch (AgentLimitExceededException e) {
            log.warn("Agent limit exceeded: {}", e.getMessage());
            return ToolResult.validationError("SUBAGENT_LIMIT_EXCEEDED", "Agent limit exceeded: " + e.getMessage());
        } catch (Exception e) {
            log.error("AgentTool execution failed: {}", agentId, e);
            return ToolResult.internalError("SUBAGENT_EXECUTION_FAILED", "Agent execution failed: " + e.getMessage(), ToolResult.EffectState.UNKNOWN);
        }
    }

    @Override
    public boolean isHighRisk() {
        return true;
    }

    @Override
    public long getMaxExecutionTimeMs() {
        return 1_800_000L; // 30 minutes for sub-agents
    }

    @Override
    public boolean isReadOnly(ToolInput input) {
        // Agent 可能执行写操作
        return false;
    }

    @Override
    public boolean isConcurrencySafe(ToolInput input) {
        // 子代理有独立的并发控制
        return true;
    }

    /**
     * 获取可用模型别名列表 — 包含内置别名 + 实际可用模型名。
     */
    private List<String> getAvailableModelAliases() {
        List<String> aliases = new ArrayList<>(providerRegistry.getBuiltinAliases());
        try {
            providerRegistry.listAvailableModels().stream()
                    .filter(m -> !aliases.contains(m))
                    .forEach(aliases::add);
        } catch (Exception e) {
            log.debug("Failed to fetch available models, using aliases only: {}", e.getMessage());
        }
        return aliases;
    }
}
