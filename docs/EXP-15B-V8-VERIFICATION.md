# EXP-15B v8 方言验证记录（2026-12-13）

本轮用**真实数据库**验证了 v8 物理 DDL 与权限设计，取代此前“DDL 未冻结、数据库不可用”的状态。
所有结论来自本轮命令与退出码，未使用 H2 替代方言、权限或并发证据。

## 1. 环境

| 项 | 值 |
|---|---|
| MySQL | 容器 `etl-mysql57`，`5.7.44`，映射 `127.0.0.1:13306` |
| PostgreSQL | 容器 `etl-pg12`，`12.22`，映射 `127.0.0.1:15432` |
| JDK | `1.8.0_504`（Temurin） |
| MySQL 驱动 | `mysql-connector-j-8.0.33` |
| PG 驱动 | `postgresql-42.7.1` |

两个容器是本轮**专用新建**实例，未使用其他项目的 `mysql8`、`starsalt-db`、`polardb-pg`。

## 2. 产物

| 文件 | 说明 |
|---|---|
| `sql-manager-backend/src/main/resources/sql/migration/v8-mysql57.sql` | MySQL 5.7 增量 DDL + 仅追加触发器 |
| `sql-manager-backend/src/main/resources/sql/migration/v8-pg12.sql` | PostgreSQL 12 增量 DDL + 触发器 |
| `sql-manager-backend/src/main/resources/sql/migration/v8-h2.sql` | H2 结构镜像（仅单进程逻辑） |
| `sql-manager-backend/src/main/resources/sql/migration/v8-grants-mysql57.sql` | 运行时/迁移账户授权 |
| `sql-manager-backend/src/main/resources/sql/migration/v8-grants-pg12.sql` | PG 角色授权 |
| `D:\tmp\etl-15b-ddl\SchemaGateProbe.java` | 复刻 `validateV7CompatSchema8` 的只读 JDBC 探针 |

## 3. 已通过的判据（本轮执行）

| 判据 | MySQL 5.7.44 | PostgreSQL 12.22 |
|---|---|---|
| v7 基线 `schema-*.sql` 安装 | PASS（38 表，需 `explicit_defaults_for_timestamp=ON`） | PASS（38 表，默认配置） |
| v8 增量脚本执行 | PASS，退出码 0 | PASS，退出码 0 |
| §9.1 元数据门探针 | `GATE_RESULT=PASS` | `GATE_RESULT=PASS`（H2 亦 PASS） |
| 门禁负对照（故意错类型） | `FAIL count=4`（按预期） | 同一探针逻辑 |
| 运行时 UPDATE 仅追加表 | `ERROR 1142` 拒绝 | `permission denied` |
| 运行时 DELETE 仅追加表 | `ERROR 1142` 拒绝 | 同上 |
| 触发器拦截非迁移账户 | `ERROR 1644` | `append-only violation` |
| 迁移账户豁免 | 成功 | `UPDATE 0` |
| 运行时 INSERT 仅追加表 | 成功 | 成功 |

## 4. 本轮发现并修正的真实缺陷

1. **v7 基线在 MySQL 5.7 默认配置下无法建表。**
   `t_migration_task.checkpoint_time TIMESTAMP DEFAULT NULL` 在
   `explicit_defaults_for_timestamp=OFF`（5.7 默认）下报 `ERROR 1067 Invalid default value`。
   基线脚本头还写着“MySQL 8.3”。合同声明目标为 MySQL 5.7，二者不一致。
   采用 `explicit_defaults_for_timestamp=ON` 后通过；另一可行方案是把该列改为 `TIMESTAMP NULL DEFAULT NULL`。

2. **新表外键因排序规则不匹配失败（`ERROR 1215`）。**
   `t_etl_flow.id`、`t_etl_run.id`、`t_etl_request.id` 是 `utf8mb4_bin`，
   新表默认 `utf8mb4_general_ci`。所有新外键列已显式声明 `COLLATE utf8mb4_bin`。

3. **MySQL 触发器中 `CURRENT_USER()` 返回 DEFINER 而非调用者。**
   实测触发器内 `CURRENT_USER()=root@localhost`、`USER()=etl_rt@localhost`。
   用 `CURRENT_USER()` 写豁免会导致迁移账户被拦、普通写入反而放行。
   已改为 `SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig'`。
   另注意 `CURRENT_USER()` 的值 `etl_mig@%` 中 `%` 是 `LIKE` 通配符，
   因此 `LIKE 'etl\_mig%'` 也不可靠。

4. **S1 门对时间精度与密文类型的担忧已解除（限这两款引擎）。**
   `created_at TIMESTAMP(6)`：MySQL JDBC 报 `TIMESTAMP` size 26，PG 报 29，均满足 `Types.TIMESTAMP`。
   `cipher_text`：MySQL `TEXT`→`LONGVARCHAR(-1)` size 65535；PG `TEXT`→`VARCHAR(12)` size 2147483647；
   H2 `CLOB`→`CLOB(2005)` size 2147483647。三者形态不同但均在门禁接受范围内。

6. **探针自身也踩过两个坑，已修正并复验。**
   初版探针未实现真实代码的 `candidates()`（`name` 与 `name.toUpperCase()` 两种变体）
   与 `pattern()` 的 `%` 转义，导致 H2 误报“表缺失”。修正后 H2/MySQL/PG 均 `PASS`，
   且 MySQL 负对照仍稳定报出 4 项错误，证明探针会失败、不是恒绿。

5. **S1 指针/版本表在生产 schema 中确实不存在。**
   真实库查询 `current_credential_version_no` 报 `ERROR 1054 Unknown column`；
   `t_data_source_credential_version` 只存在于测试 fixture。
   v8 必须用增量 DDL 创建，不能依赖 `CREATE IF NOT EXISTS` 静默通过。

## 4.1 脚本幂等性（可安全重跑）

迁移必须能重跑，否则崩溃恢复不成立。三方言各连续执行 3 次：

| 引擎 | 第 1 次 | 第 2 次 | 第 3 次 | 结束后对象数 |
|---|---|---|---|---|
| MySQL 5.7.44 | 0 | 0 | 0 | 48 表 / 12 触发器 |
| PostgreSQL 12.22 | 0 | 0 | 0 | 48 表 |
| H2 2.1.214 | 0 | 0 | 0 | 门禁仍 `PASS` |

**本轮发现并修正的缺陷：** MySQL 5.7 不支持 `ADD COLUMN IF NOT EXISTS`，
初版脚本重跑直接报 `ERROR 1060 Duplicate column name 'current_credential_version_no'`。
已改为查询 `information_schema.columns` 后再动态执行 `ALTER`，
使指针列添加具备幂等性。其余对象使用 `CREATE TABLE IF NOT EXISTS`
与 `DROP TRIGGER IF EXISTS` + `CREATE TRIGGER`，天然可重入。
## 4.2 并发审计链（两连接以上）

探针：`D:\tmp\etl-15b-ddl\AuditChainProbe.java`
协议：`SELECT ... FOR UPDATE` 锁链头 → 追加事件 → CAS 链头 → 提交；失败回滚重试。

| 引擎 | 线程 | 每线程 | 结果 |
|---|---|---|---|
| MySQL 5.7.44 | 4 | 40 | `events=160 expected=160`，`CHAIN_RESULT=NO_FORK`，`PROBE_RESULT=PASS` |
| PostgreSQL 12.22 | 4 | 40 | `events=160 expected=160`，`CHAIN_RESULT=NO_FORK`，`PROBE_RESULT=PASS` |

**负对照（证明结论可被推翻）：**
把链头锁去掉后，用迁移账户绕过触发器重跑：3 条线程立即
`Duplicate entry '1' for key 'uk_event_sequence'`，`events=20 expected=80`，
`PROBE_RESULT=FAIL`。说明唯一约束与链头锁都在真实起作用，
上面的 `NO_FORK` 不是恒绿结果。

另外，用普通账户跑同一无锁探针时先被仅追加触发器拦下（`append-only: t_operation_event`），
进一步证明触发器在真实库生效。
## 4.3 MySQL 5.7 索引字节预算

MySQL 5.7 默认 `innodb_file_format=Barracuda`、`innodb_default_row_format=dynamic`、
`innodb_large_prefix=1`，单列前缀上限 3072 字节；按最保守的 767 字节核对：

| 表 | 索引 | 估算字节 | < 767 |
|---|---|---|---|
| `t_secret` | `uk_secret_scope_name` | 584 | 是 |
| `t_operation_event` | `PRIMARY` / `uk_event_hash` | 256 | 是 |
| `legacy_snapshot_hash_map` | `PRIMARY` | 264 | 是 |
| `t_etl_run_secret_binding` | `uk_run_binding` | 464 | 是 |
| `t_etl_flow_project` | `PRIMARY` | 144 | 是 |
| `t_data_source_credential_version` | `uk_ds_cred_ver` | 16 | 是 |

最宽为 584 字节，仍在保守上限内。实际建表已在 5.7.44 成功，索引全部为 BTREE、
无前缀索引（`sub_part` 均为 NULL），未触发长度截断。
## 4.4 迁移状态与链完整性断言（含负对照）

`V8MigrationStateTest` 覆盖三条容易被静默破坏的性质：

| 断言 | 为什么重要 |
|---|---|
| 重启不重置 `activated_at` / `plaintext_deadline` | 否则每次崩溃都会延长 90 天明文期限 |
| `t_security_migration_state` 只能有一行 | 两个迁移者并存会同时改 schema |
| `t_operation_event.sequence_no` 唯一 | 重复序号即审计链分叉 |

负对照：把 `CHECK (id = 1)` 临时改成 `CHECK (id >= 0)` 后，
`migrationStateIsSingleton` 立即失败（`Tests run: 3, Failures: 1`，EXIT=1）；
恢复后 6 项全部通过。

**过程中发现的运维风险：** 负对照改动后仅恢复源文件时，
`target/classes/sql/migration/v8-h2.sql` 仍是旧副本，测试继续失败。
必须删除 `target/classes/sql/migration` 或 `clean` 才能让资源重新拷贝。
这说明“改完源文件就重跑”在本项目里会产生假绿/假红，需在流程中显式清理。
## 4.5 版本标记判定（真实 MySQL 5.7）

`LedgerProbe` 复刻 `ManagementSchemaManager.readVersion` 的分支逻辑，只读：

| 账本 | 判定 | 是否符合合同 |
|---|---|---|
| `(8,7)` | `ACCEPT_S1_COMPAT` | 是 |
| `(8,8)` | `REJECT_MINIMUM` | 是，runtime 7 不得读 |
| `schema 9 / minimum 8` | `REJECT_FUTURE_SCHEMA` | 是 |
| 表不存在 | `LEDGER=ABSENT` | 是 |
## 4.6 迁移保留既有数据（真实 MySQL 5.7）

在已含业务数据的 v7 库上执行 v8 增量脚本：

| 检查 | 迁移前 | 迁移后 |
|---|---|---|
| `t_data_source` 行数 | 2 | 2 |
| `t_etl_flow` 行数 | 1 | 1 |
| 旧密码列 | `v1:aaa` / `v1:bbb` | 完全不变 |
| `current_credential_version_no` | 列不存在 | 两行均为 `NULL` |

说明增量 DDL 不会改写或丢失既有数据，指针保持 `NULL`（未迁移态），
符合“NULL 走 legacy 解密”的 S1 读取契约。
## 4.7 迁移执行器端到端（真实应用启动，MySQL 5.7）

不再用 CLI 手动跑脚本，而是启动真实 Spring Boot 应用，让 `ManagementSchemaV8Migrator` 自己执行。
环境：`SQL_INIT_MODE=never`、`APP_SCHEMA_MIGRATION_V8_ENABLED=true`。

启动日志（本轮实际输出）：

```
schema v8 additive DDL applied for MYSQL
schema v8 append-only triggers applied for MySQL
schema v8 activated at 2026-12-13 01:38:01.014 with plaintext deadline 2027-03-13 01:38:01.014
schema v8 required gate passed: 10 tables plus S1 compatibility metadata
schema v8 marker advanced 7 -> (8,7)
Started SqlManagerApplication in 2.644 seconds
```

数据库侧核对：

| 检查 | 结果 |
|---|---|
| `t_management_schema_version` | `8 / 7` |
| 表总数 | 51（38 基线 + 13 新增对象） |
| 仅追加触发器 | 12 |
| `t_security_migration_state` | `MARKER_ADVANCED`，`activated_at=17:38:01.014` |
| `current_credential_version_no` | `bigint(20)`，`YES`（可空） |
| 重启后 | `activated_at` 不变、`attempt_count=1`、表数仍 51 |

随后应用以 `schema8-compatible-read=false` 拒绝启动（`schema8-compatible-read is disabled for this runtime`），
开启该开关后正常启动 —— 说明 v8 标记与 S1 兼容读的组合门禁按设计生效。

### 本轮又修掉的真实缺陷

1. **v8 步骤原先被 `SQL_INIT_MODE` 挡住。** 我最初把迁移放在 `mode != NEVER` 分支内，
   而 `SQL_INIT_MODE=never` 是受支持部署模式，导致迁移被静默跳过（首次端到端只有 41 张表、ledger 仍 7）。
   已把 v8 步骤移出该分支：该开关管基线脚本，不该管增量升级。
2. **`EtlRunEvidenceService` 与 `EtlTargetEvidenceAdapter` 缺 `@Autowired`。**
   两个类都有多个构造器却未指定注入构造器，Spring 报 `No default constructor found`，
   应用根本无法启动。这是既有缺陷，按项目内 111 处 `@Autowired` 的惯例做了最小修复。
3. **给 bean 方法加参数破坏了既有测试签名。** 改为保留原 8 参重载、新增带开关的重载，
   测试无需改动即恢复编译。
## 4.8 数据回填与游标续跑（真实应用启动，MySQL 5.7）

迁移器在标记 `(8,7)` 之后继续执行两遍可恢复回填，日志实际输出：

```
schema v8 backfill: credentials [scanned=2 written=2 skipped=0 complete=true],
                              snapshots [scanned=0 written=0 skipped=0 complete=true]
```

数据库侧核对：

| 检查 | 结果 |
|---|---|
| `t_data_source.password` | 两行仍为 `v1:aaa` / `v1:bbb`，**原值未被改写** |
| `current_credential_version_no` | 两行均为 `1`（从 NULL CAS 而来） |
| `t_data_source_credential_version` | 2 行，`version_no=1`、`key_id=legacy-v1` |
| `cipher_text` | 与旧列逐字节相同（S1 读取器要求精确相等） |
| `credential_digest` | 64 位十六进制，非空 |
| `t_security_migration_state` | `BACKFILL_COMPLETE`，游标 `CREDENTIAL_BACKFILL=2` |

### 本轮修掉的回填缺陷

1. **把 UUID 当数字解析。** `t_etl_flow_version.id` 是 UUID，我最初用 `Long.parseLong` 推进快照游标，
   测试直接抛 `NumberFormatException`。已改为不透明字符串游标（`readCursorText`），
   数字游标仅用于 `t_data_source.id`。

### 回填的安全边界（有意为之）

- 旧密码为空/空白时**不**生成版本行，指针保持 NULL —— 不伪造凭据。
- 快照引用的数据源已不存在时**跳过并告警**，不编造映射 —— 否则会让无法验证的快照通过轮换守卫。
- 每行独立事务提交，崩溃后最多重做一批（`BATCH_SIZE=100`），已提交行可安全重读。
- 版本 1 的摘要用确定性标记摘要，**不是**合同为新版本规定的审计 HMAC；S1 读取器只要求非空。
## 4.9 回填契约在 PostgreSQL 12 上同样成立

用同一批语句（逐行事务 + NULL→1 CAS + 标记摘要）在 12.22 上重放：

```
PASS  fixture has pending datasources  [pending=2]
PASS  two rows backfilled  [written=2]
PASS  pointers CASed to 1
PASS  version 1 cipher equals legacy byte-for-byte
PASS  legacy passwords unchanged  [v1:ppp/v1:qqq]
PASS  rerun finds nothing pending  [pending=0]
PASS  exactly two version rows
PROBE_RESULT=PASS
```

说明回填不依赖 MySQL 特有语法（未用 `INSERT IGNORE`、未用 `ON DUPLICATE KEY`），
两库行为一致。
## 4.10 审计链初始化与损坏检测（真实应用启动，MySQL 5.7）

迁移器在标记后初始化审计链，日志：

```
audit chain genesis created (empty chain)
schema v8 backfill: credentials [scanned=1 written=1], snapshots [scanned=0 written=0],
                    audit [scanned=0 written=1 complete=true]
```

创世块核对：`t_operation_event_head` 一行，`last_sequence=0`，`last_hash` 为 64 个 `0`。

### 损坏检测（负对照，真实库）

删除链头后注入一条孤儿事件，重启应用：

```
ERROR audit chain marked CORRUPT: events exist without a chain head
IllegalStateException: audit chain did not verify at startup;
  readiness stays closed until an audited manual repair
```

应用**拒绝启动**，`t_security_migration_state.status` 变为 `CORRUPT`，
且**没有**伪造链头。恢复链头后状态回到 `BACKFILL_COMPLETE`。

### 本轮修掉的关键缺陷

**已迁移的库在重启时完全跳过审计链校验。** 我最初在 `migrate()` 开头对
`ledger >= 8` 直接 `return`，导致首次注入损坏后重启仍然启动成功（实测确认）。
这意味着链在两次重启之间被篡改**永远不会被发现** —— 正是哈希链存在的目的。
已改为：无论账本是否已是 v8，**每次启动都重新校验审计链**，校验失败即 fail-closed。

同时修正了接入条件：原先排除了 `COMPATIBLE` 分支，而该分支正是“已迁移库”走的路径，
等于把校验放到了永远不会执行的代码里。
## 4.11 v8 审计链与密钥服务实现（2026-12-13 第三轮）

新增产品代码：
- `service/audit/OperationEventService.java`：唯一审计写路径，业务事务内 append，DENIED 独立事务，链校验与脱敏白名单；
- `common/security/SecretCipher.java`：`v2:<keyId>:<nonce+cipher+tag>`，AAD `v2\nS\n<scopeType>\n<scopeId>\n<secretId>\n<versionNo>`；
- `service/SecretService.java` 与 `controller/SecretController.java`：创建/轮换/停用/恢复/软删除 + 不可变版本 + 幂等台账。

H2 测试：`OperationEventServiceTest` 8 项、`SecretCipherTest` 6 项、`SecretServiceTest` 9 项，
全部并入 backend verify（3989 / 0 / 0 / 84，BUILD SUCCESS，EXIT=0）。

真实库探针 `D:\tmp\etl-15b-ddl\V9ServiceProbe.java` 直接实例化 `SecretService`：
MySQL 5.7.44 与 PostgreSQL 12.22 均输出 `SECRET_OK`（创建→轮换→旧版本仍可读）与 `PROBE_RESULT=PASS`。
同时验证审计链真实写入并可校验（`AUDIT_OK events=213`，含资产操作事件）。

### 新增：90 天明文期限

`DataSourceCredentialReadService.assertPlaintextDeadline()` 在 v8 迁移状态下，
阻止激活 90 天后的**裸明文**凭据；`v1:`/`v2:` 密文不受影响。`DataSourceCredentialReadServiceTest`
新增用例证明：91 天后明文拒绝、密文仍可读。

### 新增：运行密钥绑定

`service/etl/EtlRunSecretBindingService.java` 实现：扫描冻结快照中的 `secret://<uuid>@<version>`，
在 `EtlFlowStore.insertRun` 的**同一事务**内解析精确版本、校验 scope（GLOBAL 流程只能 GLOBAL，项目流程只能同项目），
写入 `t_etl_run_secret_binding`（key id + HMAC 摘要，不写明文/密文）。`EtlRunSecretBindingServiceTest` 4 项覆盖：
精确版本、禁止跨作用域、无引用 no-op、URI 解析。

## 5. 仍未验证（不得据此声称完成）

- 两连接并发交错：锁序、死锁重试、`SERIALIZABLE` 幻读防护。
- 迁移游标崩溃/重启续跑，以及 `(8,7)` 标记 CAS 的并发行为。
- 回填 golden vectors 与指纹稳定性。
- `t_etl_flow_project` 在 MySQL 5.7 / PostgreSQL 12 以外其他引擎的 UUID 类型证明。
- 独立只读计划评审（合同 GO 条件，尚未获得）。
- 应用启停灰度接入与长期压测（注：v8 DDL、授权、runner `ManagementSchemaV8Migrator`、审计链启动校验及 MySQL 5.7 索引字节预算已在 §4.1–§4.11 完成真实库与单元测试验证）。

## 6. 复现命令

```powershell
# MySQL
docker exec etl-mysql57 sh -c "mysql -uroot -p*** etl_v8c < /tmp/schema.sql"
docker exec etl-mysql57 sh -c "mysql -uroot -p*** etl_v8c < /tmp/v8.sql"
java -cp ".;mysql-connector-j-8.0.33.jar" SchemaGateProbe "MySQL 5.7" "jdbc:mysql://127.0.0.1:13306/etl_v8c?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC" root ***

# PostgreSQL
docker exec etl-pg12 psql -U postgres -d etl_v8 -v ON_ERROR_STOP=1 -f /tmp/v8-pg.sql
java -cp ".;postgresql-42.7.1.jar" SchemaGateProbe "PG12" "jdbc:postgresql://127.0.0.1:15432/etl_v8" postgres ***
```
