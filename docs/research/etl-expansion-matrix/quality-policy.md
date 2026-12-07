# ASSERT 质量策略：EXP06B 分阶段合同

当前阶段 B1 实现 worker 内部不可变质量计划、每次运行独立的计量和输入完成检查。**尚未开放快照 capability、后端定义、正式 UI 或拒绝文件交付；EXP06B 未完成。** 生产入口仍使用旧 `TransformChain.compile`，该入口拒绝所有新增质量字段。后续激活必须使用新 capability，旧 worker 不得忽略新配置。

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

缺少 `quality` 保持旧严格 ASSERT：仅 TRUE 通过，FALSE 和 UNKNOWN 立即失败。显式 null、未知字段、未知 action、字符串/小数阈值均拒绝，不静默回填。`action` 必填，取 WARN、DROP、REJECT。两个阈值均可省略；`maxFailures` 为 0～Long.MAX_VALUE 的整数，`maxFailureRatioBps` 为 0～10000 的整数，10000 表示 100%。0 是有效的零容忍值。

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

后续 B2 必须完成显式 capability 和双端一致验证，再接拒绝产物独立提交/恢复及正式 UI。实际新包、FILE/HTTP/JDBC 正反例、主目标与拒绝产物独立读回、未知结果和真实浏览器验收仍待执行。EXP06C 跨记录规则继续依赖 EXP10。
