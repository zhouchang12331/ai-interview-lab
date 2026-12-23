package cn.interviewlab;

import static cn.interviewlab.HybridRetrievalTest.source;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

class KnowledgeRerankerTest {
    @Test
    void sortsByScoreAndFallsBackOnDuplicateIndicesAndServerError() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var candidates = List.of(source("a", 1), source("b", 1));
        server.createContext("/rank", exchange -> {
            var request = new ObjectMapper().readTree(exchange.getRequestBody());
            if (request.path("top_n").asInt() != request.path("documents").size()) {
                exchange.sendResponseHeaders(400, -1);
                exchange.close();
                return;
            }
            String query = request.path("query").asText();
            if ("timeout".equals(query)) {
                try (exchange) {
                    Thread.sleep(1200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            int status = "failure".equals(query) ? 503 : 200;
            int index = "duplicate".equals(query) ? 0 : 1;
            byte[] body = ("""
                    {"results":[{"index":0,"relevance_score":0.2},{"index":%d,"relevance_score":0.9}]}
                    """.formatted(index)).getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var config = HybridRetrievalTest.properties("http://127.0.0.1:" + server.getAddress().getPort() + "/rank");
            var reranker = new KnowledgeReranker(config, new ObjectMapper());
            assertThat(reranker.rank("query", candidates))
                    .isEqualTo(new KnowledgeReranker.Result(List.of(candidates.get(1), candidates.get(0)), true));
            assertThat(reranker.rank("duplicate", candidates))
                    .isEqualTo(new KnowledgeReranker.Result(candidates, false));
            assertThat(reranker.rank("failure", candidates))
                    .isEqualTo(new KnowledgeReranker.Result(candidates, false));
            assertThat(reranker.rank("timeout", candidates))
                    .isEqualTo(new KnowledgeReranker.Result(candidates, false));
        } finally {
            server.stop(0);
        }
    }
}
