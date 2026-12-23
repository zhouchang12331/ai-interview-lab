package cn.interviewlab;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
class KnowledgeBase {
    static final String BUCKET = "interview-knowledge";
    static final String TOPICS = "Java|Spring|MySQL|Redis";
    static final String DIFFICULTIES = "基础|进阶|挑战";

    record Document(String id, String filename, String topic, String difficulty, OffsetDateTime createdAt,
                    boolean searchable) {}
    record ChunkId(String documentId, int ordinal) {}
    record Source(String documentId, String filename, int ordinal, String location, String excerpt) {
        ChunkId chunkId() {
            return new ChunkId(documentId, ordinal);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ResumeStorage storage;
    private final KnowledgeRetrievalService retrieval;
    private final String model;

    KnowledgeBase(JdbcTemplate jdbc, TransactionTemplate transaction, ResumeStorage storage,
                  KnowledgeRetrievalService retrieval,
                  @Value("${spring.ai.openai.embedding.base-url}") String baseUrl,
                  @Value("${spring.ai.openai.embedding.options.model}") String model) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.storage = storage;
        this.retrieval = retrieval;
        this.model = baseUrl + "|" + model;
    }

    List<Document> list(String owner) {
        return jdbc.query("""
                SELECT * FROM knowledge_documents WHERE owner = ? ORDER BY created_at DESC, id
                """, this::document, owner);
    }

    Document get(String owner, String id) {
        return jdbc.query("SELECT * FROM knowledge_documents WHERE owner = ? AND id = ?", this::document, owner, id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "知识文档不存在。"));
    }

    private Document document(ResultSet row, int index) throws SQLException {
        return new Document(row.getString("id"), row.getString("filename"), row.getString("topic"),
                row.getString("difficulty"), row.getObject("created_at", OffsetDateTime.class),
                model.equals(row.getString("embedding_model")));
    }

    Document upload(String owner, String topic, String difficulty, MultipartFile file) {
        var embeddingModel = retrieval.requireEmbedding();
        KnowledgeFile source = KnowledgeFile.read(file);
        var chunks = source.chunks();
        List<String> vectors = embed(() -> {
            var batch = embeddingModel.embed(chunks.stream().map(KnowledgeFile.Chunk::text).toList());
            if (batch.size() != chunks.size()) {
                throw new IllegalStateException("向量条数与原文片段不一致");
            }
            return batch.stream().map(KnowledgeRetrievalService::serializeVector).toList();
        });
        String id = UUID.randomUUID().toString();
        storage.put(BUCKET, id, file, source.contentType());
        try {
            transaction.executeWithoutResult(status -> {
                jdbc.update("""
                        INSERT INTO knowledge_documents (id, owner, filename, topic, difficulty, embedding_model)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, id, owner, source.filename(), topic, difficulty, model);
                for (int i = 0; i < chunks.size(); i++) {
                    var chunk = chunks.get(i);
                    jdbc.update("""
                            INSERT INTO knowledge_chunks (document_id, ordinal, location, content, section_path, embedding)
                            VALUES (?, ?, ?, ?, ?, CAST(? AS vector))
                            """, id, chunk.ordinal(), chunk.location(), chunk.text(), chunk.section(), vectors.get(i));
                }
            });
        } catch (RuntimeException error) {
            storage.removeAfterFailedUpload(BUCKET, id, error);
            throw error;
        }
        return get(owner, id);
    }

    List<Source> search(String owner, String topic, String difficulty, String query) {
        var scope = new KnowledgeRetrievers.Scope(owner, topic, difficulty, model);
        if (!retrieval.available(scope)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "没有匹配主题和难度的已索引资料，请先上传知识文档。");
        }
        var sources = retrieval.retrieve(scope, query, null);
        if (sources.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "没有找到可用于出题的知识片段。");
        }
        return sources;
    }

    List<Source> searchForResume(String owner, String difficulty, String resume) {
        var scope = new KnowledgeRetrievers.Scope(owner, null, difficulty, model);
        if (!retrieval.available(scope)) {
            return List.of();
        }
        String query = "Java 后端 岗位技能 项目实践 " + KnowledgeRetrievalService.compact(resume, 2000);
        // 简历原文用于原有 Embedding，外部重排序只发送岗位和技术词。
        return retrieval.retrieve(scope, query, "Java 后端 岗位技能 项目实践 "
                + InterviewRetrievalQueries.answerHint(resume), 0.65);
    }

    List<Source> searchForScoring(String owner, String topic, String difficulty, String anchor, String answerContext) {
        var scope = new KnowledgeRetrievers.Scope(owner, topic, difficulty, model);
        if (!retrieval.available(scope)) {
            return List.of();
        }
        return retrieval.retrieve(scope, anchor, anchor + "\n待评估回答片段：" + answerContext, 0.65);
    }

    private <T> T embed(Supplier<T> request) {
        try {
            return request.get();
        } catch (RuntimeException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "向量模型调用失败，请检查嵌入模型、地址和密钥。");
        }
    }
}
