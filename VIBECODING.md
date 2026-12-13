# 内部稳定使用任务队列

目标：迁移结果可验证、失败可解释、恢复不盲目重放，适合内部长期使用。
方案来源：2026-10-31 项目分析及用户确认；用户已授权开始并行实施。

## 当前批次与归属

- 分支：`codex/internal-stability-m0`；起点：`e5092c8`。
- 2026-10-31 初始协调聊天为 `01a1904d-5bbf-70a0-80ea-49ac02123826`，下方保留该阶段证据。
- 2026-12-07 继续沿现有未提交实现完成 ETL、新界面与 M2/M3，当前验收范围见本页新增的本轮记录。
- 2026-10-31 阶段开始检查：原生成功压缩次数 0，次数已知。
- 2026-10-31 13:08（Asia/Shanghai）阶段结束检查：原生成功压缩次数仍为 0，次数已知；M0 已通过本批适用门禁，下一批从 M1-01 开始。
- 后端校验、修复接口/报告页面、迁移向导分别由独立实现者处理；协调者负责词条、CI、文档与整合。
- 同一文件只有一个写入者；生成产物的构建与消费该产物的验收依次执行。
- 2026-10-31 的集成与浏览器使用隔离合成数据。2026-12-07 的验收使用本机专用 Linux 运行环境、隔离 PostgreSQL/MySQL 及合成静态数据，真实浏览器连接独立后端。

## 不变量与任务卡标准

1. 查询、转换、提交或结果持久化失败不能产生“通过”或虚构的任务已提交反馈。
2. 用户选择、预览、提交及校验范围必须绑定同一数据源、表、过滤条件和映射。
3. 未知提交保持人工核对保护；不能以 COUNT 相等、点击确认或清除失败码代替对账。
4. 同一管理库只允许一个后端实例，以物理会话锁和持久 owner 拒绝第二实例。保护失效后关闭就绪与接单，离线接管须确认旧进程、worker 和 JDBC 全部退出并独立对账。
5. 每卡记录目标、修改范围、前置依赖、正反验收、文档、证据与回退限制。
6. 状态区分：待执行、实现中、本地门禁通过、真实环境通过、产物验收通过、受阻。
7. 逻辑缺陷先证明回归用例能暴露旧行为；源码构建不替代真实库、浏览器和发布包验收。

## 队列

| ID | 工作与验收目标 | 前置依赖 | 状态 |
| --- | --- | --- | --- |
| M0-01 | COUNT 异常/超时不能报一致；报告区分执行失败与数据差异，未知计数不显示为实测 0 | 无 | 本地门禁、隔离 H2 HTTP 通过 |
| M0-02 | 未实现的修复返回明确能力码，页面说明且不提交虚构任务；报告识别未判定状态 | 无 | 本地门禁、H2 HTTP、合成浏览器通过 |
| M0-03 | 源库切换隔离时间配置与异步响应，旧上下文不得覆盖新选择 | 无 | 组件回归通过；真实库未验 |
| M0-04 | M0 阶段默认目标 schema 单选，预览/提交一致，同名目标冲突提交前拒绝 | 无 | 历史组件回归、合成浏览器通过；当前显式映射见 M3-01 |
| M0-05 | 统一能力说明；CI 接入已有 check:i18n；任务与证据可接续 | 与 M0 同步 | 本地检查通过；远端 CI 未运行 |
| M1-01 | 校验策略、迁移范围、结构化明细、报告历史与有界异步任务闭环 | M0-01 | 本地门禁、PG17.6 隔离实装及真实报告浏览器通过 |
| M1-02 | 恢复真实用户身份、按角色展示操作、补列表轮询与过期提示 | M0 | 本地门禁、身份/权限/断线/跨标签浏览器通过 |
| M1-03 | 隔离真实库迁移与独立读回；覆盖暂停/恢复、重启与可靠差异检出 | M0 | 历史 PG17.6 子集通过；本轮 PG16.15/MySQL8.4.11 双向迁移、暂停/恢复、重启及独立读回通过，其他供应商组合待验 |
| M1-04 | 真实浏览器主流程及权限、断网、失败分支 | 对应功能 | 历史身份/权限/轮询子集通过；本轮隔离真实后端的向导、ETL 与修复流程见最终证据清单，各版本与权限边界按已验范围记录 |
| M2-01 | 只读未知提交诊断包、数据/结构/校验阶段状态、约束独立幂等重试 | M1、持久化升级方案 | 已实现阶段事实、脱敏管理记录诊断与代次约束重试，本地完整门禁通过 |
| M2-02 | 恢复与调度之前拒绝第二实例；保护失效停止接单，接管仍确认旧 worker 退出 | 现有恢复回归 | 已实现会话锁、持久 owner 与失效关闭，隔离实装确认停机、独立对账和 JDBC 归零后精确清理 owner |
| M2-03 | 管理库版本记录、兼容检查、升级中断重跑及备份恢复 | 实库基线 | PG16.15/MySQL8.4.11 隔离管理库各 4 项通过，覆盖 v3 显式升级、中断重入、v4 原生备份恢复及 future99 拒绝 |
| M2-04 | 同源码 jar/dist/版本清单/SHA256，独立安装启动与关键流程 | M1、升级方案 | 前阶段 revision2 独立实装 15 项通过；本轮 ETL 冻结包独立实装 39 项通过，532 个输入及 49 个前端产物逐项匹配 |
| M3-01 | 固定数据集性能对照、预检报告、模板与显式多 schema 映射 | M1/M2 | 只读预检、v1 模板、逐源 schema 映射及幂等创建已实现并通过回归；固定 20000 行对照完成，保留测量结论 |
| M3-02 | 可信差异清单、修复预览、限定范围写入、提交保护与复验 | 校验与恢复实库验收 | restricted typed repair 已实现；真实浏览器 9 项通过，覆盖 INSERT/UPDATE/DELETE、COMMITTED/MATCH、幂等与历史保留 |

`BatchReader.readPkMinMax`、COUNT、普通及分片读取现共用括号化的持久 WHERE/时间范围，原 OR/时间组合的规划区间问题已修复并有回归。固定 20000 行性能对照使用独立静态数据、不同批次及独立全文读回，结论仅适用于该测试环境，默认调度与批次参数沿用当前配置。

M1 实库基线可先建立 MySQL→PostgreSQL 与反向的合成静态数据链；实际主用的 Oracle/瀚高等组合必须另外验收，不能用 H2 或其他数据库的结果替代。在线源变化与一致快照单独定义前提。

## M0 历史基线与证据

- 修改前：后端 `mvn -B -ntp -o -f sql-manager-backend/pom.xml verify`，545 测试，0 失败/错误/跳过。
- 修改前：Node 20 下 ESLint、17 个 Vitest 测试、498 个 i18n 键检查及生产构建通过。
- 后端新增回归先 RED：27 执行、18 失败、0 错误；修复后完整 `verify` 为 573 执行、0 失败/错误/跳过（含同时间报告真实 MyBatis/H2 回归）。
- 前端新增报告与向导回归先 RED；最终 Vitest 44/44、ESLint、510 个 i18n 键检查和生产构建通过。缺失静态翻译键的负向探针确实被 `check:i18n` 拒绝，探针随后删除。
- 交叉审查额外复现并修复：同时间报告可能读回旧通过结果；返回修改目标后同一唯一表无法重新预览。两项均先 RED 再 GREEN。
- 真实包在 Windows/Java 8 上以独立内存 H2 启动，实际 HTTP 验证 health/login、不存在路径 404、失败报告持久化与脱敏、同时间报告新 ID 优先、修复业务码 501 及原 400/404。失败任务为合成缺失项目场景，不是实际源/目标迁移。
- 无头 Chromium 通过真实 Element Plus 操作验证未判定报告、禁用修复、目标单选、选择表与返回修改目标后的重新预览；浏览器使用合成 HTTP fixture，无页面异常或控制台错误，不代表真实 JDBC 或端到端迁移验收。
- 后端/前端完整日志位于本机临时目录 `super-sql-m0-backend-final-20261031.log`、`super-sql-m0-frontend-final-*-20261031.log`。
- HTTP/浏览器脚本、JSON 结果、截图、构建与源码 SHA256 清单位于本机 `C:/Users/Admin/.codex/visualizations/2026/10/31/01a1904d-5bbf-70a0-80ea-49ac02123826/`，只含本轮合成数据。实体发布安装与真实数据库验收仍未执行。

## M1 历史批次

用户已授权继续并行 M1-01/M1-02，保留全部 M0 未提交改动。阶段开始复核原生压缩次数仍为 0。

- 后端实现者独占校验器、校验服务、DTO、控制器与对应测试；身份实现者独占 store、认证 API、路由、App/Login 与会话拦截器；页面实现者独占任务详情、报告及轮询。
- 协调者负责其余业务页的权限入口、词条、文档、HTTP/浏览器与最终整合。前后端各只有一个测试/构建调度者，避免生成产物互相覆盖。
- 校验源范围取任务保存的 WHERE/时间窗口；目标范围明确为 `FULL_TARGET_TABLE`，要求专用目标，不把源方言过滤条件直接套到目标。
- 每个 job 执行一种策略：行数、单列主键集合、按主键前 N 行字段抽样。拒绝不支持的请求或范围，不把主键集合等同于字段全量一致。
- 新界面传 `async:true`；旧同步调用保留结论协议。jobId=reportId，报告保存范围快照、执行状态、覆盖范围和结构化差异。
- 历史旧报告保留结果与计数，范围标记未知，不从当前任务配置伪造历史范围。
- 身份未确认时不开放业务页面；旧 token 或旧会话代次的迟到响应不得改变新会话。VIEWER 可读项目/任务/报告/映射/配置，不能访问数据源与审计；ADMIN/DBA 才能操作迁移与映射，系统配置写入和审计仅 ADMIN。恢复时角色漂移要求重新登录，跨标签会话变化撤销旧身份后重验。
- WS 不可用或列表全待执行时仍周期刷新列表；慢请求合并，分页/筛选/卸载后旧响应失效；进度请求有预算和并发上限。

### M1 验证与收尾

- 2026-10-31 13:42（Asia/Shanghai）阶段结束检查：原生成功压缩次数 0，次数已知；本轮服务监听与一次性初始化密码文件均已核验为 0。
- 后端最终 `mvn verify`：625 执行、0 失败/错误/跳过；前端完整 13 suites、126 测试通过，ESLint 通过，578 个中英文键与静态引用通过，最终生产构建通过。
- 交叉审查的 UTF-8 报告容量、暂时管理库故障、队列拒绝丢占用、同 token ABA、跨标签会话、401 深链、身份角色漂移均已补有效回归并验证修复。创建入口静默丢 WHERE、OR/时间组合计数、仅上界表达式也已先 RED 再 GREEN。
- 真实库验收由协调者独立于实现者执行：本机新建 PostgreSQL 17.6 专用集群和两个数据库，管理库为独立内存 H2。已复制最终 jar 到独立运行目录启动，未操作既有数据库或用户实例。
- 实际 WHERE+时间迁移得到两行；异步行数结果按同一范围一致。修改非键字段后主键集合仍一致，前 N 字段抽样检出差异；删除目标键能检出，原历史报告及 scope 不被后续数据变动覆盖。客户端 scope 覆盖请求被拒绝，旧 checkTypes:[1] 返回同步结论。
- 真实 PostgreSQL COUNT 被本测试独占锁阻塞时，通过作业取消在锁释放前终止，持久结果为 CANCELLED/3、计数未知；随后浏览器用真实账号读取已安装后端和实际 PG 差异报告。独立集群和后端已正常停止。
- 合成浏览器另验 VIEWER 刷新/深链、无 WS 且全待执行时发现外部启动、身份网络失败重试、真实第二标签切换账号/退出同步，及报告策略选择/精确历史/取消流程。页面与控制台无错误；这不等于全部数据库或浏览器矩阵完成。
- jar SHA256：`45E2D173943ADB06D1EF859906CF522E7E430B83F7A805E594AE970300CB6400`；版本 1.0.0，源码基于 e5092c8 加当前未提交改动。冻结清单见本机证据目录 m1-artifact-manifest.json。
- 证据目录沿用本机 `C:/Users/Admin/.codex/visualizations/2026/10/31/01a1904d-5bbf-70a0-80ea-49ac02123826/`：m1-postgres-result.json、m1-browser-result.json、m1-report-browser-result.json、m1-live-postgres-report.png。PG 合成运行数据/日志位于结果文件记录的 D 盘独立运行目录；一次性初始化密码文件已删除。
- 最终完整日志：`C:/Users/Admin/AppData/Local/Temp/sql-manager-m1-filter-final-verify.log`、`super-sql-m1-final-test-20261031.log`、`super-sql-m1-final-build-20261031.log`。远端 CI 未触发，分支尚未提交或推送。

## 2026-12-07 本轮实现与验收

- 最新前端沿用项目工作台，迁移向导增加逐源 Schema 映射、实时预检、配置模板与一次幂等创建。项目详情提供阶段与诊断、脱敏包下载和独立约束重试，校验页提供可信修复预览、确认、状态及历史。
- 阶段事实绑定任务和 `executionGeneration`，历史缺记录返回 `UNKNOWN`。诊断只读取管理记录，游标仅提供存在标记和 SHA256，人工步骤与未确认提交证据一起保留。
- 预检通过表示没有 `FAILED`，仍可含 `UNKNOWN`。检查使用 JDBC 元数据与 SELECT，写入/DDL 权限、磁盘配额、锁和实时数据冲突仍需实际执行验收。模板仅保存白名单配置，导入后重新预检。
- 新向导使用 `create-checked` 在一次管理库事务中提交幂等申请、项目及所有任务，创建前复核数据源与预检摘要。旧的独立创建接口继续兼容原调用方式。
- restricted typed repair 使用服务端持久类型化清单，限定 MySQL InnoDB/PostgreSQL 小表、单标准有符号整数主键及保守兼容列。每端最多 500 行、最多 100 项变更及 64 列，目标须专用并确认源静止。旧 `/validation/{reportId}/repair` 保留 `501`。
- 同一修复 UUID 最多一次目标事务，提交或复验结果不确定时保留 `UNKNOWN`，已确认提交保留 `COMMITTED`。原校验报告结论保持历史事实，修复结果和新校验分别保存。
- 暂停先 CAS 状态并中断源读，目标事务交由 worker 收尾。目标提交已确认后，匹配的 `commitPending` 断点仍可在暂停/取消中状态推进，用户状态保持原值。MySQL `TIMESTAMP` 按时间点读取，写无时区目标以 UTC 日历字段表达，`DATETIME` 保留日历语义。
- revision2 后端 Windows/Linux 各 132 suites、2295 tests，0 失败/错误，分别跳过 35/5 项。其中 ACL 相关 3 项仍未运行，未计入通过范围。ETL worker、前端与文档的最终门禁以同源码交付清单为准。
- 本轮真实源/目标及管理数据库为 PostgreSQL 16.15 与 MySQL 8.4.11。隔离 Linux 后端包实装 15 项通过，修复浏览器 9 项通过。UTC 的 8 项实库场景含固定 20000 行、暂停和重启，Shanghai 的 4 项时间场景及双管理库 8 项升级/恢复场景通过，最终证据保留首红与修复后结果。
- 证据根目录为本机 `C:/Users/Admin/.codex/visualizations/2026/12/07/01a24e52-2694-74f3-a4f9-9e90555b6dac/project-completion/`。revision2 实装记录为 `final-revision2-install-result.json`，完整后端、迁移及管理库最终证据位于 `final-revision2/`，修复浏览器证据位于 `browser-real-repair-1796628528428/`，最终源码/包身份按冻结清单核对。

后续按最终交付清单确认各项状态。Oracle、达梦、SQL Server、HighGo 的真实版本组合及 ACL 未验项分别保留待验条件，生产部署按目标环境演练备份恢复。

## 接续与回退

先核对工作树、队列状态、实际压缩次数与写入归属，再继续未完成卡；不重新派发已完成实现。
M0 保持旧报告 result=1/2 含义，新增 3 表示执行失败、数据结论未判定；M1 另加 0 表示未完成，3 同时覆盖取消与中断。新报告的 diff_detail 是 version=1/kind=VALIDATION_JOB envelope；旧数组/null保持可读，历史范围未知。回退前后端必须同时考虑新增结果值、在途作业和 envelope，旧客户端可能把非 1 状态误标为数据差异，不能仅回退展示端。
M1 的新增结果值和 envelope 复用现有列，该阶段没有结构迁移或历史报告批量改写。M2/M3 管理库版本已为 v4，新增代次阶段、幂等创建及可信修复记录，旧版本升级须显式许可并受控执行匹配平台脚本，完整验证后才推进版本记录。回退前停止接单，确认旧进程、worker、JDBC 全部退出并独立核对提交，保留未完成和 `UNKNOWN` 记录。旧运行时无法理解 v4 契约时应使用演练过的备份恢复，禁止仅降低版本号或自动重跑。

## 2026-12-07 前一阶段交付核对

- 最终后端 revision2 与前端 revision3 已连接同一隔离真实运行环境。浏览器通过登录、双 Schema 向导与模板、预检、幂等创建、批量迁移、阶段/诊断、受限修复、JDBC ETL、文件 NUMBER/STRING、授权文件下载、UNION_ALL DAG、批后失败回滚与运行中取消等 7 条流程，共 113 项浏览器断言，最终矩阵另有 18 项产物与独立数据库核对。逐键、DECIMAL 和中文全文读回一致，控制台与运行时错误均为 0。
- 浏览器最终生产入口 SHA256 为 `EE4A03A38738822F43F94837CAA3CCD52D2E5EF34870FA9A96A03F60CE357F48`。三种风格在 1600、1024、390 宽度的 10 个页面共 90 组布局通过。手机向导的卡片内控件裁切已修复，390/767/768/1024 的实际输入与边界复验通过。DAG、已完成修复弹窗和取消历史另有稳定画面复核。
- 前端 Node 20.13.0 的 lint、28 suites/780 tests、974 词条检查和生产构建通过，0 测试跳过。构建保留 5 条提示或告警。worker Windows/Linux 各 1879 tests，0 失败/错误，分别跳过 46/1 项，跨平台覆盖适用 POSIX 分支，另有 PostgreSQL/MySQL DECIMAL 实库 IT 18 项通过且无跳过。
- 独立交付核对逐项重算后端 321、前端 84、worker 123 项输入，全部匹配冻结验收清单。已验前端 49 个产物文件已同步至本地 `sql-manager-frontend/dist`，原生成目录保存在外部证据目录。最终包、输入与工作区状态沿交付清单追溯。
- 文档必需文件及 Wiki 导航通过，13 份 Markdown 中 51 条本地链接/锚点通过，395 个修改或未跟踪文本文件的空白检查通过。当前 1187 个非 ignored 文件的秘密扫描零命中，四份最终文档补丁的增量扫描通过。46 个可达提交的历史扫描命中 `.monitor-token` 的一枚已过期 JWT，历史结果保留 `FINDINGS`，脱敏报告中记录到期时间，未执行在线验证。
- 最终浏览器功能证据位于 `final-browser-functional-1796629465812/result.json`，布局位于 `browser-real-layout-final-1796628967879/`，稳定画面位于 `browser-real-visual-final-1796629843097/`。独立源码/产物核对位于 `final-delivery-verification/`，文档位于 `final-documentation-checks/`，秘密扫描位于 `final-static-checks/`。以上路径相对本页已记录的本机证据根目录，统一说明见该目录的 `FINAL-ACCEPTANCE.md`。
- 未验范围保留 3 项 Windows ACL、HTTP 源的真实浏览器链路、Oracle/HighGo/SQL Server/达梦的真实版本组合及用户生产主机。适用自动化已执行的范围分别以报告为准。源码保持未提交工作区，提交、远端 CI 与生产部署沿后续实际交付记录确认。

## 2026-12-07 ETL 完整性调研与验收

本轮依据当前需求、队列和实际源码，对照 NiFi、Airbyte、Meltano/Singer、SeaTunnel、Hop、DataX 的 95 条官方来源，已完成 GAP-01 至 GAP-06。固定提交、release 查询观察、许可、能力差异、实现入口与边界均已归档。Airbyte 根许可为 ELv2，相关使用限制随来源记录。[ETL 完整性对照](docs/wiki/ETL完整性对照.md)

| 任务 | 完成事实与本轮验收 |
| --- | --- |
| GAP-01 精确 JSON 往返 | INT64、DECIMAL 的读取、克隆、指纹、展示与保存保留精确语义。浏览器改名保存、重开、版本详情及运行通过。 |
| GAP-02 精确常量输入 | FILTER、NULL_POLICY 接受精确 numeric JSON。真实 null 应用长 DECIMAL 默认值并下载核对，非法文本、INT64 越界及 DECIMAL scale 超限预检拒绝且禁用发布。 |
| GAP-03 复合 FILTER | 可编辑 AND/OR/NOT 树，非法 JSON 阻断提交。嵌套树保存重开和真实执行结果通过。 |
| GAP-04 同源多目标 | 协议 1 与线性链均可映射一个 source 到两个不同 target，页面执行与独立结果核对通过。 |
| GAP-05 协议 1 ID | 按 kind/拓扑识别，反序图真实执行通过。另在真实浏览器保存重开后逐字段核对完整 edge 对象的 ID、端点、端口与 node 身份，全部一致。 |
| GAP-06 STRING/NUMBER | 三类源到 JDBC/FILE 两类汇采用版本化 capability。独立实装覆盖 STRING、NUMBER、MIXED、旧 MAP，浏览器覆盖全部 9 个源/具体输出格式的 MIXED 组合。 |

- Windows 后端 Java 8 完整 `mvn -B verify` 总数 2346、跳过 35，worker Java 21 总数 1951、跳过 46。Linux 冻结源码禁网 `clean verify` 分别总数 2346/1951、跳过 5/1。四次均失败/错误 0/0，实际执行数分别为 2311、1905、2341、1950。默认 Surefire 未选中的旧 `JdbcDecimalRealChainIT` 18 项未计入本轮。
- 前端 Node 20.13.0 的 815 测试通过、0 跳过，ESLint、978 词条与 Vite 生产构建通过。构建保留两条 PURE 注释、两条静态/动态导入及一条 chunk 大小提示，原始日志保留。
- 独立验收者在同一 Windows 主机的专用 Linux Docker 中安装冻结 Windows 构建包，39/39 唯一用例通过、0 跳过。37 SUCCEEDED、2 预期 FAILED/ROLLED_BACK，独立读回 49 数据库行和 24 份下载中的 96 行。15 个 HTTP 用例有 30 次真实逐页请求。
- Chromium 153.0.8010.12 无头真实浏览器连接生产前端、真实后端和 worker。分阶段覆盖 16 个唯一运行，14 SUCCEEDED、2 预期 FAILED/ROLLED_BACK，psql/mysql 和 Python Decimal 另核对 16 数据库行及 10 份下载中的 31 行。20 个数据/确认文件与成功 artifact 身份精确对应，两个失败运行无产物、无临时残留。
- 最新 UI 的 nebula/arctic/ember × 1600/1024/390 共 9 组布局通过，中英文、深色主题、标签与 Tab 通过。实际查看桌面、平板、手机、稳定深色和复合条件截图，所覆盖阶段控制台与运行时异常为零。
- 自定义协议 1 图的完整边对象补验通过，保存前、浏览器改名保存后及重载后的 ID、source/target、sourcePort/targetPort 逐字段一致，node 身份与 kind 一致。脚本、读回及截图位于 `real-runtime-2/browser-custom-edges-final-1796636144076/`，该项未新增运行。
- 实装和浏览器保留全部首红、原始退出码及补验。浏览器前几轮中途因脚本比较范围、既有 409 契约、错误提示选择器及翻译选项断言而退出，最终覆盖由已通过前缀和后续补验组成。首个九组合浏览器阶段未保存独立脚本快照，保留原始结果、下载、截图、运行身份及调用日志作为该阶段证据。
- 后端 322、worker 125、前端 85 个冻结输入均与当前源码逐项相同，真实 Git index 未改。两 JAR 及前端 49 文件与验收对象一致。产品 540 文件空白检查通过，33 个新增/变化产品文件增量秘密扫描零命中、零错误，文档收口检查另存最终记录。

本轮证据根为本机 `C:/Users/Admin/.codex/visualizations/2026/12/07/01a24e52-2694-74f3-a4f9-9e90555b6dac/etl-completeness/`，最终入口为 `FINAL-ACCEPTANCE.md`。包 SHA256、测试命令、逐项覆盖、文档及环境清理均由该清单关联。此前 `project-completion/` 的迁移、管理库升级恢复与修复真实流程保留原包身份，本轮完整自动化覆盖相关代码，本轮未重跑这些真实流程。

3 项 Windows ACL 仍因宿主缺 native fileKey 未执行。Oracle/HighGo/SQL Server/达梦真实组合、公网权威 DNS、公共 HTTPS 和用户生产主机未验。HTTP 本轮实际执行隔离 hosts、生产 InetAddress/PinnedHttpTransport、TCP/分页、提交和回滚。GAP-07 流程归档/复制/恢复草稿、GAP-08 逐节点指标，以及 CDC、增量游标、JOIN、任意 DAG 等保留后续候选。工作树保持未提交，远端 CI 与生产部署未执行。

本轮收口阶段于 2026-12-07 17:23（Asia/Shanghai）核验聊天 `01a24e52-2694-74f3-a4f9-9e90555b6dac` 已成功压缩 30 次，最近压缩为 17:23:34.171，rotation_due=true。原生轮转入口此前缺失，继续沿原队列完成收口，未宣称已轮转或归档。

## 2026-12-07 商业及开源 ETL 能力扩展

本轮对照商业与开源产品，将计费机制以外的ETL能力纳入28项官方来源矩阵，覆盖97条引用，商业官方正文实际联网获取65篇。已实现与未来能力逐项记录。[能力矩阵](docs/research/etl-expansion-matrix/research.md) · [来源索引](docs/research/etl-expansion-matrix/sources.json)

| 批次 | 完成条件与当前结果 | 当前状态 |
| --- | --- | --- |
| EXP-01 官方扩展矩阵 | 28能力族、97官方来源、17产品/仓库，版本/许可/短引/hash/源码/任务映射齐全。 | 已完成 |
| EXP-02 作业复用与版本管理 | 搜索、幂等复制、精确包导入导出、CAS恢复和JSON Pointer差异已实现，自动化和真实浏览器通过。 | 已完成 |
| EXP-03 转换与质量扩展 | TEXT/DATE/ASSERT及九个cap已实现。TEXT TRIM+ASSERT九组合、六个FALSE/UNKNOWN失败回滚通过，DATE的FILE→JSON_ARRAY浏览器和适用自动化通过，独立数据与文件读回通过。 | 已完成 |
| EXP-04 新产物验收与交付 | Windows2698/2116总测试、0失败错误，跳过35/46；Linux2698/2116、0失败错误，跳过5/1。前端842/30suites、0跳过，lint/i18n1022/build通过。浏览器新转换/生命周期/9布局及6稳定深色通过。 | 已完成，未验边界见下文 |

本轮真实API为15个唯一运行，9 SUCCEEDED、6预期FAILED/INVALID_VALUE/ROLLED_BACK。独立读取12数据库行和8份下载28行，16个产物数据/确认文件完整对应，失败目标0行、临时/未知产物0。证据根为本机 `C:/Users/Admin/.codex/visualizations/2026/12/07/01a24e52-2694-74f3-a4f9-9e90555b6dac/etl-expansion/`，最终由 `FINAL-ACCEPTANCE.md` 关联。保留首红与分阶段补验，最终前端采用导航修复后的49文件产物。Windows原生ACL三项及其它供应商、公网DNS/公共HTTPS、生产和远端CI仍未验。

独立最终复核55项通过，323/127/87个输入、两JAR及实际HTTP提供的49个前端文件逐项一致。Windows worker统计按本轮53个suite选取，排除旧JdbcDecimalRealChainIT遗留18项XML。Windows后端/worker原始最终工具退出码未保存，BUILD SUCCESS及134/53个suite XML已独立验证，前端原始tool exit为0。隔离运行与构建容器、网络及本任务进程已全部清理，证据分别见 `independent-final-review/result.json`、`windows-exit-receipts.json` 与 `resource-cleanup.json`。

本轮扩展交付收口于 2026-12-07T11:34:00.264526+00:00 检查聊天 `01a24e52-2694-74f3-a4f9-9e90555b6dac`，成功压缩 37 次，count_known=true、rotation_due=true。原生聊天轮转工具再次发现为空，沿既有队列完成收口，轮转与归档仍未完成。

以下批次已纳入正式队列，均为待执行。每批包含正常UI入口、适用自动化、真实结果独立读回、关键设计注释、Wiki/矩阵同步和回退边界。共享接口、生成物与最终集成保持唯一写入者。

| ID | 最小完整目标 | 前置依赖 | 状态 |
| --- | --- | --- | --- |
| EXP-05 | 逐连接器配置发现、连接检查与读写，格式、HTTP认证/分页/重试 | 现有source/sink capability | 部分完成：NDJSON 与受控 HTTP 重试已验；其他连接器/认证/分页待执行 |
| EXP-06 | 节点指标、错误归属、有界日志、拒绝流和质量阈值 | 已有ASSERT，跨记录规则依赖EXP-10 | A 本阶段已验；B 已完成（九能力WARN/DROP与专用FILE→ASSERT(REJECT)→NDJSON实体包、授权下载、正式UI及30截图实装通过）；C 跨记录依赖EXP-10待执行 |
| EXP-07 | 节点样本预览与独立PREVIEW执行 | 源策略、typed runtime、EXP-06适用归属 | 待执行 |
| EXP-08 | 类型化参数、环境引用重绑和Git/CI推广 | EXP-02定义包 | 待执行 |
| EXP-09 | 输入完成语义、有界稳定SORT、精确FIRST DEDUP | 比较键、取消、缓冲预算 | 待执行 |
| EXP-10 | 基数协议、有界GROUP BY与精确聚合 | EXP-09状态入口 | 待执行 |
| EXP-11 | LOOKUP/等值JOIN、通用DAG/子流程、多汇提交 | EXP-10基数协议、多输入schema | 待执行 |
| EXP-12 | 持久调度、窗口依赖/backfill、终态通知 | 固定version/参数和目标锁 | 待执行 |
| EXP-13 | watermark、CDC/Merge/Delete、流式checkpoint | source replay和目标确认状态 | 待执行 |
| EXP-14 | Schema diff/演进与版本化lineage | 冻结schema/plan/版本身份 | 待执行 |
| EXP-15 | 项目ACL、秘密引用/审计、归档、可复用资产 | 全局身份、持久化升级、历史授权 | 待执行 |
| EXP-16 | UNKNOWN只读核对、证据约束确认及关联新运行 | commit/fencing/目标锁及目标证据适配器 | 待执行 |

### EXP-05 连接器、格式与 HTTP 扩展

目标为每张子卡固定一个连接器或一种格式，冻结服务/驱动版本、source/sink/type 矩阵、配置 schema、check/discover、预算和错误契约。FILE/HTTP 输入已有 CSV/JSON_ARRAY/NDJSON，FILE 输出已有 CSV/JSON_ARRAY，NDJSON 输出是后续格式。HTTP 现有公开地址策略与 Link 同源分页作为兼容基线。

写入范围按所选连接器落在 compiler、connector、source/sink UI 及对应测试，capability、协议与共享词条由集成者串行更新。正例覆盖真实服务 check/discover/read/write、空值、精确数及 Unicode。反例覆盖逐页授权、跨源/循环分页、429/5xx、凭据轮转、权限、预算、取消和断写，独立核对 JDBC 回滚或文件发布/零残留。每个插件的版本与许可单独登记。回退须核对旧运行时可读版本及在途运行，保留新版本历史定义与产物。

### EXP-06 指标、错误与质量策略

EXP-06A 先定义 node/rule/field 归属、input/output/dropped/rejected、版本化帧及有界脱敏日志，再接查询 UI。EXP-06B 基于已实现 ASSERT 增加可配置 WARN/DROP/REJECT、阈值与拒绝产物。跨记录规则作为 EXP-06C，在 EXP-10 状态入口完成后接续。

EXP-06B1 已实现并验证 worker 内部每次运行独立的质量状态及 EOF 阈值门：受影响 762 总/758 执行/0 失败错误/4 宿主文件身份跳过，真实 H2 批写后阈值失败回滚且未发送提交确认。旧入口仍严格拒绝质量配置；新 capability、拒绝产物、正式 UI 与同包实装尚未激活，不计作 EXP-06B 完成。[分阶段合同与边界](docs/research/etl-expansion-matrix/quality-policy.md)。

EXP-06B2 已完成双端显式 WARN/DROP capability 与启动接线，旧版本仍拒绝质量字段，外部 REJECT 等待独立拒绝产物合同。backend 合同361、worker START722、worker执行/受影响457、backend服务/存储/编译371分别全执行通过，失败/错误/跳过均0，存在交集不相加；冻结输入未变、限定清扫退出0。正式 UI、新包实装与拒绝产物仍待，不能计作 EXP-06B 或整体完成。

EXP-06B3 正式 ASSERT 设计器已提供严格/WARN/DROP、精确 Long 行数及两位小数百分比阈值；空省略、0有效、非法文本保留并阻断保存/预检/发布，非法历史配置只读。修复已失配草稿的未保存提示和响应式标签遮挡；保留实际首红及失败候选。完整前端1060实际通过/0失败跳过、lint/i18n/build0；最终滚动取整改动另验聚焦20通过/570筛选跳过、lint/build0。新52文件正式dist浏览器14项通过，7张最终图已目检，双语390×640/1280×400、键盘及实际草稿精确保存读回通过。浏览器复用旧metrics后端，仅证明草稿/UI流程；新质量包真实FILE/HTTP/JDBC、阈值回滚/取消及拒绝产物仍待，不计作EXP-06B或整体完成。

EXP-06B4 修复正式 FILE/HTTP/JDBC→FILE 包装遗漏质量 Execution/EOF 完成检查的接线，有效首红为直接调用 WorkerStart 解析后 JDBC 源包装的18个执行用例，保留Windows另18平台跳过。修复后Linux/POSIX受影响689项全部实际执行、0失败错误跳过；Windows生产/生命周期88总70执行18平台跳过、其他受影响601总595执行6平台跳过，均0失败错误，冻结输入及限定清扫0。真实FILE输入与H2 JDBC游标覆盖三输出格式WARN/DROP、完整分母阈值、empty/0；完成回调不在尾错、下游失败、取消、超时或仅close时运行。不扩DAG合同；本阶段仍是源码回归，新质量实体包与实际发布/回滚/取消读回继续待验。

EXP-06B5a 增加非激活的独立拒绝 NDJSON 内核，冻结完整字段声明、单 REJECT ASSERT 身份及行/字节预算，完整写成功才确认 rejected。源关闭和最终取消检查后才 seal；失败后不能再 seal 部分集合，preflight 关闭独占源，同线程重入不能绕预算。发布调用前置 UNKNOWN，不自动重放或删除可能已发布文件，本地 descriptor 不代表服务器 CONFIRMED。有效首红和独审 R1～R4 均保留；最终 Windows 1101总/1078执行/23平台跳过，Linux/POSIX 1101全部执行，均0失败错误，158冻结输入一致及限定清扫0；POSIX五例核实际字节/0600/空文件/清理/碰撞/丢回执。外部 REJECT 仍双端拒绝，协议/持久 ACK/独立授权下载/失败运行 UI/真实双目标 UNKNOWN 与新包验收留给 B5b，不计作 EXP-06B 或整体完成。

EXP-06B5b1 增加尚未激活的双端严格拒绝产物观测模型，固定三字段版本对象与独立 CONFIRMED/UNKNOWN/NOT_PUBLISHED。UNKNOWN 可无 descriptor；完整 descriptor 重算独立角色身份，已 seal 或本地发布不晋升服务器确认，模型校验不授予下载。真实 Java21→Java8 三份模型字节覆盖 nullable/空集合/精确 long/Unicode 接受域；独审 Unicode 空白差异已有52总1失败首红，局部固定字符集合后 worker40/backend52全执行0失败错误跳过，160/336冻结输入不变及两清扫0。START/RESULT 协商、发布许可、DB 同事务 ACK、独立角色授权与正式 REJECT 实装仍在后续，不把本模型门称作运行协议或整体完成。

EXP-06B5b2 已实现 schema6 与包内受信三观测事务前置。独立 `t_etl_run_reject` 保存执行身份、`plan_hash`（完整 Plan identity 与原四预算）及观测，不扩七字段 summary/独立诊断；null UNKNOWN/NOT_PUBLISHED 也拒绝 Plan 换绑。同 run 行锁和同事务写 summary→diagnostics→reject，第三 INSERT 成功后抛错仍全回滚；整数节点类型/字段顺序幂等，`1.0` 拒绝，首次时间保留。首次 CONFIRMED 拒绝，已有测试种子确认不被 UNKNOWN 降级；旧五参不碰拒绝表，损坏拒绝行隔离。H2受影响18 suites/228项、PG16.15/MySQL8.4.11各2 suites/16项均全执行0失败错误跳过，341冻结输入一致，各清扫0；两自有DB容器/卷/端口已清理并独立读回。显式v5→6/中断重入/坏表拒绝/旧JSON保留及固定旧v5选定类拒6已验，非完整旧Boot实装。可信Plan尚未从生产snapshot派生，Session仍只两观测；新cap/联合帧预算/permit/文件确认/第三项持久ACK/下载/UI及新包仍待，不计作EXP-06B或整体完成。

EXP-06B5c 增加专用 `file-output-v9-quality-reject-v1` 冻结合同，只允许 FILE_SOURCE→唯一 ASSERT(REJECT)→NDJSON FILE_SINK。双端严格验证六字段 snapshot、七字段 plan、十一字段 reject、完整 typed schema/单规则身份及独立四预算；发布默认与质量阈值无关，冻结非默认及 maxRows0 可读回。受信 Plan 从 owning run 的原 flow/version 字节、hash/versionNo/protocol 派生，跨 flow 借用或自洽伪造 caller context 无效。创建运行仍在安装/run插入前422，Session核owning后拒绝，worker plain/sealed START在解密/source/MAY_WRITE前拒绝；真实HELLO生产pipe只有HELLO且opens0。最终worker183/backend195全执行0失败错误跳过、162/344冻结输入及清扫0；三份真实Java21 snapshot/identity交Java8独立派生，另consumer门记录实际输入SHA/size。七参存储仍信caller Plan、Session仍两观测，须继续同结果事务内派生、协商/联合帧预算、许可/文件确认/第三ACK/下载/UI/新包，不能据本门称REJECT可运行或EXP06B完成。

EXP-06B5 D1 将所属快照派生移入三观察结果的同一事务。新包内六参入口不接caller Plan，在同一可加锁的REQUIRES_NEW/READ_COMMITTED事务内先锁run、检查执行身份和终态，再读一次真实所属版本、派生原四预算Plan并写summary→diagnostics→reject；第三项实际INSERT后异常全回滚。三参读取同样持锁派生，不用read-only或嵌套rejectPlan事务；缺行返回null，不创建或修复。零行预算、nullable观测、精确long、三观察幂等及既有确认不降级保持，旧4/5入口与caller Plan测试接缝兼容。H2最终聚焦15及受影响6 suites/118项、PG16.15/MySQL8.4.11各新IT15项均实际执行0失败错误跳过，346冻结输入绑定、Java8及全部限定清扫真实退出0；双DB自有容器/匿名卷/端口清理已独立读回。受影响118与最终门仅新测试一条断言不同，产品及执行suite不变，按范围复用。Session仍两观察、首次CONFIRMED仍拒绝，runtime未激活；协商/联合帧预算、独立permit/真实确认/第三项持久ACK/下载/UI/新包及原EXP队列继续。

固定93e0536质量包不含B5a/B5b1/B5b2/B5c，已独立执行27个真实run、7非法合同、3native准入；HTTP取消量具误判原exit1保留，重评27PASS且未重跑。原27历史恢复仅证明summary/diagnostics读回，未恢复源与成功产物；metadata404、toast遮标题/摘要上缘及英文页中文提示保留，原两browser与controller exit1不覆盖，本地重评缺独立进程日志。完整设计器、下载/发布及英文整体仍未验，沿后续新实体包闭环接续。

写入范围为 worker 转换/协议、后端结果持久化和详情 UI。验收逐项核对 MAP/FILTER/UNION_ALL 与状态算子计数、旧帧兼容、零阈值、阈值边界/比例、空输入、样本脱敏及计数溢出。系统、批写、提交错误均保留真实失败，主目标与拒绝产物分别读回。回退保留原始新帧/结果身份，旧客户端对未知指标显示能力缺口。

### EXP-07 节点样本预览

建立独立 PREVIEW 身份和收集器，通过真实 FILE/HTTP/JDBC 源与 TransformChain 选择节点。源 readRows、输出 sampleRows、页数、valueBytes、wall time 分别约束，复用已有来源策略、类型转换及 EXP-06 中适用的节点归属。

写入范围为预览 API、执行入口、收集器与设计器。真实源值及节点输出独立核对，低选择性 FILTER、无匹配、精确数、NULL、取消/超时/撤权/修订冲突有正反例。独立观察目标连接、SQL 与文件写入副作用，浏览器显示截断和清理结果。回退前终止对应预览并保留清理事实。

### EXP-08 参数、环境映射与推广

EXP-08A 先定义类型化参数、默认值/覆盖优先级、解析与幂等指纹。EXP-08B 基于已有定义包增加目标环境引用重绑与重新预检。EXP-08C 再接 Git/CI diff、发布记录与回退。

写入范围为参数契约、导入/发布/运行入口、环境引用 UI 与 CI 适配。缺失/未知/重复参数、0/false/空串/null/长数、同键异参、跨环境同名不同身份、缺失引用、越权、版本冲突和推广中断均验收。双隔离环境读回解析值及目标身份，敏感值按目标环境引用解析。回退记录具体发布身份及引用，旧不可变快照可追溯。

### EXP-09 状态执行入口、SORT 与 DEDUP

先实现跨记录状态与 finish 输入完成语义，再实现有界稳定多键 SORT 与精确 FIRST DEDUP。LAST 和外排各按完整语义追加子卡，内存/磁盘及清理边界随实现定义。

写入范围为 runtime、比较键契约、capability、计划 schema 与设计器。验收 NULL、精确 DECIMAL、相同键稳定性、跨批重复、空输入、预算、取消与异常清理，独立比较 CSV/JSON 全序列。JDBC 读回采用显式 ORDER BY 的确定顺序。回退前释放状态与临时文件，旧逐行 capability 规则按原版本验收。

### EXP-10 GROUP BY 与精确聚合

EXP-10 接续 EXP-09 的状态入口，先升级 RESULT 基数契约，再交付 COUNT/SUM/MIN/MAX。AVG 子卡明确 precision/scale/舍入后接续。冻结输出 schema、组数、valueBytes 和状态预算。

写入范围为 backend/worker 版本化结果协议、聚合 runtime 与节点 UI。0 输入全局 COUNT 输出 1 行、grouped 空输入输出 0 行、COUNT(*)/COUNT(field)、全 NULL、零值、溢出、组预算及取消必须逐项验收，使用独立 Decimal 计算核对。新协议合法扩行与旧版本拒绝扩行分别有用例。回退保留历史新版本结果和状态，接单能力按可读版本限制。

### EXP-11 LOOKUP、JOIN、DAG 与多汇

EXP-11A 为有界 LOOKUP，EXP-11B 为等值 JOIN，EXP-11C 为通用 DAG/固定版本子流程，EXP-11D 为多汇提交模型，按各子卡前置契约交付。多输入 schema、字段重名、NULL、重复键和结果基数先形成契约。

写入范围为 planner/runtime、冻结快照、协议和图 UI，各共享接口唯一集成。真实输入核对重复键乘积、未匹配、环、递归、输出预算、失败传播与并发取消。多汇分别独立读回各目标并记录部分提交，原子性依具体数据库或补偿契约验收。回退须确认所有目标的提交事实与关联运行，保留 UNKNOWN 保护。

### EXP-12 持久调度、依赖与通知

EXP-12A 交付持久时隙/事件触发账本，绑定固定 version、参数和时区。EXP-12B 接续 A，实现依赖窗口、backfill 与重跑。EXP-12C 基于持久终态实现 outbox、重试去重及投递历史。

写入范围为触发存储/扫描器、依赖状态、outbox 与调度 UI。可控时钟核对 DST 缺失/重复时刻、misfire、重启、双扫描、重复事件、停用竞态、目标忙、乱序完成、取消/失败传播及补窗。通知验证终态与摘要先后、超时恢复和撤权，外部真实发送沿当前授权范围执行。停用及回退仍保留唯一触发身份和未完成 outbox，UNKNOWN 继续锁定核对。

### EXP-13 增量、CDC 与流式状态

EXP-13A 基于来源 replay、来源身份与可信目标提交确认实现 append-only watermark。EXP-13B 接续 A，按所选真实日志/数据库版本实现 CDC 与 Merge/Upsert/Delete。EXP-13C 沿适用的状态和提交契约，另立长运行 checkpoint、事件时间/水位、背压及状态格式升级。EXP-16 提供的证据适配可按实际需要复用。

写入范围按来源/目标适配器、状态存储、协议及 UI 分卡。验收同 timestamp 多行、迟到/无序、空增量、来源/过滤/schema 改变、快照与日志衔接、同键顺序、重复事件、主键变动及位点过期。对读/写/提交/ACK 阶段注入故障，独立全量对账目标、cursor/offset 和去重范围。状态仅在目标提交确认后推进，回退依可读状态版本或已演练备份恢复。

### EXP-14 Schema 演进与 lineage

EXP-14A 先展示 schema diff 与保守兼容策略，自动 DDL 另立子卡并明确真实数据库边界。EXP-14B 绑定版本/hash/运行提交身份记录表/列 lineage 与影响查询，复用 EXP-06 中适用的节点归属。

写入范围为 metadata/schema policy、lineage 事件/查询与 UI。新增/删除/重排列、nullable、precision/length 收缩、cursor/key 删除、旧版本和中断恢复有用例。重命名、派生、多输入、失败/取消与事件采集丢失均展示真实采集状态，独立核对实际来源/目标。审计事件可靠性按 EXP-15B 单独验收。回退保留历史 schema、lineage 身份和原始事件。

### EXP-15 ACL、秘密引用、审计与资产

EXP-15A 为项目成员 ACL 与委托执行身份，EXP-15B 为统一秘密引用、轮转与不可变操作审计，EXP-15C 为归档及 schema/映射/规则资产。运行子流程接续 EXP-11C，复制与恢复复用 EXP-02。

写入范围为身份/授权、资产/审计持久化与相关 UI，管理库迁移沿已有升级约定。使用双用户跨项目验证列表/详情/导出/diff/预览/下载、撤权、迟到响应、角色漂移、密钥轮转及审计持久失败。历史资产授权迁移、归档后新运行与历史读取/下载、版本引用环/删除及并发编辑分别验收。回退保存审计与新权限事实，迁移前后独立验证授权。

### EXP-16 UNKNOWN 核对与恢复

EXP-16A 先交付只读证据包和目标证据适配器，EXP-16B 再实现受证据约束的状态确认与锁转换，EXP-16C 接续 B，允许生成可追溯的关联新运行。该批基于当前 commit/fencing/UNKNOWN 保护开始，各源汇证据能力逐卡交付。

写入范围为目标证据读取、状态 CAS/审计、恢复 API 与 UI。提交前崩溃、提交中断、提交成功后 ACK 丢失、并发核对/重启、错误或过期证据逐项验收。独立目标事实决定状态、锁与新运行，COUNT 相等及人工点击不能替代提交证据。回退保留 UNKNOWN 目标锁、原 run 与核对历史，在途状态确认经读回后再操作。

本节任务卡只纳入计费机制以外的功能参考。来源产品的许可、版本/预览限制与固定提交按矩阵索引保留，具体插件采用时核对适用协议。


## 2026-12-08 正式 ETL 工作台改造

本轮沿用户对页面排版和菜单的反馈实施，root 为唯一仓库写入者。只读代理分别提交运行查询候选、监控页面候选和官方 UI 依据到外部证据目录，由 root 核对后集成。既有未提交内容保留。

| 项目 | 完成条件 | 状态 |
| --- | --- | --- |
| UI-01 导航与外壳 | 桌面、折叠与移动端共用分组，角色入口正确，工作区密度与层级明确 | 实施中 |
| UI-02 作业工作区 | 设计、设置、版本、运行、定义页签，稳定节点选择，保留草稿、非法输入与上传状态 | 实施中 |
| UI-03 运行监控 | 真实全局分页与筛选，摘要、详情深链接，身份切换不泄漏旧响应 | 实施中 |
| UI-04 验收 | 相关回归、完整前端、后端测试及隔离真实浏览器流程，三主题与手机、矮屏 | 待执行 |

改动前备份与逐文件 SHA256 位于外部 `etl-expansion-next/professional-ui-baseline/`。本轮实际 index SHA256 为 `4d4e5216173e4581c6e6499ac697f31607603ee09226b32075ccf61292c835ce`，与此前阶段记录不同，当前阶段以此新基线保护，不对 index 做写入。2026-12-07T15:59Z 附近检查聊天 `01a24e52-2694-74f3-a4f9-9e90555b6dac`，count_known=true，成功压缩 44 次，rotation_due=true。原生轮转入口此前缺失，未宣称完成轮转或归档。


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

### 2026-12-08 EXP-06B D2 RESULT 协议边界（阶段）

D2 增加不可执行的 REJECT protocol context、4096 字节诊断/拒绝 payload 预算、1024 字节协商 envelope 预算和 16384 字节完整 frame 上限。selected RESULT 严格 16 字段，diagnostics-only 15 字段，旧 14 字段路径保持兼容；diagnostics 必须先协商。worker 在本地验证完成且首个 `output.write` 之前提交序号，本地拒绝不消耗序号，partial write/flush/ACK 失败不回退序号；backend 三项结果持久化成功后才发送 RESULT ACK。

本阶段 worker `focused-r2` 32 项全执行通过；backend `ack-final-r2` 将协议/预算、Session/RESULT 兼容、FILE 输出和 ACK 协作者合并冻结，77 项全执行通过，包含真实 H2 事务与独立连接首 ACK 读回；Java 21 producer `producer-r2` 和 Java 8 consumer `consumer-wire-final-r2` 各执行 1 项。consumer 读取 producer 同一 `protocol-wire-worker-r3` 目录中的 9 个原始 JSON 文件，前后成员、SHA256、字节数一致；`protocol-wire-manifest-final-r1.json` 绑定两份回执并逐项核对 producer output/consumer input。各限定 sweeper 退出 0，worker 166 与 backend 352 个冻结输入均与当前 integration 源逐文件 SHA 匹配。测试源码首轮编译失败与旧 worker/backend 首轮失败回执仍保留；当前证据目录未找到“缺 wire”首次失败回执，因此不将其记作已验证首红。当前 `EtlRunService` 仍只请求 diagnostics，Session/Service/worker 的 REJECT runtime guard、permit、MAY_WRITE、双产物发布、服务器确认、第三观测 ACK、下载和正式 UI 均未开放；因此本阶段不计作 EXP-06B 完成，也不代表整体 ETL 目标完成。

### 2026-12-08 EXP-06B D3 worker 双暂存（阶段）

新增不可执行的 `RejectFileArtifactStager`：严格 FILE metadata 与真实 raw 生命周期保护进入唯一 REJECT execution，通过行写主 NDJSON、违规行写独立 envelope。完整 EOF/阈值判定、源关闭及最终检查后 seal reject，再完成主 writer 与主文件 force/hash；主 finish 失败不能保留已 seal 的完整暂存。返回值只拥有两份未发布资源，无 permit/publish/commit/rollback 方法；两角色清理各一次，失败或无 handle 的 UNKNOWN 只归所属角色，另一角色仍执行清理。旧 FILE 源创建复用同一不可变 metadata，原转换与 finish 语义保持。

Linux/POSIX 最终受影响 14 suites/440 项全执行通过，0 失败/错误/跳过，169 冻结输入与限定 sweeper 退出 0；包含真实两份 0600 临时文件及全文 bytes/size/hash、空/全通过/全拒绝/混合/long 极值、完整阈值尾集、raw hash/EOF 后替换/close/取消、主 force/hash 后丢回执、两 role discard 抛异常与重复清理。首轮24/168及native33/169为历史子集，不相加。当前 Service/Session/plain 与 sealed START 仍拒绝 REJECT，联合根预算、独立许可/真实服务器确认/第三 RESULT 持久 ACK/授权下载/正式 UI/新包及原 EXP 队列继续，不能据双暂存门计作 EXP-06B 或整体完成。

### 2026-12-08 EXP-06B D3 后端可信首次确认前置（阶段）

新增包内单候选确认协作者与独立 REJECT sidecar。许可从同 run 锁内的真实所属 snapshot 派生 Plan，绑定 run/generation/hash、nonce/seq、完整候选深拷贝和实际存储根；首次确认在同一锁与事务内完成物理文件校验、durable sidecar 和 schema6 首次 CONFIRMED INSERT，事务返回后才写原格式 ACK。许可 ACK 首字节前即记录“可能已到 worker”；write/flush 丢失不重发。确认失败不发 ACK，SQL 失败保留已经持久的文件，后续主 ROLLED_BACK/UNKNOWN 不降级独立确认事实。

四峰联合容量与五目录项边界已实现为内部预检，正式 Service 尚未调用。首次确认前置版本只核实际 size/hash/文件身份，后续内容校验见下一节；内部 open 也未成为用户授权下载。正式 selected 帧、MAY_WRITE 与双 stage/publish 顺序、第三 RESULT 生产接线、REJECT UI 及新包仍待后续完成，Service/Session/plain/sealed START 继续拒绝 REJECT。详细不变量沿 [quality-policy.md](docs/research/etl-expansion-matrix/quality-policy.md) 的 D3 首次确认前置说明。

验证记录：Linux `focused-r1` 实际 14 项与 `native-affected-r1` 实际 315 项均为 0 失败/错误/跳过；315 的原 script exit1 是 nested selector 的 suite 名量具误判，独立按 testcase.classname 重评通过，原 FAILED 不覆盖。测试 DataSource fixture 通用化后，`focused-r2` 从 357 输入重验确认 12 项全部通过。数据库 IT 再补 CREATE 成功才取得清理所有权的标志，单独冻结这一 IT 变化；冻结本身未跑测试，之后 `db-r2` 在 PostgreSQL 16.15/MySQL 8.4.11 各实际执行同 12 方法，全部通过，无跳过，真实 Maven/容器/限定清扫均退出 0，任务自有容器、匿名卷和 internal network 已精确清理。原 `db-r1` 在容器 created 阶段被 NetworkID 量具误拦、0 项测试，首错保留。commit 异常仍是实际 JDBC commit 前注入，没有据此声称驱动提交后断链的未知结果已验。

### 2026-12-08 EXP-06B D3 同句柄内容校验（阶段）

REJECT Plan 深拷贝保存所属字段声明，identity、十六字段 descriptor 及 storageBindingHash 公式保持。`confirm/inspect/open` 在同一 FileChannel 的有界分块读取中同时核真实 SHA/size/行数、严格 UTF-8 五字段 envelope、冻结归属、九种 typed 值和四预算，保留 NOFOLLOW/权限/单链接/前后文件身份检查，返回流归零。LF 计预算且每行必须完整；缺字段、重复、错误 token、非 canonical Base64、精度/长度/预算越界均拒绝。合法 `0`、compound null、空 maxRows=0 和 decimal MIN_SCALE 零保留。内容错误在 sidecar、SQL CONFIRMED 与确认 ACK 之前失败，不暴露原行或 cause，不重新执行 ASSERT。

有效首红是旧物理实现未拒真实 hash/size 正确的 `{}+LF`，原 1 项失败保留。最终 Linux 聚焦 26、显式 NativeStorage 10、大边界新增方法 1，共 37 项实际执行，0 失败/错误/跳过，359 个冻结输入按仅新增大边界方法的差异绑定；Maven/容器/限定清扫均退出 0。大边界真实验证 8 MiB envelope 和 1 MiB field 的精确值与 +1。

Java 21 producer 与 Java 8 consumer 各实际执行 1 项，分别冻结 170/360 输入。正式 TransformChain/writer seal 生成三对 control/NDJSON 及 manifest，Java 8 从 owning snapshot 独立派生 Plan 后由正式 verifier 消费冻结副本；全部九类型、nullable、long 两端、decimal trailing zero/MIN_SCALE 零、Unicode/转义、binary/时间 nanos、fieldIndex=0/null 与空内容均有断言，七份原始文件及副本前后 SHA/size 保持。两份原 XML、Maven 和限定清扫均通过；consumer 原 runner exit1 来自 C 盘 junction 与 D 盘 resolved JDK 路径的词法误判，原 FAILED 保留，按两侧真实路径核验。MemoryOutput 不能据此称物理 publish。详细说明及证据入口沿 [quality-policy.md](docs/research/etl-expansion-matrix/quality-policy.md) 的 D3 同句柄内容节。

本切片不开放 Service/Session/plain/sealed START。联合容量生产接线、正式 role 帧/双发布/第三 RESULT、授权下载/REJECT UI、新实体包和原 EXP 队列仍待继续，不计作 EXP06B 或整体 ETL 完成。

### 2026-12-08 EXP-06B D3 正式运行与封闭释放（阶段）

在上述前置切片后，为严格 `FILE_SOURCE → ASSERT(REJECT) → NDJSON FILE_SINK` 专用 capability 接入 Service/Session/密封 START、同根联合容量、独立角色帧和第三 RESULT。真实子进程绑定 Session；拒绝集合完整暂存、单次许可、发布及服务器持久确认先于主提交。阈值失败仍保留完整 CONFIRMED 拒绝文件，主目标独立 FAILED/INVALID_VALUE/ROLLED_BACK。许可可能发出后本地清理不生成 NOT_PUBLISHED，角色 UNKNOWN 与主事务结果分别保留；已提交的拒绝确认不随主失败或 ACK 丢失降级。三观察仍同事务持久后 ACK，旧七字段 summary、诊断及既有协议路径保持。

selected 主终态默认保留根锁；完成 RESULT ACK、确认所属真实 child 退出的 Session 才能铸造封闭凭证。Store 持 parent 锁重核 owning snapshot/fence、完整 steps/root、三观察和主 settled/角色 CONFIRMED（或从未可能许可的 NOT_PUBLISHED）后精确删除；不满足则回滚并保锁。仅 generation1/QUEUED 无写取消和 Service.execute.finally 从未尝试 launch 有窄释放路径，启动尝试后无 Process 不等于未启动。异常先限时停止自有 child 再协调，fatal Error 保持原样逸出。

worker 最终62项全执行通过/174冻结；backend聚焦46个不同case全过，旧 selected-r2 整门 FAILED 保留，仅复用其绿子集。旧受影响门339总/338执行的一项永久存活mock失败已仅修测试状态，以Service9+显式NativePublication7实际16全过补验，其余未变通过项复用，覆盖345个不同执行通过项，旧Linux不适用skip单列；最终独审核定聚焦46、受影响345、worker62与纵向2互不重复，共455个已执行通过项，历史失败整门保持原事实。Linux/POSIX `runtime-service-vertical-r4` 两项真实Java8 Service→Java21新worker测试通过，完成四run；同根成功→成功及阈值失败→成功分别核真实退出历史 `[0]→[0,0]`、`[1]→[1,0]`、三表独立读回、完整主/拒绝字节和sidecar、子进程退出/锁0、原产物与source不变。540冻结输入（174worker/366backend）、三自有容器与卷精确cleanup、两限定sweeper0保持。r4原runner1是C盘长路径复制artifact的WinError3，原FAILED保留；独立补充审计20项全部通过，核对短D盘18原文件和14个缺失副本映射，完整只读重评四run收集规则。SQL和Process事实采用已执行冻结IT断言及原证，不称新活库/OS复查；更早非法预算/错读publish元数据/退出码量具首红不覆盖，不重跑既有绿测试。

worker JAR 为10241054字节/SHA256 `338e3e8f2e56ad6b658fe8c876043e2614ddce7deb7781537bb55f3b73d3f309`；skipTests打包不计测试，当前证据不等于正式HTTP/UI或完整新实体包实装。下载、PRIMARY读取桥接、合法图配置、独立REJECT UI、新dist实图与新包独立实装及原EXP队列继续；具体不变量和原证边界沿 [quality-policy.md](docs/research/etl-expansion-matrix/quality-policy.md) 的正式runtime节，本切片不计整体完成。

### 2026-12-08 EXP-06B D3 授权下载与正式配置（自动门阶段）

新增独立拒绝观察与下载API，ADMIN可读、DBA限所属run，授权先于文件访问。CONFIRMED不随主FAILED/ROLLED_BACK/UNKNOWN降级；null、NOT_PUBLISHED、UNKNOWN与真实零字节确认分别保留。下载从所属冻结Plan核独立sidecar、typed内容、身份和hash/size/行数/四预算，返回原已验证句柄，不修复或更新历史。PRIMARY新capability读取桥接仍输出原六字段metadata。正式设计器配置严格FILE_SOURCE→ASSERT(REJECT)→NDJSON FILE_SINK，非法改图保留策略并阻断；详情独立面板支持双语状态、主失败下载、零值、身份/运行切换撤销与MIME/size/SHA256下载校验。详细安全与兼容边界见 [quality-policy.md](docs/research/etl-expansion-matrix/quality-policy.md) 的独立授权下载节。

后端复用原focused-r1中真正绿色的57项子集，Access修复fixture后16项和最终affected-r2的54项均实际执行通过，0失败/错误/跳过，368冻结输入、真实Maven/容器/CLI及限定清扫退出0。原73项/5errors和54项/3errors的两个整门仍FAILED；只修固定storage identity循环冲突的测试fixture，保留生产根锁、同hash另一flow负例与原四预算。前端focused865/full1282均0失败/错误/跳过，lint/i18n/build退出0，两测试门不相加；96源输入与52文件dist身份`78e96d459bc96d320460602049f9fc11b2a059117a4228ea1d1d6df326152de8`绑定。正式HTTP、新dist实际交互/截图与新两JAR独立实装尚未执行，本阶段仍不关闭EXP06B、其余EXP或整体ETL目标。

### 2026-12-09 EXP-06B 新实体包独立实装、真实浏览器与最终收口

实装阶段复现并修复生产 `spring.jackson.default-property-inclusion=non_null` 下 `GET /etl/runs/{runId}/reject-artifact` 返回 `null` 时省略 `data` 字段导致前端解包为 `undefined` 的真实集成边界缺陷：先补 `EtlRunControllerTest` 非空 Jackson 回归取得有效首红（21 项中 1 失败），再由局部 `ExplicitDataResult` 显式保留 `data:null` 并 21/21 通过（提交 `2a001f9da107eae3907cd7a5ce33f2c7c4622ab7`）。

基于该干净提交离线打包 `reject-packages-r2`：backend JAR `1aa79ab17065d22219bc2179174b65e358b5a04385a45c0d41021df777d4ba0f`（53913829 字节）、worker JAR `473694a309a972c8edb2b6fb84147c91ad79263008aa54657861ed04e4287c53`（10241057 字节）、正式前端 52 文件 `78e96d459bc96d320460602049f9fc11b2a059117a4228ea1d1d6df326152de8`（已同步本地 `sql-manager-frontend/dist`），双模块构建清扫均退出 0。

独立 Docker Linux 环境 `reject-install-r6` 全程退出 0：4 项真实 worker 正例（`partial-reject-success`、`threshold-zero-failed` 主回滚仍保留 CONFIRMED 拒绝下载、`zero-reject-confirmed` 零字节确认、`legacy-cap-new-run` 独立 `null`）、5 项非法拓扑 422 零副作用、跨角色/缺失 409/404、26 项角色授权检查（ADMIN/owner 可读，foreign DBA/VIEWER 403）及 `owned-safety-fixture` 内容篡改与缺 sidecar 拒绝且不改写历史观察全部通过。无头 Chromium 真实浏览器完成 5 次原始 XHR Blob 逐字节核对下载、中英×亮暗×桌面/390×640/1280×400 共 12 组布局与真实 Tab 焦点几何、设计器拓扑阻断/恢复、5 项标注 PRESENTATION_ONLY 展示覆盖、陈旧响应与同账号 storage A→B→A 失效及离开页签撤销 Blob URL；控制台错误、运行异常与产品写尝试均为 0，容器与网络精确清理零失败。root 逐张目检全部 30 张截图（`reject-install-r6-visual-review.md`），开放视觉问题为 0。前序 `reject-install-r1`～`r5` 首红原样保留。至此 EXP-06B 正式收口；EXP-06C 跨记录规则继续依赖 EXP-10，下一波推进 EXP-07 节点样本预览与后续队列。
