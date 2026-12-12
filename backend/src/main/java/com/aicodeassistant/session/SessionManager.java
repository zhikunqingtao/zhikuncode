package com.aicodeassistant.session;

import com.aicodeassistant.config.database.SqliteConfig;
import com.aicodeassistant.hook.HookService;
import com.aicodeassistant.model.*;
import com.aicodeassistant.run.RunExecutionRegistry;
import com.aicodeassistant.run.RunTerminationCoordinator;
import com.aicodeassistant.state.AppStateStore;
import com.aicodeassistant.tool.agent.BackgroundAgentTracker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import com.aicodeassistant.service.FileStateCache;

/**
 * 会话管理器 — 会话的完整生命周期管理。
 * <p>
 * 功能: 创建/恢复/列表/分页/删除会话，消息持久化。
 * 并发安全: 写入通过 SqliteConfig.executeWrite() 串行化。
 * 持久化: SQLite data.db (§7.1-§7.2)，不使用 JSONL。
 *
 */
@Service
public class SessionManager {

    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final SqliteConfig sqliteConfig;
    private final AppStateStore appStateStore;
    private final HookService hookService;
    private final SessionSnapshotService snapshotService;
    private final BackgroundAgentTracker backgroundAgentTracker;
    private final RunExecutionRegistry runExecutions;
    private final RunTerminationCoordinator runTermination;
    private final TransactionTemplate messageTransaction;

    // ★ FileStateCache — 会话级文件状态缓存 (§11.5.9)
    private final ConcurrentHashMap<String, FileStateCache> fileStateCaches = new ConcurrentHashMap<>();

    public FileStateCache getFileStateCache(String sessionId) {
        return fileStateCaches.computeIfAbsent(sessionId, k -> new FileStateCache());
    }

    public void removeFileStateCache(String sessionId) {
        fileStateCaches.remove(sessionId);
    }

    // ───── 子代理虚拟会话注册 ─────

    /**
     * 注册子代理虚拟会话到 sessions 表 — 解决 artifact_manifests 外键约束。
     * <p>
     * 使用 INSERT OR IGNORE 确保幂等性（重复调用不报错）。
     *
     * @param sessionId       子代理虚拟会话 ID（如 "subagent-xxx" 或 "fork-xxx"）
     * @param workingDir      工作目录
     * @param parentSessionId 父会话 ID（记录到 metadata_json 中）
     */
    public void registerSubAgentSession(String sessionId, String workingDir, String parentSessionId) {
        String now = Instant.now().toString();
        String metadataJson = String.format(
                "{\"type\":\"subagent\",\"parent_session_id\":\"%s\"}", parentSessionId);
        jdbcTemplate.update(
                "INSERT OR IGNORE INTO sessions (id, model, working_dir, status, metadata_json, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                sessionId, "subagent", workingDir, "active", metadataJson, now, now
        );
        log.debug("Registered sub-agent session: {} (parent={})", sessionId, parentSessionId);
    }

    /**
     * 关闭子代理虚拟会话 — 在 finally 块中调用，确保异常终止时也能清理。
     *
     * @param sessionId 子代理虚拟会话 ID
     */
    public void closeSubAgentSession(String sessionId) {
        try {
            String now = Instant.now().toString();
            jdbcTemplate.update(
                    "UPDATE sessions SET status = 'closed', updated_at = ? WHERE id = ?",
                    now, sessionId
            );
            log.debug("Closed sub-agent session: {}", sessionId);
        } catch (Exception e) {
            log.warn("Failed to close sub-agent session {}: {}", sessionId, e.getMessage());
        }
    }

    public SessionManager(@Qualifier("projectJdbcTemplate") JdbcTemplate jdbcTemplate,
                          ObjectMapper objectMapper,
                          SqliteConfig sqliteConfig,
                          AppStateStore appStateStore,
                          HookService hookService,
                          SessionSnapshotService snapshotService,
                          BackgroundAgentTracker backgroundAgentTracker,
                          RunExecutionRegistry runExecutions,
                          @org.springframework.context.annotation.Lazy RunTerminationCoordinator runTermination) {
        this(jdbcTemplate, objectMapper, sqliteConfig, appStateStore, hookService,
                snapshotService, backgroundAgentTracker, runExecutions, runTermination,
                jdbcTemplate.getDataSource() == null ? null
                        : new DataSourceTransactionManager(jdbcTemplate.getDataSource()));
    }

    @Autowired
    public SessionManager(@Qualifier("projectJdbcTemplate") JdbcTemplate jdbcTemplate,
                          ObjectMapper objectMapper,
                          SqliteConfig sqliteConfig,
                          AppStateStore appStateStore,
                          HookService hookService,
                          SessionSnapshotService snapshotService,
                          BackgroundAgentTracker backgroundAgentTracker,
                          RunExecutionRegistry runExecutions,
                          @org.springframework.context.annotation.Lazy RunTerminationCoordinator runTermination,
                          @Qualifier("projectTransactionManager") PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.sqliteConfig = sqliteConfig;
        this.appStateStore = appStateStore;
        this.hookService = hookService;
        this.snapshotService = snapshotService;
        this.backgroundAgentTracker = backgroundAgentTracker;
        this.runExecutions = runExecutions;
        this.runTermination = runTermination;
        this.messageTransaction = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    private SessionExecutionGate executionGate = new SessionExecutionGate();

    @Autowired
    public void setExecutionGate(SessionExecutionGate gate) { this.executionGate = gate; }

    /** Background ownership follows the durable parent-session chain. */
    public SessionExecutionGate.BackgroundLease acquireBackgroundLease(String sessionId) {
        String root = sessionId;
        var seen = new java.util.HashSet<String>();
        while (root != null && seen.add(root)) {
            var rows = jdbcTemplate.queryForList("SELECT metadata_json FROM sessions WHERE id = ?", root);
            if (rows.isEmpty()) break;
            Object parent = parseJsonMap((String) rows.getFirst().get("metadata_json")).get("parent_session_id");
            if (!(parent instanceof String id) || id.isBlank()) break;
            root = id;
        }
        return executionGate.acquireBackground(dataSourceIdentity(), root);
    }

    public DataSource dataSourceIdentity() {
        return Objects.requireNonNull(jdbcTemplate.getDataSource(), "project DataSource");
    }

    // ───── RowMapper ─────

    private final RowMapper<SessionSummary> summaryMapper = (rs, rowNum) ->
            new SessionSummary(
                    rs.getString("id"),
                    rs.getString("title"),
                    extractGoalPreview(rs.getString("first_user_content")),
                    rs.getString("model"),
                    rs.getString("working_dir"),
                    rs.getInt("message_count"),
                    rs.getDouble("total_cost_usd"),
                    Instant.parse(rs.getString("created_at")),
                    Instant.parse(rs.getString("updated_at"))
            );

    // ───── 创建会话 ─────

    /**
     * 创建新会话 — 返回会话 ID。
     */
    public String createSession(String model, String workingDir) {
        return createSession(model, workingDir, PermissionMode.AUTO_APPROVE);
    }

    public String createSession(String model, String workingDir, PermissionMode mode) {
        Objects.requireNonNull(mode, "mode");
        String sessionId = UUID.randomUUID().toString();
        Path dbPath = Path.of(workingDir).resolve(".ai-code-assistant/data.db");
        sqliteConfig.executeWriteVoid(dbPath, () -> createSessionRecord(sessionId, model, workingDir, null, mode));

        log.info("Session created: {} (model={})", sessionId, model);

        notifySessionCreated(sessionId);

        // 更新 AppState
        appStateStore.setState(state ->
                state.withSession(s -> s.withSessionId(sessionId).withCurrentModel(model)
                        .withWorkingDirectory(workingDir))
        );

        return sessionId;
    }

    /** Pure database operation: caller may atomically add the initial history. */
    public void createSessionRecord(String sessionId, String model, String workingDir, String title) {
        createSessionRecord(sessionId, model, workingDir, title, PermissionMode.AUTO_APPROVE);
    }

    public void createSessionRecord(String sessionId, String model, String workingDir, String title,
                                    PermissionMode mode) {
        Objects.requireNonNull(mode, "mode");
        String now = Instant.now().toString();
        jdbcTemplate.update("INSERT INTO sessions (id, model, working_dir, title, status, permission_mode, created_at, updated_at) VALUES (?, ?, ?, ?, 'active', ?, ?, ?)",
                sessionId, model, workingDir, title, mode.name(), now, now);
    }

    /** Best-effort lifecycle hook, only after durable creation. Does not change current selection. */
    public void notifySessionCreated(String sessionId) {
        try { hookService.executeSessionStart(sessionId); }
        catch (Exception e) { log.warn("SESSION_START hook failed: {}", e.getMessage()); }
    }

    // ───── 加载会话 ─────

    /**
     * 加载完整会话数据（含消息历史）。
     */
    public Optional<SessionData> loadSession(String sessionId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT * FROM sessions WHERE id = ?", sessionId
        );
        if (rows.isEmpty()) return Optional.empty();

        Map<String, Object> row = rows.getFirst();

        // 加载消息
        List<Map<String, Object>> msgRows = jdbcTemplate.queryForList(
                "SELECT * FROM messages WHERE session_id = ? ORDER BY seq_num ASC",
                sessionId
        );

        List<Message> messages = msgRows.stream()
                .map(this::mapRowToMessage)
                .flatMap(Optional::stream)
                .toList();

        // 解析 metadata_json
        Map<String, Object> config = parseJsonMap((String) row.get("metadata_json"));

        Usage usage = new Usage(
                toInt(row.get("total_input_tokens")),
                toInt(row.get("total_output_tokens")),
                toInt(row.get("total_cache_read")),
                toInt(row.get("total_cache_create"))
        );

        return Optional.of(new SessionData(
                (String) row.get("id"),
                (String) row.get("model"),
                (String) row.get("working_dir"),
                (String) row.get("title"),
                (String) row.get("status"),
                messages,
                config,
                usage,
                toDouble(row.get("total_cost_usd")),
                (String) row.get("summary"),
                Instant.parse((String) row.get("created_at")),
                Instant.parse((String) row.get("updated_at"))
        ));
    }

    // ───── 保存会话 ─────

    /**
     * 保存/更新会话元数据。
     */
    public void saveSession(SessionData data) {
        try (var mutation = executionGate.acquireBackground(dataSourceIdentity(), data.sessionId())) {
            String now = Instant.now().toString();
            String metadataJson = toJsonString(data.config());

            Path dbPath = Path.of(data.workingDir()).resolve(".ai-code-assistant/data.db");
            sqliteConfig.executeWriteVoid(dbPath, () ->
                    jdbcTemplate.update(
                            """
                            UPDATE sessions SET
                                title = ?, model = ?, status = ?,
                                total_input_tokens = ?, total_output_tokens = ?,
                                total_cache_read = ?, total_cache_create = ?,
                                total_cost_usd = ?, summary = ?,
                                metadata_json = ?, updated_at = ?
                            WHERE id = ?
                            """,
                            data.title(), data.model(), data.status(),
                            data.totalUsage().inputTokens(), data.totalUsage().outputTokens(),
                            data.totalUsage().cacheReadInputTokens(), data.totalUsage().cacheCreationInputTokens(),
                            data.totalCostUsd(), data.summary(),
                            metadataJson, now,
                            data.sessionId()
                    )
            );
        }
    }

    /**
     * 更新会话模型。
     */
    public void updateSessionModel(String sessionId, String model) {
        try (var mutation = executionGate.acquireBackground(dataSourceIdentity(), sessionId)) {
            String now = Instant.now().toString();
            Path dbPath = Path.of(System.getProperty("user.dir")).resolve(".ai-code-assistant/data.db");
            sqliteConfig.executeWriteVoid(dbPath, () ->
                    jdbcTemplate.update(
                            "UPDATE sessions SET model = ?, updated_at = ? WHERE id = ?",
                            model, now, sessionId
                    )
            );
            // 同步更新 AppState
            appStateStore.setState(state ->
                    state.withSession(s -> s.withCurrentModel(model))
            );
            log.info("Session model updated: sessionId={}, model={}", sessionId, model);
        }
    }

    // ───── 添加消息 ─────

    /**
     * 向会话追加消息并持久化。
     */
    public String addMessage(String sessionId, String role, Object content,
                             String stopReason, int inputTokens, int outputTokens) {
        try (var mutation = executionGate.acquireBackground(dataSourceIdentity(), sessionId)) {
            String msgId = UUID.randomUUID().toString();
            String now = Instant.now().toString();
            String contentJson = toJsonString(content);

            // 原子获取 seq_num — 避免 SELECT MAX + INSERT 竞态
            jdbcTemplate.update(
                    """
                    INSERT INTO messages (id, session_id, role, content_json, stop_reason,
                        input_tokens, output_tokens, created_at, seq_num)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?,
                        (SELECT COALESCE(MAX(seq_num), 0) + 1 FROM messages WHERE session_id = ?))
                    """,
                    msgId, sessionId, role, contentJson, stopReason,
                    inputTokens, outputTokens, now, sessionId
            );

            // 更新会话的 updated_at
            jdbcTemplate.update(
                    "UPDATE sessions SET updated_at = ? WHERE id = ?", now, sessionId
            );

            return msgId;
        }
    }

    /** Durable idempotent message append. UUID reuse is accepted only for identical stored data. */
    public void addMessageWithId(String messageId, String sessionId, String role,
                                 Object content, String stopReason,
                                 int inputTokens, int outputTokens,
                                 Map<String, Object> meta) {
        try (var mutation = executionGate.acquireBackground(dataSourceIdentity(), sessionId)) {
            String contentJson = toJsonString(content);
            String metaJson = (meta == null || meta.isEmpty()) ? null : toJsonString(meta);
            String now = Instant.now().toString();
            Runnable append = () -> {
                try {
                    jdbcTemplate.update(
                            """
                            INSERT INTO messages (id, session_id, role, content_json, stop_reason,
                                input_tokens, output_tokens, created_at, seq_num, meta_json)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?,
                                (SELECT COALESCE(MAX(seq_num), 0) + 1 FROM messages WHERE session_id = ?), ?)
                            """,
                            messageId, sessionId, role, contentJson, stopReason,
                            inputTokens, outputTokens, now, sessionId, metaJson);
                } catch (DataAccessException conflict) {
                    StoredMessageComparison comparison = compareStoredMessage(
                            messageId, sessionId, role, contentJson, stopReason,
                            inputTokens, outputTokens, metaJson);
                    if (comparison == StoredMessageComparison.MISSING) {
                        throw conflict;
                    }
                    if (comparison == StoredMessageComparison.CONFLICT) {
                        throw new MessagePersistenceException(
                                "MESSAGE_ID_CONFLICT", "Message id conflicts with stored content: " + messageId,
                                conflict);
                    }
                    return;
                }
                jdbcTemplate.update(
                        "UPDATE sessions SET updated_at = ? WHERE id = ?", now, sessionId
                );
            };
            if (messageTransaction == null) append.run();
            else messageTransaction.executeWithoutResult(status -> append.run());
        }
    }

    private enum StoredMessageComparison { MISSING, IDENTICAL, CONFLICT }

    private StoredMessageComparison compareStoredMessage(
                                      String messageId, String sessionId, String role,
                                      String contentJson, String stopReason,
                                      int inputTokens, int outputTokens, String metaJson) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                """
                SELECT session_id, role, content_json, stop_reason,
                       input_tokens, output_tokens, meta_json
                FROM messages WHERE id = ?
                """, messageId);
        if (rows.isEmpty()) return StoredMessageComparison.MISSING;
        if (rows.size() != 1) return StoredMessageComparison.CONFLICT;
        Map<String, Object> row = rows.getFirst();
        boolean identical = Objects.equals(sessionId, row.get("session_id"))
                && Objects.equals(role, row.get("role"))
                && jsonSemanticallyEqual(contentJson, (String) row.get("content_json"))
                && Objects.equals(stopReason, row.get("stop_reason"))
                && inputTokens == ((Number) row.get("input_tokens")).intValue()
                && outputTokens == ((Number) row.get("output_tokens")).intValue()
                && jsonSemanticallyEqual(normalizeMetadata(metaJson),
                        normalizeMetadata((String) row.get("meta_json")));
        return identical ? StoredMessageComparison.IDENTICAL : StoredMessageComparison.CONFLICT;
    }

    private boolean jsonSemanticallyEqual(String left, String right) {
        if (Objects.equals(left, right)) return true;
        if (left == null || right == null) return false;
        try {
            return objectMapper.readTree(left).equals(objectMapper.readTree(right));
        } catch (JsonProcessingException invalidStoredJson) {
            return false;
        }
    }

    private String normalizeMetadata(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            var node = objectMapper.readTree(value);
            return node != null && node.isObject() && node.isEmpty() ? null : value;
        } catch (JsonProcessingException invalid) {
            return value;
        }
    }

    // ───── 列表查询 ─────

    /**
     * 列出最近的会话摘要。
     */
    public List<SessionSummary> listSessions(int limit) {
        return jdbcTemplate.query(
                """
                SELECT s.*,
                    (SELECT m.content_json FROM messages m
                     WHERE m.session_id = s.id AND m.role = 'user'
                     ORDER BY m.seq_num ASC LIMIT 1) AS first_user_content,
                    (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS message_count
                FROM sessions s
                WHERE (s.metadata_json IS NULL OR s.metadata_json NOT LIKE '%"type":"subagent"%')
                ORDER BY s.updated_at DESC LIMIT ?
                """,
                summaryMapper, limit
        );
    }

    /**
     * 游标分页查询 — 对齐 v1.9.0 分页 API。
     */
    public SessionPage listSessionsPaginated(boolean anchorToLatest, String beforeId, int limit) {
        return listSessionsPaginated(anchorToLatest, beforeId, limit, null);
    }

    // Search decoded text blocks from the first user message before applying pagination.
    // Invalid or non-array historical JSON contributes no searchable body.
    private static final String SESSION_SEARCH_CONDITION = """
              AND (s.title LIKE ? ESCAPE '\\'
                OR EXISTS (
                    SELECT 1 FROM json_each(
                        (SELECT CASE WHEN json_valid(m.content_json) THEN
                            CASE WHEN json_type(m.content_json) = 'array' THEN m.content_json ELSE '[]' END
                            ELSE '[]' END
                         FROM messages m WHERE m.session_id = s.id AND m.role = 'user'
                         ORDER BY m.seq_num ASC LIMIT 1)
                    ) AS block
                    WHERE CASE WHEN block.type = 'object' THEN
                        CASE WHEN json_extract(block.value, '$.type') = 'text'
                                  AND json_type(block.value, '$.text') = 'text'
                             THEN json_extract(block.value, '$.text') END
                        END LIKE ? ESCAPE '\\'
                ))
            """;

    /**
     * 游标分页查询 + 服务端搜索（§7.5 面板搜索框）。
     * <p>
     * query 非空白时，按「会话标题」或「首条用户消息全文」做 LIKE 匹配；
     * query 为 null/空白时行为与 3 参版本完全一致。
     */
    public SessionPage listSessionsPaginated(boolean anchorToLatest, String beforeId, int limit, String query) {
        List<SessionSummary> sessions;

        // LIKE 参数：转义 \ % _ 后前后包 %
        String like = null;
        if (query != null && !query.isBlank()) {
            like = "%" + query.trim()
                    .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        }
        String searchCondition = like == null ? "" : SESSION_SEARCH_CONDITION;

        if (anchorToLatest || beforeId == null) {
            // 首次加载：从最新开始，多取 1 条用于判断 hasMore
            String sql = """
                    SELECT s.*,
                        (SELECT m.content_json FROM messages m
                         WHERE m.session_id = s.id AND m.role = 'user'
                         ORDER BY m.seq_num ASC LIMIT 1) AS first_user_content,
                        (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS message_count
                    FROM sessions s
                    WHERE (s.metadata_json IS NULL OR s.metadata_json NOT LIKE '%"type":"subagent"%')
                    """ + searchCondition + """
                    ORDER BY s.updated_at DESC LIMIT ?
                    """;
            List<Object> args = new ArrayList<>();
            if (like != null) {
                args.add(like);
                args.add(like);
            }
            args.add(limit + 1);
            sessions = jdbcTemplate.query(sql, summaryMapper, args.toArray());
        } else {
            // 游标翻页：获取 beforeId 的 updated_at，然后查询更早的记录
            String cursorTime = jdbcTemplate.queryForObject(
                    "SELECT updated_at FROM sessions WHERE id = ?",
                    String.class, beforeId
            );
            String sql = """
                    SELECT s.*,
                        (SELECT m.content_json FROM messages m
                         WHERE m.session_id = s.id AND m.role = 'user'
                         ORDER BY m.seq_num ASC LIMIT 1) AS first_user_content,
                        (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS message_count
                    FROM sessions s
                    WHERE s.updated_at < ?
                      AND (s.metadata_json IS NULL OR s.metadata_json NOT LIKE '%"type":"subagent"%')
                    """ + searchCondition + """
                    ORDER BY s.updated_at DESC LIMIT ?
                    """;
            List<Object> args = new ArrayList<>();
            args.add(cursorTime);
            if (like != null) {
                args.add(like);
                args.add(like);
            }
            args.add(limit + 1);
            sessions = jdbcTemplate.query(sql, summaryMapper, args.toArray());
        }

        boolean hasMore = sessions.size() > limit;
        if (hasMore) {
            sessions = sessions.subList(0, limit);
        }

        String oldestId = sessions.isEmpty() ? null : sessions.getLast().id();

        return new SessionPage(sessions, hasMore, oldestId);
    }

    // ───── 删除会话 ─────

    /**
     * 删除会话（级联删除消息、文件快照、任务）。
     */
    public void deleteSession(String sessionId) {
        try (var mutation = executionGate.acquireBackground(dataSourceIdentity(), sessionId)) {
            // ★ 新增：检查活跃后台代理
            List<String> activeAgents = backgroundAgentTracker.getActiveAgentIds(sessionId);
            if (!activeAgents.isEmpty()) {
                log.warn("Session {} has {} active background agents, aborting them before delete",
                        sessionId, activeAgents.size());
                // 向所有活跃代理发送 abort 信号
                for (String agentId : activeAgents) {
                    String childSessionId = "subagent-" + agentId;
                    runExecutions.activeRunForSession(childSessionId).ifPresent(runId ->
                            runTermination.cancelByUser(runId, "session_deleted"));
                }
                // 给代理最多 5 秒优雅关闭
                backgroundAgentTracker.awaitAllAgents(sessionId, Duration.ofSeconds(5), null);
            }

            // 触发 SESSION_END 钩子 (在删除前，以便钩子可访问会话数据)
            try {
                hookService.executeSessionEnd(sessionId, Map.of("reason", "deleted"));
            } catch (Exception e) {
                log.warn("SESSION_END hook failed: {}", e.getMessage());
            }

            jdbcTemplate.update("DELETE FROM sessions WHERE id = ?", sessionId);
            removeFileStateCache(sessionId);
            // 清理 BackgroundAgentTracker 中该会话的记录
            backgroundAgentTracker.removeSession(sessionId);
            log.info("Session deleted: {}", sessionId);
        }
    }

    // ───── 会话恢复 ─────

    /**
     * 恢复会话 — 加载会话数据并更新 AppState。
     */
    public Optional<SessionData> resumeSession(String sessionId) {
        Optional<SessionData> dataOpt = loadSession(sessionId);
        dataOpt.ifPresent(data -> {
            appStateStore.setState(state ->
                    state.withSession(s -> s
                            .withSessionId(data.sessionId())
                            .withCurrentModel(data.model())
                            .withWorkingDirectory(data.workingDir())
                            .withMessages(data.messages())
                    )
            );
            log.info("Session resumed: {} ({} messages)", sessionId, data.messages().size());
        });
        return dataOpt;
    }

    // ───── 快照相关方法 ─────

    /**
     * 手动保存当前会话的快照。
     */
    public void saveCurrentSessionSnapshot(String sessionId) {
        loadSession(sessionId).ifPresent(data -> {
            int turnCount = (int) data.messages().stream()
                    .filter(m -> m instanceof Message.UserMessage)
                    .count();

            Map<String, Object> metadata = new HashMap<>();
            metadata.put("title", data.title());
            metadata.put("workingDir", data.workingDir());
            metadata.put("status", data.status());
            if (data.totalUsage() != null) {
                metadata.put("totalInputTokens", data.totalUsage().inputTokens());
                metadata.put("totalOutputTokens", data.totalUsage().outputTokens());
            }
            metadata.put("totalCostUsd", data.totalCostUsd());

            SessionSnapshot snapshot = new SessionSnapshot(
                    data.sessionId(),
                    data.messages(),
                    data.model(),
                    turnCount,
                    Instant.now(),
                    metadata
            );
            snapshotService.saveSnapshot(sessionId, snapshot);
        });
    }

    /**
     * Graceful shutdown — 自动保存所有活跃会话的快照。
     */
    @PreDestroy
    public void onShutdown() {
        log.info("Shutdown detected — saving snapshots for all active sessions...");
        try {
            List<SessionSummary> activeSessions = listSessions(100);
            int saved = 0;
            for (SessionSummary session : activeSessions) {
                try {
                    saveCurrentSessionSnapshot(session.id());
                    saved++;
                } catch (Exception e) {
                    log.warn("Failed to save snapshot for session {} during shutdown: {}",
                            session.id(), e.getMessage());
                }
            }
            log.info("Shutdown snapshot complete: {}/{} sessions saved", saved, activeSessions.size());
        } catch (Exception e) {
            log.error("Failed to save session snapshots during shutdown: {}", e.getMessage(), e);
        }
    }

    // ───── 内部工具方法 ─────

    private Optional<Message> mapRowToMessage(Map<String, Object> row) {
        try {
            String role = (String) row.get("role");
            String id = (String) row.get("id");
            String contentJson = (String) row.get("content_json");
            Instant createdAt = Instant.parse((String) row.get("created_at"));
            String stopReason = (String) row.get("stop_reason");
            int inputTokens = toInt(row.get("input_tokens"));
            int outputTokens = toInt(row.get("output_tokens"));

            // 反序列化 content blocks
            List<ContentBlock> blocks = parseContentBlocks(contentJson);

            return Optional.of(switch (role) {
                case "user" -> {
                    String toolUseResult = extractToolUseResult(contentJson);
                    String sourceToolAssistantUUID = extractSourceToolUUID(contentJson);
                    // meta_json 为通用客户端元数据（如 steering 标记）；旧消息该列为 NULL → null
                    String metaJson = (String) row.get("meta_json");
                    Map<String, Object> meta = (metaJson == null || metaJson.isBlank())
                            ? null : parseJsonMap(metaJson);
                    yield (Message) new Message.UserMessage(
                            id, createdAt, blocks, toolUseResult, sourceToolAssistantUUID, meta);
                }
                case "assistant" -> {
                    Usage usage = readAssistantUsage(inputTokens, outputTokens, row.get("meta_json"));
                    yield (Message) new Message.AssistantMessage(
                            id, createdAt, blocks,
                            stopReason != null ? stopReason : "end_turn",
                            usage);
                }
                case "system" -> {
                    // meta_json 承载 system 消息的 subtype + metadata（写入端合并序列化）；
                    // 旧消息该列为 NULL → subtype/metadata 均为 null
                    String systemMetaJson = (String) row.get("meta_json");
                    Map<String, Object> systemMeta = (systemMetaJson == null || systemMetaJson.isBlank())
                            ? null : new LinkedHashMap<>(parseJsonMap(systemMetaJson));
                    String subtype = null;
                    if (systemMeta != null && systemMeta.remove("subtype") instanceof String s) {
                        subtype = s;
                    }
                    Map<String, Object> metadata = (systemMeta == null || systemMeta.isEmpty())
                            ? null : systemMeta;
                    yield (Message) new Message.SystemMessage(
                            id, createdAt,
                            blocks.isEmpty() ? contentJson
                                    : blocks.stream()
                                    .filter(b -> b instanceof ContentBlock.TextBlock)
                                    .map(b -> ((ContentBlock.TextBlock) b).text())
                                    .collect(java.util.stream.Collectors.joining("\n")),
                            SystemMessageType.INFO, subtype, metadata);
                }
                default -> throw new IllegalArgumentException("Unknown role: " + role);
            });
        } catch (Exception e) {
            log.warn("Failed to deserialize message: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 从消息行还原用量。旧记录仅在缓存读取为正时能确认命中情况，缺失的费用留空。
     */
    private Usage readAssistantUsage(int inputTokens, int outputTokens, Object metaJson) {
        int read = 0;
        int written = 0;
        boolean readReported = false;
        Double estimatedCostCny = null;
        if (metaJson instanceof String text && !text.isBlank()) {
            try {
                com.fasterxml.jackson.databind.JsonNode meta = objectMapper.readTree(text);
                if (meta != null && meta.isObject()) {
                    read = nonNegativeIntOrZero(meta.path("cacheReadInputTokens"));
                    written = nonNegativeIntOrZero(meta.path("cacheCreationInputTokens"));
                    readReported = meta.path("cacheReadReported").booleanValue();
                    var cost = meta.path("estimatedCostCny");
                    if (cost.isNumber()) estimatedCostCny = cost.doubleValue();
                }
            } catch (Exception invalidMeta) {
                // 非法 meta_json 不影响消息还原：缓存计数按 0 处理
            }
        }
        return new Usage(inputTokens, outputTokens, read, written, readReported, estimatedCostCny);
    }

    private static int nonNegativeIntOrZero(com.fasterxml.jackson.databind.JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= 0
                ? node.intValue() : 0;
    }

    private List<ContentBlock> parseContentBlocks(String contentJson) {
        if (contentJson == null || contentJson.isBlank()) {
            return List.of();
        }
        try {
            if (contentJson.trim().startsWith("[")) {
                com.fasterxml.jackson.databind.JsonNode array =
                        objectMapper.readTree(contentJson);
                List<ContentBlock> blocks = new ArrayList<>();
                for (com.fasterxml.jackson.databind.JsonNode node : array) {
                    try {
                        String type = node.has("type") ? node.get("type").asText() : "text";
                        switch (type) {
                            case "text" -> blocks.add(new ContentBlock.TextBlock(
                                    node.has("text") ? node.get("text").asText() : ""));
                            case "tool_use" -> blocks.add(new ContentBlock.ToolUseBlock(
                                    node.get("id").asText(),
                                    node.get("name").asText(),
                                    node.get("input")));
                            case "tool_result" -> blocks.add(new ContentBlock.ToolResultBlock(
                                    // 兼容 "tool_use_id" (新 snake_case) 和 "toolUseId" (旧 camelCase)
                                    node.has("tool_use_id") ? node.get("tool_use_id").asText()
                                        : node.has("toolUseId") ? node.get("toolUseId").asText()
                                        : UUID.randomUUID().toString(),
                                    node.has("content") ? node.get("content").asText() : "",
                                    (node.has("is_error") && node.get("is_error").asBoolean())
                                        || (node.has("isError") && node.get("isError").asBoolean()),
                                    parseMetadataNode(node.get("metadata"))));
                            case "image" -> {
                                com.fasterxml.jackson.databind.JsonNode source = node.get("source");
                                if (source != null) {
                                    String mediaType = source.has("media_type")
                                            ? source.get("media_type").asText() : "image/png";
                                    if ("url".equals(source.path("type").asText())
                                            && source.hasNonNull("url")) {
                                        blocks.add(ContentBlock.ImageBlock.fromUrl(
                                                mediaType, source.get("url").asText()));
                                    } else if (source.hasNonNull("data")) {
                                        blocks.add(new ContentBlock.ImageBlock(
                                                mediaType, source.get("data").asText()));
                                    }
                                }
                            }
                            case "thinking" -> blocks.add(new ContentBlock.ThinkingBlock(
                                    node.has("thinking") ? node.get("thinking").asText() : ""));
                            case "redacted_thinking" -> blocks.add(new ContentBlock.RedactedThinkingBlock(
                                    node.has("data") ? node.get("data").asText() : ""));
                            case "provider_response_state" -> {
                                List<com.fasterxml.jackson.databind.JsonNode> outputItems = new ArrayList<>();
                                com.fasterxml.jackson.databind.JsonNode output = node.get("output");
                                if (output != null && output.isArray()) {
                                    output.forEach(item -> outputItems.add(item.deepCopy()));
                                }
                                blocks.add(new ContentBlock.ProviderResponseStateBlock(
                                        node.path("provider").asText(""),
                                        node.path("model").asText(""),
                                        node.path("display_thinking").asText(""),
                                        outputItems));
                            }
                            default -> log.debug("Unknown content block type: {}", type);
                        }
                    } catch (Exception blockEx) {
                        log.warn("Failed to parse content block (type={}), skipping: {}",
                                node.has("type") ? node.get("type").asText() : "unknown",
                                blockEx.getMessage());
                    }
                }
                return blocks;
            }
            return List.of(new ContentBlock.TextBlock(contentJson));
        } catch (Exception e) {
            log.warn("Failed to parse content blocks: {}", e.getMessage());
            return List.of(new ContentBlock.TextBlock(contentJson));
        }
    }

    private String extractToolUseResult(String contentJson) {
        try {
            if (contentJson != null && contentJson.trim().startsWith("[")) {
                com.fasterxml.jackson.databind.JsonNode array =
                        objectMapper.readTree(contentJson);
                for (com.fasterxml.jackson.databind.JsonNode node : array) {
                    if ("tool_result".equals(node.path("type").asText())) {
                        return node.has("content") ? node.get("content").asText() : null;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String extractSourceToolUUID(String contentJson) {
        try {
            if (contentJson != null && contentJson.trim().startsWith("[")) {
                com.fasterxml.jackson.databind.JsonNode array =
                        objectMapper.readTree(contentJson);
                for (com.fasterxml.jackson.databind.JsonNode node : array) {
                    if ("tool_result".equals(node.path("type").asText())) {
                        return node.has("tool_use_id") ? node.get("tool_use_id").asText() : null;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String extractGoalPreview(String contentJson) {
        if (contentJson == null || contentJson.isBlank()) return null;
        try {
            var root = objectMapper.readTree(contentJson);
            if (!root.isArray()) return null;
            for (var node : root) {
                if (!"text".equals(node.path("type").asText())) continue;
                String text = node.path("text").asText("").strip().replaceAll("\\s+", " ");
                if (text.isBlank()) continue;
                int[] codePoints = text.codePoints().toArray();
                if (codePoints.length <= 80) return text;
                return new String(codePoints, 0, 80) + "…";
            }
        } catch (Exception ignored) {
            // 标题预览是展示增强；损坏的旧消息不应阻断会话列表。
        }
        return null;
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            log.warn("Failed to parse JSON map: {}", e.getMessage());
            return Map.of();
        }
    }

    private Map<String, Object> parseMetadataNode(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || !node.isObject()) return Map.of();
        try {
            return objectMapper.convertValue(node, new TypeReference<>() {});
        } catch (IllegalArgumentException invalid) {
            log.warn("Failed to parse tool result metadata: {}", invalid.getMessage());
            return Map.of();
        }
    }

    private String toJsonString(Object obj) {
        if (obj == null) return null;
        try {
            // 特殊处理 ContentBlock 列表: 使用手工序列化确保 snake_case
            if (obj instanceof List<?> list && !list.isEmpty()
                    && list.getFirst() instanceof ContentBlock) {
                List<Map<String, Object>> maps = list.stream()
                    .map(b -> contentBlockToMap((ContentBlock) b))
                    .toList();
                return objectMapper.writeValueAsString(maps);
            }
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("JSON serialization failed", e);
        }
    }

    // 复用 QueryEngine.contentBlockToMap 的逻辑
    private Map<String, Object> contentBlockToMap(ContentBlock block) {
        return switch (block) {
            case ContentBlock.TextBlock text ->
                Map.of("type", "text", "text", text.text() != null ? text.text() : "");
            case ContentBlock.ToolUseBlock toolUse -> {
                Map<String, Object> map = new HashMap<>();
                map.put("type", "tool_use");
                map.put("id", toolUse.id());
                map.put("name", toolUse.name());
                map.put("input", toolUse.input() != null ? toolUse.input() : objectMapper.createObjectNode());
                yield map;
            }
            case ContentBlock.ToolResultBlock result -> {
                Map<String, Object> map = new HashMap<>();
                map.put("type", "tool_result");
                map.put("tool_use_id", result.toolUseId());
                map.put("content", result.content() != null ? result.content() : "");
                if (result.isError()) map.put("is_error", true);
                if (result.metadata() != null && !result.metadata().isEmpty()) {
                    map.put("metadata", result.metadata());
                }
                yield map;
            }
            case ContentBlock.ImageBlock image -> {
                Map<String, Object> sourceMap = new HashMap<>();
                if (image.url() != null && !image.url().isBlank()) {
                    sourceMap.put("type", "url");
                    sourceMap.put("url", image.url());
                } else {
                    sourceMap.put("type", "base64");
                    sourceMap.put("media_type", image.mediaType());
                    sourceMap.put("data", image.base64Data());
                }
                Map<String, Object> map = new HashMap<>();
                map.put("type", "image");
                map.put("source", sourceMap);
                if (image.width() > 0 || image.height() > 0) {
                    map.put("width", image.width());
                    map.put("height", image.height());
                }
                yield map;
            }
            case ContentBlock.ThinkingBlock thinking ->
                Map.of("type", "thinking", "thinking",
                        thinking.thinking() != null ? thinking.thinking() : "");
            case ContentBlock.RedactedThinkingBlock redacted ->
                Map.of("type", "redacted_thinking", "data",
                        redacted.data() != null ? redacted.data() : "");
            case ContentBlock.ProviderResponseStateBlock state -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", "provider_response_state");
                map.put("provider", state.provider());
                map.put("model", state.model());
                map.put("display_thinking", state.displayThinking() != null ? state.displayThinking() : "");
                map.put("output", state.outputItems());
                yield map;
            }
        };
    }

    private int toInt(Object value) {
        if (value == null) return 0;
        if (value instanceof Number n) return n.intValue();
        return Integer.parseInt(value.toString());
    }

    private double toDouble(Object value) {
        if (value == null) return 0.0;
        if (value instanceof Number n) return n.doubleValue();
        return Double.parseDouble(value.toString());
    }
}
