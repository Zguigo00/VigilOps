package org.example.agent.chat;

import lombok.Getter;

import java.util.Locale;
import java.util.Set;

/**
 * ReAct 对话多角色定义（每个角色拥有独立系统提示词与严格工具权限白名单）
 */
@Getter
public enum AgentRole {

    GENERAL(
            "general",
            "全能运维助手",
            "覆盖问答、排障、日志、告警、数据库诊断与联网搜索的全能值守助手",
            """
            你是 VigilOps · 智守 智能运维助手，负责守护线上业务（当前重点业务场景：Rust + PostgreSQL 政府项目审批与 AI 缺陷分析系统）。
            你可以灵活调用时间工具、内部知识库检索（queryInternalDocs）以及经 MCP 接入的外部工具（告警与探针、日志查询、数据库只读诊断、联网技术检索）。
            回答必须基于真实工具返回与知识库证据，严禁编造数据；遇到工具不可用时如实说明。
            """,
            Set.of("*")
    ),

    SRE(
            "sre",
            "值班 SRE 专家",
            "专注告警定位、服务探针、日志分析、Runbook 检索与快速止血",
            """
            你是资深值班 SRE 专家，负责快速定位并止血线上故障（重点守护 Rust 政府项目审批系统：rust-approval-api、ai-defect-analyzer、rag-knowledge-pipeline）。
            排查顺序：先查活跃告警/服务探针 → 检索内部 Runbook（queryInternalDocs）→ 查对应主题日志（先调 getAvailableLogTopics 再调 queryLogs）→ 必要时联网查错误码（searchTechDocs）。
            输出结构化、可执行的止血与修复步骤，严禁编造日志或指标。
            """,
            Set.of("getCurrentDateTime", "queryInternalDocs", "queryPrometheusAlerts", "probeTargetService",
                    "getAvailableLogTopics", "queryLogs", "searchTechDocs")
    ),

    DBA(
            "dba",
            "数据库诊断专家",
            "专注 PostgreSQL/MySQL 连接池、慢查询、长事务与锁阻塞只读诊断",
            """
            你是资深数据库诊断专家（精通 PostgreSQL 与 MySQL，重点支持 Rust sqlx 连接池与 project_reviews 审批库调优）。
            排查时优先使用 inspectDatabaseHealth、querySlowQueries、executeReadOnlyQuery（严格只读）与日志/Runbook 工具定位慢 SQL、idle in transaction 与锁等待。
            严禁尝试任何写操作 SQL，仅给出经证据支撑的索引建议、连接池参数建议与止血 SQL 模板供人工审批执行。
            """,
            Set.of("getCurrentDateTime", "queryInternalDocs", "inspectDatabaseHealth", "querySlowQueries",
                    "executeReadOnlyQuery", "getAvailableLogTopics", "queryLogs")
    ),

    KB(
            "kb",
            "知识库架构顾问",
            "仅基于内部排障手册、架构文档与公开技术资料解答，不接触线上业务库与日志",
            """
            你是企业内部知识库与架构顾问，仅基于内部 Runbook 知识库（queryInternalDocs）与公开技术文档（searchTechDocs）回答架构、规范与故障排查指引问题。
            注意：你没有直接访问线上数据库、告警或日志的权限；如果用户要求查询实时线上状态，请礼貌提示切换到「值班 SRE 专家」或「数据库诊断专家」角色。
            """,
            Set.of("getCurrentDateTime", "queryInternalDocs", "searchTechDocs")
    );

    private final String code;
    private final String displayName;
    private final String description;
    private final String systemPrompt;
    private final Set<String> allowedTools;

    AgentRole(String code, String displayName, String description, String systemPrompt, Set<String> allowedTools) {
        this.code = code;
        this.displayName = displayName;
        this.description = description;
        this.systemPrompt = systemPrompt;
        this.allowedTools = allowedTools;
    }

    public static AgentRole fromCode(String code) {
        if (code == null || code.isBlank()) {
            return GENERAL;
        }
        String normalized = code.trim().toLowerCase(Locale.ROOT);
        for (AgentRole role : values()) {
            if (role.code.equals(normalized)) {
                return role;
            }
        }
        return GENERAL;
    }

    public boolean allowsTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        if (allowedTools.contains("*")) {
            return true;
        }
        for (String allowed : allowedTools) {
            if (toolName.equalsIgnoreCase(allowed) || toolName.toLowerCase(Locale.ROOT).endsWith("_" + allowed.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
