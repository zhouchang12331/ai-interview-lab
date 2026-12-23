package cn.interviewlab;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class KnowledgeRetrievalService {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetrievalService.class);
    private final ThreadPoolExecutor keywordExecutor = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.CallerRunsPolicy());
    private final KnowledgeRetrievers retrievers;
    private final ObjectProvider<EmbeddingModel> embeddings;
    private final RagProperties properties;
    private final KnowledgeReranker reranker;

    KnowledgeRetrievalService(KnowledgeRetrievers retrievers, ObjectProvider<EmbeddingModel> embeddings,
                              RagProperties properties, KnowledgeReranker reranker) {
        this.retrievers = retrievers;
        this.embeddings = embeddings;
        this.properties = properties;
        this.reranker = reranker;
    }

    boolean available(KnowledgeRetrievers.Scope scope) {
        return retrievers.available(scope);
    }

    List<KnowledgeBase.Source> retrieve(KnowledgeRetrievers.Scope scope, String query, Double maxDistance) {
        return retrieve(scope, query, query, maxDistance);
    }

    List<KnowledgeBase.Source> retrieve(KnowledgeRetrievers.Scope scope, String query,
                                        String rerankQuery, Double maxDistance) {
        String normalized = compact(query, 2500);
        if (normalized.isEmpty()) {
            return List.of();
        }
        if (!properties.hybridEnabled()) {
            return vector(scope, normalized, properties.finalTopK(), maxDistance);
        }
        var fused = candidates(scope, normalized, maxDistance).fused().stream()
                .limit(properties.rerankTopK()).map(RrfMerger.Hit::source).toList();
        return reranker.rank(compact(rerankQuery, 2500), fused).sources().stream()
                .limit(properties.finalTopK()).toList();
    }

    record Candidates(List<KnowledgeBase.Source> vector, List<KnowledgeBase.Source> keyword,
                      List<RrfMerger.Hit> fused, boolean bothChannelsSucceeded) {}

    Candidates candidates(KnowledgeRetrievers.Scope scope, String query, Double maxDistance) {
        var keywords = CompletableFuture.supplyAsync(() -> {
            try {
                return retrievers.keyword(scope, query, properties.keywordTopK());
            } catch (RuntimeException failure) {
                log.warn("RAG 关键词检索失败，继续使用向量结果，异常类型={}", failure.getClass().getSimpleName());
                return null;
            }
        }, keywordExecutor);
        RuntimeException vectorFailure = null;
        List<KnowledgeBase.Source> semantic = List.of();
        try {
            semantic = vector(scope, query, properties.vectorTopK(), maxDistance);
        } catch (RuntimeException failure) {
            vectorFailure = failure;
        }
        var keywordResult = keywords.join();
        var lexical = keywordResult == null ? List.<KnowledgeBase.Source>of() : keywordResult;
        if (vectorFailure != null) {
            if (lexical.isEmpty()) {
                throw vectorFailure;
            }
            log.warn("RAG 向量检索失败，继续使用关键词结果，异常类型={}",
                    vectorFailure.getClass().getSimpleName());
        }
        return new Candidates(semantic, lexical, RrfMerger.merge(properties.rrfK(), List.of(semantic, lexical)),
                vectorFailure == null && keywordResult != null);
    }

    List<KnowledgeBase.Source> vector(KnowledgeRetrievers.Scope scope, String query, int limit, Double maxDistance) {
        var embedding = requireEmbedding();
        float[] values;
        String vector;
        try {
            values = embedding.embed(query);
            vector = serializeVector(values);
        } catch (RuntimeException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "向量模型调用失败，请检查嵌入模型配置。");
        }
        return retrievers.vector(scope, vector, values.length, limit, maxDistance,
                properties.annEnabled());
    }

    EmbeddingModel requireEmbedding() {
        var embedding = embeddings.getIfAvailable();
        if (embedding == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "知识库需要配置支持向量嵌入的模型 API。");
        }
        return embedding;
    }

    static String serializeVector(float[] values) {
        boolean nonzero = false;
        for (float value : values) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("模型返回了无效向量");
            }
            nonzero |= value != 0;
        }
        if (!nonzero) {
            throw new IllegalArgumentException("模型返回了零向量");
        }
        return Arrays.toString(values);
    }

    static String compact(String input, int maxCodePoints) {
        String clean = input.replaceAll("\\s+", " ").strip();
        return clean.substring(0, clean.offsetByCodePoints(0, Math.min(maxCodePoints, clean.codePointCount(0, clean.length()))));
    }

    @PreDestroy
    void stop() {
        keywordExecutor.shutdownNow();
    }
}
