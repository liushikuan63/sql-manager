-- EXP-15B v8 additive migration, PostgreSQL 12 dialect
-- Additive only: no DROP TABLE, no column type narrowing, no rewrite of legacy columns.
-- Requires: v7 baseline already installed (schema-postgresql.sql, 38 tables).

-- ---------------------------------------------------------------
-- 1. S1 compatibility pointer (nullable additive column)
-- ---------------------------------------------------------------
ALTER TABLE t_data_source
    ADD COLUMN IF NOT EXISTS current_credential_version_no BIGINT NULL;

COMMENT ON COLUMN t_data_source.current_credential_version_no IS '当前凭据版本号(S1兼容指针, NULL=未迁移)';

-- ---------------------------------------------------------------
-- 2. S1 compatibility immutable credential versions (§9.1 exact gate)
--    cipher_text must satisfy the JDBC metadata gate; PG TEXT metadata is verified by probe.
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_data_source_credential_version (
    datasource_id     BIGINT       NOT NULL,
    version_no        BIGINT       NOT NULL,
    key_id            VARCHAR(32)  NOT NULL,
    cipher_text       TEXT         NOT NULL,
    credential_digest VARCHAR(64)  NOT NULL,
    digest_algorithm  VARCHAR(32)  NOT NULL,
    created_by        BIGINT       NOT NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_ds_cred_ver PRIMARY KEY (datasource_id, version_no),
    CONSTRAINT uk_ds_cred_ver UNIQUE (datasource_id, version_no),
    CONSTRAINT fk_ds_cred_ver_source FOREIGN KEY (datasource_id) REFERENCES t_data_source (id)
);
COMMENT ON TABLE t_data_source_credential_version IS '数据源凭据不可变版本(S1兼容)';

-- ---------------------------------------------------------------
-- 3. Flow -> project ownership (single ownership truth)
-- ---------------------------------------------------------------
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
COMMENT ON TABLE t_etl_flow_project IS '流程-项目归属(唯一真值)';

-- ---------------------------------------------------------------
-- 4. Secrets: mutable head + immutable versions + idempotency
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_secret (
    id                 CHAR(36)     NOT NULL,
    scope_type         VARCHAR(16)  NOT NULL,
    scope_id           BIGINT       NOT NULL,
    name               VARCHAR(128) NOT NULL,
    lifecycle_state    VARCHAR(16)  NOT NULL,
    active_version_no  BIGINT       NULL,
    revision           BIGINT       NOT NULL,
    deleted            SMALLINT     NOT NULL DEFAULT 0,
    created_by         BIGINT       NOT NULL,
    created_at         TIMESTAMP(6) NOT NULL,
    updated_by         BIGINT       NOT NULL,
    updated_at         TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_secret PRIMARY KEY (id),
    CONSTRAINT uk_secret_scope_name UNIQUE (scope_type, scope_id, name)
);
CREATE INDEX IF NOT EXISTS idx_secret_active ON t_secret (id, active_version_no);
COMMENT ON TABLE t_secret IS '密钥可变头(作用域唯一名)';

CREATE TABLE IF NOT EXISTS t_secret_version (
    secret_id          CHAR(36)     NOT NULL,
    version_no         BIGINT       NOT NULL,
    key_id             VARCHAR(32)  NOT NULL,
    cipher_text        TEXT         NOT NULL,
    credential_digest  VARCHAR(64)  NOT NULL,
    digest_algorithm   VARCHAR(32)  NOT NULL,
    created_by         BIGINT       NOT NULL,
    created_at         TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_secret_version PRIMARY KEY (secret_id, version_no),
    CONSTRAINT uk_secret_version UNIQUE (secret_id, version_no),
    CONSTRAINT fk_secret_version_secret FOREIGN KEY (secret_id) REFERENCES t_secret (id)
);
COMMENT ON TABLE t_secret_version IS '密钥不可变版本(仅追加)';

CREATE TABLE IF NOT EXISTS t_secret_request (
    id                VARCHAR(64)  NOT NULL,
    actor_id          BIGINT       NOT NULL,
    operation         VARCHAR(64)  NOT NULL,
    idempotency_hash  VARCHAR(64)  NOT NULL,
    request_hash      VARCHAR(64)  NOT NULL,
    response_json     TEXT         NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_secret_request PRIMARY KEY (id),
    CONSTRAINT uk_secret_request UNIQUE (actor_id, operation, idempotency_hash)
);
COMMENT ON TABLE t_secret_request IS '密钥写操作幂等台账(仅插入)';

-- ---------------------------------------------------------------
-- 5. Run -> exact credential version binding (append-only)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_etl_run_secret_binding (
    run_id             VARCHAR(36)  NOT NULL,
    ref_kind           VARCHAR(16)  NOT NULL,
    resource_id        VARCHAR(64)  NOT NULL,
    version_no         BIGINT       NOT NULL,
    key_id             VARCHAR(32)  NOT NULL,
    credential_digest  VARCHAR(64)  NOT NULL,
    digest_algorithm   VARCHAR(32)  NOT NULL,
    created_at         TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_run_binding PRIMARY KEY (run_id, ref_kind, resource_id),
    CONSTRAINT uk_run_binding UNIQUE (run_id, ref_kind, resource_id),
    CONSTRAINT fk_run_binding_run FOREIGN KEY (run_id) REFERENCES t_etl_run (id)
);
CREATE INDEX IF NOT EXISTS idx_binding_resource ON t_etl_run_secret_binding (ref_kind, resource_id, version_no);
COMMENT ON TABLE t_etl_run_secret_binding IS '运行凭据版本绑定(仅追加)';

-- ---------------------------------------------------------------
-- 6. Audit hash chain: append-only events + singleton CAS head
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_operation_event (
    event_id          VARCHAR(64)  NOT NULL,
    sequence_no       BIGINT       NOT NULL,
    actor_id          BIGINT       NULL,
    action            VARCHAR(64)  NOT NULL,
    target_type       VARCHAR(32)  NOT NULL,
    target_id         VARCHAR(64)  NOT NULL,
    detail_json       TEXT         NOT NULL,
    occurred_at       TIMESTAMP(6) NOT NULL,
    prev_hash         CHAR(64)     NOT NULL,
    event_hash        CHAR(64)     NOT NULL,
    algorithm_version INT          NOT NULL,
    CONSTRAINT pk_operation_event PRIMARY KEY (event_id),
    CONSTRAINT uk_event_sequence UNIQUE (sequence_no),
    CONSTRAINT uk_event_hash UNIQUE (event_hash)
);
COMMENT ON TABLE t_operation_event IS '操作审计哈希链事件(仅追加)';

CREATE TABLE IF NOT EXISTS t_operation_event_head (
    id             SMALLINT     NOT NULL,
    last_sequence  BIGINT       NOT NULL,
    last_hash      CHAR(64)     NOT NULL,
    revision       BIGINT       NOT NULL,
    updated_at     TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_operation_event_head PRIMARY KEY (id),
    CONSTRAINT ck_event_head_singleton CHECK (id = 1)
);
COMMENT ON TABLE t_operation_event_head IS '操作审计链头(单例CAS)';

-- ---------------------------------------------------------------
-- 7. Migration state (singleton, activation time never reset)
-- ---------------------------------------------------------------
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
COMMENT ON TABLE t_security_migration_state IS 'v8迁移状态(单例)';

-- ---------------------------------------------------------------
-- 8. Legacy snapshot -> source trust map (insert-only)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS legacy_snapshot_hash_map (
    datasource_id             BIGINT       NOT NULL,
    legacy_configuration_hash CHAR(64)     NOT NULL,
    stable_identity_hash      CHAR(64)     NOT NULL,
    captured_source_hash      CHAR(64)     NOT NULL,
    captured_at               TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_snapshot_map PRIMARY KEY (datasource_id, legacy_configuration_hash)
);
CREATE INDEX IF NOT EXISTS idx_snapshot_map_source ON legacy_snapshot_hash_map (datasource_id);
COMMENT ON TABLE legacy_snapshot_hash_map IS '旧快照信任映射(仅插入)';

-- ---------------------------------------------------------------
-- 9. Append-only enforcement by triggers (defense in depth; migration role exempt)
-- ---------------------------------------------------------------
CREATE OR REPLACE FUNCTION etl_append_only_guard() RETURNS trigger AS $$
BEGIN
    IF current_user NOT LIKE 'etl\_mig%' THEN
        RAISE EXCEPTION 'append-only violation on %', TG_TABLE_NAME
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_ds_cred_ver_no_update ON t_data_source_credential_version;
CREATE TRIGGER trg_ds_cred_ver_no_update BEFORE UPDATE ON t_data_source_credential_version
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_ds_cred_ver_no_delete ON t_data_source_credential_version;
CREATE TRIGGER trg_ds_cred_ver_no_delete BEFORE DELETE ON t_data_source_credential_version
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_secret_ver_no_update ON t_secret_version;
CREATE TRIGGER trg_secret_ver_no_update BEFORE UPDATE ON t_secret_version
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_secret_ver_no_delete ON t_secret_version;
CREATE TRIGGER trg_secret_ver_no_delete BEFORE DELETE ON t_secret_version
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_run_binding_no_update ON t_etl_run_secret_binding;
CREATE TRIGGER trg_run_binding_no_update BEFORE UPDATE ON t_etl_run_secret_binding
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_run_binding_no_delete ON t_etl_run_secret_binding;
CREATE TRIGGER trg_run_binding_no_delete BEFORE DELETE ON t_etl_run_secret_binding
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_op_event_no_update ON t_operation_event;
CREATE TRIGGER trg_op_event_no_update BEFORE UPDATE ON t_operation_event
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_op_event_no_delete ON t_operation_event;
CREATE TRIGGER trg_op_event_no_delete BEFORE DELETE ON t_operation_event
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_snapshot_map_no_update ON legacy_snapshot_hash_map;
CREATE TRIGGER trg_snapshot_map_no_update BEFORE UPDATE ON legacy_snapshot_hash_map
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_snapshot_map_no_delete ON legacy_snapshot_hash_map;
CREATE TRIGGER trg_snapshot_map_no_delete BEFORE DELETE ON legacy_snapshot_hash_map
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_secret_req_no_update ON t_secret_request;
CREATE TRIGGER trg_secret_req_no_update BEFORE UPDATE ON t_secret_request
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_secret_req_no_delete ON t_secret_request;
CREATE TRIGGER trg_secret_req_no_delete BEFORE DELETE ON t_secret_request
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
