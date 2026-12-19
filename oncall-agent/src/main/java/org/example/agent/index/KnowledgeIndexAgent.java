package org.example.agent.index;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphRepresentation;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.example.dto.DocumentChunk;
import org.example.service.DocumentChunkService;
import org.example.service.VectorIndexService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Knowledge Index Agent（基于 Spring AI Alibaba StateGraph 的 4 节点知识索引工作流）
 * 节点流转：START -> load_and_validate -> extract_metadata -> semantic_chunk -> batch_embed_and_store -> END
 */
@Service
public class KnowledgeIndexAgent {

    private static final Logger logger = LoggerFactory.getLogger(KnowledgeIndexAgent.class);
    private static final Pattern H1_PATTERN = Pattern.compile("^#\\s+(.+)$", Pattern.MULTILINE);

    private static final String KEY_FILE_PATH = "file_path";
    private static final String KEY_CONTENT = "raw_content";
    private static final String KEY_TITLE = "doc_title";
    private static final String KEY_TAGS = "doc_tags";
    private static final String KEY_CHUNKS = "doc_chunks";
    private static final String KEY_CHUNK_COUNT = "chunk_count";
    private static final String KEY_ERROR = "error";

    private final DocumentChunkService chunkService;
    private final VectorIndexService vectorIndexService;

    private StateGraph stateGraph;
    private CompiledGraph compiledGraph;

    public KnowledgeIndexAgent(DocumentChunkService chunkService, VectorIndexService vectorIndexService) {
        this.chunkService = chunkService;
        this.vectorIndexService = vectorIndexService;
    }

    @PostConstruct
    public void init() {
        try {
            KeyStrategyFactory keyFactory = () -> {
                Map<String, KeyStrategy> strategies = new HashMap<>();
                strategies.put(KEY_FILE_PATH, new ReplaceStrategy());
                strategies.put(KEY_CONTENT, new ReplaceStrategy());
                strategies.put(KEY_TITLE, new ReplaceStrategy());
                strategies.put(KEY_TAGS, new ReplaceStrategy());
                strategies.put(KEY_CHUNKS, new ReplaceStrategy());
                strategies.put(KEY_CHUNK_COUNT, new ReplaceStrategy());
                strategies.put(KEY_ERROR, new ReplaceStrategy());
                return strategies;
            };

            stateGraph = new StateGraph("knowledge_index_agent", keyFactory)
                    .addNode("load_and_validate", AsyncNodeAction.node_async(this::loadAndValidateNode))
                    .addNode("extract_metadata", AsyncNodeAction.node_async(this::extractMetadataNode))
                    .addNode("semantic_chunk", AsyncNodeAction.node_async(this::semanticChunkNode))
                    .addNode("batch_embed_and_store", AsyncNodeAction.node_async(this::batchEmbedAndStoreNode))
                    .addEdge(StateGraph.START, "load_and_validate")
                    .addEdge("load_and_validate", "extract_metadata")
                    .addEdge("extract_metadata", "semantic_chunk")
                    .addEdge("semantic_chunk", "batch_embed_and_store")
                    .addEdge("batch_embed_and_store", StateGraph.END);

            compiledGraph = stateGraph.compile();
            logger.info("KnowledgeIndexAgent StateGraph 编译完成（4 节点流水线）");
        } catch (Exception e) {
            throw new IllegalStateException("KnowledgeIndexAgent 图编排初始化失败: " + e.getMessage(), e);
        }
    }

    public IndexGraphResult indexFile(String filePath) {
        long startMs = System.currentTimeMillis();
        if (filePath == null || filePath.isBlank() || filePath.contains("..")) {
            return new IndexGraphResult(false, filePath, "", List.of(), 0,
                    System.currentTimeMillis() - startMs, "非法文件路径（禁止路径穿越或空路径）");
        }
        try {
            Optional<OverAllState> stateOpt = compiledGraph.invoke(Map.of(KEY_FILE_PATH, filePath));
            if (stateOpt.isEmpty()) {
                return new IndexGraphResult(false, filePath, "", List.of(), 0,
                        System.currentTimeMillis() - startMs, "图执行未返回状态");
            }
            OverAllState state = stateOpt.get();
            String err = state.value(KEY_ERROR).map(Object::toString).orElse(null);
            if (err != null && !err.isBlank()) {
                return new IndexGraphResult(false, filePath, "", List.of(), 0,
                        System.currentTimeMillis() - startMs, err);
            }
            String title = state.value(KEY_TITLE).map(Object::toString).orElse("");
            @SuppressWarnings("unchecked")
            List<String> tags = state.value(KEY_TAGS)
                    .filter(List.class::isInstance)
                    .map(v -> (List<String>) v)
                    .orElse(List.of());
            int count = state.value(KEY_CHUNK_COUNT)
                    .filter(Number.class::isInstance)
                    .map(v -> ((Number) v).intValue())
                    .orElse(0);
            return new IndexGraphResult(true, filePath, title, tags, count,
                    System.currentTimeMillis() - startMs, null);
        } catch (Exception e) {
            logger.error("KnowledgeIndexAgent 执行失败: {}", filePath, e);
            return new IndexGraphResult(false, filePath, "", List.of(), 0,
                    System.currentTimeMillis() - startMs, e.getMessage());
        }
    }

    public String getGraphRepresentation() {
        return stateGraph.getGraph(GraphRepresentation.Type.MERMAID, "KnowledgeIndexAgent").content();
    }

    private Map<String, Object> loadAndValidateNode(OverAllState state) throws Exception {
        String rawPath = state.value(KEY_FILE_PATH).map(Object::toString).orElse("");
        if (rawPath.isBlank() || rawPath.contains("..")) {
            return Map.of(KEY_ERROR, "非法文件路径: " + rawPath);
        }
        Path path = Paths.get(rawPath).normalize();
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            return Map.of(KEY_ERROR, "文件不存在: " + path);
        }
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".md") && !name.endsWith(".txt")) {
            return Map.of(KEY_ERROR, "不支持的文件扩展名: " + name);
        }
        String content = Files.readString(path);
        if (content.isBlank()) {
            return Map.of(KEY_ERROR, "文件内容为空: " + name);
        }
        return Map.of(KEY_FILE_PATH, path.toString(), KEY_CONTENT, content);
    }

    private Map<String, Object> extractMetadataNode(OverAllState state) {
        if (state.value(KEY_ERROR).isPresent()) return Map.of();
        String content = state.value(KEY_CONTENT).map(Object::toString).orElse("");
        String filePath = state.value(KEY_FILE_PATH).map(Object::toString).orElse("");

        Matcher m = H1_PATTERN.matcher(content);
        String title = m.find() ? m.group(1).trim() : Paths.get(filePath).getFileName().toString();
        List<String> tags = extractDomainTags(content);
        return Map.of(KEY_TITLE, title, KEY_TAGS, tags);
    }

    private Map<String, Object> semanticChunkNode(OverAllState state) {
        if (state.value(KEY_ERROR).isPresent()) return Map.of();
        String content = state.value(KEY_CONTENT).map(Object::toString).orElse("");
        String filePath = state.value(KEY_FILE_PATH).map(Object::toString).orElse("");
        List<DocumentChunk> chunks = chunkService.chunkDocument(content, filePath);
        return Map.of(KEY_CHUNKS, chunks);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> batchEmbedAndStoreNode(OverAllState state) throws Exception {
        if (state.value(KEY_ERROR).isPresent()) return Map.of();
        String filePath = state.value(KEY_FILE_PATH).map(Object::toString).orElse("");
        String title = state.value(KEY_TITLE).map(Object::toString).orElse("");
        List<String> tags = state.value(KEY_TAGS).filter(List.class::isInstance).map(v -> (List<String>) v).orElse(List.of());
        List<DocumentChunk> chunks = state.value(KEY_CHUNKS).filter(List.class::isInstance).map(v -> (List<DocumentChunk>) v).orElse(List.of());

        Map<String, Object> extraMeta = new LinkedHashMap<>();
        extraMeta.put("docTitle", title);
        extraMeta.put("tags", tags);

        int stored = vectorIndexService.indexChunks(filePath, chunks, extraMeta);
        return Map.of(KEY_CHUNK_COUNT, stored);
    }

    private List<String> extractDomainTags(String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        List<String> tags = new ArrayList<>();
        if (lower.contains("postgresql") || lower.contains("pg_stat") || lower.contains("sqlx")) tags.add("postgresql");
        if (lower.contains("mysql") || lower.contains("innodb")) tags.add("mysql");
        if (lower.contains("rust") || lower.contains("tokio") || lower.contains("rust-approval-api")) tags.add("rust-approval-api");
        if (lower.contains("ai-defect-analyzer") || lower.contains("429") || lower.contains("llm")) tags.add("ai-pipeline");
        if (lower.contains("rag") || lower.contains("milvus") || lower.contains("embedding")) tags.add("rag-knowledge");
        if (lower.contains("oom") || lower.contains("pdf_extract") || lower.contains("memory")) tags.add("memory");
        if (lower.contains("analyzing") || lower.contains("project_reviews")) tags.add("approval-workflow");
        return tags;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class IndexGraphResult {
        private boolean success;
        private String filePath;
        private String title;
        private List<String> tags;
        private int chunkCount;
        private long durationMs;
        private String error;
    }
}
