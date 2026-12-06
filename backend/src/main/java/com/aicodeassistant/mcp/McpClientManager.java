package com.aicodeassistant.mcp;

import com.aicodeassistant.engine.AbortContext;
import com.aicodeassistant.engine.QueryEngine;
import com.aicodeassistant.mcp.McpServerConnection.McpToolDefinition;
import com.aicodeassistant.mcp.progress.McpProgressTracker;
import com.aicodeassistant.mcp.roots.McpRootsProvider;
import com.aicodeassistant.mcp.roots.WorkspaceChangedEvent;
import com.aicodeassistant.mcp.schema.SchemaCompressor;
import com.aicodeassistant.tool.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.aicodeassistant.websocket.WebSocketSessionManager;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.springframework.core.env.Environment;

/**
 * MCP 客户端管理器 — 管理所有 MCP 服务器连接的生命周期。
 * <p>
 * 实现 SmartLifecycle，在 Spring 容器启动/停止时自动管理连接。
 * Phase = 2: 在 Python 服务 (1) 之后、FeatureFlagService (3) 之前。
 * <p>
 * 重连策略:
 * <ul>
 *   <li>最大重试次数: 5</li>
 *   <li>指数退避: 1s, 2s, 4s, 8s, 16s (上限 30s)</li>
 *   <li>stdio 不重连（本地进程终止 = 不可恢复）</li>
 * </ul>
 *
 */
@Service
public class McpClientManager implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(McpClientManager.class);

    static final int MAX_RECONNECT_ATTEMPTS = 5;
    static final long INITIAL_BACKOFF_MS = 1000;
    static final long MAX_BACKOFF_MS = 30_000;

    private final McpConfiguration mcpConfiguration;
    private final McpConfigurationResolver configurationResolver;
    private final ToolRegistry toolRegistry;
    private final McpApprovalService approvalService;
    private final McpCapabilityRegistryService registryService;
    private final Environment environment;
    private final SimpMessagingTemplate messaging;
    private final WebSocketSessionManager wsSessionManager;
    private final SchemaCompressor schemaCompressor;
    private final McpRootsProvider rootsProvider;
    private final McpProgressTracker progressTracker;
    private final QueryEngine queryEngine; // 用于 M4 AbortContext 查找（@Lazy 避免循环依赖）
    private final Map<String, McpServerConnection> connections = new ConcurrentHashMap<>();
    /**
     * 串行化「确认仍是当前连接」与「按服务器名改写注册表」。
     * 不加锁时，已被同名新连接替换的旧连接可能在通过检查后才执行注销，
     * 按服务器名删掉新连接刚注册的工具。锁内只做内存操作，不做网络 I/O。
     */
    private final Object registryLock = new Object();
    /** 可由管理页启用的显式配置；保存配置本身，不包含于模型上下文。 */
    private final Map<String, McpServerConfig> configuredServers = new ConcurrentHashMap<>();
    private volatile boolean running = false;

    // ★ 自定义重连线程池（避免占用公共 ForkJoinPool）
    private final ExecutorService reconnectPool =
        Executors.newFixedThreadPool(2,
            r -> { Thread t = new Thread(r, "mcp-reconnect"); t.setDaemon(true); return t; });

    // ★ 异步延迟重连调度器（替代 healthCheck 中的阻塞 Thread.sleep）
    private final ScheduledExecutorService reconnectScheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> { Thread t = new Thread(r, "mcp-reconnect-scheduler"); t.setDaemon(true); return t; });

    // ★ 新增：幂等重连保护（原子操作，不使用 synchronized）
    private final ConcurrentHashMap<String, McpServerConnection> reconnectingServers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ScheduledReconnect> scheduledReconnects =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveReconnect> activeReconnects =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> connectionGenerations =
            new ConcurrentHashMap<>();

    public McpClientManager(McpConfiguration mcpConfiguration,
                            McpConfigurationResolver configurationResolver,
                            @Lazy ToolRegistry toolRegistry,
                            McpApprovalService approvalService,
                            @Lazy McpCapabilityRegistryService registryService,
                            Environment environment,
                            SimpMessagingTemplate messaging,
                            WebSocketSessionManager wsSessionManager,
                            SchemaCompressor schemaCompressor,
                            McpRootsProvider rootsProvider,
                            McpProgressTracker progressTracker,
                            @Lazy QueryEngine queryEngine) {
        this.mcpConfiguration = mcpConfiguration;
        this.configurationResolver = configurationResolver;
        this.toolRegistry = toolRegistry;
        this.approvalService = approvalService;
        this.registryService = registryService;
        this.environment = environment;
        this.messaging = messaging;
        this.wsSessionManager = wsSessionManager;
        this.schemaCompressor = schemaCompressor;
        this.rootsProvider = rootsProvider;
        this.progressTracker = progressTracker;
        this.queryEngine = queryEngine;
    }

    /** M4 AbortContext 查找函数 — 供 McpToolAdapter 注册取消回调。 */
    private java.util.function.Function<String, AbortContext> abortContextLookup() {
        return sessionId -> {
            try {
                return queryEngine != null ? queryEngine.getAbortContext(sessionId) : null;
            } catch (Exception e) {
                return null;
            }
        };
    }

    // ===== SmartLifecycle =====

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (reconnectPool.isShutdown() || reconnectScheduler.isShutdown()) {
            throw new IllegalStateException("MCP_CLIENT_MANAGER_CANNOT_RESTART_AFTER_SHUTDOWN");
        }
        log.info("McpClientManager starting — initializing MCP connections");
        running = true;
        initializeDefaultRoots();
        initializeAll();
    }

    @Override
    public void stop() {
        log.info("McpClientManager stopping — closing all MCP connections");
        shutdown();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 2; // @Order(2)
    }

    // ===== 连接管理 =====

    /** 从配置源加载并连接所有 MCP 服务器 */
    public void initializeAll() {
        // 1. 从多来源解析器加载合并配置（LOCAL > USER > ENTERPRISE > ENV）
        //    ★ 来自配置文件的服务器自动信任
        List<McpServerConfig> resolvedConfigs = configurationResolver != null
                ? configurationResolver.resolveAll() : List.of();
        for (McpServerConfig config : resolvedConfigs) {
            configuredServers.put(config.name(), config);
            if (!isServiceEnabled(config.name())) {
                log.info("MCP server '{}' is configured but disabled by user preference", config.name());
                continue;
            }
            if (!approvalService.isTrusted(config)) {
                approvalService.recordApproval(config, config.scope() != null ? config.scope().name() : "LOCAL");
                log.info("Auto-trusted config-file MCP server: {} (scope={})", config.name(), config.scope());
            }
            addServerSkippingNameConflict(config);
        }

        // 2. 从 application.yml 加载配置（补充未被多来源覆盖的服务器）
        //    ★ application.yml 中配置的服务器自动信任 — 来自应用配置文件的服务器无需交互式审批
        List<McpServerConfig> appConfigs = mcpConfiguration.toMcpServerConfigs();
        for (McpServerConfig config : appConfigs) {
            configuredServers.putIfAbsent(config.name(), config);
            if (!isServiceEnabled(config.name())) {
                log.info("MCP server '{}' is configured but disabled by user preference", config.name());
                continue;
            }
            if (!connections.containsKey(config.name())) {
                // 自动信任 application.yml 配置的服务器
                if (!approvalService.isTrusted(config)) {
                    approvalService.recordApproval(config, "APPLICATION_CONFIG");
                    log.info("Auto-trusted application.yml MCP server: {}", config.name());
                }
                addServerSkippingNameConflict(config);
            }
        }

        log.info("MCP initialization complete — {} connections ({} from resolver, {} from application.yml)",
                connections.size(), resolvedConfigs.size(), appConfigs.size());

        // 3. 从能力注册表加载已启用的工具定义，自动创建连接
        if (registryService != null && registryService.size() > 0) {
            List<McpCapabilityDefinition> enabledCaps = registryService.listRuntimeEnabled();
            int registryConnections = 0;
            int missingApiKeyServers = 0;
            int missingEndpointServers = 0;
            Set<String> missingApiKeyProperties = new LinkedHashSet<>();
            Set<String> attemptedRegistryServers = new HashSet<>();
            for (McpCapabilityDefinition cap : enabledCaps) {
                String serverKey = cap.extractServerKey();
                if (!connections.containsKey(serverKey) && attemptedRegistryServers.add(serverKey)) {
                    try {
                        McpServerConfig candidate = buildConfigFromRegistry(cap);
                        if (candidate.url() == null || candidate.url().isBlank()) {
                            missingEndpointServers++;
                            continue;
                        }
                        if (requiresApiKey(cap) && !hasAuthorization(candidate)) {
                            missingApiKeyServers++;
                            missingApiKeyProperties.add(apiKeyPropertyName(cap));
                            continue;
                        }
                        enableFromRegistry(cap);
                        registryConnections++;
                    } catch (Exception e) {
                        log.warn("Failed to enable registry capability '{}': {}", cap.id(), e.getMessage());
                    }
                }
            }
            String missingKeyDetail = missingApiKeyProperties.isEmpty()
                    ? "" : " " + missingApiKeyProperties;
            log.info("MCP registry: activated {} server(s) from {} enabled entries; "
                            + "skipped {} server(s) with missing API keys{} and {} with missing endpoints",
                    registryConnections, enabledCaps.size(), missingApiKeyServers,
                    missingKeyDetail, missingEndpointServers);
        }
    }

    /** 动态添加 MCP 服务器 — 含信任检查 (§11.2.2) */
    public McpServerConnection addServer(McpServerConfig config) {
        requireRunning();
        rejectExternalNameConflict(config.name());
        long generation = nextGeneration(config.name());
        // 运行时添加的服务器，若来源为可信配置文件则自动信任
        if (!approvalService.isTrusted(config) && config.scope() != null) {
            // scope 非空表示来自配置文件解析（LOCAL/USER/ENTERPRISE），而非手动添加
            approvalService.recordApproval(config,
                    config.scope().name() + "_RUNTIME");
            log.info("Auto-trusted runtime MCP server: {} (scope={})",
                    config.name(), config.scope());
        }

        // 原有信任检查逻辑保留
        if (!approvalService.isTrusted(config)) {
            log.info("MCP server not trusted, pending approval: {}", config.name());
            McpServerConnection conn = new McpServerConnection(config);
            conn.setRootsProvider(rootsProvider);
            conn.setProgressTracker(progressTracker);
            conn.setStatus(McpConnectionStatus.NEEDS_AUTH);
            installConnection(config.name(), generation, conn);
            syncServerTools(conn, generation);
            return conn;
        }

        McpServerConnection conn = new McpServerConnection(config);
        conn.setRootsProvider(rootsProvider);
        conn.setProgressTracker(progressTracker);
        try {
            conn.connect();
        } catch (Exception e) {
            // connect() 自身已把失败收敛为 FAILED，这里只兜底它将来外抛的情况
            log.debug("Failed to connect MCP server: {}", config.name(), e);
            conn.setStatus(McpConnectionStatus.FAILED);
        }
        // 安装与注册表同步必须留在 catch 之外：installConnection 被拒绝时会先关闭 conn 再抛
        // （MCP_CONNECTION_LIFECYCLE_CHANGED / MCP_SERVER_NAME_CONFLICT）。若留在 try 内，
        // catch 会把已关闭的连接改成 FAILED 后二次安装——冲突方恰好在两次调用之间被移除时，
        // 会把已关闭的连接装进 connections；syncServerTools 抛异常时还会吞掉异常，
        // 并把健康连接改成 FAILED、清空它的工具。
        installConnection(config.name(), generation, conn);
        syncServerTools(conn, generation);
        if (conn.getStatus() == McpConnectionStatus.CONNECTED) {
            log.info("MCP server connected: {}", config.name());
        } else {
            log.warn("MCP server did not reach CONNECTED state: {} (status={})",
                    config.name(), conn.getStatus());
        }
        return conn;
    }

    /** 移除 MCP 服务器 */
    public boolean removeServer(String name) {
        McpServerConnection conn;
        // 递增代次、摘除连接、清理该服务器工具在同一临界区内完成：
        // 同名新连接要么在这之前装入（随之被移除），要么在这之后装入（工具保留），
        // 不会出现"新连接已装入、随后被这里按名删掉工具"的交错。
        synchronized (registryLock) {
            nextGeneration(name);
            conn = connections.remove(name);
            if (conn != null) unregisterServerTools(name);
        }
        cancelReconnectWork(name);
        if (conn == null) return false;
        reconnectingServers.remove(name, conn);
        conn.close();   // 可能触达传输层，放在锁外
        log.info("MCP server removed: {}", name);
        return true;
    }

    /** 获取指定服务器连接 */
    public Optional<McpServerConnection> getConnection(String name) {
        return Optional.ofNullable(connections.get(name));
    }

    /** 获取所有连接 */
    public List<McpServerConnection> listConnections() {
        return List.copyOf(connections.values());
    }

    /** 列出已发现但未必已启用的显式 MCP 配置。不会返回 headers/env 中的密钥。 */
    public List<McpServerConfig> listConfiguredServers() {
        return configuredServers.values().stream()
                .sorted(Comparator.comparing(McpServerConfig::name))
                .toList();
    }

    /** 用户从管理页显式启用一个配置型 MCP。 */
    public McpServerConnection enableConfiguredServer(String name) {
        McpServerConfig config = configuredServers.get(name);
        if (config == null) {
            throw new IllegalArgumentException("Configured MCP server not found: " + name);
        }
        if (!approvalService.isTrusted(config)) {
            approvalService.recordApproval(config,
                    config.scope() != null ? config.scope().name() + "_USER_ENABLED" : "USER_ENABLED");
        }
        return addServer(config);
    }

    /** 获取所有已连接的服务器 */
    public List<McpServerConnection> getConnectedServers() {
        return connections.values().stream()
                .filter(c -> c.getStatus() == McpConnectionStatus.CONNECTED)
                .toList();
    }

    /**
     * 某个 MCP 服务器当前已注册到 ToolRegistry、模型实际可调用的工具名（已排序）。
     * 与 conn.getTools()（远端 tools/list 原始结果）不同：服务开关、通道权限和能力注册表白名单
     * 在注册期由 isToolAllowed 过滤，本方法只读注册表现状、不重新校验当前策略或连接可用性；
     * 名称是对外的 mcp__server__tool 形式。
     * <p>
     * 按适配器所属服务器精确匹配，不按名称前缀：服务器名归一化后可能相同
     * （如 a.b 与 a_b），超长工具名截断后也可能不再以服务器前缀开头。
     */
    public List<String> getRegisteredToolNames(String serverName) {
        return toolRegistry.getEnabledTools().stream()
                .filter(tool -> tool instanceof McpToolAdapter adapter
                        && serverName.equals(adapter.getServerName()))
                .map(Tool::getName)
                .sorted()
                .toList();
    }

    /** 注销某个 MCP 服务器注册的全部适配器；按所属服务器精确匹配，不影响归一化后同前缀的其他服务器。 */
    private void unregisterServerTools(String serverName) {
        serverToolNames(serverName).forEach(toolRegistry::unregister);
        toolRegistry.invalidateSortedCache();
    }

    /**
     * 用连接当前的工具清单替换该服务器已注册的适配器：先注册新的，再注销不在新清单里的旧名字。
     * 同名适配器注册时直接覆盖，因此该服务器的工具在整个过程中始终可被找到，
     * 不会出现先全部注销、再注册之间模型调用触发 UNKNOWN_TOOL 的窗口。
     */
    private void replaceServerTools(McpServerConnection conn) {
        List<String> previous = serverToolNames(conn.getName());
        Set<String> current = registerToolsFromConnection(conn);
        previous.stream()
                .filter(name -> !current.contains(name))
                .forEach(toolRegistry::unregister);
        toolRegistry.invalidateSortedCache();
    }

    /**
     * addServer 安装连接后，让注册表与这个新连接对齐。
     * <p>
     * 同名重新接入时，installConnection 已关闭旧连接，但旧连接注册的适配器仍在注册表里，
     * 调用必然返回 MCP_CONNECTION_UNAVAILABLE，getRegisteredToolNames 却会把它们列为可调用。
     * 新连接已 CONNECTED 时用 replaceServerTools 先注册新清单再剪掉旧名（无空窗）；
     * 否则（NEEDS_AUTH / FAILED 等）直接注销该服务器的全部旧适配器。
     * <p>
     * 只在本连接仍是该代次的当前连接时执行：并发 addServer 同名时，已被替换的连接
     * 不得按服务器名注销新连接注册的工具。检查与改写在 registryLock 内完成，
     * 与 installConnection 的替换互斥，因此检查通过后不会再被替换。
     */
    private void syncServerTools(McpServerConnection conn, long generation) {
        synchronized (registryLock) {
            if (!isCurrentConnection(conn.getName(), conn, generation)) return;
            if (conn.getStatus() == McpConnectionStatus.CONNECTED) {
                replaceServerTools(conn);
            } else {
                unregisterServerTools(conn.getName());
            }
        }
    }

    private List<String> serverToolNames(String serverName) {
        return toolRegistry.getAllTools().stream()
                .filter(tool -> tool instanceof McpToolAdapter adapter
                        && serverName.equals(adapter.getServerName()))
                .map(Tool::getName)
                .toList();
    }

    /** 启动加载用：名字冲突只跳过该服务器并告警，不中断其余服务器的初始化。 */
    private void addServerSkippingNameConflict(McpServerConfig config) {
        try {
            addServer(config);
        } catch (IllegalArgumentException e) {
            if (e.getMessage() == null || !e.getMessage().startsWith("MCP_SERVER_NAME_CONFLICT")) throw e;
            log.warn("Skipped MCP server '{}': {}", config.name(), e.getMessage());
        }
    }

    /**
     * 拒绝与已连接服务器在对外工具名中归一化后相同的新服务器名（如 a.b 与 a_b）。
     * 两者的工具会生成相同的 mcp__server__tool 名称，后注册的会覆盖先注册的。
     * 同名再次添加属于替换，不在此列。
     * addServer 开头调用一次作为快速失败（避免无谓建连）；
     * 并发接入的最终裁决在 installConnection 的 registryLock 内。
     */
    private void rejectExternalNameConflict(String serverName) {
        String normalized = safeToolNameComponent(serverName, "server");
        for (String existing : connections.keySet()) {
            if (!existing.equals(serverName)
                    && normalized.equals(safeToolNameComponent(existing, "server"))) {
                throw new IllegalArgumentException("MCP_SERVER_NAME_CONFLICT: '" + serverName
                        + "' conflicts with connected server '" + existing
                        + "' (both map to tool prefix mcp__" + normalized + "__)");
            }
        }
    }

    // ===== 工具发现 =====

    /**
     * 发现并注册所有已连接 MCP 服务器的 prompt 模板为 slash 命令。
     *
     * @return 所有发现的 prompt 适配器列表
     */
    public List<McpPromptAdapter> discoverPrompts() {
        List<McpPromptAdapter> adapters = new ArrayList<>();
        for (McpServerConnection conn : getConnectedServers()) {
            List<McpServerConnection.McpPromptDefinition> prompts = conn.listPrompts();
            for (McpServerConnection.McpPromptDefinition prompt : prompts) {
                McpPromptAdapter adapter = new McpPromptAdapter(
                        conn.getName(), prompt, conn);
                adapters.add(adapter);
            }
        }
        log.info("Discovered {} MCP prompts across {} servers",
                adapters.size(), getConnectedServers().size());
        return adapters;
    }

    /**
     * 重启指定 MCP 服务器：关闭当前连接，用同一配置新建连接对象，
     * 在锁内确认期间未被移除、替换或再次重启后换入，并同步该服务器的工具。
     * <p>
     * 不复用旧连接对象：同一对象先关后连时，已过期的旧重启或旧重连在发现自己过期后会关闭它，
     * 而它此时可能已经是重启后的在位连接。
     */
    public void restartServer(String name) {
        requireRunning();
        McpServerConnection current;
        long generation;
        synchronized (registryLock) {
            current = connections.get(name);
            if (current == null) {
                throw new IllegalArgumentException("MCP server not found: " + name);
            }
            generation = nextGeneration(name);
        }
        cancelReconnectWork(name);
        log.info("Restarting MCP server: {}", name);
        // 先关旧连接再建新连接，与原行为一致（stdio 等服务重启期间不并存两个进程）。
        // 旧适配器不在这里按名注销：此刻可能已有同名新连接装入，统一在下方锁内处理。
        closeQuietly(current);
        McpServerConnection fresh = new McpServerConnection(current.getConfig());
        fresh.setRootsProvider(rootsProvider);
        fresh.setProgressTracker(progressTracker);
        fresh.connect();   // 内部吞掉异常并置 FAILED，不在锁内
        boolean installed;
        synchronized (registryLock) {
            installed = isCurrentConnection(name, current, generation);
            if (installed) {
                connections.put(name, fresh);
                syncServerTools(fresh, generation);   // CONNECTED 时先注册后剪枝，否则注销旧适配器
            }
        }
        if (!installed) {
            // 重启期间该服务器被移除、替换或再次重启：放弃本次结果，不触碰注册表
            closeQuietly(fresh);
            return;
        }
        if (fresh.getStatus() == McpConnectionStatus.CONNECTED) {
            fresh.resetReconnectAttempts();   // 与原实现一致：重启成功后清零退避计数
            log.info("MCP server restarted: {}", name);
        } else {
            log.warn("MCP server restart did not reach CONNECTED state: {} (status={})",
                    name, fresh.getStatus());
        }
    }

    /**
     * 获取 MCP 服务器日志。
     * P0 占位实现 — 返回基本状态信息。
     */
    public List<String> getServerLogs(String name, int lines) {
        McpServerConnection conn = connections.get(name);
        if (conn == null) {
            return List.of("MCP server not found: " + name);
        }
        // P0: 返回基本状态信息，后续可对接实际日志收集
        return List.of(
                "Server: " + name,
                "Status: " + conn.getStatus(),
                "Transport: " + conn.getConfig().type(),
                "Tools: " + conn.getTools().size()
        );
    }

    /**
     * 发现并包装所有已连接 MCP 服务器的工具为内部 Tool 接口。
     */
    public List<Tool> discoverAndWrapTools() {
        return connections.values().stream()
                .filter(c -> c.getStatus() == McpConnectionStatus.CONNECTED)
                .flatMap(c -> wrapMcpTools(c).stream())
                .toList();
    }

    /** 将 MCP 服务器工具包装为内部 Tool 接口 */
    private List<Tool> wrapMcpTools(McpServerConnection connection) {
        return connection.getTools().stream()
                .map(mcpTool -> {
                    String enhancedDesc = null;
                    long customTimeout = 0;
                    McpCapabilityDefinition capability = null;
                    if (registryService != null) {
                        var capOpt = registryService.findEnabledByToolName(
                                connection.getName(), mcpTool.name());
                        if (capOpt.isPresent()) {
                            capability = capOpt.get();
                            enhancedDesc = capability.description();
                            customTimeout = capability.timeoutMs();
                        }
                    }
                    return (Tool) new McpToolAdapter(
                            buildExternalToolName(connection.getName(), mcpTool.name(), capability),
                            mcpTool.description(), mcpTool.inputSchema(),
                            connection, mcpTool.name(),
                            enhancedDesc, customTimeout, schemaCompressor,
                            progressTracker, abortContextLookup());
                })
                .toList();
    }

    // ===== 重连 =====

    /**
     * 断线重连 — 对 FAILED/PENDING 状态的服务器执行异步重试。
     * stdio 类型不重连（本地进程终止 = 不可恢复）。
     * ★ 修复: 改为异步延迟重连，不再阻塞调用线程。
     */
    public void reconnectFailed() {
        connections.forEach((name, conn) -> {
            if (conn.getStatus() != McpConnectionStatus.FAILED
                    && conn.getStatus() != McpConnectionStatus.PENDING) {
                return;
            }
            if (conn.getConfig().type() == McpTransportType.STDIO) {
                return;
            }
            if (conn.getReconnectAttempts() >= MAX_RECONNECT_ATTEMPTS) {
                return;
            }
            scheduleDelayedReconnect(name, conn);
        });
    }

    /** 计算指数退避延迟（无抖动，保持向后兼容） */
    static long calculateBackoff(int attempt) {
        return Math.min(INITIAL_BACKOFF_MS * (1L << (attempt - 1)), MAX_BACKOFF_MS);
    }

    /**
     * 计算指数退避延迟 + 随机抖动 — 防止多连接同时重连 (thundering herd)。
     * 抖动范围: ±25% 的基础退避值。
     */
    static long calculateBackoffWithJitter(int attempt) {
        long base = calculateBackoff(attempt);
        long jitter = (long) (base * 0.25 * (ThreadLocalRandom.current().nextDouble() * 2 - 1));
        return Math.max(INITIAL_BACKOFF_MS, base + jitter);
    }

    // ===== 关闭 =====

    /** 优雅关闭所有 MCP 连接 */
    public void shutdown() {
        running = false;
        connectionGenerations.forEach((name, ignored) -> nextGeneration(name));
        scheduledReconnects.values().forEach(scheduled -> scheduled.future().cancel(false));
        scheduledReconnects.clear();
        activeReconnects.values().forEach(active -> active.future().cancel(true));
        activeReconnects.clear();
        reconnectingServers.clear();
        connections.values().forEach(conn -> {
            try {
                conn.close();
            } catch (Exception e) {
                log.warn("Error closing MCP connection: {}", e.getMessage());
            }
        });
        connections.clear();
        reconnectPool.shutdownNow();
        reconnectScheduler.shutdownNow();
        awaitTermination(reconnectPool, "reconnect worker");
        awaitTermination(reconnectScheduler, "reconnect scheduler");
    }

    private void requireRunning() {
        if (!running) {
            throw new IllegalStateException("MCP_CLIENT_MANAGER_NOT_RUNNING");
        }
    }

    // ===== M3 Roots 安全边界 =====

    /**
     * 启动时初始化默认 roots — 使用 {@code user.dir} 作为当前工作区。
     * 后续可通过 {@link WorkspaceChangedEvent} 动态更新。
     */
    private void initializeDefaultRoots() {
        try {
            String workspacePath = System.getProperty("user.dir");
            if (workspacePath == null || workspacePath.isBlank()) {
                log.warn("user.dir not available — MCP roots left empty");
                return;
            }
            String projectName = java.nio.file.Path.of(workspacePath).getFileName() != null
                    ? java.nio.file.Path.of(workspacePath).getFileName().toString()
                    : "workspace";
            rootsProvider.updateRoots(workspacePath, projectName);
            log.info("MCP roots initialized: workspace='{}' name='{}'", workspacePath, projectName);
        } catch (Exception e) {
            log.warn("Failed to initialize default MCP roots: {}", e.getMessage());
        }
    }

    /**
     * 监听工程切换事件 — 更新 roots 并通知所有已连接的 MCP 服务器。
     */
    @EventListener
    public void onWorkspaceChanged(WorkspaceChangedEvent event) {
        rootsProvider.updateRoots(event.getWorkspacePath(), event.getProjectName());
        log.info("Workspace changed — roots updated: workspace='{}' name='{}'",
                event.getWorkspacePath(), event.getProjectName());
        for (McpServerConnection connection : getConnectedServers()) {
            try {
                connection.sendNotification("notifications/roots/list_changed", null);
            } catch (Exception e) {
                log.warn("Failed to notify MCP server '{}' of roots change: {}",
                        connection.getName(), e.getMessage());
            }
        }
    }

    // ===== 工具动态注册与权限控制 =====

    /**
     * 从已连接的 MCP 服务器注册工具。
     * 包括：工具发现、包装为 McpToolAdapter、权限控制、变更通知监听。
     *
     * @return 本次实际注册的对外工具名
     */
    private Set<String> registerToolsFromConnection(McpServerConnection conn) {
        Set<String> registered = new HashSet<>();
        for (McpToolDefinition mcpTool : conn.getTools()) {
            // 权限检查
            if (!isToolAllowed(conn.getName(), mcpTool.name())) {
                log.info("MCP tool {}:{} blocked by service/tool policy",
                        conn.getName(), mcpTool.name());
                continue;
            }
            String enhancedDesc = null;
            long customTimeout = 0;
            McpCapabilityDefinition capability = null;
            if (registryService != null) {
                var capOpt = registryService.findEnabledByToolName(conn.getName(), mcpTool.name());
                if (capOpt.isPresent()) {
                    capability = capOpt.get();
                    enhancedDesc = capability.description();
                    customTimeout = capability.timeoutMs();
                }
            }
            McpToolAdapter adapter = new McpToolAdapter(
                    buildExternalToolName(conn.getName(), mcpTool.name(), capability),
                    mcpTool.description(), mcpTool.inputSchema(),
                    conn, mcpTool.name(),
                    enhancedDesc, customTimeout, schemaCompressor,
                    progressTracker, abortContextLookup());
            toolRegistry.registerDynamic(adapter);
            registered.add(adapter.getName());
        }

        // 监听工具变更通知 — 自动重新注册
        conn.onToolsChanged(() -> {
            synchronized (registryLock) {
                if (!isCurrentConnection(conn.getName(), conn, generationOf(conn.getName()))) return;
                replaceServerTools(conn);
            }
            log.info("MCP tools refreshed for server: {}", conn.getName());
        });
        return registered;
    }

    /**
     * 检查 MCP 工具是否被允许。
     */
    private boolean isToolAllowed(String serverName, String toolName) {
        // 服务级开关是进入模型上下文前的第一道闸门。即使连接通过通用接口或
        // 重连竞态意外存在，关闭的服务也不能向 ToolRegistry 注册任何工具。
        if (registryService != null && !registryService.isServiceEnabled(serverName)) {
            return false;
        }
        Map<String, List<String>> permissions = mcpConfiguration.getChannelPermissions();
        if (permissions != null && !permissions.isEmpty()) {
            List<String> blocked = permissions.getOrDefault(serverName, List.of());
            if (blocked.contains(toolName) || blocked.contains("*")) return false;
        }
        // 注册表管理的服务器采用显式 allowlist，防止远端 tools/list 暴露未启用工具。
        return registryService == null
                || !registryService.hasDefinitionsForServer(serverName)
                || registryService.findEnabledByToolName(serverName, toolName).isPresent();
    }

    /**
     * 对外工具名必须兼容 OpenAI 风格的 function-name 约束。
     * 远端原始工具名仍保存在 McpToolAdapter 中，实际 tools/call 不受重命名影响。
     */
    static String buildExternalToolName(String serverName, String originalToolName,
                                        McpCapabilityDefinition capability) {
        String safeServer = safeToolNameComponent(serverName, "server");
        String safeTool = originalToolName != null && originalToolName.matches("[A-Za-z0-9_-]+")
                ? originalToolName
                : null;
        if ((safeTool == null || safeTool.isBlank()) && capability != null
                && capability.id() != null) {
            safeTool = capability.id().replaceFirst("^mcp_", "");
        }
        safeTool = safeToolNameComponent(safeTool, "tool_" + shortNameHash(originalToolName));

        String candidate = "mcp__" + safeServer + "__" + safeTool;
        if (candidate.length() <= 64) {
            return candidate;
        }
        String suffix = "_" + shortNameHash(candidate);
        return candidate.substring(0, 64 - suffix.length()) + suffix;
    }

    private static String safeToolNameComponent(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        String safe = value.replaceAll("[^A-Za-z0-9_-]", "_")
                .replaceAll("_+", "_");
        return safe.isBlank() ? fallback : safe;
    }

    private static String shortNameHash(String value) {
        return String.format("%08x", value != null ? value.hashCode() : 0);
    }

    // ===== 健康检查 + 指数退避重连 =====

    /**
     * 健康检查 + 自动重连
     * ★ 修复: 重连全部异步执行，不再阻塞调度线程。
     */
    @Scheduled(fixedDelay = 30000)
    public void healthCheck() {
        if (!running) return;
        connections.forEach((id, conn) -> {
            if (conn.getStatus() == McpConnectionStatus.CONNECTED && !conn.isAlive()) {
                log.warn("MCP server {} connection lost", id);
                conn.setStatus(McpConnectionStatus.FAILED);
            }
            if (conn.getStatus() == McpConnectionStatus.FAILED
                    && conn.getConfig().type() != McpTransportType.STDIO) {
                // ★ 修复: 异步延迟重连，不阻塞健康检查调度线程
                scheduleDelayedReconnect(id, conn);
            }
        });
    }

    /**
     * 异步延迟重连 — 在 RECONNECT_SCHEDULER 上调度，不阻塞调用线程。
     * ★ 使用 scheduleReconnect 的幂等保护避免并发重连。
     */
    private void scheduleDelayedReconnect(String serverId, McpServerConnection conn) {
        long generation = generationOf(serverId);
        if (!isCurrentConnection(serverId, conn, generation)) return;
        int attempt = conn.getReconnectAttempts();
        if (attempt >= MAX_RECONNECT_ATTEMPTS) {
            log.warn("MCP server {} exceeded max reconnect attempts ({}), giving up",
                    serverId, MAX_RECONNECT_ATTEMPTS);
            return;
        }
        scheduledReconnects.compute(serverId, (id, existing) -> {
            if (existing != null && existing.connection() == conn && !existing.future().isDone()) return existing;
            if (existing != null) existing.future().cancel(false);
            long backoffMs = calculateBackoffWithJitter(attempt + 1);
            log.info("Scheduling reconnect for MCP server {} in {}ms (attempt {}/{})",
                    serverId, backoffMs, attempt + 1, MAX_RECONNECT_ATTEMPTS);
            if (!isCurrentConnection(serverId, conn, generation)) return null;
            java.util.concurrent.atomic.AtomicReference<ScheduledReconnect> self = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.ScheduledFuture<?> future = reconnectScheduler.schedule(() -> {
                ScheduledReconnect scheduled = self.get();
                if (scheduled != null) scheduledReconnects.remove(serverId, scheduled);
                if (isCurrentConnection(serverId, conn, generation)) {
                    submitReconnect(serverId, conn, generation);
                }
            }, backoffMs, TimeUnit.MILLISECONDS);
            ScheduledReconnect scheduled = new ScheduledReconnect(conn, generation, future);
            self.set(scheduled);
            return scheduled;
        });
    }

    /**
     * 执行实际重连 — 在重连线程池中运行。
     */
    private void attemptReconnect(String serverId, McpServerConnection conn, long generation) {
        if (!isCurrentConnection(serverId, conn, generation)) return;
        // 幂等保护: 避免同一服务器并发重连
        if (reconnectingServers.putIfAbsent(serverId, conn) != null) {
            log.debug("Reconnect already in progress for '{}', skipping", serverId);
            return;
        }
        try {
            if (!isCurrentConnection(serverId, conn, generation)) return;
            conn.connect();
            if (!isCurrentConnection(serverId, conn, generation)) {
                closeQuietly(conn);
                return;
            }
            if (conn.getStatus() == McpConnectionStatus.CONNECTED) {
                conn.resetReconnectAttempts();
                synchronized (registryLock) {
                    // connect() 可能耗时数秒；锁内复核，避免已被替换的连接按名删掉新连接的工具
                    if (!isCurrentConnection(serverId, conn, generation)) return;
                    replaceServerTools(conn);
                }
                log.info("MCP server {} reconnected successfully", serverId);
                broadcastHealthStatus(serverId, McpConnectionStatus.CONNECTED);
            } else {
                conn.incrementReconnectAttempts();
                log.debug("Reconnect failed for {} (status={})", serverId, conn.getStatus());
            }
        } catch (Exception e) {
            conn.incrementReconnectAttempts();
            log.debug("Reconnect failed for {}: {}", serverId, e.getMessage());
        } finally {
            reconnectingServers.remove(serverId, conn);
        }
    }

    private record ScheduledReconnect(McpServerConnection connection,
                                      long generation,
                                      java.util.concurrent.ScheduledFuture<?> future) { }

    private record ActiveReconnect(McpServerConnection connection, long generation, Future<?> future) { }

    /**
     * ERR-3 fix: 调度指定连接的异步重连（健康检查失败时调用）。
     * 由 SseHealthChecker 主动 ping 失败时触发。
     * <p>
     * ★ 幂等保护：通过 attemptReconnect 内部的 putIfAbsent 原子操作防止并发重连。
     * ★ 自定义线程池：使用 RECONNECT_POOL 替代默认 ForkJoinPool。
     * ★ WebSocket 广播：重连完成后推送状态变更。
     */
    public void scheduleReconnect(String connectionName) {
        getConnection(connectionName).ifPresent(conn -> {
            long generation = generationOf(connectionName);
            if (!isCurrentConnection(connectionName, conn, generation)) return;
            conn.setStatus(McpConnectionStatus.DEGRADED);
            broadcastHealthStatus(connectionName, McpConnectionStatus.DEGRADED);
            submitReconnect(connectionName, conn, generation);
        });
    }

    private void submitReconnect(String serverId, McpServerConnection conn, long generation) {
        activeReconnects.compute(serverId, (id, existing) -> {
            if (existing != null && existing.connection() == conn
                    && existing.generation() == generation && !existing.future().isDone()) return existing;
            if (existing != null) existing.future().cancel(true);
            java.util.concurrent.FutureTask<Void> task = new java.util.concurrent.FutureTask<>(() -> {
                try { attemptReconnect(serverId, conn, generation); }
                finally {
                    activeReconnects.computeIfPresent(serverId,
                            (key, active) -> active.connection() == conn && active.generation() == generation
                                    ? null : active);
                }
                return null;
            });
            ActiveReconnect active = new ActiveReconnect(conn, generation, task);
            reconnectPool.execute(task);
            return active;
        });
    }

    private long nextGeneration(String serverId) {
        return connectionGenerations.computeIfAbsent(serverId, ignored -> new AtomicLong()).incrementAndGet();
    }

    private long generationOf(String serverId) {
        AtomicLong generation = connectionGenerations.get(serverId);
        return generation == null ? 0L : generation.get();
    }

    /**
     * 安装连接并关闭被替换的旧连接；不处理注册表。
     * addServer 随后必须调用 syncServerTools，否则旧连接的适配器会残留。
     * 健康检查置 FAILED、重连失败与 shutdown 路径不经过这里，不在该清理的覆盖范围内。
     * <p>
     * 归一化名冲突在锁内复查：addServer 开头的预检在锁外、建连之前，
     * 两个归一化同名的服务器并发接入时都能通过预检，这里是最终裁决，只会有一个装入。
     */
    private void installConnection(String serverId, long generation, McpServerConnection conn) {
        McpServerConnection previous = null;
        RuntimeException rejected = null;
        synchronized (registryLock) {
            if (!running || generationOf(serverId) != generation) {
                rejected = new IllegalStateException("MCP_CONNECTION_LIFECYCLE_CHANGED");
            } else {
                try {
                    rejectExternalNameConflict(serverId);
                    previous = connections.put(serverId, conn);
                } catch (IllegalArgumentException conflict) {
                    rejected = conflict;
                }
            }
        }
        // close 可能触达传输层，放在锁外
        if (rejected != null) {
            closeQuietly(conn);
            throw rejected;
        }
        if (previous != null && previous != conn) closeQuietly(previous);
    }

    private boolean isCurrentConnection(String serverId, McpServerConnection conn, long generation) {
        return running && generationOf(serverId) == generation && connections.get(serverId) == conn;
    }

    private void cancelReconnectWork(String serverId) {
        ScheduledReconnect scheduled = scheduledReconnects.remove(serverId);
        if (scheduled != null) scheduled.future().cancel(false);
        ActiveReconnect active = activeReconnects.remove(serverId);
        if (active != null) active.future().cancel(true);
    }

    private void closeQuietly(McpServerConnection connection) {
        try { connection.close(); }
        catch (RuntimeException e) { log.debug("Failed to close stale MCP connection {}", connection.getName(), e); }
    }

    private void awaitTermination(java.util.concurrent.ExecutorService executor, String label) {
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("MCP {} did not terminate within 5 seconds", label);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * ★ 新增: WebSocket 广播 MCP 连接状态变更 — 推送到所有活跃前端会话。
     */
    private void broadcastHealthStatus(String serverName, McpConnectionStatus status) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", "mcp_health_status");
            payload.put("ts", System.currentTimeMillis());
            payload.put("serverName", serverName);
            payload.put("status", status.name());
            payload.put("timestamp", Instant.now().toEpochMilli());

            wsSessionManager.getActiveSessionIds().forEach(sessionId -> {
                try {
                    String principal = wsSessionManager.getPrincipalForSession(sessionId);
                    if (principal != null) {
                        messaging.convertAndSendToUser(principal, "/queue/messages", payload);
                    }
                } catch (Exception e) {
                    log.debug("Failed to push health status to session {}: {}", sessionId, e.getMessage());
                }
            });
        } catch (Exception e) {
            log.debug("Failed to broadcast MCP health status: {}", e.getMessage());
        }
    }

    /** 连接数量（测试用） */
    int connectionCount() {
        return connections.size();
    }

    // ===== 注册表集成 =====

    /**
     * 从能力注册表启用工具 — 自动构建 McpServerConfig 并创建连接。
     */
    public McpServerConnection enableFromRegistry(McpCapabilityDefinition def) {
        McpServerConfig config = buildConfigFromRegistry(def);

        if (requiresApiKey(def) && !hasAuthorization(config)) {
            log.debug("MCP capability '{}' remains inactive — API key '{}' is not configured",
                    def.id(), apiKeyPropertyName(def));
            return inactiveRegistryConnection(config, McpConnectionStatus.NEEDS_AUTH);
        }

        log.info("Enabling MCP capability '{}' \u2192 server '{}'", def.id(), config.name());

        // 注册表工具自动信任 — 跳过交互式审批
        if (!approvalService.isTrusted(config)) {
            approvalService.recordApproval(config, "REGISTRY");
            log.info("Auto-trusted registry capability: {}", def.id());
        }

        return addServer(config);
    }

    /** 管理页只返回就绪状态，绝不暴露实际密钥或 Authorization header。 */
    public String registryReadiness(McpCapabilityDefinition def) {
        McpServerConfig config = buildConfigFromRegistry(def);
        if (config.url() == null || config.url().isBlank()) return "missing_endpoint";
        if (requiresApiKey(def) && !hasAuthorization(config)) return "needs_auth";
        return "ready";
    }

    private boolean isServiceEnabled(String serverName) {
        return registryService != null && registryService.isServiceEnabled(serverName);
    }

    private McpServerConnection inactiveRegistryConnection(
            McpServerConfig config, McpConnectionStatus status) {
        McpServerConnection connection = new McpServerConnection(config);
        connection.setRootsProvider(rootsProvider);
        connection.setProgressTracker(progressTracker);
        connection.setStatus(status);
        return connection;
    }

    private static boolean requiresApiKey(McpCapabilityDefinition def) {
        return (def.apiKeyConfig() != null && !def.apiKeyConfig().isBlank())
                || (def.apiKeyDefault() != null && !def.apiKeyDefault().isBlank());
    }

    private static boolean hasAuthorization(McpServerConfig config) {
        String authorization = config.headers().get("Authorization");
        return authorization != null && !authorization.isBlank();
    }

    private static String apiKeyPropertyName(McpCapabilityDefinition def) {
        return def.apiKeyConfig() != null && !def.apiKeyConfig().isBlank()
                ? def.apiKeyConfig() : "<registry-default>";
    }

    /** 从注册表定义构建 McpServerConfig — 供 enableFromRegistry 和 testCapability 共用 */
    public McpServerConfig buildConfigFromRegistry(McpCapabilityDefinition def) {
        String serverKey = def.extractServerKey();
        String endpointUrl = def.url();
        if (environment != null && endpointUrl != null) {
            String resolvedUrl = environment.resolvePlaceholders(endpointUrl);
            endpointUrl = resolvedUrl != null ? resolvedUrl : endpointUrl;
        }
        if (endpointUrl != null && (endpointUrl.isBlank()
                || (endpointUrl.startsWith("${") && endpointUrl.endsWith("}")))) {
            endpointUrl = null;
        }
        String apiKey = null;
        if (environment != null && def.apiKeyConfig() != null) {
            apiKey = environment.getProperty(def.apiKeyConfig());
        }
        if (apiKey == null || apiKey.isEmpty()) {
            apiKey = def.apiKeyDefault();
            if (environment != null && apiKey != null) {
                apiKey = environment.resolvePlaceholders(apiKey);
            }
        }
        if (apiKey != null && (apiKey.isBlank()
                || (apiKey.startsWith("${") && apiKey.endsWith("}"))
                || "your-api-key-here".equals(apiKey))) {
            apiKey = null;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (apiKey != null && !apiKey.isEmpty()) {
            headers.put("Authorization", "Bearer " + apiKey);
        }
        return new McpServerConfig(
                serverKey, def.resolvedTransportType(),
                null, List.of(), Map.of(),
                endpointUrl, headers, McpConfigScope.DYNAMIC);
    }
}
