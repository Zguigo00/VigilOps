# Rust 审批主服务不可用与 5xx 激增（RustServiceUnavailable）排查手册

## 告警定义与触发条件
- **告警名称**：`RustServiceUnavailable`
- **受影响服务**：`rust-approval-api`
- **触发阈值**：`/health` 探针连续 3 次探测失败（连接拒绝或返回非 200），或 HTTP 5xx 错误率在 5 分钟内超过 5%。
- **业务影响**：政府项目申报提交、知识库管理与缺陷报告查询全部不可用。

## 常见根因分类
1. **依赖数据库完全不可达或连接池打满**：PostgreSQL 重启、网络隔离或 `sqlx::Error::PoolTimedOut` 级联导致全部接口返回 500。
2. **进程 OOM 崩溃或未捕获 Panic**：大文档解析触发 OOM Kill，或某个外部 JSON 解析 `unwrap()` 引发线程 panic。
3. **启动配置错误或端口冲突**：环境变量缺失（数据库 DSN、AI API Key）导致服务重启失败循环。

## 标准排查步骤
1. 调用 `probeTargetService` 主动探测 Rust 服务 `/health` 接口，确认是进程彻底不可达还是返回 5xx。
2. 调用 `queryLogs` 查询 `rust-approval-api` 主题，筛选 `level=ERROR`，检查 `500`、`panic`、`PoolTimedOut`、`connection refused` 堆栈。
3. 调用 `inspectDatabaseHealth` 排除底层 PostgreSQL 宕机或连接耗尽引发的级联故障。

## 止血与修复方案
- **紧急恢复**：若进程已退出先确认崩溃日志（是否 OOM 或配置缺失），修复后重启服务并用 `probeTargetService` 复验 `/health` 返回 HTTP 200。
- **稳定性加固**：Rust 业务代码严禁在请求路径使用 `.unwrap()`/`.expect()`；配置 `/health` 区分存活探针（liveness）与就绪探针（readiness，检查 DB 连接），避免短暂依赖抖动误杀进程。
