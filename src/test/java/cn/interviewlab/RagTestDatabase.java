package cn.interviewlab;

import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

final class RagTestDatabase implements AutoCloseable {
    private final JdbcTemplate jdbc;
    final KnowledgeRetrievers retrievers;
    final String owner = UUID.randomUUID().toString();

    RagTestDatabase() {
        DataSource source = new DriverManagerDataSource(System.getenv("RAG_TEST_JDBC_URL"),
                env("RAG_TEST_JDBC_USER", "rag_test"), env("RAG_TEST_JDBC_PASSWORD", "rag_test"));
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        retrievers = new KnowledgeRetrievers(new NamedParameterJdbcTemplate(jdbc));
    }

    void document(String id, String name, String topic, String difficulty) {
        jdbc.update("""
                INSERT INTO knowledge_documents (id, owner, filename, topic, difficulty, embedding_model)
                VALUES (?, ?, ?, ?, ?, 'fixture')
                """, id, owner, name, topic, difficulty);
    }

    void chunk(String document, int index, String section, String text, float[] vector) {
        jdbc.update("""
                INSERT INTO knowledge_chunks (document_id, ordinal, location, section_path, content, embedding)
                VALUES (?, ?, ?, ?, ?, CAST(? AS vector))
                """, document, index, "片段 " + index, section, text, KnowledgeRetrievalService.serializeVector(vector));
    }

    KnowledgeRetrievers.Scope scope(String topic) {
        return new KnowledgeRetrievers.Scope(owner, topic, "进阶", "fixture");
    }

    @Override
    public void close() {
        jdbc.update("DELETE FROM knowledge_chunks WHERE document_id IN (SELECT id FROM knowledge_documents WHERE owner = ?)", owner);
        jdbc.update("DELETE FROM knowledge_documents WHERE owner = ?", owner);
    }

    static String env(String variable, String fallback) {
        String value = System.getenv(variable);
        return value == null || value.isBlank() ? fallback : value;
    }
}
