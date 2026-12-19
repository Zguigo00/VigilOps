# 申报书大文档解析内存飙升（DocParseHighMemory）排查手册

## 告警定义与触发条件
- **告警名称**：`DocParseHighMemory`
- **受影响服务**：`rag-knowledge-pipeline`、`rust-approval-api`
- **触发阈值**：文档解析与知识库入库进程 RSS 内存使用率持续超过 85%（如超过 3.4GB/4GB），或出现 `OOMKilled` 容器/进程重启。
- **业务影响**：上传百页政府工程可行性研究报告或扫描版 PDF 时服务内存打满，触发 OOM 导致所有在途审批请求中断。

## 常见根因分类
1. **大 PDF 一次性全量读入内存**：超过 40MB 的扫描件 PDF 通过 `pdf_extract` 一次性解压图像与字节缓冲，峰值内存可达原文件体积的 10~15 倍。
2. **并发解析无背压控制**：多个审批员同时上传大型申报书与政策汇编，6 个以上阻塞任务在 `tokio::task::spawn_blocking` 并发展开，瞬时吃光 RSS。
3. **大字节缓冲未及时释放**：原始文件 `Vec<u8>` 与提取文本在异步任务生命周期结束前一直驻留堆内存。

## 标准排查步骤
1. 调用 `queryPrometheusAlerts` 确认 `DocParseHighMemory` 当前 RSS 占用与持续时间。
2. 调用 `queryLogs` 查询 `rag-knowledge-pipeline` 主题，搜索 `memory`、`OOM`、`pdf_extract`、`spawn_blocking`，定位触发尖峰的具体文件名与并发数。
3. 调用 `searchTechDocs` 搜索 `Rust pdf_extract OOM Semaphore` 参考流式内存控制方案。

## 止血与修复方案
- **短期止血**：在网关/API 入口限制单文件上传上限（≤ 30MB），并限制同时解析大文档的并发槽位（Tokio `Semaphore::new(2)`）。
- **长期修复**：大文件先落盘临时目录再按页流式解析，单页处理完立即 `drop` 缓冲区；将重型文档解析拆分为独立 Worker 进程并配置内存 cgroup 软限。
