CREATE TABLE resumes (
    id VARCHAR(36) PRIMARY KEY,
    owner VARCHAR(36) NOT NULL,
    filename VARCHAR(255) NOT NULL,
    content TEXT NOT NULL,
    analysis TEXT,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX resumes_owner_created_idx ON resumes (owner, created_at DESC);
CREATE TABLE interviews (
    id VARCHAR(36) PRIMARY KEY,
    owner VARCHAR(36) NOT NULL,
    role VARCHAR(100) NOT NULL,
    difficulty VARCHAR(20) NOT NULL,
    resume_id VARCHAR(36) REFERENCES resumes(id),
    question_limit INTEGER NOT NULL CHECK (question_limit BETWEEN 3 AND 8),
    revision INTEGER NOT NULL,
    turns TEXT NOT NULL,
    report TEXT,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX interviews_owner_created_idx ON interviews (owner, created_at DESC);
