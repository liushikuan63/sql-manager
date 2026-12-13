# ASSERT 质量策略：EXP06B 分阶段合同

B1 已实现 worker 内部不可变质量计划、每次运行独立的计量和输入完成检查。B2 在后端与 worker 以显式新 capability 开放 WARN/DROP，B3 增加正式设计器配置，B4 修复正式文件输出包装的执行接线；固定 B4 包已有真实运行及限定历史 UI 验收。B5a/B5b1/B5b2/B5c 分别增加非激活的拒绝文件内核、独立观测模型、schema6 存储前置及受信冻结计划，D1 将所属计划派生移入结果事务；这些后续改动均不属于该固定包。**专用 `file-output-v9-quality-reject-v1` 的拒绝文件交付、独立授权下载、正式 UI 与 `reject-packages-r2` / `reject-install-r6` 实体包实装及 30 张截图目视验收现已完成，EXP06B 本阶段正式收口（跨记录规则属 EXP06C，依赖 EXP10）。** 旧 capability 继续使用 `TransformChain.compile` 并拒绝质量字段，新 capability 才选择 `compileQuality`，旧 worker 不得忽略新配置。

## 配置与兼容

内部 `compileQuality` 入口允许 ASSERT 配置增加 `quality`：

```json
{
  "predicate": { "op": "GE", "field": "id", "value": 0 },
  "quality": {
    "action": "DROP",
    "maxFailures": 0,
    "maxFailureRatioBps": 0
  }
}
```

缺少 `quality` 保持旧严格 ASSERT：仅 TRUE 通过，FALSE 和 UNKNOWN 立即失败。显式 null、未知字段、未知 action、字符串/小数阈值均拒绝，不静默回填。`action` 必填：内部计划支持 WARN、DROP、REJECT，B2 外部合同仅开放 WARN/DROP，REJECT 必须等待独立拒绝产物合同。两个阈值均可省略；`maxFailures` 为 0～Long.MAX_VALUE 的整数，`maxFailureRatioBps` 为 0～10000 的整数，10000 表示 100%。0 是有效的零容忍值。

B2 的版本选择为精确列表：`file-chain-v4`、`http-chain-v3`、`jdbc-chain-v3`，以及三种来源各自的 `file-output-v5/v6/v9` 基础能力增加 `-quality-v1`。HTTP 可组合为 `base-retry-v1-quality-v1`；倒序后缀、未知基础版本和未来质量版本均拒绝。有质量配置才选择新版本，新版本必须存在质量 ASSERT。HTTP retry 的零值、必需字段与双端相等约束不变。定义、plan、snapshot hash、凭据 seal 和输出 artifact ID 继续绑定同一配置；旧版本改标签不能绕过验证。

## 正式设计器

线性链 ASSERT 的“违规处理”提供严格、警告和丢弃。严格模式省略 `quality`，保持原有立即失败行为；WARN/DROP 可填写最大违规行数和百分比，留空表示不设该项上限，填写 0 表示零容忍。百分比最多两位小数，按十进制文本换算为整数基点；最大行数以精确 JSON 整数保留至 Long.MAX_VALUE，不经 JavaScript 浮点数舍入。

输入中的 `25.`、超范围或其他非法文本保留显示并阻断保存、预检和发布。重排节点按稳定节点 ID 保留输入，切回严格、删除节点或重新加载草稿时清理对应缓冲。加载时已存在字段引用失配的可编辑草稿，也按原表单追踪修改并提供离开/刷新保护。未知字段、显式 null、REJECT 或错误类型的历史质量配置保持原定义只读，不自动转换或覆盖。

中英文输入提供关联标签、错误说明和键盘操作。窄屏/矮屏响应式重排时按实际工具栏位置恢复可见标签；工具栏后方的非焦点输入不拉动滚动，卸载释放观察和焦点监听。浏览器草稿保存读回只证明前端精确输入和保存流程；执行 WARN/DROP 仍要求后端与 worker 同时部署支持新 capability 的包。

## 每次运行、节点输入与完成

计划只保存谓词及配置。每个 `TransformChain.Execution` 独立保存每节点输入和违规数，不能复用已完成/失败状态；相同已编译计划可用于不同运行。各 ASSERT 的分母是实际到达该节点的完整输入数，包含 TRUE、FALSE、UNKNOWN。上游过滤/丢弃的行不进入下游分母；空输入为 0% 违规。

阈值在源 `read` 成功返回、未发生生命周期或回调错误且取消/超时检查通过后执行。次数和比例均为包含边界的最大值：只有严格超过才失败，两个配置必须同时满足。比例用整数交叉乘法精确比较，不使用舍入或会溢出的 long 乘法。不在输入前缀上判断比例，避免第一行违规、后续合格导致可接受的运行被提前终止。

阈值失败为安全 `QUALITY_THRESHOLD_EXCEEDED` 值错误，进入现有 INVALID_VALUE/回滚路径。源关闭仍由原 executor 执行；源尾部失败、取消、关闭失败和提交未知继续保留原边界。阈值通过不代表关闭成功或目标已提交。

FILE/HTTP/JDBC 到文件的正式 `plan.source(...)` 包装也为每次创建保留独立 `Execution`，逐行调用该状态，而非直接调用不接受质量规则的旧 `transform.apply`。输出字段及字节预算检查继续包围实际交付；质量完成回调只在正常 EOF 后由 `ChainRecordSource` 调用。关闭未读取或未完成的源、尾部错误、下游回调失败（包括源吞掉该错误）、取消或超时都不能触发完成回调。DAG 继续沿原无质量完成回调的路由合同，不因本修复开放 ASSERT 或 FILE_SINK。

## 行结果、诊断与拒绝目的地

- WARN：违规行继续下游，节点只计 output；额外安全事件不增加 rejected，也不保存行值或原异常。
- DROP：违规行不交下游，节点只计 dropped，记录安全事件。
- REJECT：违规行交给显式拒绝目的地，接受成功后才计 rejected。没有目的地或写入失败时运行失败，保留 input 大于已确认结果，不能当 DROP 或虚构拒绝成功。

B5a 为该内部回调增加独立 NDJSON 文件目的地；B5b2 另提供包内受信调用的独立存储前置，B5c 增加专用冻结合同并保持执行拒绝；RESULT、发布确认、下载及正式 REJECT UI 仍未接入。回调接收原 typed row；计划和计数状态不保存行值。拒绝文件包含原行值，必须沿独立数据授权访问，不能塞入安全诊断；本地写入或发布成功不等于服务器已确认、已持久化或可下载。

现阶段安全事件沿已有 TRANSFORM_VALUE_INVALID 枚举和 numeric rule/field 索引，最多 8 条并带截断事实。旧七字段摘要、独立诊断 schema5、RESULT/ACK/nonce/seq/generation/hash/fencing 不变。节点 output/rejected 只表示对应回调成功，不能证明主目标或拒绝产物已经提交。

## B5a 内部拒绝文件与生命周期

`RejectArtifactPlan` 冻结 run/generation/snapshot hash/storage、单个 REJECT ASSERT 的 node/rule/field、完整字段声明、独立 artifact ID/schema hash 及行数、累计字节、字段和单行 envelope 预算。完整字段声明包含字符串长度及时间小数精度；空输入也先核对目的地与转换链，不能等第一条违规行才发现不匹配。零行预算有效，字节预算沿既有文件预算保持正数。

`RejectArtifactWriter` 复用生产 typed JSON codec。每行固定为 `schemaVersion,nodeId,ruleIndex,fieldIndex,record` 五字段 envelope，字节预算包含完整 UTF-8 和结尾 LF。只有整行写调用成功返回后才增加 accepted，转换链再增加 rejected；部分写失败不得确认该行。线程归属和操作中重入检查共同保护预算；即使 checkpoint 吞掉重入错误，外层操作也不能成功。

`RejectArtifactStager` 独占并关闭传入源，只处理完整输入并 seal，不提交或发布任一目标。正常 EOF 后由内部 `finish` 判定最终阈值；只有这次调用产生的阈值异常可以标为完整阈值失败。源关闭和最终取消检查通过后才 seal。源尾错、下游失败、取消、关闭失败或 preflight 不匹配均使 writer 失效，调用方捕获错误后也不能继续 seal 部分集合。preflight 失败关闭独占源一次，附加关闭错误不得覆盖原错。

本地状态为 WRITING、SEALED、PUBLISHED_LOCAL、FAILED_UNPUBLISHED、DISCARDED 或 UNKNOWN。seal 必须核对实际文件大小和 hash；publish 在调用文件副作用前先进入 UNKNOWN，异常不自动重放、不删除可能已发布的对象。只有可证明未发布的临时文件可以清理，清理结果不明继续保留 UNKNOWN。严格十六字段 descriptor 绑定身份和预算，但只是本地候选事实，没有服务器 CONFIRMED 语义。主目标与拒绝产物的独立结果、持久化后 ACK、恢复及分别授权下载仍须由 B5b 实现，外部 REJECT 继续拒绝。

## B5b1 独立观测模型（尚未激活）

Java 21 worker 与 Java 8 backend 以独立三字段对象 `schemaVersion,status,artifact` 表示拒绝产物观测。`CONFIRMED` 必须有完整且身份重算一致的十六字段 descriptor；`UNKNOWN` 允许没有 descriptor，例如创建、清理或 seal 前已经出现不明结果。只有已证明清理成功才允许 `NOT_PUBLISHED`，此时 artifact 必须为 null。SEALED/PUBLISHED_LOCAL 等本地状态不能生成 CONFIRMED；shape 验证接受 CONFIRMED 不等于获得持久确认或文件权限。

两端重算同一角色命名空间、run/generation/hash、完整字段 schema hash 和预算，保留 generation 的 long 极值。Java 8 合同局部固定 Java 21 的空白字符集合：纯 U+2003 等空白字段名拒绝，U+180E 等非空白字段名保持一致接受，不修改其他既有 schema 接受域。

本批真实两 JVM 门为 worker 40 项、backend 52 项，均全部执行、0 失败/错误/跳过；160/336 项冻结输入与限定清扫退出 0。三个模型文件由实际 Java 21 测试编码后交 Java 8 消费，包含 nullable UNKNOWN、空拒绝集合、2^53+1/Long.MAX_VALUE 及 Unicode 分类边界。独审先发现的纯 Unicode 空白差异已有有效 backend 52 总/1 失败首红及修复后绿，原证保留。这些是独立模型字节兼容证据；还没有协商 START/RESULT 新帧、拒绝发布许可、同事务持久 ACK、授权下载或正式 REJECT UI，外部 REJECT 继续拒绝。

## B5b2 schema6 与三观测存储前置（尚未激活）

管理库当前版本为 6，`schema_version` 与 `minimum_runtime_version` 同为 6。新增独立 `t_etl_run_reject` 表，列为 `id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time`；不扩原七字段 `summary_json` 或版本 1 的独立诊断。`plan_hash` 是完整 Plan identity 与原四项预算的内部规范化 hash，未存 `plan_json`。即使 UNKNOWN 的 artifact 为 null 或观测为 NOT_PUBLISHED，也不能换绑同一次执行的其他节点、schema、主产物或预算。

`EtlFlowStore` 的包内七参入口在同一 parent run 行锁、同一独立事务下写入 summary、diagnostics 和 reject，沿用 run/generation/hash、版本及终态 fence。任一冲突或第三写失败回滚本次三项新写。通过严格整数合同后按规范 JSON 比较幂等值，整数节点类型与字段顺序变化不构成冲突，`1.0` 仍拒绝；重放保留首次时间。旧 summary/五参入口不碰拒绝行；损坏拒绝行会在拒绝观测专用读取及七参重放校验时报错，不影响旧 summary/五参、公开 details 或内部协调查询。

受信 Plan 来源由调用方负责；run/generation/hash 匹配本身不能证明 Plan 来自冻结 snapshot。本批没有生产 caller、文件确认 writer 或许可，首次 CONFIRMED 一律拒绝。测试种子的既有服务器 CONFIRMED 接到 UNKNOWN(null/同 descriptor) 时保留原事实和时间，不降级；其他冲突拒绝。`EtlRunSession` 仍只持久 summary 与可选 diagnostics，不能把本存储门当第三观测的 RESULT/ACK 生产验收。

已有 schema5 必须显式升级；前置检查只允许新拒绝表缺失，旧表缺失或已存在的新表损坏均拒绝，DDL 中断可重入，完整结构验证及 ledger CAS 成功后才记录版本 6，无历史回填。H2 受影响 18 suites/228 项、PostgreSQL 16.15 与 MySQL 8.4.11 各 2 suites/16 项均实际执行、0 失败/错误/跳过；341 项冻结输入一致，各限定清扫退出 0，自有双 DB 容器/匿名卷/端口已清理并独立读回。有效数值幂等首红、编译量具失败与原证均保留。旧固定 v5 JAR 提取的 Manager/DataInitializer 字节及 DDL 证明旧类在 schema6 前置拒绝，不等于完整旧 Boot 进程启动或新实体包实装。

## B5c 受信冻结计划（执行入口仍关闭）

专用 `file-output-v9-quality-reject-v1` 只允许三个节点：`FILE_SOURCE → ASSERT(REJECT) → NDJSON FILE_SINK`。唯一 ASSERT 的完整配置及阈值先按原 REJECT 语义验证，私有 DROP 视图仅复用既有 source/schema/graph 绑定检查，不返回该视图或传给执行器。其他 source、额外转换、分支、多规则节点及 DAG 均不在本批合同内；旧 capability 不接受 REJECT。

快照顶层固定六个字段，plan 固定七个字段，独立 reject 固定十一个字段。冻结单规则身份、直接字段索引 0 或复合谓词的显式 null、完整 typed 字段及 schema hash、同 storage 和独立四项预算。`server-reject-budget-v1` 的发布默认值为 maxRows=10000、maxBytes=67108864、maxFieldBytes=65536、maxEnvelopeBytes=1048576，与 ASSERT 失败阈值无关；读回使用原冻结值，maxRows=0 有效。字段长度、DECIMAL 精度/小数位、时间小数精度及字段顺序都参与绑定；重新计算外层 hash 不能绕过内部不一致。

两端均从完整快照重算 snapshot hash、主 artifact ID 及独立 REJECT Plan，不接收额外调用方 context。服务器 `EtlFlowStore.rejectPlan` 锁定 owning run，从其真实 flow/version 的原持久字节、hash、versionNo 和 protocolVersion 派生；跨 flow 借用版本、版本号不符及字节损坏拒绝。该独立读取入口尚未代替 B5b2 七参存储入口中的 caller Plan，生产 RESULT 仍只有原两观测，下一批须在同一个结果事务内完成派生与第三写入。

编译器可以冻结该专用合同，但创建执行前返回 `ETL_REJECT_RUNTIME_UNAVAILABLE` 422，先于 worker 安装检查和 run 插入。内部 Session 也先核 owning 版本再拒绝；worker 的 plain/sealed START 在解密、source 打开或 MAY_WRITE 前返回 `QUALITY_REJECT_RUNTIME_UNAVAILABLE`。真实 HELLO 后密封的生产 pipe 回归只有 HELLO、exit1、connection opens=0 且无 MAY_WRITE；这证明提前拒绝，不是新版本已成功准入或已执行拒绝文件。

最终冻结受影响门为 Java 21 worker 183 项、Java 8 backend 195 项，均实际执行且失败/错误/跳过为 0，分别冻结 162/344 份输入，限定清扫退出 0。worker 实际编码三份完整 snapshot/derived identity 字节，Java 8 重新从 snapshot 派生并比较，覆盖精确 long、完整十字段、Unicode、0/null 索引和零行预算；独立 consumer 门另记录输入路径及读前后 SHA256/大小。跨 JVM 证据不等于密封 START 成功、第三 RESULT 持久 ACK、文件确认或新包实装。

## D1 所属计划与结果同事务（尚未激活）

包内六参 `recordResultObservation` 不接受 caller Plan，先在允许加锁的 `REQUIRES_NEW`、`READ_COMMITTED` 事务中锁定 parent run 并校验执行身份和终态，再读取一次真实所属版本，从原 snapshot 字节派生 Plan 后写入 summary、diagnostics、reject。diagnostics 和 reject 都是必填；原冻结的四项预算参与绑定，零行预算、nullable UNKNOWN/NOT_PUBLISHED 和精确 long 沿原合同处理。跨 flow 版本、坏原始字节、自洽伪造的节点/schema/storage/主产物/预算及旧 generation/hash 均不能换绑。第三项实际写入后异常仍回滚本次全部三项，重放保留首次时间和既有服务器确认。

三参 `getRejectArtifactObservation` 使用同样的 parent run 锁和所属快照派生，缺观察行返回 null，不创建或修复行。该事务没有 JDBC read-only 标志，因为 PostgreSQL 不允许在 read-only 事务中执行 `FOR UPDATE`；不调用另开事务的 `rejectPlan`，避免嵌套持锁。旧四/五参写入及带 caller Plan 的包内测试接缝保留原行为，损坏 reject 仍与公开 details、内部协调及旧入口隔离。

D1 最终 H2 聚焦 15 项及受影响 6 suites/118 项均实际执行，0 失败/错误/跳过；PostgreSQL 16.15 与 MySQL 8.4.11 各执行同一新 IT 的 15 项，也均为 0 失败/错误/跳过。各门绑定 346 项冻结输入；受影响门与最终聚焦门仅新测试的一条错 hash 断言不同，产品及六个执行 suite 不变，复用该受影响结果。两数据库门使用 Java 8，原 XML、方法集合及输入 SHA 已核对，限定清扫均真实退出 0；自有双库容器、匿名卷及随机 loopback 端口已清理并独立读回。

D1 只提供内部事务入口；Session 尚未调用第三观察，首次 CONFIRMED 仍拒绝，独立发布许可、真实文件确认、持久后第三项 ACK、下载和正式 REJECT UI 仍未接入。专用 capability 的 Service/Session/worker 提前拒绝继续有效，不能据本存储入口宣称 REJECT 可执行。

## B1 实际验证与后续门

有效首红保留旧配置拒绝新语义，以及真实 JDBC 终态将阈值误归为读取失败的反例。最终受影响 worker 门 762 总/758 实际执行、0 失败/错误、4 个宿主文件身份条件跳过。包含最终比例、零阈值、空输入、跨运行隔离、整数极值、拒绝回调失败、事件上限、旧入口拒绝和真实 H2 批写后回滚/提交确认顺序。H2 fixture 只对方言元数据做广告适配，不称真实 PostgreSQL 验收。

B2 合同门：backend 361 项、worker START 722 项、worker 实际图执行及受影响门 457 项、backend 启动/存储及编译门 371 项，均实际执行且 0 失败/错误/跳过。各门分别记录，存在覆盖交集，不相加冒充独立用例数。新测试验证 12 种端点及 HTTP 组合的 plain/sealed START、过期 seal、完整 EOF 后零阈值、定义/plan 不一致及旧版拒绝；后端 FILE 启动仍绑定原文件引导与唯一 sink 凭据。首轮新增服务 fixture 未同步输出 schema/mappings 的 2 失败已保留，修成合法快照并显式预校验后通过，不记作产品首红。所有门冻结输入不变、限定构建根 sweeper 退出 0。

B3 正式 UI 已完成本阶段验证：完整前端 1060 项实际通过、0 失败/跳过，lint/i18n/build 退出 0；最后的滚动取整修复另验质量聚焦 20 项、0 失败（570 项按筛选跳过）、lint/build 退出 0。正式新 dist 的 14 项浏览器检查通过，包含 Long.MAX_VALUE/0 的实际草稿保存读回、中间态和非法输入阻断、双语窄屏/矮屏、键盘和未知策略只读，最终 7 张截图逐张目检。原始英文裁切、响应式侧栏时序、非焦点误滚几何及半像素裁切失败证据均保留。此阶段浏览器使用已有 metrics 后端保存草稿，未执行新质量运行，不能替代后续新包实装。

B4 的有效首红直接调用解析后的正式 JDBC→FILE 包装：18 个实际用例在首行错误进入旧转换入口，另 18 个 FILE 用例在 Windows 按 POSIX 条件跳过。修复后的 Linux/POSIX 受影响门 689 项全部实际执行，0 失败/错误/跳过，包含真实文件输入、H2 JDBC 游标到三种文件格式的 WARN/DROP、EOF 比例等界/越界、空输入与数值 0；源包装测试不自行替换转换链，也不冒充文件发布验收。Windows 生产/生命周期门 88 总、70 执行、18 平台跳过，其他受影响门 601 总、595 执行、6 平台跳过，均 0 失败/错误。三门输入保持冻结、限定清扫退出 0。最初两次 Linux 离线仓库配置失败没有执行测试，原证保留；使用专属离线配置后才执行上述 Linux 门，没有修改宿主配置或共享缓存。

B5a 有效首红包含 EOF 后取消仍 seal、空源绕过完整目的地匹配，以及独审发现的失败后继续 seal、preflight 漏 close、同线程重入预算和 open checkpoint 错误清洗。修复后受影响门两端均为 1101 总：Windows 实际执行 1078、23 平台跳过（本批 POSIX 文件 5 项及 B4 文件 18 项）；Linux/POSIX 1101 项全部执行，均 0 失败/错误。两门 158 项冻结输入一致且与源码逐项相符，限定清扫退出 0。POSIX 五项真实文件用例核全文字节、0600、空文件、部分输入清理、碰撞不覆盖及实际发布后丢回执保留 UNKNOWN。新层专测 INT64/STRING/DECIMAL，其他 typed 编码复用既有 codec；这些不是生产双目标事务、RESULT/ACK 或恢复验收。

固定 `93e0536` B4 包已有 27 个真实 FILE/HTTP/JDBC 运行、7 个非法合同及 3 个 native 准入检查；取消量具误判通过独立重评纠正，无重复运行。恢复副本只读回原 27 个历史，没有恢复源文件或成功产物；浏览器历史 summary/diagnostics 限定通过，metadata 404、toast 遮标题/摘要上缘及英文页中文提示仍保留，两轮浏览器和恢复控制器原 exit1 不覆盖。该结果不证明完整设计器、下载/发布或英文整体通过，也不包含 B5a/B5b1/B5b2/B5c。

下一步定义显式协商及联合 UTF-8 帧预算，再接独立发布许可/服务器确认、第三观测持久后 ACK、授权下载与正式 REJECT UI、新实体包验收。主目标与拒绝产物分别保留 UNKNOWN。EXP06C 跨记录规则继续依赖 EXP10。

## D2 RESULT 协议预算与不可执行边界（2026-12-08）

D2 只增加协议层的拒绝产物 context、双 payload 的原始 UTF-8 字节预算和条件性持久 ACK 协作者，尚未开放生产 REJECT 执行入口。diagnostics 必须先协商；selected RESULT 严格为 16 个字段，diagnostics-only 为 15 个字段，旧路径保持 14 个字段。拒绝 payload 与诊断 payload 分别最多 4096 字节，协商 envelope 最多 1024 字节，完整 frame 仍最多 16384 字节；预算按原始 UTF-8 字节计算，不按字符数或重新序列化结果计算。

worker 在本地 payload、身份、预算和四条件协商检查完成后、第一次 `output.write` 前提交序号；本地拒绝不消耗序号，partial write、flush 或 ACK 失败不回退已提交序号。backend 只有 summary、diagnostics 和 reject 三项持久化成功后才发送 RESULT ACK；失败时不发送该 ACK。D2 的协作者仍由 `EtlRunSession` 的 REJECT runtime guard 保护，`EtlRunService` 不请求该 capability；plain/sealed START、source 打开、permit、MAY_WRITE、文件确认、下载和正式 REJECT UI 均未接入。

worker `focused-r2` 32 项全执行通过；backend `ack-final-r2` 将 REJECT 协议/预算、Session/RESULT 兼容、FILE 输出与 ACK 协作者合并冻结，77 项全执行通过，其中独立 H2 回归验证三项观察可由另一连接读到后才写首个 ACK 字节、第三项写入失败回滚且不发 ACK、ACK 写入/flush 失败时保留已提交观察，以及 UNKNOWN 主结果不改变锁和终态。该 receipt 冻结 352 个 backend 输入；worker focused 与 producer receipt 分别冻结 166 个输入，均与当前 integration 源逐文件 SHA 匹配。

Java 21 producer `producer-r2` 与 Java 8 consumer `consumer-wire-final-r2` 对应同一 `protocol-wire-worker-r3` 目录：9 个原始 JSON 的成员、SHA256 和字节数在 consumer 前后均一致。`protocol-wire-manifest-final-r1.json` 绑定两份 verification receipt 的 SHA，并核对生产者输出与消费者输入逐项相同；producer 和 consumer 各执行 1 项，限定清扫均退出 0。首轮 `ack-final-r1` 是测试源码编译失败、0 项执行，修正继承方法名后由 `ack-final-r2` 验证；较早 worker focused-r1 的 32 项中 2 项失败，backend focused-r1 在编译阶段退出且 0 项执行，原始记录保留。当前保存的证据未找到“缺 wire”首次失败回执，不将该说法当作已验证首红。以上证据只证明协议解析、预算、ACK 协作者和字节兼容性，不证明 REJECT 运行、双产物发布、服务器 CONFIRMED 或完整 EXP06B/ETL 交付。

## D3 worker 双暂存（执行入口仍关闭）

`RejectFileOutputSnapshotPlan` 从严格验证后的 FILE 计划只提取不可变 `FileInput` 与输出 metadata，丢弃私有 DROP 执行视图；raw source 保留文件身份、全文 hash、字段、行数、EOF、回调及关闭保护，不执行转换。`RejectFileArtifactStager` 将该源交给唯一 `RejectArtifactStager` 和唯一 REJECT `Execution`；主输出回调只校验与编码通过行，拒绝行在完整 envelope 写成功后才计 rejected。旧 FILE/HTTP/JDBC 输出路径继续使用各自原转换与完成门。

双暂存成功要求完整 EOF、最终质量阈值判定、源关闭、取消/超时检查、reject seal、主 writer finish、主文件 force/hash 和最后一次检查全部成功。完整阈值失败仍收集尾部拒绝行并完成两个文件；任何读取、关闭、晚回调、写入或 finish 失败均不能返回完整暂存。reject 已 SEALED 不代表主文件已完成，主 finish 失败必须清理已 seal 的拒绝暂存。`Prepared` 只持有两份 sealed、unpublished 文件和观测，没有许可、发布、确认或运行终态方法。

两份资源分别清理一次。discard 返回 false、抛异常或创建失败且无 handle 时，只将不能证明不存在的所属角色记为未知；仍尝试另一角色的清理，不推导主事务回滚。相同暂存对象的重复 discard/close 不重做清理，完成后的晚回调不能增加计数。

本批 Linux/POSIX `affected-r1` 的 14 suites、440 项全部实际执行，0 失败/错误/跳过，169 项 worker 输入保持冻结，限定清扫退出 0。包含真实两份 0600 私有文件的全文 bytes/size/hash、空/全通过/全拒绝/混合/long 极值、同长合法 JSON 错 hash、EOF 后替换 asset 导致 close 失败、关闭后取消和主文件 force/hash 后丢回执；故障接缝另验两角色清理抛异常、吞回调失败和主 finish 失败。首轮 focused 24 项对应当时 168 项输入；之后添加 POSIX 测试的 native 首轮为 33 项/169 输入，最终 440 项包含新增清理回归，三个门存在交集，不相加。

本子切片不请求独立 role permit，不发布任一文件，不写服务器 sidecar 或首次 CONFIRMED，不调用主目标 commit/rollback/outcome hook，也未接第三 RESULT、下载、正式 REJECT UI 或新实体包。Service/Session/plain 与 sealed START 的 runtime guard 保持关闭；同根联合峰值预算及后续独立确认链仍须完成，不据暂存门宣布 EXP06B 或整体 ETL 完成。

## D3 后端首次确认前置（执行入口仍关闭）

包内 `EtlRejectConfirmation` 只拥有一个候选和一次许可、一次确认尝试。许可事务锁定 run，校验 RUNNING、generation/hash、步骤及全部目标锁，再从一次真实所属 snapshot 派生 Plan，经过 admission/ownership gate 后由固定 `EtlRejectArtifactStore` 签发私有 Authority。typed Permit 绑定签发 store、真实根身份、完整候选深拷贝、Plan hash、run/generation/hash、nonce 和许可序号；调用方修改原 descriptor 不能改变已获许可的候选。该对象不是可由 worker JSON 构造的凭证。

许可 ACK 第一个字节写出前，协作者即记录许可可能已到 worker；write 或 flush 丢失不撤销该事实，也不允许再次许可。后续同候选确认可以保留独立文件事实。确认重新取得同一 run 锁并派生所属 Plan，校验候选、步骤及目标锁后，固定文件 verifier 完成 sidecar，再写首次 `t_etl_run_reject` CONFIRMED；锁一直保持到 SQL 事务提交。已获许可的同一执行处于 CANCEL_REQUESTED 时可以确认，不能新发许可或凭此改变主终态、释放锁、提前写 summary/diagnostics。其他终态、旧 generation/hash 或缺锁均在文件确认前拒绝。

REJECT 文件使用独立 `<artifactId>.reject-confirmed`，内容为严格三字段 `{schemaVersion,planHash,artifact}`，上限 5120 字节。先校验真实私有 regular 文件的 NOFOLLOW、单链接、权限、fileKey、size 和 SHA256，再以 CREATE_NEW/0600 临时文件、force、无覆盖 hard link、unlink、目录 force 和严格回读确认。已有相同 sidecar 幂等，冲突不覆盖、不删除；SQL 失败保留已 durable 的文件与 sidecar，且不发送确认 ACK。确认 ACK 复用原八字段 envelope，仅在事务完整返回后发送；ACK 丢失不能擦除已提交事实。正式接线必须使用现有 ownership-wrapped DataSource，租约丢失不能绕过 SQL/commit 检查。

首次确认前置版本的 verifier 只证明物理 size/hash/身份与冻结声明一致；后续同句柄内容校验见下节。`inspect/open` 仍是包内字节访问，尚未提供 HTTP 或用户权限下载。文件存在、物理确认和本协作者的 ACK 都不能代替正式 selected 帧的身份、连续 seq、MAY_WRITE、双暂存完成及单次发布顺序验证。

同根容量方法按实际目录扫描收费。以主文件预算 M、拒绝预算 R、主 metadata 上限 Km 和拒绝 metadata 上限 Kr，预检取 `max(M+2R, M+R+2Kr, 2M+R+Kr, M+R+Kr+2Km)`，保留五个额外目录项并使用 exact long 算术。许可阶段两份 sealed temp 已计入实际目录，只增 R/一个 data hard link，避免重复整批预留；sidecar 阶段再核自己的临时与 final 峰值。联合 `checkReady` 尚未接正式 Service，方法与目录边界测试通过不表示生产联合容量门已经生效。

Linux 首门 `focused-r1` 实际执行 14 项（确认协作者 12 项、容量外层 2 项），没有发现或执行 nested 物理测试；另一个 `native-affected-r1` 的 14 份 XML、315 项全部实际执行，包含 9 项 NativeStorage 和 7 项 NativePublication，0 失败/错误/跳过。后者 Maven 与容器退出均为 0，原验证脚本因只按 suite 名识别 nested selector 而退出 1；原 FAILED 回执保留，独审按真实 testcase.classname 重评全部通过，没有重跑 315 项或把量具失败改写为原脚本通过。两门使用同一 356 输入且实际 case 无交集；后续通用化测试 fixture 后的 `focused-r2` 从 357 输入重验确认 12 项全部通过，不重复累计这些确认用例。

最终数据库 fixture 只在 CREATE 成功返回后建立 namespace 清理所有权，失败或未知 CREATE 不执行 DROP。针对这一唯一 IT 变化单独冻结 357 输入，冻结本身明确未执行测试；`db-r2` 再用相同输入在独立 Linux Java 8 Maven 容器中执行 PostgreSQL 16.15 和 MySQL 8.4.11，每库均为同一继承方法集 12 项，0 失败/错误/跳过。每库原始 XML、实际 Maven/容器退出 0、输入和 settings 前后 SHA/size、限定清扫退出 0，以及任务自有容器/匿名卷/internal network 的精确清理均有记录。`db-r1` 在 created 容器的 NetworkID 尚空时被网络量具拦截，0 项测试且资源清理完成；修正只区分 created 前态与启动后严格网络 ID，原失败证据不覆盖。

这些用例验证真实文件、事务锁、独立连接可见性及 ACK 丢失；commit 失败用例是在实际 JDBC commit 前注入异常，不代表已经覆盖驱动提交后断链所致的提交结果未知。Service/Session/plain/sealed START 继续提前拒绝 REJECT。正式 role 帧/双发布及第三 RESULT 接线、授权下载、正式 REJECT UI、新实体包与 EXP 队列仍未完成。

## D3 同句柄 typed REJECT 内容校验（执行入口仍关闭）

Plan 额外保留所属 snapshot 派生字段声明的深拷贝，不改变十六字段 descriptor、identity 或 storageBindingHash 公式。`confirm/inspect/open` 共用同一内容 verifier：先沿原 NOFOLLOW、私有权限、单链接和文件身份门打开 FileChannel，再用该句柄分块读取并同时核 SHA256、size、实际行数和每行内容，结束后复验文件身份并把返回流位置归零。不会另开路径读取内容，也不把整个文件留在内存；单行缓存受 envelope 预算限制。

内容必须是严格 UTF-8 NDJSON，每行都有末尾 LF，LF 计入 envelope 和累计字节预算；拒绝 CR、空行、重复字段、额外字段、缺字段和嵌套值。每行完整五字段 envelope 的 schemaVersion、nodeId、ruleIndex、fieldIndex 必须匹配所属 Plan，`0` 与 compound `null` 分别保留。record 必须恰好包含冻结字段，逐项核对 nullable、九种 typed token/range/schema、字符串长度、canonical Base64、时间精度及字段格式化字节预算。decimal 按 coefficient 与最终 scale 解析，保留 trailing zero，并接受合法的 MIN_SCALE 零 `0E+2147483648`；不经普通 JsonNode 数值树转换。四预算、真实 rowCount、size 和 hash 必须同时一致，空文件及 maxRows=0 仍合法。

失败对外只返回固定安全码，不附带原行、字段值或解析 cause。确认链会在 sidecar 创建、SQL 首次 CONFIRMED 和确认 ACK 之前拒绝内容错误，且不改变主 summary、diagnostics、目标控制或 RUNNING 状态；许可 ACK 与确认 ACK 的先后含义不合并。本校验不重新执行 ASSERT，也不证明 source EOF、publish、生产准入或用户下载授权。

有效首红为旧实现接受真实 hash/size 正确的 `{}+LF`，实际 1 项失败，原证保留。修复后的 Linux `content-focused-r1` 实际 26 项（verifier 11、外层容量 2、H2 确认 13），显式 `$NativeStorage` 的 `content-native-r1` 实际 10 项，`content-large-r1` 单独执行新增大边界方法 1 项，三门均 0 失败/错误/跳过、Maven/容器/限定清扫退出 0。大边界覆盖 8 MiB envelope 和 1 MiB field 的精确值与 +1，跨多个读取块；相对前两门只新增此完整方法，其余输入与原方法字节不变，不重复累计旧门。

Java 21 `producer-r1` 从 170 个冻结输入执行 1 项正式 writer/TransformChain 编码测试，生成三对 control/NDJSON 及 manifest；Java 8 `consumer-r1` 从 360 个冻结输入执行 1 项，从 owning snapshot 独立派生 Plan，再用正式 verifier 消费原始字节的冻结副本。三场景覆盖全部九类型、nullable、INT64 两端、decimal trailing zero/MIN_SCALE 零、Unicode/转义、binary、temporal nanos、fieldIndex=0/compound null 和空 maxRows=0；七文件原始集合、SHA/size 与消费副本前后保持。两端原 XML 均为 1 项通过，Maven 和限定清扫退出 0。consumer 原 runner exit1 保留：其唯一 false check 把已 resolve 的 D 盘 JDK 配置路径与 XML 中未 resolve 的 C 盘 junction 路径直接比较；两侧真实路径指向同一 Java 8 JDK，按真实路径复核，不将原 FAILED 改写为原 runner 通过。MemoryOutput seal 只证明编码互操作，不证明物理发布或 RESULT/ACK。

证据沿外部 `etl-quality-reject-delivery/confirmation-backend-content-{red-r1,focused-r1,native-r1,large-r1}/`、`content-wire-{worker-producer-r1,backend-consumer-r1}/` 与 `content-wire-r1/`，原始回执、XML 和失败证据均保留。联合 `checkReady` 的 Service 接线、正式 role 帧/双 publish/第三 RESULT、授权下载、正式 UI、新实体包和 EXP 余项继续开放；不能据本内容门关闭 EXP06B 或整体 ETL。

## D3 正式 REJECT runtime 与封闭释放

本节记录上述前置切片之后的运行接线；前文“执行入口仍关闭”是相应切片当时的状态。当前仅为严格的 `FILE_SOURCE → ASSERT(REJECT) → NDJSON FILE_SINK` 专用 capability 启用生产路径。Service 在新 run 准入事务内调用同根联合容量预检；缺少独立 REJECT store 的兼容 constructor 继续拒绝该 capability。HTTP/JDBC source、其他转换、分支及 DAG 没有因此获得 REJECT 执行能力。

Service 为独立子进程请求 diagnostics 和 reject-artifact 协商，将真实 Process 绑定 Session，并把两角色的固定根和派生 artifact ID 随密封 START 交给 worker。selected 模式要求 diagnostics，严格连续 nonce/seq/run/generation/hash 和角色帧预算；旧 HELLO、14/15 字段 RESULT 与旧执行路径保持。worker 完整暂存两文件后依次请求 `REJECT_PUBLISH`、发布拒绝文件、发送 `REJECT_PUBLISHED` 并等待服务器持久确认，再处理主目标提交。完整阈值失败仍可确认完整拒绝集合，但主文件须清理并走真实回滚，主摘要保持 FAILED/INVALID_VALUE/ROLLED_BACK。

许可可能发出后，清理本地文件不能证明 NOT_PUBLISHED。许可、发布或确认 ACK 丢失保留角色 UNKNOWN，主目标按自身提交/回滚事实记录；已在服务器持久的独立 CONFIRMED 不随主 FAILED、取消或 UNKNOWN 降级。Session 在确认 ACK 前保留已提交事实；第三 RESULT 的 summary、diagnostics、reject 在同一结果事务持久成功后才 ACK。原七字段 summary、独立诊断及十六字段拒绝 descriptor 不合并，也不把 sink output 或暂存数量当作提交/发布数量。

主 terminal 默认保留 selected REJECT 的目标根预留。只有完成 RESULT ACK、绑定所属真实 Process 且确认其退出的 Session 能铸造封闭凭证；Store 在同一 parent run 锁内重核 owning snapshot、执行 fence、全部 steps/root、三项持久观察、主 settled 状态和独立角色状态后精确删除锁。角色必须 CONFIRMED，或从未可能发出许可且观测为 NOT_PUBLISHED；UNKNOWN、缺观察、旧 fence、活子进程或不完整锁全部保留预留。generation=1 的 QUEUED 无写取消由 parent 锁串行处理。另一窄路径仅允许 Service 已到 execute.finally 且从未尝试 launch 时铸造未启动凭证；进入 startWorker 前先标 launchAttempted，启动抛错或缺 Process 不能据此推断未启动。异常处理先限时停止自有子进程再协调状态，fatal Error 原样逸出。

worker `stage-worker-selected-r2` 的 62 项全执行通过，174 份输入冻结。backend 最终聚焦分别复用 Confirmation13、角色预算3、Session5、Lifecycle20 和 RoleProtocol5，共 46 个不同 testcase，均 0 失败/错误/跳过；旧 selected-r2 整门曾有 2 failures/12 errors，保留为 FAILED，不能把其中绿子集说成整门通过。受影响旧链路首门 339 总/338 执行有一项永久存活 mock 导致的失败及一项 Linux 不适用 skip；只修测试进程状态后精确重验 Service9 和显式 NativePublication7，16 项全部通过。复用其余未改通过项后覆盖 345 个不同的执行通过项，旧平台 skip 仍单列；最终独审按实际 testcase 身份核定聚焦46、受影响345、worker62与纵向2互不重复，共455个已执行通过项；历史失败整门及平台skip另行保留，这455项仍不代表完整项目测试量。

`runtime-service-vertical-r4` 在 Linux/POSIX 自有容器中由实际 Java 8 Service 启动新 Java 21 worker JAR，两个测试均实际通过、0 失败/错误/跳过，完成四个真实子进程运行。两组同根序列分别为 SUCCEEDED→SUCCEEDED（实际退出码 `[0]`→`[0,0]`）和 FAILED→SUCCEEDED（`[1]`→`[1,0]`）；每次从独立 Store/SQL 读回三项观察，核对 run/generation/hash、2 条拒绝记录、完整 bytes/hash/size、独立 sidecar 和主文件提交或缺失，确认子进程停止、根锁为 0、第二次运行不改变首个产物及原 source。未请求任何 JDBC source/目标连接。这是该严格 FILE 拓扑的 Service/worker 纵向证据，尚不等于正式 HTTP/UI 或完整新实体包实装。

纵向门绑定 worker174/backend366 共 540 份冻结输入，包为 `runtime-service-vertical-r4/packages/worker.jar`，SHA256 `338e3e8f2e56ad6b658fe8c876043e2614ddce7deb7781537bb55f3b73d3f309`，大小 10241054 字节；skipTests 打包不计测试。三个自有容器及 JDK 传递卷精确清理，两模块限定异步 sweeper 真实退出 0。原 r4 runner 退出 1：测试和容器都成功，但复制 64 位 artifact 文件名到 C 盘证据长路径触发 WinError 3；原 FAILED、错误和已复制 readback 不覆盖。独立补充审计 `runtime-vertical-r4-independent-recovery-r1.json` 的 20 项检查全部通过，从任务自有短 D 盘的 18 个原文件核对四份 readback 与 14 个缺失副本的精确映射，并只读重评原 collector 的完整四 run 规则；未重跑测试或补写原证目录。SQL、同根旧数据不变及所属 Process 退出由已执行的精确冻结 IT 断言、原日志和留存文件相互印证，不称作新的活库或 OS 检查。更早非法 maxBytes fixture 的 ETL_INVALID_SNAPSHOT、错误从 publish 元数据取 snapshot 的空指针，以及错误要求失败 worker exit0 的量具首证同样保留；修正仅使用既有合法预算/getVersion 读回及逐所属 run 的预期退出码，没有放宽生产合同。

授权下载、PRIMARY 新 capability 的读取桥接、正式图配置与独立拒绝产物 UI、新 dist 实图、完整新实体包独立安装及其他 EXP 项目继续开放。Windows POSIX/ACL、同制品 admission/pinned、COUNT/records NOT_RUN 等既有未验边界保持；本运行切片不关闭 EXP06B 或整体 ETL。

## D3 独立授权下载与正式配置（代码与自动门）

本节接续前述 runtime，新增 `GET /etl/runs/{runId}/reject-artifact` 与 `GET /etl/runs/{runId}/reject-artifact/{artifactId}/download`。先在同一只读访问上下文内核 actor、ADMIN/DBA、真实 owning run/version 和冻结 Plan，再读取独立 REJECT 观察；ADMIN 可读，DBA 仅可读自己创建的 run。越权在文件访问前拒绝。历史没有观察返回 null；CONFIRMED、NOT_PUBLISHED、UNKNOWN 分别保留，不依据主状态推断，也不因主 FAILED、ROLLED_BACK 或 UNKNOWN 隐藏已确认的拒绝产物。PRIMARY 的公开六字段 metadata 保持原形，仅为严格 selected capability 从所属快照派生原计划后读取主文件。

下载只接受已持久 CONFIRMED 的精确 artifactId，重新验证独立 sidecar、typed envelope、真实 hash/size/行数、四预算和原文件身份，返回同一已验证句柄。读操作不确认、修复、发布或写 SQL；文件丢失、篡改和 sidecar 缺失不会抹去历史确认，但下载以安全错误拒绝。REJECT 响应为 `application/x-ndjson;charset=UTF-8`，长度和安全 attachment 文件名来自已验证 descriptor。零行确认仍可下载真实零字节文件，不能与缺观察或 NOT_PUBLISHED 混同。

正式设计器可配置该专用三节点 FILE 图的 REJECT 策略；改变端点或插入其他节点后保留原策略并阻止非法图保存/验证/发布，不悄悄改回 DROP。运行详情有独立拒绝产物面板，明确展示缺观察、不支持版本及三种状态，主失败时仍允许已确认的独立下载。面板按 flow/run/version/generation/hash、当前身份、token 与 session revision 隔离；切换、离开和身份失效会中止在途读取/下载并撤销 object URL。下载在创建链接前核 Blob MIME、精确长度和 SHA256；错误只显示固定双语提示，不展示原始服务错误或文件内容。

后端最终证据分别为原 `download-backend-focused-r1` 中 Controller20、PRIMARY Access30 和 i18n7 的 57 条真正绿色子集、修复 fixture 后 `focused-r2` 的 REJECT Access16，以及 `affected-r2` 的 NativePublication7、RejectStore15、OwningResult15、Summary9、Diagnostics8 共54项；后两门均0失败/错误/跳过、Maven/容器/CLI退出0，368项冻结输入及限定清扫退出0。原 focused-r1 整门73项/5 errors/exit1与 affected-r1 整门54项/3 errors/exit1保持 FAILED，原因是测试循环复用固定 storage identity 触发既有根锁；仅隔离测试身份，锁、同hash另一flow反例和原四预算未放宽。不同冻结输入间只批准 Access/Owning 两个测试的精确变化，不重跑已通过的旧门。

前端最终冻结门 focused865、full1282均实际通过且0失败/错误/跳过，lint/i18n/build退出0；两测试门有交集，不相加。96项源输入和52文件dist逐字节绑定，dist identity 为 `78e96d459bc96d320460602049f9fc11b2a059117a4228ea1d1d6df326152de8`。这些自动门尚不证明正式HTTP、同一dist真实键盘/窄矮屏交互或新两JAR实体包实装；以上验收仍待接续，所有原EXP与平台未验范围继续保留，不能据本节宣布EXP06B或整体ETL完成。

## D3 新实体包独立实装与真实浏览器验收（EXP06B 收口，2026-12-09）

实装验收暴露并修复生产 `spring.jackson.default-property-inclusion=non_null` 下 `GET /etl/runs/{runId}/reject-artifact` 返回 `null` 时省略 `data` 键的集成差异：补 `EtlRunControllerTest` 非空 Jackson 用例先 RED（21 项 1 失败）再由 `ExplicitDataResult` 局部保留 `data:null` 转 GREEN（提交 `2a001f9da107eae3907cd7a5ce33f2c7c4622ab7`）。

`reject-packages-r2` 绑定 worker 174 项、backend 368 项、frontend 96 项源码输入与 52 文件 `dist`（`78e96d459bc96d320460602049f9fc11b2a059117a4228ea1d1d6df326152de8`）。`reject-install-r6` 在本机隔离 Linux Docker（PostgreSQL 16、MySQL 8、Java 8 backend `1aa79ab1...`、Java 21 worker `473694a3...`）与生产静态前端上退出 0：通过 4 个真实运行正例、11 项拓扑/跨角色/篡改/缺 sidecar 负例、26 次角色权限断言、独立 SQL 三观察与容器原件/宿主原件核对；无头 Chromium 核对 5 次原始 Blob 下载、12 组双语亮暗多视口与键盘焦点、编辑器非法改图保留并阻断、5 个显式标注的展示覆盖、陈旧响应/storage 失效边界和 URL 释放，30 张截图经逐张人工目检零视觉问题。历史 `reject-install-r1`～`r5` 量具与集成首红完整保留。其他源/汇拓扑的 REJECT 扩展及跨记录质量规则（EXP06C）按各自任务卡边界继续保留。
