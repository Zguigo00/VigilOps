package org.example.agent.chat;

import org.example.agent.tool.DateTimeTools;
import org.example.agent.tool.InternalDocsTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class McpToolManagerRoleFilterTest {

    @Test
    void degradesGracefullyWhenMcpServerIsOffline() {
        ToolCallbackProvider brokenProvider = mock(ToolCallbackProvider.class);
        when(brokenProvider.getToolCallbacks()).thenThrow(new RuntimeException("Connection refused: localhost:9901"));

        McpToolManager manager = new McpToolManager(
                brokenProvider,
                new DateTimeTools(),
                mock(InternalDocsTools.class)
        );

        ToolCallback[] callbacks = assertDoesNotThrow(manager::getAllMcpToolCallbacks);
        assertEquals(0, callbacks.length);
        assertFalse(manager.isMcpConnected());
    }

    @Test
    void enforcesStrictPerRoleToolWhitelistIsolation() {
        ToolCallback[] allMcp = new ToolCallback[]{
                mockTool("getAvailableLogTopics"),
                mockTool("queryLogs"),
                mockTool("queryPrometheusAlerts"),
                mockTool("probeTargetService"),
                mockTool("inspectDatabaseHealth"),
                mockTool("querySlowQueries"),
                mockTool("executeReadOnlyQuery"),
                mockTool("searchTechDocs")
        };
        ToolCallbackProvider provider = () -> allMcp;

        McpToolManager manager = new McpToolManager(
                provider,
                new DateTimeTools(),
                mock(InternalDocsTools.class)
        );

        assertTrue(manager.isMcpConnected());
        assertEquals(8, manager.getDiscoveredToolNames().size());

        List<String> kbTools = Arrays.stream(manager.filterMcpToolsForRole(AgentRole.KB))
                .map(cb -> cb.getToolDefinition().name()).toList();
        assertEquals(List.of("searchTechDocs"), kbTools);

        List<String> dbaTools = Arrays.stream(manager.filterMcpToolsForRole(AgentRole.DBA))
                .map(cb -> cb.getToolDefinition().name()).toList();
        assertTrue(dbaTools.contains("inspectDatabaseHealth"));
        assertTrue(dbaTools.contains("querySlowQueries"));
        assertTrue(dbaTools.contains("executeReadOnlyQuery"));
        assertTrue(dbaTools.contains("queryLogs"));
        assertFalse(dbaTools.contains("probeTargetService"));
        assertFalse(dbaTools.contains("searchTechDocs"));

        List<String> generalTools = Arrays.stream(manager.filterMcpToolsForRole(AgentRole.GENERAL))
                .map(cb -> cb.getToolDefinition().name()).toList();
        assertEquals(8, generalTools.size());
    }

    @Test
    void fastFailsWithoutCallingBlockingProviderWhenServerUnreachable() {
        ToolCallbackProvider slowProvider = mock(ToolCallbackProvider.class);
        McpToolManager manager = new McpToolManager(
                slowProvider,
                new DateTimeTools(),
                mock(InternalDocsTools.class),
                "http://127.0.0.1:19999",
                300
        );

        long start = System.currentTimeMillis();
        ToolCallback[] cbs = manager.getAllMcpToolCallbacks();
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(0, cbs.length);
        assertFalse(manager.isMcpConnected());
        assertTrue(elapsed < 3000, "Must fail fast when MCP server is offline, took " + elapsed + "ms");
        verify(slowProvider, never()).getToolCallbacks();
    }

    private ToolCallback mockTool(String name) {
        ToolCallback cb = mock(ToolCallback.class);
        ToolDefinition def = mock(ToolDefinition.class);
        when(def.name()).thenReturn(name);
        when(cb.getToolDefinition()).thenReturn(def);
        return cb;
    }
}
