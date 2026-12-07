# ETL 能力补全调研

调研时间为 2026-12-07，依据三个项目官方仓库的固定提交以及本项目当时的工作区源码。优先补齐 STRING / NUMBER 在 JDBC_SOURCE、HTTP_SOURCE 和 FILE_SINK 单源线性组合中的能力声明，能够复用当前 typed runtime。其它独立差距集中在有资源预算的状态算子、节点数据预览、节点诊断与计量、中断后的结果核对。

本轮为只读设计调研。未修改项目源码，未启动服务或执行构建，未安装这三个项目，未复制开源实现。结论用于本项目后续实现取舍，最终正确性仍由本项目测试和真实流程验收确定。来源元数据、读取时间、内容哈希、相关行号和本地证据见同目录 `sources.json`。

## 固定来源与许可

| 项目 | 本轮固定提交 | GitHub latest release API 观察 | 许可依据 |
| --- | --- | --- | --- |
| Apache SeaTunnel | `cdf794f5da5867760db0d2efe0253fb023b6e5db`，默认分支 dev | `3.1.0`，2026-11-17 发布 | 根 LICENSE 声明 Apache-2.0 |
| Apache Hop | `67e2ab2780581b3b806c8231ca2dc981b7f2cf87`，默认分支 main | `2.20.0-rc1`，2026-10-27 发布。API 的 prerelease 字段为 false，但标签含 rc，按候选版本记录 | 根 LICENSE 声明 Apache-2.0 |
| Alibaba DataX | `6018cd1423eb39750f2c4371a3731baf74e951fc`，默认分支 master | `datax_v202309`，2023-09-13 发布 | 根 license.txt 第 3 行声明 Apache-2.0。GitHub API 的 NOASSERTION 为未识别结果 |

本轮能力结论以表中固定提交为准。latest release 标签仅记录发布状态，固定提交中新出现的能力不能直接归入该 release。[SeaTunnel latest release API](https://api.github.com/repos/apache/seatunnel/releases/latest) · [Hop latest release API](https://api.github.com/repos/apache/hop/releases/latest) · [DataX latest release API](https://api.github.com/repos/alibaba/DataX/releases/latest)

后续复用代码或引入依赖时，应按对应 LICENSE / NOTICE 保留声明与修改记录，数据库驱动及第三方依赖各自核对许可。`S-LIC`、`H-LIC`、`D-LIC`。[SeaTunnel LICENSE](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/LICENSE) · [Hop LICENSE](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/LICENSE) · [DataX license.txt](https://github.com/alibaba/DataX/blob/6018cd1423eb39750f2c4371a3731baf74e951fc/license.txt#L3)

## 能力与约束比较

| 关注点 | SeaTunnel 固定提交 | Hop 固定提交 | DataX 固定提交 | 本项目调研基线 |
| --- | --- | --- | --- | --- |
| 批处理闭环 | 声明式 source / transform / sink，独立检查、提交与运行控制 | Pipeline 设计、运行配置、预览、调试、运行日志与 metrics | Reader / Writer / Framework、JSON job、CLI 模板与执行 | 草稿修订、校验编译、不可变发布、版本运行、取消、产物下载均已有 |
| 连接器 | 按 source / sink、engine、batch / stream / CDC、语义及驱动选型 | Transform 与 execution engine / run configuration 解耦 | Reader / Writer 插件与 Framework 解耦 | 已有 FILE / HTTP / JDBC 源与 JDBC / FILE 目标，组合受 capabilityVersion 限定 |
| 行内转换 | SQL 表达式、基础过滤与专用 transform | 字段选择、转换、字符串、数值计算、过滤等 transform | substr / pad / replace / 单字段 filter 及逐行扩展 | MAP / TYPE_CAST / NULL_POLICY / FILTER / STRING / NUMBER 已有，后两项组合范围较窄 |
| 关联与聚合 | SQL transform 文档明确排除多表 JOIN 和跨行 AGGREGATE，TableMerge 合并行流 | Merge Join 要求有序双输入，Stream Lookup 缓存 lookup side，Group By 要求排序或另用内存分组 | 已读 transformer 契约为逐行处理，未据此建立跨行关联、聚合能力结论 | 当前执行 switch 与图白名单尚未包含 JOIN / LOOKUP / AGGREGATE |
| 排序与去重 | 本轮未核实独立全量排序 / 去重执行能力 | Sort 有内存阈值和临时文件，Unique Rows 依赖排序，HashSet 去重受内存和碰撞策略约束 | 已读逐行 transformer 无全量排序契约 | 当前执行 switch 与白名单尚未包含 SORT / DEDUP |
| 错误数据 | error handler / dirty collector 具有 engine、插件和分类能力前提 | 支持 error handling 的 transform 可错误 hop，具数量 / 比例阈值 | dirty collector 与 error count / percentage 检查，转换计量 | 有严格失败代码和目标状态，缺少节点 / 字段 / 行序号及节点输入输出计量 |
| 数据预览与版本 | 当前 CLI 有有界 sample dry-run，替换 sink，默认隐藏行值 | 选 transform 预览 / 断点调试，Git history / diff | 已读官方入口为 JSON job / CLI，未核实内建画布和节点预览 | 已有草稿、版本和 schema 预览，尚无节点样本数据执行接口 |
| 运行与恢复 | checkpoint / savepoint、恢复来源、存储与兼容性条件，sink 语义决定 exactly-once | workflow action replay gate 记录成功 action，依赖 hash 与 execution identity | TaskGroup 重试依赖 writer supportFailOver，MysqlWriter 可部分提交 | 幂等请求、worker fence、提交证据、UNKNOWN 锁已有，尚无用户级 reconcile / resume API |

SeaTunnel 的 connector 矩阵同时列 engine、运行模式、CDC、exactly-once 及驱动要求。Hop 把处理定义与运行配置分开，DataX 以 Framework 对接 Reader / Writer 和 transformer。这些设计支持把本项目的转换逻辑保持在 typed row 层，并由显式组合契约约束可执行范围。`S-CON`、`H-RUN`、`D-INTRO`。[SeaTunnel connectors](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/connectors/overview.md#L7) · [Hop run configurations](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/pipeline-run-configurations/pipeline-run-configurations.adoc#L19) · [DataX introduction](https://github.com/alibaba/DataX/blob/6018cd1423eb39750f2c4371a3731baf74e951fc/introduction.md#L25)

SeaTunnel SQL transform 对每个 input catalog table 分别处理，文档排除复杂多表 / 多行 JOIN、AGGREGATE。它的 TableMerge 合并兼容 schema 的行流。Hop Merge Join 仅做等值 INNER / LEFT / RIGHT / FULL OUTER，要求两侧 join keys 排序。Stream Lookup 先将 lookup side 放入内存。DataX 的 `dx_filter` 限于单字段，Groovy 扩展也以当前 row 为契约。状态算子需要独立定义输入次序、内存、行数增长与执行阶段。`S-SQL`、`S-JOIN`、`H-JOIN`、`H-LOOKUP`、`D-TRANS`。[SeaTunnel SQL](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/transforms/sql.md#L37) · [SeaTunnel join boundaries](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/transforms/multi-table-transform-and-join-boundary.md#L59) · [Hop Merge Join](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/mergejoin.adoc#L26) · [Hop Stream Lookup](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/streamlookup.adoc#L28) · [DataX transformer](https://github.com/alibaba/DataX/blob/6018cd1423eb39750f2c4371a3731baf74e951fc/transformer/doc/transformer.md#L47)

## 五项可落实差距

### 1. 扩展已有 STRING / NUMBER 的源目标组合

本地 `EtlChainContract` 第 55–57 行将 STRING / NUMBER 限定于 FILE_SOURCE → JDBC_SINK，`EtlChainPlanner` 第 161–176 行按源和算子选择版本。worker 的 `TransformChain` 第 45–73 行已有统一编译入口。`JdbcChainSnapshotPlan` 第 55 行、`FileOutputSnapshotPlan` 第 101 行与 `JdbcFileOutputSnapshotPlan` 第 83 行均调用 `ChainSnapshotSupport.transform`，由其第 172 行进入相同执行逻辑。可复用的路径已存在，工作重点为能力版本、验证和产品入口的一致性。`L-CHAIN`、`L-PLANNER`、`L-RUNTIME`、`L-JDBC-CHAIN`、`L-FILE-OUTPUT`、`L-JDBC-FILE`、`L-CHAIN-SUPPORT`。

建议本轮为 JDBC / HTTP 源和 FILE_SINK 的单源线性链增加显式能力版本，按配置中是否包含 STRING / NUMBER 选取对应版本。旧快照继续通过旧版规则执行，新版只接受声明的 source / transform / sink / format 组合。同步 backend compiler、worker snapshot dispatch / validator、UI 可用算子与文档矩阵，保持当前 1–16 步、字段 schema、值字节、超时和目标预算。STRING 复用 Locale.ROOT / Unicode 语义，NUMBER 复用 Decimal precision / scale / rounding / overflow 契约。`L-CHAIN-SUPPORT`、`L-RUNTIME`。

验收应覆盖 JDBC / HTTP / FILE × JDBC / FILE 的受支持单源组合及 CSV / JSON_ARRAY 格式，包含实际 trim / case、Decimal 舍入与除法结果、NULL、值边界、溢出、除零、0、取消和失败清理。使用旧发布快照确认兼容，向旧 capability 或伪造快照注入新算子应被拒绝，真实目标或下载文件应显示转换后的值。SeaTunnel 的组合矩阵和 Hop typed conversion 字段提供对应设计参照。`S-CON`、`H-SELECT`、`H-CALC`、`H-STRING`。[SeaTunnel connectors](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/connectors/overview.md#L7) · [Hop Select Values](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/selectvalues.adoc#L70) · [Hop Calculator](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/calculator.adoc#L40)

### 2. 为全量排序与去重建立有界执行契约

本项目 `NodeKind` 明确是 planned topology vocabulary，实际 `TransformChain` switch 与 `EtlDagContract` 白名单没有 SORT / DEDUP / JOIN / AGGREGATE。优先交付单输入有预算的 SORT / DEDUP，可以补足常见批清洗闭环。每项应定义比较字段、类型、Decimal 等值、NULL 次序、字符串大小写与编码比较、稳定性以及重复行保留规则。初版允许在明确的内存 / 行 / 字节预算内执行，超过预算时安全失败，扩展 spill 时再增加可信临时目录、清理与磁盘预算。`L-NODE-KIND`、`L-RUNTIME`、`L-DAG`。

Hop Group By 依赖排序，Memory Group By 全量保留组状态。Unique Rows 假定已排序，HashSet 版本不依赖次序但有内存开销，仅保存 hash 存在碰撞误判风险。Hop 在部分 Beam engine 中不保证 Sort 的全局排序。后续加入 GROUP / LOOKUP / JOIN 时，应单独定义空输入聚合、lookup 重复键、join 扩增、左右未匹配行和取消边界。`H-GROUP`、`H-MEMGROUP`、`H-SORT`、`H-UNIQUE`、`H-UNIQUEHASH`。[Hop Group By](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/groupby.adoc#L32) · [Hop Sort](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/sort.adoc#L30) · [Hop Unique Rows](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/uniquerows.adoc#L26) · [Hop Unique Rows HashSet](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/transforms/uniquerowsbyhashset.adoc#L28)

验收应使用乱序和已排序输入、跨批重复、NULL、Decimal 不同 scale、大小写与非 BMP 字符、空输入、预算耗尽和取消。比较真实输出序列与重复保留结果，并核验失败时目标事务或文件发布状态。

### 3. 节点级有界样本数据预览

`EtlFlowController.validate` 第 75–89 行返回编译计划与 schema，当前接口集没有节点样本执行路由。`FlowDesigner.vue` 第 363–367 行展示输出字段与类型。现有不可变版本和修订校验可继续复用，新增预览需要把选定节点的 graph prefix 交给相同 compiler / typed runtime，并为行数、读取字节、输出字节、时间、并发和结果保留设置上限。将 sink 替换为专用采样收集器并跳过目标连接创建，样本行值按权限展示，默认避免写入日志。`L-FLOW-API`、`L-UI`。

SeaTunnel 当前 sample dry-run 默认每源最多向下游传递 10 行，上限 10000，parallelism 为 1，默认隐藏 row values，替换配置 sink、跳过 sink plugin / save-mode 并关闭 checkpoint。文档同时指出 source reader 可能完成当前 poll / batch，采样上限需要与源端读取预算分别定义。Hop 支持选定 transform 和条件断点，预览可在暂停或完成时展示，该流程运行 pipeline。`S-CLI`、`H-PREVIEW`。[SeaTunnel sample dry-run](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/engines/zeta/user-command.md#L114) · [Hop run / preview / debug](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/run-preview-debug-pipeline.adoc#L119)

验收应在真实后端与源数据上选中中间节点，核对样本转换值、schema 和预算反馈，检查目标连接 / SQL / 文件写入均未发生。覆盖无权限、草稿并发修改、慢源、空样本、分页 HTTP、取消及敏感字段显示。可额外借鉴 Hop Git visual diff 改善现有版本比较，复用当前版本存储。`H-GIT`。[Hop Git integration](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/hop-gui/hop-gui-git.adoc#L18)

### 4. 有界节点计量与可定位的行错误

`TransformChain.apply` 第 81–93 行将运行时值错误映射到统一失败结果。`EtlResultSummary` 当前限制为 2048 字节，仅有状态、代码、目标状态、readRows、batchedRows、valueBytes 和 elapsedMillis。可以先通过显式新版协议增加节点输入 / 输出 / 过滤 / 拒绝计数，以及 nodeId、fieldId、row ordinal 和错误代码。默认保留当前失败策略，样本 payload 默认关闭，并限制样本数与总字节。`L-RUNTIME`、`L-SUMMARY`。

Hop 仅对支持 error handling 的 transform 提供错误 hop，可报告字段、代码、说明并配置数量 / 比例阈值。SeaTunnel 仅允许具备 row error classifier 的插件将错误识别为行级，系统错误继续失败。其 dirty-data 文档强调 buffered batch 异常可能源自前一行，delegate write exception 必须继续失败。DataX 也区分 transformation input / output / dirty / filtered 计量，错误样本日志有上限，但异常数量检查与日志截断分开。`H-ERR`、`S-ERR`、`S-DIRTY`、`D-TRANS`、`D-COLLECT`、`D-ERROR`。[Hop error handling](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/pipeline/errorhandling.adoc#L23) · [SeaTunnel row error classification](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/introduction/configuration/error-handling.md#L133) · [SeaTunnel dirty-data boundaries](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/introduction/configuration/dirty-data.md#L105) · [DataX transformer metrics](https://github.com/alibaba/DataX/blob/6018cd1423eb39750f2c4371a3731baf74e951fc/transformer/doc/transformer.md#L226)

验收应核对多阶段过滤后的计数恒等关系、错误定位、日志与下载数据的遮罩、超样本上限时总计数，以及 JDBC executeBatch 异常归属。指标需要标明 run / generation / attempt 范围，提交成功状态仍由现有提交证据确认。跳过错误行或错误行写入额外目标需要独立契约与目标一致性设计。

### 5. 中断后的结果核对与受证据约束的重跑入口

本项目已具备 durable 幂等键、发布快照、worker fence、目标锁与提交证据。启动恢复把未启动 QUEUED 置为 FAILED，其它未完成运行置为 COMMIT_OUTCOME_UNKNOWN。`EtlFlowStore` 明确没有 retry / requeue transition，UNKNOWN 保留目标锁。`RecordJdbcExecutor` 第 107 行只尝试一次目标事务 commit，ACK / commit 不确定时保留 unknown。新增用户闭环可以先展示 generation、阶段、目标身份、最后证据、原运行 / 版本与已确认的失败原因，再设计受可信证据约束的核对操作。重跑产生新的运行身份并建立关联，确认未写或已回滚后才允许重复 INSERT。`L-RUN-SERVICE`、`L-FLOW-STORE`、`L-RUN-API`、`L-JDBC-EXECUTOR`。

SeaTunnel exactly-once 依赖 checkpoint 与 sink transaction / idempotence，JDBC sink 要求数据库及驱动支持 XA，默认关闭 exactly-once。Hop Replay Gate 按 execution ID 和 action / 参数 / 引用变量 hash 恢复成功 action 结果，其文档明确不 spool pipeline rows，既有数据库、文件和 API 副作用由工程师处理。DataX TaskGroup 仅在 writer 支持 failover 且未超过次数时重试，MysqlWriter 文档说明失败时目标库可能已有导入数据。`S-EO`、`S-JDBC`、`H-GATE`、`H-REPLAY`、`D-TASK`、`D-MYWRITE`。[SeaTunnel exactly-once](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/architecture/fault-tolerance/exactly-once.md#L66) · [SeaTunnel JDBC XA](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/connectors/sink/Jdbc.md#L201) · [Hop replay gates](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/docs/hop-user-manual/modules/ROOT/pages/workflow/replay-gate.adoc#L25) · [DataX writer failure behavior](https://github.com/alibaba/DataX/blob/6018cd1423eb39750f2c4371a3731baf74e951fc/mysqlwriter/doc/mysqlwriter.md#L347)

验收应模拟提交前退出、提交调用中连接丢失、提交成功后 ACK 丢失、backend 重启及并发核对，检查目标行数、锁、审计、幂等重放和冲突。真正的 row checkpoint / XA / exactly-once 需要额外设计 source replay、sink commit identity 与恢复协调，可在上述核对闭环后单独立项。

## 研究限制

- 本地依据工作区当时内容，HEAD 为 `e5092c8599c3f274e91167c98b7b0301d5668a85`，存在大量在途修改和未跟踪 ETL 文件。`sources.json.localEvidence` 为逐文件读取时间与哈希，第 1 项属于父任务已计划实施内容，后续实现应按最终源码更新结论。
- 固定提交文档描述了当前源码能力，本轮没有运行三个引擎，也没有验证连接器、驱动、资源预算或恢复效果。SeaTunnel / Hop 的 engine-specific 说明保留其适用范围。DataX README 中商业 DataWorks 内容未用于推断开源 UI 或实时处理能力。
- SeaTunnel `user-command.md` 第 194 行称取消会删除所有 breakpoint 信息，`rest-api-job-lifecycle.md` 第 281–315 行另载 checkpoint retention 可配置且默认 false。恢复设计应核对具体入口、设置与实际版本行为，本轮记录文档差异。该 REST 指南亦规定恢复数据缺失 / 不兼容应 fail fast，savepoint 恢复仅选来源 job 的最新 savepoint。`S-CLI`、`S-LIFECYCLE`。[SeaTunnel CLI cancellation](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/engines/zeta/user-command.md#L184) · [SeaTunnel recovery lifecycle](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/docs/en/engines/zeta/rest-api-job-lifecycle.md#L281)
- GitHub API / raw 通过系统证书校验的 PowerShell HTTP 入口读取。Node 内置 fetch 曾出现证书验证失败，后续使用有效系统证书链完成同源读取。对外请求均为公开仓库 API 和文档路径。
