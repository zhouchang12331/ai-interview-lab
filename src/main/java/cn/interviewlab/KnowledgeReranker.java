package cn.interviewlab;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class KnowledgeReranker {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeReranker.class);
    private final RagProperties.Rerank settings;
    private final ObjectMapper json;
    private final HttpClient client;

    KnowledgeReranker(RagProperties properties, ObjectMapper json) {
        this.settings = properties.rerank();
        this.json = json;
        this.client = HttpClient.newBuilder().connectTimeout(settings.connectTimeout()).build();
    }

    record Request(String model, String query, List<String> documents,
                   @com.fasterxml.jackson.annotation.JsonProperty("top_n") int topN) {}
    record Result(List<KnowledgeBase.Source> sources, boolean applied) {}
    private record Ranked(int index, double score) {}

    Result rank(String query, List<KnowledgeBase.Source> candidates) {
        if (settings.url().isBlank() || candidates.size() < 2) {
            return new Result(candidates, false);
        }
        try {
            var documents = candidates.stream().map(KnowledgeBase.Source::excerpt).toList();
            var request = HttpRequest.newBuilder(URI.create(settings.url())).timeout(settings.timeout())
                    .header("Content-Type", "application/json");
            if (!settings.apiKey().isBlank()) {
                request.header("Authorization", "Bearer " + settings.apiKey());
            }
            var payload = json.writeValueAsString(new Request(settings.model(), query, documents, candidates.size()));
            var pending = client.sendAsync(request.POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> response;
            try {
                response = pending.get(settings.timeout().toMillis(), TimeUnit.MILLISECONDS);
            } finally {
                if (!pending.isDone()) {
                    pending.cancel(true);
                }
            }
            if (response.statusCode() != 200) {
                log.warn("RAG 重排序接口返回 HTTP {}，使用 RRF 排名", response.statusCode());
                return new Result(candidates, false);
            }
            List<KnowledgeBase.Source> sorted = parse(json.readTree(response.body()).path("results"), candidates);
            return new Result(sorted, true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("RAG 重排序被中断，使用 RRF 排名");
        } catch (Exception failure) {
            // 异常可能含地址或响应内容，仅记录异常类型。
            log.warn("RAG 重排序失败，使用 RRF 排名，异常类型={}", failure.getClass().getSimpleName());
        }
        return new Result(candidates, false);
    }

    private List<KnowledgeBase.Source> parse(JsonNode results, List<KnowledgeBase.Source> candidates) {
        if (!results.isArray() || results.size() != candidates.size()) {
            throw new IllegalArgumentException("重排序返回的候选数量与请求不一致");
        }
        var seen = new HashSet<Integer>();
        return java.util.stream.StreamSupport.stream(results.spliterator(), false).map(result -> {
            var index = result.path("index");
            var score = result.path("relevance_score");
            if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0
                    || index.intValue() >= candidates.size() || !seen.add(index.intValue())
                    || !score.isNumber() || !Double.isFinite(score.doubleValue())) {
                throw new IllegalArgumentException("重排序响应的候选索引或分数无效");
            }
            return new Ranked(index.intValue(), score.doubleValue());
        }).sorted(Comparator.comparingDouble(Ranked::score).reversed().thenComparingInt(Ranked::index))
                .map(hit -> candidates.get(hit.index())).toList();
    }
}
