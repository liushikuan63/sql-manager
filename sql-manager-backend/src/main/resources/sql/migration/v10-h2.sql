-- P4 v10 additive migration, H2 dialect (test/CI only)
-- Adds SQL Workbench query history and saved snippets tables.

CREATE TABLE IF NOT EXISTS sql_query_history (
    id                VARCHAR(36)  NOT NULL,
    user_id           BIGINT       NOT NULL,
    datasource_id     BIGINT       NOT NULL,
    schema_name       VARCHAR(128) NULL,
    sql_text          TEXT         NOT NULL,
    statement_type    VARCHAR(32)  NOT NULL,
    allow_write       BOOLEAN      NOT NULL DEFAULT FALSE,
    status            VARCHAR(24)  NOT NULL,
    row_count         BIGINT       NOT NULL DEFAULT 0,
    duration_ms       BIGINT       NOT NULL DEFAULT 0,
    error_message     TEXT         NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_sql_query_history PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_sql_history_user_time ON sql_query_history (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_sql_history_ds_time ON sql_query_history (datasource_id, created_at DESC);

CREATE TABLE IF NOT EXISTS sql_saved_snippets (
    id                VARCHAR(36)  NOT NULL,
    user_id           BIGINT       NOT NULL,
    datasource_id     BIGINT       NULL,
    title             VARCHAR(128) NOT NULL,
    description       VARCHAR(512) NULL,
    sql_text          TEXT         NOT NULL,
    tags_json         VARCHAR(512) NULL,
    shared            BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at        TIMESTAMP(6) NOT NULL,
    updated_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_sql_saved_snippets PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_sql_snippets_user ON sql_saved_snippets (user_id, updated_at DESC);
