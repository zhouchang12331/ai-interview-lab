-- 每场面试只有一份最终报告，每个文档 ID 对应一次上传。任务 ID 复用业务 UUID。
CREATE TABLE async_task (
    id varchar(36) PRIMARY KEY,
    owner varchar(36) NOT NULL,
    kind text NOT NULL CHECK (kind IN ('REPORT','INDEX')),
    version integer NOT NULL,
    mode text NOT NULL,
    status text NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING','RUNNING','RETRY_WAIT','FAILED','SUCCESS','CANCELLED')),
    retries integer NOT NULL DEFAULT 0,
    due_at timestamptz NOT NULL DEFAULT now(),
    lease_until timestamptz,
    token uuid,
    error text,
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX async_dispatch ON async_task (due_at) WHERE status IN ('PENDING','RETRY_WAIT');
CREATE INDEX async_expired ON async_task (lease_until) WHERE status = 'RUNNING';
CREATE INDEX async_owner ON async_task(owner, kind) WHERE status <> 'SUCCESS';
