package cn.interviewlab;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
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
                    boolean searchable, TaskStore.View task) {}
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
    private final TaskStore tasks;

    KnowledgeBase(JdbcTemplate jdbc, TransactionTemplate transaction, ResumeStorage storage,
                  KnowledgeRetrievalService retrieval, TaskStore tasks,
                  @Value("${spring.ai.openai.embedding.base-url}") String baseUrl,
                  @Value("${spring.ai.openai.embedding.options.model}") String model) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.transaction = transaction;
        this.storage = storage;
        this.retrieval = retrieval;
        this.model = baseUrl + "|" + model;
    }

    private static final String DOCUMENTS = """
            SELECT d.*, t.status, t.error FROM knowledge_documents d
            LEFT JOIN async_task t ON d.id=t.id AND t.kind='INDEX' AND d.owner=t.owner
            WHERE d.owner=?
            """;

    List<Document> list(String owner) {
        return jdbc.query(DOCUMENTS + " ORDER BY d.created_at DESC,d.id", this::document, owner);
    }

    Document get(String owner, String id) {
        return jdbc.query(DOCUMENTS + " AND d.id=?", this::document, owner, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "知识文档不存在。"));
    }

    private Document document(ResultSet row, int index) throws SQLException {
        String status = row.getString("status");
        boolean ready = status == null || "SUCCESS".equals(status);
        String id = row.getString("id");
        return new Document(id, row.getString("filename"), row.getString("topic"),
                row.getString("difficulty"), row.getObject("created_at", OffsetDateTime.class),
                ready && model.equals(row.getString("embedding_model")),
                ready ? null : new TaskStore.View(id, status, row.getString("error")));
    }

    Document upload(String owner, String topic, String difficulty, MultipartFile file) {
        retrieval.requireEmbedding();
        KnowledgeFile source = KnowledgeFile.validate(file);
        String id = UUID.randomUUID().toString();
        storage.put(BUCKET, id, file, source.contentType());
        try {
            transaction.executeWithoutResult(status -> {
                jdbc.update("""
                        INSERT INTO knowledge_documents (id, owner, filename, topic, difficulty, embedding_model)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, id, owner, source.filename(), topic, difficulty, model);
                tasks.enqueue(id, owner, TaskStore.Kind.INDEX, 1, "openai");
            });
        } catch (RuntimeException error) {
            storage.removeAfterFailedUpload(BUCKET, id, error);
            throw error;
        }
        return get(owner, id);
    }

    Runnable prepareIndex(TaskStore.Job job) {
        Document doc = get(job.owner(), job.id());
        var chunks = KnowledgeFile.parse(doc.filename(), storage.download(BUCKET, doc.id())).chunks();
        var batch = retrieval.requireEmbedding().embed(chunks.stream().map(KnowledgeFile.Chunk::text).toList());
        if (batch.size() != chunks.size()) throw new IllegalStateException("向量条数与原文片段不一致");
        var vectors = batch.stream().map(KnowledgeRetrievalService::serializeVector).toList();
        return () -> {
            jdbc.update("UPDATE knowledge_documents SET embedding_model=? WHERE id=?", model, doc.id());
            for (int i = 0; i < chunks.size(); i++) {
                var chunk = chunks.get(i);
                jdbc.update("""
                        INSERT INTO knowledge_chunks (document_id, ordinal, location, content, section_path, embedding)
                        VALUES (?, ?, ?, ?, ?, CAST(? AS vector))
                        """, doc.id(), chunk.ordinal(), chunk.location(), chunk.text(), chunk.section(), vectors.get(i));
            }
        };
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
}
