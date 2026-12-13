-- ============================================================
-- SQL 管理系统 - PostgreSQL 建表脚本
-- 适用数据库：PostgreSQL 10+
-- 编码：UTF8
-- ============================================================

-- 创建数据库（可选，如已存在可跳过）
-- CREATE DATABASE sql_manager ENCODING 'UTF8' LC_COLLATE 'en_US.UTF-8' LC_CTYPE 'en_US.UTF-8';

-- ============================================================
-- 3.1 数据源表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_data_source" (
    "id" BIGSERIAL NOT NULL,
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
COMMENT ON TABLE "t_data_source" IS '数据源表';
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
COMMENT ON COLUMN "t_data_source"."deleted" IS '逻辑删除: 0=未删除, 1=已删除';

-- update_time 自动更新触发器
CREATE OR REPLACE FUNCTION update_timestamp_trigger() RETURNS TRIGGER AS $$
BEGIN NEW."update_time" = CURRENT_TIMESTAMP; RETURN NEW; END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER "trg_ds_update" BEFORE UPDATE ON "t_data_source"
    FOR EACH ROW EXECUTE FUNCTION update_timestamp_trigger();

-- ============================================================
-- 3.2 迁移项目表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_migration_project" (
    "id" BIGSERIAL NOT NULL,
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
COMMENT ON TABLE "t_migration_project" IS '迁移项目表';
COMMENT ON COLUMN "t_migration_project"."status" IS '状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消';
COMMENT ON COLUMN "t_migration_project"."conflict_strategy" IS 'DDL冲突策略: 1=跳过,2=覆盖,3=报错';

CREATE TRIGGER "trg_mp_update" BEFORE UPDATE ON "t_migration_project"
    FOR EACH ROW EXECUTE FUNCTION update_timestamp_trigger();

-- ============================================================
-- 3.3 迁移任务表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_migration_task" (
    "id" BIGSERIAL NOT NULL,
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
COMMENT ON TABLE "t_migration_task" IS '迁移任务表';
COMMENT ON COLUMN "t_migration_task"."migrate_mode" IS '迁移模式: 1=仅结构,2=仅数据,3=结构+数据';
COMMENT ON COLUMN "t_migration_task"."migrated_rows" IS '已迁移行数(断点位点)';

CREATE TRIGGER "trg_mt_update" BEFORE UPDATE ON "t_migration_task"
    FOR EACH ROW EXECUTE FUNCTION update_timestamp_trigger();

-- ============================================================
-- 3.4 类型映射规则表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_type_mapping" (
    "id" BIGSERIAL NOT NULL,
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
COMMENT ON TABLE "t_type_mapping" IS '类型映射规则表';
COMMENT ON COLUMN "t_type_mapping"."priority" IS '匹配优先级: 100=兜底,200=精确,300=语义';
COMMENT ON COLUMN "t_type_mapping"."is_system" IS '是否系统内置: 1=内置不可删,0=用户自定义';

CREATE TRIGGER "trg_tm_update" BEFORE UPDATE ON "t_type_mapping"
    FOR EACH ROW EXECUTE FUNCTION update_timestamp_trigger();

-- ============================================================
-- 3.5 数据校验报告表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_validation_report" (
    "id" BIGSERIAL NOT NULL,
    "task_id" BIGINT NOT NULL,
    "check_type" INT NOT NULL,
    "src_count" BIGINT,
    "dest_count" BIGINT,
    "diff_count" BIGINT,
    "diff_detail" TEXT,
    "result" INT NOT NULL,
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY ("id")
);
CREATE INDEX "idx_vr_task" ON "t_validation_report" ("task_id");
COMMENT ON TABLE "t_validation_report" IS '数据校验报告表';
COMMENT ON COLUMN "t_validation_report"."check_type" IS '校验方式: 1=行数比对,2=主键哈希,3=抽样字段';
COMMENT ON COLUMN "t_validation_report"."result" IS '校验结论: 0=未完成,1=一致,2=不一致,3=失败/取消/中断（未判定）';

-- ============================================================
-- 3.6 操作日志表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_operation_log" (
    "id" BIGSERIAL NOT NULL,
    "user_id" BIGINT NOT NULL,
    "action" VARCHAR(128) NOT NULL,
    "target" VARCHAR(256),
    "detail" TEXT,
    "ip_address" VARCHAR(64),
    "create_time" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY ("id")
);
CREATE INDEX "idx_ol_user" ON "t_operation_log" ("user_id");
CREATE INDEX "idx_ol_time" ON "t_operation_log" ("create_time");
COMMENT ON TABLE "t_operation_log" IS '操作日志表';

-- ============================================================
-- 3.7 系统配置表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_migration_config" (
    "id" BIGSERIAL NOT NULL,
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
COMMENT ON TABLE "t_migration_config" IS '系统配置表';

CREATE TRIGGER "trg_mc_update" BEFORE UPDATE ON "t_migration_config"
    FOR EACH ROW EXECUTE FUNCTION update_timestamp_trigger();

-- ============================================================
-- 用户表
-- ============================================================
CREATE TABLE IF NOT EXISTS "t_sys_user" (
    "id" BIGSERIAL NOT NULL,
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
COMMENT ON TABLE "t_sys_user" IS '系统用户表';
COMMENT ON COLUMN "t_sys_user"."role" IS '角色: ADMIN/DBA/VIEWER';

CREATE TRIGGER "trg_su_update" BEFORE UPDATE ON "t_sys_user"
    FOR EACH ROW EXECUTE FUNCTION update_timestamp_trigger();
