package cn.interviewlab;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.env.MapPropertySource;

@SpringBootApplication
@EnableConfigurationProperties(RagProperties.class)
public class InterviewLab {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(InterviewLab.class);
        app.addInitializers(context -> {
            var env = context.getEnvironment();
            String mode = env.getRequiredProperty("spring.ai.model.chat");
            String key = env.getProperty("spring.ai.openai.api-key", "").strip();
            if ("auto".equals(mode)) {
                mode = key.isEmpty() ? "demo" : "openai";
            }
            if ("openai".equals(mode) && key.isEmpty()) {
                throw new IllegalArgumentException("启用 AI 面试需要设置 OPENAI_API_KEY");
            }
            if (!"demo".equals(mode) && !"openai".equals(mode)) {
                throw new IllegalArgumentException("AI_MODE 仅支持 auto、openai 或 demo");
            }
            // Spring AI 会自动拼接 /v1/chat/completions。
            String base = env.getRequiredProperty("spring.ai.openai.base-url").strip()
                    .replaceFirst("/+$", "").replaceFirst("/v1$", "");
            String embeddingBase = env.getProperty("OPENAI_EMBEDDING_BASE_URL", "").strip();
            if (embeddingBase.isEmpty()) {
                embeddingBase = base;
            }
            String embeddingKey = env.getProperty("OPENAI_EMBEDDING_API_KEY", "").strip();
            env.getPropertySources().addFirst(new MapPropertySource("interviewModel", Map.of(
                    "spring.ai.model.chat", mode,
                    "spring.ai.model.embedding", "openai".equals(mode) ? "openai" : "none",
                    "spring.ai.openai.base-url", base,
                    "spring.ai.openai.embedding.base-url", embeddingBase.replaceFirst("/+$", "").replaceFirst("/v1$", ""),
                    "spring.ai.openai.embedding.api-key", embeddingKey.isEmpty() ? key : embeddingKey)));
        });
        app.run(args);
    }
}
