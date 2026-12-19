package org.example.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.example.dto.DocumentChunk;
import org.example.service.DocumentChunkService;
import org.example.service.LocalVectorStore;
import org.example.service.VectorEmbeddingService;
import org.example.service.VectorSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;

/**
 * 自动化 RAG 检索评测与参数网格调优服务
 * 在隔离内存索引上扫参 chunkSize × topK，衡量 DocHit@K、StrictHit@K(>=85% 门禁)、KeywordRecall@K、MRR 与综合分。
 */
@Service
public class RagEvaluationService {

    private static final Logger logger = LoggerFactory.getLogger(RagEvaluationService.class);
    private static final List<Integer> DEFAULT_CHUNK_SIZES = List.of(400, 600, 800, 1000);
    private static final List<Integer> DEFAULT_TOP_KS = List.of(1, 3, 5);
    private static final int DEFAULT_OVERLAP = 100;
    private static final double STRICT_KEYWORD_RATIO = 0.70;
    private static final double TARGET_STRICT_HIT = 0.85;

    private final DocumentChunkService chunkService;
    private final VectorEmbeddingService embeddingService;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${rag.eval.docs-dir:./aiops-docs}")
    private String docsDir = "./aiops-docs";

    @Value("${rag.eval.report-path:./data/rag-eval-report.json}")
    private String reportPath = "./data/rag-eval-report.json";

    @Value("${rag.hybrid-weight:0.25}")
    private float hybridWeight = 0.25f;

    public RagEvaluationService(DocumentChunkService chunkService, VectorEmbeddingService embeddingService) {
        this.chunkService = chunkService;
        this.embeddingService = embeddingService;
    }

    public EvalReport evaluate(EvalRequest request) {
        long startMs = System.currentTimeMillis();
        EvalRequest req = request != null ? request : new EvalRequest();
        List<Integer> chunkSizes = (req.getChunkSizes() == null || req.getChunkSizes().isEmpty())
                ? DEFAULT_CHUNK_SIZES : req.getChunkSizes();
        List<Integer> topKs = (req.getTopKs() == null || req.getTopKs().isEmpty())
                ? DEFAULT_TOP_KS : req.getTopKs();
        int overlap = (req.getOverlap() == null || req.getOverlap() < 0) ? DEFAULT_OVERLAP : req.getOverlap();
        String requestedMode = req.getMode() == null ? "auto" : req.getMode().trim().toLowerCase(Locale.ROOT);

        boolean useDashScope;
        if ("lexical".equals(requestedMode)) {
            useDashScope = false;
        } else if ("dashscope".equals(requestedMode)) {
            if (!embeddingService.isConfigured()) {
                throw new IllegalStateException("DASHSCOPE_API_KEY 未配置，无法运行 dashscope 模式评测（可传 mode=lexical 运行离线词法评测）");
            }
            useDashScope = true;
        } else {
            useDashScope = embeddingService.isConfigured();
        }
        String effectiveMode = useDashScope ? "dashscope" : "offline-lexical";

        List<BenchmarkItem> benchmark = loadBenchmark();
        Map<String, String> docs = loadRunbookDocs();
        if (docs.isEmpty()) {
            throw new IllegalStateException("未在目录中找到任何 .md 运维文档: " + docsDir);
        }

        // DashScope 模式下预先批量向量化全部评测问题（只调一次，省 Token 和耗时）
        List<List<Float>> queryVectors = null;
        if (useDashScope) {
            List<String> queryTexts = benchmark.stream().map(BenchmarkItem::getQuery).toList();
            queryVectors = embeddingService.generateEmbeddings(queryTexts);
        }

        List<GridResult> gridResults = new ArrayList<>();
        for (int chunkSize : chunkSizes) {
            LocalVectorStore store = buildIsolatedStore(docs, chunkSize, overlap, useDashScope);
            for (int topK : topKs) {
                GridResult grid = evaluateGridPoint(store, benchmark, queryVectors, chunkSize, topK, useDashScope);
                gridResults.add(grid);
            }
        }

        GridResult best = selectBestConfig(gridResults);
        boolean passed = best != null && best.getStrictHitRate() >= TARGET_STRICT_HIT;

        EvalReport report = new EvalReport();
        report.setEmbeddingMode(effectiveMode);
        report.setTotalQueries(benchmark.size());
        report.setTotalDocs(docs.size());
        report.setGridResults(gridResults);
        report.setBestConfig(best);
        report.setPassedTarget85(passed);
        report.setDurationMs(System.currentTimeMillis() - startMs);
        report.setEvaluatedAt(Instant.now().toString());

        persistReport(report);
        logger.info("RAG 评测完成: mode={}, best=({}/top{}), strictHit={}%, docHit={}%, mrr={}, passed85={}",
                effectiveMode,
                best != null ? best.getChunkSize() : 0,
                best != null ? best.getTopK() : 0,
                best != null ? String.format("%.1f", best.getStrictHitRate() * 100) : "0",
                best != null ? String.format("%.1f", best.getDocHitRate() * 100) : "0",
                best != null ? String.format("%.3f", best.getMrr()) : "0",
                passed);
        return report;
    }

    public Optional<EvalReport> getLatestReport() {
        Path path = resolveReportPath();
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(path.toFile(), EvalReport.class));
        } catch (Exception e) {
            logger.warn("读取历史 RAG 评测报告失败: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public static double computeCompositeScore(double strictHitRate, double mrr, double keywordRecall, int topK, int chunkSize) {
        double raw = 0.55 * strictHitRate
                + 0.30 * mrr
                + 0.15 * keywordRecall
                - 0.03 * (topK - 1)
                - 0.02 * (chunkSize / 400.0);
        return Math.round(raw * 10000.0) / 10000.0;
    }

    private LocalVectorStore buildIsolatedStore(Map<String, String> docs, int chunkSize, int overlap, boolean useDashScope) {
        LocalVectorStore store = LocalVectorStore.createInMemory();
        List<ChunkEntry> entries = new ArrayList<>();
        for (Map.Entry<String, String> doc : docs.entrySet()) {
            String fileName = doc.getKey();
            List<DocumentChunk> chunks = chunkService.chunkDocument(doc.getValue(), fileName, chunkSize, overlap);
            for (DocumentChunk c : chunks) {
                entries.add(new ChunkEntry(fileName, c));
            }
        }
        List<List<Float>> vectors = null;
        if (useDashScope && !entries.isEmpty()) {
            List<String> texts = entries.stream().map(e -> e.chunk.getContent()).toList();
            vectors = embeddingService.generateEmbeddings(texts);
        }
        List<LocalVectorStore.VectorRecord> records = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            ChunkEntry e = entries.get(i);
            String id = e.fileName + "_" + e.chunk.getChunkIndex() + "_" + i;
            Map<String, Object> meta = Map.of(
                    "_source", e.fileName,
                    "_file_name", e.fileName,
                    "chunkIndex", e.chunk.getChunkIndex()
            );
            List<Float> vec = (vectors != null) ? vectors.get(i) : Collections.emptyList();
            records.add(new LocalVectorStore.VectorRecord(id, e.fileName, e.chunk.getContent(), vec, meta));
        }
        store.upsertAll(records);
        return store;
    }

    private GridResult evaluateGridPoint(
            LocalVectorStore store,
            List<BenchmarkItem> benchmark,
            List<List<Float>> queryVectors,
            int chunkSize,
            int topK,
            boolean useDashScope) {
        int docHits = 0;
        int strictHits = 0;
        double totalKwRecall = 0.0;
        double totalMrr = 0.0;
        long totalLatencyNanos = 0L;

        for (int i = 0; i < benchmark.size(); i++) {
            BenchmarkItem item = benchmark.get(i);
            long t0 = System.nanoTime();
            List<VectorSearchService.SearchResult> results = useDashScope
                    ? store.searchHybrid(queryVectors.get(i), item.getQuery(), topK, hybridWeight, 0.0f)
                    : store.searchLexical(item.getQuery(), topK);
            totalLatencyNanos += (System.nanoTime() - t0);

            String expectedDoc = item.getExpectedDoc();
            List<String> reqKeys = item.getRequiredKeywords() == null ? List.of() : item.getRequiredKeywords();

            boolean docHit = false;
            int firstDocRank = 0;
            StringBuilder matchedDocText = new StringBuilder();

            for (int r = 0; r < results.size(); r++) {
                VectorSearchService.SearchResult sr = results.get(r);
                if (matchesDoc(sr, expectedDoc)) {
                    if (!docHit) {
                        docHit = true;
                        firstDocRank = r + 1;
                    }
                    matchedDocText.append('\n').append(sr.getContent());
                }
            }

            if (docHit) {
                docHits++;
            }

            double kwRecall = computeKeywordCoverage(matchedDocText.toString(), reqKeys);
            totalKwRecall += kwRecall;
            boolean strictHit = docHit && kwRecall >= STRICT_KEYWORD_RATIO;
            if (strictHit) {
                strictHits++;
                totalMrr += (1.0 / firstDocRank);
            }
        }

        int n = Math.max(1, benchmark.size());
        double docHitRate = round4((double) docHits / n);
        double strictHitRate = round4((double) strictHits / n);
        double avgKwRecall = round4(totalKwRecall / n);
        double mrr = round4(totalMrr / n);
        double composite = computeCompositeScore(strictHitRate, mrr, avgKwRecall, topK, chunkSize);
        double avgLatencyMs = round4((totalLatencyNanos / 1_000_000.0) / n);

        return new GridResult(chunkSize, topK, docHitRate, strictHitRate, avgKwRecall, mrr, composite, avgLatencyMs);
    }

    private GridResult selectBestConfig(List<GridResult> results) {
        List<GridResult> passing = results.stream()
                .filter(g -> g.getStrictHitRate() >= TARGET_STRICT_HIT)
                .toList();
        List<GridResult> pool = passing.isEmpty() ? results : passing;
        return pool.stream()
                .max(Comparator.comparingDouble(GridResult::getCompositeScore))
                .orElse(null);
    }

    private boolean matchesDoc(VectorSearchService.SearchResult sr, String expectedDoc) {
        if (expectedDoc == null || expectedDoc.isBlank()) return false;
        if (sr.getMetadata() != null) {
            try {
                JsonNode meta = mapper.readTree(sr.getMetadata());
                if (expectedDoc.equalsIgnoreCase(meta.path("_file_name").asText(""))) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        return sr.getContent() != null && sr.getContent().toLowerCase(Locale.ROOT).contains(expectedDoc.toLowerCase(Locale.ROOT));
    }

    private double computeKeywordCoverage(String text, List<String> requiredKeywords) {
        if (requiredKeywords == null || requiredKeywords.isEmpty()) {
            return text != null && !text.isEmpty() ? 1.0 : 0.0;
        }
        if (text == null || text.isEmpty()) {
            return 0.0;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int hit = 0;
        for (String kw : requiredKeywords) {
            if (kw != null && !kw.isBlank() && lower.contains(kw.toLowerCase(Locale.ROOT))) {
                hit++;
            }
        }
        return (double) hit / requiredKeywords.size();
    }

    private List<BenchmarkItem> loadBenchmark() {
        try (InputStream is = new ClassPathResource("eval/rag-benchmark.json").getInputStream()) {
            return mapper.readValue(is, new TypeReference<List<BenchmarkItem>>() {});
        } catch (Exception e) {
            throw new RuntimeException("加载 RAG 评测基准集失败: " + e.getMessage(), e);
        }
    }

    private Map<String, String> loadRunbookDocs() {
        Path dir = resolveDocsDir();
        Map<String, String> docs = new LinkedHashMap<>();
        try (var stream = Files.list(dir)) {
            List<Path> files = stream
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path p : files) {
                docs.put(p.getFileName().toString(), Files.readString(p));
            }
        } catch (Exception e) {
            throw new RuntimeException("读取 Runbook 文档目录失败 (" + dir + "): " + e.getMessage(), e);
        }
        return docs;
    }

    private Path resolveDocsDir() {
        Path configured = Paths.get(docsDir).toAbsolutePath().normalize();
        if (Files.isDirectory(configured)) {
            return configured;
        }
        Path parentFallback = Paths.get("..", "aiops-docs").toAbsolutePath().normalize();
        if (Files.isDirectory(parentFallback)) {
            return parentFallback;
        }
        return configured;
    }

    private Path resolveReportPath() {
        return Paths.get(reportPath).normalize();
    }

    private void persistReport(EvalReport report) {
        try {
            Path path = resolveReportPath();
            if (path.getParent() != null && !Files.exists(path.getParent())) {
                Files.createDirectories(path.getParent());
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), report);
        } catch (Exception e) {
            logger.warn("落盘 RAG 评测报告失败: {}", e.getMessage());
        }
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private record ChunkEntry(String fileName, DocumentChunk chunk) {}

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BenchmarkItem {
        private String id;
        private String query;
        private String expectedDoc;
        private List<String> requiredKeywords;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvalRequest {
        private List<Integer> chunkSizes;
        private List<Integer> topKs;
        private Integer overlap;
        private String mode; // auto | dashscope | lexical
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GridResult {
        private int chunkSize;
        private int topK;
        private double docHitRate;
        private double strictHitRate;
        private double keywordRecall;
        private double mrr;
        private double compositeScore;
        private double avgLatencyMs;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvalReport {
        private String embeddingMode;
        private int totalQueries;
        private int totalDocs;
        private List<GridResult> gridResults;
        private GridResult bestConfig;
        private boolean passedTarget85;
        private long durationMs;
        private String evaluatedAt;
    }
}
