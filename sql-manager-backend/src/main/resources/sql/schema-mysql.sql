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
    `result` INT NOT NULL COMMENT '校验结论: 1=一致,2=不一致',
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
