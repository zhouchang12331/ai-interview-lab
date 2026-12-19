CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE knowledge_documents (
    id varchar(36) PRIMARY KEY,
    owner varchar(36) NOT NULL,
    filename varchar(255) NOT NULL,
    topic varchar(24) NOT NULL,
    difficulty varchar(20) NOT NULL,
    embedding_model varchar(512) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX knowledge_documents_scope ON knowledge_documents (owner, topic, difficulty, embedding_model);

CREATE TABLE knowledge_chunks (
    document_id varchar(36) NOT NULL REFERENCES knowledge_documents (id),
    ordinal integer NOT NULL,
    location varchar(80) NOT NULL,
    content text NOT NULL,
    embedding vector NOT NULL,
    PRIMARY KEY (document_id, ordinal)
);

ALTER TABLE interviews ADD COLUMN knowledge_topic varchar(24);
