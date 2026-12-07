-- ============================================================
-- SQL 管理系统 - SQL Server 建表脚本
-- 适用数据库：SQL Server 2016+
-- 排序规则：Chinese_PRC_CI_AS（可按需调整）
-- ============================================================

-- 创建数据库（可选）
-- IF NOT EXISTS (SELECT name FROM sys.databases WHERE name = 'sql_manager')
-- CREATE DATABASE sql_manager;
-- GO
-- USE sql_manager;
-- GO

-- 通用 update_time 自动更新触发器模板（各表需分别创建）

-- ============================================================
-- 3.1 数据源表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_data_source]') AND type = 'U')
BEGIN
CREATE TABLE [t_data_source] (
    [id]          BIGINT IDENTITY(1,1) NOT NULL,
    [name]        NVARCHAR(128) NOT NULL,
    [db_type]     VARCHAR(32) NOT NULL,
    [host]        NVARCHAR(128) NOT NULL,
    [port]        INT NOT NULL,
    [db_name]     NVARCHAR(128) NOT NULL,
    [username]    NVARCHAR(64) NOT NULL,
    [password]    NVARCHAR(256) NOT NULL,
    [charset]     VARCHAR(32) NOT NULL DEFAULT 'utf8mb4',
    [create_by]   BIGINT NOT NULL,
    [create_time] DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [update_time] DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [deleted]     TINYINT NOT NULL DEFAULT 0,
    CONSTRAINT [PK_t_data_source] PRIMARY KEY CLUSTERED ([id]),
    CONSTRAINT [UK_ds_name] UNIQUE ([name], [deleted])
);
END;
GO

-- ============================================================
-- 3.2 迁移项目表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_migration_project]') AND type = 'U')
BEGIN
CREATE TABLE [t_migration_project] (
    [id]                BIGINT IDENTITY(1,1) NOT NULL,
    [name]              NVARCHAR(128) NOT NULL,
    [src_source_id]     BIGINT NOT NULL,
    [dest_source_id]    BIGINT NOT NULL,
    [status]            INT NOT NULL DEFAULT 1,
    [conflict_strategy] INT NOT NULL DEFAULT 1,
    [description]       NVARCHAR(512),
    [create_by]         BIGINT NOT NULL,
    [create_time]       DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [update_time]       DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [deleted]           TINYINT NOT NULL DEFAULT 0,
    CONSTRAINT [PK_t_migration_project] PRIMARY KEY CLUSTERED ([id])
);
CREATE INDEX [IDX_mp_src] ON [t_migration_project] ([src_source_id]);
CREATE INDEX [IDX_mp_dest] ON [t_migration_project] ([dest_source_id]);
END;
GO

-- ============================================================
-- 3.3 迁移任务表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_migration_task]') AND type = 'U')
BEGIN
CREATE TABLE [t_migration_task] (
    [id]              BIGINT IDENTITY(1,1) NOT NULL,
    [project_id]      BIGINT NOT NULL,
    [src_schema]      NVARCHAR(128) NOT NULL,
    [src_table]       NVARCHAR(128) NOT NULL,
    [dest_schema]     NVARCHAR(128) NOT NULL,
    [dest_table]      NVARCHAR(128) NOT NULL,
    [migrate_mode]    INT NOT NULL DEFAULT 3,
    [where_condition] NVARCHAR(1024),
    [batch_size]      INT NOT NULL DEFAULT 10000,
    [status]          INT NOT NULL DEFAULT 1,
    [total_rows]      BIGINT,
    [migrated_rows]   BIGINT DEFAULT 0,
    [last_error]      NVARCHAR(1024),
    [start_time]      DATETIME2,
    [end_time]        DATETIME2,
    [create_time]     DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [update_time]     DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [deleted]         TINYINT NOT NULL DEFAULT 0,
    CONSTRAINT [PK_t_migration_task] PRIMARY KEY CLUSTERED ([id])
);
CREATE INDEX [IDX_mt_project] ON [t_migration_task] ([project_id]);
CREATE INDEX [IDX_mt_status] ON [t_migration_task] ([status]);
END;
GO

-- ============================================================
-- 3.4 类型映射规则表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_type_mapping]') AND type = 'U')
BEGIN
CREATE TABLE [t_type_mapping] (
    [id]           BIGINT IDENTITY(1,1) NOT NULL,
    [src_db_type]  VARCHAR(32) NOT NULL,
    [dest_db_type] VARCHAR(32) NOT NULL,
    [src_type]     VARCHAR(64) NOT NULL,
    [dest_type]    VARCHAR(64) NOT NULL,
    [priority]     INT NOT NULL DEFAULT 100,
    [is_system]    TINYINT NOT NULL DEFAULT 0,
    [create_time]  DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [update_time]  DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT [PK_t_type_mapping] PRIMARY KEY CLUSTERED ([id])
);
CREATE INDEX [IDX_tm_src_dest] ON [t_type_mapping] ([src_db_type], [dest_db_type]);
END;
GO

-- ============================================================
-- 3.5 数据校验报告表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_validation_report]') AND type = 'U')
BEGIN
CREATE TABLE [t_validation_report] (
    [id]          BIGINT IDENTITY(1,1) NOT NULL,
    [task_id]     BIGINT NOT NULL,
    [check_type]  INT NOT NULL,
    [src_count]   BIGINT,
    [dest_count]  BIGINT,
    [diff_count]  BIGINT,
    [diff_detail] NVARCHAR(MAX),
    [result]      INT NOT NULL, -- 校验结论: 0=未完成,1=一致,2=不一致,3=失败/取消/中断（未判定）
    [create_time] DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT [PK_t_validation_report] PRIMARY KEY CLUSTERED ([id])
);
CREATE INDEX [IDX_vr_task] ON [t_validation_report] ([task_id]);
END;
GO

-- ============================================================
-- 3.6 操作日志表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_operation_log]') AND type = 'U')
BEGIN
CREATE TABLE [t_operation_log] (
    [id]          BIGINT IDENTITY(1,1) NOT NULL,
    [user_id]     BIGINT NOT NULL,
    [action]      NVARCHAR(128) NOT NULL,
    [target]      NVARCHAR(256),
    [detail]      NVARCHAR(MAX),
    [ip_address]  VARCHAR(64),
    [create_time] DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT [PK_t_operation_log] PRIMARY KEY CLUSTERED ([id])
);
CREATE INDEX [IDX_ol_user] ON [t_operation_log] ([user_id]);
CREATE INDEX [IDX_ol_time] ON [t_operation_log] ([create_time]);
END;
GO

-- ============================================================
-- 3.7 系统配置表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_migration_config]') AND type = 'U')
BEGIN
CREATE TABLE [t_migration_config] (
    [id]           BIGINT IDENTITY(1,1) NOT NULL,
    [config_key]   VARCHAR(64) NOT NULL,
    [config_value] NVARCHAR(256) NOT NULL,
    [config_label] NVARCHAR(128) NOT NULL,
    [options]      NVARCHAR(512),
    [description]  NVARCHAR(512),
    [create_time]  DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [update_time]  DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT [PK_t_migration_config] PRIMARY KEY CLUSTERED ([id]),
    CONSTRAINT [UK_mc_key] UNIQUE ([config_key])
);
END;
GO

-- ============================================================
-- 用户表
-- ============================================================
IF NOT EXISTS (SELECT * FROM sys.objects WHERE object_id = OBJECT_ID(N'[t_sys_user]') AND type = 'U')
BEGIN
CREATE TABLE [t_sys_user] (
    [id]          BIGINT IDENTITY(1,1) NOT NULL,
    [username]    NVARCHAR(64) NOT NULL,
    [password]    NVARCHAR(128) NOT NULL,
    [real_name]   NVARCHAR(64),
    [role]        VARCHAR(32) NOT NULL DEFAULT 'VIEWER',
    [status]      TINYINT NOT NULL DEFAULT 1,
    [create_time] DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [update_time] DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    [deleted]     TINYINT NOT NULL DEFAULT 0,
    CONSTRAINT [PK_t_sys_user] PRIMARY KEY CLUSTERED ([id]),
    CONSTRAINT [UK_su_username] UNIQUE ([username], [deleted])
);
END;
GO

-- ============================================================
-- update_time 自动更新触发器（各表统一创建）
-- ============================================================
CREATE OR ALTER TRIGGER [TRG_ds_update] ON [t_data_source] AFTER UPDATE AS
BEGIN UPDATE [t_data_source] SET [update_time] = SYSDATETIME() FROM [t_data_source] t INNER JOIN inserted i ON t.[id] = i.[id]; END;
GO
CREATE OR ALTER TRIGGER [TRG_mp_update] ON [t_migration_project] AFTER UPDATE AS
BEGIN UPDATE [t_migration_project] SET [update_time] = SYSDATETIME() FROM [t_migration_project] t INNER JOIN inserted i ON t.[id] = i.[id]; END;
GO
CREATE OR ALTER TRIGGER [TRG_mt_update] ON [t_migration_task] AFTER UPDATE AS
BEGIN UPDATE [t_migration_task] SET [update_time] = SYSDATETIME() FROM [t_migration_task] t INNER JOIN inserted i ON t.[id] = i.[id]; END;
GO
CREATE OR ALTER TRIGGER [TRG_tm_update] ON [t_type_mapping] AFTER UPDATE AS
BEGIN UPDATE [t_type_mapping] SET [update_time] = SYSDATETIME() FROM [t_type_mapping] t INNER JOIN inserted i ON t.[id] = i.[id]; END;
GO
CREATE OR ALTER TRIGGER [TRG_mc_update] ON [t_migration_config] AFTER UPDATE AS
BEGIN UPDATE [t_migration_config] SET [update_time] = SYSDATETIME() FROM [t_migration_config] t INNER JOIN inserted i ON t.[id] = i.[id]; END;
GO
CREATE OR ALTER TRIGGER [TRG_su_update] ON [t_sys_user] AFTER UPDATE AS
BEGIN UPDATE [t_sys_user] SET [update_time] = SYSDATETIME() FROM [t_sys_user] t INNER JOIN inserted i ON t.[id] = i.[id]; END;
GO
