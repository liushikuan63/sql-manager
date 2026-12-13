-- EXP-15B v8 additive migration, H2 dialect (test/CI only, never production evidence)
-- Mirrors v8-mysql57.sql / v8-pg12.sql semantics. H2 proves structure and single-process
-- logic only; it does NOT prove privilege isolation, dialect locking or concurrency.

-- 1. S1 compatibility pointer
ALTER TABLE t_data_source ADD COLUMN IF NOT EXISTS current_credential_version_no BIGINT NULL;

-- 2. S1 compatibility immutable credential versions (§9.1 exact gate)
CREATE TABLE IF NOT EXISTS t_data_source_credential_version (
    datasource_id     BIGINT       NOT NULL,
    version_no        BIGINT       NOT NULL,
    key_id            VARCHAR(32)  NOT NULL,
    cipher_text       CLOB         NOT NULL,
    credential_digest VARCHAR(64)  NOT NULL,
    digest_algorithm  VARCHAR(32)  NOT NULL,
    created_by        BIGINT       NOT NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_ds_cred_ver PRIMARY KEY (datasource_id, version_no),
    CONSTRAINT uk_ds_cred_ver UNIQUE (datasource_id, version_no),
    CONSTRAINT fk_ds_cred_ver_source FOREIGN KEY (datasource_id) REFERENCES t_data_source (id)
);

-- 3. Flow -> project ownership
CREATE TABLE IF NOT EXISTS t_etl_flow_project (
    flow_id    VARCHAR(36)  NOT NULL,
    project_id BIGINT       NOT NULL,
    revision   BIGINT       NOT NULL,
    created_by BIGINT       NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_flow_project PRIMARY KEY (flow_id),
    CONSTRAINT fk_flow_project_flow FOREIGN KEY (flow_id) REFERENCES t_etl_flow (id),
    CONSTRAINT fk_flow_project_project FOREIGN KEY (project_id) REFERENCES t_migration_project (id)
);
CREATE INDEX IF NOT EXISTS idx_flow_project_project ON t_etl_flow_project (project_id);

-- 4. Secrets
CREATE TABLE IF NOT EXISTS t_secret (
    id                CHAR(36)     NOT NULL,
    scope_type        VARCHAR(16)  NOT NULL,
    scope_id          BIGINT       NOT NULL,
    name              VARCHAR(128) NOT NULL,
    lifecycle_state   VARCHAR(16)  NOT NULL,
    active_version_no BIGINT       NULL,
    revision          BIGINT       NOT NULL,
    deleted           SMALLINT     NOT NULL DEFAULT 0,
    created_by        BIGINT       NOT NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    updated_by        BIGINT       NOT NULL,
    updated_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_secret PRIMARY KEY (id),
    CONSTRAINT uk_secret_scope_name UNIQUE (scope_type, scope_id, name)
);
CREATE INDEX IF NOT EXISTS idx_secret_active ON t_secret (id, active_version_no);

CREATE TABLE IF NOT EXISTS t_secret_version (
    secret_id         CHAR(36)     NOT NULL,
    version_no        BIGINT       NOT NULL,
    key_id            VARCHAR(32)  NOT NULL,
    cipher_text       CLOB         NOT NULL,
    credential_digest VARCHAR(64)  NOT NULL,
    digest_algorithm  VARCHAR(32)  NOT NULL,
    created_by        BIGINT       NOT NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_secret_version PRIMARY KEY (secret_id, version_no),
    CONSTRAINT uk_secret_version UNIQUE (secret_id, version_no),
    CONSTRAINT fk_secret_version_secret FOREIGN KEY (secret_id) REFERENCES t_secret (id)
);

CREATE TABLE IF NOT EXISTS t_secret_request (
    id               VARCHAR(64)  NOT NULL,
    actor_id         BIGINT       NOT NULL,
    operation        VARCHAR(64)  NOT NULL,
    idempotency_hash VARCHAR(64)  NOT NULL,
    request_hash     VARCHAR(64)  NOT NULL,
    response_json    CLOB         NULL,
    created_at       TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_secret_request PRIMARY KEY (id),
    CONSTRAINT uk_secret_request UNIQUE (actor_id, operation, idempotency_hash)
);

-- 5. Run -> credential version binding
CREATE TABLE IF NOT EXISTS t_etl_run_secret_binding (
    run_id            VARCHAR(36)  NOT NULL,
    ref_kind          VARCHAR(16)  NOT NULL,
    resource_id       VARCHAR(64)  NOT NULL,
    version_no        BIGINT       NOT NULL,
    key_id            VARCHAR(32)  NOT NULL,
    credential_digest VARCHAR(64)  NOT NULL,
    digest_algorithm  VARCHAR(32)  NOT NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_run_binding PRIMARY KEY (run_id, ref_kind, resource_id),
    CONSTRAINT uk_run_binding UNIQUE (run_id, ref_kind, resource_id),
    CONSTRAINT fk_run_binding_run FOREIGN KEY (run_id) REFERENCES t_etl_run (id)
);
CREATE INDEX IF NOT EXISTS idx_binding_resource ON t_etl_run_secret_binding (ref_kind, resource_id, version_no);

-- 6. Audit hash chain
CREATE TABLE IF NOT EXISTS t_operation_event (
    event_id          VARCHAR(64)  NOT NULL,
    sequence_no       BIGINT       NOT NULL,
    actor_id          BIGINT       NULL,
    action            VARCHAR(64)  NOT NULL,
    target_type       VARCHAR(32)  NOT NULL,
    target_id         VARCHAR(64)  NOT NULL,
    detail_json       CLOB         NOT NULL,
    occurred_at       TIMESTAMP(6) NOT NULL,
    prev_hash         CHAR(64)     NOT NULL,
    event_hash        CHAR(64)     NOT NULL,
    algorithm_version INT          NOT NULL,
    CONSTRAINT pk_operation_event PRIMARY KEY (event_id),
    CONSTRAINT uk_event_sequence UNIQUE (sequence_no),
    CONSTRAINT uk_event_hash UNIQUE (event_hash)
);

CREATE TABLE IF NOT EXISTS t_operation_event_head (
    id            SMALLINT     NOT NULL,
    last_sequence BIGINT       NOT NULL,
    last_hash     CHAR(64)     NOT NULL,
    revision      BIGINT       NOT NULL,
    updated_at    TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_operation_event_head PRIMARY KEY (id),
    CONSTRAINT ck_event_head_singleton CHECK (id = 1)
);

-- 7. Migration state
CREATE TABLE IF NOT EXISTS t_security_migration_state (
    id                     SMALLINT     NOT NULL,
    status                 VARCHAR(32)  NOT NULL,
    activated_at           TIMESTAMP(6) NOT NULL,
    plaintext_deadline     TIMESTAMP(6) NOT NULL,
    cursor_kind            VARCHAR(32)  NULL,
    cursor_value           VARCHAR(128) NULL,
    verified_head_sequence BIGINT       NULL,
    verified_head_hash     CHAR(64)     NULL,
    attempt_count          INT          NOT NULL DEFAULT 0,
    revision               BIGINT       NOT NULL,
    updated_at             TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_security_migration_state PRIMARY KEY (id),
    CONSTRAINT ck_migration_singleton CHECK (id = 1)
);

-- 8. Legacy snapshot trust map
CREATE TABLE IF NOT EXISTS legacy_snapshot_hash_map (
    datasource_id             BIGINT       NOT NULL,
    legacy_configuration_hash CHAR(64)     NOT NULL,
    stable_identity_hash      CHAR(64)     NOT NULL,
    captured_source_hash      CHAR(64)     NOT NULL,
    captured_at               TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_snapshot_map PRIMARY KEY (datasource_id, legacy_configuration_hash)
);
CREATE INDEX IF NOT EXISTS idx_snapshot_map_source ON legacy_snapshot_hash_map (datasource_id);

-- 9. Append-only enforcement: no triggers here. H2 cannot prove privilege isolation,
--    and the production defense is the runtime account lacking UPDATE/DELETE
--    (verified on real MySQL 5.7 and PostgreSQL 12). Tests assert via JDBC metadata
--    and privilege probes on the real engines, not here.
