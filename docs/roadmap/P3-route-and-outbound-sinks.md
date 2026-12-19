# P3 规格：条件分支路由（ROUTE）与消息/HTTP 外发通道

> **强度**：大 | **状态**：进行中（分支 `feat/p3-route-and-mq-sinks`） | **能力版本**：`file-dag-v7`

---

## 1. 目标与成功画面

- **目标**：让 ETL 流程不再“一条线走到头”，支持基于行级条件的**多分支分流**（如按业务等级、状态、金额区间路由到不同下游），并支持将加工结果直接**外发到 Kafka、RabbitMQ、RocketMQ 或外部 HTTP Webhook**。
- **成功画面**：
  1. 用户在可视化画布拖入 `ROUTE` 节点，配置多个条件分支（`case_0..case_7`）和默认分支（`default`），可选择 `FIRST_MATCH`（命中首条即止）或 `ALL_MATCH`（命中多条并行投递）。
  2. 每个分支可连接到不同的 `JDBC_SINK` 或外发节点（`KAFKA_SINK` / `RABBITMQ_SINK` / `ROCKETMQ_SINK` / `HTTP_SINK`），单图最多支持 8 个 Sink。
  3. 作业运行后，监控页展示每个外发目标的投递行数、失败数与耗时证据。

## 2. 明确不做

- 本期不包含 MQ 作为 **Source** 消费（归入 P7 或后续实时集成）。
- 不引入重型外部客户端依赖导致离线 Maven 构建失败（Worker 侧优先使用协议直连 / `httpclient5` + 标准协议帧 / 可插拔传输接口，并为 Kafka/RabbitMQ/RocketMQ 保留标准 wire/HTTP 网关兼容能力）。
- 不改变 `file-dag-v1` ～ `file-dag-v6` 的任何既有校验与执行语义。

## 3. 关键路径与契约

### 3.1 节点与端口契约
- **`ROUTE` 节点**：
  - `config.matchMode`：`FIRST_MATCH`（默认）或 `ALL_MATCH`。
  - `config.cases`：1～8 条规则，每条含 `label` 与标准谓词 `predicate`（复用 `EtlChainContract.validatePredicate` 校验字段存在性与类型兼容）。
  - `config.defaultEnabled`：布尔值，启用后开放 `default` 输出端口。
  - 出边 `sourcePort` 仅允许 `case_0`..`case_{n-1}` 与 `default`。
- **4 类外发 Sink**：
  - `KAFKA_SINK`：`bootstrapServers`、`topic`、`keyField`、`format`（`JSON`/`NDJSON`）、`acks`、`headers`、`secretRef`。
  - `RABBITMQ_SINK`：`host`、`port`、`virtualHost`、`exchange`、`routingKey`、`deliveryMode`、`secretRef`。
  - `ROCKETMQ_SINK`：`namesrvAddr`、`topic`、`tag`、`keysField`、`producerGroup`、`secretRef`。
  - `HTTP_SINK`：`url`（仅允许 `http`/`https`）、`method`（`POST`/`PUT`/`PATCH`）、`headers`、`batchMode`（`JSON_ARRAY`/`NDJSON`/`SINGLE`）、`retryCount`、`secretRef`。
- **公共限流与防爆参数**：`batchSize`、`maxRows`、`timeoutSeconds`、`maxValueBytes`。
- **防重复目标**：每个外发 Sink 生成规范化 SHA-256 `targetKey`，禁止同图重复投递同一目标。

### 3.2 关键异常路径
- 路由规则引用上游不存在的字段 → 静态校验返回 `ETL_CHAIN_SCHEMA_INVALID`。
- 非法 `sourcePort` 或非法 `matchMode` 或非法 URL Scheme（如 `file://`）→ 返回明确错误码拒绝编译。
- 运行时外发超时/5xx/连接失败 → 按 `retryCount` 退避重试，仍失败则记录精确目标错误并标记该 Sink 失败。

## 4. 批次拆分与一卡一验收

### P3-B1：后端契约、规划、编译与存储（已完成编码，待修单测）
- **文件**：`EtlRouteOutboundContract.java`、`EtlDagContract.java`、`EtlDagPlanner.java`、`EtlJdbcCompiler.java`、`EtlWorkerProtocol.java`、`EtlRunSession.java`、`EtlFlowStore.java`、`EtlRouteOutboundContractTest.java`。
- **验收**：修正 `EtlRouteOutboundContractTest` 夹具后，后端 `mvn test` 全绿（退出码 0）。

### P3-B2：Worker 运行时执行器与外发适配
- **范围**：
  - 扩展 `NodeKind.java`、`FileDagSnapshotPlan.java` 支持 `file-dag-v7`、`ROUTE` 与 4 类外发 Sink。
  - 新增 `RouteEvaluator`（支持 `FIRST_MATCH`/`ALL_MATCH`/`default`）与 `OutboundSinkExecutor`（统一批处理、限流、重试、指标回传）。
  - 实现 `HttpOutboundTransport`（基于 `httpclient5`）以及 Kafka / RabbitMQ / RocketMQ 轻量客户端/协议发送器（带本地 Mock Server 集成测试）。
- **验收**：`mvn -f sql-manager-etl-worker/pom.xml clean test` 全绿，包含条件分流（含默认分支、多命中分支）与 4 类外发成功/失败/重试负对照测试。

### P3-B3：前端画布、表单、模板与浏览器验收
- **范围**：
  - `flowDefinition.js` 扩展 `ROUTE` 与 4 类外发节点 schema 与校验。
  - `VisualFlowCanvas.vue` 支持 `ROUTE` 多输出 Handle（动态渲染 `case_0..N` 与 `default` 端口）及外发节点专属配色/图标。
  - `DagNodeConfigForm.vue` 提供条件规则列表编辑器与 4 类外发表单（含 `secretRef` 选择器）。
  - `flowTemplates.js` 新增 2 个 P3 模板（“按条件分流写库 + HTTP 告警外发”、“订单加工投递 Kafka/MQ”）。
- **验收**：前端 `lint + test + build` 全绿；本地启动服务通过浏览器完成 `ROUTE` 分流 + 本地 Mock HTTP 接收端实跑验证与截图。
