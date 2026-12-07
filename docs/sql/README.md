# SQL 管理系统 - 数据库部署说明

> 本文档说明如何在不同数据库环境下部署 SQL 管理系统的后端存储。

---

## 1. 文件清单

| 数据库类型 | 建表脚本 | 种子数据 | 幂等机制 |
|:---|:---|:---|:---|
| **MySQL 5.7+ / 8.0** | `init-mysql.sql` | `seed-mysql.sql` | `INSERT IGNORE` |
| **PostgreSQL 12+** | `init-postgresql.sql` | `seed-postgresql.sql` | `ON CONFLICT DO NOTHING` |
| **Oracle 12c+** | `init-oracle.sql` | `seed-oracle.sql` | `MERGE INTO` |
| **SQL Server 2016+** | `init-sqlserver.sql` | `seed-sqlserver.sql` | `IF NOT EXISTS` |
| **瀚高 HighGo V4.5+** | `init-highgo.sql` | `seed-highgo.sql` | `ON CONFLICT DO NOTHING` |
| **达梦 Dameng V8+** | `init-dameng.sql` | `seed-dameng.sql` | `MERGE INTO ... KEY` |

> **原始文件**：`init.sql` / `seed.sql` 为 MySQL 版本的早期文件，建议使用带数据库类型后缀的新版本。

> **运行时权威模式不在本目录**：应用启动时加载的是
> `sql-manager-backend/src/main/resources/sql/schema-{h2,mysql,postgresql}.sql`，
> 并支持 `APP_SCHEMA_MIGRATION_ENABLED=true` 的列级升级。本目录的 `init-*.sql`
> 是较早的精简基线，缺少 `checkpoint_time`、`last_pk_value`、`failure_code`、
> `failure_args`、`batch_interval_ms`、`execution_generation` 等列，
> 直接用作应用管理库会因缺列启动失败。部署应用管理库请以运行时模式脚本为准，
> 本目录脚本仅作结构参考。

---

## 2. 通用部署步骤

1. **选择目标数据库**，确认版本满足最低要求
2. **执行建表脚本**：`init-{dbtype}.sql`
3. **执行种子数据**：`seed-{dbtype}.sql`（首次部署必须执行，重复执行幂等安全）
4. **修改后端配置**：更新 `application.yml` 中的 JDBC 连接信息

```yaml
# application.yml 示例（以 MySQL 为例）
spring:
  datasource:
    url: jdbc:mysql://localhost:3306/sql_manager?useUnicode=true&characterEncoding=utf8mb4&serverTimezone=Asia/Shanghai
    username: root
    password: your_password
    driver-class-name: com.mysql.cj.jdbc.Driver
```

---

## 3. 各数据库部署详情

### 3.1 MySQL

**最低版本**：MySQL 5.7+（推荐 8.0+）

**部署步骤**：
```bash
mysql -u root -p < init-mysql.sql
mysql -u root -p sql_manager < seed-mysql.sql
```

**特殊说明**：
- 使用 `AUTO_INCREMENT` 自增主键
- 字符集 `utf8mb4`，排序规则 `utf8mb4_general_ci`
- 使用 `INSERT IGNORE` 实现种子数据幂等插入
- 时间字段使用 `DATETIME`，支持 `ON UPDATE CURRENT_TIMESTAMP` 自动更新
- 标识符引用使用反引号 `` ` ``

---

### 3.2 PostgreSQL

**最低版本**：PostgreSQL 12+

**部署步骤**：
```bash
psql -U postgres -d sql_manager -f init-postgresql.sql
psql -U postgres -d sql_manager -f seed-postgresql.sql
```

**特殊说明**：
- 使用 `BIGSERIAL` 自增主键（隐式创建序列）
- 使用 `CREATE OR REPLACE FUNCTION` 创建 `update_timestamp_trigger()` 触发器函数，自动更新 `update_time`
- 使用 `ON CONFLICT DO NOTHING` 实现幂等插入
- 时间字段使用 `TIMESTAMP`（无时区）
- 标识符引用使用双引号 `"`
- `TEXT` 类型替代 MySQL 的 `LONGTEXT`
- `BYTEA` 类型替代 MySQL 的 `LONGBLOB`

---

### 3.3 Oracle

**最低版本**：Oracle 12c+（支持 IDENTITY）

**部署步骤**：
```bash
sqlplus system/your_password @init-oracle.sql
sqlplus system/your_password @seed-oracle.sql
```

**特殊说明**：
- 使用 `IDENTITY(1,1)` 自增主键（Oracle 12c+ 特性）
- 使用 `COMMENT ON COLUMN` 逐列添加注释（不支持内联 COMMENT）
- 使用 `MERGE INTO ... KEY` 实现幂等插入
- 字符串类型使用 `VARCHAR2`（Oracle 标准）
- 大文本使用 `CLOB`，二进制使用 `BLOB`
- 时间字段使用 `TIMESTAMP`
- 标识符引用使用双引号 `"`
- **注意**：Oracle 表名/列名双引号内区分大小写，请保持一致

**可选配置**：
- 如需指定表空间，在建表语句后追加 `TABLESPACE your_tablespace`
- 如需指定索引表空间，在 CREATE INDEX 后追加 `TABLESPACE your_index_tablespace`

---

### 3.4 SQL Server

**最低版本**：SQL Server 2016+

**部署步骤**：
```bash
sqlcmd -S localhost -U sa -P your_password -d sql_manager -i init-sqlserver.sql
sqlcmd -S localhost -U sa -P your_password -d sql_manager -i seed-sqlserver.sql
```

**特殊说明**：
- 使用 `IDENTITY(1,1)` 自增主键
- 字符串类型使用 `NVARCHAR`（Unicode 支持）
- 大文本使用 `NVARCHAR(MAX)`，二进制使用 `VARBINARY(MAX)`
- 时间字段使用 `DATETIME2(6)`（高精度时间戳）
- 使用 `IF NOT EXISTS (SELECT 1 FROM sys.tables ...)` 判断表是否存在
- 使用 `IF NOT EXISTS (SELECT 1 FROM ... WHERE ...)` 实现种子数据幂等插入
- 标识符引用使用方括号 `[` `]`
- 注释通过 `sp_addextendedproperty` 扩展存储过程添加
- 批处理使用 `GO` 分隔符

**可选配置**：
- 如需指定文件组，在建表语句后追加 `ON your_filegroup`
- 默认使用 `PRIMARY` 文件组

---

### 3.5 瀚高 HighGo

**最低版本**：瀚高安全数据库 V4.5+

**部署步骤**：
```bash
psql -U sysdba -d sql_manager -f init-highgo.sql
psql -U sysdba -d sql_manager -f seed-highgo.sql
```

**特殊说明**：
- 瀚高基于 PostgreSQL 内核，建表脚本与 PG 版本高度一致
- 使用 `BIGSERIAL` 自增主键
- 触发器函数复用 PG 版本的 `update_timestamp_trigger()`
- 使用 `ON CONFLICT DO NOTHING` 实现幂等插入
- **Oracle 兼容模式**：瀚高支持 Oracle 兼容模式时，可使用 `VARCHAR2` / `NUMBER` 类型
- 本脚本采用 PG 原生类型，如需 Oracle 兼容可手动调整
- 标识符引用使用双引号 `"`

---

### 3.6 达梦 Dameng

**最低版本**：达梦数据库 V8+

**部署步骤**：
```bash
# 使用 DM 管理工具或 disql 命令行
disql SYSDBA/your_password@localhost:5236
SQL> STARTINIT init-dameng.sql
SQL> STARTINIT seed-dameng.sql
```

**特殊说明**：
- 达梦高度兼容 Oracle 语法
- 使用 `IDENTITY(1,1)` 自增主键（比 Oracle SEQUENCE + TRIGGER 更简洁）
- 使用 `COMMENT ON COLUMN` 逐列添加注释
- 使用 `MERGE INTO ... KEY` 实现幂等插入
- 字符串类型使用 `VARCHAR`（达梦 VARCHAR 默认支持 Unicode）
- 大文本使用 `CLOB`
- 时间字段使用 `TIMESTAMP`
- 标识符引用使用双引号 `"`
- **注意**：达梦的 MERGE INTO 语法使用 `KEY` 关键字指定匹配列

---

## 4. 各数据库差异对照表

| 特性 | MySQL | PostgreSQL | Oracle | SQL Server | 瀚高 | 达梦 |
|:---|:---|:---|:---|:---|:---|:---|
| **自增主键** | `AUTO_INCREMENT` | `BIGSERIAL` | `IDENTITY(1,1)` | `IDENTITY(1,1)` | `BIGSERIAL` | `IDENTITY(1,1)` |
| **标识符引用** | `` `name` `` | `"name"` | `"name"` | `[name]` | `"name"` | `"name"` |
| **字符串类型** | `VARCHAR(n)` | `VARCHAR(n)` | `VARCHAR2(n)` | `NVARCHAR(n)` | `VARCHAR(n)` | `VARCHAR(n)` |
| **大文本** | `LONGTEXT` | `TEXT` | `CLOB` | `NVARCHAR(MAX)` | `TEXT` | `CLOB` |
| **二进制** | `LONGBLOB` | `BYTEA` | `BLOB` | `VARBINARY(MAX)` | `BYTEA` | `BLOB` |
| **时间类型** | `DATETIME` | `TIMESTAMP` | `TIMESTAMP` | `DATETIME2(6)` | `TIMESTAMP` | `TIMESTAMP` |
| **注释语法** | 内联 `COMMENT` | `COMMENT ON` | `COMMENT ON` | `sp_addextendedproperty` | `COMMENT ON` | `COMMENT ON` |
| **幂等插入** | `INSERT IGNORE` | `ON CONFLICT` | `MERGE INTO` | `IF NOT EXISTS` | `ON CONFLICT` | `MERGE INTO KEY` |
| **批处理** | 直接执行 | 直接执行 | 直接执行 | `GO` 分隔 | 直接执行 | 直接执行 |

---

## 5. 管理员初始化

初始化和种子脚本不会创建默认账号、默认密码或固定管理员凭据。生产部署必须通过受控流程显式创建首个管理员；应用运行时可通过 `APP_BOOTSTRAP_ENABLED=true` 配合 `INITIAL_ADMIN_USERNAME` 和 `INITIAL_ADMIN_PASSWORD` 一次性创建不存在的管理员。创建完成后应关闭 bootstrap 开关，并将凭据保存在受控秘密存储中。

---

## 6. 常见问题

### Q1: 重复执行种子数据是否安全？
**安全**。所有种子数据脚本均实现了幂等机制（见上方文件清单），重复执行不会产生重复数据。

### Q2: Oracle 环境下列表报错 "标识符无效"？
Oracle 使用双引号引用标识符时区分大小写。请确保建表脚本中的双引号内容与实际创建的对象名大小写一致（本脚本统一使用小写）。

### Q3: SQL Server 执行报错 "已存在对象"？
脚本已使用 `IF NOT EXISTS` 判断，但如果手动修改过脚本请确认判断逻辑完整。`GO` 分隔符必须在 SSMS 或 sqlcmd 中执行，不支持在某些 IDE 中直接运行。

### Q4: 瀚高 Oracle 兼容模式如何切换？
修改 `application.yml` 中的系统配置 `highgo_compat_mode`：
- `oracle_compat`：使用 Oracle 兼容类型（VARCHAR2/NUMBER）
- `pg_native`：使用 PG 原生类型（VARCHAR/INTEGER）

### Q5: 达梦 IDENTITY 与 Oracle SEQUENCE 的区别？
达梦 V8 支持 `IDENTITY(1,1)` 语法，比 Oracle 的 `SEQUENCE + TRIGGER` 方案更简洁。如需兼容 Oracle 11g 及以下版本，需改用 SEQUENCE 方案。
