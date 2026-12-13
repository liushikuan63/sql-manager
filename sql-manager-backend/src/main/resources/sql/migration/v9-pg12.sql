-- EXP-15C v9 additive migration, PostgreSQL 12 dialect
-- Additive only. Requires schema (8,7) already installed.

CREATE TABLE IF NOT EXISTS t_etl_asset (
    id                 CHAR(36)     NOT NULL,
    scope_type         VARCHAR(16)  NOT NULL,
    scope_id           BIGINT       NOT NULL,
    name               VARCHAR(128) NOT NULL,
    kind               VARCHAR(32)  NOT NULL,
    current_version_no BIGINT       NULL,
    revision           BIGINT       NOT NULL,
    lifecycle_state    VARCHAR(16)  NOT NULL,
    archived_at        TIMESTAMP(6) NULL,
    created_by         BIGINT       NOT NULL,
    created_at         TIMESTAMP(6) NOT NULL,
    updated_by         BIGINT       NOT NULL,
    updated_at         TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_etl_asset PRIMARY KEY (id),
    CONSTRAINT uk_asset_scope_name UNIQUE (scope_type, scope_id, name)
);
CREATE INDEX IF NOT EXISTS idx_asset_state ON t_etl_asset (lifecycle_state, id);
COMMENT ON TABLE t_etl_asset IS 'ETL资产(生命周期唯一真值)';

CREATE TABLE IF NOT EXISTS t_etl_asset_version (
    asset_id          CHAR(36)     NOT NULL,
    version_no        BIGINT       NOT NULL,
    definition_json   TEXT         NOT NULL,
    definition_hash   CHAR(64)     NOT NULL,
    created_by        BIGINT       NOT NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_asset_version PRIMARY KEY (asset_id, version_no),
    CONSTRAINT uk_asset_version UNIQUE (asset_id, version_no),
    CONSTRAINT fk_asset_version_asset FOREIGN KEY (asset_id) REFERENCES t_etl_asset (id)
);
COMMENT ON TABLE t_etl_asset_version IS '资产不可变版本(仅追加)';

CREATE TABLE IF NOT EXISTS t_etl_consumer_revision (
    id                CHAR(36)     NOT NULL,
    owner_type        VARCHAR(16)  NOT NULL,
    flow_id           VARCHAR(36)  NOT NULL,
    flow_version_no   BIGINT       NOT NULL,
    revision_no       BIGINT       NOT NULL,
    definition_json   TEXT         NOT NULL,
    definition_hash   CHAR(64)     NOT NULL,
    created_by        BIGINT       NOT NULL,
    created_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_consumer_revision PRIMARY KEY (id),
    CONSTRAINT uk_consumer_revision UNIQUE (owner_type, flow_id, flow_version_no, revision_no),
    CONSTRAINT fk_consumer_rev_flow FOREIGN KEY (flow_id) REFERENCES t_etl_flow (id)
);
COMMENT ON TABLE t_etl_consumer_revision IS '消费者不可变修订(仅追加)';

CREATE TABLE IF NOT EXISTS t_etl_consumer_head (
    owner_type        VARCHAR(16)  NOT NULL,
    flow_id           VARCHAR(36)  NOT NULL,
    flow_version_no   BIGINT       NOT NULL,
    revision_id       CHAR(36)     NOT NULL,
    revision          BIGINT       NOT NULL,
    updated_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_consumer_head PRIMARY KEY (owner_type, flow_id, flow_version_no),
    CONSTRAINT fk_consumer_head_rev FOREIGN KEY (revision_id) REFERENCES t_etl_consumer_revision (id)
);
CREATE INDEX IF NOT EXISTS idx_consumer_head_rev ON t_etl_consumer_head (revision_id);
COMMENT ON TABLE t_etl_consumer_head IS '消费者当前修订指针(可变CAS)';

CREATE TABLE IF NOT EXISTS t_etl_asset_ref (
    consumer_revision_id        CHAR(36)    NOT NULL,
    ref_slot                    VARCHAR(64) NOT NULL,
    asset_id                    CHAR(36)    NOT NULL,
    resolved_asset_version_no   BIGINT      NOT NULL,
    mode                        VARCHAR(16) NOT NULL,
    request_id                  VARCHAR(64) NULL,
    created_at                  TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_asset_ref PRIMARY KEY (consumer_revision_id, ref_slot),
    CONSTRAINT uk_asset_ref_slot UNIQUE (consumer_revision_id, ref_slot),
    CONSTRAINT fk_asset_ref_revision FOREIGN KEY (consumer_revision_id)
        REFERENCES t_etl_consumer_revision (id),
    CONSTRAINT fk_asset_ref_asset FOREIGN KEY (asset_id) REFERENCES t_etl_asset (id)
);
CREATE INDEX IF NOT EXISTS idx_asset_ref_asset
    ON t_etl_asset_ref (asset_id, consumer_revision_id, ref_slot);
COMMENT ON TABLE t_etl_asset_ref IS '已解析引用唯一真值(仅追加)';

CREATE TABLE IF NOT EXISTS t_etl_asset_share_event (
    id                 CHAR(36)     NOT NULL,
    source_project_id  BIGINT       NOT NULL,
    target_project_id  BIGINT       NOT NULL,
    asset_id           CHAR(36)     NOT NULL,
    permission         VARCHAR(16)  NOT NULL,
    action             VARCHAR(16)  NOT NULL,
    actor_id           BIGINT       NOT NULL,
    request_id         VARCHAR(64)  NULL,
    created_at         TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_asset_share_event PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_share_event_asset ON t_etl_asset_share_event (asset_id, target_project_id);
COMMENT ON TABLE t_etl_asset_share_event IS '资产共享事件(仅追加)';

CREATE TABLE IF NOT EXISTS t_etl_asset_share_head (
    source_project_id  BIGINT       NOT NULL,
    target_project_id  BIGINT       NOT NULL,
    asset_id           CHAR(36)     NOT NULL,
    permission         VARCHAR(16)  NOT NULL,
    state              VARCHAR(16)  NOT NULL,
    revision           BIGINT       NOT NULL,
    updated_at         TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_asset_share_head PRIMARY KEY (source_project_id, target_project_id, asset_id),
    CONSTRAINT fk_share_head_asset FOREIGN KEY (asset_id) REFERENCES t_etl_asset (id)
);
COMMENT ON TABLE t_etl_asset_share_head IS '资产共享当前状态(可变CAS)';

CREATE TABLE IF NOT EXISTS t_etl_flow_lifecycle_head (
    flow_id           VARCHAR(36)  NOT NULL,
    lifecycle_state   VARCHAR(16)  NOT NULL,
    revision          BIGINT       NOT NULL,
    archived_at       TIMESTAMP(6) NULL,
    updated_at        TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_flow_lifecycle_head PRIMARY KEY (flow_id),
    CONSTRAINT fk_flow_lifecycle_flow FOREIGN KEY (flow_id) REFERENCES t_etl_flow (id)
);
COMMENT ON TABLE t_etl_flow_lifecycle_head IS '流程生命周期唯一真值(可变CAS)';

-- Append-only enforcement (defense in depth; migration role exempt)
CREATE OR REPLACE FUNCTION etl_append_only_guard() RETURNS trigger AS $$
BEGIN
    IF current_user NOT LIKE 'etl\_mig%' THEN
        RAISE EXCEPTION 'append-only violation on %', TG_TABLE_NAME
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_asset_version_no_update ON t_etl_asset_version;
CREATE TRIGGER trg_asset_version_no_update BEFORE UPDATE ON t_etl_asset_version
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_asset_version_no_delete ON t_etl_asset_version;
CREATE TRIGGER trg_asset_version_no_delete BEFORE DELETE ON t_etl_asset_version
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_consumer_revision_no_update ON t_etl_consumer_revision;
CREATE TRIGGER trg_consumer_revision_no_update BEFORE UPDATE ON t_etl_consumer_revision
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_consumer_revision_no_delete ON t_etl_consumer_revision;
CREATE TRIGGER trg_consumer_revision_no_delete BEFORE DELETE ON t_etl_consumer_revision
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_asset_ref_no_update ON t_etl_asset_ref;
CREATE TRIGGER trg_asset_ref_no_update BEFORE UPDATE ON t_etl_asset_ref
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_asset_ref_no_delete ON t_etl_asset_ref;
CREATE TRIGGER trg_asset_ref_no_delete BEFORE DELETE ON t_etl_asset_ref
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();

DROP TRIGGER IF EXISTS trg_share_event_no_update ON t_etl_asset_share_event;
CREATE TRIGGER trg_share_event_no_update BEFORE UPDATE ON t_etl_asset_share_event
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
DROP TRIGGER IF EXISTS trg_share_event_no_delete ON t_etl_asset_share_event;
CREATE TRIGGER trg_share_event_no_delete BEFORE DELETE ON t_etl_asset_share_event
    FOR EACH ROW EXECUTE PROCEDURE etl_append_only_guard();
