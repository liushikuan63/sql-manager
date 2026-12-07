# ASSERT 质量策略：EXP06B 分阶段合同

B1 已实现 worker 内部不可变质量计划、每次运行独立的计量和输入完成检查。B2 在后端与 worker 以显式新 capability 开放 WARN/DROP，B3 增加正式设计器配置；**新质量实体包与拒绝文件交付尚未验收，EXP06B 未完成。** 旧 capability 继续使用 `TransformChain.compile` 并拒绝质量字段，新 capability 才选择 `compileQuality`，旧 worker 不得忽略新配置。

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

## 行结果、诊断与拒绝目的地

- WARN：违规行继续下游，节点只计 output；额外安全事件不增加 rejected，也不保存行值或原异常。
- DROP：违规行不交下游，节点只计 dropped，记录安全事件。
- REJECT：违规行交给显式拒绝目的地，接受成功后才计 rejected。没有目的地或写入失败时运行失败，保留 input 大于已确认结果，不能当 DROP 或虚构拒绝成功。

本阶段 REJECT 目的地仅为内部受测回调，**不等于拒绝产物已经可下载、发布或持久化**。回调接收原 typed row；计划和计数状态不保存行值。后续产物阶段必须冻结数据授权、格式、预算、关闭/发布、独立状态、下载身份及清理规则，避免把私密行值塞入安全诊断。

现阶段安全事件沿已有 TRANSFORM_VALUE_INVALID 枚举和 numeric rule/field 索引，最多 8 条并带截断事实。旧七字段摘要、独立诊断 schema5、RESULT/ACK/nonce/seq/generation/hash/fencing 不变。节点 output/rejected 只表示对应回调成功，不能证明主目标或拒绝产物已经提交。

## B1 实际验证与后续门

有效首红保留旧配置拒绝新语义，以及真实 JDBC 终态将阈值误归为读取失败的反例。最终受影响 worker 门 762 总/758 实际执行、0 失败/错误、4 个宿主文件身份条件跳过。包含最终比例、零阈值、空输入、跨运行隔离、整数极值、拒绝回调失败、事件上限、旧入口拒绝和真实 H2 批写后回滚/提交确认顺序。H2 fixture 只对方言元数据做广告适配，不称真实 PostgreSQL 验收。

B2 合同门：backend 361 项、worker START 722 项、worker 实际图执行及受影响门 457 项、backend 启动/存储及编译门 371 项，均实际执行且 0 失败/错误/跳过。各门分别记录，存在覆盖交集，不相加冒充独立用例数。新测试验证 12 种端点及 HTTP 组合的 plain/sealed START、过期 seal、完整 EOF 后零阈值、定义/plan 不一致及旧版拒绝；后端 FILE 启动仍绑定原文件引导与唯一 sink 凭据。首轮新增服务 fixture 未同步输出 schema/mappings 的 2 失败已保留，修成合法快照并显式预校验后通过，不记作产品首红。所有门冻结输入不变、限定构建根 sweeper 退出 0。

B3 正式 UI 已完成本阶段验证：完整前端 1060 项实际通过、0 失败/跳过，lint/i18n/build 退出 0；最后的滚动取整修复另验质量聚焦 20 项、0 失败（570 项按筛选跳过）、lint/build 退出 0。正式新 dist 的 14 项浏览器检查通过，包含 Long.MAX_VALUE/0 的实际草稿保存读回、中间态和非法输入阻断、双语窄屏/矮屏、键盘和未知策略只读，最终 7 张截图逐张目检。原始英文裁切、响应式侧栏时序、非焦点误滚几何及半像素裁切失败证据均保留。此阶段浏览器使用已有 metrics 后端保存草稿，未执行新质量运行，不能替代后续新包实装。

下一步完成新包 WARN/DROP 实装，以及拒绝产物独立提交/恢复。实际新包 FILE/HTTP/JDBC 正反例、主目标与拒绝产物独立读回、未知结果仍待执行。EXP06C 跨记录规则继续依赖 EXP10。
