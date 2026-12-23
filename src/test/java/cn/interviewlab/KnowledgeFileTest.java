package cn.interviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class KnowledgeFileTest {
    @Test
    void keepsSectionsAndDoesNotTreatFencedCodeAsHeadings() {
        String text = """
                # Java 后端

                ## 并发

                CAS 比较并交换。

                ```sh
                # 代码里的注释
                echo test
                ```

                事务
                ----
                @Transactional 回滚规则。
                """;
        var result = read(text);
        assertThat(result.chunks()).hasSize(2);
        assertThat(result.chunks().get(0).section()).isEqualTo("Java 后端 / 并发");
        assertThat(result.chunks().get(0).text()).contains("CAS", "# 代码里的注释");
        assertThat(result.chunks().get(1).section()).isEqualTo("Java 后端 / 事务");
        assertThat(result.chunks().get(1).text()).doesNotContain("CAS");
    }

    @Test
    void overlapsAnOversizedParagraphAndKeepsUnicodeIntact() {
        var chunks = read("# JVM\n\n" + "😀".repeat(700)).chunks();
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).endsWith("😀".repeat(450));
        assertThat(chunks.get(1).text()).endsWith("😀".repeat(298));
    }

    private KnowledgeFile read(String markdown) {
        return KnowledgeFile.read(new MockMultipartFile("file", "notes.md", "text/markdown",
                markdown.getBytes(StandardCharsets.UTF_8)));
    }
}
