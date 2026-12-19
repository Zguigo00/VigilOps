# 审批知识库检索慢与召回异常（RagRetrievalSlow）排查手册

## 告警定义与触发条件
- **告警名称**：`RagRetrievalSlow`
- **受影响服务**：`rag-knowledge-pipeline`
- **触发阈值**：审批知识库向量检索平均延迟超过 1500ms，或单次项目合规比对召回结果为空/误召回废止政策。
- **业务影响**：AI 缺陷分析缺少准确政策条款依据，或整个审批预审链路被检索环节拖慢。

## 常见根因分类
1. **TopK 参数过大与分块粒度不合理**：一次召回 `topK >= 10` 或分块超过 1500 字符，既增加向量检索与网络传输耗时，又在 Prompt 中引入大量噪声。
2. **向量索引未加载或参数失配**：Milvus 集合未执行 `loadCollection`，或 IVF 索引 `nprobe` 配置过高/未建索引退化为全量暴力扫描。
3. **Embedding 同步串行调用**：批量文档上传或高频查询逐条调 Embedding API，造成接口排队等待。

## 标准排查步骤
1. 调用 `queryLogs` 查询 `rag-knowledge-pipeline` 主题，关键字搜索 `slow`、`embedding`、`latency`，确认耗时卡在 Embedding 向量化还是向量库检索。
2. 检查近期是否有大批量政策文件并发上传占满 `spawn_blocking` 线程池。
3. 若报 `collection not loaded` 或检索异常，调用 `searchTechDocs` 查询 Milvus 索引加载与参数调优建议。

## 止血与修复方案
- **参数调优**：将知识库分块固定在 `600~800` 字符、重叠 `100` 字符，`topK` 收敛至 `3` 并开启混合关键词加权与最低相似度阈值过滤（`minScore >= 0.15`）。
- **性能优化**：向量化改为每批 ≤ 10 条的批量接口；检查向量库集合已加载并建立 `IVF_FLAT`（万级以下）或 `HNSW`（百万级以上）索引。
