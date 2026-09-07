-- ============================================================
-- SQL 管理系统 - Oracle 种子数据
-- 说明：Oracle 不支持 INSERT IGNORE / ON CONFLICT，
--       使用 MERGE INTO 或 PL/SQL 异常捕获实现幂等插入
-- ============================================================

-- 类型映射规则
BEGIN
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','VARCHAR2(n)','VARCHAR(n)',200,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','CLOB','LONGTEXT',100,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','NUMBER','DECIMAL(38,0)',100,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','NUMBER(p,s)','DECIMAL(p,s)',200,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','NUMBER(1)','TINYINT(1)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','DATE','DATETIME',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','TIMESTAMP','DATETIME(3)',200,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','MYSQL','BLOB','LONGBLOB',100,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('MYSQL','POSTGRESQL','TINYINT(1)','BOOLEAN',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('MYSQL','POSTGRESQL','INT','INTEGER',100,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('MYSQL','POSTGRESQL','DATETIME','TIMESTAMP',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('MYSQL','POSTGRESQL','JSON','JSONB',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('MYSQL','POSTGRESQL','ENUM','VARCHAR(255)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','DAMENG','VARCHAR2(n)','VARCHAR(n)',200,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','DAMENG','NUMBER(p,s)','NUMBER(p,s)',200,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','DAMENG','DATE','DATE',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('SQLSERVER','MYSQL','BIT','TINYINT(1)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('SQLSERVER','MYSQL','UNIQUEIDENTIFIER','VARCHAR(36)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('SQLSERVER','MYSQL','DATETIME2','DATETIME(6)',200,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('SQLSERVER','MYSQL','MONEY','DECIMAL(19,4)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','HIGHGO','VARCHAR2(n)','VARCHAR2(n)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','HIGHGO','NUMBER(p,s)','NUMBER(p,s)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','HIGHGO','DATE','DATE',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('ORACLE','HIGHGO','NUMBER(1)','NUMBER(1)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('HIGHGO','ORACLE','TEXT','CLOB',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('HIGHGO','ORACLE','BOOLEAN','NUMBER(1)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('HIGHGO','ORACLE','BYTEA','BLOB',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('HIGHGO','ORACLE','SERIAL','NUMBER(10)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('POSTGRESQL','ORACLE','TEXT','CLOB',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('POSTGRESQL','ORACLE','BOOLEAN','NUMBER(1)',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('POSTGRESQL','ORACLE','BYTEA','BLOB',300,1);
    INSERT INTO "T_TYPE_MAPPING" ("src_db_type","dest_db_type","src_type","dest_type","priority","is_system") VALUES ('POSTGRESQL','ORACLE','SERIAL','NUMBER(10)',300,1);
EXCEPTION WHEN DUP_VAL_ON_INDEX THEN NULL;
END;
/

-- 系统配置
BEGIN
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('large_table_threshold','5000000','大表阈值(行)','[1000000,5000000,10000000]','超过此行数强制分批');
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('default_batch_size','10000','默认批次大小','[1000,5000,10000,20000]','每次JDBC拉取行数');
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('error_tolerance','0','容错阈值(行)','[0,100,1000]','0=零容忍');
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('max_concurrent_tasks','3','最大并发任务数','[1,2,3,5]','同时运行的最大任务数');
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('default_conflict_strategy','1','默认DDL冲突策略','[{"1":"跳过"},{"2":"覆盖"},{"3":"报错"}]','目标表已存在时处理');
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('charset_convert_mode','force_utf8mb4','字符集转换模式','[{"force_utf8mb4":"强制UTF8MB4"},{"keep_source":"保持源端"}]','字符集策略');
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('number_integer_optimize','true','NUMBER整数优化','[{"true":"开启"},{"false":"关闭"}]','NUMBER(p,0)降级INT/BIGINT');
    INSERT INTO "T_MIGRATION_CONFIG" ("config_key","config_value","config_label","options","description") VALUES ('highgo_compat_mode','oracle_compat','瀚高映射路线','[{"oracle_compat":"Oracle兼容"},{"pg_native":"PG原生"}]','瀚高类型映射策略');
EXCEPTION WHEN DUP_VAL_ON_INDEX THEN NULL;
END;
/

-- 默认用户（密码: CHANGE_ME_ADMIN_PASSWORD）
BEGIN
    INSERT INTO "T_SYS_USER" ("username","password","real_name","role","status") VALUES ('admin','__REPLACED_DEFAULT_PASSWORD_HASH__','系统管理员','ADMIN',1);
    INSERT INTO "T_SYS_USER" ("username","password","real_name","role","status") VALUES ('dba','__REPLACED_DEFAULT_PASSWORD_HASH__','DBA用户','DBA',1);
    INSERT INTO "T_SYS_USER" ("username","password","real_name","role","status") VALUES ('viewer','__REPLACED_DEFAULT_PASSWORD_HASH__','只读用户','VIEWER',1);
EXCEPTION WHEN DUP_VAL_ON_INDEX THEN NULL;
END;
/
