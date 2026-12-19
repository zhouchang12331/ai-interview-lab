CREATE TABLE resume_assessments (
    id varchar(36) PRIMARY KEY,
    resume_id varchar(36) NOT NULL REFERENCES resumes (id) ON DELETE CASCADE,
    target_level varchar(20) NOT NULL CHECK (target_level IN ('初级', '中级', '高级')),
    score integer NOT NULL CHECK (score BETWEEN 0 AND 100),
    report text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX resume_assessments_history ON resume_assessments (resume_id, created_at DESC, id);
