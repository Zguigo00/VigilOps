package org.example.controller;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import lombok.Getter;
import lombok.Setter;
import org.example.agent.chat.AgentRole;
import org.example.agent.orchestrator.UnifiedAgentOrchestrator;
import org.example.memory.SessionMemoryManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 统一对话与 AI Ops 控制器
 * - 全部请求经 UnifiedAgentOrchestrator 图编排调度；
 * - 支持 4 专家角色切换、结构化 List<Message> 多轮记忆、SSE 真流式对话与 AIOps 节点进度流。
 */
@RestController
@RequestMapping("/api")
public class ChatController {

    private static final Logger logger = LoggerFactory.getLogger(ChatController.class);

    private final UnifiedAgentOrchestrator orchestrator;
    private final SessionMemoryManager sessionMemoryManager;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public ChatController(UnifiedAgentOrchestrator orchestrator, SessionMemoryManager sessionMemoryManager) {
        this.orchestrator = orchestrator;
        this.sessionMemoryManager = sessionMemoryManager;
    }

    @GetMapping("/roles")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> listRoles() {
        List<Map<String, Object>> roles = Arrays.stream(AgentRole.values())
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", r.getCode());
                    m.put("displayName", r.getDisplayName());
                    m.put("description", r.getDescription());
                    m.put("allowedTools", r.getAllowedTools());
                    return m;
                })
                .toList();
        return ResponseEntity.ok(ApiResponse.success(roles));
    }

    @PostMapping("/chat")
    public ResponseEntity<ApiResponse<ChatResponse>> chat(@RequestBody ChatRequest request) {
        try {
            if (request == null || request.getQuestion() == null || request.getQuestion().trim().isEmpty()) {
                return ResponseEntity.ok(ApiResponse.success(ChatResponse.error("问题内容不能为空")));
            }
            String sessionId = sessionMemoryManager.ensureSessionId(request.getId());
            AgentRole role = AgentRole.fromCode(request.getRole());
            logger.info("收到同步对话 - SessionId: {}, Role: {}, Question: {}", sessionId, role.getCode(), request.getQuestion());

            String answer = orchestrator.dispatchChat(sessionId, role, request.getQuestion());
            return ResponseEntity.ok(ApiResponse.success(ChatResponse.success(answer, role.getCode(), role.getDisplayName())));
        } catch (Exception e) {
            logger.error("同步对话失败", e);
            return ResponseEntity.ok(ApiResponse.success(ChatResponse.error(e.getMessage())));
        }
    }

    @PostMapping(value = "/chat_stream", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter chatStream(@RequestBody ChatRequest request) {
        SseEmitter emitter = new SseEmitter(300_000L);

        if (request == null || request.getQuestion() == null || request.getQuestion().trim().isEmpty()) {
            sendSse(emitter, SseMessage.error("问题内容不能为空"));
            emitter.complete();
            return emitter;
        }

        String sessionId = sessionMemoryManager.ensureSessionId(request.getId());
        AgentRole role = AgentRole.fromCode(request.getRole());

        executor.execute(() -> {
            try {
                logger.info("收到流式对话 - SessionId: {}, Role: {}, Question: {}", sessionId, role.getCode(), request.getQuestion());
                StringBuilder fullAnswerBuilder = new StringBuilder();
                Flux<NodeOutput> stream = orchestrator.dispatchChatStream(sessionId, role, request.getQuestion());

                stream.subscribe(
                        output -> {
                            if (output instanceof StreamingOutput streamingOutput) {
                                OutputType type = streamingOutput.getOutputType();
                                if (type == OutputType.AGENT_MODEL_STREAMING && streamingOutput.message() != null) {
                                    String chunk = streamingOutput.message().getText();
                                    if (chunk != null && !chunk.isEmpty()) {
                                        fullAnswerBuilder.append(chunk);
                                        sendSse(emitter, SseMessage.content(chunk));
                                    }
                                } else if (type == OutputType.AGENT_TOOL_FINISHED) {
                                    sendSse(emitter, SseMessage.of("tool", "🔧 工具调用完成: " + output.node()));
                                }
                            }
                        },
                        error -> {
                            logger.error("流式对话失败", error);
                            sendSse(emitter, SseMessage.error(error.getMessage()));
                            emitter.completeWithError(error);
                        },
                        () -> {
                            String fullAnswer = fullAnswerBuilder.toString();
                            orchestrator.recordChatTurn(sessionId, role, request.getQuestion(), fullAnswer);
                            sendSse(emitter, SseMessage.done());
                            emitter.complete();
                        }
                );
            } catch (Exception e) {
                logger.error("流式对话初始化失败", e);
                sendSse(emitter, SseMessage.error(e.getMessage()));
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    @PostMapping(value = "/ai_ops", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter aiOps(@RequestBody(required = false) String alertContextJson) {
        SseEmitter emitter = new SseEmitter(600_000L);
        executor.execute(() -> {
            try {
                orchestrator.dispatchAiOpsStream(alertContextJson, "manual", (type, data) ->
                        sendSse(emitter, SseMessage.of(type, data)));
                sendSse(emitter, SseMessage.done());
                emitter.complete();
            } catch (Exception e) {
                logger.error("AI Ops 流式编排失败", e);
                sendSse(emitter, SseMessage.error("AI Ops 流程失败: " + e.getMessage()));
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    @PostMapping("/chat/clear")
    public ResponseEntity<ApiResponse<String>> clearChatHistory(@RequestBody ClearRequest request) {
        if (request == null || request.getId() == null || request.getId().isBlank()) {
            return ResponseEntity.ok(ApiResponse.error("会话ID不能为空"));
        }
        boolean cleared = sessionMemoryManager.clear(request.getId());
        return cleared
                ? ResponseEntity.ok(ApiResponse.success("会话历史已清空"))
                : ResponseEntity.ok(ApiResponse.error("会话不存在"));
    }

    @GetMapping("/chat/session/{sessionId}")
    public ResponseEntity<ApiResponse<SessionMemoryManager.SessionSummary>> getSessionInfo(@PathVariable String sessionId) {
        return sessionMemoryManager.getSessionSummary(sessionId)
                .map(s -> ResponseEntity.ok(ApiResponse.success(s)))
                .orElseGet(() -> ResponseEntity.ok(ApiResponse.error("会话不存在")));
    }

    private void sendSse(SseEmitter emitter, SseMessage msg) {
        try {
            emitter.send(SseEmitter.event().name("message").data(msg, MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            logger.debug("SSE 推送失败（客户端可能已断开）: {}", e.getMessage());
        }
    }

    @Setter
    @Getter
    public static class ChatRequest {
        @com.fasterxml.jackson.annotation.JsonProperty(value = "Id")
        @com.fasterxml.jackson.annotation.JsonAlias({"id", "ID"})
        private String Id;

        @com.fasterxml.jackson.annotation.JsonProperty(value = "Question")
        @com.fasterxml.jackson.annotation.JsonAlias({"question", "QUESTION"})
        private String Question;

        @com.fasterxml.jackson.annotation.JsonProperty(value = "Role")
        @com.fasterxml.jackson.annotation.JsonAlias({"role", "ROLE"})
        private String Role;
    }

    @Setter
    @Getter
    public static class ClearRequest {
        @com.fasterxml.jackson.annotation.JsonProperty(value = "Id")
        @com.fasterxml.jackson.annotation.JsonAlias({"id", "ID"})
        private String Id;
    }

    @Setter
    @Getter
    public static class ChatResponse {
        private boolean success;
        private String answer;
        private String role;
        private String roleName;
        private String errorMessage;

        public static ChatResponse success(String answer, String role, String roleName) {
            ChatResponse r = new ChatResponse();
            r.setSuccess(true);
            r.setAnswer(answer);
            r.setRole(role);
            r.setRoleName(roleName);
            return r;
        }

        public static ChatResponse error(String errorMessage) {
            ChatResponse r = new ChatResponse();
            r.setSuccess(false);
            r.setErrorMessage(errorMessage);
            return r;
        }
    }

    @Setter
    @Getter
    public static class SseMessage {
        private String type; // content | stage | tool | metrics | error | done
        private String data;

        public static SseMessage of(String type, String data) {
            SseMessage m = new SseMessage();
            m.setType(type);
            m.setData(data);
            return m;
        }

        public static SseMessage content(String data) { return of("content", data); }
        public static SseMessage error(String msg) { return of("error", msg); }
        public static SseMessage done() { return of("done", null); }
    }

    @Getter
    @Setter
    public static class ApiResponse<T> {
        private int code;
        private String message;
        private T data;

        public static <T> ApiResponse<T> success(T data) {
            ApiResponse<T> r = new ApiResponse<>();
            r.setCode(200);
            r.setMessage("success");
            r.setData(data);
            return r;
        }

        public static <T> ApiResponse<T> error(String message) {
            ApiResponse<T> r = new ApiResponse<>();
            r.setCode(500);
            r.setMessage(message);
            return r;
        }
    }
}
