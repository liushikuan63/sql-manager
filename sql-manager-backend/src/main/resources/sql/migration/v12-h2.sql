ALTER TABLE t_sys_user ADD COLUMN IF NOT EXISTS token_version INT NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS t_etl_run_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    seq_no INT NOT NULL DEFAULT 0,
    level VARCHAR(16) NOT NULL DEFAULT 'INFO',
    node_id VARCHAR(128),
    message CLOB NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_etl_run_log_run_seq ON t_etl_run_log (run_id, seq_no);

CREATE TABLE IF NOT EXISTS t_etl_node_metric (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_kind VARCHAR(64),
    rows_in BIGINT NOT NULL DEFAULT 0,
    rows_out BIGINT NOT NULL DEFAULT 0,
    rows_rejected BIGINT NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    spill_bytes BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_etl_node_metric_run ON t_etl_node_metric (run_id);

CREATE TABLE IF NOT EXISTS t_schema_baseline (
    id VARCHAR(64) PRIMARY KEY,
    datasource_id BIGINT NOT NULL,
    schema_name VARCHAR(128) NOT NULL,
    snapshot_json CLOB NOT NULL,
    ddl_executed CLOB,
    operator_id BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_schema_baseline_ds ON t_schema_baseline (datasource_id, schema_name);

CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (
    run_id VARCHAR(64) PRIMARY KEY,
    source_count BIGINT NOT NULL DEFAULT 0,
    target_count BIGINT NOT NULL DEFAULT 0,
    reject_count BIGINT NOT NULL DEFAULT 0,
    diff_count BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL,
    detail_json CLOB,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
