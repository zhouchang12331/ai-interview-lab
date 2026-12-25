package cn.interviewlab;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class KnowledgeRetrievers {
    record Scope(String owner, String topic, String difficulty, String model) {}

    private static final String CHUNKS = """
            SELECT d.id, d.filename, c.ordinal, c.location, c.content, c.section_path
            FROM knowledge_chunks c JOIN knowledge_documents d ON c.document_id = d.id
            """;
    private static final String SCOPE = """
            d.owner = :owner AND d.difficulty = :difficulty AND d.embedding_model = :model
            AND (CAST(:topic AS text) IS NULL OR d.topic = :topic)
            """;
    private static final String EXACT_DISTANCE = "c.embedding <=> CAST(:vector AS vector)";
    private static final String ANN_DISTANCE = "c.embedding::vector(1536) <=> CAST(:vector AS vector(1536))";
    private final NamedParameterJdbcTemplate jdbc;

    KnowledgeRetrievers(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean available(Scope scope) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM knowledge_documents d JOIN knowledge_chunks c ON d.id=c.document_id WHERE " + SCOPE + ")",
                params(scope), Boolean.class));
    }

    List<KnowledgeBase.Source> vector(Scope scope, String vector, int dimensions, int limit,
                                      Double maxDistance, boolean useAnn) {
        var args = params(scope).addValue("vector", vector).addValue("dimensions", dimensions)
                .addValue("limit", limit).addValue("distance", maxDistance);
        if (useAnn && dimensions == 1536) {
            // 扫描全局 HNSW 后可能因工作区过滤而不足，补走精确路径。
            var approximate = retrieveVector(args, "vector_dims(c.embedding) = 1536", ANN_DISTANCE, false);
            if (approximate.size() == limit) {
                return approximate;
            }
        }
        return retrieveVector(args, "vector_dims(c.embedding) = :dimensions", EXACT_DISTANCE, true);
    }

    private List<KnowledgeBase.Source> retrieveVector(MapSqlParameterSource args, String dimensions,
                                                      String distance, boolean stableOrder) {
        String sql = CHUNKS + "WHERE " + SCOPE + " AND " + dimensions
                + " AND CASE WHEN " + dimensions + " THEN CAST(:distance AS double precision) IS NULL OR ("
                + distance + ") <= :distance ELSE false END ORDER BY " + distance
                + (stableOrder ? ", d.id, c.ordinal" : "") + " LIMIT :limit";
        return jdbc.query(sql, args, this::source);
    }

    List<KnowledgeBase.Source> keyword(Scope scope, String query, int limit) {
        String sql = CHUNKS + """
                CROSS JOIN (SELECT interview_kb_query(:query) AS keywords) q
                WHERE
                """ + SCOPE + """
                AND c.search_terms @@ q.keywords
                ORDER BY ts_rank(c.search_terms, q.keywords, 32) DESC, d.id, c.ordinal
                LIMIT :limit
                """;
        return jdbc.query(sql, params(scope).addValue("query", query).addValue("limit", limit), this::source);
    }

    private MapSqlParameterSource params(Scope scope) {
        return new MapSqlParameterSource("owner", scope.owner()).addValue("topic", scope.topic())
                .addValue("difficulty", scope.difficulty()).addValue("model", scope.model());
    }

    private KnowledgeBase.Source source(ResultSet row, int index) throws SQLException {
        String section = row.getString("section_path");
        String location = row.getString("location");
        if (!section.isBlank()) {
            location = section + " · " + location;
        }
        return new KnowledgeBase.Source(row.getString("id"), row.getString("filename"), row.getInt("ordinal"),
                location, row.getString("content"));
    }
}
