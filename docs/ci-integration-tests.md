# CI 集成测试清单

[工作流](../.github/workflows/ci.yml) · [开发测试与发布](wiki/开发测试与发布.md) · [报告门禁](../scripts/ci-tests.py) · [临时库](../scripts/ci-fixture.sh) · [浏览器场景](../scripts/ci-browser.mjs)

## 基线：16 个文件，不是 16 个独立场景

以 `fee1ac8` 的 `git ls-files '*IT.java'` 为范围。默认 Maven `verify` 不代表执行了这些名称以 `IT` 结尾的测试。表中“专项”需另备所列依赖和真实执行记录；**不计入常规 CI 已验证范围**。独立入口可在对应模块使用 `mvn -B -ntp -Dtest=<类名> -DfailIfNoTests=true clean test`，但不能省略前置夹具、混用 JDK 或连接既有业务库。

| # | 类名 | 角色、依赖与覆盖范围 | 门禁 |
|---|---|---|---|
| 1 | `ManagementSchemaV4BinaryIT` | 后端入口；冻结的 v4 class 文件 `etl.previous.schema.classes`，验证旧版接受 v4、拒绝 v5 | 专项 |
| 2 | `ManagementSchemaV5BinaryIT` | 后端入口；冻结 v5 jar 与解出的类、脚本（`etl.reject.old.v5.jar`、`etl.previous.v5.*`） | 专项 |
| 3 | `ManagementSchemaV5DatabaseIT` | 后端参数化入口；旧版脚本 `etl.previous.schema.scripts`、隔离 PostgreSQL 和 MySQL 的 `ETL_METRICS_*` | 专项 |
| 4 | `ManagementSchemaV6DatabaseIT` | 后端入口；v5 二进制与脚本、指定 `ETL_REJECT_DB_ENGINE`、批次标签和独占 `metrics_test` | 专项 |
| 5 | `EtlNodeDiagnosticsInteropIT` | 后端消费者；先用 Worker `NodeDiagnosticsProtocolTest` 生成 `etl.diagnostics.wire.dir` | 专项 |
| 6 | `EtlRejectArtifactDatabaseIT` | 后端继承 `EtlRejectArtifactStoreTest` 的实库入口；指定存储批次、PG/MySQL 及隔离命名空间 | 专项 |
| 7 | `EtlRejectArtifactInteropIT` | 后端消费者；先用 Worker `RejectArtifactObservationTest` 生成 `etl.reject.wire.dir` | 专项 |
| 8 | `EtlRejectConfirmationDatabaseIT` | 后端继承 `EtlRejectConfirmationTest`；指定确认批次、`ETL_REJECT_CONFIRM_*` 及容器网络别名 | 专项 |
| 9 | `EtlRejectContentInteropIT` | 后端消费者；使用第 16 项当轮输出，按冻结快照推导并验证类型化拒绝内容 | **必跑** |
| 10 | `EtlRejectOwningResultDatabaseIT` | 后端继承 `EtlRejectOwningResultStoreTest`；独占 PG/MySQL 库、指定 owning 批次与 `ETL_METRICS_*` | 专项 |
| 11 | `EtlRejectProtocolInteropIT` | 后端消费者；先用 Worker `RejectProtocolTest` 生成 `ETL_REJECT_PROTOCOL_WIRE_DIR` | 专项 |
| 12 | `EtlRejectRuntimeServiceIT` | 后端入口；Linux 原生 POSIX、Java 8 父进程与同轮 Java 21 子进程，两方法覆盖成功、失败与同根复用 | **必跑** |
| 13 | `EtlRejectSnapshotInteropIT` | 后端消费者；先用 Worker `RejectSnapshotPlanTest` 生成 `ETL_REJECT_SNAPSHOT_WIRE_DIR` | 专项 |
| 14 | `R9QueryWorkerIT` | 后端入口；仅空白 PG16 `r9_fixture`、`pg_stat_statements`、Java 21 子进程和封存查询 | **必跑** |
| 15 | `JdbcDecimalRealChainIT` | Worker 参数化入口；专用 PG/MySQL 双库 `ETL_DECIMAL_*`，验证精度、边界与回滚，不证明父进程确认 | 专项 |
| 16 | `RejectContentProducerIT` | Worker 配套生产者；先写本轮空目录 `ETL_REJECT_CONTENT_WIRE_DIR`，再交给第 9 项；内存生成不等于物理发布 | **必跑** |

## 之后新增的实库 IT

| 类名 | 入口与依赖 | 门禁 |
|---|---|---|
| `EtlJdbcRejectReplayIT` | 后端入口；独立 PG16 `df28_it`，验证 Java 21 Worker 物理拒绝、选行重放、重复请求幂等和不支持路径 | **必跑** |

## 其余新增入口：18 个手动专项

按两个模块 `src/test/java` 下的 `*IT.java` 逐文件核对，共 **35 个类**（后端 32、Worker 3）。只有前两表标为“必跑”的 5 个类由默认工作流 `interop` 显式选择，其余 30 个是手动专项。清单描述运行条件和断言范围，不是执行记录。下表只有跨版本回放第 2 步的测试类位于 Worker 模块，其他 17 个类均在后端。沿用上面的 Maven 入口，跨版本回放必须按方法分步执行。

### 下表参数约定

- **PG**：环境变量 `DF28_PG_CONTAINER`、`DF28_PG_PORT`、`DF28_PG_DATABASE`、`DF28_PG_USER`、`DF28_PG_PASSWORD`。**MySQL**：`DF28_MYSQL_CONTAINER`、`DF28_MYSQL_PORT`、`DF28_MYSQL_DATABASE`、`DF28_MYSQL_USER`、`DF28_MYSQL_PASSWORD`。双库表示两组都要提供。
- 下表的实库专项只用本轮新建的 `df28-` 前缀容器、回环随机五位高端口与专用临时账号。除断点专项自行建库外，入口库必须是全新 `df28_it`。只给本项所需建表、建 schema 等权限；启动方核对容器与映射并负责整套回收，不复用现有库或单独清表。口令只运行时注入。
- **Worker 制品**：`DF28_WORKER_JAVA` 为 Java 21 可执行文件绝对路径，`DF28_WORKER_JAR` 为同轮打包的 Worker jar 绝对路径。上表新增的 JDBC 拒绝必跑项也需这两项及 **PG**（16，允许在 `public` 建表）、原生 Linux/POSIX 临时目录和 Java 8 后端。
- **A/B**：在基线、候选两份实现上使用同一测试代码，分别传 `-Ddf28.variant=baseline`、`-Ddf28.variant=candidate`，保持 JDK、JVM 资源和数据规模等条件一致，交替启动独立测试进程。标签不会切换代码版本；保留各轮原始输出和失败样本，不能凭测试通过宣称提速。

| 类名 | 隔离前置与运行参数 | 验证内容及边界 | 门禁 |
|---|---|---|---|
| `EtlFileUploadProxyIT` | 自备一次性应用、空文件根、64 MiB 限制的前置代理和测试账号；`DF28_UPLOAD_PORT` 指向代理回环高端口，`DF28_UPLOAD_FIXTURE` 以 `df28-` 开头，另需 `DF28_UPLOAD_USER`、`DF28_UPLOAD_PASSWORD` | 登录后检查定长、分块、慢传、超限、内容不符、取消和重试冲突；保留四组成功文件，重启及磁盘核对由启动方另做 | 专项 |
| `ProjectDashboardPerfIT` | A/B；临时回环 Tomcat、独立 H2 池，测试内创建 | 比较项目列表首页单次及并发刷新、SQL 次数和响应；不测登录、其他仪表盘接口或浏览器渲染 | 专项 |
| `MySqlDateTimeCheckpointIT` | MySQL 仅取 `DF28_MYSQL_CONTAINER`、`DF28_MYSQL_PORT`、`DF28_MYSQL_USER`、`DF28_MYSQL_PASSWORD`；需 Docker CLI 可检查容器、建库及连接锁权限，自建随机库，不传库名或 URL | 两个不同时区的 JVM 先提交再续跑，复核 `DATETIME(6)` 主键与持久断点无重漏；不代表所有类型或异常断电恢复 | 专项 |
| `SamplingPhysicalNamesPgIT` | PG 12+，两条独立连接，建 schema 和表后各自回滚 | 验证带引号、大小写不同的 schema、表和键分别匹配；非性能测试 | 专项 |
| `SamplingValidatorMySqlIT` | A/B + MySQL 8，容器名后缀仅用字母、数字、下划线或连字符；随机新表，独立源、目标会话 | 比较数字键及文本键的绑定查询、结果差异与模拟延迟；只计 `validate()`，首次会话不是冷启动数据库 | 专项 |
| `PgPerformanceIT` | A/B + PG 16，新建随机 schema；另传 `-Ddf28.revision=<版本标签>`，用相同 `-DargLine` 固定资源，按 ABBA 顺序运行 | 比较采样与宽表 CSV/JSON 导出，含边界、跨 schema、取消；每轮在下次 `clean` 前保存 `target/df28-perf/*.jsonl`，首次使用不等于系统或数据库冷启动 | 专项 |
| `BacklogPerformanceIT` | A/B；每轮新建 H2，固定时钟、测试投递端 | 比较依赖积压、终态入队、重建服务后的分发与重试；不启动 Worker，不测真实调度延迟或外部送达 | 专项 |
| `EtlMysqlRejectIdentityIT` | MySQL 8，临时 H2 管理库与新建 InnoDB 表；仅改变测试连接的会话模式 | 真实回放写入连接未启用 `NO_AUTO_VALUE_ON_ZERO` 时拒绝且零写入，启用时保留零主键；不覆盖 Worker、物理拒绝或回执链 | 专项 |
| `EtlReconcileNamespaceIT` | PG 16 和 MySQL 8 双库；能新建临时 schema 或数据库及主键表 | 用看似相同的默认库或小写表作反例，核对冻结 catalog、schema 与物理表；不执行修复 | 专项 |
| `CrossDatabaseDagIT` | PG 16 和 MySQL 8 双库 + Worker 制品，H2 管理库；两个外部库均允许建测试表、确认物理实例标识 | 两侧映射后按键关联并分流、同源分叉再纵向追加；核对重复次数、目标逐行结果、同名表和各自回执；不等于跨库原子提交 | 专项 |
| `EtlTargetCreationIT` | 同上，使用隔离的 `df28_it`；账号需有建表权限，运行前检查专用实例 | 交换发布前确认和运行前自动建表，验证预检零写、按节点主键顺序、已有数据与索引不变、两端提交回执。DDL 不随数据事务回滚 | 专项 |
| `EtlPublishedReplayIT` | 跨版本回放第 1、3 步：后端基线 `#publish` 生成快照，Worker 回放后再由待验后端 `#readWire` 读取；参数见下 | 冻结普通和质量拒绝两类快照，校验控制帧顺序、终态及未协商拒绝能力时的失败；不访问真实 JDBC 目标 | 专项 |
| `PublishedReplayIT` | 跨版本回放第 2 步：Worker（JDK 21）`#replay`，读基线快照，写独立协议输出；参数见下 | 验证快照与握手、拒绝能力协商和降级反例，生成两份 NDJSON；主产物和拒绝产物均为内存输出，不代替物理发布 | 专项 |
| `RejectPagePerformanceIT` | A/B；含 JFR 的 JDK、原生 Linux/POSIX、`/proc/self/fd`、独立 H2 和私有文件 | 对比已确认拒绝产物的首页、候选游标页及逻辑读取量；只跑 `#calibrate` 不算实测，Jackson 首次写出不是 HTTP 首字节 | 专项 |
| `ScheduledRunAlertIT` | PG 16 + Worker 制品；专用角色须为 `df28_owner`，可建角色、在 `public` 建表并授权执行 `pg_control_system()`；H2 管理库和回环 webhook | 两条调度与手动失败按各自规则投递，验证恢复回滚、重扫不重发；显式触发扫描，不测公网通知或后台周期 | 专项 |
| `SchemaGovernancePostgresIT` | PG 12+，单事务创建随机 schema 和普通表，结束回滚 | 双向复比类型与可空性、精确对象选择及 NULL 阻断；非生产结构迁移 | 专项 |
| `DataForgeHistoryExpiryIT` | PG 和 MySQL 双库均需 `CREATE DATABASE`；各自在新随机库中初始化独占管理锁，历史和审计用会话临时表 | 验证锁竞争者不得删除、持有者分批清理和幂等、审计不变；不清除管理归属，不测定时器 | 专项 |
| `DataForgeWorkbenchIT` | PG 和 MySQL 双库；可创建随机 schema（MySQL 需建库权限）、普通表和临时表，驱动每次查询新建连接 | 验证 schema 选择、列名、查询与导出行数限制、历史及审计隐私；数据源注册和连接供应使用测试替身，不覆盖浏览器 | 专项 |

跨版本回放各步用 `-Dtest=<类名>#<方法>` 单独选择，不能直接跑整类。第 1 步传 `-Detl.replay.fixtures=<快照绝对路径>`，第 2、3 步传同一参数并加 `-Detl.replay.wire=<协议绝对路径>`。两处目录须不同、父目录已存在，首次写入前目录本身必须不存在。保留基线快照不变，换 Worker 构建时另选新的协议目录；不能让候选重新生成快照来证明向后兼容。

## 自动判据与隔离范围

- **构建**：JDK 8 后端、JDK 21 Worker 各 `clean verify`。每个 Surefire XML 都须实际执行用例；每个 TXT 都须有同目录同套件 XML 和唯一的 `Tests run` 汇总，四项计数逐一相等，仅按 XML 计数。即使 A 有通过用例，B 只剩 TXT 也必须失败；允许只生成 XML。Node 清单仅核对报告完整性和汇总，Linux 流水线另以 `ci-tests.py` 强制核对每个 XML 中的方法及跳过项。常规套件仅放行脚本列名的两条可选厂商驱动和六条不适用宿主分支（Windows ACL、缺失原生身份、非 POSIX）。显式 IT 不放行任何跳过。前端用 Node.js 24 LTS，Vitest 一次执行同时写标准输出与独占 JSON；每个测试文件均须有通过的用例，文件明细、用例总数和通过数必须一致且非零。嵌套 `describe` 会计为套件，套件数不得少于文件数，套件汇总不得有失败或跳过。
- **互操作**：仅使用同一 Actions run 的 Worker 制品，按清单复核提交与 SHA-256。`interop` 先执行 JDK 21 生产者，再用 JDK 8 显式运行四个后端 IT 类；六个指定方法各成功一次，且日志同时出现 `R9_EVIDENCE` 和 `DF28_JDBC_REJECT_EVIDENCE` 指定终态。两套 PG16 只发布至回环随机高端口，互不共享数据。物理拒绝要求四个独立运行读回、三次成功和一次阈值失败、主产物与拒绝确认文件、拒绝行数和内容 SHA-256、子进程终态与锁均匹配。只上传 `interop-evidence` 汇总和脱敏标志，不上传数据库、原始日志、快照或拒绝记录。
- **浏览器**：`browser` 使用同轮后端 jar、前端 dist、第三个一次性 PG16 管理库。确认新库无业务表、其他会话及预备事务后只为这个新库执行一次离线 owner 初始化；`GUARDED`、真实登录和只限这次启动的建表/管理员引导均保留。不接受外部 JDBC URL，不执行 `clear`，不是部署或常驻启动模板。使用 runner 的 Chrome 和 [Playwright Core](https://github.com/microsoft/playwright) 1.56.1（从官方 npm 地址获取并锁定 SHA-512，隔离解包，不写项目依赖）。匿名深链必须转登录；表单提交、列表、建草稿、刷新复读逐项核对路由、HTTP、业务码与页面文本。草稿截图后，[工作台检查](../scripts/ci-workbench.mjs) 在 1280×600、390×640、320×480 下检查快捷跳转焦点、作业表格的 Tab 顺序、键盘选中调度页、展开重试后的表单滚动和确认按钮命中，随后关闭弹窗。窄屏作业表须有本地化名称、可见滚动条和焦点框，方向键能滚动，桌面无溢出时 Tab 从表头进入首行。调度列表和可选作业请求须同时通过 HTTP、业务码和记录检查。调度列表须返回新库第一页（每页 20 条，总数 0），作业选项请求每页 100 条，且本轮草稿须出现在表单选项中。页面异常或控制台错误会使检查失败。摘要 `uiChecks` 必须包含这三个视口，`passed` 仍统计登录建草稿复读场景。只上传 `browser-evidence` 的截图和摘要，不包含表单输入和响应体。此场景不代替发布、调度或全浏览器兼容性测试。
- **失败边界**：进程退出码、缺报告、零执行、失败、意外跳过、指定方法遗漏或重复、制品身份不符、缺证据、浏览器/数据库未就绪任一项失败即阻断。独占容器按本轮返回的 ID 回收，服务仅回收本轮 PID；作业使用临时托管 runner。若工件上传失败，不以控制台成功标志代替。

离线工具自检：`python3 -B scripts/ci-tests.py self-test`、`node scripts/ci-artifact-manifest.mjs --self-test`、`node --check scripts/ci-browser.mjs`、`bash -n scripts/ci-fixture.sh`。这些命令只覆盖量具或语法；判定远端执行，必须核对 Actions run、相同提交的清单和实际上传的证据。
