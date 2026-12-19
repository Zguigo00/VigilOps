package org.example.agent.orchestrator;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphRepresentation;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import jakarta.annotation.PostConstruct;
import org.example.agent.aiops.PlanExecuteReplanService;
import org.example.agent.chat.AgentRole;
import org.example.agent.chat.ChatReActAgentService;
import org.example.agent.index.KnowledgeIndexAgent;
import org.example.report.IncidentReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * 顶层统一图编排调度器（Spring AI Alibaba StateGraph）
 * 将 Knowledge Index、Chat ReAct、Plan-Execute-Replan 三类 Agent 统一纳入同一状态图路由调度。
 */
@Service
public class UnifiedAgentOrchestrator {

    private static final Logger logger = LoggerFactory.getLogger(UnifiedAgentOrchestrator.class);

    public static final String MODE_INDEX = "INDEX";
    public static final String MODE_CHAT = "CHAT";
    public static final String MODE_AIOPS = "AIOPS";

    private static final String KEY_MODE = "mode";
    private static final String KEY_FILE_PATH = "file_path";
    private static final String KEY_SESSION_ID = "session_id";
    private static final String KEY_ROLE = "role";
    private static final String KEY_QUESTION = "question";
    private static final String KEY_ALERT_CONTEXT = "alert_context";
    private static final String KEY_TRIGGER_SOURCE = "trigger_source";
    private static final String KEY_INCIDENT_ID = "incident_id";
    private static final String KEY_INDEX_RESULT = "index_result";
    private static final String KEY_CHAT_ANSWER = "chat_answer";
    private static final String KEY_INCIDENT_REPORT = "incident_report";

    private final KnowledgeIndexAgent knowledgeIndexAgent;
    private final ChatReActAgentService chatReActAgentService;
    private final PlanExecuteReplanService planExecuteReplanService;

    private StateGraph orchestratorGraph;
    private CompiledGraph compiledGraph;

    public UnifiedAgentOrchestrator(
            KnowledgeIndexAgent knowledgeIndexAgent,
            ChatReActAgentService chatReActAgentService,
            PlanExecuteReplanService planExecuteReplanService) {
        this.knowledgeIndexAgent = knowledgeIndexAgent;
        this.chatReActAgentService = chatReActAgentService;
        this.planExecuteReplanService = planExecuteReplanService;
    }

    @PostConstruct
    public void init() {
        try {
            KeyStrategyFactory keyFactory = () -> {
                Map<String, KeyStrategy> s = new HashMap<>();
                for (String key : new String[]{
                        KEY_MODE, KEY_FILE_PATH, KEY_SESSION_ID, KEY_ROLE, KEY_QUESTION,
                        KEY_ALERT_CONTEXT, KEY_TRIGGER_SOURCE, KEY_INCIDENT_ID,
                        KEY_INDEX_RESULT, KEY_CHAT_ANSWER, KEY_INCIDENT_REPORT}) {
                    s.put(key, new ReplaceStrategy());
                }
                return s;
            };

            orchestratorGraph = new StateGraph("oncall_unified_orchestrator", keyFactory)
                    .addNode("route_intent", AsyncNodeAction.node_async(state -> Map.of()))
                    .addNode("knowledge_index", AsyncNodeAction.node_async(this::knowledgeIndexNode))
                    .addNode("chat_react", AsyncNodeAction.node_async(this::chatReactNode))
                    .addNode("plan_execute_replan", AsyncNodeAction.node_async(this::planExecuteReplanNode))
                    .addEdge(StateGraph.START, "route_intent")
                    .addConditionalEdges(
                            "route_intent",
                            AsyncEdgeAction.edge_async(state -> state.value(KEY_MODE).map(Object::toString).orElse(MODE_CHAT)),
                            Map.of(
                                    MODE_INDEX, "knowledge_index",
                                    MODE_CHAT, "chat_react",
                                    MODE_AIOPS, "plan_execute_replan"
                            )
                    )
                    .addEdge("knowledge_index", StateGraph.END)
                    .addEdge("chat_react", StateGraph.END)
                    .addEdge("plan_execute_replan", StateGraph.END);

            compiledGraph = orchestratorGraph.compile();
            logger.info("UnifiedAgentOrchestrator 顶层状态图编译完成（INDEX / CHAT / AIOPS 三路统一调度）");
        } catch (Exception e) {
            throw new IllegalStateException("UnifiedAgentOrchestrator 初始化失败: " + e.getMessage(), e);
        }
    }

    public KnowledgeIndexAgent.IndexGraphResult dispatchIndex(String filePath) {
        Map<String, Object> input = new HashMap<>();
        input.put(KEY_MODE, MODE_INDEX);
        input.put(KEY_FILE_PATH, filePath);
        Optional<OverAllState> state = invokeGraph(input);
        return state.flatMap(s -> s.value(KEY_INDEX_RESULT))
                .filter(KnowledgeIndexAgent.IndexGraphResult.class::isInstance)
                .map(KnowledgeIndexAgent.IndexGraphResult.class::cast)
                .orElseGet(() -> new KnowledgeIndexAgent.IndexGraphResult(false, filePath, "", java.util.List.of(), 0, 0L, "图调度未返回索引结果"));
    }

    public String dispatchChat(String sessionId, AgentRole role, String question) {
        Map<String, Object> input = new HashMap<>();
        input.put(KEY_MODE, MODE_CHAT);
        input.put(KEY_SESSION_ID, sessionId == null ? "" : sessionId);
        input.put(KEY_ROLE, role != null ? role.getCode() : AgentRole.GENERAL.getCode());
        input.put(KEY_QUESTION, question);
        Optional<OverAllState> state = invokeGraph(input);
        return state.flatMap(s -> s.value(KEY_CHAT_ANSWER))
                .map(Object::toString)
                .orElse("未能生成回答");
    }

    public Flux<NodeOutput> dispatchChatStream(String sessionId, AgentRole role, String question) throws GraphRunnerException {
        return chatReActAgentService.streamChat(sessionId, role, question);
    }

    public void recordChatTurn(String sessionId, AgentRole role, String question, String answer) {
        chatReActAgentService.recordTurn(sessionId, role, question, answer);
    }

    public IncidentReport dispatchAiOps(String alertContextJson, String triggerSource, String existingIncidentId) {
        Map<String, Object> input = new HashMap<>();
        input.put(KEY_MODE, MODE_AIOPS);
        input.put(KEY_ALERT_CONTEXT, alertContextJson == null ? "" : alertContextJson);
        input.put(KEY_TRIGGER_SOURCE, triggerSource == null ? "manual" : triggerSource);
        if (existingIncidentId != null) {
            input.put(KEY_INCIDENT_ID, existingIncidentId);
        }
        Optional<OverAllState> state = invokeGraph(input);
        return state.flatMap(s -> s.value(KEY_INCIDENT_REPORT))
                .filter(IncidentReport.class::isInstance)
                .map(IncidentReport.class::cast)
                .orElseThrow(() -> new IllegalStateException("图调度未返回 IncidentReport"));
    }

    public IncidentReport dispatchAiOpsStream(String alertContextJson, String triggerSource, BiConsumer<String, String> eventConsumer) {
        return planExecuteReplanService.executeStreaming(alertContextJson, triggerSource, eventConsumer);
    }

    public String getTopologyMermaid() {
        return orchestratorGraph.getGraph(GraphRepresentation.Type.MERMAID, "OnCallAgent Unified Graph").content();
    }

    private Optional<OverAllState> invokeGraph(Map<String, Object> input) {
        try {
            return compiledGraph.invoke(input);
        } catch (Exception e) {
            throw new RuntimeException("统一图编排执行失败: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> knowledgeIndexNode(OverAllState state) {
        String filePath = state.value(KEY_FILE_PATH).map(Object::toString).orElse("");
        KnowledgeIndexAgent.IndexGraphResult res = knowledgeIndexAgent.indexFile(filePath);
        return Map.of(KEY_INDEX_RESULT, res);
    }

    private Map<String, Object> chatReactNode(OverAllState state) throws Exception {
        String sid = state.value(KEY_SESSION_ID).map(Object::toString).orElse("");
        AgentRole role = AgentRole.fromCode(state.value(KEY_ROLE).map(Object::toString).orElse("general"));
        String q = state.value(KEY_QUESTION).map(Object::toString).orElse("");
        String answer = chatReActAgentService.chat(sid, role, q);
        return Map.of(KEY_CHAT_ANSWER, answer);
    }

    private Map<String, Object> planExecuteReplanNode(OverAllState state) {
        String alertCtx = state.value(KEY_ALERT_CONTEXT).map(Object::toString).orElse("");
        String source = state.value(KEY_TRIGGER_SOURCE).map(Object::toString).orElse("manual");
        String incId = state.value(KEY_INCIDENT_ID).map(Object::toString).orElse(null);
        IncidentReport report = planExecuteReplanService.executeAndRecord(alertCtx, source, incId);
        return Map.of(KEY_INCIDENT_REPORT, report);
    }
}
