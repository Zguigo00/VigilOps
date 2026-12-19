# PostgreSQL 连接池耗尽与锁阻塞（PGConnectionPoolExhausted）排查手册

## 告警定义与触发条件
- **告警名称**：`PGConnectionPoolExhausted`
- **受影响服务**：`rust-approval-api`、`postgresql`
- **触发阈值**：Rust `sqlx` `PgPool` 连接使用率达到 95% 以上，接口频繁抛出 `sqlx::Error::PoolTimedOut`，或 PostgreSQL 存在超过 60 秒的锁等待。
- **业务影响**：`POST /api/v1/projects/review` 报 HTTP 500，新增政府项目审批无法提交或写回缺陷报告。

## 常见根因分类
1. **事务内执行外部 AI/HTTP 调用（核心诱因）**：Rust 代码在 `sqlx` 数据库事务中直接 `await` 大模型缺陷分析，导致大量会话停留在 `idle in transaction` 状态，持续霸占连接和行锁。
2. **全表扫描慢 SQL**：`project_reviews` 表按 `status` 和 `applicant_org LIKE '%...%'` 查询缺少复合索引或 GIN 三元组索引，触发 10 秒级 `Seq Scan`。
3. **长事务引发 `ShareLock` 锁链阻塞**：未提交事务锁住 `project_reviews` 热点行，导致后续状态更新语句全部排队超时。

## 标准排查步骤
1. 调用 `queryLogs` 查 `rust-approval-api`（关键字 `PoolTimedOut`）与 `postgresql-slow-log`（关键字 `idle in transaction`、`ShareLock`、`duration`）。
2. 调用 `inspectDatabaseHealth` 查看 PostgreSQL 活跃连接占比、`idle_in_transaction_count` 与 `blocked_locks` 阻塞源 PID。
3. 调用 `querySlowQueries` 获取耗时超过 2 秒的慢 SQL 及扫描行数，必要时用 `executeReadOnlyQuery` 执行 `SELECT pid, state, wait_event, query FROM pg_stat_activity WHERE state <> 'idle'` 交叉确认。
4. 如需确认 `sqlx` 连接池参数或 PostgreSQL 锁释放最佳实践，调用 `searchTechDocs` 检索 `sqlx::Error::PoolTimedOut`。

## 止血与修复方案
- **紧急止血**：由 DBA 确认后终止长期 `idle in transaction` 的阻塞会话（`SELECT pg_terminate_backend(<blocking_pid>)`），并在数据库层配置 `idle_in_transaction_session_timeout = '30s'`。
- **代码与索引修复**：彻底将 LLM 缺陷分析与文档解析移出数据库事务（采用“先落库 `PENDING` → 异步分析 → 短事务更新结果”）；为 `project_reviews(status, created_at DESC)` 建立复合索引并适度提升 `sqlx::PgPoolOptions::max_connections`。
