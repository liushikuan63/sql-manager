# ETL 完整性对照

> **查当前行为**：请先看[多源工作流](多源工作流.md)、[图版本对照](兼容性矩阵.md#多源工作流)、[拒绝行支持范围](兼容性矩阵.md#拒绝行支持范围)、[运行与数据核对](运行与数据核对.md)和[安装与运行](安装与运行.md)。文件拒绝产物只读；`file-jdbc-quality-reject-v1` 是另行发布的选行写回能力。前端构建使用 Node.js 24 LTS（24.12+）；完整管理库账本为 `13/7`。ETL 快照的能力版本与管理库版本不是一套编号。
>
> **查历史验收**：下文保留各阶段记录。其中的“当前”“未实现”、工具版本、测试数字与遗留项仅指相应时期，不能替代当前部署指引或新版本验收。

文档版本为 `v1.4`，状态更新日期为 2026-12-08。GAP-01 至 GAP-06 及 EXP-01～04 的原验收继续绑定其源码、冻结运行包与前端产物。NDJSON、正式 ETL 工作台、HTTP 受控重试与 EXP-06A 节点诊断已完成各自阶段验收。EXP-05 其他连接器、EXP-06B/06C 和 EXP-07～16 仍沿现有队列推进。

本轮按现行需求、队列及可执行契约判断完整性。六项关键缺口均已通过对应验收，第 5 节保留尚未实现的后续能力，第 6 节记录平台及外部环境的未验范围。历史验收记录继续由任务队列追溯。

## 1. 现行范围与需求依据

| 依据 | 对当前范围的约束 |
| --- | --- |
| `需求.md` 阅读约定 | 历史设计和接口草图用于解释演进，当前承诺以源码、README 和兼容性矩阵为准，后续计划沿 `VIBECODING.md`。 |
| 一期迁移需求与边界 | 一期覆盖异构结构、全量数据迁移和校验。CDC、跨表原子事务、UNKNOWN 自动对账、双向同步及多租户保留现行边界。 |
| 迁移任务监控与历史需求 | 5 秒轮询、暂停/继续/重试及阶段事实对应迁移项目任务。校验报告历史、修复历史和“复制数据源”有具体对象。本轮追加ETL搜索、复制、定义包与版本恢复，归档及逐节点计量进入正式后续队列。 |
| 当前任务队列 | 继续现有在途实现，完成 ETL、最新 UI 和 M2/M3。选择、预览、提交和校验范围一致，失败状态保持真实，UNKNOWN 保留人工核对和目标保护。 |
| README 与 Wiki | 三类源、两类汇、版本化线性链、受限 FILE DAG、JDBC 单表 INSERT、可信产物根和适用 POSIX 要求构成当前产品契约。能力扩展随实现同步文档。 |
| 六项目官方资料调研 | 用于能力取舍、版本化设计和失败边界分析。具体本轮范围由现行需求和本轮队列决定。 |

需求定位包括 `需求.md` 的阅读约定、功能表、一期边界和任务监控章节。队列保留实现、本地门禁、真实环境与产物验收的分别记录。[需求](../../需求.md) · [任务队列](../../VIBECODING.md) · [README](../../README.md) · [兼容性矩阵](兼容性矩阵.md)

## 2. 六项实现与用户验收

| 编号 | 完成条件 | 实现入口 | 真实流程验收 | 本轮结果 |
| --- | --- | --- | --- | --- |
| GAP-01 精确数值往返 | 已保存的 INT64、DECIMAL 常量在读取、克隆、指纹计算、详情展示和再次保存中保留精确 numeric JSON 语义。 | `etlJson.js` 的精确数值表示与解析/序列化，`request.js` 的 ETL 请求响应转换，`flowDefinition.js` 的读写与克隆，`FlowDesigner.vue` 的指纹、展示与输入。 | API 创建含 INT64 边界、长 DECIMAL、零、负数和嵌套条件的定义，浏览器打开后只改名称并保存，重载及版本详情保留数值语义，执行结果与独立目标读回一致。 | 通过。真实改名保存、重载、版本详情及精确 FILTER 执行通过，独立实装另核对 MySQL 结果。 |
| GAP-02 精确常量输入 | FILTER、NULL_POLICY 的 INT64/DECIMAL 输入生成合法精确 numeric JSON。NUMBER operand 沿十进制文本契约。 | `EtlExactNumber`、`etlNumericValue` 与设计器常量编辑，后端 typed 常量校验与 worker 编译执行。 | 浏览器新建常量，保存、预检、发布、运行并读回。非法文本、INT64 越界和超出 precision/scale 的值给出反馈，零及旧 numeric JSON 定义可继续使用。 | 通过。页面输入 INT64 最大值、长 DECIMAL，并对真实 null 应用精确 DEFAULT。三种非法值预检返回 422，显示反馈并禁用发布。 |
| GAP-03 复合 FILTER | 设计器可以编辑 AND、OR、NOT 复合树。非法草稿反馈并阻止提交，最后合法定义保留。 | `FlowDesigner.vue` 的谓词 JSON 草稿、`updateChainPredicateJson`、提交阻断，`flowDefinition.js` 与 backend/worker 谓词契约。 | 新建和修改嵌套树，保存重开并运行。核对匹配、不匹配、null 输入及 SQL 类三值逻辑。验证非法 JSON、深度/节点数/分组项数超限及精确阈值。 | 通过。嵌套 AND/OR/NOT 由页面编辑、保存、运行并下载精确结果，非法 JSON 阻断通过。类型、三值逻辑和预算边界由适用完整自动化覆盖。 |
| GAP-04 同源多目标 MAP | 协议 1 与线性链编辑器允许一个 source 映射到多个不同 target，target 唯一约束继续生效。 | `FlowDesigner.vue` 的两类映射选项、更新函数，`flowDefinition.js` 的定义读写与后端/worker 既有 MAP 编译执行。 | 两种编辑器分别配置一个来源列到两列，保存、重载和运行后两列均正确。重复 target 被拒绝，错误配置有可见反馈。 | 通过。两类页面均实际运行，同源两列由下载全文和 psql 独立读回核对。重复 target 回归通过。 |
| GAP-05 自定义图标识 | 协议 1 合法三节点两边图可按 kind 和拓扑编辑，保存保留原 node/edge ID、端口和连接关系。 | `flowDefinition.js` 的图识别、readDraft 与 payload，`FlowDesigner.vue` 的编辑及只读反馈。 | 浏览器打开 API 创建的自定义合法 ID 定义，修改、保存、重载并运行。覆盖旧规范 ID 草稿，未知 kind、未来字段、分支及错误拓扑按支持范围反馈。 | 通过。反序 nodes/edges、自定义 ID 的真实运行及目标读回通过，另在真实浏览器保存重开后逐字段核对完整 edge 对象的 ID、端点、端口及 node 身份。支持范围与未知定义回归通过。 |
| GAP-06 六组合 STRING/NUMBER | FILE/HTTP/JDBC 三类源到 JDBC/FILE 两类汇均能配置、编译和运行版本化 STRING/NUMBER 线性链。 | 后端 chain contract/planner/compiler、文件格式契约、运行 capability 选择，worker snapshot plan/validator/dispatch/TransformChain，前端可用算子与字段配置。 | 六组合均完成保存、预检、发布和运行。JDBC 独立读回，CSV/JSON_ARRAY 下载后核对转换值、精确数值、格式与摘要。 | 通过。独立实装 27 个 STRING/NUMBER/MIXED 组合、9 个旧 MAP 组合，浏览器另完成 9 个 MIXED 组合。 |

前端精确数值必须覆盖正常页面入口，既有字符串、数值、布尔和 null 类型分别保留。复合 FILTER 沿现有深度 8、总节点 128、AND/OR 每组 2–16 项等约束。相关实现可由这些文件追溯。[精确 JSON](../../sql-manager-frontend/src/utils/etlJson.js) · [请求转换](../../sql-manager-frontend/src/utils/request.js) · [定义读写](../../sql-manager-frontend/src/views/jobs/flowDefinition.js) · [流程设计器](../../sql-manager-frontend/src/views/jobs/FlowDesigner.vue)

后端计划、冻结快照和 worker 必须对 source、transform、sink、format 和 capabilityVersion 形成一致判断。每步 schema 传播、类型规则、值字节与执行预算沿现有 typed runtime。[链契约](../../sql-manager-backend/src/main/java/com/sqlmanager/service/etl/EtlChainContract.java) · [计划器](../../sql-manager-backend/src/main/java/com/sqlmanager/service/etl/EtlChainPlanner.java) · [编译器](../../sql-manager-backend/src/main/java/com/sqlmanager/service/etl/EtlJdbcCompiler.java) · [快照支持](../../sql-manager-etl-worker/src/main/java/com/sqlmanager/etl/runtime/ChainSnapshotSupport.java) · [转换执行器](../../sql-manager-etl-worker/src/main/java/com/sqlmanager/etl/runtime/TransformChain.java)

## 3. 源汇组合与能力版本

线性组合为一个 source、1–16 个受支持转换、一个 sink。基础算子为 MAP、FILTER、TYPE_CAST、NULL_POLICY。扩展版本按实际 STRING/NUMBER 配置选择，发布计划和 worker 采用同一允许集合。

| 源 → 汇 | 基础版本 | STRING/NUMBER 扩展版本 | 本轮验收 |
| --- | --- | --- | --- |
| FILE → JDBC | `file-chain-v1` | `file-chain-v2` 必含 STRING 且无 NUMBER。`file-chain-v3` 必含 NUMBER，可含 STRING。 | STRING、NUMBER、MIXED、旧 MAP 实装通过，浏览器 MIXED 通过。 |
| HTTP → JDBC | `http-chain-v1` | `http-chain-v2` 含 STRING 或 NUMBER。 | 四类实装和浏览器 MIXED 通过，第二页失败后 PG/MySQL 均回滚至零行。 |
| JDBC → JDBC | `jdbc-chain-v1` | `jdbc-chain-v2` 含 STRING 或 NUMBER。 | 四类实装和浏览器 MIXED 通过，独立 MySQL 全字段读回一致。 |
| FILE → FILE | `file-output-v1` 为 CSV，`file-output-v2` 为 JSON_ARRAY。 | `file-output-v3` 为 CSV，`file-output-v4` 为 JSON_ARRAY，要求含 STRING 或 NUMBER。 | CSV、JSON_ARRAY 各四类实装及浏览器 MIXED 通过，下载全文核对一致。 |
| HTTP → FILE | `http-file-output-v1/v2` 分别为 CSV/JSON_ARRAY。 | `http-file-output-v3/v4` 分别为 CSV/JSON_ARRAY，要求含 STRING 或 NUMBER。 | 两格式各四类实装及浏览器 MIXED 通过，跨页失败后无已确认或临时产物。 |
| JDBC → FILE | `jdbc-file-output-v1/v2` 分别为 CSV/JSON_ARRAY。 | `jdbc-file-output-v3/v4` 分别为 CSV/JSON_ARRAY，要求含 STRING 或 NUMBER。 | 两格式各四类实装及浏览器 MIXED 通过，下载全文核对一致。 |

旧快照保留其版本既定含义。兼容验收同时包含旧版合法正例，以及旧 capability 注入新算子、新版移除要求算子、未知 capability、篡改计划/字段/来源/格式等拒绝用例。包含 STRING/NUMBER 的组合覆盖 TRIM、大小写、Unicode、空串、null、零、精确算术和舍入，并确认溢出、除零及非法字段的失败状态。

JDBC 支持组合沿当前 MySQL 8/PostgreSQL 16 与单目标表 INSERT 契约。文件输出沿 CSV/JSON_ARRAY、可信操作员根、冻结 descriptor 和授权下载。受限 FILE DAG 沿 `file-dag-v2` 的 STRING 契约，NUMBER、多汇和其它 DAG 形式保留现行范围。[产物格式](../../sql-manager-backend/src/main/java/com/sqlmanager/service/etl/EtlArtifactFormat.java) · [文件输出契约](../../sql-manager-backend/src/main/java/com/sqlmanager/service/etl/EtlFileOutputContract.java) · [运行入口](../../sql-manager-backend/src/main/java/com/sqlmanager/service/etl/EtlRunService.java) · [兼容性矩阵](兼容性矩阵.md)

## 4. 生命周期、HTTP 与最新 UI 回归

| 能力 | 验收要点 | 本轮结果 |
| --- | --- | --- |
| 草稿与 CAS | 创建、保存重开、revision 冲突，精确值/自定义 ID 往返，非法配置阻断。 | 适用自动化通过。真实浏览器创建、保存重开、精确值/ID 往返及非法配置阻断通过。 |
| 预检与不可变版本 | 预检绑定已保存 revision，编辑后反馈预检失效，发布快照、选定版本与展示计划一致。 | 自动化与真实保存、预检、发布、选版本运行及版本详情通过。 |
| 受支持旧定义 | 协议 1、协议 2、基础线性链、受限 FILE DAG、旧资产和旧 capability 正例。未知图及未知版本可读反馈。 | 完整自动化通过，9 个旧 MAP 实装及自定义协议 1 浏览器执行通过。受限 FILE DAG 真实流程沿前阶段证据。 |
| HTTP 真实链路 | 浏览器配置公开 HTTP 输入，连接隔离真实后端和 worker。单请求、Link 同源分页、终页与全部记录逐项核对。 | 隔离 hosts、实际 InetAddress/PinnedHttpTransport/TCP 分页通过。独立实装 15 个 HTTP 用例、30 次逐页请求。 |
| HTTP 失败边界 | 逐页 endpoint 授权、循环/跨源链接、页数/字节/时间预算、非 200。跨页失败确认 JDBC 回滚或产物未发布。 | 安全与预算自动化通过。第二页 503 实装、浏览器 JDBC 和文件失败通过，回滚及零残留独立读回通过。 |
| 幂等与 fencing | 选定不可变 version，幂等接收返回既有运行，旧 generation/hash 拒绝，目标锁互斥。 | 完整后端/worker 自动化通过，本轮实装走真实封装 START 与冻结版本。 |
| 取消与提交 | worker 证明未写或回滚后才进入 CANCELLED，COMMITTING 后拒绝取消。UNKNOWN 保留锁和人工核对入口。 | 完整自动化通过。运行中取消的真实流程沿前阶段证据，本轮新增 HTTP 批后失败回滚实装通过。 |
| 摘要与下载 | 成功、失败、取消摘要及重复/冲突摘要。冻结 MIME、长度、SHA256 与授权下载一致，失败路径清理。 | 自动化通过。独立实装 24 下载，浏览器 10 下载，全部内容核对。失败运行产物接口返回既有 409，页面无下载入口。 |
| 版本与运行历史 | 分页、刷新、详情、错误反馈，旧数据与精确数值展示。 | 自动化及真实详情、状态读取、精确版本展示和下载通过。 |
| 最新 UI | 当前风格、语言、桌面/平板/手机尺寸。新增输入、菜单、谓词编辑、状态反馈及下载流程可操作，检查键盘、焦点、标签和控制台错误。 | nebula/arctic/ember × 1600/1024/390 共 9 组布局通过，中英文、主题、标签和 Tab 通过。截图实际复核，覆盖阶段控制台与运行时异常为零。 |
| M2/M3 与迁移主流程 | 按适用完整门禁及受影响真实流程验证阶段事实、管理库保护、升级恢复、多 schema、预检幂等和有界修复。 | 本轮完整自动化通过。真实迁移、管理库升级恢复和修复沿前阶段独立证据，本轮未重跑这些真实流程。 |

真实 HTTP 验收需记录服务来源、DNS/地址映射、网络隔离、请求及页链。隔离 fixture 可验证真实 TCP/HTTP 与实际分页执行，公网权威 DNS、公共 HTTPS 和互联网服务行为按实际环境分别记录。恢复和取消语义沿既有 Wiki。[安装与运行](安装与运行.md) · [迁移与恢复](迁移与恢复.md)

## 5. 后续候选与当前能力边界

| 项目 | 当前范围判断 | 后续立项需要补充的契约 |
| --- | --- | --- |
| GAP-07 流程生命周期 | 搜索、幂等复制、定义包导入导出、精确差异和CAS恢复已实现并通过本轮真实浏览器。 | 归档、可复用资产及项目ACL进入EXP-15。 |
| GAP-08 逐节点指标 | 本轮后续候选。现有 step 行反映 run durable phase，逐节点输入/输出计量需扩展协议。 | run/generation/hash 归属、计数恒等关系、错误定位、样本与日志预算。 |
| SORT、DEDUP、JOIN、LOOKUP、AGGREGATE | 后续候选，当前节点词汇与实际 planner/runtime 支持范围分别判断。 | 比较与 NULL 语义、排序前提、重复键、行数扩增、内存/磁盘预算、取消与目标收尾。 |
| 节点样本预览、版本可视 diff | 精确JSON Pointer版本差异已实现，预检提供编译计划/schema，节点样本预览进入EXP-07。 | 真实转换采样、行/字节/时间/权限预算和目标副作用。 |
| 通用 HTTP 认证、分页与受控重试 | 公开 HTTP 输入使用地址策略与 Link 同源分页；`http-status-retry-v1` 已实际验收，每页 0～3 次，仅 429/503，支持 Retry-After、原绝对时限与逐次授权，缺省和 0 不重试。 | 认证与 offset/cursor 待扩展；200 正文失败不重放，公共 DNS/HTTPS 及同制品 admission/pinned 专项边界保留。 |
| CDC、增量游标、checkpoint 恢复 | 保留一期边界。 | source replay、目标确认 state、提交身份、状态兼容和恢复协调。 |
| UNKNOWN 自动对账或自动重放 | 当前保持人工核对及目标锁保护。 | 可验证提交事实、可信核对证据、并发审计与安全重跑条件。 |
| 任意 DAG、多汇、跨表原子事务 | 该阶段线性链单源单汇，FILE DAG 为 1–8 个 FILE 源、必须 UNION_ALL、单 JDBC 目标。 | 跨源与多目标的一致性、调度、状态和失败收尾。 |
| NDJSON 输出 | FILE/HTTP/JDBC→NDJSON 已真实交付，基础、STRING/NUMBER 和 TEXT/DATE/ASSERT 按 v7/v8/v9 选择。零行产物为 0 字节，下载 MIME 与扩展名已核对。 | 列式格式、压缩与远端对象存储继续按 EXP-05 逐卡交付。 |
| 客户端路径、文件名与覆盖策略 | 产物位置继续由操作员可信根与冻结 descriptor 控制。 | 路径授权、产物身份、发布事务、覆盖和下载权限需单独契约。 |
| CLOB/BLOB 映射观察 | 支持的 MySQL/PostgreSQL 真实元数据是否触发差异待定位。 | 真实类型反例、字段映射和前后端一致性证据。 |

上游的 checkpoint、replay、at-least-once 或 exactly-once 都依赖具体来源、目标、状态与提交契约。后续实现继续使用本项目已有幂等、fencing、提交事实和 UNKNOWN 保护作为边界。

## 6. 本轮最终验收表

本轮证据根为本机 `C:/Users/Admin/.codex/visualizations/2026/12/07/01a24e52-2694-74f3-a4f9-9e90555b6dac/etl-completeness/`，下表文件均相对此根。汇总入口为 `FINAL-ACCEPTANCE.md`。前阶段证据根为同级 `project-completion/`，其真实迁移、管理库和修复记录按原源码/包身份保留。

源码基线为分支 `codex/internal-stability-m0`、HEAD `e5092c8599c3f274e91167c98b7b0301d5668a85` 加当前未提交改动。后端 322、worker 125、前端 85 个输入与各冻结清单逐项一致，Git index 保持原状。

| 验收范围 | 输入与环境 | 命令/实际流程 | 执行、失败、错误、跳过及结论 | 日志/截图/读回证据 |
| --- | --- | --- | --- | --- |
| 最终源码 | 上述 dirty tree，三个模块冻结输入 | 当前路径、字节数与 SHA256 逐项核对，dist 与包身份读回 | 全部匹配，源码与 index 核验前后无变化 | `final-static-source/result.json`、三个 `*-freeze.json` |
| 后端完整检查 | Windows、Java 8 | `mvn -B verify`，工作目录 `sql-manager-backend` | 总数 2346，实际执行 2311，失败/错误 0/0，跳过 35，BUILD SUCCESS | `backend-verify-2.log`、`sql-manager-backend-windows-reports/` |
| ETL worker 完整检查 | Windows、Java 21 | `mvn -B verify`，工作目录 `sql-manager-etl-worker` | 总数 1951，实际执行 1905，失败/错误 0/0，跳过 46，BUILD SUCCESS | `worker-verify-1.log`、`sql-manager-etl-worker-windows-reports/` |
| Linux/POSIX 分支 | 同机隔离 Docker、只读依赖缓存、禁网、overlayfs、冻结源码 | 两模块各执行 `mvn -o -B -ntp -s /evidence/offline-settings.xml -Dmaven.repo.local=/cache clean verify` | 后端总数 2346、执行 2341、跳过 5。worker 总数 1951、执行 1950、跳过 1。两者失败/错误均 0/0 | `linux-full-verify/README.md`、对应 XML、日志和前后输入核对 |
| 前端 lint/tests/i18n/build | Node 20.13.0、项目锁文件、冻结生产 dist | `npm run lint`、`npm test -- --reporter=json --outputFile=...`、`npm run check:i18n`、`npm run build` | 815 测试通过、0 跳过。ESLint、978 键及构建通过。构建保留 5 条提示/告警 | `frontend-full-2.json`、`frontend-lint-2.log`、`frontend-i18n-2.log`、`frontend-build-1.log` |
| 文档检查 | README、Wiki、队列、两组研究及来源索引 | 最终文件链接、锚点、来源元数据、空白及文档增量秘密扫描 | 95 条来源及最终文档的逐项检查结果由 `final-documentation/` 记录 | `final-doc-audit/` 为首轮，`final-documentation/` 为本轮收口 |
| 浏览器与真实服务 | Chromium 153.0.8010.12 私有 pipe，生产前端、真实 API/worker，PG16.15/MySQL8.4.11 | 9 个源汇 MIXED、精确/复合条件、typed 输入、两类 MAP、自定义 ID、两次预期故障及真实 null DEFAULT | 16 个唯一运行，14 SUCCEEDED，2 预期 FAILED/ROLLED_BACK。所覆盖阶段控制台/异常 0 | `real-runtime-2/browser-*`、`browser-independent-review/` |
| 独立目标与产物读回 | 同包独立验收者 `/root/worker_full_verify`，另由 root 读回浏览器结果 | 同一 Windows 主机的独立 Linux Docker 实装，psql/mysql CLI 和 Python Decimal 全字段核对 | 独立实装 39/39、0 跳过，49 数据库行、24 下载/96 行。浏览器另核对 16 数据库行、10 下载/31 行，20 个数据/确认文件集合精确匹配 | `independent-install/result.json`、`browser-independent-readback/result.json` |
| 最新 UI | nebula/arctic/ember，1600×1100、1024×768、390×844，中英文及深色主题 | 真实输入、菜单、标签/Tab、9 组布局与稳定截图人工复核 | 9 组无横向溢出，新增常量与复合条件控件可操作 | `real-runtime-2/browser-layout-final-1796635633228/`、`real-runtime-2/browser-visual-final-1796635735324/` |
| 最终差异与交付 | 实现者 root、独立静态/实装验收者 | 540 产品源码/配置空白检查，33 变化/新增文件增量 Gitleaks，冻结包及 49 文件 dist 核对 | 空白 0、秘密命中/错误 0/0，运行源码调试候选 0，包与 dist 匹配 | `final-static-source/ACCEPTANCE.md`、最终 manifest |

| 外部或历史未验项 | 本轮状态 | 实际原因、适用环境与证据 |
| --- | --- | --- |
| Windows ACL 三项 | 未执行 | Windows Java 8 宿主缺 native fileKey，`windowsInheritedMutationGrantsAreNotIgnored`、`windowsExistingAssetAclIsCheckedRatherThanAssumingInheritance`、`windowsUntrustedMutationAllowIsRejectedEvenBesideADeny` 均按真实跳过保留。 |
| Oracle/HighGo/SQL Server/达梦真实版本组合 | 未验 | 本轮实库环境为 PG16.15/MySQL8.4.11，其他供应商须具备对应驱动、版本及专属测试实例后另验。 |
| 公网权威 DNS、公共 HTTPS、互联网 HTTP 服务 | 未验 | 本轮 HTTP 使用内部隔离 bridge 与容器 hosts，真实执行生产解析/传输/分页和回滚路径。 |
| 生产主机、远端 CI、提交与发布 | 未执行 | 本轮完成本地源码、包与隔离实装验收，工作树保持未提交。 |

默认 Surefire 未选择 worker 的 `JdbcDecimalRealChainIT`，前阶段的 18 项独立 IT 不计入本轮 1951 项。本轮真实 JDBC 与文件证据来自独立实装及浏览器读回。Windows 与 Linux 的平台互补覆盖仍保留上述三项 ACL 缺口。

独立实装的最终 39 个唯一用例由同包 run-2 的 36 项与 run-3 的 3 项组成。浏览器的最终覆盖也由多个阶段的已通过前缀及补验组成。各次验收脚本失败、原始退出码和修正原因均保留，汇总没有把中途失败的整次尝试改写为全绿。后续校验已改为完整谓词语义、既有 409 契约、实际错误提示位置及翻译后的语言选项。

| 冻结交付对象 | 字节数或文件数 | SHA256 |
| --- | --- | --- |
| `sql-manager-backend-1.0.0.jar` | 53832923 字节 | `360f6de9b4657e25adc8429333cdfb0157194483babee6470e0a4e561bcf4232` |
| `sql-manager-etl-worker-1.0.0-SNAPSHOT.jar` | 10129563 字节 | `b7627f9c47871614133f69265cfec14312b873794a11ee4767329e6196f81293` |
| `frontend-dist` | 49 文件 | aggregate `bdd4bfed4f2bb35b5a34c87de2ae43af6a58186d3989f2a109fe4bd952c03066` |

构建产物与源码关联包含包名、大小、SHA256、运行进程及部署位置。失败保留首个失败，修复后追加新输入和证据。执行 Maven 等构建后的产物清理沿项目全局约定，运行中的验收对象需有可确认归属。

## 7. 六项目调研基准与许可

调研基准为 2026-12-07 获取的固定提交。release API 观察值记录当次查询结果，具体能力绑定固定 commit。详细调研保留官方来源、读取时间、内容哈希、相关行号、本地读取状态和运行限制。

| 参考项目 | 固定提交 | release API 观察 | 许可与来源 |
| --- | --- | --- | --- |
| Apache NiFi | `814fd2540fbb4643793a4f55336d20196b9e5d00` | `rel/nifi-2.13.0`，2026-11-26 | Apache-2.0。[LICENSE](https://github.com/apache/nifi/blob/814fd2540fbb4643793a4f55336d20196b9e5d00/LICENSE) |
| Airbyte | `c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b` | `v2.0.0`，2025-10-15，endpoint 观察 | ELv2，含 hosted/managed service 限制，连接器逐项核对。[LICENSE](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/LICENSE) · [许可 FAQ](https://github.com/airbytehq/airbyte/blob/c632bc13a7e8d9df15b8cbc8d70a2bb3d085a98b/docs/community/licenses/license-faq.md) |
| Meltano / Singer SDK | Meltano `c08d9570fef6a1738402eb3ee8da46001bd3c507`，SDK `380348e1844d01d611d1c7efc6c33e580e5f76da` | Meltano `v4.4.1`，2026-10-07。SDK `v0.54.9`，2026-10-19。 | Meltano MIT，SDK Apache-2.0，各 tap/target/依赖分别核对。[Meltano LICENSE](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/LICENSE) · [SDK LICENSE](https://github.com/meltano/sdk/blob/380348e1844d01d611d1c7efc6c33e580e5f76da/LICENSE) |
| Apache SeaTunnel | `cdf794f5da5867760db0d2efe0253fb023b6e5db` | `3.1.0`，2026-11-17 | Apache-2.0。[LICENSE](https://github.com/apache/seatunnel/blob/cdf794f5da5867760db0d2efe0253fb023b6e5db/LICENSE) |
| Apache Hop | `67e2ab2780581b3b806c8231ca2dc981b7f2cf87` | `2.20.0-rc1`，2026-10-27。API prerelease=false，标签含 rc，按候选版记录。 | Apache-2.0。[LICENSE](https://github.com/apache/hop/blob/67e2ab2780581b3b806c8231ca2dc981b7f2cf87/LICENSE) |
| Alibaba DataX | `6018cd1423eb39750f2c4371a3731baf74e951fc` | `datax_v202309`，2023-09-13 | 根 license.txt 声明 Apache-2.0，API NOASSERTION 为未识别结果。[license.txt](https://github.com/alibaba/DataX/blob/6018cd1423eb39750f2c4371a3731baf74e951fc/license.txt#L3) |

Singer 规范补充依据为 `f795829cf36565d10c79a454f65533e9f3454f0e` 的 SPEC 0.3.0，其仓库许可元数据为 null。Meltano 旧 Web UI 在 v2.12 弃用、v3 移除，Cloud 属独立产品范围。许可判断继续按实际采用项目和组件确认。[Singer SPEC](https://github.com/singer-io/getting-started/blob/f795829cf36565d10c79a454f65533e9f3454f0e/docs/SPEC.md) · [Meltano v3 迁移](https://github.com/meltano/meltano/blob/c08d9570fef6a1738402eb3ee8da46001bd3c507/docs/docs/guide/v3-migration.md)

NiFi 的生命周期与诊断、Airbyte 的配置发现与目标确认 state、Meltano/Singer 的 capability 和 schema/record 转换、SeaTunnel 的组合矩阵与错误分类、Hop 的类型转换/预览/状态算子约束、DataX 的 Reader/Writer 和脏数据计量，为本轮转换复用及候选范围提供设计依据。详细报告按调研时状态保留，最终项目实现与验收由本表及队列关联。[NiFi/Airbyte/Meltano 调研](../research/etl-reference-nifi-airbyte-meltano/research.md) · [对应来源索引](../research/etl-reference-nifi-airbyte-meltano/sources.json) · [SeaTunnel/Hop/DataX 调研](../research/etl-reference-seatunnel-hop-datax/research.md) · [对应来源索引](../research/etl-reference-seatunnel-hop-datax/sources.json)


## 7. 商业及开源 ETL 扩展验收（2026-12-07）

此前各节保留 `etl-completeness/` 原源码与包的验收事实。本节对应 `etl-expansion/` 的新冻结产物，能力对照扩展为28项，官方索引含商业55条与开源42条，共97条。本轮已联网获取65篇商业官方正文，全部能力关联源码和EXP-05～16正式任务卡。[扩展矩阵](../research/etl-expansion-matrix/research.md) · [来源索引](../research/etl-expansion-matrix/sources.json) · [需求](../../需求.md#11-etl-扩展需求2026-12-07) · [任务队列](../../VIBECODING.md)

| 本轮交付 | 当前验收 |
| --- | --- |
| 作业生命周期 | 名称/描述字面搜索、幂等复制、精确定义包导入导出、JSON Pointer差异与CAS恢复通过，复制/导入建立独立revision1，恢复保留当前名称/描述。成功导航误触发离开确认已有有效首红、修复和两项回归。 |
| 新转换 | TEXT、DATE、ASSERT已接通九种来源/输出cap。九组合API实测TEXT TRIM+ASSERT，DATE实测为FILE→JSON_ARRAY浏览器，其余动作与类型/单位边界由自动化覆盖。新增cap分别为 `file-chain-v4`、`http-chain-v3`、`jdbc-chain-v3`、`file-output-v5/v6`、`http-file-output-v5/v6`、`jdbc-file-output-v5/v6`。FILE→JSON_ARRAY由真实浏览器完成编辑、保存重开、预检、发布、运行和下载。 |
| Windows完整门禁 | backend2698总数、2663执行、35跳过，worker2116总数、2070执行、46跳过，失败/错误均0，BUILD SUCCESS。 |
| Linux/POSIX完整门禁 | backend134suites、2698总数、2693执行、5跳过，worker53suites、2116总数、2115执行、1跳过，失败/错误均0，exit0，源码前后相同。 |
| 前端门禁与最新UI | 30suites/842tests通过、0跳过，lint/i18n1022/build通过。三主题×1600/1024/390共9布局，中英文、标签/Tab、恢复确认和生命周期入口通过，另补6组稳定深色截图并实际目视。 |
| 真实运行与独立读回 | API15个唯一运行，9成功、6预期FAILED/INVALID_VALUE/ROLLED_BACK。独立核对12数据库行、6份API下载24行、2份浏览器下载4行。16个产物数据/确认文件完整对应，失败目标0行、临时或未知产物0。 |

本节证据根为本机 `C:/Users/Admin/.codex/visualizations/2026/12/07/01a24e52-2694-74f3-a4f9-9e90555b6dac/etl-expansion/`。完整门禁为 `backend-full-first.log`、`worker-full-first.log`、`frontend-final-*.log` 和 `linux-full-verify/summary.json`。实际API汇总为 `real-runtime/api-expansion-1796641701658/results.json`，独立读回为 `independent-readback/result.json`。最终身份、独立复核、文档检查和资源清理由 `FINAL-ACCEPTANCE.md` 关联。

浏览器覆盖采用 `browser-expansion-1796640420683` 的转换/恢复成功前缀、`browser-expansion-remaining-1796641052280` 的生命周期与9布局成功补验及 `browser-dark-final-1796641641421` 的6组稳定深色结果。前两轮脚本语法/定位器、API预期前缀/内部异常名和CSV空值解析首红均保留，未将中途退出整次计作通过。实际控制台和运行时异常在已覆盖成功阶段为0。部署环境与未验平台沿兼容性矩阵登记。

## 9. NDJSON 交付与专业 ETL 界面改造（2026-12-08）

本节追加 `etl-expansion-next/` 对应产物的验收与在途状态。第 3、4、6 节和商业扩展验收节的 CSV/JSON_ARRAY、测试总数及布局记录保留各自原包范围。本次专业 ETL 页面排版、菜单分组和工作区布局处于实施中，验收待补。

| 当前事项 | 状态与证据 |
| --- | --- |
| NDJSON 输出 | FILE、HTTP、JDBC 三类来源的 NDJSON 基础 v7、STRING/NUMBER v8、TEXT/DATE/ASSERT v9 已接通。API 共 27 个运行，24 成功、3 预期失败，独立核对 24 份下载全文，共 84 行，其中 18 份 NDJSON 包含 3 份零行零字节文件。新增 48 个产物数据/确认文件集合精确对应，失败运行确认文件与临时/未知文件均为 0。 |
| NDJSON 真实浏览器 | Chromium 153 正常编辑、保存、预检、发布、运行和下载，17 项检查、52 次请求通过。独立核对高级转换产物 241 字节/2 行与空产物 0 字节/0 行，精确 INT64、DECIMAL、日期、Unicode 和 null 一致。 |
| HTTP 受控重试 | 已实际集成并导入主树，127 项真实 API、25 项正式 UI 检查及独立 HTTP/SQL/文件读回通过。每页 0～3 次，仅 429/503、Retry-After、受控退避、原绝对时限、逐次授权与取消；原包身份和未验边界继续保留。 |
| UI 官方结构研究 | Airbyte、Apache NiFi、Azure Data Factory、Apache Hop 共 4 产品、9 篇官方正文、22 条精确短引。20 条检索记录包含 12 个 HTTP 200 和 8 条保留失败，原矩阵 97 条来源逐项保留。离线取证一致性校验 114/114 通过。 |
| 专业 ETL 界面 | 实施中，验收待补。采用数据开发、数据资源、运行运维与系统管理分组，作业内安排设计、已发布版本和运行历史。待验证正常菜单路径、节点配置、真实监控数据、分页与详情、版本/运行操作、中英文、主题、响应式、键盘/焦点及控制台。 |

官方资料支持开发、资源管理和监控分区，以及运行列表向步骤详情下钻。运行运维入口需要真实跨作业查询，结果摘要、步骤状态和产物沿已有数据契约展示。`batchedRows` 使用批写行含义，UNKNOWN 与 COMMIT_OUTCOME_UNKNOWN 沿既有状态和目标保护。调度、告警、项目 ACL 等能力按相应任务卡交付。官方事实、当前源码映射和短引记录见补充研究索引。[扩展矩阵](../research/etl-expansion-matrix/research.md#6-ndjson-与专业-etl-ui-状态更新2026-12-08) · [来源与证据索引](../research/etl-expansion-matrix/sources.json)

本节证据根为本机 `C:/Users/Admin/.codex/visualizations/2026/12/07/01a24e52-2694-74f3-a4f9-9e90555b6dac/etl-expansion-next/`。NDJSON 记录为 `ndjson-api-independent-green/result.json` 与 `ndjson-browser-independent-green/result.json`，取证索引为 `professional-ui-research/sources.json`，短映射为 `professional-ui-research/current-ui-mapping.md`。来源索引的 `nextIterationAcceptanceEvidence` 和 `professionalUiResearch` 保存逐文件 SHA256 与状态。当前 UI 的最终源码、包、浏览器与视觉验收仍待补齐。


### 2026-12-08 EXP-06A A3a source/chain/DAG 采集（阶段）

真实 FILE/HTTP/JDBC source 的 typed delivery、TransformChain 与 DAG UNION_ALL 实际到达已接入可选 run 内采集器，HTTP nodeId 来自已验证的冻结 source。source read/close 错误与下游 callback 错误分开，独立 late close 错误保留安全事件；不伪造逐行 rejected。零行、过滤后的下游零、fanout 重复到达和跨 run 隔离均有有效回归。首红依次保留缺 nodeId 编译错误及 late close 归属断言失败；修复后受影响 worker 352 项、343 实际执行、0 失败/错误、9 平台 skip，冻结输入未变，限定 sweeper 退出 0。此阶段 sink 仍未确认真实写入，生产协商/RESULT 持久化后 ACK、正式 UI 及新包验收仍待接续，不称 EXP06 完成。证据沿 etl-metrics-collection/r1/；接管聊天 01a251f7-d440-7291-b9a1-de7e11ef4489，初始压缩实查 0/0，goal active。


### 2026-12-08 EXP-06A A3b sink 观察与 source 生命周期修正（阶段）

JDBC sink 将 input 与已确认 batch output 分开记录，只有 executeBatch 的逐项结果和 warnings 均通过才完成 output；失败批次保留未决 input，不伪造逐行 rejected。旧 JDBC_SOURCE→MAP→JDBC_SINK 路径同步记录真实工作。FILE sink output 表示编码成功，不表示发布或事务提交；source read/close 错误与 sink 写入/关闭错误分别归属。独审发现的 Observed(raw)→Chain 组合边界已补有效首红（3 个断言失败）：回调生命周期检查与计量现在在同一同步门内，终态/异线程/重入/吞首错后的额外回调不再增数，正常交付后的下游错误仍保留身份且不记 source 错误。另保留写语句独立 close 归属首红（52 项中 1 失败）及修复。

最终受影响 worker 门 506 总、493 实际执行、0 失败/错误、13 平台 skip，冻结输入未变，限定 sweeper 退出 0。证据沿 etl-metrics-sinks/{lifecycle-red,lifecycle-green,jdbc-close-red,final-lf}/。本阶段尚未激活生产协商、RESULT 诊断事务后 ACK 或正式 UI；新包与实际运行验收仍待执行，EXP06 与整体 goal 保持开放。


### 2026-12-08 EXP-06A A3c 生产诊断接线（阶段）

EtlRunService 仅为任务 worker 子进程请求节点诊断；新版 worker 显式 offer 后才在 START 选择 v1，无 offer 的旧 worker 保持旧 HELLO/RESULT 路径。worker 从已验证冻结 definition 注册全部真实节点，未到达节点保留实际 0，并将可选采集器传至 FILE/HTTP/JDBC、转换链、DAG 和各 sink 的真实执行入口，不从摘要反推。旧 JDBC MAP ID 同样来自冻结节点。

RESULT 在原 nonce/seq/generation/hash/fencing 校验后，摘要与独立 schema5 诊断由 recordResultObservation 同事务保存，成功返回后才发送首个 RESULT ACK 字节；失败不发该 ACK，也不降级已持久终态。未协商时仍走原七字段 summary。新增回归保留协商/事务前 ACK 首红；worker 接线门214项、backend会话/服务/协议/存储门70项均实际执行，0失败/错误/跳过，冻结输入相同且限定 sweeper 退出0。service 测试中另一个失败来自 fixture 缺 maxRows，按有界契约补齐，生产校验未放松。

证据沿 etl-metrics-runtime/{activation-red,activation-green,session-red,service-red,session-service-green,session-service-green-r2}/。这些门含协议替身与提前取消，不等于新metrics实体包真实运行或正式UI验收；同包 FILE/HTTP/JDBC/DAG 成功、失败、取消、独立持久化读回及正式UI仍待执行，EXP06及整体goal继续开放。

### 2026-12-08 EXP-06A 正式节点诊断与新包验收

正式运行详情提供版本化节点 input/output/dropped/rejected、固定安全码及从 0 开始的 rule/field 索引。真实 0 保留；历史缺诊断、未知版本和损坏数据明确不可用，不推算补零，也不通过技术 JSON 展示原始诊断。输入可能含批写未决记录，output 不代表事务已提交或文件已发布；schema5 独立诊断与原七字段摘要、提交握手仍分别保留。

新 metrics 包真实 FILE/HTTP/JDBC/DAG 成功、失败、取消等 16 例通过，API 与独立 SQL 的 run/generation/hash/摘要/诊断一致，30 条 SQL 均退出 0，5 份文件全文、UTF-8 SHA256 和长度一致。复用原已独审运行，不因前端修复重跑后端。DAG 合同仍限 FILE_SOURCE、已允许转换、UNION_ALL、JDBC_SINK；FILE/DAG 取消无逐节点 CANCELLED 事件的事实保留，按终态 CANCELLED/ROLLED_BACK、目标 0 和未伪造 rejected 核验。初轮 COMMIT_OUTCOME_UNKNOWN 原证继续保留。

前端旧全量门 1038 实际通过作为既有证据；本次最终冻结 88 个生产输入，相关门 394 实际通过、0 失败/跳过，lint/i18n/build 均退出 0。52 文件新 dist 身份为 `7b564bc3ec0c917088bc7afda8e72df1753ae19c7cffb7cc3b0475960a0cd843`。同产物浏览器 27 项检查和中英文各 1280×600、390×640、1280×400 共 6 组键盘焦点序列通过，控制台/运行异常 0；已查看窄屏、短屏、未决失败、取消、暗色零值、历史和安全事件实图。焦点遮挡首红、仅 margin/同步 focus 不足的中间失败均保留；最终随响应式重排保持表头可见，离开表格不抢焦点，移除表格释放观察器。

证据沿 `etl-metrics-package-r1/runtime/{metrics-api-1796674699875,focus-bilingual-new-r11,browser-formal-new-r12}/` 与 `etl-metrics-ui/focus-r11/`。历史无诊断用受控 schema5 行夹具，非旧 binary 执行；future/invalid/8-events 仅 presentation-only response override，不称协议或持久化实装。backend/worker 原 JAR 未变；打包 skipTests 不计测试执行。原 Windows POSIX/ACL skip、同制品 admission/pinned、COUNT/records NOT_RUN、其他连接器和 EXP-06B/06C、EXP-07～16 仍开放，本阶段验收不代表完整 ETL 交付。

### 2026-12-09 EXP-06B 质量策略、独立拒绝产物与新包实装验收

九类源汇组合已支持版本化 `WARN`/`DROP` 及精确次数/基点比例阈值；专用 `file-output-v9-quality-reject-v1` 支持 `FILE_SOURCE → ASSERT(REJECT) → NDJSON FILE_SINK` 双暂存、单次发布许可、同句柄 typed 内容核验、schema6 `t_etl_run_reject` 三观察同事务持久化、独立角色授权下载与正式设计器/详情面板。生产 `non_null` Jackson 下缺失拒绝观察的 `data:null` 显式保留已完成先 RED 后 GREEN 修复（提交 `2a001f9da107eae3907cd7a5ce33f2c7c4622ab7`）。

冻结实体包 `reject-packages-r2`（backend `1aa79ab17065d22219bc2179174b65e358b5a04385a45c0d41021df777d4ba0f`、worker `473694a309a972c8edb2b6fb84147c91ad79263008aa54657861ed04e4287c53`、52 文件 dist `78e96d459bc96d320460602049f9fc11b2a059117a4228ea1d1d6df326152de8`）在隔离 Linux Docker 环境 `reject-install-r6` 完成 4 正例、11 负例、26 权限检查、5 次真实浏览器原始 Blob 下载、12 组中英亮暗响应式焦点矩阵与 30 张截图逐张目检，退出码与视觉问题均为 0。证据与保留首红见 `etl-quality-reject-delivery/` 及 [质量策略合同](../research/etl-expansion-matrix/quality-policy.md)。
