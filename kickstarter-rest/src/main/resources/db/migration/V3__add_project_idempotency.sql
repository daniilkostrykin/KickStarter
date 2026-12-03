CREATE TABLE project_idempotency (
    principal_id VARCHAR(200) NOT NULL,
    operation VARCHAR(80) NOT NULL,
    operation_key UUID NOT NULL,
    request_fingerprint CHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('IN_PROGRESS', 'COMPLETED')),
    project_id BIGINT,
    response_title VARCHAR(100),
    response_description TEXT,
    response_goal NUMERIC(15, 2),
    response_pledged NUMERIC(15, 2),
    response_status VARCHAR(32),
    response_deadline TIMESTAMPTZ,
    response_author_id BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL DEFAULT (clock_timestamp() + INTERVAL '24 hours'),
    PRIMARY KEY (principal_id, operation, operation_key),
    CHECK ((state = 'IN_PROGRESS' AND project_id IS NULL AND response_title IS NULL)
        OR (state = 'COMPLETED' AND project_id IS NOT NULL AND response_title IS NOT NULL))
);

-- Снимок ответа сохраняется независимо от будущих изменений/удаления проекта.
-- Истёкший ключ отклоняется с 410, не освобождается автоматически для нового эффекта.
CREATE INDEX idx_project_idempotency_expiry ON project_idempotency(expires_at);
