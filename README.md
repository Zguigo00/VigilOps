# OnCallAgent v2

> 基于 **Spring Boot 3.2 + Spring AI Alibaba + 真 MCP 双模块架构** 的企业级智能运维（AIOps）与 RAG 知识库平台（零 Docker 本地一键启动）。
> 核心使用场景：监控与自动排查 **Rust + PostgreSQL 政府项目审批系统**（知识库上传、AI 项目缺陷分析、PostgreSQL 连接池与审批卡单）。

## 核心架构亮点

1. **模块化三类 Agent + 顶层统一图编排**：基于 Spring AI Alibaba `StateGraph` / `CompiledGraph` / `ReactAgent` / `SupervisorAgent`，实现 `KnowledgeIndexAgent`（4 节点索引状态图）、多角色 `ChatReActAgent` 与 `PlanExecuteReplanService`（硬步数上限 + 真流式进度），由 `UnifiedAgentOrchestrator` 统一图编排调度，支持 `/api/graph/topology` 导出 Mermaid 拓扑。
2. **真 MCP 双模块外部工具集**：独立 `oncall-mcp-server`（`9901` 端口）通过标准 **MCP SSE (JSON-RPC)** 暴露 4 类 8 个外部工具（日志查询、Prometheus/服务探针告警、PostgreSQL & MySQL 严格只读诊断、联网技术检索），`oncall-agent`（`9900` 端口）自动发现并按角色白名单隔离调用。
3. **混合 RAG 知识库与可验证 85%+ 自动评测**：内置 6 篇面向 Rust 政府审批系统的排障手册（`aiops-docs/`），支持标题面包屑分片、超长段落切分、批量向量化与混合关键词加权检索；内置 24 题基准集与 `POST /api/rag/evaluate` 自动网格调优（`chunkSize × topK`），可实测复现 `StrictHit@K ≥ 85%`。
4. **多角色流式对话与工程容错**：支持 4 种真实专家角色切换（全能助手 / 值班 SRE / DBA 专家 / 知识库顾问），使用标准 `List<Message>` 结构化滑动窗口与 TTL 淘汰，支持 SSE 真流式输出、MCP 离线降级与无 Key 惰性降级启动。
5. **端到端告警自动化闭环**：提供 `POST /api/alerts/webhook`（兼容 Alertmanager 与自定义推送，支持批量合并、60s 指纹去重、`?force=true` 演示强制触发及 `resolved` 回写），自动走完排障闭环并落盘《告警分析报告》与分阶段/P95 响应耗时统计。

## 目录结构

```text
OnCallAgent/
├── pom.xml                       # 父级 Maven 聚合 POM
├── start-local.ps1 / stop-local.ps1  # Windows 零 Docker 一键启停脚本
├── application-local.yml         # 本地私有密钥覆写（已加入 .gitignore，切勿提交）
├── aiops-docs/                   # 6 篇 Rust 政府项目审批系统专属 Runbook
├── oncall-mcp-server/            # 子模块 1：独立 MCP 工具服务端 (Port 9901)
└── oncall-agent/                 # 子模块 2：核心 Agent 编排与 Web 控制台 (Port 9900)
```

## 快速启动（零 Docker）

### 1. 配置 DashScope API Key
在环境变量设置 `DASHSCOPE_API_KEY`，或在项目根目录创建 `application-local.yml`（已被 `.gitignore` 忽略）：
```yaml
spring:
  ai:
    dashscope:
      api-key: your-dashscope-api-key
dashscope:
  api:
    key: your-dashscope-api-key
```

### 2. 一键启动双服务
```powershell
.\start-local.ps1
```
启动完成后打开：
- **Web 控制台**：`http://localhost:9900`
- **系统健康与 MCP 工具发现状态**：`http://localhost:9900/api/health`
- **MCP 服务端健康**：`http://localhost:9901/health`

停止服务：
```powershell
.\stop-local.ps1
```

## 核心接口速查

- **一键导入 6 篇 Rust 审批 Runbook**：`POST /api/knowledge/import-docs`
- **运行 RAG 网格调优评测**：`POST /api/rag/evaluate`（`{"mode":"auto"}` 或 `{"mode":"lexical"}`），查询缓存：`GET /api/rag/evaluate/latest`
- **多角色流式对话**：`POST /api/chat_stream`（`{"Id":"s1","Role":"dba","Question":"..."}`）
- **查看角色清单**：`GET /api/roles`
- **一键 AI Ops 流式排障**：`POST /api/ai_ops`
- **Alertmanager Webhook 接入**：`POST /api/alerts/webhook`（支持 `?force=true`）
- **历史排障报告与耗时统计**：`GET /api/ai_ops/reports`
- **查看真实图编排拓扑**：`GET /api/graph/topology`

## 对接真实 Rust 审批服务 / PostgreSQL / Docker Milvus

1. **接真实 Rust 审批服务与 PostgreSQL**：编辑 `oncall-mcp-server/src/main/resources/application.yml`，切换 `mcp.logs.mode: file`（配置 Rust 日志路径）、`mcp.prometheus.mode: probe`（填 Rust `/health` URL）或 `prometheus`、`mcp.db.mode: jdbc`（填 PostgreSQL/MySQL 只读 JDBC 连接与 `dialect`）。
2. **后续接入 Docker Milvus**：启动 Milvus 后，在 `oncall-agent/src/main/resources/application.yml` 将 `milvus.enabled` 改为 `true` 即可无缝切换。
