package cn.interviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "RAG_TEST_JDBC_URL", matches = ".+")
class PostgresRagTest {
    @Test
    void migratesAndFiltersBothChannelsIncludingDifferentModelAndDimensions() {
        try (var db = new RagTestDatabase(); var foreign = new RagTestDatabase()) {
            String right = UUID.randomUUID().toString();
            String wrongTopic = UUID.randomUUID().toString();
            String wrongLevel = UUID.randomUUID().toString();
            String wrongOwner = UUID.randomUUID().toString();
            db.document(right, "concurrency.md", "Java", "进阶");
            db.document(wrongTopic, "spring.md", "Spring", "进阶");
            db.document(wrongLevel, "basic.md", "Java", "基础");
            foreign.document(wrongOwner, "foreign.md", "Java", "进阶");
            float[] wide = new float[1536];
            wide[0] = 1;
            db.chunk(right, 1, "并发 / CAS", "ConcurrentHashMap 与 CAS 比较并交换。", wide);
            db.chunk(right, 2, "", "MyBatis-Plus 与 @Transactional", new float[]{1, 0});
            db.chunk(wrongTopic, 1, "", "ConcurrentHashMap", wide);
            db.chunk(wrongLevel, 1, "", "ConcurrentHashMap", wide);
            foreign.chunk(wrongOwner, 1, "", "ConcurrentHashMap", wide);
            var scope = db.scope("Java");
            var retrievers = db.retrievers;
            assertThat(retrievers.keyword(scope, "ConcurrentHashMap", 20)).singleElement()
                    .satisfies(hit -> assertThat(hit.documentId()).isEqualTo(right));
            assertThat(retrievers.keyword(scope, "MyBatis-Plus @Transactional", 20)).singleElement()
                    .satisfies(hit -> assertThat(hit.ordinal()).isEqualTo(2));
            assertThat(retrievers.keyword(scope, "比较并交换", 20)).singleElement()
                    .satisfies(hit -> assertThat(hit.location()).contains("并发 / CAS"));
            assertThat(retrievers.keyword(new KnowledgeRetrievers.Scope(db.owner, "Java", "进阶", "other"),
                    "CAS", 20)).isEmpty();
            assertThat(retrievers.vector(scope, Arrays.toString(wide), wide.length, 3, null, true))
                    .extracting(KnowledgeBase.Source::documentId).containsExactly(right);
            assertThat(retrievers.vector(scope, "[1,0]", 2, 3, null, true)).singleElement()
                    .satisfies(hit -> assertThat(hit.ordinal()).isEqualTo(2));
        }
    }

    record Sample(String query, int axis, String searchLabel, List<Integer> relevant) {}

    @Test
    void measuresThreeRankingsOnTheSameControlledCorpus() throws IOException {
        List<Sample> queries = List.of(
                new Sample("ConcurrentHashMap CAS", 0, "ConcurrentHashMap", List.of(1)),
                new Sample("同一个类直接调用为什么事务不会生效", 1, "同一个类直接调用", List.of(2)),
                new Sample("Redis RDB AOF 恢复", 2, "Redis", List.of(3, 4)),
                new Sample("RabbitMQ 订单超时关闭怎么避免重复消费", 3, "超时关闭", List.of(5)));
        var json = new ObjectMapper();
        HttpServer server = scoringFixture(queries, json);
        try (var db = new RagTestDatabase()) {
            String document = UUID.randomUUID().toString();
            db.document(document, "exercise.md", "Java", "进阶");
            List<String> contents = List.of(
                    "ConcurrentHashMap 使用 CAS 协调并发更新。",
                    "同一个类直接调用可能绕过 Spring 代理，事务通知不会生效。",
                    "Redis RDB 快照用于数据恢复。",
                    "Redis AOF 重放写命令可恢复数据。",
                    "订单超时关闭用 RabbitMQ 投递，消费端根据订单状态实现幂等，防止重复消费。",
                    "线程并发环境应检查执行时间与任务繁忙程度。",
                    "事务处理依赖数据库连接配置。",
                    "服务重启支持从磁盘恢复。",
                    "队列处理管理订单和库存。");
            for (int index = 0; index < contents.size(); index++) {
                int axis = switch (index) {
                    case 0, 5 -> 0;
                    case 1, 6 -> 1;
                    case 2, 3, 7 -> 2;
                    default -> 3;
                };
                float[] vector = axis(axis);
                if (index < 5) {
                    vector[4] = 1; // 可控向量夹具把语义相似的干扰片段排在真实证据前。
                }
                db.chunk(document, index + 1, "", contents.get(index), vector);
            }
            var config = new RagProperties(20, 20, 60, 12, 6, true, false,
                    new RagProperties.Rerank("http://127.0.0.1:" + server.getAddress().getPort() + "/rerank",
                            "", "fixture", Duration.ofSeconds(1), Duration.ofSeconds(2)));
            var reranker = new KnowledgeReranker(config, json);
            List<RagEvalMetrics> vectorMetrics = new ArrayList<>();
            List<RagEvalMetrics> hybridMetrics = new ArrayList<>();
            List<RagEvalMetrics> rerankMetrics = new ArrayList<>();
            for (Sample sample : queries) {
                var gold = sample.relevant().stream().map(index -> new KnowledgeBase.ChunkId(document, index))
                        .collect(Collectors.toSet());
                var vector = db.retrievers.vector(db.scope("Java"), Arrays.toString(axis(sample.axis())), 5, 20, null, false);
                var keyword = db.retrievers.keyword(db.scope("Java"), sample.query(), 20);
                assertThat(keyword).anyMatch(source -> gold.contains(source.chunkId()));
                var fused = RrfMerger.merge(60, List.of(vector, keyword)).stream().map(RrfMerger.Hit::source).toList();
                var refined = reranker.rank(sample.query(), fused);
                assertThat(refined.applied()).isTrue();
                vectorMetrics.add(RagEvalMetrics.score(vector, gold, 3));
                hybridMetrics.add(RagEvalMetrics.score(fused, gold, 3));
                rerankMetrics.add(RagEvalMetrics.score(refined.sources(), gold, 3));
            }
            var results = Map.of("vector", RagEvalMetrics.average(vectorMetrics),
                    "hybrid", RagEvalMetrics.average(hybridMetrics), "reranked", RagEvalMetrics.average(rerankMetrics));
            System.out.println("受控夹具 @3: " + json.writeValueAsString(results));
            assertThat(results.get("reranked").recall()).isEqualTo(1.0);
        } finally {
            server.stop(0);
        }
    }

    private HttpServer scoringFixture(List<Sample> samples, ObjectMapper json) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            record Score(int index, double relevance_score) {}
            var request = json.readTree(exchange.getRequestBody());
            var documents = request.path("documents");
            var sample = samples.stream().filter(value -> value.query().equals(request.path("query").asText()))
                    .findFirst().orElseThrow();
            var results = new ArrayList<Score>();
            for (int i = 0; i < documents.size(); i++) {
                results.add(new Score(i, documents.get(i).asText().contains(sample.searchLabel()) ? 1 : 0));
            }
            byte[] response = json.writeValueAsString(Map.of("results", results)).getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        return server;
    }

    private float[] axis(int axis) {
        float[] values = new float[5];
        values[axis] = 1;
        return values;
    }
}
