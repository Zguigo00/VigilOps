package org.example.agent.aiops;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.SupervisorAgent;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.agent.chat.AgentRole;
import org.example.agent.chat.ChatReActAgentService;
import org.example.agent.chat.McpToolManager;
import org.example.report.IncidentReport;
import org.example.report.IncidentReportStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * Plan-Execute-Replan 多 Agent 自动运维服务
 * - 基于 SupervisorAgent + planner_agent(兼 Replanner) + executor_agent；
 * - 通过 CompileConfig.recursionLimit 设置硬步数上限防死循环；
 * - 使用 supervisorAgent.stream() 输出真实节点/工具执行进度事件与分阶段耗时；
 * - 全流程报告持久化到 IncidentReportStore。
 */
@Service
public class PlanExecuteReplanService {

    private static final Logger logger = LoggerFactory.getLogger(PlanExecuteReplanService.class);

    private final ChatReActAgentService chatReActAgentService;
    private final McpToolManager toolManager;
    private final IncidentReportStore reportStore;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${aiops.max-steps:16}")
    private int maxSteps = 16;

    public PlanExecuteReplanService(
            ChatReActAgentService chatReActAgentService,
            McpToolManager toolManager,
            IncidentReportStore reportStore) {
        this.chatReActAgentService = chatReActAgentService;
        this.toolManager = toolManager;
        this.reportStore = reportStore;
    }

    /**
     * 同步执行（供 Webhook 异步线程与顶层编排图调用）
     */
    public IncidentReport executeAndRecord(String alertContextJson, String triggerSource, String existingIncidentId) {
        return executeInternal(alertContextJson, triggerSource, existingIncidentId, null);
    }

    /**
     * 真流式执行（供前端 /api/ai_ops SSE 实时推送 stage/tool/content/metrics）
     */
    public IncidentReport executeStreaming(
            String alertContextJson,
            String triggerSource,
            BiConsumer<String, String> eventConsumer) {
        return executeInternal(alertContextJson, triggerSource, null, eventConsumer);
    }

    private IncidentReport executeInternal(
            String alertContextJson,
            String triggerSource,
            String existingIncidentId,
            BiConsumer<String, String> eventConsumer) {
        long startMs = System.currentTimeMillis();
        IncidentReport report = (existingIncidentId != null)
                ? reportStore.findById(existingIncidentId).orElseGet(() -> reportStore.createRunning(null, triggerSource, List.of()))
                : reportStore.createRunning("manual-" + startMs, triggerSource, List.of());

        Map<String, Long> stageDurations = new LinkedHashMap<>();
        long lastNodeTs = startMs;
        String lastNode = "init";

        emit(eventConsumer, "stage", "🚀 启动 Plan-Execute-Replan 多 Agent 排障图（硬上限 " + maxSteps + " 步）");

        try {
            DashScopeChatModel chatModel = chatReActAgentService.getOrCreateChatModel(0.25, 8000);
            ToolCallback[] mcpTools = toolManager.getAllMcpToolCallbacks();
            Object[] localTools = toolManager.getLocalMethodToolsForRole(AgentRole.GENERAL);

            emit(eventConsumer, "stage", "🔌 已装载 " + mcpTools.length + " 个 MCP 外部工具与 " + localTools.length + " 个本地工具");

            SupervisorAgent supervisor = buildSupervisorAgent(chatModel, localTools, mcpTools);
            String taskPrompt = buildTaskPrompt(alertContextJson);

            AtomicReference<OverAllState> lastStateRef = new AtomicReference<>();
            StringBuilder fallbackText = new StringBuilder();

            Flux<NodeOutput> flux = supervisor.stream(taskPrompt);
            for (NodeOutput output : flux.toIterable()) {
                long now = System.currentTimeMillis();
                String node = output.node() != null ? output.node() : "graph_node";
                if (!node.equals(lastNode)) {
                    stageDurations.merge(lastNode, now - lastNodeTs, Long::sum);
                    lastNode = node;
                    lastNodeTs = now;
                    emit(eventConsumer, "stage", formatNodeStage(node));
                }
                if (output.state() != null) {
                    lastStateRef.set(output.state());
                }
                if (output instanceof StreamingOutput streamingOutput) {
                    OutputType type = streamingOutput.getOutputType();
                    if (type == OutputType.AGENT_TOOL_FINISHED) {
                        emit(eventConsumer, "tool", "🔧 节点 [" + node + "] 工具调用完成");
                    } else if (type == OutputType.AGENT_MODEL_STREAMING && streamingOutput.message() != null) {
                        String text = streamingOutput.message().getText();
                        if (text != null && !text.isEmpty()) {
                            fallbackText.append(text);
                        }
                    }
                }
            }
            stageDurations.merge(lastNode, System.currentTimeMillis() - lastNodeTs, Long::sum);

            String finalReport = extractFinalReport(lastStateRef.get())
                    .orElseGet(() -> fallbackText.length() > 0
                            ? fallbackText.toString()
                            : "# 告警分析报告\n\n⚠️ 多 Agent 流程已结束，但未提取到结构化报告内容。");

            long totalMs = System.currentTimeMillis() - startMs;
            reportStore.complete(report.getId(), finalReport, stageDurations, totalMs);

            emit(eventConsumer, "stage", "✅ 根因分析完成，正在输出《告警分析报告》（总耗时 " + String.format("%.1fs", totalMs / 1000.0) + "）");
            emitReportChunks(eventConsumer, finalReport);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("incidentId", report.getId());
            metrics.put("totalDurationMs", totalMs);
            metrics.put("stageDurationsMs", stageDurations);
            emit(eventConsumer, "metrics", mapper.writeValueAsString(metrics));

            return reportStore.findById(report.getId()).orElse(report);
        } catch (Exception e) {
            long totalMs = System.currentTimeMillis() - startMs;
            logger.error("Plan-Execute-Replan 排障失败", e);
            reportStore.fail(report.getId(), e.getMessage(), totalMs);
            emit(eventConsumer, "error", "AI Ops 排障失败: " + e.getMessage());
            return reportStore.findById(report.getId()).orElse(report);
        }
    }

    private SupervisorAgent buildSupervisorAgent(DashScopeChatModel chatModel, Object[] localTools, ToolCallback[] mcpTools) {
        ReactAgent planner = buildSubAgent(
                "planner_agent",
                "负责拆解告警、制定排查计划、根据执行证据再规划，并在 FINISH 时输出固定模板《告警分析报告》",
                chatModel,
                buildPlannerPrompt(),
                localTools,
                mcpTools,
                "planner_plan"
        );
        ReactAgent executor = buildSubAgent(
                "executor_agent",
                "负责执行 planner_agent 当前计划中的第一步，调用 MCP/RAG 工具采集真实证据并回传 JSON",
                chatModel,
                buildExecutorPrompt(),
                localTools,
                mcpTools,
                "executor_feedback"
        );

        CompileConfig compileConfig = CompileConfig.builder()
                .recursionLimit(Math.max(4, maxSteps))
                .build();

        return SupervisorAgent.builder()
                .name("ai_ops_supervisor")
                .description("负责 Plan-Execute-Replan 闭环调度的总控 Supervisor Agent")
                .model(chatModel)
                .systemPrompt(buildSupervisorPrompt())
                .subAgents(List.of(planner, executor))
                .compileConfig(compileConfig)
                .build();
    }

    private ReactAgent buildSubAgent(
            String name, String description, DashScopeChatModel model, String prompt,
            Object[] localTools, ToolCallback[] mcpTools, String outputKey) {
        var builder = ReactAgent.builder()
                .name(name)
                .description(description)
                .model(model)
                .systemPrompt(prompt)
                .outputKey(outputKey);
        if (localTools != null && localTools.length > 0) {
            builder.methodTools(localTools);
        }
        if (mcpTools != null && mcpTools.length > 0) {
            builder.tools(mcpTools);
        }
        return builder.build();
    }

    private Optional<String> extractFinalReport(OverAllState state) {
        if (state == null) return Optional.empty();
        return state.value("planner_plan")
                .map(val -> val instanceof AssistantMessage am ? am.getText() : val.toString())
                .filter(s -> s != null && !s.isBlank());
    }

    private String formatNodeStage(String node) {
        return switch (node) {
            case "planner_agent" -> "🧠 [Planner / Replanner] 正在分析当前告警与已有证据，制定下一步排查计划...";
            case "executor_agent" -> "⚙️ [Executor] 正在执行当前排查步骤并调用 MCP 工具取证...";
            case "ai_ops_supervisor" -> "🧭 [Supervisor] 正在评估执行反馈并路由下一节点...";
            default -> "📍 图节点流转: " + node;
        };
    }

    private void emitReportChunks(BiConsumer<String, String> consumer, String reportText) {
        if (consumer == null || reportText == null) return;
        int chunkSize = 80;
        for (int i = 0; i < reportText.length(); i += chunkSize) {
            consumer.accept("content", reportText.substring(i, Math.min(i + chunkSize, reportText.length())));
        }
    }

    private void emit(BiConsumer<String, String> consumer, String type, String data) {
        if (consumer != null) {
            consumer.accept(type, data);
        }
    }

    private String buildTaskPrompt(String alertContextJson) {
        if (alertContextJson != null && !alertContextJson.isBlank()) {
            return "你是企业级 SRE，刚刚通过告警 Webhook 收到如下线上告警（目标业务：Rust + PostgreSQL 政府项目审批与 AI 缺陷分析系统）：\n"
                    + alertContextJson
                    + "\n\n请严格执行 **规划 → 工具取证 → 再规划** 闭环（结合内部 Runbook 检索、日志查询、数据库只读诊断、服务探针与联网检索），最终按照固定 Markdown 模板输出《告警分析报告》。严禁编造数据。";
        }
        return "你是企业级 SRE，接到了自动化告警排查任务（目标业务：Rust + PostgreSQL 政府项目审批与 AI 缺陷分析系统）。请先查询当前活跃告警，结合内部知识库 Runbook、MCP 日志查询、数据库只读诊断与联网查询工具，执行 **规划 → 执行 → 再规划** 闭环，并最终严格按 Markdown 模板输出《告警分析报告》。禁止编造任何未查询到的数据。";
    }

    private String buildPlannerPrompt() {
        return """
                你是 Planner Agent，同时承担 Replanner 角色：
                1. 读取任务输入 {input} 与 Executor 最近反馈 {executor_feedback}。
                2. 优先调 queryPrometheusAlerts（若输入未包含告警详情）与 queryInternalDocs 检索对应 Runbook（每次回复只调用一个工具，拿到结果后再决定下一步），拆解清晰、可执行的排查步骤。
                3. 在尚未收集完足够证据时，输出简洁 JSON：{"decision":"EXECUTE","step":"具体第一步","tools":["工具名"],"context":"补充参数"}。
                4. 同一方向或工具连续 3 次失败/无数据时必须停止该方向，并在最终报告结论中如实说明。
                5. 当证据充分决定结束（decision=FINISH）时，**不要输出 JSON**，直接从 `# 告警分析报告` 开始输出纯 Markdown 报告，严格包含以下章节：
                   - `## 📋 活跃告警清单`（Markdown 表格：告警名称 | 级别 | 目标服务 | 持续时间 | 状态）
                   - `## 🔍 告警根因分析`（按告警分节：症状描述、日志/数据库证据、根因结论）
                   - `## 🛠️ 止血与修复方案`（已执行排查步骤、短期止血建议、长期修复建议）
                   - `## 📊 总结与风险评估`（整体评估、关键发现、后续建议）
                严禁编造日志、SQL 结果或指标数值。
                """;
    }

    private String buildExecutorPrompt() {
        return """
                你是 Executor Agent，只执行 Planner 最新输出 {planner_plan} 中的**第一步**：
                - 每次回复只调用一个工具（queryInternalDocs、queryPrometheusAlerts、probeTargetService、getAvailableLogTopics、queryLogs、inspectDatabaseHealth、querySlowQueries、executeReadOnlyQuery、searchTechDocs），拿到结果后再调用下一个。
                - 遇到工具返回错误或空结果时如实记录错误与参数，绝不编造；同一工具连续失败 3 次返回 FAILED。
                - 返回结构化 JSON 写入 executor_feedback：
                  {"status":"SUCCESS|FAILED","summary":"简明结论","evidence":"引用的真实日志/指标/SQL证据","nextHint":"给 Planner 的下一步建议"}
                """;
    }

    private String buildSupervisorPrompt() {
        return """
                你是 AI Ops Supervisor，负责在 planner_agent、executor_agent 与 FINISH 之间进行受控图编排：
                1. 任务启动或需要重规划时调用 planner_agent。
                2. 当 planner_agent 输出 decision=EXECUTE 时，调用 executor_agent 执行第一步。
                3. 拿到 executor_agent 反馈后，再调用 planner_agent 汇总证据或继续规划，直到 planner_agent 直接输出完整的 `# 告警分析报告` Markdown 后选择 FINISH。
                4. 最多不超过 4 轮 Execute，避免冗余调用；如连续 3 次失败则立即收尾并如实报告。
                只允许在 planner_agent、executor_agent 与 FINISH 之间做出选择。
                """;
    }
}
