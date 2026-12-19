package org.example.mcp.config;

import org.example.mcp.tool.AlertMetricsMcpTool;
import org.example.mcp.tool.DatabaseMcpTool;
import org.example.mcp.tool.LogQueryMcpTool;
import org.example.mcp.tool.WebSearchMcpTool;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 将 4 大运维工具类注册为 MCP Server 对外暴露的 ToolCallbackProvider
 */
@Configuration
public class McpToolRegistrationConfig {

    @Bean
    public ToolCallbackProvider oncallMcpTools(
            LogQueryMcpTool logQueryMcpTool,
            AlertMetricsMcpTool alertMetricsMcpTool,
            DatabaseMcpTool databaseMcpTool,
            WebSearchMcpTool webSearchMcpTool) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(logQueryMcpTool, alertMetricsMcpTool, databaseMcpTool, webSearchMcpTool)
                .build();
    }
}
