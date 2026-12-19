package org.example.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地文件/内存向量存储（无 Docker / 无 Milvus 时自动启用，亦用于隔离 RAG 评测）
 * 支持余弦向量检索、关键词混合加权检索以及纯词法离线检索。
 */
@Component
public class LocalVectorStore {

    private static final Logger logger = LoggerFactory.getLogger(LocalVectorStore.class);
    private static final Pattern TECH_TOKEN_PATTERN = Pattern.compile("[a-zA-Z0-9_.:/-]{2,}");

    @Value("${local.vector-store.path:./data/local-vectors.json}")
    private String storePath;

    private boolean persistEnabled = true;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, VectorRecord> records = new LinkedHashMap<>();

    public static LocalVectorStore createInMemory() {
        LocalVectorStore store = new LocalVectorStore();
        store.persistEnabled = false;
        return store;
    }

    @PostConstruct
    public void init() {
        if (!persistEnabled || storePath == null || storePath.isBlank()) {
            return;
        }
        Path path = Paths.get(storePath).normalize();
        if (!Files.exists(path)) {
            logger.info("本地向量库初始化完成（空库），存储路径: {}", path.toAbsolutePath());
            return;
        }
        lock.writeLock().lock();
        try {
            List<VectorRecord> loaded = objectMapper.readValue(
                    path.toFile(),
                    new TypeReference<List<VectorRecord>>() {}
            );
            records.clear();
            for (VectorRecord record : loaded) {
                if (record != null && record.getId() != null) {
                    records.put(record.getId(), record);
                }
            }
            logger.info("本地向量库加载完成，已恢复 {} 条分片记录: {}", records.size(), path.toAbsolutePath());
        } catch (Exception e) {
            logger.warn("加载本地向量库文件失败，将以空库启动: {}", e.getMessage());
        } finally {
            lock.writeLock().unlock();
        }
    }

    public int deleteBySource(String normalizedSource) {
        lock.writeLock().lock();
        try {
            int before = records.size();
            records.values().removeIf(r -> normalizedSource.equals(r.getSource()));
            int deleted = before - records.size();
            if (deleted > 0) {
                persist();
            }
            return deleted;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void upsert(String id, String source, String content, List<Float> vector, Map<String, Object> metadata) {
        lock.writeLock().lock();
        try {
            records.put(id, new VectorRecord(id, source, content, vector, metadata));
            persist();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void upsertAll(List<VectorRecord> batch) {
        if (batch == null || batch.isEmpty()) return;
        lock.writeLock().lock();
        try {
            for (VectorRecord r : batch) {
                if (r != null && r.getId() != null) {
                    records.put(r.getId(), r);
                }
            }
            persist();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public List<VectorSearchService.SearchResult> search(List<Float> queryVector, int topK) {
        return searchHybrid(queryVector, "", topK, 0.0f, 0.0f);
    }

    /**
     * 混合检索：向量余弦相似度 + 词法/技术术语匹配加权 + 最低阈值过滤
     */
    public List<VectorSearchService.SearchResult> searchHybrid(
            List<Float> queryVector, String queryText, int topK, float lexicalWeight, float minScore) {
        lock.readLock().lock();
        try {
            if (records.isEmpty() || queryVector == null || queryVector.isEmpty()) {
                return Collections.emptyList();
            }
            float wLex = Math.max(0.0f, Math.min(1.0f, lexicalWeight));
            float wVec = 1.0f - wLex;
            Set<String> queryTokens = extractTokens(queryText);

            List<ScoredRecord> scored = new ArrayList<>(records.size());
            for (VectorRecord record : records.values()) {
                if (record.getVector() == null || record.getVector().size() != queryVector.size()) {
                    continue;
                }
                float vecScore = Math.max(0.0f, cosineSimilarity(queryVector, record.getVector()));
                float lexScore = queryTokens.isEmpty() ? 0.0f : computeLexicalOverlap(queryTokens, record.getContent());
                float combined = queryTokens.isEmpty() ? vecScore : (wVec * vecScore + wLex * lexScore);
                if (combined >= minScore) {
                    scored.add(new ScoredRecord(record, combined));
                }
            }
            return toTopKResults(scored, topK);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 纯词法离线检索（无 Embedding Key 或离线评测时使用）
     */
    public List<VectorSearchService.SearchResult> searchLexical(String queryText, int topK) {
        lock.readLock().lock();
        try {
            if (records.isEmpty() || queryText == null || queryText.isBlank()) {
                return Collections.emptyList();
            }
            Set<String> queryTokens = extractTokens(queryText);
            if (queryTokens.isEmpty()) {
                return Collections.emptyList();
            }
            List<ScoredRecord> scored = new ArrayList<>(records.size());
            for (VectorRecord record : records.values()) {
                float score = computeLexicalOverlap(queryTokens, record.getContent());
                if (score > 0.0f) {
                    scored.add(new ScoredRecord(record, score));
                }
            }
            return toTopKResults(scored, topK);
        } finally {
            lock.readLock().unlock();
        }
    }

    public int size() {
        lock.readLock().lock();
        try {
            return records.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    public static float computeLexicalOverlap(Set<String> queryTokens, String docText) {
        if (queryTokens == null || queryTokens.isEmpty() || docText == null || docText.isEmpty()) {
            return 0.0f;
        }
        String lower = docText.toLowerCase(Locale.ROOT);
        double weightedHits = 0.0;
        double totalWeight = 0.0;
        for (String tok : queryTokens) {
            boolean isTechToken = tok.matches(".*[a-z0-9_.:/-].*");
            double w = isTechToken ? 2.5 : 1.0;
            totalWeight += w;
            if (lower.contains(tok)) {
                weightedHits += w;
            }
        }
        return totalWeight == 0.0 ? 0.0f : (float) (weightedHits / totalWeight);
    }

    public static Set<String> extractTokens(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        Matcher m = TECH_TOKEN_PATTERN.matcher(lower);
        while (m.find()) {
            String full = m.group();
            tokens.add(full);
            for (String part : full.split("[:/._-]+")) {
                if (part.length() >= 2) {
                    tokens.add(part);
                }
            }
        }
        // 提取中文连续片段的 2-gram
        StringBuilder hanBuf = new StringBuilder();
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                hanBuf.append(c);
            } else {
                addBigrams(hanBuf, tokens);
                hanBuf.setLength(0);
            }
        }
        addBigrams(hanBuf, tokens);
        return tokens;
    }

    private static void addBigrams(StringBuilder buf, Set<String> out) {
        int len = buf.length();
        if (len == 1) {
            out.add(buf.toString());
        } else if (len >= 2) {
            for (int i = 0; i < len - 1; i++) {
                out.add(buf.substring(i, i + 2));
            }
        }
    }

    private List<VectorSearchService.SearchResult> toTopKResults(List<ScoredRecord> scored, int topK) {
        scored.sort((a, b) -> Float.compare(b.score, a.score));
        int limit = Math.min(Math.max(topK, 1), scored.size());
        List<VectorSearchService.SearchResult> results = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            ScoredRecord item = scored.get(i);
            VectorSearchService.SearchResult result = new VectorSearchService.SearchResult();
            result.setId(item.record.getId());
            result.setContent(item.record.getContent());
            result.setScore(item.score);
            if (item.record.getMetadata() != null) {
                try {
                    result.setMetadata(objectMapper.writeValueAsString(item.record.getMetadata()));
                } catch (Exception e) {
                    result.setMetadata(item.record.getMetadata().toString());
                }
            }
            results.add(result);
        }
        return results;
    }

    private void persist() {
        if (!persistEnabled || storePath == null || storePath.isBlank()) {
            return;
        }
        try {
            Path path = Paths.get(storePath).normalize();
            Path parent = path.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            objectMapper.writeValue(path.toFile(), new ArrayList<>(records.values()));
        } catch (Exception e) {
            logger.error("保存本地向量库失败: {}", e.getMessage(), e);
            throw new RuntimeException("保存本地向量库失败: " + e.getMessage(), e);
        }
    }

    private float cosineSimilarity(List<Float> v1, List<Float> v2) {
        double dot = 0.0;
        double norm1 = 0.0;
        double norm2 = 0.0;
        for (int i = 0; i < v1.size(); i++) {
            float a = v1.get(i);
            float b = v2.get(i);
            dot += a * b;
            norm1 += a * a;
            norm2 += b * b;
        }
        double denom = Math.sqrt(norm1) * Math.sqrt(norm2);
        return denom == 0.0 ? 0.0f : (float) (dot / denom);
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class VectorRecord {
        private String id;
        private String source;
        private String content;
        private List<Float> vector;
        private Map<String, Object> metadata;
    }

    private static class ScoredRecord {
        final VectorRecord record;
        final float score;

        ScoredRecord(VectorRecord record, float score) {
            this.record = record;
            this.score = score;
        }
    }
}
