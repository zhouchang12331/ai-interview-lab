package cn.interviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;

@EnabledIfEnvironmentVariable(named = "RAG_TEST_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "RAG_EVAL_CORPUS", matches = ".+")
@EnabledIfEnvironmentVariable(named = "RAG_EVAL_EMBEDDING_URL", matches = ".+")
class ExternalRagEvaluationTest {
    private static final List<String> FIXTURES = List.of("java-guide.md", "project-guide.md");

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Sample(String id, String question, List<Message> history, String fixture,
                  List<Anchor> expectedEvidence, boolean shouldReject, List<String> tags, String split) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Message(String content) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Anchor(String text) {}
    record Indexed(String id, List<KnowledgeFile.Chunk> chunks) {}
    record Row(String id, String split, List<String> tags, Map<String, RagEvalMetrics> rankings,
               Map<String, Double> latencyMs, boolean rerankerApplied) {}

    @Test
    void evaluatesExistingCorpusUsingConfiguredModels() throws IOException {
        Path corpus = Path.of(System.getenv("RAG_EVAL_CORPUS"));
        int k = Integer.parseInt(RagTestDatabase.env("RAG_EVAL_K", "5"));
        assertThat(k).isBetween(1, 12);
        var json = new ObjectMapper();
        var properties = new RagProperties(20, 20, 60, 12, k, true, false,
                new RagProperties.Rerank(RagTestDatabase.env("RAG_RERANK_URL", ""),
                        RagTestDatabase.env("RAG_RERANK_API_KEY", ""),
                        RagTestDatabase.env("RAG_RERANK_MODEL", "BAAI/bge-reranker-v2-m3"),
                        Duration.parse(RagTestDatabase.env("RAG_EVAL_RERANK_CONNECT_TIMEOUT", "PT2S")),
                        Duration.parse(RagTestDatabase.env("RAG_EVAL_RERANK_TIMEOUT", "PT4S"))));
        var embeddingHttp = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        embeddingHttp.setReadTimeout(Duration.ofSeconds(20));
        var embedding = new OpenAiEmbeddingModel(OpenAiApi.builder()
                .baseUrl(System.getenv("RAG_EVAL_EMBEDDING_URL").replaceFirst("/+$", "").replaceFirst("/v1$", ""))
                .apiKey(RagTestDatabase.env("RAG_EVAL_EMBEDDING_API_KEY", "local"))
                .restClientBuilder(RestClient.builder().requestFactory(embeddingHttp))
                .build(), MetadataMode.NONE, OpenAiEmbeddingOptions.builder()
                .model(RagTestDatabase.env("RAG_EVAL_EMBEDDING_MODEL", "text-embedding-3-small")).build(),
                RetryTemplate.builder().maxAttempts(1).build());
        var beans = new StaticListableBeanFactory();
        beans.addBean("embeddingModel", embedding);
        var reranker = new KnowledgeReranker(properties, json);

        List<Row> rows = new ArrayList<>();
        List<String> unmatched = new ArrayList<>();
        int outOfScope = 0;
        int rerankerApplied = 0;
        try (var db = new RagTestDatabase()) {
            var indexed = index(corpus, db, embedding);
            var service = new KnowledgeRetrievalService(db.retrievers, beans.getBeanProvider(EmbeddingModel.class),
                    properties, reranker);
            try {
                for (String line : Files.readAllLines(corpus.resolve("dataset-v1.jsonl"))) {
                    if (line.isBlank()) continue;
                    Sample sample = json.readValue(line, Sample.class);
                    if (sample.shouldReject()) {
                        outOfScope++;
                        continue;
                    }
                    Indexed document = indexed.get(sample.fixture());
                    var anchors = sample.expectedEvidence().stream().map(anchor -> normalize(anchor.text())).toList();
                    var gold = new java.util.HashSet<KnowledgeBase.ChunkId>();
                    for (String anchor : anchors) {
                        var matching = document.chunks().stream().filter(chunk -> normalize(chunk.text()).contains(anchor))
                                .map(chunk -> new KnowledgeBase.ChunkId(document.id(), chunk.ordinal())).toList();
                        if (matching.isEmpty()) {
                            unmatched.add(sample.id() + ": " + anchor);
                        }
                        gold.addAll(matching);
                    }
                    if (gold.isEmpty()) continue;
                    String history = String.join(" ", sample.history().stream().map(Message::content).toList());
                    String query = KnowledgeRetrievalService.compact(sample.question() + " " + history, 2000);
                    var scope = db.scope(sample.fixture());
                    TimedVector vector = rows.size() % 2 == 0 ? vector(service, scope, query, properties.vectorTopK()) : null;
                    long start = System.nanoTime();
                    var candidates = service.candidates(scope, query, null);
                    assertThat(candidates.bothChannelsSucceeded()).as("样本 %s 两路检索均成功", sample.id()).isTrue();
                    var fused = candidates.fused().stream().limit(properties.rerankTopK()).map(RrfMerger.Hit::source).toList();
                    long rerankStart = System.nanoTime();
                    var refined = reranker.rank(query, fused);
                    long end = System.nanoTime();
                    if (vector == null) {
                        vector = vector(service, scope, query, properties.vectorTopK());
                    }
                    if (refined.applied()) rerankerApplied++;
                    rows.add(new Row(sample.id(), sample.split(), sample.tags(), Map.of(
                            "vector", RagEvalMetrics.score(vector.sources(), gold, k),
                            "hybrid", RagEvalMetrics.score(fused, gold, k),
                            "reranked_or_fallback", RagEvalMetrics.score(refined.sources(), gold, k)),
                            Map.of("vector", vector.latencyMs(), "hybrid", millis(rerankStart - start),
                                    "reranked_or_fallback", millis(end - start), "rerank_call", millis(end - rerankStart)),
                            refined.applied()));
                }
            } finally {
                service.stop();
            }
        }

        assertThat(rows).isNotEmpty();
        var report = new LinkedHashMap<String, Object>();
        report.put("k", k);
        report.put("embeddingModel", RagTestDatabase.env("RAG_EVAL_EMBEDDING_MODEL", "text-embedding-3-small"));
        report.put("rerankerModel", properties.rerank().url().isBlank() ? null : properties.rerank().model());
        report.put("rerankerEnabled", !properties.rerank().url().isBlank());
        report.put("rerankerAppliedQueries", rerankerApplied);
        report.put("outOfScopeQueriesExcludedFromRankingMetrics", outOfScope);
        report.put("unmatchedAnchors", unmatched);
        report.put("overall", summarize(rows));
        report.put("latencyMs", timings(rows, List.of("vector", "hybrid", "reranked_or_fallback")));
        var reranked = rows.stream().filter(Row::rerankerApplied).toList();
        if (!reranked.isEmpty()) {
            report.put("rerankerAppliedLatencyMs", timings(reranked, List.of("reranked_or_fallback", "rerank_call")));
        }
        for (String split : rows.stream().map(Row::split).distinct().toList()) {
            report.put(split, summarize(rows.stream().filter(row -> row.split().equals(split)).toList()));
        }
        for (String tag : rows.stream().flatMap(row -> row.tags().stream()).distinct().toList()) {
            report.put("tag:" + tag, summarize(rows.stream().filter(row -> row.tags().contains(tag)).toList()));
        }
        report.put("queries", rows);
        Path output = Path.of(RagTestDatabase.env("RAG_EVAL_OUTPUT", "target/rag-evaluation/external.json")).toAbsolutePath();
        Files.createDirectories(output.getParent());
        json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
        System.out.println("评测报告 " + output + " · " + json.writeValueAsString(report.get("overall")));
        System.out.println("评测延迟（毫秒） " + json.writeValueAsString(report.get("latencyMs")));
        if (Boolean.parseBoolean(RagTestDatabase.env("RAG_EVAL_REQUIRE_RERANK", "false"))) {
            assertThat(unmatched).isEmpty();
            assertThat(rerankerApplied).as("成功完成重排序的样本数").isEqualTo(rows.size());
        }
    }

    private double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private record TimedVector(List<KnowledgeBase.Source> sources, double latencyMs) {}

    private TimedVector vector(KnowledgeRetrievalService service, KnowledgeRetrievers.Scope scope,
                               String query, int topK) {
        long start = System.nanoTime();
        var results = service.vector(scope, query, topK, null);
        return new TimedVector(results, millis(System.nanoTime() - start));
    }

    record Latency(int samples, double p50, double p95) {}

    private Map<String, Latency> timings(List<Row> rows, List<String> strategies) {
        var result = new LinkedHashMap<String, Latency>();
        for (String strategy : strategies) {
            var ordered = rows.stream().map(row -> row.latencyMs().get(strategy)).sorted().toList();
            result.put(strategy, new Latency(ordered.size(), percentile(ordered, 0.50), percentile(ordered, 0.95)));
        }
        return result;
    }

    static double percentile(List<Double> sorted, double quantile) {
        return sorted.get((int) Math.ceil(sorted.size() * quantile) - 1);
    }

    private Map<String, Indexed> index(Path corpus, RagTestDatabase db, EmbeddingModel embedding) throws IOException {
        Map<String, Indexed> result = new LinkedHashMap<>();
        for (String file : FIXTURES) {
            var original = Files.readAllBytes(corpus.resolve("fixtures").resolve(file));
            var chunks = KnowledgeFile.read(new MockMultipartFile("file", file, "text/markdown", original)).chunks();
            String id = UUID.randomUUID().toString();
            db.document(id, file, file, "进阶");
            // 部分 Embedding 服务限制每个请求的文本数量。
            for (int from = 0; from < chunks.size(); from += 10) {
                var batch = chunks.subList(from, Math.min(from + 10, chunks.size()));
                var vectors = embedding.embed(batch.stream().map(KnowledgeFile.Chunk::text).toList());
                assertThat(vectors).hasSameSizeAs(batch);
                for (int i = 0; i < batch.size(); i++) {
                    var chunk = batch.get(i);
                    db.chunk(id, chunk.ordinal(), chunk.section(), chunk.text(), vectors.get(i));
                }
            }
            result.put(file, new Indexed(id, chunks));
        }
        return result;
    }

    private Map<String, RagEvalMetrics> summarize(List<Row> rows) {
        Map<String, RagEvalMetrics> result = new LinkedHashMap<>();
        for (String strategy : List.of("vector", "hybrid", "reranked_or_fallback")) {
            result.put(strategy, RagEvalMetrics.average(rows.stream().map(row -> row.rankings().get(strategy)).toList()));
        }
        return result;
    }

    private String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\\s*`#>]+", "")
                .toLowerCase(Locale.ROOT);
    }
}
