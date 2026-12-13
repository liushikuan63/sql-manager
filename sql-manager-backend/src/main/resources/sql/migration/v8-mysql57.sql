-- EXP-15B v8 additive migration, MySQL 5.7 dialect
-- Additive only: no DROP, no column type narrowing, no rewrite of legacy columns.
-- Requires: v7 baseline already installed (schema-mysql.sql, 38 tables).
-- Note: append-only triggers must test USER(), not CURRENT_USER(): inside a trigger
--       CURRENT_USER() returns the DEFINER (root), verified on MySQL 5.7.44.
-- Note: explicit_defaults_for_timestamp=ON is required by the v7 baseline itself
--       (`checkpoint_time TIMESTAMP DEFAULT NULL`); verified on 5.7.44.

-- ---------------------------------------------------------------
-- 1. S1 compatibility pointer (nullable additive column)
-- ---------------------------------------------------------------
-- MySQL 5.7 has no ADD COLUMN IF NOT EXISTS. A plain ALTER fails with ERROR 1060 on rerun,
-- which would break the required idempotent-restart property of the migration. Guard it.
SET @pointer_exists := (
    SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema = DATABASE()
       AND table_name = 't_data_source'
       AND column_name = 'current_credential_version_no');
SET @ddl := IF(@pointer_exists = 0,
    'ALTER TABLE `t_data_source` ADD COLUMN `current_credential_version_no` BIGINT NULL COMMENT ''当前凭据版本号(S1兼容指针, NULL=未迁移)''',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------
-- 2. S1 compatibility immutable credential versions (§9.1 exact gate)
--    cipher_text must satisfy: CLOB/LONGVARCHAR/LONGNVARCHAR or VARCHAR/NVARCHAR >= 4096
--    MySQL TEXT maps to JDBC LONGVARCHAR.
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_data_source_credential_version` (
    `datasource_id`     BIGINT       NOT NULL COMMENT '数据源ID',
    `version_no`        BIGINT       NOT NULL COMMENT '不可变版本号',
    `key_id`            VARCHAR(32)  NOT NULL COMMENT '密钥标识',
    `cipher_text`       TEXT         NOT NULL COMMENT '密文(v1/v2信封)',
    `credential_digest` VARCHAR(64)  NOT NULL COMMENT '独立审计HMAC摘要',
    `digest_algorithm`  VARCHAR(32)  NOT NULL COMMENT '摘要算法',
    `created_by`        BIGINT       NOT NULL COMMENT '创建人',
    `created_at`        TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`datasource_id`,`version_no`),
    UNIQUE KEY `uk_ds_cred_ver` (`datasource_id`,`version_no`),
    CONSTRAINT `fk_ds_cred_ver_source` FOREIGN KEY (`datasource_id`)
        REFERENCES `t_data_source` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据源凭据不可变版本(S1兼容)';

-- ---------------------------------------------------------------
-- 3. Flow -> project ownership (single ownership truth)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_etl_flow_project` (
    `flow_id`    VARCHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '流程ID',
    `project_id` BIGINT       NOT NULL COMMENT '项目ID',
    `revision`   BIGINT       NOT NULL COMMENT 'CAS修订号',
    `created_by` BIGINT       NOT NULL COMMENT '创建人',
    `created_at` TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`flow_id`),
    KEY `idx_flow_project_project` (`project_id`),
    CONSTRAINT `fk_flow_project_flow` FOREIGN KEY (`flow_id`)
        REFERENCES `t_etl_flow` (`id`),
    CONSTRAINT `fk_flow_project_project` FOREIGN KEY (`project_id`)
        REFERENCES `t_migration_project` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='流程-项目归属(唯一真值)';

-- ---------------------------------------------------------------
-- 4. Secrets: mutable head + immutable versions + idempotency
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_secret` (
    `id`               CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '密钥UUID',
    `scope_type`       VARCHAR(16)  NOT NULL COMMENT 'GLOBAL/PROJECT',
    `scope_id`         BIGINT       NOT NULL COMMENT 'GLOBAL=0',
    `name`             VARCHAR(128) NOT NULL COMMENT 'NFC名称',
    `lifecycle_state`  VARCHAR(16)  NOT NULL COMMENT 'ACTIVE/DISABLED/DELETED',
    `active_version_no` BIGINT      NULL     COMMENT '当前版本指针',
    `revision`         BIGINT       NOT NULL COMMENT 'CAS修订号',
    `deleted`          TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `created_by`       BIGINT       NOT NULL COMMENT '创建人',
    `created_at`       TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    `updated_by`       BIGINT       NOT NULL COMMENT '更新人',
    `updated_at`       TIMESTAMP(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_secret_scope_name` (`scope_type`,`scope_id`,`name`),
    KEY `idx_secret_active` (`id`,`active_version_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='密钥可变头(作用域唯一名)';

CREATE TABLE IF NOT EXISTS `t_secret_version` (
    `secret_id`   CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '密钥UUID',
    `version_no`  BIGINT       NOT NULL COMMENT '不可变版本号',
    `key_id`      VARCHAR(32)  NOT NULL COMMENT '密钥标识',
    `cipher_text` TEXT         NOT NULL COMMENT '密文(v2信封)',
    `credential_digest` VARCHAR(64) NOT NULL COMMENT '独立审计HMAC摘要',
    `digest_algorithm`  VARCHAR(32) NOT NULL COMMENT '摘要算法',
    `created_by`  BIGINT       NOT NULL COMMENT '创建人',
    `created_at`  TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`secret_id`,`version_no`),
    UNIQUE KEY `uk_secret_ver` (`secret_id`,`version_no`),
    CONSTRAINT `fk_secret_ver_secret` FOREIGN KEY (`secret_id`)
        REFERENCES `t_secret` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='密钥不可变版本(仅追加)';

CREATE TABLE IF NOT EXISTS `t_secret_request` (
    `id`                VARCHAR(64) NOT NULL COMMENT '请求ID',
    `actor_id`          BIGINT      NOT NULL COMMENT '操作者',
    `operation`         VARCHAR(64) NOT NULL COMMENT '操作命名空间',
    `idempotency_hash`  VARCHAR(64) NOT NULL COMMENT '幂等键哈希',
    `request_hash`      VARCHAR(64) NOT NULL COMMENT '请求体哈希',
    `response_json`     TEXT        NULL     COMMENT '脱敏响应(有界)',
    `created_at`        TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_secret_req` (`actor_id`,`operation`,`idempotency_hash`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='密钥写操作幂等台账(仅插入)';

-- ---------------------------------------------------------------
-- 5. Run -> exact credential version binding (append-only)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_etl_run_secret_binding` (
    `run_id`        VARCHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '运行ID',
    `ref_kind`      VARCHAR(16) NOT NULL COMMENT 'SECRET/DATASOURCE',
    `resource_id`   VARCHAR(64) COLLATE utf8mb4_bin NOT NULL COMMENT '密钥UUID或数据源ID',
    `version_no`    BIGINT      NOT NULL COMMENT '精确版本号',
    `key_id`        VARCHAR(32) NOT NULL COMMENT '密钥标识',
    `credential_digest` VARCHAR(64) NOT NULL COMMENT '独立审计HMAC摘要',
    `digest_algorithm`  VARCHAR(32) NOT NULL COMMENT '摘要算法',
    `created_at`    TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`run_id`,`ref_kind`,`resource_id`),
    UNIQUE KEY `uk_run_binding` (`run_id`,`ref_kind`,`resource_id`),
    KEY `idx_binding_resource` (`ref_kind`,`resource_id`,`version_no`),
    CONSTRAINT `fk_run_binding_run` FOREIGN KEY (`run_id`)
        REFERENCES `t_etl_run` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='运行凭据版本绑定(仅追加)';

-- ---------------------------------------------------------------
-- 6. Audit hash chain: append-only events + singleton CAS head
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_operation_event` (
    `event_id`          VARCHAR(64)  NOT NULL COMMENT '事件ID',
    `sequence_no`       BIGINT       NOT NULL COMMENT '连续序号',
    `actor_id`          BIGINT       NULL     COMMENT '操作者(NULL=匿名外部链)',
    `action`            VARCHAR(64)  NOT NULL COMMENT '动作',
    `target_type`       VARCHAR(32)  NOT NULL COMMENT '目标类型',
    `target_id`         VARCHAR(64)  NOT NULL COMMENT '目标ID',
    `detail_json`       MEDIUMTEXT   NOT NULL COMMENT '规范化JSON(脱敏白名单)',
    `occurred_at`       TIMESTAMP(6) NOT NULL COMMENT '事件时间(UTC微秒)',
    `prev_hash`         CHAR(64)     NOT NULL COMMENT '前一事件哈希',
    `event_hash`        CHAR(64)     NOT NULL COMMENT '本事件哈希',
    `algorithm_version` INT          NOT NULL COMMENT '哈希算法版本',
    PRIMARY KEY (`event_id`),
    UNIQUE KEY `uk_event_sequence` (`sequence_no`),
    UNIQUE KEY `uk_event_hash` (`event_hash`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='操作审计哈希链事件(仅追加)';

CREATE TABLE IF NOT EXISTS `t_operation_event_head` (
    `id`          TINYINT      NOT NULL COMMENT '单例=1',
    `last_sequence` BIGINT     NOT NULL COMMENT '最后序号',
    `last_hash`   CHAR(64)     NOT NULL COMMENT '最后哈希',
    `revision`    BIGINT       NOT NULL COMMENT 'CAS修订号',
    `updated_at`  TIMESTAMP(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='操作审计链头(单例CAS)';

-- ---------------------------------------------------------------
-- 7. Migration state (singleton, activation time never reset)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_security_migration_state` (
    `id`             TINYINT      NOT NULL COMMENT '单例=1',
    `status`         VARCHAR(32)  NOT NULL COMMENT 'MIGRATING/VERIFIED/CORRUPT/DEGRADED',
    `activated_at`   TIMESTAMP(6) NOT NULL COMMENT 'v8激活时间(一次性)',
    `plaintext_deadline` TIMESTAMP(6) NOT NULL COMMENT 'activated_at+90d',
    `cursor_kind`    VARCHAR(32)  NULL     COMMENT '当前游标类型',
    `cursor_value`   VARCHAR(128) NULL     COMMENT '当前游标值',
    `verified_head_sequence` BIGINT NULL  COMMENT '已校验链头序号',
    `verified_head_hash`     CHAR(64) NULL COMMENT '已校验链头哈希',
    `attempt_count`  INT          NOT NULL DEFAULT 0 COMMENT '尝试次数',
    `revision`       BIGINT       NOT NULL COMMENT 'CAS修订号',
    `updated_at`     TIMESTAMP(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='v8迁移状态(单例)';

-- ---------------------------------------------------------------
-- 8. Legacy snapshot -> source trust map (insert-only)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `legacy_snapshot_hash_map` (
    `datasource_id`             BIGINT       NOT NULL COMMENT '数据源ID',
    `legacy_configuration_hash` CHAR(64)     NOT NULL COMMENT '旧快照配置哈希(原公式不变)',
    `stable_identity_hash`      CHAR(64)     NOT NULL COMMENT '稳定身份哈希(排除密文/更新时间)',
    `captured_source_hash`      CHAR(64)     NOT NULL COMMENT '捕获时源行哈希',
    `captured_at`               TIMESTAMP(6) NOT NULL COMMENT '捕获时间',
    PRIMARY KEY (`datasource_id`,`legacy_configuration_hash`),
    KEY `idx_snapshot_map_source` (`datasource_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='旧快照信任映射(仅插入)';

-- ---------------------------------------------------------------
-- 9. Append-only enforcement (defense in depth; migration account exempt)
-- ---------------------------------------------------------------
DROP TRIGGER IF EXISTS `trg_ds_cred_ver_no_update`;
DROP TRIGGER IF EXISTS `trg_ds_cred_ver_no_delete`;
DROP TRIGGER IF EXISTS `trg_secret_ver_no_update`;
DROP TRIGGER IF EXISTS `trg_secret_ver_no_delete`;
DROP TRIGGER IF EXISTS `trg_run_binding_no_update`;
DROP TRIGGER IF EXISTS `trg_run_binding_no_delete`;
DROP TRIGGER IF EXISTS `trg_op_event_no_update`;
DROP TRIGGER IF EXISTS `trg_op_event_no_delete`;
DROP TRIGGER IF EXISTS `trg_snapshot_map_no_update`;
DROP TRIGGER IF EXISTS `trg_snapshot_map_no_delete`;
DROP TRIGGER IF EXISTS `trg_secret_req_no_update`;
DROP TRIGGER IF EXISTS `trg_secret_req_no_delete`;
