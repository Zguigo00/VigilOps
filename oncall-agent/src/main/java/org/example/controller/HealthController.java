package org.example.controller;

import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.ShowCollectionsResponse;
import io.milvus.param.R;
import io.milvus.param.collection.ShowCollectionsParam;
import org.example.agent.chat.ChatReActAgentService;
import org.example.agent.chat.McpToolManager;
import org.example.agent.index.KnowledgeIndexAgent;
import org.example.agent.orchestrator.UnifiedAgentOrchestrator;
import org.example.report.IncidentReportStore;
import org.example.service.LocalVectorStore;
import org.example.service.VectorEmbeddingService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统健康检查与图编排拓扑控制器
 */
@RestController
public class HealthController {

    @Autowired(required = false)
    private MilvusServiceClient milvusClient;

    private final LocalVectorStore localVectorStore;
    private final McpToolManager mcpToolManager;
    private final VectorEmbeddingService embeddingService;
    private final ChatReActAgentService chatReActAgentService;
    private final UnifiedAgentOrchestrator orchestrator;
    private final KnowledgeIndexAgent knowledgeIndexAgent;
    private final IncidentReportStore reportStore;

    public HealthController(
            LocalVectorStore localVectorStore,
            McpToolManager mcpToolManager,
            VectorEmbeddingService embeddingService,
            ChatReActAgentService chatReActAgentService,
            UnifiedAgentOrchestrator orchestrator,
            KnowledgeIndexAgent knowledgeIndexAgent,
            IncidentReportStore reportStore) {
        this.localVectorStore = localVectorStore;
        this.mcpToolManager = mcpToolManager;
        this.embeddingService = embeddingService;
        this.chatReActAgentService = chatReActAgentService;
        this.orchestrator = orchestrator;
        this.knowledgeIndexAgent = knowledgeIndexAgent;
        this.reportStore = reportStore;
    }

    @GetMapping("/api/health")
    public ResponseEntity<Map<String, Object>> fullHealth() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("service", "oncall-agent");
        body.put("vectorMode", milvusClient == null ? "local" : "milvus");
        body.put("milvusEnabled", milvusClient != null);
        body.put("chunks", localVectorStore.size());
        body.put("dashscopeConfigured", embeddingService.isConfigured() && chatReActAgentService.isLlmConfigured());
        List<String> mcpTools = mcpToolManager.getDiscoveredToolNames();
        body.put("mcpConnected", !mcpTools.isEmpty());
        body.put("mcpToolCount", mcpTools.size());
        body.put("discoveredMcpTools", mcpTools);
        body.put("incidentStats", reportStore.getLatencyStats());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/milvus/health")
    public ResponseEntity<Map<String, Object>> milvusHealth() {
        Map<String, Object> result = new LinkedHashMap<>();
        if (milvusClient == null) {
            result.put("message", "ok");
            result.put("mode", "local");
            result.put("milvusEnabled", false);
            result.put("chunks", localVectorStore.size());
            return ResponseEntity.ok(result);
        }
        try {
            R<ShowCollectionsResponse> response = milvusClient.showCollections(ShowCollectionsParam.newBuilder().build());
            if (response.getStatus() == 0) {
                result.put("message", "ok");
                result.put("mode", "milvus");
                result.put("milvusEnabled", true);
                result.put("collections", response.getData().getCollectionNamesList());
                return ResponseEntity.ok(result);
            }
            result.put("message", response.getMessage());
            return ResponseEntity.status(503).body(result);
        } catch (Exception e) {
            result.put("error", e.getMessage());
            return ResponseEntity.status(503).body(result);
        }
    }

    @GetMapping("/api/graph/topology")
    public ResponseEntity<Map<String, Object>> graphTopology() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("unifiedOrchestratorMermaid", orchestrator.getTopologyMermaid());
        data.put("knowledgeIndexMermaid", knowledgeIndexAgent.getGraphRepresentation());
        return ResponseEntity.ok(Map.of("code", 200, "message", "success", "data", data));
    }
}
