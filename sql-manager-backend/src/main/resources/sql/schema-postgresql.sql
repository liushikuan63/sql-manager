-- ============================================================
-- PostgreSQL 建表脚本（schema: supersql）
-- ============================================================

-- 数据源表
CREATE TABLE IF NOT EXISTS t_data_source (
    id BIGSERIAL NOT NULL,
    name VARCHAR(128) NOT NULL,
    db_type VARCHAR(32) NOT NULL,
    host VARCHAR(128) NOT NULL,
    port INT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    username VARCHAR(64) NOT NULL,
    password VARCHAR(256) NOT NULL,
    charset VARCHAR(32) NOT NULL DEFAULT 'utf8mb4',
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT uk_ds_name UNIQUE (name, deleted)
);

-- 迁移项目表
CREATE TABLE IF NOT EXISTS t_migration_project (
    id BIGSERIAL NOT NULL,
    name VARCHAR(128) NOT NULL,
    src_source_id BIGINT NOT NULL,
    dest_source_id BIGINT NOT NULL,
    src_schema VARCHAR(512) DEFAULT NULL,
    dest_schema VARCHAR(512) DEFAULT NULL,
    status INT NOT NULL DEFAULT 1,
    conflict_strategy INT NOT NULL DEFAULT 1,
    create_table_strategy INT DEFAULT 1,
    description VARCHAR(512) DEFAULT NULL,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id)
);

-- 迁移任务表
CREATE TABLE IF NOT EXISTS t_migration_task (
    id BIGSERIAL NOT NULL,
    project_id BIGINT NOT NULL,
    src_schema VARCHAR(128) NOT NULL,
    src_table VARCHAR(128) NOT NULL,
    dest_schema VARCHAR(128) NOT NULL,
    dest_table VARCHAR(128) NOT NULL,
    migrate_mode INT NOT NULL DEFAULT 3,
    where_condition VARCHAR(1024) DEFAULT NULL,
    time_field VARCHAR(128) DEFAULT NULL,  -- v3.19：按时间范围迁移——源表时间列名
    time_start VARCHAR(64) DEFAULT NULL,   -- v3.19：时间范围起始（含）
    time_end VARCHAR(64) DEFAULT NULL,     -- v3.19：时间范围结束（含）
    ignore_dup BOOLEAN NOT NULL DEFAULT false,  -- v3.25：写入目标忽略重复主键（源表窗口内重复主键时 ON CONFLICT DO NOTHING）
    batch_size INT NOT NULL DEFAULT 10000,
    batch_interval_ms INT NOT NULL DEFAULT 0,
    status INT NOT NULL DEFAULT 1,
    total_rows BIGINT DEFAULT NULL,
    migrated_rows BIGINT DEFAULT 0,
    last_pk_value VARCHAR(256) DEFAULT NULL,
    checkpoint_time TIMESTAMP DEFAULT NULL,
    execution_generation BIGINT NOT NULL DEFAULT 0,
    last_error VARCHAR(1024) DEFAULT NULL,
    failure_code VARCHAR(64) DEFAULT NULL,
    failure_args TEXT DEFAULT NULL,
    start_time TIMESTAMP DEFAULT NULL,
    end_time TIMESTAMP DEFAULT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id)
);

-- v3.19：为已有 t_migration_task 幂等补齐时间范围列（CREATE TABLE IF NOT EXISTS 不会改旧表）
ALTER TABLE t_migration_task ADD COLUMN IF NOT EXISTS time_field VARCHAR(128) DEFAULT NULL;
ALTER TABLE t_migration_task ADD COLUMN IF NOT EXISTS time_start VARCHAR(64) DEFAULT NULL;
ALTER TABLE t_migration_task ADD COLUMN IF NOT EXISTS time_end VARCHAR(64) DEFAULT NULL;
-- v3.25：幂等补齐忽略重复主键列
ALTER TABLE t_migration_task ADD COLUMN IF NOT EXISTS ignore_dup BOOLEAN NOT NULL DEFAULT false;
-- 结构化失败信息，避免恢复与实时事件依赖本地化后的 last_error 文本
ALTER TABLE t_migration_task ADD COLUMN IF NOT EXISTS failure_code VARCHAR(64) DEFAULT NULL;
ALTER TABLE t_migration_task ADD COLUMN IF NOT EXISTS failure_args TEXT DEFAULT NULL;

-- 分片级断点表（v3.19 单大表表内分片并行读；每分片独立断点保证续传正确）
CREATE TABLE IF NOT EXISTS t_migration_shard_ckpt (
    task_id BIGINT NOT NULL,
    shard_no INT NOT NULL,
    lo_key VARCHAR(128) DEFAULT NULL,
    hi_key VARCHAR(128) DEFAULT NULL,
    last_pk_value VARCHAR(256) DEFAULT NULL,
    migrated_rows BIGINT DEFAULT 0,
    status INT DEFAULT 1,
    update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (task_id, shard_no)
);

-- 类型映射规则表
CREATE TABLE IF NOT EXISTS t_type_mapping (
    id BIGSERIAL NOT NULL,
    src_db_type VARCHAR(32) NOT NULL,
    dest_db_type VARCHAR(32) NOT NULL,
    src_type VARCHAR(64) NOT NULL,
    dest_type VARCHAR(64) NOT NULL,
    priority INT NOT NULL DEFAULT 100,
    is_system SMALLINT NOT NULL DEFAULT 0,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    CONSTRAINT uk_type_mapping_rule UNIQUE (src_db_type, dest_db_type, src_type, dest_type, is_system)
);

-- 数据校验报告表
CREATE TABLE IF NOT EXISTS t_validation_report (
    id BIGSERIAL NOT NULL,
    task_id BIGINT NOT NULL,
    check_type INT NOT NULL,
    src_count BIGINT DEFAULT NULL,
    dest_count BIGINT DEFAULT NULL,
    diff_count BIGINT DEFAULT NULL,
    diff_detail TEXT DEFAULT NULL,
    result INT NOT NULL,
    duration_ms BIGINT DEFAULT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id)
);

-- 操作日志表
CREATE TABLE IF NOT EXISTS t_operation_log (
    id BIGSERIAL NOT NULL,
    user_id BIGINT NOT NULL,
    action VARCHAR(128) NOT NULL,
    target VARCHAR(256) DEFAULT NULL,
    detail TEXT DEFAULT NULL,
    ip_address VARCHAR(64) DEFAULT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id)
);

-- 系统配置表
CREATE TABLE IF NOT EXISTS t_migration_config (
    id BIGSERIAL NOT NULL,
    config_key VARCHAR(64) NOT NULL,
    config_value VARCHAR(256) NOT NULL,
    config_label VARCHAR(128) NOT NULL,
    options VARCHAR(512) DEFAULT NULL,
    description VARCHAR(512) DEFAULT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    CONSTRAINT uk_config_key UNIQUE (config_key)
);

-- 系统用户表
CREATE TABLE IF NOT EXISTS t_sys_user (
    id BIGSERIAL NOT NULL,
    username VARCHAR(64) NOT NULL,
    password VARCHAR(128) NOT NULL,
    real_name VARCHAR(64) DEFAULT NULL,
    role VARCHAR(32) NOT NULL DEFAULT 'VIEWER',
    status SMALLINT NOT NULL DEFAULT 1,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT uk_username UNIQUE (username, deleted),
    CONSTRAINT ck_sys_user_role CHECK (role IN ('ADMIN', 'DBA', 'VIEWER'))
);

-- ============================================================
-- 字段注释（PostgreSQL 使用 COMMENT ON 语法）
-- ============================================================

COMMENT ON TABLE t_data_source IS '数据源';
COMMENT ON COLUMN t_data_source.id IS '主键';
COMMENT ON COLUMN t_data_source.name IS '数据源名称';
COMMENT ON COLUMN t_data_source.db_type IS '数据库类型';
COMMENT ON COLUMN t_data_source.host IS 'IP地址';
COMMENT ON COLUMN t_data_source.port IS '端口';
COMMENT ON COLUMN t_data_source.db_name IS '数据库名';
COMMENT ON COLUMN t_data_source.username IS '连接用户名';
COMMENT ON COLUMN t_data_source.password IS '连接密码(AES加密)';
COMMENT ON COLUMN t_data_source.charset IS '字符集';
COMMENT ON COLUMN t_data_source.create_by IS '创建人';
COMMENT ON COLUMN t_data_source.deleted IS '逻辑删除';

COMMENT ON TABLE t_migration_project IS '迁移项目';
COMMENT ON COLUMN t_migration_project.name IS '项目名称';
COMMENT ON COLUMN t_migration_project.src_source_id IS '源数据源ID';
COMMENT ON COLUMN t_migration_project.dest_source_id IS '目标数据源ID';
COMMENT ON COLUMN t_migration_project.status IS '状态';
COMMENT ON COLUMN t_migration_project.conflict_strategy IS 'DDL冲突策略(旧字段，仅建表策略=1自动建表时生效)';
COMMENT ON COLUMN t_migration_project.create_table_strategy IS '建表策略: 1=自动建表 2=覆盖建表 3=跳过建表 4=仅当不存在时建表';
COMMENT ON COLUMN t_migration_project.deleted IS '逻辑删除';

COMMENT ON TABLE t_migration_task IS '迁移任务';
COMMENT ON COLUMN t_migration_task.project_id IS '所属项目ID';
COMMENT ON COLUMN t_migration_task.src_schema IS '源schema';
COMMENT ON COLUMN t_migration_task.src_table IS '源表名';
COMMENT ON COLUMN t_migration_task.dest_schema IS '目标schema';
COMMENT ON COLUMN t_migration_task.dest_table IS '目标表名';
COMMENT ON COLUMN t_migration_task.migrate_mode IS '迁移模式: 1=仅结构 2=仅数据 3=结构+数据';
COMMENT ON COLUMN t_migration_task.where_condition IS '过滤条件';
COMMENT ON COLUMN t_migration_task.batch_size IS '批次大小';
COMMENT ON COLUMN t_migration_task.batch_interval_ms IS '批次间隔(毫秒)';
COMMENT ON COLUMN t_migration_task.status IS '任务状态';
COMMENT ON COLUMN t_migration_task.total_rows IS '总行数';
COMMENT ON COLUMN t_migration_task.migrated_rows IS '已迁移行数';
COMMENT ON COLUMN t_migration_task.last_pk_value IS '断点续传: 最后一行主键值';
COMMENT ON COLUMN t_migration_task.checkpoint_time IS '最近断点更新时间';
COMMENT ON COLUMN t_migration_task.execution_generation IS '执行代次: 每次排队认领自增';
COMMENT ON COLUMN t_migration_task.last_error IS '错误信息';
COMMENT ON COLUMN t_migration_task.failure_code IS '机器可读失败代码';
COMMENT ON COLUMN t_migration_task.failure_args IS '失败消息参数JSON';
COMMENT ON COLUMN t_migration_task.deleted IS '逻辑删除';

COMMENT ON TABLE t_type_mapping IS '类型映射规则';
COMMENT ON COLUMN t_type_mapping.src_db_type IS '源库类型';
COMMENT ON COLUMN t_type_mapping.dest_db_type IS '目标库类型';
COMMENT ON COLUMN t_type_mapping.src_type IS '源类型表达式';
COMMENT ON COLUMN t_type_mapping.dest_type IS '目标类型';
COMMENT ON COLUMN t_type_mapping.priority IS '优先级';
COMMENT ON COLUMN t_type_mapping.is_system IS '是否系统内置';

COMMENT ON TABLE t_validation_report IS '数据校验报告';
COMMENT ON COLUMN t_validation_report.task_id IS '关联任务';
COMMENT ON COLUMN t_validation_report.check_type IS '校验方式';
COMMENT ON COLUMN t_validation_report.src_count IS '源端记录数';
COMMENT ON COLUMN t_validation_report.dest_count IS '目标端记录数';
COMMENT ON COLUMN t_validation_report.diff_count IS '差异行数';
COMMENT ON COLUMN t_validation_report.diff_detail IS '差异明细JSON';
COMMENT ON COLUMN t_validation_report.result IS '校验结论: 0=未完成,1=一致,2=不一致,3=失败/取消/中断（未判定）';
COMMENT ON COLUMN t_validation_report.duration_ms IS '校验耗时(毫秒)';

COMMENT ON TABLE t_operation_log IS '操作日志';
COMMENT ON COLUMN t_operation_log.user_id IS '操作用户';
COMMENT ON COLUMN t_operation_log.action IS '操作类型';
COMMENT ON COLUMN t_operation_log.target IS '操作对象';
COMMENT ON COLUMN t_operation_log.detail IS '操作详情';
COMMENT ON COLUMN t_operation_log.ip_address IS '操作IP';

COMMENT ON TABLE t_migration_config IS '系统配置';
COMMENT ON COLUMN t_migration_config.config_key IS '配置键';
COMMENT ON COLUMN t_migration_config.config_value IS '配置值';
COMMENT ON COLUMN t_migration_config.config_label IS '配置展示名';
COMMENT ON COLUMN t_migration_config.options IS '可选值JSON';
COMMENT ON COLUMN t_migration_config.description IS '说明';

COMMENT ON TABLE t_sys_user IS '系统用户';
COMMENT ON COLUMN t_sys_user.username IS '用户名';
COMMENT ON COLUMN t_sys_user.password IS '密码(BCrypt)';
COMMENT ON COLUMN t_sys_user.real_name IS '真实姓名';
COMMENT ON COLUMN t_sys_user.role IS '角色';
COMMENT ON COLUMN t_sys_user.status IS '状态';
COMMENT ON COLUMN t_sys_user.deleted IS '逻辑删除';

-- ETL v1 control plane (management schema v2). No worker execution or credentials.
CREATE TABLE IF NOT EXISTS t_etl_flow (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    description VARCHAR(2000) NOT NULL,
    revision BIGINT NOT NULL,
    definition_json TEXT NOT NULL,
    definition_hash VARCHAR(64) NOT NULL,
    create_by BIGINT NOT NULL,
    update_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS t_etl_flow_version (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    version_no BIGINT NOT NULL,
    draft_revision BIGINT NOT NULL,
    protocol_version INT NOT NULL,
    snapshot_json TEXT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    environment_code VARCHAR(64) NULL,
    bindings_json TEXT NULL,
    bindings_hash VARCHAR(64) NULL,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_version_no UNIQUE(flow_id, version_no),
    CONSTRAINT uk_etl_version_revision UNIQUE(flow_id, draft_revision)
);

-- EXP-08C: append-only release/rollback ledger. Application code only INSERTs; existing v6
-- databases must create this table manually (schema ledger intentionally stays at 6).
CREATE TABLE IF NOT EXISTS t_etl_flow_release (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    release_no BIGINT NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    version_no BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    definition_hash VARCHAR(64) NOT NULL,
    protocol_version INT NOT NULL,
    source_kind VARCHAR(64) NOT NULL,
    source_ref VARCHAR(200) NULL,
    source_commit VARCHAR(64) NULL,
    source_export_hash VARCHAR(64) NULL,
    action VARCHAR(64) NOT NULL,
    previous_release_id VARCHAR(36) NULL,
    rollback_target_release_id VARCHAR(36) NULL,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_release_no UNIQUE(flow_id, release_no)
);

CREATE TABLE IF NOT EXISTS t_etl_run (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    version_no BIGINT NOT NULL,
    protocol_version INT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    parameters_json TEXT NULL,
    parameters_hash VARCHAR(64) NULL,
    status VARCHAR(32) NOT NULL,
    execution_generation BIGINT NOT NULL,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    start_time TIMESTAMP NULL,
    end_time TIMESTAMP NULL
);

-- v3: optional per-run observation; absence of a row means no RESULT was recorded.
CREATE TABLE IF NOT EXISTS t_etl_run_result (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    summary_json TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL
);

-- v5: versioned node observations are separate from the legacy seven-field result summary.
-- No row means unavailable, including historical runs; no counters are backfilled.
CREATE TABLE IF NOT EXISTS t_etl_run_diagnostics (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    diagnostics_json TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL
);

-- v6: independent rejection facts; plan_hash binds the complete trusted plan, including all budgets.
-- No backfill and no download authority; absent historical rows remain unavailable.
CREATE TABLE IF NOT EXISTS t_etl_run_reject (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    plan_hash VARCHAR(64) NOT NULL,
    observation_json TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS t_etl_step_run (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_kind VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    execution_generation BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_step_node UNIQUE(run_id, node_id)
);

CREATE TABLE IF NOT EXISTS t_etl_request (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    operation VARCHAR(160) NOT NULL,
    idempotency_key_hash VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_json TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_request_key UNIQUE(actor_id, operation, idempotency_key_hash)
);

CREATE TABLE IF NOT EXISTS t_etl_target_lock (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    target_key VARCHAR(64) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_target_key UNIQUE(target_key)
);

-- EXP-12A: durable fixed-version schedules. The management ledger intentionally stays at 6
-- (same decision as EXP-08C): fresh databases create these tables here; existing v6 databases
-- require the same offline DDL before deploying a scheduler-capable build.
CREATE TABLE IF NOT EXISTS t_etl_schedule (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    version_no BIGINT NOT NULL,
    parameters_json TEXT,
    parameters_hash VARCHAR(64),
    cron_expr VARCHAR(128) NOT NULL,
    timezone VARCHAR(64) NOT NULL,
    enabled SMALLINT NOT NULL DEFAULT 1,
    misfire_policy VARCHAR(16) NOT NULL,
    misfire_grace_seconds BIGINT NOT NULL,
    max_catchup_slots INT NOT NULL,
    overlap_policy VARCHAR(16) NOT NULL,
    last_planned_at_utc TIMESTAMP NULL,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS t_etl_schedule_slot (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    schedule_id VARCHAR(36) NOT NULL,
    slot_key VARCHAR(128) NOT NULL,
    planned_at_utc TIMESTAMP NOT NULL,
    local_planned_at VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    run_id VARCHAR(36),
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP NULL,
    last_error VARCHAR(80),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_schedule_slot UNIQUE(schedule_id, slot_key)
);

-- EXP-12B: schedule dependency topology only. One row means the downstream occurrence at
-- planned_at_utc + window_offset_seconds requires the upstream schedule's occurrence at that
-- same instant to have succeeded. The management ledger intentionally stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_schedule_dependency (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    upstream_schedule_id VARCHAR(36) NOT NULL,
    downstream_schedule_id VARCHAR(36) NOT NULL,
    window_offset_seconds BIGINT NOT NULL DEFAULT 0,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_schedule_dependency UNIQUE(upstream_schedule_id, downstream_schedule_id)
);

-- EXP-12B: rerun identity only. t_etl_run keeps its own shape; this table binds a new run to the
-- original run's frozen version, snapshot hash and parameter hash. rerun_of_run_id is deliberately
-- not unique: one original run may be rerun more than once.
CREATE TABLE IF NOT EXISTS t_etl_run_rerun (
    run_id VARCHAR(36) NOT NULL PRIMARY KEY,
    rerun_of_run_id VARCHAR(36) NOT NULL,
    original_version_id VARCHAR(36) NOT NULL,
    original_snapshot_hash VARCHAR(64) NOT NULL,
    original_parameters_hash VARCHAR(64) NULL,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL
);

-- EXP-16C: durable supersede intent for an unresolved target reservation.
CREATE TABLE IF NOT EXISTS t_etl_run_link (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    superseded_run_id VARCHAR(36) NOT NULL,
    superseded_generation BIGINT NOT NULL,
    superseded_snapshot_hash VARCHAR(64) NOT NULL,
    new_run_id VARCHAR(36) NULL,
    relation VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    create_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_run_link UNIQUE(superseded_run_id, superseded_generation)
);

-- Actual execution facts only. Legacy tasks intentionally have no fabricated phase rows.
CREATE TABLE IF NOT EXISTS t_migration_task_phase (
    task_id BIGINT NOT NULL,
    execution_generation BIGINT NOT NULL,
    phase_code VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    failure_code VARCHAR(80),
    related_report_id BIGINT,
    update_time TIMESTAMP NOT NULL,
    PRIMARY KEY (task_id, execution_generation, phase_code)
);
CREATE TABLE IF NOT EXISTS t_migration_creation (
    user_id BIGINT NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    project_id BIGINT,
    create_time TIMESTAMP NOT NULL,
    PRIMARY KEY (user_id, idempotency_key)
);
CREATE TABLE IF NOT EXISTS t_validation_repair (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    report_id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    execution_generation BIGINT NOT NULL,
    create_by BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    target_state VARCHAR(32) NOT NULL,
    manifest TEXT NOT NULL,
    result_json TEXT,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL
);

-- EXP-14A: one frozen schema row per schema-bearing node of a published version.
CREATE TABLE IF NOT EXISTS t_etl_schema_snapshot (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_role VARCHAR(16) NOT NULL,
    schema_hash VARCHAR(64) NOT NULL,
    fields_json TEXT NOT NULL,
    field_count INT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_schema_snapshot UNIQUE(version_id, node_id, node_role)
);

-- EXP-14A: schema-policy-v1 verdict and change list per compared node of one candidate version.
CREATE TABLE IF NOT EXISTS t_etl_schema_diff (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    base_version_id VARCHAR(36) NULL,
    candidate_version_id VARCHAR(36) NOT NULL,
    candidate_revision BIGINT NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_role VARCHAR(16) NOT NULL,
    base_schema_hash VARCHAR(64) NULL,
    candidate_schema_hash VARCHAR(64) NOT NULL,
    policy_version VARCHAR(32) NOT NULL,
    verdict VARCHAR(24) NOT NULL,
    changes_json TEXT NOT NULL,
    change_count INT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_schema_diff UNIQUE(candidate_version_id, node_id, node_role)
);

-- EXP-14B: one static field dependency of a published version, derived from its frozen plan.
-- Version-scoped: run_id stays NULL because the edge set is plan metadata, not execution fact.
-- An unresolvable plan stores one NONE marker row instead of an empty set. Existing v6 databases
-- must create this table manually (the schema ledger intentionally stays at 6).
CREATE TABLE IF NOT EXISTS t_etl_lineage_edge (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    version_id VARCHAR(36) NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    run_id VARCHAR(36) NULL,
    execution_generation BIGINT NULL,
    from_node VARCHAR(128) NOT NULL,
    from_field VARCHAR(128) NOT NULL,
    to_node VARCHAR(128) NOT NULL,
    to_field VARCHAR(128) NOT NULL,
    edge_kind VARCHAR(16) NOT NULL,
    collection_state VARCHAR(24) NOT NULL,
    policy_version VARCHAR(32) NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_lineage_edge UNIQUE(version_id, from_node, from_field, to_node, to_field, edge_kind)
);

-- EXP-11D: one row per committed (or definitely uncommitted) sink of a multi-sink run.
CREATE TABLE IF NOT EXISTS t_etl_run_sink_result (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL, node_id VARCHAR(128) NOT NULL,
    execution_generation BIGINT NOT NULL, snapshot_hash VARCHAR(64) NOT NULL,
    target_key VARCHAR(64) NOT NULL, commit_order INT NOT NULL,
    status VARCHAR(32) NOT NULL, code VARCHAR(64) NOT NULL, target_state VARCHAR(32) NOT NULL,
    read_rows BIGINT NULL, batched_rows BIGINT NULL, value_bytes BIGINT NULL, elapsed_millis BIGINT NULL,
    sink_json TEXT NULL, create_time TIMESTAMP NOT NULL, update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_run_sink UNIQUE(run_id, node_id)
);

-- EXP-12C: terminal-notification outbox. Written in the same transaction as the terminal run fact;
-- delivery is at-least-once and deduplicated by dedupe_key. The management ledger stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_notify_outbox (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    dedupe_key VARCHAR(160) NOT NULL,
    payload_json TEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP NULL,
    last_error VARCHAR(80) NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_notify_outbox UNIQUE(dedupe_key)
);

-- EXP-13A: append-only JDBC watermark ledger. One row per (flow, version, source node); the cursor
-- only moves forward after a committed run. The management ledger stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_watermark (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    source_node_id VARCHAR(128) NOT NULL,
    state_version INT NOT NULL,
    cursor_json TEXT NOT NULL,
    cursor_hash VARCHAR(64) NOT NULL,
    committed_generation BIGINT NOT NULL,
    committed_run_id VARCHAR(36) NOT NULL,
    committed_at TIMESTAMP NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_watermark UNIQUE(flow_id, version_id, source_node_id)
);

CREATE TABLE IF NOT EXISTS t_etl_run_evidence (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    target_key VARCHAR(64) NOT NULL,
    phase VARCHAR(16) NOT NULL,
    adapter VARCHAR(32) NOT NULL,
    verdict_class VARCHAR(24) NOT NULL,
    observation_json TEXT NOT NULL,
    observation_hash VARCHAR(64) NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_run_evidence UNIQUE(run_id, execution_generation, phase)
);

-- EXP-16B: durable write permit and immutable UNKNOWN reconciliation audit. Management ledger stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_run_permit (
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    permit_delivered BOOLEAN NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    PRIMARY KEY (run_id, execution_generation)
);

CREATE TABLE IF NOT EXISTS t_etl_run_reconcile (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    evidence_id VARCHAR(64) NOT NULL,
    decision VARCHAR(32) NOT NULL,
    from_status VARCHAR(32) NOT NULL,
    to_status VARCHAR(32) NOT NULL,
    actor_id BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_etl_run_reconcile UNIQUE(run_id, execution_generation)
);

-- ============================================================
-- EXP-15A: 项目成员归属表（v7）
-- ============================================================
CREATE TABLE IF NOT EXISTS t_project_member (
    id BIGINT GENERATED BY DEFAULT AS IDENTITY NOT NULL,
    project_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    revision BIGINT NOT NULL,
    create_by BIGINT NOT NULL,
    update_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    deleted SMALLINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_project_member PRIMARY KEY (id),
    CONSTRAINT uk_project_member_pair UNIQUE (project_id, user_id),
    CONSTRAINT ck_project_member_role CHECK (role IN ('OWNER', 'EDITOR', 'VIEWER')),
    CONSTRAINT ck_project_member_deleted CHECK (deleted IN (0, 1)),
    CONSTRAINT ck_project_member_revision CHECK (revision >= 1)
);
CREATE INDEX IF NOT EXISTS idx_project_member_active ON t_project_member(project_id, deleted);

-- v7: idempotency ledger for member writes (one row per project/actor/key, replay returns the recorded result)
CREATE TABLE IF NOT EXISTS t_project_member_request (
    id BIGINT GENERATED BY DEFAULT AS IDENTITY NOT NULL,
    project_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    member_id BIGINT DEFAULT NULL,
    result_revision BIGINT DEFAULT NULL,
    result_json TEXT DEFAULT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_project_member_request PRIMARY KEY (id),
    CONSTRAINT uk_project_member_request UNIQUE (project_id, actor_id, idempotency_key)
);
