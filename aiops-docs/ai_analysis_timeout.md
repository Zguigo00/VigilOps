# AI 项目缺陷分析超时（AIAnalysisTimeout）排查手册

## 告警定义与触发条件
- **告警名称**：`AIAnalysisTimeout`
- **受影响服务**：`ai-defect-analyzer`、`rust-approval-api`
- **触发阈值**：政府项目申报书 AI 缺陷分析 P99 响应耗时超过 30 秒，或连续 3 次出现 `tokio::time::error::Elapsed` / `HTTP 429 Throttling.RateQuota`。
- **业务影响**：新增政府项目审核提交后长期停留在 `ANALYZING` 状态，无法产出项目缺陷分析报告。

## 常见根因分类
1. **上游大模型限流（429 Throttling）**：高峰期并发提交多个项目审批，触发大模型 RPM/TPM 配额限制，重试退避累积导致总耗时超 60 秒。
2. **申报书上下文过长未截断**：包含超长预算表格或百页附件，直接拼进单次 Prompt（超过 18000 tokens）引起模型推理变慢。
3. **同步阻塞在 HTTP 请求线程**：Rust 接口未把 AI 缺陷分析放入异步后台任务队列，导致客户端连接提前断开。

## 标准排查步骤
1. 调用 `queryPrometheusAlerts` 确认 `AIAnalysisTimeout` 持续时长与受影响实例。
2. 调用 `queryLogs` 查询 `ai-defect-analyzer` 主题，关键字搜索 `timeout`、`429`、`Throttling`、`Elapsed`，确认是上游限流还是 Prompt 过长。
3. 调用 `inspectDatabaseHealth` 与 `executeReadOnlyQuery` 查询 `SELECT project_id, status FROM project_reviews WHERE status = 'ANALYZING' LIMIT 20`，评估积压审批单数量。
4. 若日志出现未知大模型错误码，调用 `searchTechDocs` 查询官方限流与错误码说明。

## 止血与修复方案
- **短期止血**：降低 `ai-defect-analyzer` 并发度（Tokio Semaphore 限制最大并发 ≤ 4），开启指数退避重试与 45s 单次请求超时保护。
- **长期修复**：对超长申报书改为“按章节分片审查 + 汇总缺陷（Map-Reduce）”，严格限制单次 Prompt 上下文 ≤ 8000 tokens，并将 AI 分析彻底异步化为状态机任务。
