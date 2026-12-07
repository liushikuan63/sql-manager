-- ============================================================
-- SQL 管理系统 - Oracle 建表脚本
-- 适用数据库：Oracle 12c+
-- 字符集：AL32UTF8
-- 说明：使用 IDENTITY(1,1) 实现自增（Oracle 12c+ 特性）
--       如需兼容 11g，请将 IDENTITY 替换为 SEQUENCE + TRIGGER
-- ============================================================

-- ============================================================
-- 3.1 数据源表
-- ============================================================
BEGIN
    FOR t IN (SELECT table_name FROM user_tables WHERE table_name = 'T_DATA_SOURCE') LOOP
        EXECUTE IMMEDIATE 'DROP TABLE "T_DATA_SOURCE" CASCADE CONSTRAINTS';
    END LOOP;
END;
/

CREATE TABLE "T_DATA_SOURCE" (
    "id"              NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "name"            VARCHAR2(128) NOT NULL,
    "db_type"         VARCHAR2(32) NOT NULL,
    "host"            VARCHAR2(128) NOT NULL,
    "port"            NUMBER(10) NOT NULL,
    "db_name"         VARCHAR2(128) NOT NULL,
    "username"        VARCHAR2(64) NOT NULL,
    "password"        VARCHAR2(256) NOT NULL,
    "charset"         VARCHAR2(32) DEFAULT 'utf8mb4' NOT NULL,
    "create_by"       NUMBER(19) NOT NULL,
    "create_time"     TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "update_time"     TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "deleted"         NUMBER(3) DEFAULT 0 NOT NULL,
    CONSTRAINT "PK_T_DATA_SOURCE" PRIMARY KEY ("id"),
    CONSTRAINT "UK_DS_NAME" UNIQUE ("name", "deleted")
);
COMMENT ON TABLE "T_DATA_SOURCE" IS '数据源表';
COMMENT ON COLUMN "T_DATA_SOURCE"."id" IS '主键';
COMMENT ON COLUMN "T_DATA_SOURCE"."name" IS '数据源名称';
COMMENT ON COLUMN "T_DATA_SOURCE"."db_type" IS '数据库类型: MYSQL/ORACLE/POSTGRESQL/HIGHGO/DAMENG/SQLSERVER';
COMMENT ON COLUMN "T_DATA_SOURCE"."host" IS 'IP地址';
COMMENT ON COLUMN "T_DATA_SOURCE"."port" IS '端口';
COMMENT ON COLUMN "T_DATA_SOURCE"."db_name" IS '数据库名/SID';
COMMENT ON COLUMN "T_DATA_SOURCE"."username" IS '连接用户名';
COMMENT ON COLUMN "T_DATA_SOURCE"."password" IS '连接密码(AES加密存储)';
COMMENT ON COLUMN "T_DATA_SOURCE"."charset" IS '字符集';
COMMENT ON COLUMN "T_DATA_SOURCE"."create_by" IS '创建人';
COMMENT ON COLUMN "T_DATA_SOURCE"."deleted" IS '逻辑删除: 0=未删除, 1=已删除';

-- update_time 自动更新触发器
CREATE OR REPLACE TRIGGER "TRG_DS_UPDATE" BEFORE UPDATE ON "T_DATA_SOURCE"
    FOR EACH ROW BEGIN :NEW."update_time" := SYSTIMESTAMP; END;
/

-- ============================================================
-- 3.2 迁移项目表
-- ============================================================
CREATE TABLE "T_MIGRATION_PROJECT" (
    "id"                NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "name"              VARCHAR2(128) NOT NULL,
    "src_source_id"     NUMBER(19) NOT NULL,
    "dest_source_id"    NUMBER(19) NOT NULL,
    "status"            NUMBER(10) DEFAULT 1 NOT NULL,
    "conflict_strategy" NUMBER(10) DEFAULT 1 NOT NULL,
    "description"       VARCHAR2(512),
    "create_by"         NUMBER(19) NOT NULL,
    "create_time"       TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "update_time"       TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "deleted"           NUMBER(3) DEFAULT 0 NOT NULL,
    CONSTRAINT "PK_T_MIGRATION_PROJECT" PRIMARY KEY ("id")
);
CREATE INDEX "IDX_MP_SRC" ON "T_MIGRATION_PROJECT" ("src_source_id");
CREATE INDEX "IDX_MP_DEST" ON "T_MIGRATION_PROJECT" ("dest_source_id");
COMMENT ON TABLE "T_MIGRATION_PROJECT" IS '迁移项目表';
COMMENT ON COLUMN "T_MIGRATION_PROJECT"."status" IS '状态: 1=待执行,2=运行中,3=已完成,4=失败,5=已暂停,6=已取消';
COMMENT ON COLUMN "T_MIGRATION_PROJECT"."conflict_strategy" IS 'DDL冲突策略: 1=跳过,2=覆盖,3=报错';

CREATE OR REPLACE TRIGGER "TRG_MP_UPDATE" BEFORE UPDATE ON "T_MIGRATION_PROJECT"
    FOR EACH ROW BEGIN :NEW."update_time" := SYSTIMESTAMP; END;
/

-- ============================================================
-- 3.3 迁移任务表
-- ============================================================
CREATE TABLE "T_MIGRATION_TASK" (
    "id"              NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "project_id"      NUMBER(19) NOT NULL,
    "src_schema"      VARCHAR2(128) NOT NULL,
    "src_table"       VARCHAR2(128) NOT NULL,
    "dest_schema"     VARCHAR2(128) NOT NULL,
    "dest_table"      VARCHAR2(128) NOT NULL,
    "migrate_mode"    NUMBER(10) DEFAULT 3 NOT NULL,
    "where_condition" VARCHAR2(1024),
    "batch_size"      NUMBER(10) DEFAULT 10000 NOT NULL,
    "status"          NUMBER(10) DEFAULT 1 NOT NULL,
    "total_rows"      NUMBER(19),
    "migrated_rows"   NUMBER(19) DEFAULT 0,
    "last_error"      VARCHAR2(1024),
    "start_time"      TIMESTAMP,
    "end_time"        TIMESTAMP,
    "create_time"     TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "update_time"     TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "deleted"         NUMBER(3) DEFAULT 0 NOT NULL,
    CONSTRAINT "PK_T_MIGRATION_TASK" PRIMARY KEY ("id")
);
CREATE INDEX "IDX_MT_PROJECT" ON "T_MIGRATION_TASK" ("project_id");
CREATE INDEX "IDX_MT_STATUS" ON "T_MIGRATION_TASK" ("status");
COMMENT ON TABLE "T_MIGRATION_TASK" IS '迁移任务表';
COMMENT ON COLUMN "T_MIGRATION_TASK"."migrate_mode" IS '迁移模式: 1=仅结构,2=仅数据,3=结构+数据';
COMMENT ON COLUMN "T_MIGRATION_TASK"."migrated_rows" IS '已迁移行数(断点位点)';

CREATE OR REPLACE TRIGGER "TRG_MT_UPDATE" BEFORE UPDATE ON "T_MIGRATION_TASK"
    FOR EACH ROW BEGIN :NEW."update_time" := SYSTIMESTAMP; END;
/

-- ============================================================
-- 3.4 类型映射规则表
-- ============================================================
CREATE TABLE "T_TYPE_MAPPING" (
    "id"          NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "src_db_type" VARCHAR2(32) NOT NULL,
    "dest_db_type" VARCHAR2(32) NOT NULL,
    "src_type"    VARCHAR2(64) NOT NULL,
    "dest_type"   VARCHAR2(64) NOT NULL,
    "priority"    NUMBER(10) DEFAULT 100 NOT NULL,
    "is_system"   NUMBER(3) DEFAULT 0 NOT NULL,
    "create_time" TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "update_time" TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    CONSTRAINT "PK_T_TYPE_MAPPING" PRIMARY KEY ("id")
);
CREATE INDEX "IDX_TM_SRC_DEST" ON "T_TYPE_MAPPING" ("src_db_type", "dest_db_type");
COMMENT ON TABLE "T_TYPE_MAPPING" IS '类型映射规则表';
COMMENT ON COLUMN "T_TYPE_MAPPING"."priority" IS '匹配优先级: 100=兜底,200=精确,300=语义';
COMMENT ON COLUMN "T_TYPE_MAPPING"."is_system" IS '是否系统内置: 1=内置不可删,0=用户自定义';

CREATE OR REPLACE TRIGGER "TRG_TM_UPDATE" BEFORE UPDATE ON "T_TYPE_MAPPING"
    FOR EACH ROW BEGIN :NEW."update_time" := SYSTIMESTAMP; END;
/

-- ============================================================
-- 3.5 数据校验报告表
-- ============================================================
CREATE TABLE "T_VALIDATION_REPORT" (
    "id"          NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "task_id"     NUMBER(19) NOT NULL,
    "check_type"  NUMBER(10) NOT NULL,
    "src_count"   NUMBER(19),
    "dest_count"  NUMBER(19),
    "diff_count"  NUMBER(19),
    "diff_detail" CLOB,
    "result"      NUMBER(10) NOT NULL,
    "create_time" TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    CONSTRAINT "PK_T_VALIDATION_REPORT" PRIMARY KEY ("id")
);
CREATE INDEX "IDX_VR_TASK" ON "T_VALIDATION_REPORT" ("task_id");
COMMENT ON TABLE "T_VALIDATION_REPORT" IS '数据校验报告表';
COMMENT ON COLUMN "T_VALIDATION_REPORT"."check_type" IS '校验方式: 1=行数比对,2=主键哈希,3=抽样字段';
COMMENT ON COLUMN "T_VALIDATION_REPORT"."result" IS '校验结论: 0=未完成,1=一致,2=不一致,3=失败/取消/中断（未判定）';

-- ============================================================
-- 3.6 操作日志表
-- ============================================================
CREATE TABLE "T_OPERATION_LOG" (
    "id"          NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "user_id"     NUMBER(19) NOT NULL,
    "action"      VARCHAR2(128) NOT NULL,
    "target"      VARCHAR2(256),
    "detail"      CLOB,
    "ip_address"  VARCHAR2(64),
    "create_time" TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    CONSTRAINT "PK_T_OPERATION_LOG" PRIMARY KEY ("id")
);
CREATE INDEX "IDX_OL_USER" ON "T_OPERATION_LOG" ("user_id");
CREATE INDEX "IDX_OL_TIME" ON "T_OPERATION_LOG" ("create_time");
COMMENT ON TABLE "T_OPERATION_LOG" IS '操作日志表';

-- ============================================================
-- 3.7 系统配置表
-- ============================================================
CREATE TABLE "T_MIGRATION_CONFIG" (
    "id"           NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "config_key"   VARCHAR2(64) NOT NULL,
    "config_value" VARCHAR2(256) NOT NULL,
    "config_label" VARCHAR2(128) NOT NULL,
    "options"      VARCHAR2(512),
    "description"  VARCHAR2(512),
    "create_time"  TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "update_time"  TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    CONSTRAINT "PK_T_MIGRATION_CONFIG" PRIMARY KEY ("id"),
    CONSTRAINT "UK_MC_KEY" UNIQUE ("config_key")
);
COMMENT ON TABLE "T_MIGRATION_CONFIG" IS '系统配置表';

CREATE OR REPLACE TRIGGER "TRG_MC_UPDATE" BEFORE UPDATE ON "T_MIGRATION_CONFIG"
    FOR EACH ROW BEGIN :NEW."update_time" := SYSTIMESTAMP; END;
/

-- ============================================================
-- 用户表
-- ============================================================
CREATE TABLE "T_SYS_USER" (
    "id"          NUMBER(19) GENERATED ALWAYS AS IDENTITY NOT NULL,
    "username"    VARCHAR2(64) NOT NULL,
    "password"    VARCHAR2(128) NOT NULL,
    "real_name"   VARCHAR2(64),
    "role"        VARCHAR2(32) DEFAULT 'VIEWER' NOT NULL,
    "status"      NUMBER(3) DEFAULT 1 NOT NULL,
    "create_time" TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "update_time" TIMESTAMP DEFAULT SYSTIMESTAMP NOT NULL,
    "deleted"     NUMBER(3) DEFAULT 0 NOT NULL,
    CONSTRAINT "PK_T_SYS_USER" PRIMARY KEY ("id"),
    CONSTRAINT "UK_SU_USERNAME" UNIQUE ("username", "deleted")
);
COMMENT ON TABLE "T_SYS_USER" IS '系统用户表';
COMMENT ON COLUMN "T_SYS_USER"."role" IS '角色: ADMIN/DBA/VIEWER';

CREATE OR REPLACE TRIGGER "TRG_SU_UPDATE" BEFORE UPDATE ON "T_SYS_USER"
    FOR EACH ROW BEGIN :NEW."update_time" := SYSTIMESTAMP; END;
/
