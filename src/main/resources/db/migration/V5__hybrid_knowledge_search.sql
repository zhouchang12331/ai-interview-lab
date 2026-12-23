ALTER TABLE knowledge_chunks ADD COLUMN section_path text NOT NULL DEFAULT '';

-- 中日韩汉字片段按相邻双字切分，专业术语保留完整规范化词。
CREATE FUNCTION interview_kb_tokens(input text) RETURNS text[]
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT COALESCE(array_agg(token ORDER BY sequence, part), ARRAY[]::text[])
    FROM regexp_matches(lower(normalize(input, NFKC) COLLATE "C"),
         '[a-z0-9]+(?:[-_.][a-z0-9]+)*|[㐀-䶿一-鿿]+', 'g')
         WITH ORDINALITY AS matches(term, sequence)
    CROSS JOIN LATERAL (
        SELECT 0 AS part, regexp_replace(term[1], '[-_.]', '', 'g') AS token
        WHERE term[1] COLLATE "C" ~ '^[a-z0-9]' OR char_length(term[1]) = 1
        UNION ALL
        SELECT n, substr(term[1], n, 2)
        FROM generate_series(1, char_length(term[1]) - 1) AS n
        WHERE term[1] COLLATE "C" !~ '^[a-z0-9]'
    ) AS terms
$$;

CREATE FUNCTION interview_kb_tsv(input text) RETURNS tsvector
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT to_tsvector('simple'::regconfig, array_to_string(interview_kb_tokens(input), ' '))
$$;

CREATE FUNCTION interview_kb_query(input text) RETURNS tsquery
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT to_tsquery('simple'::regconfig, COALESCE(string_agg(quote_literal(token), ' | '), ''))
    FROM (
        SELECT token, min(position) AS first_position
        FROM unnest(interview_kb_tokens(input)) WITH ORDINALITY AS parts(token, position)
        GROUP BY token ORDER BY first_position LIMIT 100
    ) AS distinct_terms
$$;

ALTER TABLE knowledge_chunks ADD COLUMN search_terms tsvector
GENERATED ALWAYS AS (
    setweight(interview_kb_tsv(section_path), 'A') || setweight(interview_kb_tsv(content), 'B')
) STORED;
CREATE INDEX knowledge_chunks_search_terms ON knowledge_chunks USING gin (search_terms);

-- 默认嵌入模型为 1536 维。旧数据和其他维度仍走精确检索。
CREATE INDEX knowledge_chunks_embedding_1536 ON knowledge_chunks
USING hnsw ((embedding::vector(1536)) vector_cosine_ops)
WHERE vector_dims(embedding) = 1536;
