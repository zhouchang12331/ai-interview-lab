package cn.interviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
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
import org.springframework.mock.web.MockMultipartFile;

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
    record Row(String id, String split, List<String> tags, Map<String, RagEvalMetrics> rankings) {}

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
                        Duration.ofSeconds(2), Duration.ofSeconds(4)));
        var embedding = new OpenAiEmbeddingModel(OpenAiApi.builder()
                .baseUrl(System.getenv("RAG_EVAL_EMBEDDING_URL").replaceFirst("/+$", "").replaceFirst("/v1$", ""))
                .apiKey(RagTestDatabase.env("RAG_EVAL_EMBEDDING_API_KEY", "local"))
                .build(), MetadataMode.NONE, OpenAiEmbeddingOptions.builder()
                .model(RagTestDatabase.env("RAG_EVAL_EMBEDDING_MODEL", "text-embedding-3-small")).build());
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
                    var candidates = service.candidates(db.scope(sample.fixture()), query, null);
                    var fused = candidates.fused().stream().limit(properties.rerankTopK()).map(RrfMerger.Hit::source).toList();
                    var refined = reranker.rank(query, fused);
                    if (refined.applied()) rerankerApplied++;
                    rows.add(new Row(sample.id(), sample.split(), sample.tags(), Map.of(
                            "vector", RagEvalMetrics.score(candidates.vector(), gold, k),
                            "hybrid", RagEvalMetrics.score(fused, gold, k),
                            "reranked_or_fallback", RagEvalMetrics.score(refined.sources(), gold, k))));
                }
            } finally {
                service.stop();
            }
        }

        assertThat(rows).isNotEmpty();
        var report = new LinkedHashMap<String, Object>();
        report.put("k", k);
        report.put("embeddingModel", RagTestDatabase.env("RAG_EVAL_EMBEDDING_MODEL", "text-embedding-3-small"));
        report.put("rerankerEnabled", !properties.rerank().url().isBlank());
        report.put("rerankerAppliedQueries", rerankerApplied);
        report.put("outOfScopeQueriesExcludedFromRankingMetrics", outOfScope);
        report.put("unmatchedAnchors", unmatched);
        report.put("overall", summarize(rows));
        for (String split : rows.stream().map(Row::split).distinct().toList()) {
            report.put(split, summarize(rows.stream().filter(row -> row.split().equals(split)).toList()));
        }
        for (String tag : rows.stream().flatMap(row -> row.tags().stream()).distinct().toList()) {
            report.put("tag:" + tag, summarize(rows.stream().filter(row -> row.tags().contains(tag)).toList()));
        }
        report.put("queries", rows);
        Path output = Path.of("target", "rag-evaluation", "external.json");
        Files.createDirectories(output.getParent());
        json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
        System.out.println("评测报告 " + output + " · " + json.writeValueAsString(report.get("overall")));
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
