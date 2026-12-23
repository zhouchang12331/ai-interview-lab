package cn.interviewlab;

import java.time.Duration;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("app.rag")
record RagProperties(@DefaultValue("20") @Min(1) @Max(100) int vectorTopK,
                     @DefaultValue("20") @Min(1) @Max(100) int keywordTopK,
                     @DefaultValue("60") @Min(1) @Max(1000) int rrfK,
                     @DefaultValue("12") @Min(1) @Max(40) int rerankTopK,
                     @DefaultValue("6") @Min(1) @Max(20) int finalTopK,
                     @DefaultValue("true") boolean hybridEnabled,
                     @DefaultValue("true") boolean annEnabled,
                     @DefaultValue Rerank rerank) {
    RagProperties {
        if (rerankTopK < finalTopK) {
            throw new IllegalArgumentException("app.rag.rerank-top-k 必须大于等于 final-top-k");
        }
    }

    record Rerank(@DefaultValue("") String url, @DefaultValue("") String apiKey,
                  @DefaultValue("BAAI/bge-reranker-v2-m3") String model,
                  @DefaultValue("2s") Duration connectTimeout, @DefaultValue("4s") Duration timeout) {
        Rerank {
            url = url == null ? "" : url.strip();
            apiKey = apiKey == null ? "" : apiKey.strip();
            if (connectTimeout == null || timeout == null || connectTimeout.isZero() || timeout.isZero()
                    || connectTimeout.isNegative() || timeout.isNegative()) {
                throw new IllegalArgumentException("Reranker 超时必须为正数");
            }
        }
    }
}
