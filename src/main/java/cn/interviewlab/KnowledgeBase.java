package cn.interviewlab;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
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
    record Source(String documentId, String filename, int ordinal, String location, String excerpt) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ResumeStorage storage;
    private final ObjectProvider<EmbeddingModel> embeddings;
    private final String model;

    KnowledgeBase(JdbcTemplate jdbc, TransactionTemplate transaction, ResumeStorage storage,
                  ObjectProvider<EmbeddingModel> embeddings,
                  @Value("${spring.ai.openai.embedding.base-url}") String baseUrl,
                  @Value("${spring.ai.openai.embedding.options.model}") String model) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.storage = storage;
        this.embeddings = embeddings;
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
        var embeddingModel = requireModel();
        KnowledgeFile source = KnowledgeFile.read(file);
        var chunks = source.chunks();
        List<String> vectors = embed(() -> {
            var batch = embeddingModel.embed(chunks.stream().map(KnowledgeFile.Chunk::text).toList());
            if (batch.size() != chunks.size()) {
                throw new IllegalStateException("向量条数与原文片段不一致");
            }
            return batch.stream().map(this::vector).toList();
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
                            INSERT INTO knowledge_chunks (document_id, ordinal, location, content, embedding)
                            VALUES (?, ?, ?, ?, CAST(? AS vector))
                            """, id, chunk.ordinal(), chunk.location(), chunk.text(), vectors.get(i));
                }
            });
        } catch (RuntimeException error) {
            storage.removeAfterFailedUpload(BUCKET, id, error);
            throw error;
        }
        return get(owner, id);
    }

    List<Source> search(String owner, String topic, String difficulty, String query) {
        var embeddingModel = requireModel();
        Boolean available = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM knowledge_documents
                WHERE owner = ? AND topic = ? AND difficulty = ? AND embedding_model = ?)
                """, Boolean.class, owner, topic, difficulty, model);
        if (!Boolean.TRUE.equals(available)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "没有匹配主题和难度的已索引资料，请先上传知识文档。");
        }
        String vector = embed(() -> vector(embeddingModel.embed(query)));
        List<Source> sources = jdbc.query("""
                SELECT d.id, d.filename, c.ordinal, c.location, c.content
                FROM knowledge_chunks c JOIN knowledge_documents d ON c.document_id = d.id
                WHERE d.owner = ? AND d.topic = ? AND d.difficulty = ? AND d.embedding_model = ?
                  AND vector_dims(c.embedding) = vector_dims(CAST(? AS vector))
                ORDER BY c.embedding <=> CAST(? AS vector), d.id, c.ordinal
                FETCH FIRST 8 ROWS ONLY
                """, (row, index) -> new Source(row.getString("id"), row.getString("filename"), row.getInt("ordinal"),
                row.getString("location"), row.getString("content")), owner, topic, difficulty, model, vector, vector);
        if (sources.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "没有找到可用于出题的知识片段。");
        }
        return sources;
    }

    List<Source> searchForResume(String owner, String difficulty, String resume) {
        Boolean indexed = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM knowledge_documents
                WHERE owner = ? AND difficulty = ? AND embedding_model = ?)
                """, Boolean.class, owner, difficulty, model);
        if (!Boolean.TRUE.equals(indexed)) {
            return List.of();
        }
        int length = Math.min(2000, resume.codePointCount(0, resume.length()));
        String query = "Java 后端 岗位技能 项目实践 " + resume.substring(0, resume.offsetByCodePoints(0, length));
        var embeddingModel = requireModel();
        String vector = embed(() -> vector(embeddingModel.embed(query)));
        return jdbc.query("""
                SELECT d.id, d.filename, c.ordinal, c.location, c.content
                FROM knowledge_chunks c JOIN knowledge_documents d ON c.document_id = d.id
                WHERE d.owner = ? AND d.difficulty = ? AND d.embedding_model = ?
                  AND CASE WHEN vector_dims(c.embedding) = vector_dims(CAST(? AS vector))
                           THEN (c.embedding <=> CAST(? AS vector)) <= 0.65 ELSE false END
                ORDER BY c.embedding <=> CAST(? AS vector), d.id, c.ordinal
                FETCH FIRST 6 ROWS ONLY
                """, (row, index) -> new Source(row.getString("id"), row.getString("filename"), row.getInt("ordinal"),
                row.getString("location"), row.getString("content")), owner, difficulty, model,
                vector, vector, vector);
    }

    private EmbeddingModel requireModel() {
        var model = embeddings.getIfAvailable();
        if (model == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "知识库需要配置支持向量嵌入的模型 API。");
        }
        return model;
    }

    private String vector(float[] values) {
        boolean nonzero = false;
        for (float value : values) {
            if (!Float.isFinite(value)) {
                throw new IllegalStateException("模型返回了无效向量");
            }
            nonzero |= value != 0;
        }
        if (!nonzero) {
            throw new IllegalStateException("模型返回了零向量");
        }
        return Arrays.toString(values);
    }

    private <T> T embed(Supplier<T> request) {
        try {
            return request.get();
        } catch (RuntimeException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "向量模型调用失败，请检查嵌入模型、地址和密钥。");
        }
    }
}
