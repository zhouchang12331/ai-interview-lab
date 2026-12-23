package cn.interviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class HybridRetrievalTest {
    @Test
    void usesNearestRankForLatencyPercentiles() {
        var sorted = java.util.stream.IntStream.rangeClosed(1, 32).mapToDouble(i -> i).boxed().toList();
        assertThat(ExternalRagEvaluationTest.percentile(sorted, 0.50)).isEqualTo(16);
        assertThat(ExternalRagEvaluationTest.percentile(sorted, 0.95)).isEqualTo(31);
    }

    @Test
    void fusionCountsOneVotePerListAndAddsRanksAcrossLists() {
        var a = source("a", 1);
        var b = source("b", 1);
        var c = source("a", 2);
        var result = RrfMerger.merge(60, List.of(List.of(a, a, b), List.of(c, b)));
        assertThat(result).extracting(RrfMerger.Hit::source).containsExactly(b, a, c);
        assertThat(result.get(0).score()).isEqualTo(2.0 / 62);
        assertThat(RrfMerger.merge(1, List.of(List.of(a, b))).get(0).score()).isEqualTo(0.5);
    }

    @Test
    void launchesKeywordSearchWhileEmbeddingAndKeepsLexicalResultsOnVectorFailure() {
        var scope = new KnowledgeRetrievers.Scope("owner", "Java", "进阶", "model");
        var latch = new CountDownLatch(1);
        var literal = source("java", 1);
        var retrievers = new KnowledgeRetrievers(null) {
            @Override
            List<KnowledgeBase.Source> keyword(Scope queryScope, String query, int limit) {
                latch.countDown();
                return List.of(literal);
            }
        };
        var embedding = new EmbeddingModel() {
            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                try {
                    assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                throw new IllegalStateException("offline");
            }

            @Override
            public float[] embed(Document document) {
                return embed(document.getText());
            }
        };
        var beans = new StaticListableBeanFactory();
        beans.addBean("embeddingModel", embedding);
        var properties = properties("");
        var service = new KnowledgeRetrievalService(retrievers, beans.getBeanProvider(EmbeddingModel.class),
                properties, new KnowledgeReranker(properties, new ObjectMapper()));
        try {
            assertThat(service.retrieve(scope, "CAS", null)).containsExactly(literal);
        } finally {
            service.stop();
        }
    }

    @Test
    void scoringAnchorComesFromQuestionAndRubric() {
        var turn = new InterviewAgent.Turn("CAS 如何处理竞争？", "使用 RabbitMQ", null, "比较并交换");
        assertThat(InterviewRetrievalQueries.forScoring("Java", turn))
                .contains("CAS", "比较并交换", "技术正确性").doesNotContain("RabbitMQ");
        assertThat(InterviewRetrievalQueries.answerHint(turn.answer())).contains("RabbitMQ");
    }

    static KnowledgeBase.Source source(String id, int ordinal) {
        return new KnowledgeBase.Source(id, id + ".md", ordinal, "片段 " + ordinal, id);
    }

    static RagProperties properties(String url) {
        return new RagProperties(20, 20, 60, 12, 6, true, false,
                new RagProperties.Rerank(url, "", "fixture", Duration.ofSeconds(1), Duration.ofMillis(500)));
    }
}
