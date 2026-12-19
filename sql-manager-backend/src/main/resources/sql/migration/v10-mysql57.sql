-- P4 v10 additive migration, MySQL 5.7+ dialect
-- Adds SQL Workbench query history and saved snippets tables.

CREATE TABLE IF NOT EXISTS sql_query_history (
    id                VARCHAR(36)  NOT NULL,
    user_id           BIGINT       NOT NULL,
    datasource_id     BIGINT       NOT NULL,
    schema_name       VARCHAR(128) NULL,
    sql_text          MEDIUMTEXT   NOT NULL,
    statement_type    VARCHAR(32)  NOT NULL,
    allow_write       TINYINT(1)   NOT NULL DEFAULT 0,
    status            VARCHAR(24)  NOT NULL,
    row_count         BIGINT       NOT NULL DEFAULT 0,
    duration_ms       BIGINT       NOT NULL DEFAULT 0,
    error_message     TEXT         NULL,
    created_at        DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_sql_history_user_time (user_id, created_at),
    KEY idx_sql_history_ds_time (datasource_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='SQL工作台执行历史';

CREATE TABLE IF NOT EXISTS sql_saved_snippets (
    id                VARCHAR(36)  NOT NULL,
    user_id           BIGINT       NOT NULL,
    datasource_id     BIGINT       NULL,
    title             VARCHAR(128) NOT NULL,
    description       VARCHAR(512) NULL,
    sql_text          MEDIUMTEXT   NOT NULL,
    tags_json         VARCHAR(512) NULL,
    shared            TINYINT(1)   NOT NULL DEFAULT 0,
    created_at        DATETIME(6)  NOT NULL,
    updated_at        DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_sql_snippets_user (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='SQL工作台常用脚本';
