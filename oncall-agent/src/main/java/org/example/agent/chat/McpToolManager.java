package org.example.agent.chat;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.example.agent.tool.DateTimeTools;
import org.example.agent.tool.InternalDocsTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 统一工具管理器：
 * - 对 MCP Server 先执行快速健康探测（600ms 超时 + 3 秒状态缓存），服务端离线时立即降级不触发 30s 阻塞重试；
 * - 按专家角色白名单严格过滤本地与远端 MCP 工具。
 */
@Component
public class McpToolManager {

    private static final Logger logger = LoggerFactory.getLogger(McpToolManager.class);
    private static final long HEALTH_CACHE_TTL_MS = 3_000L;

    private final ToolCallbackProvider mcpToolProvider;
    private final DateTimeTools dateTimeTools;
    private final InternalDocsTools internalDocsTools;
    private final String mcpServerBaseUrl;
    private final OkHttpClient probeClient;

    private volatile long lastProbeTs = 0L;
    private volatile boolean lastProbeHealthy = false;

    @Autowired
    public McpToolManager(
            @Autowired(required = false) ToolCallbackProvider mcpToolProvider,
            DateTimeTools dateTimeTools,
            InternalDocsTools internalDocsTools,
            @Value("${spring.ai.mcp.client.sse.connections.oncall-ops.url:}") String mcpServerBaseUrl) {
        this(mcpToolProvider, dateTimeTools, internalDocsTools, mcpServerBaseUrl, 600);
    }

    McpToolManager(
            ToolCallbackProvider mcpToolProvider,
            DateTimeTools dateTimeTools,
            InternalDocsTools internalDocsTools) {
        this(mcpToolProvider, dateTimeTools, internalDocsTools, "", 600);
    }

    McpToolManager(
            ToolCallbackProvider mcpToolProvider,
            DateTimeTools dateTimeTools,
            InternalDocsTools internalDocsTools,
            String mcpServerBaseUrl,
            int probeTimeoutMs) {
        this.mcpToolProvider = mcpToolProvider;
        this.dateTimeTools = dateTimeTools;
        this.internalDocsTools = internalDocsTools;
        this.mcpServerBaseUrl = mcpServerBaseUrl == null ? "" : mcpServerBaseUrl.trim();
        int timeout = Math.max(100, probeTimeoutMs);
        this.probeClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofMillis(timeout))
                .readTimeout(Duration.ofMillis(timeout))
                .callTimeout(Duration.ofMillis(timeout))
                .followRedirects(false)
                .build();
    }

    public ToolCallback[] getAllMcpToolCallbacks() {
        if (mcpToolProvider == null) {
            return new ToolCallback[0];
        }
        if (!isMcpEndpointReachable()) {
            return new ToolCallback[0];
        }
        try {
            ToolCallback[] callbacks = mcpToolProvider.getToolCallbacks();
            return callbacks != null ? callbacks : new ToolCallback[0];
        } catch (Exception e) {
            logger.warn("获取 MCP Server 工具失败（将降级仅使用本地工具）: {}", e.getMessage());
            lastProbeHealthy = false;
            lastProbeTs = System.currentTimeMillis();
            return new ToolCallback[0];
        }
    }

    public boolean isMcpConnected() {
        return getAllMcpToolCallbacks().length > 0;
    }

    public List<String> getDiscoveredToolNames() {
        ToolCallback[] cbs = getAllMcpToolCallbacks();
        if (cbs.length == 0) {
            return Collections.emptyList();
        }
        return Arrays.stream(cbs)
                .map(cb -> cb.getToolDefinition().name())
                .toList();
    }

    public ToolCallback[] filterMcpToolsForRole(AgentRole role) {
        AgentRole effective = role != null ? role : AgentRole.GENERAL;
        ToolCallback[] all = getAllMcpToolCallbacks();
        return Arrays.stream(all)
                .filter(cb -> effective.allowsTool(cb.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
    }

    public Object[] getLocalMethodToolsForRole(AgentRole role) {
        AgentRole effective = role != null ? role : AgentRole.GENERAL;
        List<Object> local = new ArrayList<>();
        if (dateTimeTools != null && effective.allowsTool(DateTimeTools.TOOL_GET_CURRENT_DATETIME)) {
            local.add(dateTimeTools);
        }
        if (internalDocsTools != null && effective.allowsTool(InternalDocsTools.TOOL_QUERY_INTERNAL_DOCS)) {
            local.add(internalDocsTools);
        }
        return local.toArray();
    }

    private boolean isMcpEndpointReachable() {
        if (mcpServerBaseUrl.isEmpty()) {
            return true; // 单元测试直接注入 mock provider 时跳过网络探测
        }
        long now = System.currentTimeMillis();
        if (now - lastProbeTs < HEALTH_CACHE_TTL_MS) {
            return lastProbeHealthy;
        }
        String healthUrl = mcpServerBaseUrl.endsWith("/")
                ? mcpServerBaseUrl + "health"
                : mcpServerBaseUrl + "/health";
        boolean ok = false;
        try {
            Request req = new Request.Builder().url(healthUrl).get().build();
            try (Response resp = probeClient.newCall(req).execute()) {
                ok = resp.isSuccessful();
            }
        } catch (Exception e) {
            logger.debug("MCP Server 快速探测未就绪 ({}): {}", healthUrl, e.getMessage());
        }
        lastProbeHealthy = ok;
        lastProbeTs = now;
        return ok;
    }
}
