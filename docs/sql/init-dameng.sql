-- ============================================================
-- SQL 管理系统 - 达梦(Dameng) 建表脚本
-- 适用数据库：达梦数据库 V8+
-- 说明：达梦高度兼容 Oracle 语法，同时支持 IDENTITY 自增
--       标识符引用使用双引号 "identifier"
--       本脚本使用 IDENTITY(1,1) 替代 Oracle 的 SEQUENCE + TRIGGER
-- ============================================================

-- 创建 Schema（可选，默认使用 MAIN schema）
-- CREATE SCHEMA "SQL_MANAGER";

-- ============================================================
-- 3.1 数据源表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_data_source" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "name" VARCHAR(128) NOT NULL,
    "db_type" VARCHAR(32) NOT NULL,
    "host" VARCHAR(128) NOT NULL,
    "port" INT NOT NULL,
    "db_name" VARCHAR(128) NOT NULL,
    "username" VARCHAR(64) NOT NULL,
    "password" VARCHAR(256) NOT NULL,
    "charset" VARCHAR(32) NOT NULL DEFAULT 'utf8mb4',
    "create_by" BIGINT NOT NULL,
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "update_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deleted" SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY ("id"),
    CONSTRAINT "uk_ds_name" UNIQUE ("name", "deleted")
);
COMMENT ON COLUMN "t_data_source"."id" IS '主键';
COMMENT ON COLUMN "t_data_source"."name" IS '数据源名称';
COMMENT ON COLUMN "t_data_source"."db_type" IS '数据库类型: MYSQL/ORACLE/POSTGRESQL/HIGHGO/DAMENG/SQLSERVER';
COMMENT ON COLUMN "t_data_source"."host" IS 'IP地址';
COMMENT ON COLUMN "t_data_source"."port" IS '端口';
COMMENT ON COLUMN "t_data_source"."db_name" IS '数据库名/SID';
COMMENT ON COLUMN "t_data_source"."username" IS '连接用户名';
COMMENT ON COLUMN "t_data_source"."password" IS '连接密码(AES加密存储)';
COMMENT ON COLUMN "t_data_source"."charset" IS '字符集';
COMMENT ON COLUMN "t_data_source"."create_by" IS '创建人';
COMMENT ON COLUMN "t_data_source"."create_time" IS '创建时间';
COMMENT ON COLUMN "t_data_source"."update_time" IS '更新时间';
COMMENT ON COLUMN "t_data_source"."deleted" IS '逻辑删除: 0=未删除, 1=已删除';
COMMENT ON TABLE "t_data_source" IS '数据源表';

-- ============================================================
-- 3.2 迁移项目表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_migration_project" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "name" VARCHAR(128) NOT NULL,
    "src_source_id" BIGINT NOT NULL,
    "dest_source_id" BIGINT NOT NULL,
    "status" INT NOT NULL DEFAULT 1,
    "conflict_strategy" INT NOT NULL DEFAULT 1,
    "description" VARCHAR(512),
    "create_by" BIGINT NOT NULL,
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "update_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deleted" SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY ("id")
);
CREATE INDEX "idx_mp_src" ON "t_migration_project" ("src_source_id");
CREATE INDEX "idx_mp_dest" ON "t_migration_project" ("dest_source_id");
COMMENT ON COLUMN "t_migration_project"."id" IS '主键';
COMMENT ON COLUMN "t_migration_project"."name" IS '项目名称';
COMMENT ON COLUMN "t_migration_project"."src_source_id" IS '源数据源ID';
COMMENT ON COLUMN "t_migration_project"."dest_source_id" IS '目标数据源ID';
COMMENT ON COLUMN "t_migration_project"."status" IS '状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消';
COMMENT ON COLUMN "t_migration_project"."conflict_strategy" IS 'DDL冲突策略: 1=跳过,2=覆盖,3=报错';
COMMENT ON COLUMN "t_migration_project"."description" IS '备注';
COMMENT ON COLUMN "t_migration_project"."create_by" IS '创建人';
COMMENT ON COLUMN "t_migration_project"."create_time" IS '创建时间';
COMMENT ON COLUMN "t_migration_project"."update_time" IS '更新时间';
COMMENT ON COLUMN "t_migration_project"."deleted" IS '逻辑删除';
COMMENT ON TABLE "t_migration_project" IS '迁移项目表';

-- ============================================================
-- 3.3 迁移任务表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_migration_task" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "project_id" BIGINT NOT NULL,
    "src_schema" VARCHAR(128) NOT NULL,
    "src_table" VARCHAR(128) NOT NULL,
    "dest_schema" VARCHAR(128) NOT NULL,
    "dest_table" VARCHAR(128) NOT NULL,
    "migrate_mode" INT NOT NULL DEFAULT 3,
    "where_condition" VARCHAR(1024),
    "batch_size" INT NOT NULL DEFAULT 10000,
    "status" INT NOT NULL DEFAULT 1,
    "total_rows" BIGINT,
    "migrated_rows" BIGINT DEFAULT 0,
    "last_error" VARCHAR(1024),
    "start_time" TIMESTAMP,
    "end_time" TIMESTAMP,
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "update_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deleted" SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY ("id")
);
CREATE INDEX "idx_mt_project" ON "t_migration_task" ("project_id");
CREATE INDEX "idx_mt_status" ON "t_migration_task" ("status");
COMMENT ON COLUMN "t_migration_task"."id" IS '主键';
COMMENT ON COLUMN "t_migration_task"."project_id" IS '所属项目ID';
COMMENT ON COLUMN "t_migration_task"."src_schema" IS '源schema';
COMMENT ON COLUMN "t_migration_task"."src_table" IS '源表名';
COMMENT ON COLUMN "t_migration_task"."dest_schema" IS '目标schema';
COMMENT ON COLUMN "t_migration_task"."dest_table" IS '目标表名';
COMMENT ON COLUMN "t_migration_task"."migrate_mode" IS '迁移模式: 1=仅结构,2=仅数据,3=结构+数据';
COMMENT ON COLUMN "t_migration_task"."where_condition" IS '数据过滤SQL';
COMMENT ON COLUMN "t_migration_task"."batch_size" IS '每批拉取行数';
COMMENT ON COLUMN "t_migration_task"."status" IS '任务状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消,7=排队中,8=取消中';
COMMENT ON COLUMN "t_migration_task"."total_rows" IS '源表总行数';
COMMENT ON COLUMN "t_migration_task"."migrated_rows" IS '已迁移行数(断点位点)';
COMMENT ON COLUMN "t_migration_task"."last_error" IS '最近错误信息';
COMMENT ON COLUMN "t_migration_task"."start_time" IS '开始时间';
COMMENT ON COLUMN "t_migration_task"."end_time" IS '结束时间';
COMMENT ON COLUMN "t_migration_task"."create_time" IS '创建时间';
COMMENT ON COLUMN "t_migration_task"."update_time" IS '更新时间';
COMMENT ON COLUMN "t_migration_task"."deleted" IS '逻辑删除';
COMMENT ON TABLE "t_migration_task" IS '迁移任务表';

-- ============================================================
-- 3.4 类型映射规则表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_type_mapping" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "src_db_type" VARCHAR(32) NOT NULL,
    "dest_db_type" VARCHAR(32) NOT NULL,
    "src_type" VARCHAR(64) NOT NULL,
    "dest_type" VARCHAR(64) NOT NULL,
    "priority" INT NOT NULL DEFAULT 100,
    "is_system" SMALLINT NOT NULL DEFAULT 0,
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "update_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY ("id")
);
CREATE INDEX "idx_tm_src_dest" ON "t_type_mapping" ("src_db_type", "dest_db_type");
COMMENT ON COLUMN "t_type_mapping"."id" IS '主键';
COMMENT ON COLUMN "t_type_mapping"."src_db_type" IS '源库类型';
COMMENT ON COLUMN "t_type_mapping"."dest_db_type" IS '目标库类型';
COMMENT ON COLUMN "t_type_mapping"."src_type" IS '源类型表达式';
COMMENT ON COLUMN "t_type_mapping"."dest_type" IS '目标类型';
COMMENT ON COLUMN "t_type_mapping"."priority" IS '匹配优先级: 100=兜底,200=精确,300=语义';
COMMENT ON COLUMN "t_type_mapping"."is_system" IS '是否系统内置: 1=内置不可删,0=用户自定义';
COMMENT ON COLUMN "t_type_mapping"."create_time" IS '创建时间';
COMMENT ON COLUMN "t_type_mapping"."update_time" IS '更新时间';
COMMENT ON TABLE "t_type_mapping" IS '类型映射规则表';

-- ============================================================
-- 3.5 数据校验报告表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_validation_report" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "task_id" BIGINT NOT NULL,
    "check_type" INT NOT NULL,
    "src_count" BIGINT,
    "dest_count" BIGINT,
    "diff_count" BIGINT,
    "diff_detail" CLOB,
    "result" INT NOT NULL,
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY ("id")
);
CREATE INDEX "idx_vr_task" ON "t_validation_report" ("task_id");
COMMENT ON COLUMN "t_validation_report"."id" IS '主键';
COMMENT ON COLUMN "t_validation_report"."task_id" IS '关联任务';
COMMENT ON COLUMN "t_validation_report"."check_type" IS '校验方式: 1=行数比对,2=主键哈希,3=抽样字段';
COMMENT ON COLUMN "t_validation_report"."src_count" IS '源端记录数';
COMMENT ON COLUMN "t_validation_report"."dest_count" IS '目标端记录数';
COMMENT ON COLUMN "t_validation_report"."diff_count" IS '差异行数';
COMMENT ON COLUMN "t_validation_report"."diff_detail" IS '差异明细JSON';
COMMENT ON COLUMN "t_validation_report"."result" IS '校验结论: 0=未完成,1=一致,2=不一致,3=失败/取消/中断（未判定）';
COMMENT ON COLUMN "t_validation_report"."create_time" IS '校验时间';
COMMENT ON TABLE "t_validation_report" IS '数据校验报告表';

-- ============================================================
-- 3.6 操作日志表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_operation_log" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "user_id" BIGINT NOT NULL,
    "action" VARCHAR(128) NOT NULL,
    "target" VARCHAR(256),
    "detail" CLOB,
    "ip_address" VARCHAR(64),
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY ("id")
);
CREATE INDEX "idx_ol_user" ON "t_operation_log" ("user_id");
CREATE INDEX "idx_ol_time" ON "t_operation_log" ("create_time");
COMMENT ON COLUMN "t_operation_log"."id" IS '主键';
COMMENT ON COLUMN "t_operation_log"."user_id" IS '操作用户';
COMMENT ON COLUMN "t_operation_log"."action" IS '操作类型';
COMMENT ON COLUMN "t_operation_log"."target" IS '操作对象';
COMMENT ON COLUMN "t_operation_log"."detail" IS '操作详情';
COMMENT ON COLUMN "t_operation_log"."ip_address" IS '操作IP';
COMMENT ON COLUMN "t_operation_log"."create_time" IS '操作时间';
COMMENT ON TABLE "t_operation_log" IS '操作日志表';

-- ============================================================
-- 3.7 系统配置表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_migration_config" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "config_key" VARCHAR(64) NOT NULL,
    "config_value" VARCHAR(256) NOT NULL,
    "config_label" VARCHAR(128) NOT NULL,
    "options" VARCHAR(512),
    "description" VARCHAR(512),
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "update_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY ("id"),
    CONSTRAINT "uk_mc_key" UNIQUE ("config_key")
);
COMMENT ON COLUMN "t_migration_config"."id" IS '主键';
COMMENT ON COLUMN "t_migration_config"."config_key" IS '配置键';
COMMENT ON COLUMN "t_migration_config"."config_value" IS '配置值';
COMMENT ON COLUMN "t_migration_config"."config_label" IS '配置展示名';
COMMENT ON COLUMN "t_migration_config"."options" IS '可选值JSON';
COMMENT ON COLUMN "t_migration_config"."description" IS '说明';
COMMENT ON COLUMN "t_migration_config"."create_time" IS '创建时间';
COMMENT ON COLUMN "t_migration_config"."update_time" IS '更新时间';
COMMENT ON TABLE "t_migration_config" IS '系统配置表';

-- ============================================================
-- 用户表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_sys_user" (
    "id" BIGINT IDENTITY(1,1) NOT NULL,
    "username" VARCHAR(64) NOT NULL,
    "password" VARCHAR(128) NOT NULL,
    "real_name" VARCHAR(64),
    "role" VARCHAR(32) NOT NULL DEFAULT 'VIEWER',
    "status" SMALLINT NOT NULL DEFAULT 1,
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "update_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deleted" SMALLINT NOT NULL DEFAULT 0,
    PRIMARY KEY ("id"),
    CONSTRAINT "uk_su_username" UNIQUE ("username", "deleted")
);
COMMENT ON COLUMN "t_sys_user"."id" IS '主键';
COMMENT ON COLUMN "t_sys_user"."username" IS '用户名';
COMMENT ON COLUMN "t_sys_user"."password" IS '密码(BCrypt加密)';
COMMENT ON COLUMN "t_sys_user"."real_name" IS '真实姓名';
COMMENT ON COLUMN "t_sys_user"."role" IS '角色: ADMIN/DBA/VIEWER';
COMMENT ON COLUMN "t_sys_user"."status" IS '状态: 1=启用,0=禁用';
COMMENT ON COLUMN "t_sys_user"."create_time" IS '创建时间';
COMMENT ON COLUMN "t_sys_user"."update_time" IS '更新时间';
COMMENT ON COLUMN "t_sys_user"."deleted" IS '逻辑删除';
COMMENT ON TABLE "t_sys_user" IS '系统用户表';
