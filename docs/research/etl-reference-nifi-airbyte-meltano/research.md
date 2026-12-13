# ETL 能力补齐与 UI 适配调研

本轮优先补齐 `JDBC_SOURCE`、`FILE_SOURCE`、`HTTP_SOURCE` 到 `JDBC_SINK`、`FILE_SINK` 六种单源线性组合中的 `STRING`、`NUMBER` 转换，并将允许的算子集合纳入版本化能力契约。当前项目已有类型化转换执行器、不可变发布快照、运行幂等接收和提交结果未知保护，可沿这些入口实现。HTTP 分页的真实后端与浏览器验收应与此项一起完成。

调研日期为 2026-12-07。竞品能力证据来自官方仓库与文档，竞品运行行为尚未实测。项目源码观察的读取时间、文件 SHA256 与行号保存在同目录的 `sources.json`，后续实现状态由最终代码差异、测试与浏览器证据确认。

## 版本、来源与许可

| 项目 | 固定调研基准 | 官方 release API 观察值 | 许可与商业边界 |
| --- | --- | --- | --- |
| Apache NiFi | `814fd2540fbb4643793a4f55336d20196b9e5d00` | `rel/nifi-2.13.0`，2026-11-26 | Apache-2.0。分发时遵守版权、许可及适用 NOTICE 要求，商标使用受单独条款约束。[固定 LICENSE](https://github.com/apache/nifi/blob/814fd2540fbb4643793a4f55336d20196b9e5d00/LICENSE) |
| Airbyte | `c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b` | `v2.0.0`，2025-10-15 | 当前根 LICENSE 为 ELv2。对第三方提供包含实质功能的 hosted/managed service 受限制，另有商业许可。连接器需逐项核对许可。[固定 LICENSE](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/LICENSE) · [官方许可说明](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/community/licenses/license-faq.md) |
| Meltano | `c08d9570fef6a1738402eb3ee8da46001bd3c507` | `v4.4.1`，2026-10-07 | MIT，适用版权及许可声明保留要求。Meltano Cloud 文档明确其托管功能属于 Cloud 产品。[固定 LICENSE](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/LICENSE) · [Cloud 产品边界](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/docs/docs/meltano-cloud/cloud-overview.mdx) |
| Meltano Singer SDK | `380348e1844d01d611d1c7efc6c33e580e5f76da` | `v0.54.9`，2026-10-19 | Apache-2.0。各 tap、target 和第三方依赖仍需独立核对。[固定 LICENSE](https://github.com/meltano/sdk/blob/380348e1844d01d611d1c7efc6c33e580e5f76da/LICENSE) |
| Singer 规范资料 | `f795829cf36565d10c79a454f65533e9f3454f0e` | release API 返回 404 | 读取了 `SPEC.md` 所载协议版本 0.3.0。仓库元数据的 license 为 null，插件许可需按具体仓库核对。[固定规范](https://github.com/singer-io/getting-started/blob/f795829cf36565d10c79a454f65533e9f3454f0e/docs/SPEC.md) |

表中 release 为 GitHub `releases/latest` 在本次查询时的返回值。Airbyte 平台、协议及连接器各自演进，本报告的判断绑定上列固定 commit。NiFi 组件页及 Singer SDK 认证页采用官方在线文档，检索时间和响应内容哈希另行记录。调研产物仅包含设计归纳与来源索引。

## 可落实的上游设计

NiFi 将组件调度生命周期、process group 版本状态、数据队列与失败反馈直接呈现在管理界面。`@OnScheduled` 和 `@OnStopped` 定义调度边界，`ProcessSession` 为 FlowFile 操作提供事务及 rollback，StateManager 提供原子 key/value 更新。版本化 flow 保存敏感参数引用，敏感值由实例侧配置。其 UI 的 Bulletin、Provenance 和 replay 为定位与恢复提供入口。本项目可据此把预检版本、运行阶段、失败位置及目标提交状态呈现为用户可理解的信息，并对重放动作绑定明确的提交事实。[用户指南](https://github.com/apache/nifi/blob/814fd2540fbb4643793a4f55336d20196b9e5d00/nifi-docs/src/main/asciidoc/user-guide.adoc) · [开发指南](https://github.com/apache/nifi/blob/814fd2540fbb4643793a4f55336d20196b9e5d00/nifi-docs/src/main/asciidoc/developer-guide.adoc)

NiFi 的 `ValidateRecord` 逐记录进行 schema 校验并提供 valid、invalid、failure 路由与解释信息。空记录输入具有明确处理语义。`QueryDatabaseTableRecord` 用有顺序要求的 maximum-value columns 做增量抓取，删除事件及迟到更新仍需根据来源定义。`InvokeHTTP` 提供认证和重试相关关系。对本项目的启示是为算子、字段、空输入、分页失败和增量边界逐项立契约，同时分别确认本地事务与外部目标提交结果。[ValidateRecord](https://nifi.apache.org/components/org.apache.nifi.processors.standard.ValidateRecord/) · [QueryDatabaseTableRecord](https://nifi.apache.org/components/org.apache.nifi.processors.standard.QueryDatabaseTableRecord/) · [InvokeHTTP](https://nifi.apache.org/components/org.apache.nifi.processors.standard.InvokeHTTP/)

Airbyte 用 `spec`、`check`、`discover`、configured catalog 描述配置、连通性、来源结构和实际选择。job 可包含多个 attempt，队列、取消、运行失败及重试有独立生命周期。Schema 变化有检测与传播策略，移除 cursor 或 primary key 会触发暂停复核。协议的 error trace 区分内部诊断和面向用户的信息。这支持本项目用明确能力数据驱动 UI，并让预检计划、运行摘要与错误解释共享结构化信息。[协议](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/understanding-airbyte/airbyte-protocol.md) · [Jobs](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/understanding-airbyte/jobs.md) · [Schema 管理](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/using-airbyte/schema-change-management.md)

Airbyte Builder 将分页、认证和错误策略建模为配置，支持 offset、page、cursor 等分页以及 Basic、Bearer、API key、OAuth2 等认证。测试凭据作为 testing values，生产凭据由配置来源提供。其文档明确 Builder 的 Test 操作省略失败重试，运行时错误策略需要独立验证。本项目目前的受限 Link 分页应在 UI 中准确表达，并通过真实 HTTP 响应验证运行时行为。[Builder](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/connector-development/connector-builder-ui/overview.md) · [分页](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/connector-development/connector-builder-ui/pagination.md) · [认证](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/connector-development/connector-builder-ui/authentication.md) · [错误策略](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/connector-development/connector-builder-ui/error-handling.md)

Meltano 用 plugin lock 固定插件定义，capabilities 和 `--about --format=json` 提供能力元数据，run 日志关联 state ID 等执行信息。Singer SDK 的 inline stream maps 可在 tap、target、独立 mapper 中复用，并同时转换 schema 与 record。此设计直接支持本轮复用项目现有 `TransformChain`，将类型规则和允许算子集合从来源、目标连接逻辑中抽出，通过 capability 进行一致验证。算子每一步的输出 schema 必须与后续转换和最终 sink 匹配。[插件定义](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/docs/docs/reference/plugin-definition-syntax.md) · [Stream maps](https://github.com/meltano/sdk/blob/380348e1844d01d611d1c7efc6c33e580e5f76da/docs/stream_maps.md) · [运行日志](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/docs/docs/guide/logging.md)

Singer SDK 的 target 在目标数据提交后输出 STATE，排序增量流可据目标确认的状态恢复。未按 replication key 单调排序的流需完成整轮后再安全推进最大值，相同 key 值的边界记录需要纳入下一轮读取。Meltano 的 state backend 另有锁及持久化机制。Airbyte 同样以目标确认的 STATE 为恢复依据，并明确 at-least-once 语义。这些设计适合作为后续增量能力的基础。[SDK 状态](https://github.com/meltano/sdk/blob/380348e1844d01d611d1c7efc6c33e580e5f76da/docs/implementation/state.md) · [SDK 增量](https://github.com/meltano/sdk/blob/380348e1844d01d611d1c7efc6c33e580e5f76da/docs/incremental_replication.md) · [State backends](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/docs/docs/concepts/state_backends.md) · [Airbyte 恢复语义](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/platform/understanding-airbyte/resumability.md)

Meltano v3 migration guide 明确旧 Web UI 在 v2.12 弃用、v3.0 移除，当前 Cloud 文档将托管界面列为 Cloud 专属能力。Singer SDK 的分页与认证类可供连接器作者复用。本项目 UI 应遵循当前产品交互和 capability，连接器扩展可参考其组件职责。[v3 迁移](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/docs/docs/guide/v3-migration.md) · [Cloud 边界](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/docs/docs/meltano-cloud/cloud-overview.mdx) · [分页类](https://github.com/meltano/sdk/blob/380348e1844d01d611d1c7efc6c33e580e5f76da/docs/guides/pagination-classes.md) · [认证类](https://sdk.meltano.com/en/latest/guides/decouple-authenticators.html)

## 项目当前契约

| 入口 | 源码观察 | 对实现的约束 |
| --- | --- | --- |
| `flowDefinition.js` | `availableChainStepKinds` 仅为 FILE_SOURCE→JDBC_SINK 线性链开放 STRING/NUMBER。NUMBER operand 为十进制字符串，类型、除零及 rounding mode 有明确验证 | UI 中每个来源、目标组合都应由实际可执行能力决定算子选项。DECIMAL 输入需保留精度 |
| `EtlChainPlanner`、`TransformChain` | 已有 STRING/NUMBER 类型传播与执行逻辑 | 六组合可复用既有语义。逐步校验 MAP、TYPE_CAST、NULL_POLICY 与 STRING/NUMBER 的组合 |
| `EtlJdbcCompiler`、`EtlFileOutputContract`、`EtlRunService` | 编译器生成不同 capability 和冻结的 plan。运行入口按 capability 白名单验证。文件输出已有 CSV 与 JSON_ARRAY | 新能力采用可辨认版本，编译、快照验证、worker 分派及文件输出需共同支持。兼容验收覆盖旧 capability 的既定算子集合 |
| `EtlFlowController`、`EtlFlowStore` | 已有草稿 revision CAS、预检、不可变发布版本、幂等接收、版本及运行分页 | 本轮实现沿现有生命周期接入，预检结果需绑定当前草稿与真实发布版本 |
| `HttpRecordSource`、`HttpPageLinks` | 已有受限 Link 同源分页、循环检查、逐页 endpoint 授权和预算。`maxPages=1` 使用旧单请求契约，非 200 响应立即报 HTTP_STATUS | 验收覆盖真实跨页处理及失败回滚。当前配置表达公开 HTTP 输入 |
| `EtlResultSummary`、`FlowDesigner.vue` | 摘要为七字段，包含状态、code、targetState 和计数。运行及版本详情大量依赖 JSON 展示 | 可增加字段化计划和错误位置展示，targetState 应保留其明确含义 |

源码索引见 `sources.json` 的 `local_observations`。项目已有 FILE DAG 的 STRING 能力，六组合补齐的范围为单源线性链。

## 五项差距与验收反例

### 1. P0 六组合的 STRING/NUMBER 与能力发现

以已有转换语义为基础，为缺失组合新增 capability，并在新版计划中显式约束 `allowedTransforms` 或等价的允许集合。UI 的添加菜单、草稿读取、导入、预检、发布、后端快照验证和 worker 执行都应使用相同矩阵。能力 manifest 可作为后续 API，当前实现至少需要一处权威定义及跨端契约断言。

- 将 NUMBER 放入旧版 `jdbc-chain-v1` 或旧 file-output capability，应在快照验证阶段拒绝。未知 capability 同样需要明确拒绝结果。
- 六组合运行相同的 TRIM/UPPER 和精确 DECIMAL 运算，核对中文、`0`、空字符串、null 及超出 JavaScript 安全整数范围的数值。数据库目标读回与 CSV、JSON_ARRAY 下载内容必须相符。
- NUMBER 应按其输入步骤的类型工作。MAP 重命名、TYPE_CAST、NULL_POLICY 后的字段名与类型均需参与校验。除零、溢出、精度损失或未知 rounding mode 必须产生确定的拒绝或失败结果。
- 浏览器在切换来源、目标和导入旧草稿后，应显示正确算子集合与配置值。非法组合在预检阶段给出可定位反馈。

用户可见证据为六组合菜单与成功流程。技术证据为新版 capability、plan、worker 结果及目标读回。兼容证据为旧版、未知版和旧草稿的正反例。

### 2. P0 HTTP 跨页转换的真实后端与浏览器验收

连接隔离后端和受控 HTTP fixture，由浏览器完成建流、保存、预检、发布、运行与查看结果。使用真实 worker、真实响应及真实目标读回，展示当前支持的分页方式、最大页数和失败原因。

- 两页输入中将关键中文、零值和高精度 DECIMAL 放在第二页，执行 STRING/NUMBER 后验证 JDBC 读回及文件产物。只验证第一页会遗漏这一缺陷。
- 第一页合法、第二页返回 429 或 500，当前契约应产生 HTTP_STATUS，已知提交前失败应回滚 JDBC 写入，文件目标应无成功发布的部分产物。运行摘要和 UI 应正确解释失败。
- Link 循环、跨 origin、敏感 query key、页数或总字节预算越界，应在约定边界失败。每页 endpoint 授权与取消、超时检查都需实际触发。
- 旧快照缺少 `maxPages`，或明确设置 `maxPages=1` 时，应按单请求契约运行。浏览器再次查看运行时应读取后端状态，提交结果未知应保持对应状态和目标保护。

通用 offset/cursor 分页、认证及可配置 retry/backoff 可分别立后续能力版本。实现这些扩展时需同时定义凭据绑定、预算及取消语义。Airbyte Builder Test 的行为差异说明预览通过后仍需运行时验收。

### 3. P1 Schema drift 的可见差异与重新发布

项目已冻结列信息并提供 SCHEMA_DRIFT 拒绝保护。下一步可在预检中展示新增、移除、类型、可空性和 precision/scale 变化，以及受影响的映射或转换。用户确认修改后生成新的预检和发布版本。

- 已发布后移除被 MAP 引用的列，应在目标写入前失败，UI 指出受影响字段和版本。
- DECIMAL scale 缩小或字符串长度缩短，可能出现样本通过、真实记录失败，需验证具体值边界及错误位置。
- 新增无关可空列或列顺序变化，也需按现有冻结契约给出一致结果。UI 应显示差异及后续动作。
- 编辑并重新发布后，旧版本的 snapshot/hash、运行关联及新版本的 schema 应分别可核对。

用户可见证据为 schema 差异和修订操作。技术证据为写入前拒绝及新旧快照读回。兼容证据为旧版本可追溯和新版本明确绑定。

### 4. P1 结构化错误、预检计划与运行摘要

可增加有长度边界的 phase、nodeId、field、row/page 等诊断信息，用字段化视图解释当前 plan、计数和运行结果。错误协议需要同步后端与 worker 的版本策略，并在 UI 中给出适用的后续动作。

- NUMBER 溢出、字段类型不匹配和 HTTP 第二页失败，应能定位对应节点或页码。诊断输出需对原始记录、URL 查询信息及敏感配置做脱敏。
- 读取零行应展示 `readRows=0` 及明确完成状态，数值 `0` 必须保持可见。
- SUMMARY 中成功计数与 targetState 分别按其事实展示。COMMIT_OUTCOME_UNKNOWN 的解释和动作需体现目标提交尚待确认。
- 旧 worker 或旧持久摘要只有七字段时，详情页应正常读取。未知诊断枚举需有可读的回退显示。

用户可见证据为定位信息、零值与可读的计划。技术证据为协议校验和脱敏断言。兼容证据为旧摘要与未知字段值的显示。

### 5. P2 持久增量、恢复与重放

项目已有运行幂等接收、重启恢复和目标保护。后续增量能力需要单独定义来源 cursor、状态格式、并发锁、目的端确认、schema 与版本绑定，以及目标去重条件。可先选择单个有单调 replication key 的来源完成受限增量契约。

- 来源已读取到较大 cursor、目标事务回滚时，持久状态应停留在上次目标确认的位置。
- 多条记录具有相同 timestamp，或者记录未按 replication key 排序时，恢复不得跳过同值和迟到记录。排序假设应有校验。
- 文件替换、HTTP 数据集合变化、schema 或过滤条件改变后，状态复用需要明确的身份和版本判定。
- COMMIT_OUTCOME_UNKNOWN 需要先确认目标事实，再决定恢复。重放前应明确 at-least-once 语义、重复范围及目标去重方式。

用户可见证据为恢复点、重复风险和状态失效解释。技术证据为目标提交与 checkpoint 的顺序。兼容证据为状态版本、来源身份和旧快照绑定。

## 本轮交付验收对应

| 本轮要求 | 应提交的证据 | 可据此确认的范围 |
| --- | --- | --- |
| 六组合转换补齐 | 后端与 worker 契约测试、精确 DECIMAL 与中文结果、JDBC 查询及两种文件格式读回 | 算子矩阵、类型传播和结果正确性 |
| 最新 UI 适配 | 真实浏览器中的来源目标切换、转换编辑、保存、预检、发布、运行与详情截图及断言 | 用户入口、配置回显和可见反馈 |
| HTTP 真链路 | 隔离后端、受控两页 HTTP 服务、真实 worker、目标回读与第二页失败证据 | 分页、失败回滚、预算与运行状态 |
| 旧数据兼容 | 旧草稿、旧 capability、缺省 maxPages、未知 capability 的正反例 | 历史含义与拒绝边界 |
| 仓库质量门禁 | 最终源码对应的后端、worker、前端和文档检查记录，执行数量与失败/跳过数量 | 已执行检查覆盖的技术条件 |

`sources.json` 保存每项官方资料的固定 URL 或在线检索时间、HTTP 结果、内容哈希、人工归纳与行号。早期 InvokeHTTP 请求的代理 502 已通过同 URL 一次重试恢复。Meltano 旧 UI 地址与 Singer release API 的 404 作为检索记录保留，UI 生命周期结论来自固定版本迁移文档。
