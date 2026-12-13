-- ============================================================
-- SQL 管理系统 - MySQL 8.3 管理库建表脚本
-- 由 app.management-database.platform=MYSQL 选择；不创建或切换数据库。
-- 字符集：utf8mb4
-- ============================================================

-- ============================================================
-- 数据源表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_data_source` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name` VARCHAR(128) NOT NULL COMMENT '数据源名称',
    `db_type` VARCHAR(32) NOT NULL COMMENT '数据库类型: MYSQL/ORACLE/POSTGRESQL/HIGHGO/DAMENG/SQLSERVER',
    `host` VARCHAR(128) NOT NULL COMMENT 'IP地址',
    `port` INT NOT NULL COMMENT '端口',
    `db_name` VARCHAR(128) NOT NULL COMMENT '数据库名/SID',
    `username` VARCHAR(64) NOT NULL COMMENT '连接用户名',
    `password` VARCHAR(256) NOT NULL COMMENT '连接密码(AES加密存储)',
    `charset` VARCHAR(32) NOT NULL DEFAULT 'utf8mb4' COMMENT '字符集',
    `create_by` BIGINT NOT NULL COMMENT '创建人',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除: 0=未删除, 1=已删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_ds_name` (`name`, `deleted`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据源表';

-- ============================================================
-- 迁移项目表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_migration_project` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name` VARCHAR(128) NOT NULL COMMENT '项目名称',
    `src_source_id` BIGINT NOT NULL COMMENT '源数据源ID',
    `dest_source_id` BIGINT NOT NULL COMMENT '目标数据源ID',
    `src_schema` VARCHAR(512) DEFAULT NULL COMMENT '源 Schema，多个以逗号分隔',
    `dest_schema` VARCHAR(512) DEFAULT NULL COMMENT '目标 Schema，多个以逗号分隔',
    `status` INT NOT NULL DEFAULT 1 COMMENT '状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消',
    `conflict_strategy` INT NOT NULL DEFAULT 1 COMMENT 'DDL冲突策略: 1=跳过,2=覆盖,3=报错',
    `create_table_strategy` INT DEFAULT 1 COMMENT '建表策略: 1=自动,2=覆盖,3=跳过,4=仅不存在时创建',
    `description` VARCHAR(512) DEFAULT NULL COMMENT '备注',
    `create_by` BIGINT NOT NULL COMMENT '创建人',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    PRIMARY KEY (`id`),
    KEY `idx_src_source` (`src_source_id`),
    KEY `idx_dest_source` (`dest_source_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='迁移项目表';

-- ============================================================
-- 迁移任务表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_migration_task` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `project_id` BIGINT NOT NULL COMMENT '所属项目ID',
    `src_schema` VARCHAR(128) NOT NULL COMMENT '源schema',
    `src_table` VARCHAR(128) NOT NULL COMMENT '源表名',
    `dest_schema` VARCHAR(128) NOT NULL COMMENT '目标schema',
    `dest_table` VARCHAR(128) NOT NULL COMMENT '目标表名',
    `migrate_mode` INT NOT NULL DEFAULT 3 COMMENT '迁移模式: 1=仅结构,2=仅数据,3=结构+数据',
    `where_condition` VARCHAR(1024) DEFAULT NULL COMMENT '数据过滤SQL',
    `time_field` VARCHAR(128) DEFAULT NULL COMMENT '源表时间列名',
    `time_start` VARCHAR(64) DEFAULT NULL COMMENT '时间范围起始（含）',
    `time_end` VARCHAR(64) DEFAULT NULL COMMENT '时间范围结束（含）',
    `ignore_dup` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '写入目标时忽略重复主键',
    `batch_size` INT NOT NULL DEFAULT 10000 COMMENT '每批拉取行数',
    `batch_interval_ms` INT NOT NULL DEFAULT 0 COMMENT '批次间隔（毫秒）',
    `status` INT NOT NULL DEFAULT 1 COMMENT '任务状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消,7=排队中,8=取消中',
    `total_rows` BIGINT DEFAULT NULL COMMENT '源表总行数',
    `migrated_rows` BIGINT DEFAULT 0 COMMENT '已迁移行数(断点位点)',
    `last_pk_value` VARCHAR(256) DEFAULT NULL COMMENT '断点续传的最后主键值',
    `checkpoint_time` TIMESTAMP DEFAULT NULL COMMENT '最近断点更新时间',
    `execution_generation` BIGINT NOT NULL DEFAULT 0 COMMENT '执行代次: 每次排队认领自增',
    `last_error` VARCHAR(1024) DEFAULT NULL COMMENT '最近错误信息',
    `failure_code` VARCHAR(64) DEFAULT NULL COMMENT '机器可读失败代码',
    `failure_args` TEXT DEFAULT NULL COMMENT '失败消息参数JSON',
    `start_time` DATETIME DEFAULT NULL COMMENT '开始时间',
    `end_time` DATETIME DEFAULT NULL COMMENT '结束时间',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    PRIMARY KEY (`id`),
    KEY `idx_project` (`project_id`),
    KEY `idx_status` (`status`),
    KEY `idx_project_status` (`project_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='迁移任务表';

-- ============================================================
-- 分片级断点表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_migration_shard_ckpt` (
    `task_id` BIGINT NOT NULL COMMENT '迁移任务ID',
    `shard_no` INT NOT NULL COMMENT '分片序号',
    `lo_key` VARCHAR(128) DEFAULT NULL COMMENT '分片下界',
    `hi_key` VARCHAR(128) DEFAULT NULL COMMENT '分片上界',
    `last_pk_value` VARCHAR(256) DEFAULT NULL COMMENT '分片断点',
    `migrated_rows` BIGINT DEFAULT 0 COMMENT '已迁移行数',
    `status` INT DEFAULT 1 COMMENT '分片状态',
    `update_time` TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`task_id`, `shard_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='迁移分片断点表';

-- ============================================================
-- 类型映射规则表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_type_mapping` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `src_db_type` VARCHAR(32) NOT NULL COMMENT '源库类型',
    `dest_db_type` VARCHAR(32) NOT NULL COMMENT '目标库类型',
    `src_type` VARCHAR(64) NOT NULL COMMENT '源类型表达式',
    `dest_type` VARCHAR(64) NOT NULL COMMENT '目标类型',
    `priority` INT NOT NULL DEFAULT 100 COMMENT '匹配优先级: 100=兜底,200=精确,300=语义',
    `is_system` TINYINT NOT NULL DEFAULT 0 COMMENT '是否系统内置: 1=内置不可删,0=用户自定义',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_src_dest` (`src_db_type`, `dest_db_type`),
    UNIQUE KEY `uk_type_mapping_rule` (`src_db_type`, `dest_db_type`, `src_type`, `dest_type`, `is_system`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='类型映射规则表';

-- ============================================================
-- 数据校验报告表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_validation_report` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `task_id` BIGINT NOT NULL COMMENT '关联任务',
    `check_type` INT NOT NULL COMMENT '校验方式: 1=行数比对,2=主键哈希,3=抽样字段',
    `src_count` BIGINT DEFAULT NULL COMMENT '源端记录数',
    `dest_count` BIGINT DEFAULT NULL COMMENT '目标端记录数',
    `diff_count` BIGINT DEFAULT NULL COMMENT '差异行数',
    `diff_detail` TEXT DEFAULT NULL COMMENT '差异明细JSON',
    `result` INT NOT NULL COMMENT '校验结论: 0=未完成,1=一致,2=不一致,3=失败/取消/中断（未判定）',
    `duration_ms` BIGINT DEFAULT NULL COMMENT '校验耗时（毫秒）',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '校验时间',
    PRIMARY KEY (`id`),
    KEY `idx_task` (`task_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据校验报告表';

-- ============================================================
-- 操作日志表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_operation_log` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id` BIGINT NOT NULL COMMENT '操作用户',
    `action` VARCHAR(128) NOT NULL COMMENT '操作类型',
    `target` VARCHAR(256) DEFAULT NULL COMMENT '操作对象',
    `detail` TEXT DEFAULT NULL COMMENT '操作详情',
    `ip_address` VARCHAR(64) DEFAULT NULL COMMENT '操作IP',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '操作时间',
    PRIMARY KEY (`id`),
    KEY `idx_user` (`user_id`),
    KEY `idx_create_time` (`create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='操作日志表';

-- ============================================================
-- 系统配置表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_migration_config` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `config_key` VARCHAR(64) NOT NULL COMMENT '配置键',
    `config_value` VARCHAR(256) NOT NULL COMMENT '配置值',
    `config_label` VARCHAR(128) NOT NULL COMMENT '配置展示名',
    `options` VARCHAR(512) DEFAULT NULL COMMENT '可选值JSON',
    `description` VARCHAR(512) DEFAULT NULL COMMENT '说明',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_config_key` (`config_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='系统配置表';

-- ============================================================
-- 用户表
-- ============================================================
CREATE TABLE IF NOT EXISTS `t_sys_user` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    `username` VARCHAR(64) NOT NULL COMMENT '用户名',
    `password` VARCHAR(128) NOT NULL COMMENT '密码(BCrypt加密)',
    `real_name` VARCHAR(64) DEFAULT NULL COMMENT '真实姓名',
    `role` VARCHAR(32) NOT NULL DEFAULT 'VIEWER' COMMENT '角色: ADMIN/DBA/VIEWER',
    `status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态: 1=启用,0=禁用',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_username` (`username`, `deleted`),
    CONSTRAINT `ck_sys_user_role` CHECK (`role` IN ('ADMIN', 'DBA', 'VIEWER'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='系统用户表';

-- ETL v1 control plane (management schema v2). No worker execution or credentials.
CREATE TABLE IF NOT EXISTS t_etl_flow (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    description VARCHAR(2000) NOT NULL,
    revision BIGINT NOT NULL,
    definition_json LONGTEXT NOT NULL,
    definition_hash VARCHAR(64) NOT NULL,
    create_by BIGINT NOT NULL,
    update_by BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_flow_version (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    version_no BIGINT NOT NULL,
    draft_revision BIGINT NOT NULL,
    protocol_version INT NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    environment_code VARCHAR(64) NULL,
    bindings_json LONGTEXT NULL,
    bindings_hash VARCHAR(64) NULL,
    create_by BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_version_no UNIQUE(flow_id, version_no),
    CONSTRAINT uk_etl_version_revision UNIQUE(flow_id, draft_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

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
    create_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_release_no UNIQUE(flow_id, release_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_run (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    version_no BIGINT NOT NULL,
    protocol_version INT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    parameters_json LONGTEXT NULL,
    parameters_hash VARCHAR(64) NULL,
    status VARCHAR(32) NOT NULL,
    execution_generation BIGINT NOT NULL,
    create_by BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    start_time DATETIME NULL,
    end_time DATETIME NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- v3: optional per-run observation; absence of a row means no RESULT was recorded.
CREATE TABLE IF NOT EXISTS t_etl_run_result (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    summary_json LONGTEXT NOT NULL,
    create_time DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- v5: versioned node observations are separate from the legacy seven-field result summary.
-- No row means unavailable, including historical runs; no counters are backfilled.
CREATE TABLE IF NOT EXISTS t_etl_run_diagnostics (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    diagnostics_json LONGTEXT NOT NULL,
    create_time DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- v6: independent rejection facts; plan_hash binds the complete trusted plan, including all budgets.
-- No backfill and no download authority; absent historical rows remain unavailable.
CREATE TABLE IF NOT EXISTS t_etl_run_reject (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    plan_hash VARCHAR(64) NOT NULL,
    observation_json LONGTEXT NOT NULL,
    create_time DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_step_run (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_kind VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    execution_generation BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_step_node UNIQUE(run_id, node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_request (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    operation VARCHAR(160) NOT NULL,
    idempotency_key_hash VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_json LONGTEXT NOT NULL,
    create_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_request_key UNIQUE(actor_id, operation, idempotency_key_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_target_lock (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    target_key VARCHAR(64) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_target_key UNIQUE(target_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- EXP-12A: durable fixed-version schedules. The management ledger intentionally stays at 6
-- (same decision as EXP-08C): fresh databases create these tables here; existing v6 databases
-- require the same offline DDL before deploying a scheduler-capable build.
CREATE TABLE IF NOT EXISTS t_etl_schedule (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    version_no BIGINT NOT NULL,
    parameters_json LONGTEXT,
    parameters_hash VARCHAR(64),
    cron_expr VARCHAR(128) NOT NULL,
    timezone VARCHAR(64) NOT NULL,
    enabled TINYINT NOT NULL DEFAULT 1,
    misfire_policy VARCHAR(16) NOT NULL,
    misfire_grace_seconds BIGINT NOT NULL,
    max_catchup_slots INT NOT NULL,
    overlap_policy VARCHAR(16) NOT NULL,
    last_planned_at_utc DATETIME NULL,
    create_by BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_schedule_slot (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    schedule_id VARCHAR(36) NOT NULL,
    slot_key VARCHAR(128) NOT NULL,
    planned_at_utc DATETIME NOT NULL,
    local_planned_at VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    run_id VARCHAR(36),
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME NULL,
    last_error VARCHAR(80),
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_schedule_slot UNIQUE(schedule_id, slot_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- EXP-12B: schedule dependency topology only. One row means the downstream occurrence at
-- planned_at_utc + window_offset_seconds requires the upstream schedule's occurrence at that
-- same instant to have succeeded. The management ledger intentionally stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_schedule_dependency (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    upstream_schedule_id VARCHAR(36) NOT NULL,
    downstream_schedule_id VARCHAR(36) NOT NULL,
    window_offset_seconds BIGINT NOT NULL DEFAULT 0,
    create_by BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_schedule_dependency UNIQUE(upstream_schedule_id, downstream_schedule_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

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
    create_time DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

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
    create_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_run_link UNIQUE(superseded_run_id, superseded_generation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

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
    manifest LONGTEXT NOT NULL,
    result_json LONGTEXT,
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
    fields_json LONGTEXT NOT NULL,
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
    changes_json LONGTEXT NOT NULL,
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
    sink_json LONGTEXT NULL, create_time DATETIME NOT NULL, update_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_run_sink UNIQUE(run_id, node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- EXP-12C: terminal-notification outbox. Written in the same transaction as the terminal run fact;
-- delivery is at-least-once and deduplicated by dedupe_key. The management ledger stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_notify_outbox (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    dedupe_key VARCHAR(160) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME NULL,
    last_error VARCHAR(80) NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_notify_outbox UNIQUE(dedupe_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- EXP-13A: append-only JDBC watermark ledger. One row per (flow, version, source node); the cursor
-- only moves forward after a committed run. The management ledger stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_watermark (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    source_node_id VARCHAR(128) NOT NULL,
    state_version INT NOT NULL,
    cursor_json LONGTEXT NOT NULL,
    cursor_hash VARCHAR(64) NOT NULL,
    committed_generation BIGINT NOT NULL,
    committed_run_id VARCHAR(36) NOT NULL,
    committed_at DATETIME NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_watermark UNIQUE(flow_id, version_id, source_node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_run_evidence (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    target_key VARCHAR(64) NOT NULL,
    phase VARCHAR(16) NOT NULL,
    adapter VARCHAR(32) NOT NULL,
    verdict_class VARCHAR(24) NOT NULL,
    observation_json LONGTEXT NOT NULL,
    observation_hash VARCHAR(64) NOT NULL,
    create_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_run_evidence UNIQUE(run_id, execution_generation, phase)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- EXP-16B: durable write permit and immutable UNKNOWN reconciliation audit. Management ledger stays at 6.
CREATE TABLE IF NOT EXISTS t_etl_run_permit (
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    permit_delivered BOOLEAN NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    PRIMARY KEY (run_id, execution_generation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS t_etl_run_reconcile (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    execution_generation BIGINT NOT NULL,
    evidence_id VARCHAR(64) NOT NULL,
    decision VARCHAR(32) NOT NULL,
    from_status VARCHAR(32) NOT NULL,
    to_status VARCHAR(32) NOT NULL,
    actor_id BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    CONSTRAINT uk_etl_run_reconcile UNIQUE(run_id, execution_generation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- ============================================================
-- EXP-15A: 项目成员归属表（v7）
-- MySQL 5.7 不执行 CHECK 约束；应用启动门禁每次按字节精确扫描 role/deleted/revision 值域。
-- ============================================================
CREATE TABLE IF NOT EXISTS t_project_member (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    revision BIGINT NOT NULL,
    create_by BIGINT NOT NULL,
    update_by BIGINT NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    deleted TINYINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_member_pair (project_id, user_id),
    KEY idx_project_member_active (project_id, deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- v7: idempotency ledger for member writes (one row per project/actor/key, replay returns the recorded result)
CREATE TABLE IF NOT EXISTS t_project_member_request (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    member_id BIGINT DEFAULT NULL,
    result_revision BIGINT DEFAULT NULL,
    result_json TEXT DEFAULT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_member_request (project_id, actor_id, idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
