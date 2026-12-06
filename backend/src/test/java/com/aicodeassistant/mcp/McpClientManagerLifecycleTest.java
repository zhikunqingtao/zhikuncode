package com.aicodeassistant.mcp;

import com.aicodeassistant.engine.QueryEngine;
import com.aicodeassistant.mcp.progress.McpProgressTracker;
import com.aicodeassistant.mcp.roots.McpRootsProvider;
import com.aicodeassistant.mcp.schema.SchemaCompressor;
import com.aicodeassistant.tool.Tool;
import com.aicodeassistant.tool.ToolRegistry;
import com.aicodeassistant.websocket.WebSocketSessionManager;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.core.env.Environment;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class McpClientManagerLifecycleTest {
    @Test
    void disabledMcpToolsNeverEnterTheToolRegistry() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpCapabilityRegistryService registry = mock(McpCapabilityRegistryService.class);
        when(registry.isServiceEnabled("disabled-server")).thenReturn(false);
        McpConfiguration configuration = new McpConfiguration();
        McpClientManager manager = new McpClientManager(
                configuration, mock(McpConfigurationResolver.class), tools,
                mock(McpApprovalService.class), registry, mock(Environment.class),
                mock(SimpMessagingTemplate.class), mock(WebSocketSessionManager.class),
                mock(SchemaCompressor.class), mock(McpRootsProvider.class),
                mock(McpProgressTracker.class), mock(QueryEngine.class));
        McpServerConnection connection = mock(McpServerConnection.class);
        when(connection.getName()).thenReturn("disabled-server");
        when(connection.getTools()).thenReturn(List.of(
                new McpServerConnection.McpToolDefinition(
                        "hidden_tool", "must not reach model context", Map.of())));

        Method register = McpClientManager.class.getDeclaredMethod(
                "registerToolsFromConnection", McpServerConnection.class);
        register.setAccessible(true);
        register.invoke(manager, connection);

        verify(tools, never()).registerDynamic(any());
        manager.shutdown();
    }

    @Test
    void configuredServersRespectAnExplicitDisabledPreference() {
        McpConfiguration configuration = new McpConfiguration();
        McpConfigurationResolver resolver = mock(McpConfigurationResolver.class);
        McpServerConfig context7 = McpServerConfig.http(
                "context7", "https://mcp.context7.com/mcp");
        when(resolver.resolveAll()).thenReturn(List.of(context7));
        McpCapabilityRegistryService registry = mock(McpCapabilityRegistryService.class);
        when(registry.isServiceEnabled("context7")).thenReturn(false);

        McpClientManager manager = new McpClientManager(
                configuration, resolver, mock(ToolRegistry.class), mock(McpApprovalService.class),
                registry, mock(Environment.class), mock(SimpMessagingTemplate.class),
                mock(WebSocketSessionManager.class), mock(SchemaCompressor.class),
                mock(McpRootsProvider.class), mock(McpProgressTracker.class), mock(QueryEngine.class));

        manager.start();

        assertEquals(0, manager.connectionCount());
        assertEquals(List.of("context7"), manager.listConfiguredServers().stream()
                .map(McpServerConfig::name).toList());
        manager.shutdown();
    }

    @Test
    void removedConnectionCannotReconnectOrTouchReplacementWithSameName() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = new McpClientManager(
                mock(McpConfiguration.class), mock(McpConfigurationResolver.class), tools,
                mock(McpApprovalService.class), mock(McpCapabilityRegistryService.class),
                mock(Environment.class), mock(SimpMessagingTemplate.class),
                mock(WebSocketSessionManager.class), mock(SchemaCompressor.class),
                mock(McpRootsProvider.class), mock(McpProgressTracker.class), mock(QueryEngine.class));
        setRunning(manager, true);

        McpServerConnection removed = connection("same-name");
        when(removed.getReconnectAttempts()).thenReturn(0);
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__same-name__tool", "", Map.of(), removed, "tool")));
        connections(manager).put("same-name", removed);
        scheduleDelayed(manager, "same-name", removed);

        manager.removeServer("same-name");
        McpServerConnection replacement = mock(McpServerConnection.class);
        connections(manager).put("same-name", replacement);
        Thread.sleep(1_300);

        verify(removed, never()).connect();
        verify(replacement, never()).connect();
        verify(removed).close();
        verify(tools).unregister("mcp__same-name__tool");
        manager.shutdown();
    }

    @Test
    void removeServerKeepsToolsOfServerSharingNormalizedPrefix() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        McpServerConnection removed = connection("a.b");
        McpServerConnection sibling = connection("a_b");
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__a_b__mine", "", Map.of(), removed, "mine"),
                new McpToolAdapter("mcp__a_b__theirs", "", Map.of(), sibling, "theirs")));
        connections(manager).put("a.b", removed);
        connections(manager).put("a_b", sibling);

        assertTrue(manager.removeServer("a.b"));

        verify(tools).unregister("mcp__a_b__mine");
        verify(tools, never()).unregister("mcp__a_b__theirs");
        verify(tools, never()).unregisterByPrefix(anyString());
        // removeServer 不经过 registerDynamic，这里是该路径唯一的显式缓存失效
        verify(tools).invalidateSortedCache();
        manager.shutdown();
    }

    @Test
    void addServerRejectsNameThatNormalizesToConnectedServerPrefix() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        McpServerConnection existing = connection("a_b");
        connections(manager).put("a_b", existing);

        IllegalArgumentException conflict = assertThrows(IllegalArgumentException.class,
                () -> manager.addServer(McpServerConfig.http("a.b", "https://example.invalid/mcp")));

        assertTrue(conflict.getMessage().startsWith("MCP_SERVER_NAME_CONFLICT"));
        assertSame(existing, connections(manager).get("a_b"));
        assertFalse(connections(manager).containsKey("a.b"));
        verify(tools, never()).registerDynamic(any());
        manager.shutdown();
    }

    @Test
    void reconnectReplacesOnlyItsOwnToolsWithoutRemovalWindow() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpCapabilityRegistryService registry = mock(McpCapabilityRegistryService.class);
        when(registry.isServiceEnabled("a.b")).thenReturn(true);
        McpClientManager manager = new McpClientManager(
                mock(McpConfiguration.class), mock(McpConfigurationResolver.class), tools,
                mock(McpApprovalService.class), registry,
                mock(Environment.class), mock(SimpMessagingTemplate.class),
                mock(WebSocketSessionManager.class), mock(SchemaCompressor.class),
                mock(McpRootsProvider.class), mock(McpProgressTracker.class), mock(QueryEngine.class));
        setRunning(manager, true);

        // a.b 与 a_b 归一化后同为 mcp__a_b__ 前缀；重连 a.b 不得注销 a_b 的工具
        McpServerConnection reconnecting = connection("a.b");
        McpServerConnection sibling = connection("a_b");
        when(reconnecting.getStatus()).thenReturn(McpConnectionStatus.CONNECTED);
        when(reconnecting.getTools()).thenReturn(List.of(
                new McpServerConnection.McpToolDefinition("fresh", "", Map.of()),
                new McpServerConnection.McpToolDefinition("kept", "", Map.of())));
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__a_b__stale", "", Map.of(), reconnecting, "stale"),
                new McpToolAdapter("mcp__a_b__kept", "", Map.of(), reconnecting, "kept"),
                new McpToolAdapter("mcp__a_b__other", "", Map.of(), sibling, "other")));
        connections(manager).put("a.b", reconnecting);

        Method reconnect = McpClientManager.class.getDeclaredMethod(
                "attemptReconnect", String.class, McpServerConnection.class, long.class);
        reconnect.setAccessible(true);
        reconnect.invoke(manager, "a.b", reconnecting, generationOf(manager, "a.b"));

        // 先注册新清单（同名覆盖），再只注销已不存在的旧工具；仍存在的工具从不被注销
        InOrder order = inOrder(tools);
        order.verify(tools).registerDynamic(argThat(tool -> "mcp__a_b__fresh".equals(tool.getName())));
        order.verify(tools).unregister("mcp__a_b__stale");
        verify(tools).registerDynamic(argThat(tool -> "mcp__a_b__kept".equals(tool.getName())));
        verify(tools, never()).unregister("mcp__a_b__kept");
        verify(tools, never()).unregister("mcp__a_b__other");
        verify(tools, never()).unregisterByPrefix(anyString());
        verify(tools).invalidateSortedCache();
        manager.shutdown();
    }

    @Test
    void addServerSyncReplacesStaleAdaptersWhenNewConnectionIsConnected() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpCapabilityRegistryService registry = mock(McpCapabilityRegistryService.class);
        when(registry.isServiceEnabled("srv")).thenReturn(true);
        McpClientManager manager = newManager(tools, registry);
        setRunning(manager, true);
        McpServerConnection fresh = connection("srv");
        McpServerConnection closedOld = connection("srv");
        when(fresh.getStatus()).thenReturn(McpConnectionStatus.CONNECTED);
        when(fresh.getTools()).thenReturn(List.of(
                new McpServerConnection.McpToolDefinition("kept", "", Map.of()),
                new McpServerConnection.McpToolDefinition("new_only", "", Map.of())));
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__srv__kept", "", Map.of(), closedOld, "kept"),
                new McpToolAdapter("mcp__srv__old_only", "", Map.of(), closedOld, "old_only")));
        connections(manager).put("srv", fresh);

        syncServerTools(manager, fresh, generationOf(manager, "srv"));

        InOrder order = inOrder(tools);
        order.verify(tools).registerDynamic(argThat(tool -> "mcp__srv__new_only".equals(tool.getName())));
        order.verify(tools).unregister("mcp__srv__old_only");
        verify(tools).registerDynamic(argThat(tool -> "mcp__srv__kept".equals(tool.getName())));
        verify(tools, never()).unregister("mcp__srv__kept");
        manager.shutdown();
    }

    @Test
    void addServerSyncDropsStaleAdaptersWhenNewConnectionIsNotConnected() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        McpServerConnection failed = connection("srv");
        McpServerConnection closedOld = connection("srv");
        when(failed.getStatus()).thenReturn(McpConnectionStatus.FAILED);
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__srv__old_only", "", Map.of(), closedOld, "old_only")));
        connections(manager).put("srv", failed);

        syncServerTools(manager, failed, generationOf(manager, "srv"));

        verify(tools).unregister("mcp__srv__old_only");
        verify(tools, never()).registerDynamic(any());
        manager.shutdown();
    }

    @Test
    void addServerSyncSkipsConnectionThatWasAlreadyReplaced() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        McpServerConnection loser = connection("srv");
        McpServerConnection winner = connection("srv");
        when(loser.getStatus()).thenReturn(McpConnectionStatus.DISABLED);
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__srv__winner_tool", "", Map.of(), winner, "winner_tool")));
        // 并发同名 addServer：winner 已替换 loser 成为当前连接
        connections(manager).put("srv", winner);

        syncServerTools(manager, loser, generationOf(manager, "srv"));

        verify(tools, never()).unregister(anyString());
        verify(tools, never()).registerDynamic(any());
        manager.shutdown();
    }

    @Test
    void replacementCannotSlipBetweenCurrentConnectionCheckAndUnregister() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        McpServerConnection loser = connection("srv");
        McpServerConnection winner = connection("srv");
        when(loser.getStatus()).thenReturn(McpConnectionStatus.FAILED);
        long generation = generationOf(manager, "srv");
        connections(manager).put("srv", loser);

        java.util.concurrent.CountDownLatch insideSync = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        // loser 通过「仍是当前连接」检查后，在读取注册表时停住，模拟被调度挂起
        when(tools.getAllTools()).thenAnswer(invocation -> {
            insideSync.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return List.of(new McpToolAdapter("mcp__srv__old", "", Map.of(), loser, "old"));
        });
        Thread loserSync = new Thread(() -> {
            try {
                syncServerTools(manager, loser, generation);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        loserSync.start();
        assertTrue(insideSync.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // 同名新连接此刻尝试安装：必须等 loser 的注销完成，不能插进检查与注销之间
        Method install = McpClientManager.class.getDeclaredMethod(
                "installConnection", String.class, long.class, McpServerConnection.class);
        install.setAccessible(true);
        Thread winnerInstall = new Thread(() -> {
            try {
                install.invoke(manager, "srv", generation, winner);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        winnerInstall.start();
        winnerInstall.join(300);
        assertTrue(winnerInstall.isAlive(), "installConnection must wait for the in-flight sync");
        assertSame(loser, connections(manager).get("srv"));

        release.countDown();
        loserSync.join(5_000);
        winnerInstall.join(5_000);
        assertFalse(loserSync.isAlive());
        assertFalse(winnerInstall.isAlive());
        assertSame(winner, connections(manager).get("srv"));
        verify(tools).unregister("mcp__srv__old");
        manager.shutdown();
    }

    @Test
    void addServerUntrustedReplacementDropsStaleAdaptersOfClosedConnection() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpApprovalService approval = mock(McpApprovalService.class);
        McpClientManager manager = new McpClientManager(
                mock(McpConfiguration.class), mock(McpConfigurationResolver.class), tools,
                approval, mock(McpCapabilityRegistryService.class),
                mock(Environment.class), mock(SimpMessagingTemplate.class),
                mock(WebSocketSessionManager.class), mock(SchemaCompressor.class),
                mock(McpRootsProvider.class), mock(McpProgressTracker.class), mock(QueryEngine.class));
        setRunning(manager, true);
        McpServerConnection previous = connection("srv");
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__srv__old_only", "", Map.of(), previous, "old_only")));
        connections(manager).put("srv", previous);
        // scope 为 null 且未信任 → 走 NEEDS_AUTH 出口，不发起网络连接
        McpServerConfig untrusted = new McpServerConfig("srv", McpTransportType.HTTP, null, List.of(),
                Map.of(), "https://example.invalid/mcp", Map.of(), null);

        McpServerConnection installed = manager.addServer(untrusted);

        assertEquals(McpConnectionStatus.NEEDS_AUTH, installed.getStatus());
        assertSame(installed, connections(manager).get("srv"));
        verify(previous).close();
        verify(tools).unregister("mcp__srv__old_only");
        manager.shutdown();
    }

    @Test
    void registeredToolNamesMatchOwningServerNotNamePrefix() {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = new McpClientManager(
                mock(McpConfiguration.class), mock(McpConfigurationResolver.class), tools,
                mock(McpApprovalService.class), mock(McpCapabilityRegistryService.class),
                mock(Environment.class), mock(SimpMessagingTemplate.class),
                mock(WebSocketSessionManager.class), mock(SchemaCompressor.class),
                mock(McpRootsProvider.class), mock(McpProgressTracker.class), mock(QueryEngine.class));
        McpServerConnection dotted = connection("a.b");
        McpServerConnection underscored = connection("a_b");
        Tool builtin = mock(Tool.class);
        when(builtin.getName()).thenReturn("mcp__a_b__looks_like_mcp");
        // 超长名截断后不再以 mcp__<server>__ 开头，仍应归属其服务器
        String truncated = "mcp__a_b_truncated_0123abcd";
        // 输入顺序刻意与字典序相反，删掉 .sorted() 时两条断言都会失败
        when(tools.getEnabledTools()).thenReturn(List.of(
                new McpToolAdapter(truncated, "", Map.of(), dotted, "a_very_long_tool_name"),
                new McpToolAdapter("mcp__a_b__zeta", "", Map.of(), dotted, "zeta"),
                new McpToolAdapter("mcp__a_b__beta", "", Map.of(), underscored, "beta"),
                new McpToolAdapter("mcp__a_b__alpha", "", Map.of(), underscored, "alpha"),
                builtin));

        assertEquals(List.of("mcp__a_b__zeta", truncated), manager.getRegisteredToolNames("a.b"));
        assertEquals(List.of("mcp__a_b__alpha", "mcp__a_b__beta"), manager.getRegisteredToolNames("a_b"));
        assertEquals(List.of(), manager.getRegisteredToolNames("missing"));
        manager.shutdown();
    }

    @Test
    void removeServerUnregistersToolsInsideRegistryLock() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        Object lock = registryLock(manager);
        McpServerConnection conn = connection("srv");
        java.util.concurrent.atomic.AtomicBoolean heldDuringScan = new java.util.concurrent.atomic.AtomicBoolean();
        when(tools.getAllTools()).thenAnswer(invocation -> {
            heldDuringScan.set(Thread.holdsLock(lock));
            return List.of(new McpToolAdapter("mcp__srv__tool", "", Map.of(), conn, "tool"));
        });
        connections(manager).put("srv", conn);

        assertTrue(manager.removeServer("srv"));

        // 摘除连接与按名注销同在锁内，同名新连接无法插在两者之间被误删工具
        assertTrue(heldDuringScan.get(), "removeServer must unregister while holding registryLock");
        verify(tools).unregister("mcp__srv__tool");
        verify(conn).close();
        manager.shutdown();
    }

    @Test
    void restartServerInstallsFreshConnectionAndDropsToolsOfClosedOne() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        McpServerConnection old = connection("srv");
        // SDK 传输不建网络连接，connect() 直接置 CONNECTED、工具清单为空
        when(old.getConfig()).thenReturn(new McpServerConfig("srv", McpTransportType.SDK, null,
                List.of(), Map.of(), null, Map.of(), McpConfigScope.USER));
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__srv__stale", "", Map.of(), old, "stale")));
        connections(manager).put("srv", old);

        manager.restartServer("srv");

        McpServerConnection installed = connections(manager).get("srv");
        assertTrue(installed != null && installed != old, "restart must install a new connection object");
        assertEquals(McpConnectionStatus.CONNECTED, installed.getStatus());
        verify(old).close();
        verify(tools).unregister("mcp__srv__stale");
        manager.shutdown();
    }

    @Test
    void restartServerSupersededDuringRestartLeavesReplacementToolsAlone() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        McpServerConnection old = connection("srv");
        McpServerConnection replacement = connection("srv");
        when(old.getConfig()).thenReturn(new McpServerConfig("srv", McpTransportType.SDK, null,
                List.of(), Map.of(), null, Map.of(), McpConfigScope.USER));
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__srv__tool", "", Map.of(), replacement, "tool")));
        connections(manager).put("srv", old);
        // 模拟重启关闭旧连接期间，同名 addServer 装入了新连接并注册了工具
        doAnswer(invocation -> {
            connections(manager).put("srv", replacement);
            return null;
        }).when(old).close();

        manager.restartServer("srv");

        assertSame(replacement, connections(manager).get("srv"));
        verify(tools, never()).unregister(anyString());
        verify(tools, never()).registerDynamic(any());
        verify(replacement, never()).close();
        manager.shutdown();
    }

    @Test
    void installConnectionRejectsNormalizedNameConflictInsideLock() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpClientManager manager = newManager(tools, mock(McpCapabilityRegistryService.class));
        setRunning(manager, true);
        Method next = McpClientManager.class.getDeclaredMethod("nextGeneration", String.class);
        next.setAccessible(true);
        long generation = (long) next.invoke(manager, "a.b");
        // a.b 通过了 addServer 开头的预检，建连期间 a_b 抢先装入
        McpServerConnection sibling = connection("a_b");
        connections(manager).put("a_b", sibling);
        McpServerConnection candidate = connection("a.b");

        Method install = McpClientManager.class.getDeclaredMethod(
                "installConnection", String.class, long.class, McpServerConnection.class);
        install.setAccessible(true);
        java.lang.reflect.InvocationTargetException thrown = assertThrows(
                java.lang.reflect.InvocationTargetException.class,
                () -> install.invoke(manager, "a.b", generation, candidate));

        assertTrue(thrown.getCause() instanceof IllegalArgumentException);
        assertTrue(thrown.getCause().getMessage().startsWith("MCP_SERVER_NAME_CONFLICT"));
        assertFalse(connections(manager).containsKey("a.b"));
        assertSame(sibling, connections(manager).get("a_b"));
        verify(candidate).close();
        verify(sibling, never()).close();
        manager.shutdown();
    }

    @Test
    void addServerTrustedPathStillInstallsAndSyncsAfterConnectGuard() throws Exception {
        ToolRegistry tools = mock(ToolRegistry.class);
        McpApprovalService approval = mock(McpApprovalService.class);
        when(approval.isTrusted(any())).thenReturn(true);
        McpCapabilityRegistryService registry = mock(McpCapabilityRegistryService.class);
        when(registry.isServiceEnabled("srv")).thenReturn(true);
        McpClientManager manager = new McpClientManager(
                mock(McpConfiguration.class), mock(McpConfigurationResolver.class), tools,
                approval, registry, mock(Environment.class),
                mock(SimpMessagingTemplate.class), mock(WebSocketSessionManager.class),
                mock(SchemaCompressor.class), mock(McpRootsProvider.class),
                mock(McpProgressTracker.class), mock(QueryEngine.class));
        setRunning(manager, true);
        McpServerConnection previous = connection("srv");
        when(tools.getAllTools()).thenReturn(List.of(
                new McpToolAdapter("mcp__srv__old_only", "", Map.of(), previous, "old_only")));
        connections(manager).put("srv", previous);
        // SDK 传输不建网络连接，connect() 直接置 CONNECTED、工具清单为空
        McpServerConfig trusted = new McpServerConfig("srv", McpTransportType.SDK, null,
                List.of(), Map.of(), null, Map.of(), McpConfigScope.USER);

        McpServerConnection installed = manager.addServer(trusted);

        // installConnection 与 syncServerTools 已移出 try：可信出口仍必须安装新连接并清掉旧适配器
        assertEquals(McpConnectionStatus.CONNECTED, installed.getStatus());
        assertSame(installed, connections(manager).get("srv"));
        verify(previous).close();
        verify(tools).unregister("mcp__srv__old_only");
        manager.shutdown();
    }

    private static Object registryLock(McpClientManager manager) throws Exception {
        Field field = McpClientManager.class.getDeclaredField("registryLock");
        field.setAccessible(true);
        return field.get(manager);
    }

    private static McpClientManager newManager(ToolRegistry tools, McpCapabilityRegistryService registry) {
        return new McpClientManager(
                mock(McpConfiguration.class), mock(McpConfigurationResolver.class), tools,
                mock(McpApprovalService.class), registry,
                mock(Environment.class), mock(SimpMessagingTemplate.class),
                mock(WebSocketSessionManager.class), mock(SchemaCompressor.class),
                mock(McpRootsProvider.class), mock(McpProgressTracker.class), mock(QueryEngine.class));
    }

    private static McpServerConnection connection(String name) {
        McpServerConnection connection = mock(McpServerConnection.class);
        when(connection.getName()).thenReturn(name);
        return connection;
    }

    private static void syncServerTools(McpClientManager manager, McpServerConnection conn,
                                        long generation) throws Exception {
        Method method = McpClientManager.class.getDeclaredMethod(
                "syncServerTools", McpServerConnection.class, long.class);
        method.setAccessible(true);
        method.invoke(manager, conn, generation);
    }

    private static long generationOf(McpClientManager manager, String serverId) throws Exception {
        Method method = McpClientManager.class.getDeclaredMethod("generationOf", String.class);
        method.setAccessible(true);
        return (long) method.invoke(manager, serverId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, McpServerConnection> connections(McpClientManager manager) throws Exception {
        Field field = McpClientManager.class.getDeclaredField("connections");
        field.setAccessible(true);
        return (Map<String, McpServerConnection>) field.get(manager);
    }

    private static void setRunning(McpClientManager manager, boolean running) throws Exception {
        Field field = McpClientManager.class.getDeclaredField("running");
        field.setAccessible(true);
        field.set(manager, running);
    }

    private static void scheduleDelayed(McpClientManager manager, String id,
                                        McpServerConnection connection) throws Exception {
        Method method = McpClientManager.class.getDeclaredMethod(
                "scheduleDelayedReconnect", String.class, McpServerConnection.class);
        method.setAccessible(true);
        method.invoke(manager, id, connection);
    }
}
