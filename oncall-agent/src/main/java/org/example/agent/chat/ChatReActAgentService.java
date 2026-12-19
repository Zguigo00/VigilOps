package org.example.agent.chat;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import org.example.memory.SessionMemoryManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 多角色 Chat ReAct Agent 服务
 * - 复用缓存的 DashScopeChatModel（惰性初始化，无 Key 不阻塞应用启动）；
 * - 按 AgentRole 严格隔离系统提示词与本地/MCP 工具白名单；
 * - 使用结构化 List<Message> 多轮记忆调用 ReactAgent。
 */
@Service
public class ChatReActAgentService {

    private static final Logger logger = LoggerFactory.getLogger(ChatReActAgentService.class);

    private final McpToolManager toolManager;
    private final SessionMemoryManager sessionMemoryManager;
    private final Map<String, DashScopeChatModel> modelCache = new ConcurrentHashMap<>();

    @Value("${spring.ai.dashscope.api-key:}")
    private String dashScopeApiKey;

    @Value("${spring.ai.dashscope.chat.options.model:qwen-plus}")
    private String chatModelName;

    public ChatReActAgentService(McpToolManager toolManager, SessionMemoryManager sessionMemoryManager) {
        this.toolManager = toolManager;
        this.sessionMemoryManager = sessionMemoryManager;
    }

    public boolean isLlmConfigured() {
        return dashScopeApiKey != null && !dashScopeApiKey.trim().isEmpty();
    }

    public DashScopeChatOptions buildChatOptions(double temperature, int maxTokens) {
        String resolvedModel = (chatModelName == null || chatModelName.isBlank())
                ? DashScopeChatModel.DEFAULT_MODEL_NAME : chatModelName;
        DashScopeChatOptions options = DashScopeChatOptions.builder()
                .withModel(resolvedModel)
                .withTemperature(temperature)
                .withMaxToken(maxTokens)
                .withTopP(0.9)
                .build();
        // Spring AI Alibaba 1.1.0.0-RC2 流式工具合并器仅支持单条消息内单次 tool_call，必须关闭 parallelToolCalls
        options.setParallelToolCalls(Boolean.FALSE);
        return options;
    }

    public DashScopeChatModel getOrCreateChatModel(double temperature, int maxTokens) {
        if (!isLlmConfigured()) {
            throw new IllegalStateException("DASHSCOPE_API_KEY 未配置，请在环境变量或 application-local.yml 中设置有效的 DashScope API Key");
        }
        String cacheKey = chatModelName + "_" + temperature + "_" + maxTokens;
        return modelCache.computeIfAbsent(cacheKey, k -> {
            DashScopeApi api = DashScopeApi.builder().apiKey(dashScopeApiKey).build();
            return DashScopeChatModel.builder()
                    .dashScopeApi(api)
                    .defaultOptions(buildChatOptions(temperature, maxTokens))
                    .build();
        });
    }

    public String chat(String sessionId, AgentRole role, String question) throws GraphRunnerException {
        AgentRole effectiveRole = role != null ? role : AgentRole.GENERAL;
        String sid = sessionMemoryManager.ensureSessionId(sessionId);
        List<Message> messages = buildConversationMessages(sid, question);
        ReactAgent agent = buildRoleReactAgent(effectiveRole);
        var response = agent.call(messages);
        String answer = response.getText();
        sessionMemoryManager.appendTurn(sid, effectiveRole, question, answer);
        return answer;
    }

    public Flux<NodeOutput> streamChat(String sessionId, AgentRole role, String question) throws GraphRunnerException {
        AgentRole effectiveRole = role != null ? role : AgentRole.GENERAL;
        String sid = sessionMemoryManager.ensureSessionId(sessionId);
        List<Message> messages = buildConversationMessages(sid, question);
        ReactAgent agent = buildRoleReactAgent(effectiveRole);
        return agent.stream(messages);
    }

    public void recordTurn(String sessionId, AgentRole role, String question, String answer) {
        sessionMemoryManager.appendTurn(sessionId, role, question, answer);
    }

    private List<Message> buildConversationMessages(String sessionId, String question) {
        List<Message> history = new ArrayList<>(sessionMemoryManager.getMessages(sessionId));
        history.add(new UserMessage(question));
        return history;
    }

    private ReactAgent buildRoleReactAgent(AgentRole role) {
        DashScopeChatModel model = getOrCreateChatModel(0.5, 2500);
        Object[] localTools = toolManager.getLocalMethodToolsForRole(role);
        ToolCallback[] mcpTools = toolManager.filterMcpToolsForRole(role);
        logger.info("构建 Chat ReAct Agent: role={}, localTools={}, mcpTools={}",
                role.getCode(), localTools.length, mcpTools.length);

        var builder = ReactAgent.builder()
                .name("chat_react_" + role.getCode())
                .model(model)
                .systemPrompt(role.getSystemPrompt());
        if (localTools.length > 0) {
            builder.methodTools(localTools);
        }
        if (mcpTools.length > 0) {
            builder.tools(mcpTools);
        }
        return builder.build();
    }
}
