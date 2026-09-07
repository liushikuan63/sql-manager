-- ============================================================
-- SQL 管理系统 - 种子数据
-- 包含：类型映射规则 + 系统配置 + 默认管理员
-- ============================================================

USE sql_manager;

-- ============================================================
-- 附录 A：类型映射种子数据（6 条主流路径）
-- ============================================================
INSERT IGNORE INTO `t_type_mapping` (`src_db_type`, `dest_db_type`, `src_type`, `dest_type`, `priority`, `is_system`) VALUES
-- Oracle → MySQL
('ORACLE','MYSQL','VARCHAR2(n)','VARCHAR(n)',200,1),
('ORACLE','MYSQL','CLOB','LONGTEXT',100,1),
('ORACLE','MYSQL','NUMBER','DECIMAL(38,0)',100,1),
('ORACLE','MYSQL','NUMBER(p,s)','DECIMAL(p,s)',200,1),
('ORACLE','MYSQL','NUMBER(1)','TINYINT(1)',300,1),
('ORACLE','MYSQL','DATE','DATETIME',300,1),
('ORACLE','MYSQL','TIMESTAMP','DATETIME(3)',200,1),
('ORACLE','MYSQL','BLOB','LONGBLOB',100,1),
-- MySQL → PostgreSQL
('MYSQL','POSTGRESQL','TINYINT(1)','BOOLEAN',300,1),
('MYSQL','POSTGRESQL','INT','INTEGER',100,1),
('MYSQL','POSTGRESQL','DATETIME','TIMESTAMP',300,1),
('MYSQL','POSTGRESQL','JSON','JSONB',300,1),
('MYSQL','POSTGRESQL','ENUM','VARCHAR(255)',300,1),
-- Oracle → 达梦
('ORACLE','DAMENG','VARCHAR2(n)','VARCHAR(n)',200,1),
('ORACLE','DAMENG','NUMBER(p,s)','NUMBER(p,s)',200,1),
('ORACLE','DAMENG','DATE','DATE',300,1),
-- SQL Server → MySQL
('SQLSERVER','MYSQL','BIT','TINYINT(1)',300,1),
('SQLSERVER','MYSQL','UNIQUEIDENTIFIER','VARCHAR(36)',300,1),
('SQLSERVER','MYSQL','DATETIME2','DATETIME(6)',200,1),
('SQLSERVER','MYSQL','MONEY','DECIMAL(19,4)',300,1),
-- Oracle → 瀚高
('ORACLE','HIGHGO','VARCHAR2(n)','VARCHAR2(n)',300,1),
('ORACLE','HIGHGO','NUMBER(p,s)','NUMBER(p,s)',300,1),
('ORACLE','HIGHGO','DATE','DATE',300,1),
('ORACLE','HIGHGO','NUMBER(1)','NUMBER(1)',300,1),
-- 瀚高/PostgreSQL → Oracle
('HIGHGO','ORACLE','TEXT','CLOB',300,1),
('HIGHGO','ORACLE','BOOLEAN','NUMBER(1)',300,1),
('HIGHGO','ORACLE','BYTEA','BLOB',300,1),
('HIGHGO','ORACLE','SERIAL','NUMBER(10)',300,1),
('POSTGRESQL','ORACLE','TEXT','CLOB',300,1),
('POSTGRESQL','ORACLE','BOOLEAN','NUMBER(1)',300,1),
('POSTGRESQL','ORACLE','BYTEA','BLOB',300,1),
('POSTGRESQL','ORACLE','SERIAL','NUMBER(10)',300,1);

-- ============================================================
-- 附录 B：系统配置种子数据
-- ============================================================
INSERT IGNORE INTO `t_migration_config` (`config_key`, `config_value`, `config_label`, `options`, `description`) VALUES
('large_table_threshold','5000000','大表阈值(行)','[1000000,5000000,10000000]','超过此行数强制分批'),
('default_batch_size','10000','默认批次大小','[1000,5000,10000,20000]','每次JDBC拉取行数'),
('error_tolerance','0','容错阈值(行)','[0,100,1000]','0=零容忍'),
('max_concurrent_tasks','3','最大并发任务数','[1,2,3,5]','同时运行的最大任务数'),
('default_conflict_strategy','1','默认DDL冲突策略','[{"1":"跳过"},{"2":"覆盖"},{"3":"报错"}]','目标表已存在时处理'),
('charset_convert_mode','force_utf8mb4','字符集转换模式','[{"force_utf8mb4":"强制UTF8MB4"},{"keep_source":"保持源端"}]','字符集策略'),
('number_integer_optimize','true','NUMBER整数优化','[{"true":"开启"},{"false":"关闭"}]','NUMBER(p,0)降级INT/BIGINT'),
('highgo_compat_mode','oracle_compat','瀚高映射路线','[{"oracle_compat":"Oracle兼容"},{"pg_native":"PG原生"}]','瀚高类型映射策略');

-- ============================================================
-- 默认管理员用户
-- 密码: CHANGE_ME_ADMIN_PASSWORD (BCrypt 加密)
-- ============================================================
INSERT IGNORE INTO `t_sys_user` (`username`, `password`, `real_name`, `role`, `status`) VALUES
('admin', '__REPLACED_DEFAULT_PASSWORD_HASH__', '系统管理员', 'ADMIN', 1),
('dba', '__REPLACED_DEFAULT_PASSWORD_HASH__', 'DBA用户', 'DBA', 1),
('viewer', '__REPLACED_DEFAULT_PASSWORD_HASH__', '只读用户', 'VIEWER', 1);
