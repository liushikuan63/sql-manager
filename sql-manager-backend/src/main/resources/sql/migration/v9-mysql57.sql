-- EXP-15C v9 additive migration, MySQL 5.7 dialect
-- Additive only. Requires schema (8,7) already installed (v8-mysql57.sql applied).
-- Append-only tables rely on the runtime account lacking UPDATE/DELETE plus triggers.
-- NOTE: MySQL 5.7 has no ADD COLUMN IF NOT EXISTS; every column addition is guarded.

-- ---------------------------------------------------------------
-- 1. Asset identity (single lifecycle truth)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_etl_asset` (
    `id`              CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '资产UUID',
    `scope_type`      VARCHAR(16)  NOT NULL COMMENT 'GLOBAL/PROJECT',
    `scope_id`        BIGINT       NOT NULL COMMENT 'GLOBAL=0',
    `name`            VARCHAR(128) NOT NULL COMMENT 'NFC名称',
    `kind`            VARCHAR(32)  NOT NULL COMMENT '资产类型',
    `current_version_no` BIGINT    NULL     COMMENT '当前版本指针',
    `revision`        BIGINT       NOT NULL COMMENT 'CAS修订号',
    `lifecycle_state` VARCHAR(16)  NOT NULL COMMENT 'DRAFT/PUBLISHED/ARCHIVED',
    `archived_at`     TIMESTAMP(6) NULL     COMMENT '归档时间',
    `created_by`      BIGINT       NOT NULL COMMENT '创建人',
    `created_at`      TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    `updated_by`      BIGINT       NOT NULL COMMENT '更新人',
    `updated_at`      TIMESTAMP(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_asset_scope_name` (`scope_type`,`scope_id`,`name`),
    KEY `idx_asset_state` (`lifecycle_state`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='ETL资产(生命周期唯一真值)';

CREATE TABLE IF NOT EXISTS `t_etl_asset_version` (
    `asset_id`      CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '资产UUID',
    `version_no`    BIGINT       NOT NULL COMMENT '不可变版本号',
    `definition_json` MEDIUMTEXT NOT NULL COMMENT '定义内容',
    `definition_hash` CHAR(64)   NOT NULL COMMENT '定义哈希',
    `created_by`    BIGINT       NOT NULL COMMENT '创建人',
    `created_at`    TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`asset_id`,`version_no`),
    UNIQUE KEY `uk_asset_version` (`asset_id`,`version_no`),
    CONSTRAINT `fk_asset_version_asset` FOREIGN KEY (`asset_id`) REFERENCES `t_etl_asset` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产不可变版本(仅追加)';

-- ---------------------------------------------------------------
-- 2. Consumer revisions and heads (flow versions only)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_etl_consumer_revision` (
    `id`              CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '修订UUID',
    `owner_type`      VARCHAR(16)  NOT NULL COMMENT 'FLOW',
    `flow_id`         VARCHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '流程ID',
    `flow_version_no` BIGINT       NOT NULL COMMENT '流程版本号',
    `revision_no`     BIGINT       NOT NULL COMMENT '修订序号',
    `definition_json` MEDIUMTEXT   NOT NULL COMMENT '定义内容',
    `definition_hash` CHAR(64)     NOT NULL COMMENT '定义哈希',
    `created_by`      BIGINT       NOT NULL COMMENT '创建人',
    `created_at`      TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_consumer_revision` (`owner_type`,`flow_id`,`flow_version_no`,`revision_no`),
    CONSTRAINT `fk_consumer_rev_flow` FOREIGN KEY (`flow_id`) REFERENCES `t_etl_flow` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='消费者不可变修订(仅追加)';

CREATE TABLE IF NOT EXISTS `t_etl_consumer_head` (
    `owner_type`      VARCHAR(16)  NOT NULL COMMENT 'FLOW',
    `flow_id`         VARCHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '流程ID',
    `flow_version_no` BIGINT       NOT NULL COMMENT '流程版本号',
    `revision_id`     CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '当前修订UUID',
    `revision`        BIGINT       NOT NULL COMMENT 'CAS修订号',
    `updated_at`      TIMESTAMP(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`owner_type`,`flow_id`,`flow_version_no`),
    KEY `idx_consumer_head_rev` (`revision_id`),
    CONSTRAINT `fk_consumer_head_rev` FOREIGN KEY (`revision_id`)
        REFERENCES `t_etl_consumer_revision` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='消费者当前修订指针(可变CAS)';

-- ---------------------------------------------------------------
-- 3. The single normalized resolved-reference fact table
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_etl_asset_ref` (
    `consumer_revision_id` CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '消费者修订UUID',
    `ref_slot`             VARCHAR(64)  NOT NULL COMMENT '引用槽位',
    `asset_id`             CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '被引用资产UUID',
    `resolved_asset_version_no` BIGINT  NOT NULL COMMENT '解析到的资产版本号',
    `mode`                 VARCHAR(16)  NOT NULL COMMENT 'IMMUTABLE/LATEST',
    `request_id`           VARCHAR(64)  NULL     COMMENT '产生该引用的请求ID',
    `created_at`           TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`consumer_revision_id`,`ref_slot`),
    UNIQUE KEY `uk_asset_ref_slot` (`consumer_revision_id`,`ref_slot`),
    KEY `idx_asset_ref_asset` (`asset_id`,`consumer_revision_id`,`ref_slot`),
    CONSTRAINT `fk_asset_ref_revision` FOREIGN KEY (`consumer_revision_id`)
        REFERENCES `t_etl_consumer_revision` (`id`),
    CONSTRAINT `fk_asset_ref_asset` FOREIGN KEY (`asset_id`) REFERENCES `t_etl_asset` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='已解析引用唯一真值(仅追加)';

-- ---------------------------------------------------------------
-- 4. Cross-project sharing: append-only events + CAS head
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_etl_asset_share_event` (
    `id`                CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '事件UUID',
    `source_project_id` BIGINT       NOT NULL COMMENT '源项目',
    `target_project_id` BIGINT       NOT NULL COMMENT '目标项目',
    `asset_id`          CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '资产UUID',
    `permission`        VARCHAR(16)  NOT NULL COMMENT 'READ',
    `action`            VARCHAR(16)  NOT NULL COMMENT 'GRANT/REVOKE',
    `actor_id`          BIGINT       NOT NULL COMMENT '操作者',
    `request_id`        VARCHAR(64)  NULL     COMMENT '请求ID',
    `created_at`        TIMESTAMP(6) NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_share_event_asset` (`asset_id`,`target_project_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产共享事件(仅追加)';

CREATE TABLE IF NOT EXISTS `t_etl_asset_share_head` (
    `source_project_id` BIGINT       NOT NULL COMMENT '源项目',
    `target_project_id` BIGINT       NOT NULL COMMENT '目标项目',
    `asset_id`          CHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '资产UUID',
    `permission`        VARCHAR(16)  NOT NULL COMMENT 'READ',
    `state`             VARCHAR(16)  NOT NULL COMMENT 'GRANTED/REVOKED',
    `revision`          BIGINT       NOT NULL COMMENT 'CAS修订号',
    `updated_at`        TIMESTAMP(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`source_project_id`,`target_project_id`,`asset_id`),
    CONSTRAINT `fk_share_head_asset` FOREIGN KEY (`asset_id`) REFERENCES `t_etl_asset` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产共享当前状态(可变CAS)';

-- ---------------------------------------------------------------
-- 5. Single flow lifecycle head (distinct from ownership)
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `t_etl_flow_lifecycle_head` (
    `flow_id`         VARCHAR(36) COLLATE utf8mb4_bin NOT NULL COMMENT '流程ID',
    `lifecycle_state` VARCHAR(16)  NOT NULL COMMENT 'ACTIVE/ARCHIVED',
    `revision`        BIGINT       NOT NULL COMMENT 'CAS修订号',
    `archived_at`     TIMESTAMP(6) NULL     COMMENT '归档时间',
    `updated_at`      TIMESTAMP(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`flow_id`),
    CONSTRAINT `fk_flow_lifecycle_flow` FOREIGN KEY (`flow_id`) REFERENCES `t_etl_flow` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='流程生命周期唯一真值(可变CAS)';

-- ---------------------------------------------------------------
-- 6. Append-only triggers (defense in depth; USER() not CURRENT_USER())
-- ---------------------------------------------------------------
DROP TRIGGER IF EXISTS `trg_asset_version_no_update`;
DROP TRIGGER IF EXISTS `trg_asset_version_no_delete`;
DROP TRIGGER IF EXISTS `trg_consumer_revision_no_update`;
DROP TRIGGER IF EXISTS `trg_consumer_revision_no_delete`;
DROP TRIGGER IF EXISTS `trg_asset_ref_no_update`;
DROP TRIGGER IF EXISTS `trg_asset_ref_no_delete`;
DROP TRIGGER IF EXISTS `trg_share_event_no_update`;
DROP TRIGGER IF EXISTS `trg_share_event_no_delete`;

DELIMITER $$

CREATE TRIGGER `trg_asset_version_no_update` BEFORE UPDATE ON `t_etl_asset_version`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_asset_version';
    END IF;
END$$
CREATE TRIGGER `trg_asset_version_no_delete` BEFORE DELETE ON `t_etl_asset_version`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_asset_version';
    END IF;
END$$

CREATE TRIGGER `trg_consumer_revision_no_update` BEFORE UPDATE ON `t_etl_consumer_revision`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_consumer_revision';
    END IF;
END$$
CREATE TRIGGER `trg_consumer_revision_no_delete` BEFORE DELETE ON `t_etl_consumer_revision`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_consumer_revision';
    END IF;
END$$

CREATE TRIGGER `trg_asset_ref_no_update` BEFORE UPDATE ON `t_etl_asset_ref`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_asset_ref';
    END IF;
END$$
CREATE TRIGGER `trg_asset_ref_no_delete` BEFORE DELETE ON `t_etl_asset_ref`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_asset_ref';
    END IF;
END$$

CREATE TRIGGER `trg_share_event_no_update` BEFORE UPDATE ON `t_etl_asset_share_event`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_asset_share_event';
    END IF;
END$$
CREATE TRIGGER `trg_share_event_no_delete` BEFORE DELETE ON `t_etl_asset_share_event`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_asset_share_event';
    END IF;
END$$

DELIMITER ;
