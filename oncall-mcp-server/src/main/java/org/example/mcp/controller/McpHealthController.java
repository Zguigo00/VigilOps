package org.example.mcp.controller;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class McpHealthController {

    private final ToolCallbackProvider toolCallbackProvider;

    public McpHealthController(ToolCallbackProvider toolCallbackProvider) {
        this.toolCallbackProvider = toolCallbackProvider;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        List<String> toolNames = Arrays.stream(toolCallbackProvider.getToolCallbacks())
                .map(ToolCallback::getToolDefinition)
                .map(def -> def.name())
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("service", "oncall-mcp-server");
        body.put("protocol", "MCP-SSE");
        body.put("toolCount", toolNames.size());
        body.put("tools", toolNames);
        return ResponseEntity.ok(body);
    }
}
