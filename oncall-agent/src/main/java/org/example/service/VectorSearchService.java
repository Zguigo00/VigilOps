package org.example.service;

import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.SearchResults;
import io.milvus.param.R;
import io.milvus.param.dml.SearchParam;
import io.milvus.response.SearchResultsWrapper;
import lombok.Getter;
import lombok.Setter;
import org.example.constant.MilvusConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 混合向量搜索服务（支持 Milvus 与 LocalVectorStore 双引擎 + 关键词加权与阈值过滤）
 */
@Service
public class VectorSearchService {

    private static final Logger logger = LoggerFactory.getLogger(VectorSearchService.class);

    @Autowired(required = false)
    private MilvusServiceClient milvusClient;

    @Autowired
    private LocalVectorStore localVectorStore;

    @Autowired
    private VectorEmbeddingService embeddingService;

    @Value("${rag.hybrid-weight:0.25}")
    private float hybridWeight;

    @Value("${rag.min-score:0.15}")
    private float minScore;

    public List<SearchResult> searchSimilarDocuments(String query, int topK) {
        try {
            logger.info("开始搜索相似文档, 查询: {}, topK: {}", query, topK);

            // 若 DashScope 未配置且走本地库，降级为本地词法检索，避免中断问答
            if (milvusClient == null && !embeddingService.isConfigured()) {
                logger.warn("DashScope Embedding 未配置，降级使用本地词法检索");
                return localVectorStore.searchLexical(query, topK);
            }

            List<Float> queryVector = embeddingService.generateQueryVector(query);

            if (milvusClient == null) {
                List<SearchResult> localResults = localVectorStore.searchHybrid(
                        queryVector, query, topK, hybridWeight, minScore);
                logger.info("[本地向量库-混合检索] 完成, 找到 {} 个相似文档", localResults.size());
                return localResults;
            }

            // Milvus 模式：拉取 2*topK 候选集后做轻量混合重排并截断 topK
            int candidateK = Math.max(topK * 2, topK);
            SearchParam searchParam = SearchParam.newBuilder()
                    .withCollectionName(MilvusConstants.MILVUS_COLLECTION_NAME)
                    .withVectorFieldName("vector")
                    .withVectors(Collections.singletonList(queryVector))
                    .withTopK(candidateK)
                    .withMetricType(io.milvus.param.MetricType.L2)
                    .withOutFields(List.of("id", "content", "metadata"))
                    .withParams("{\"nprobe\":10}")
                    .build();

            R<SearchResults> searchResponse = milvusClient.search(searchParam);
            if (searchResponse.getStatus() != 0) {
                throw new RuntimeException("向量搜索失败: " + searchResponse.getMessage());
            }

            SearchResultsWrapper wrapper = new SearchResultsWrapper(searchResponse.getData().getResults());
            List<SearchResult> candidates = new ArrayList<>();
            Set<String> queryTokens = LocalVectorStore.extractTokens(query);

            for (int i = 0; i < wrapper.getRowRecords(0).size(); i++) {
                SearchResult result = new SearchResult();
                result.setId((String) wrapper.getIDScore(0).get(i).get("id"));
                String content = (String) wrapper.getFieldData("content", 0).get(i);
                result.setContent(content);
                float l2Dist = wrapper.getIDScore(0).get(i).getScore();
                float vecSim = 1.0f / (1.0f + Math.max(0.0f, l2Dist));
                float lexScore = LocalVectorStore.computeLexicalOverlap(queryTokens, content);
                float hybridScore = (1.0f - hybridWeight) * vecSim + hybridWeight * lexScore;
                result.setScore(hybridScore);

                Object metadataObj = wrapper.getFieldData("metadata", 0).get(i);
                if (metadataObj != null) {
                    result.setMetadata(metadataObj.toString());
                }
                if (hybridScore >= minScore) {
                    candidates.add(result);
                }
            }

            candidates.sort((a, b) -> Float.compare(b.getScore(), a.getScore()));
            List<SearchResult> topResults = candidates.size() > topK ? candidates.subList(0, topK) : candidates;
            logger.info("[Milvus-混合检索] 搜索完成, 返回 {} 个相似文档", topResults.size());
            return topResults;

        } catch (Exception e) {
            logger.error("搜索相似文档失败", e);
            throw new RuntimeException("搜索失败: " + e.getMessage(), e);
        }
    }

    @Setter
    @Getter
    public static class SearchResult {
        private String id;
        private String content;
        private float score;
        private String metadata;
    }
}
