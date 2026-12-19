# VigilOps · 智守 v1

> 基于 **Spring Boot 3.2 + Spring AI Alibaba + MCP 双模块架构** 的多 Agent 智能运维值守与排障平台（零 Docker 本地一键启动）。
> 典型监控场景：面向 **Rust + PostgreSQL 政府项目审批与 AI 缺陷分析系统**，实现「知识检索 + MCP 实时取证 + 动态规划排障」的端到端自动化值守。

## 核心技术亮点

1. **三类 Agent 统一图编排**：基于 Spring AI Alibaba `StateGraph` / `CompiledGraph` / `ReactAgent` / `SupervisorAgent` 构建顶层统一调度图（`UnifiedAgentOrchestrator`），统筹 `KnowledgeIndexAgent`（4 节点索引状态图）、多角色 `ChatReActAgent` 与 `PlanExecuteReplanService`（`Planner/Replanner + Executor` 协同、递归步数硬上限防死循环、全链路流式节点观测），支持 `/api/graph/topology` 导出实时 Mermaid 拓扑。
2. **独立 MCP 工具生态与安全防线**：拆分独立 `oncall-mcp-server`（`9901` 端口），通过标准 **MCP SSE (JSON-RPC)** 协议暴露日志查询、Prometheus/服务探针告警、PostgreSQL/MySQL 诊断与联网检索 4 类共 8 个工具；配套 4 层只读 SQL 门禁（`ReadOnlySqlGuard` + JDBC `readOnly` + 5s 超时 + 50 行上限）、SSRF 主机白名单禁重定向及 600ms 快速探活离线降级。
3. **混合 RAG 知识库与自动化评测调优**：内置 6 篇面向审批业务的排障手册（`aiops-docs/`），支持标题面包屑语义分片、超长段落切分、先向量化后切换的原子更新与「向量 + 术语词法」混合检索；自建 24 题基准集与 `POST /api/rag/evaluate` 全量网格调优（`chunkSize × topK`），在 `chunk=400 / topK=3` 下实测严格命中率达 **95.8%（MRR 0.958）**。
4. **多角色流式对话与工程容错**：支持全能助手 / 值班 SRE / DBA 专家 / 知识库顾问 4 类角色切换与工具白名单隔离，采用结构化 `List<Message>` 滑动窗口（6 轮）+ 120 分钟 TTL 与会话锁管理多轮记忆，通过 SSE 实时输出并支持配置隔离无 Key 降级启动与前端 `DOMPurify` 防 XSS。
5. **端到端告警自动化闭环**：接入 Alertmanager Webhook（`POST /api/alerts/webhook`），支持多条 `firing` 合并、写锁 60 秒原子去重、`?force=true` 强制演示、`resolved` 状态回写与重启僵尸单收敛，后台异步走完「告警接收 → 检索 → 规划取证 → 根因分析 → 运维报告」闭环并记录平均/P95 耗时，实测全链路约 **85s** 完成。

## 目录结构

```text
VigilOps/
├── pom.xml                           # 父级 Maven 聚合 POM
├── start-local.ps1 / stop-local.ps1  # Windows 零 Docker 一键启停脚本
├── application-local.yml             # 本地私有密钥覆写（已被 .gitignore 忽略）
├── aiops-docs/                       # 6 篇 Rust + PostgreSQL 审批业务排障 Runbook
├── docs/diagrams/                    # 系统全景架构图与告警排障时序图（可离线交互 HTML）
├── oncall-mcp-server/                # 子模块 1：独立 MCP 工具服务端 (Port 9901)
└── oncall-agent/                     # 子模块 2：多 Agent 编排引擎与 Web 控制台 (Port 9900)
```

## 快速启动（零 Docker）

### 1. 配置 DashScope API Key
在环境变量设置 `DASHSCOPE_API_KEY`，或在项目根目录创建 `application-local.yml`（已被 `.gitignore` 忽略；不配置也可降级启动并体验离线词法检索与单元测试）：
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
启动完成后访问：
- **Web 控制台**：`http://localhost:9900`
- **系统健康与 MCP 工具发现状态**：`http://localhost:9900/api/health`
- **MCP 服务端健康检查**：`http://localhost:9901/health`

停止服务：
```powershell
.\stop-local.ps1
```

## 核心接口速查

- **一键导入排障 Runbook**：`POST /api/knowledge/import-docs`
- **运行 RAG 网格调优评测**：`POST /api/rag/evaluate`（`{"mode":"auto"}` 或 `{"mode":"lexical"}`），查询最新报告：`GET /api/rag/evaluate/latest`
- **多角色流式对话**：`POST /api/chat_stream`（`{"Id":"s1","Role":"dba","Question":"..."}`）
- **查看角色与工具白名单**：`GET /api/roles`
- **一键 AI Ops 流式排障**：`POST /api/ai_ops`
- **Alertmanager Webhook 接入**：`POST /api/alerts/webhook`（支持 `?force=true`）
- **历史排障报告与 P95 统计**：`GET /api/ai_ops/reports`
- **查看图编排拓扑**：`GET /api/graph/topology`

## 对接生产环境（真实 Rust 服务 / PostgreSQL / Milvus）

1. **接入真实业务日志、探针与数据库**：编辑 `oncall-mcp-server/src/main/resources/application.yml`，切换 `mcp.logs.mode: file`（配置日志路径）、`mcp.prometheus.mode: probe` 或 `prometheus`、`mcp.db.mode: jdbc`（填 PostgreSQL/MySQL 只读 JDBC 连接与 `dialect`）。
2. **切换 Milvus 向量库**：启动 Milvus 后，在 `oncall-agent/src/main/resources/application.yml` 将 `milvus.enabled` 改为 `true` 即可无缝切换。
