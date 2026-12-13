# DBX-06 方言族与驱动治理矩阵（2026-12-13）

> 本矩阵是代码级治理记录，不是“已支持”声明。只有对应真实产品实例完成 L1/L2 验收后，才能把
> `Verification` 从 `RESEARCHED` 提升。

## 1. 方言族

| 方言族 | 引号 | 大小写折叠 | 分页 | 时间字面量 |
|---|---|---|---|---|
| MYSQL | 反引号 | 无 | `LIMIT` | 单引号字符串 |
| POSTGRESQL | 双引号 | 纯大写→小写（KINGBASE 例外：不折叠） | `LIMIT` | `TIMESTAMP '...'` |
| ORACLE | 双引号 | 无 | `ROWNUM`（调用方） | `TO_DATE(...)` |
| SQLSERVER | 方括号 | 无 | `OFFSET/FETCH` | 单引号字符串 |
| ANSI | 双引号 | 无 | `LIMIT` | 单引号字符串 |

实现入口：`common/dialect/DatabaseDialectFamily.java`、`DatabaseProductRegistry.java`。

## 2. 产品与驱动

| 产品代码 | 族 | 驱动类 | URL scheme | 默认端口 | 目标 DDL | 数据源可创建 | 验证级别 |
|---|---|---|---|---|---|---|---|
| MYSQL | MYSQL | `com.mysql.cj.jdbc.Driver` | mysql | 3306 | 是 | 是 | L3 |
| POSTGRESQL | POSTGRESQL | `org.postgresql.Driver` | postgresql | 5432 | 是 | 是 | L3 |
| ORACLE | ORACLE | `oracle.jdbc.OracleDriver` | oracle | 1521 | 否 | 是 | L1 |
| HIGHGO | POSTGRESQL | `com.highgo.jdbc.Driver` | highgo | 5866 | 是 | 是 | L1 |
| DAMENG | ORACLE | `dm.jdbc.driver.DmDriver` | dm | 5236 | 是 | 是 | L1 |
| SQLSERVER | SQLSERVER | `com.microsoft.sqlserver.jdbc.SQLServerDriver` | sqlserver | 1433 | 是 | 是 | L1 |
| KINGBASE | POSTGRESQL | `com.kingbase8.Driver` | kingbase8 | 54321 | 是（专用生成器） | 是 | **L1**（V008R003C002B0320） |
| OPENGAUSS | POSTGRESQL | `org.postgresql.Driver` | postgresql | 8000 | 是 | 是 | **L1**（5.0.0） |
| ANTDB | POSTGRESQL | `org.postgresql.Driver` | postgresql | 5432 | 是 | 是 | RESEARCHED |
| POLARDB_PG | POSTGRESQL | `org.postgresql.Driver` | postgresql | 5432 | 是 | 是 | **L1**（PolarDB PG 17.11） |
| OCEANBASE | MYSQL | `com.oceanbase.jdbc.Driver` | oceanbase | 2881 | 是 | 是 | **L1**（Community Edition 4.4.2.1） |
| TIDB | MYSQL | `com.mysql.cj.jdbc.Driver` | mysql | 4000 | 是 | 是 | **L1**（v7.5.1） |
| GBASE8A | MYSQL | `com.gbase.jdbc.Driver` | gbase | 5258 | 是 | 是 | RESEARCHED |
| GBASE8S | ANSI | `com.gbasedbt.jdbc.Driver` | gbasedbt-sqli | 9088 | 否 | 是 | RESEARCHED |
| OSCAR | ORACLE | `com.oscar.Driver` | oscar | 2003 | 否 | 是 | RESEARCHED |
| STARROCKS | MYSQL | `com.mysql.cj.jdbc.Driver` | mysql | 9030 | 是（专用生成器） | 是 | **L1**（3.2.16） |
| CLICKHOUSE | ANSI | `com.clickhouse.jdbc.ClickHouseDriver` | clickhouse | 8123 | 是（专用生成器） | 是 | **L1**（23.8.16.16） |
| TRINO | ANSI | `io.trino.jdbc.TrinoDriver` | trino | 8080 | 否（联邦只读源） | 是 | **L1（只读源）**（435） |
| DORIS | MYSQL | `com.mysql.cj.jdbc.Driver` | mysql | 9030 | 是（专用生成器） | 是 | **L1**（2.1.8 FE+BE） |
| GREENPLUM | POSTGRESQL | `org.postgresql.Driver` | postgresql | 5432 | 是 | 是 | **L1**（Greenplum 4.3.7.1） |
| HIVE | ANSI | `org.apache.hive.jdbc.HiveDriver` | hive2 | 10000 | 是（专用生成器） | 是 | **L1**（4.0.0） |
| CASSANDRA | ANSI | `com.ing.data.cassandra.jdbc.CassandraDriver` | cassandra | 9042 | 是（专用生成器） | 是 | **L1**（4.1.12） |
| TDENGINE | ANSI | `com.taosdata.jdbc.rs.RestfulDriver` | TAOS-RS | 6041 | 是（专用生成器） | 是 | **L1**（3.3.0.0） |

DBX-04 云数仓候选（Spark SQL/MaxCompute/Hologres/Snowflake/BigQuery/Redshift/Databricks）只登记在注册表，不作为已支持；DBX-05 非关系型（MongoDB/Elasticsearch/Neo4j 已达 L2，HBase/InfluxDB 已达 L1）改由独立 `NonRelationalConnector` 契约实现，详见 `docs/DBX-07-CAPABILITY-MATRIX.md`。

### 2.1 Hive 驱动的隔离装载（必读）

Hive 是唯一不能按普通依赖引入的产品，原因与做法都有实测依据：

| 事实 | 实测数据 |
|---|---|
| 必须用 standalone 包 | 普通 `hive-jdbc:4.0.0` 不含 `org.apache.hive.service.cli.HiveSQLException`；`hive-service-rpc` 也不含（只含 `service.rpc.thrift`）→ 单独使用会 `NoClassDefFoundError` |
| standalone 包会污染应用 | jar 内捆绑 461 个 `org.springframework.core.*`、38 个 `org.slf4j.*`、119 个 `com.fasterxml.jackson.*`、1776 个 `org.eclipse.jetty.*` 类 |
| 污染的实际后果 | 放在应用类路径上：backend `mvn verify` → **4053 tests / 28 failures / 146 errors**，典型错误 `NoSuchFieldError: logger`、`Could not initialize class org.springframework.jdbc.support.SQLErrorCodesFactory` |
| `provided` scope 也不行 | surefire 默认把 `provided` 加入测试类路径，回归仍为 28/146 |
| 正确做法 | **完全不声明 Maven 依赖**：`maven-dependency-plugin:copy` 按坐标下载到 `target/hive-driver/`；运行期 `HiveDriverClassLoader`（child-first）单独加载 |
| 隔离策略 | `java.*`/`javax.*`/`java.sql.*` 走父加载器（保证 `Connection` 单一定义）；`org.apache.hive.*`/`org.apache.hadoop.*`/`org.apache.thrift.*` 等 Hive 自有包 child-first；**`org.slf4j.*`/`org.springframework.*`/`com.fasterxml.*` 必须父优先** |
| slf4j 为何不能 child-first | 实测 `LinkageError: loader constraint violation ... org.slf4j.impl.StaticLoggerBinder`：门面从 child 加载、绑定从应用加载，签名类型不一致 |
| 隔离后实测 | 应用加载 `slf4j-api-1.7.36` + `spring-core-5.3.31`；`HIVE_ON_APP_CLASSPATH=false`；真实连接输出 `DBX_CONNECTION_OK product=Apache Hive version=4.0.0`、`DBX_TABLES_OK count=6`，EXIT=0 |
| 打包产物 | `BOOT-INF/lib` 158 个 jar 中无任何 hive/hadoop jar |
| 部署要求 | 驱动目录默认为 `target/hive-driver`，可用 `-Dsqlmanager.hive.driverDir=` 或环境变量 `SQLMANAGER_HIVE_DRIVER_DIR` 指向挂载目录 |
| Hive 4.0.0 还缺 commons-collections **3.x** | 真实连接报 `Hive 驱动加载失败: org/apache/commons/collections/map/UnmodifiableMap`（隔离加载器已生效 `jars=2`，仍缺 3.x）。Hive 4.0.0 引用 `org.apache.commons.collections.*`，而应用类路径只有 `commons-collections4`（`org.apache.commons.collections4.*`，包名不同、不兼容） |
| collections 3.x 的处理 | `copy-hive-driver` 增 `commons-collections:commons-collections:3.2.2` 到 `target/hive-driver/`（**不进应用类路径**）；`HiveDriverClassLoader.CHILD_FIRST_PREFIXES` 增 `"org.apache.commons.collections."`（带尾点，不误伤 `collections4`） |
| 加入 3.x 后的打包复核 | `BOOT-INF/lib` 仍 158 个：`COLLECTIONS3_IN_JAR=0`、`COLLECTIONS4_IN_JAR=1`、`HIVE_IN_JAR=0`；`target/hive-driver/` 为 3 个 jar（`commons-collections-3.2.2` / `hadoop-common-3.3.6` / `hive-jdbc-4.0.0-standalone`） |


## 3. 已跑证据

| 证据 | 结果 |
|---|---|
| `DatabaseProductRegistryTest` | EXIT=0 |
| `DatabaseDialectAliasTest`（元数据/DDL 工厂族别名） | EXIT=0 |
| `JdbcUtilProductUrlTest` | EXIT=0 |
| `JdbcUtilOlapUrlTest`（CLICKHOUSE/TRINO/STARROCKS URL 与驱动） | EXIT=0，3 项 |
| `StarRocksDDLGeneratorTest` | EXIT=0，5 项 |
| `ClickHouseDDLGeneratorTest` | EXIT=0，6 项 |
| `KingbaseDDLGeneratorTest` | EXIT=0，4 项 |
| `DbxConnectionProbe POLARDB_PG -> PG12` | `DBX_CONNECTION_OK product=PostgreSQL version=12.22`，EXIT=0 |
| `DbxConnectionProbe TIDB -> MySQL5.7` | `DBX_CONNECTION_OK product=MySQL version=5.7.44`，EXIT=0 |
| `DbxConnectionProbe POLARDB_PG -> PolarDB PG17` | `DBX_CONNECTION_OK product=PostgreSQL version=17.11`，EXIT=0 |
| `DbxMetadataProbe POLARDB_PG -> PolarDB PG17` | `DBX_METADATA_OK columns=4 pk=1 indexes=1`，EXIT=0 |
| `DbxDdlProbe POLARDB_PG -> PolarDB PG17` | `DBX_DDL_OK ddlLength=183`，EXIT=0 |
| `DbxConnectionProbe TIDB -> TiDB v7.5.1` | `DBX_CONNECTION_OK product=MySQL version=8.0.11-TiDB-v7.5.1`，EXIT=0 |
| `DbxGenericMysqlDdlProbe TIDB -> TiDB v7.5.1` | `DBX_GENERIC_MYSQL_DDL_OK product=TIDB ddlLength=258`，EXIT=0 |
| `ObL1Probe OCEANBASE -> OceanBase CE 4.4.2.1`（`dbx-oceanbase`，12881） | `DBX_CONNECTION_OK dbType=OCEANBASE product=OceanBase version=4.4.2.1`；`DBX_METADATA_OK columns=4 pk=1 indexes=0 types=id=INT(11)(11) name=VARCHAR(64)(64) amount=DECIMAL(12,2)(12,2) created_at=DATETIME`；`DBX_DDL_OK ddlLength=215 copiedRows=2`，EXIT=0；`dbx_probe_copy` 回读 2 行值一致 |
| `DbxConnectionProbe OPENGAUSS -> openGauss 5.0.0` | `DBX_CONNECTION_OK product=PostgreSQL version=9.2.4`，EXIT=0 |
| `DbxMetadataProbe OPENGAUSS -> openGauss 5.0.0` | `DBX_METADATA_OK columns=4 pk=1 indexes=0`，EXIT=0 |
| `DbxDdlProbe OPENGAUSS -> openGauss 5.0.0` | `DBX_DDL_OK ddlLength=157`，EXIT=0 |
| `DbxKingbaseProbe -> KingbaseES V008R003C002B0320` | `DBX_METADATA_OK columns=4 pk=1 indexes=1`、`DBX_DDL_OK ddlLength=168 copiedRows=2 copyColumns=4 copyPk=1 copyIndexes=1`，EXIT=0 |
| `DbxStarRocksProbe -> StarRocks 3.2.16` | `DBX_METADATA_OK columns=2 pk=1 pkColumns=[id] tableComment=tbl comment`、`DBX_DDL_OK ddlLength=217 copiedRows=2 copyColumns=2 copyPk=1 copyComment=tbl comment`，EXIT=0 |
| `DbxClickHouseProbe -> ClickHouse 23.8.16.16` | `DBX_METADATA_OK columns=4 engine=MergeTree sortingKey=[id]`、`DBX_DDL_OK ddlLength=148 copiedRows=2`；可空表 `ddlLength=212`，`Nullable(String)`/`Nullable(Decimal(12, 2))`/`Nullable(DateTime)` 回读一致，EXIT=0 |
| `DbxTrinoProbe -> Trino 435` | `DBX_CONNECTION_OK product=Trino version=435`、`DBX_QUERY_OK rowcount=2`、`DBX_METADATA_OK columns=id:integer(10,0) name:varchar(64)(64,0) amount:decimal(12,2)(12,2) created_at:timestamp(3)(25,3)`，EXIT=0 |
| `DbxDorisProbe -> Doris 2.1.8` | `DBX_METADATA_OK columns=2 pk=1 pkColumns=[id] tableComment=uniq tbl`、`DBX_DDL_OK ddlLength=212 copiedRows=2 copyColumns=2 copyPk=1 copyComment=uniq tbl`，EXIT=0 |
| `DorisDDLGeneratorTest` | EXIT=0，6 项 |
| `HiveDDLGeneratorTest` | EXIT=0，8 项 |
| `HiveDriverIsolationTest`（驱动不得出现在应用类路径、策略断言、空目录报错、**collections 3.x 必须来自隔离目录**） | EXIT=0，**7 项**；把 `org.apache.commons.collections.` 前缀换成占位串后 **1 项 FAILURE、EXIT=1**（变异已验证） |
| `CassandraDDLGeneratorTest` | EXIT=0，7 项 |
| `TDengineDDLGeneratorTest` | EXIT=0，8 项 |
| `TDengineCatalogQueryTest`（`ins_tables` 列名白名单） | EXIT=0，5 项；把 `type` 改回 `table_type` 后 FAILURE、EXIT=1（变异已验证） |
| `DbxHiveProbe -> Apache Hive 4.0.0` | `DBX_CONNECTION_OK product=Apache Hive version=4.0.0`、`DBX_TABLES_OK count=5 containsTarget=true`、`DBX_METADATA_OK columns=4 pk=1 pkColumns=[id] tableComment=hive source table`、`DBX_DDL_OK ddlLength=265 copiedRows=2 copyColumns=4 copyPk=1 copyComment=hive source table data=1,alpha,12.34;2,beta,56.78`，EXIT=0 |
| `DbxCassandraProbe -> Cassandra 4.1.12` | `DBX_CONNECTION_OK product=Cassandra version=4.1.12 driver=4.14.0`、`DBX_TABLES_OK count=1 containsTarget=true`、`DBX_METADATA_OK columns=5 pk=2 pkColumns=[tenant, id]`、`DBX_DDL_TEXT CREATE TABLE dbx.dbx_orders_copy (... PRIMARY KEY ((tenant), id) ) WITH CLUSTERING ORDER BY (id ASC)`、`DBX_DDL_OK ddlLength=166 copiedRows=2 copyColumns=5 copyPk=2 data=1,1,alpha,12.34;1,2,beta,56.78`，EXIT=0 |
| `DbxTdengineProbe -> TDengine 3.3.0.0` | `DBX_CONNECTION_OK product=TDengine version=3.3.0.0 driver=3.4.0`、`DBX_TABLES_OK count=1 containsTarget=true`、`DBX_METADATA_OK columns=4 pk=0 types=ts=TIMESTAMP id=INT name=VARCHAR(64) amount=DOUBLE`、`DBX_DDL_TEXT CREATE TABLE \`dbx\`.\`dbx_rel_copy\` (...)`、`DBX_TDENGINE_EPOCHS 1704164645000;1704164646000`、`DBX_DDL_OK ddlLength=97 copiedRows=2 copyColumns=4`，EXIT=0 |
| `TDengine` 时区差异实测 | REST 驱动忽略 `timezone`（URL 查询参数与连接属性均无效，UTC/Asia\_Shanghai/America\_New\_York 结果完全相同）；`setTimestamp(1704164645000)` 在 UTC+8 主机上存成 `1704193445000`；把 JVM 固定为 `-Duser.timezone=UTC` 后存读均精确为 `1704164645000`，EXIT=0 |
| backend `mvn verify` | **4066 / 0 / 0 / 84**，BUILD SUCCESS，EXIT=0（基线 4022，新增 44 项）；日志 `D:\tmp\dbx-be-verify6.log` |
| **真实 HTTP 入口：登录** | `POST /sql-manager/api/auth/login` → `code=0`，token 191 字符；后端 PID 64604 独占 `127.0.0.1:18081`，本轮 jar 由本轮 `mvn verify` 生成（`JAR_MTIME_UTC` 与 `VERIFY_LOG_MTIME_UTC` 同秒） |
| **真实 HTTP 入口：HIVE**（`/sources/2`） | `/test` `code=0`「连接成功」；`/schemas` → `["default"]`；`/tables?schema=default` → `code=0` COUNT=6（含 remarks）；`/columns?table=dbx_hive` → `code=0` COUNT=4，`amount` = `DECIMAL(12,2)`（`columnSize=12`/`decimalDigits=2`/`precision=12`/`scale=2`）；`/time-fields` → `created_at` |
| **真实 HTTP 入口：TDENGINE**（`/sources/3`，3.3.0.0） | 修复前：`/tables?schema=dbx` → **82 行**，其中 36 张 `ins_*`/`perf_*` 系统表（REST 驱动忽略 schema 参数）。修复后：`/tables?schema=dbx` → `code=0` COUNT=**1**（仅 `dbx_rel`，系统表与 CHILD_TABLE 均不再泄漏）；`/columns?schema=dbx&table=dbx_rel` → `code=0` COUNT=4，`ts=TIMESTAMP`/`id=INT`/`name=VARCHAR(64)`（`columnSize=64`）/`amount=DOUBLE` |
| **真实 HTTP 入口：CASSANDRA**（`/sources/4`，4.1.12） | 修复前：`/tables?schema=dbx` → **0 行**（`DatabaseMetaData` 全空），连带 `/columns` 404。修复后：`/tables?schema=dbx` → `code=0` COUNT=**1**（`dbx_rel`）；`/columns?schema=dbx&table=dbx_rel` → `code=0` COUNT=4，`tenant`+`id` 均 `primaryKey=true`（复合主键），`amount=decimal`、`name=text` |
| **负向对照** | `GET /sources/3/columns?schema=dbx&table=no_such_table_dbx` → `code=404`「所选表不存在或不是普通表」（不是 200/500）；`GET /sources/3/no-such-endpoint` → HTTP 404，两者形态不同 |
| `DataSourceControllerMetadataTest`（`/columns` + `/tables` 提取器分支） | EXIT=0，**41 项**；禁用 `/columns` 分支 → 4 项 FAILURE、EXIT=1；禁用 `/tables` 分支 → 2 项 FAILURE、EXIT=1（两次变异均已验证） |
| `JdbcDriverStoreTest`（驱动导入/替换/重启恢复/移除/非法类名/非 JDBC 产品/超大文件/隔离策略） | EXIT=0，**13 项** |
| `JdbcDriverControllerTest`（列表/导入/移除/未知产品/空文件/缺类名/非关系型） | EXIT=0，**7 项** |
| `VendorJdbcDriverContractTest`（**真实厂商驱动**：GBase 8s 3.6.3.32 / OSCAR 4.1.152 的导入、隔离加载、`acceptsURL` 契约、模板覆盖、移除） | EXIT=0，**3 项**；未提供 JAR 时 2 项 skip、1 项仍断言 MISSING+导入提示；反向对照 `acceptsURL("jdbc:gbase8s://…")=false` 已断红过（早期内置 scheme 错误就是靠它暴露的） |
| 端到端导入探针 `DriverImportProbe`（模拟厂商驱动 `com.example.antdb.Driver` → PostgreSQL 12.22） | `BEFORE status=MISSING`、`IMPORTED status=IMPORTED sha256=c1478ee3… size=1568`、`HANDLER loader=DriverClassLoader isolated=true`、`CONNECT_OK db=etl_verify`、`VERSION=PostgreSQL 12.22`、`RESTART_CONNECT_OK ok=1`、`NEGATIVE_OK 未找到数据库驱动 com.oscar.Driver…`、`AFTER_REMOVE status=MISSING`、`PROBE_EXIT=0` |
| worker `mvn clean verify` | 3357 / 0 / 0 / 81，BUILD SUCCESS，EXIT=0（JDK 21，日志 `D:\tmp\dbx-worker-verify1.log`） |
| frontend `npm run lint` / `check:i18n` / `npm test` / `npm run build` | 0 warning / 1493 键 / **45 文件 1693 测试全通过** / `built in 4.99s`；四项均 EXIT=0 |
| **前端真实页面（浏览器实测）** | 登录 `admin` 后进入 `/sql-manager/datasource`：数据源列表 **共 3 条**，类型列渲染能力标签——`dbx-cassandra-http · Apache Cassandra · L1 · 已验证`、`dbx-tdengine-http · TDengine · L1 · 已验证`、`dbx-hive-http · Apache Hive · L1 · 已验证`；当轮实测“新增数据源”下拉为 23 项，后续 DBX-05 非关系型合入后 `DB_TYPES` 扩展为 **28 项**（新增 MONGODB/ELASTICSEARCH/HBASE/NEO4J/INFLUXDB，i18n 与单测已同步覆盖） |
| 跑 verify 的坑（已写入上文） | `spring-boot-maven-plugin:repackage` 需要把 jar 重命名为 `.original`；若后端正以 `-jar` 运行并占用该文件，会误报 BUILD FAILURE。**跑 verify 前先停后端。** |

## 4. 外部驱动导入（AntDB / GBase 8a / GBase 8s / 神通 OSCAR）

这四个产品都是闭源商业数据库，公开渠道拿不到安装包（渠道复核见 `DBX-ROUND2-20261213.md`）。**GBase 8s 与神通 OSCAR 的厂商 JDBC 驱动已从 Maven 中央仓库取得并实测契约**；AntDB / GBase 8a 的驱动仍只能从厂商官网获取。因此支持方式为「管理员导入厂商驱动」：

| 环节 | 实现 | 行为 |
|---|---|---|
| 存储 | `JdbcDriverStore` | 驱动 JAR 存到 `sqlmanager.driver-dir`（默认 `./data/jdbc-drivers`，可用 `SQLMANAGER_DRIVER_DIR` 覆盖）；每产品一个目录 + `driver.properties` 元数据；不入源码仓库、不入构建产物 |
| 校验 | 导入时 | 单文件 ≤ 64 MiB；类名必须匹配 `[A-Za-z_$][A-Za-z0-9_$.]*`；JAR 内必须存在该类且实现 `java.sql.Driver`；非 JDBC 产品（MongoDB/ES/HBase/Neo4j/InfluxDB）拒绝 |
| 加载 | `DriverClassLoader`（child-first） | `java.*`/`javax.*`/`sun.*`/`com.sun.*` 与 slf4j、logback、Spring、Jackson 一律父加载，避免驱动自带的旧版本覆盖宿主 |
| 连接 | `JdbcUtil.getConnection(ds, secret, importedDriver)` | 有导入驱动时直接调 `Driver.connect(url, props)`（绕开 `DriverManager` 的调用方类加载器校验）；无导入驱动且类不在类路径时抛 `SQLException`「请先在系统配置-驱动管理导入 …」 |
| URL | 可选 `urlTemplate` | 支持 `{host}`/`{port}`/`{database}`；留空时用产品内置规则。GBase 8s 内置为 `jdbc:gbasedbt-sqli://{host}:{port}/{database}`（厂商驱动只接受该子协议，实测 `jdbc:gbase8s://` 会被拒绝）；需要服务器名时用模板追加 `:GBASEDBTSERVER=<name>` |
| 替换/移除 | Windows 文件占用 | 已加载的 JAR 被类加载器持有，无法原地覆盖：替换时优先复用 `driver.jar`，失败则改用 `driver-<sha256前12位>.jar`；移除时先删 `driver.properties`（防重启复活）再尽力删文件，被占用则留到下次导入/重启清理 |
| 管理入口 | `GET/POST/DELETE /drivers` | 仅 `ADMIN`；前端「系统管理 → 驱动管理」（`/config/drivers`）展示每个 JDBC 产品的 `BUNDLED`/`IMPORTED`/`MISSING` 状态 |
| 元数据 | `AntDbMetadataExtractor` / `GBase8aMetadataExtractor` / `GBase8sMetadataExtractor` / `OscarMetadataExtractor` | 只用 JDBC 标准元数据接口，不猜厂商系统视图；拿到真实实例后再决定是否切换为专用采集器 |

默认驱动类名与端口（可在导入时用 `driverClass` 覆盖）：

| 产品 | 默认驱动类 | URL scheme | 默认端口 | 目标 DDL |
|---|---|---|---|---|
| ANTDB | `org.postgresql.Driver` | postgresql | 5432 | 是 |
| GBASE8A | `com.gbase.jdbc.Driver` | gbase | 5258 | 是 |
| GBASE8S | `com.gbasedbt.jdbc.Driver` | gbasedbt-sqli | 9088 | 否 |
| OSCAR | `com.oscar.Driver` | oscar | 2003 | 否 |

> [!IMPORTANT]
> 导入驱动只解决「驱动可用」，不等于「已支持迁移」。四者的 `Verification` 仍为 `RESEARCHED`，前端显示「未验证」；只有拿到真实实例跑通连接/元数据/DDL/回读后，才能升级标签。

### 4.1 已取得的厂商驱动（真实契约实测）

| 产品 | Maven 坐标 | 文件 | 驱动类 | 实测版本 | SHA-256 |
|---|---|---|---|---|---|
| GBase 8s | `com.gbasedbt:jdbc:3.6.3.32` | `gbasedbtjdbc-3.6.3.32.jar` | `com.gbasedbt.jdbc.Driver` | 3.6.3_3X2_1_377ee9（server 8.8） | `d6049f4cbe04dda26456a4d31070f140d75959dc4eb47bad95b0ef3e81b88654` |
| 神通 OSCAR | `com.shentongdata:oscarJDBC8:4.1.152` | `oscarJDBC8-4.1.152.jar` | `com.oscar.Driver` | driver 7.20 / DB 7.1 | `f53e80ec4bd1c32cd62b2bfe2f7f83b3e7608735f36c3a017f6c31263cd9b564` |

两个坐标均可在 Maven 中央仓库直接下载（`repo1.maven.org/maven2/com/gbasedbt/jdbc/`、`/com/shentongdata/oscarJDBC8/`）。驱动 JAR 属闭源厂商产物，**不入仓库**：本地放到 `vendor-jdbc-drivers/` 或设 `SQLMANAGER_VENDOR_DRIVER_DIR` 后，`VendorJdbcDriverContractTest` 才会执行（缺失时自动跳过）。

仍需厂商官网获取：

| 产品 | 下载地址 | 典型文件 | 驱动类 | URL |
|---|---|---|---|---|
| AntDB | `http://www.antdb.net/download`（文件服务器 `http://120.55.76.224/files/jdbc/`） | `AntDB-2.0.4.jre8.jar` | `org.postgresql.Driver` | `jdbc:antdb://host:port/dbname?grammar=oracle` |
| GBase 8a | `https://www.gbase.cn/download/gbase-8a?category=DRIVER_PACKAGE` | `gbase-connector-java-9.5.0.jar`（建议 ≥ 9.5.0.7） | `com.gbase.jdbc.Driver` | `jdbc:gbase://host:port/dbname?characterEncoding=utf8` |

> [!IMPORTANT]
> 导入驱动只解决「驱动可用」，不等于「已支持迁移」。四者的 `Verification` 仍为 `RESEARCHED`，前端显示「未验证」；只有拿到真实实例跑通连接/元数据/DDL/回读后，才能升级标签。

## 5. 未验证

- 真实 AntDB / GBase 8a / GBase 8s / 神通 OSCAR **实例**连接与元数据/DDL/写入（缺安装包与授权）。驱动导入链路已用模拟厂商驱动 + 真实 PostgreSQL 端到端验证；**GBase 8s 与 OSCAR 已用厂商真实驱动验证加载与 URL 契约（无实例，仅到 `acceptsURL`/连接拒绝层面）**；AntDB / GBase 8a 仍未用厂商真实驱动验过。
- DBX-04 云数仓（Spark SQL/MaxCompute/Hologres/Snowflake/BigQuery/Redshift/Databricks）缺兼容驱动（Spark 需 hive-jdbc 3.1.x）或云凭据/网络。
- DBX-05 非关系型（MongoDB/Elasticsearch/Neo4j/HBase/InfluxDB）已完成独立连接器实测，见 `DBX-07-CAPABILITY-MATRIX.md` §4.1，但尚未接入 ETL worker 编排链路。
- **TDengine 时区口径未固化**：REST 驱动没有可用的 `timezone` 参数，瞬间正确性依赖 JVM 默认时区与服务端时区一致。部署时必须保证二者相同，否则写入会整体偏移；该约束写入能力矩阵，不作为已解决。
- **Hive 主键不强制**：`CONSTRAINT ... PRIMARY KEY ... DISABLE NOVALIDATE` 只是信息性声明，重复主键插入被接受；不能当作唯一性保证。
- **Cassandra 主键分区/聚类拆分是映射决策**：首列作 partition key、其余作 clustering，不是从源库恢复的真实布局。
- ETL worker 数据迁移仍只接受 MYSQL / POSTGRESQL 方言（`EtlJdbcCompiler` 显式拒绝其他产品），因此上表 L1 只覆盖连接/元数据/DDL，不等于全链路迁移。
- `/columns` 与 `/tables` 两个端点已用 **HIVE / TDENGINE / CASSANDRA** 三个真实实例跑过真实 HTTP 入口；其余 JDBC 产品的端点路径目前由单测（`DataSourceControllerMetadataTest` 41 项）覆盖，未逐个接真实实例；DBX-05 非关系型 5 类连接器见 `DBX-07-CAPABILITY-MATRIX.md` §4.1。
- 端点回归测试里 MYSQL / POSTGRESQL 的严格 JDBC 分支未接真实实例，仅由 `DataSourceControllerMetadataTest` 断言覆盖；本机无可用 MySQL/PG 冒烟源时可作为该分支的判据。
- 驱动许可与分发；达梦等驱动不随构建分发。
