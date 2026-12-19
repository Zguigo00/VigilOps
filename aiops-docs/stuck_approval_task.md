# 政府项目审批任务卡单（StuckApprovalTask）排查手册

## 告警定义与触发条件
- **告警名称**：`StuckApprovalTask`
- **受影响服务**：`rust-approval-api`、`ai-defect-analyzer`、`postgresql`
- **触发阈值**：`project_reviews` 表中存在状态持续为 `ANALYZING` 超过 10 分钟且未写入 `defect_report` 的新增审批项目。
- **业务影响**：经办人页面一直显示“AI 缺陷分析中”，无法流转至人工复核或退回补正环节。

## 常见根因分类
1. **AI 分析超时后未回写失败状态**：`ai-defect-analyzer` 触发 `tokio::time::error::Elapsed` 或 429 限流异常退出，但任务状态机缺少 `finally`/超时补偿，状态永久停在 `ANALYZING`。
2. **数据库更新被行锁阻塞**：AI 报告已经生成，但在执行 `UPDATE project_reviews SET status='DEFECTS_FOUND'` 时被另一条 `idle in transaction` 会话的 `ShareLock` 锁住。
3. **异步工作进程重启丢任务**：内存队列中的在途审核任务随进程重启丢失，数据库记录未被重新扫描拉起。

## 标准排查步骤
1. 调用 `executeReadOnlyQuery` 执行 `SELECT project_id, status, updated_at FROM project_reviews WHERE status = 'ANALYZING' LIMIT 20` 确认卡单范围与卡住时长。
2. 调用 `inspectDatabaseHealth` 检查是否存在针对 `project_reviews` 表的 `blocked_locks` 锁阻塞。
3. 调用 `queryLogs` 分别检索 `rust-approval-api` 与 `ai-defect-analyzer` 中对应 `project_id`（如 `PRJ-2026-0839`）的轨迹，判定卡在文档解析、知识库检索、AI 推理还是结果写库哪一步。

## 止血与修复方案
- **卡单恢复**：先解除数据库锁阻塞或恢复大模型限流，随后由审批后台对超时超过 15 分钟的 `ANALYZING` 任务执行安全重试（幂等重跑缺陷分析）。
- **状态机加固**：引入数据库级任务租约（`lease_expires_at`）与定时巡检补偿（扫出超时 `ANALYZING` 任务自动重试或转 `FAILED_RETRYABLE` 并告警），杜绝永久僵尸审批单。
