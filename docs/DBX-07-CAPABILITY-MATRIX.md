# DBX-07 能力标签与验收矩阵（2026-12-13）

> 本文只记录**真实证据**。`RESEARCHED` = 产品已登记但未完成真实实例验收，不能对外写“已支持”。
> 级别定义沿用 `docs/research/database-support-expansion/research.md` §5。
> 判定口径：L0 = 只读查询；L1 = 连接 + 元数据 + 目标 DDL 在真实实例上可执行；L2 = 数据迁移 + 独立读回校验；L3 = 断点续传/增量/并发等完整迁移能力。

## 1. 现有 6 类

| 产品 | 连接/元数据 | 结构迁移 | 数据迁移 | 校验/恢复 | 当前标签 |
|---|---|---|---|---|---|
| MYSQL | 已验证（历史 ETL 真实库） | 已验证 | 已验证 | 部分 | L3（历史） |
| POSTGRESQL | 已验证（历史 ETL 真实库） | 已验证 | 已验证 | 部分 | L3（历史） |
| HIGHGO | 代码/专用适配 | 代码 | 未真实验收 | 未验收 | L1（代码） |
| DAMENG | 代码/专用适配 | 代码 | 未真实验收 | 未验收 | L1（代码） |
| ORACLE | 代码 | 无目标 DDL | 未真实验收 | 未验收 | L1（代码，仅源） |
| SQLSERVER | 代码 | 代码 | 未真实验收 | 未验收 | L1（代码） |

## 2. DBX-01 PG 族

| 产品 | 代码路径 | 真实实例 | 当前标签 |
|---|---|---|---|
| POLARDB_PG | URL/驱动、PG 族元数据/DDL 别名 | PolarDB PG 17.11 连接、读元数据、执行生成 DDL | **L1** |
| KINGBASE | 专用 `KingbaseMetadataExtractor` + `KingbaseDDLGenerator`；URL 加 `preferQueryMode=simple` | KingbaseES V008R003C002B0320 连接/元数据/DDL/复制行/回读 | **L1** |
| OPENGAUSS | URL/驱动、PG 族别名；openGauss JDBC jar | openGauss 5.0.0 连接/元数据/DDL | **L1** |
| ANTDB | URL/驱动、PG 族别名；`AntDbMetadataExtractor`（仅 JDBC 标准接口，不猜 `pg_catalog`） | 无（无公开实例/安装包） | RESEARCHED；驱动可导入 |

## 3. DBX-02 MySQL/Oracle 族

| 产品 | 代码路径 | 真实实例 | 当前标签 |
|---|---|---|---|
| TIDB | URL/驱动、MySQL 族别名 | TiDB v7.5.1 连接/元数据/DDL | **L1** |
| OCEANBASE | URL/驱动、MySQL 族别名、元数据/DDL/逐行复制 | OceanBase CE 4.4.2.1（`dbx-oceanbase`，12881）连接/元数据/DDL/复制均通过 | **L1**（4.4.2.1） |
| GBASE8A | URL/驱动、MySQL 族别名；`GBase8aMetadataExtractor`（仅 JDBC 标准接口） | 无公开镜像 | RESEARCHED；驱动可导入 |
| GBASE8S | 仅目录；`GBase8sMetadataExtractor`（Informix 系，仅 JDBC 标准接口） | 无 | RESEARCHED；驱动可导入，目标 DDL 未开启 |
| OSCAR | URL/驱动、Oracle 族元数据别名；`OscarMetadataExtractor`（仅 JDBC 标准接口） | 无 | RESEARCHED（无目标 DDL）；驱动可导入 |

## 4. DBX-03 分析型数仓

| 产品 | 代码路径 | 真实实例 | 当前标签 | 明确不支持 |
|---|---|---|---|---|
| STARROCKS | 专用 `StarRocksMetadataExtractor` + `StarRocksDDLGenerator` | StarRocks 3.2.16：连接/元数据/OLAP DDL/复制行/回读 | **L1** | 二级索引迁移、多语句事务、跨表原子性 |
| DORIS | 专用 `DorisMetadataExtractor` + `DorisDDLGenerator` | Doris 2.1.8（FE+BE）：连接/元数据/OLAP DDL/复制行/回读 | **L1** | 二级索引迁移、多语句事务、跨表原子性、`PRIMARY KEY` 表模型（产品不存在） |
| CLICKHOUSE | 专用 `ClickHouseMetadataExtractor` + `ClickHouseDDLGenerator`；`clickhouse-jdbc:0.4.6:all` | ClickHouse 23.8.16.16：连接/元数据/MergeTree DDL/复制行/可空类型回读 | **L1** | 唯一约束（排序键允许重复）、多语句事务、数据跳过索引迁移 |
| TRINO | `TrinoMetadataExtractor`（catalog 取自连接）+ `trino-jdbc` | Trino 435：连接/查询/元数据 | **L1（只读源）** | 目标 DDL（联邦引擎，不是存储） |
| GREENPLUM | URL/驱动、PG 族元数据/DDL 别名 | Greenplum Database 4.3.7.1（见 §4.2）：连接/元数据/DDL | **L1** | 依赖 PG 族别名；分布键等 Greenplum 专有语法未独立建模 |
| HIVE | 专用 `HiveMetadataExtractor`（兼容 `IS_AUTO_INCREMENT` 标签）+ `HiveDDLGenerator`（`STORED AS ORC`）；驱动**不进应用类路径**，由 `HiveDriverClassLoader` 从 `target/hive-driver/` 隔离加载 | Apache Hive 4.0.0：连接/元数据/ORC DDL/复制行/回读 | **L1** | 二级索引（Hive 3 已移除）、事务、主键强制（`DISABLE NOVALIDATE` 仅信息性）、`TEXT`/`BLOB`/`DATETIME`/`JSON` 类型；**部署必须提供驱动目录**（`-Dsqlmanager.hive.driverDir` 或 `SQLMANAGER_HIVE_DRIVER_DIR`），否则连接报 `SQLException` 而非静默降级 |

## 4.1 DBX-05 非关系型（2026-12-13 §4.4 限制解除后全部真实验证）

> §4.4 原限制：非关系型不得沿用"行数 + 单列主键集合 + 前 N 行抽样"的关系型校验口径，未定义指纹/键空间/抽样前只允许 L0/L1。
> 现已为每个产品定义独立 `NonRelationalConnector` 契约与 `describeCapabilities()`，均有真实实例证据。

| 产品 | 代码路径 | 真实实例 | 当前标签 | 键空间 / 指纹 / 抽样 | 明确不支持 |
|---|---|---|---|---|---|
| MONGODB | `MongoConnector`（官方 `mongodb-driver-sync 4.11.2`） | MongoDB **7.0.50**（27018）：连接/库/集合/字段抽样/`createCollection`/文档复制/回读 2 条 | **L2** | database+collection / documentCount+有序 `_id` 哈希前 N / 前 100 文档字段并集 | 跨文档事务需副本集；嵌套文档需映射策略 |
| ELASTICSEARCH | `ElasticsearchConnector`（REST `_cat/indices`/`_mapping`/`_bulk`） | Elasticsearch **8.11.0**（19200）：连接/索引/mapping/`PUT` 建索引/`_bulk` 复制/`_count`=2 回读 | **L2** | index / docCount+有序 `_id` 哈希 / `_search size=1000` 的 mapping 并集 | 无事务；near-real-time refresh |
| NEO4J | `Neo4jConnector`（官方 bolt 驱动 4.4.11） | Neo4j **5.26.35**（17687）：连接/数据库/label/属性类型/`CREATE CONSTRAINT`/Cypher 复制/节点回读 | **L2** | database+label / nodeCount+有序属性键哈希 / 前 100 节点属性并集 | 关系映射需显式规则；重复执行会重复建节点（copyData 是 append 语义） |
| HBASE | `HBaseConnector`（HBase REST / Stargate） | Apache HBase **2.1.3**（18088 REST）：连接/namespace/表/列族/`create`/单行 `PUT`/CellSet 回读 2 行 | **L1** | namespace+table+rowkey+列族 / 有序 rowkey 哈希 / 前 N 行列并集 | 无二级索引（除非 Phoenix）、无跨行事务；REST 的 `column`/`$` 必须保持 base64 |
| INFLUXDB | `InfluxDbConnector`（HTTP `/api/v2` + InfluxQL） | InfluxDB **2.7.12**（18086）：连接/bucket/measurement/field keys/行复制/flux 回读 `12.34`/`56.78` | **L1** | bucket+measurement+tag set / 首末时间戳+series 基数 / `SHOW FIELD KEYS` + 首 N 点 | 无事务；同 timestamp+tags 覆盖写；measurement 隐式创建 |
| CASSANDRA | 专用 `CassandraMetadataExtractor`（读 `system_schema`）+ `CassandraDDLGenerator`；`cassandra-jdbc-wrapper:4.14.0` | Cassandra 4.1.12：连接/元数据/CQL DDL/逐行复制/回读 | **L1** | keyspace+table+分区/聚类键 / 有序主键哈希 / 前 N 行 | JOIN、跨分区事务、`INSERT ... SELECT`、二级索引迁移、`varchar(n)`/`decimal(p,s)`/`NOT NULL` |
| TDENGINE | 专用 `TDengineMetadataExtractor`（读 `information_schema.ins_tables/ins_columns`）+ `TDengineDDLGenerator`；`taos-jdbcdriver:3.4.0`（REST） | TDengine 3.3.0.0：连接/元数据/DDL/复制行/回读 | **L1** | database+超级表/子表 / 时间范围+标签集 / 首 N 点 | `DECIMAL`/`NOT NULL`/`COMMENT`、无符号整型、事务；首列必须 `TIMESTAMP`；时区需 JVM 与服务端一致 |

## 4.2 DBX-03 补充：Greenplum 真实 L1（2026-12-13）

| 产品 | 代码路径 | 真实实例 | 当前标签 | 说明 |
|---|---|---|---|---|
| GREENPLUM | URL/驱动、PG 族元数据/DDL 别名 | **Greenplum Database 4.3.7.1**（build 1，PG 8.2.15 内核，15433）：连接/元数据/DDL | **L1** | 镜像 `datagrip/greenplum` 为 2016 年构建，需宿主机内核 `vsyscall=emulate` 才能运行；已实测 `2/2 segment` 启动、`DBX_METADATA_OK columns=4 pk=1`、`DBX_DDL_OK ddlLength=148` |

## 5. DBX-04/05 仍未完成

- **Spark SQL**：`apache/spark:3.5.3` Thrift Server 真实启动，容器内 beeline 已验证 `select 1` / `CREATE TABLE ... USING ORC` / `INSERT` / `COUNT`；但**应用内 `hive-jdbc 4.0.0` 与服务端 `HIVE_CLI_SERVICE_PROTOCOL_V10` 不兼容**（`Server returned a null default fetch size`，URL 参数与连接属性三种写法均失败）→ 不计入 L1，需 hive-jdbc 3.1.x 客户端。
- **云数仓**仍缺凭据与网络：MaxCompute/Hologres/Snowflake/BigQuery/Redshift/Databricks。
- **AntDB / GBase 8a / GBase 8s / 神通 OSCAR**：Docker Hub registry API 返回 401/404（镜像不存在），无公开下载渠道，不是白名单问题。
- 非关系型 **worker 侧数据迁移**仍只接受 MYSQL/POSTGRESQL 方言；L1/L2 指连接/元数据/DDL/单次复制，不等于 ETL 全链路。

## 6. 与 UI 的关系

`sql-manager-frontend/src/constants/index.js`：

- `DB_TYPES` 28 项：MYSQL、ORACLE、POSTGRESQL、HIGHGO、DAMENG、SQLSERVER、KINGBASE、OPENGAUSS、ANTDB、POLARDB_PG、OCEANBASE、TIDB、GBASE8A、OSCAR、GREENPLUM、DORIS、STARROCKS、HOLOGRES、CLICKHOUSE、TRINO、HIVE、CASSANDRA、TDENGINE、MONGODB、ELASTICSEARCH、HBASE、NEO4J、INFLUXDB。
- `DB_TYPE_MESSAGE_KEYS` 与 `DB_DEFAULT_PORTS` 覆盖全部 28 项。
- `DB_CAPABILITY` 按产品标注 `level`（L1/L2/L3）与 `status`（VERIFIED/RESEARCHED）；`SourceList.vue` 在类型列旁渲染 `L1 · 已验证` / `L2 · 已验证` / `L1 · 未验证` 标签，未验证项不得显示成已支持。
- 中英 i18n 键一致（`npm run check:i18n` EXIT=0），`npm run lint` 0 warning。

**能力标签已实现**（`DB_CAPABILITY` + `SourceList.vue`），但仍需注意：上表 L1 只代表连接/元数据/DDL，不等于“已支持完整迁移”；ETL worker 数据迁移仍只接受 MYSQL / POSTGRESQL 方言。

## 7. Hive 的部署前提（与其他产品不同）

Hive 是唯一需要额外部署步骤的产品：

1. 构建时 `mvn prepare-package` 会把 `hive-jdbc-4.0.0-standalone.jar`、`hadoop-common-3.3.6.jar` 与 **`commons-collections-3.2.2.jar`** 下载到 `sql-manager-backend/target/hive-driver/`。第三个是必需的：Hive 4.0.0 引用 `org.apache.commons.collections.map.UnmodifiableMap`（3.x 包名），而应用类路径上只有 `commons-collections4`（`org.apache.commons.collections4.*`，包名不同、不兼容）。缺它时真实连接报 `Hive 驱动加载失败: org/apache/commons/collections/map/UnmodifiableMap`。
2. 运行期 `HiveDriverClassLoader` 以 child-first 方式从该目录加载驱动；`java.sql.Connection` 等 JDBC 类型仍由父加载器提供。`CHILD_FIRST_PREFIXES` 含 `"org.apache.commons.collections."`（**带尾点**，避免误伤 `collections4`）。
3. 若驱动目录不存在或为空，`JdbcUtil.getConnection` 会抛 `SQLException`（已在 `HiveDriverIsolationTest` 中固定，该测试 7 项，含“collections 3.x 必须来自隔离目录”与“collections 3.x 不得在应用类路径”两条断言），不会静默回退到应用类路径。
4. 生产部署需把该目录随包分发或挂载，并用 `-Dsqlmanager.hive.driverDir=` / `SQLMANAGER_HIVE_DRIVER_DIR` 指向它。

原因见 `docs/DBX-06-DRIVER-MATRIX.md` §2.1：standalone 包捆绑了 461 个 `spring-core` 类、38 个 `slf4j` 类等，直接放入应用类路径会让 175 个后端测试失败。
