# 智汇数工坊（DataForge）演进规划与规格总览（P3 ～ P7）

> **强度**：大（跨 `sql-manager-backend` / `sql-manager-etl-worker` / `sql-manager-frontend` 三模块，含 Schema 迁移、协议演进与多批次交付）
> **基线提交**：`e7f5b24`（已完成 P0–P2：管理库 v9、草稿诊断、运行时指标、Vue Flow 可视化画布与模板库）
> **编制日期**：2026-12-13

---

## 一、演进目标与全景定位

将「智汇数工坊（DataForge）」从“单链条/基础多汇 ETL + 数据源管理”升级为一款**完整的数据库管理与企业级数据工坊工具**，补齐以下五大核心短板：

1. **流程表达与外发闭环（P3）**：打破单向汇聚限制，支持条件分支路由（`ROUTE`）与 Kafka/RabbitMQ/RocketMQ/HTTP 实时外发。
2. **数据库日常开发与治理（P4）**：补齐交互式 SQL 工作台（支持一键转 ETL 作业）、跨库表结构对比（Schema Diff + 同步 DDL）、在线数据字典与 ER 图。
3. **加工算子与多库接入破局（P5）**：补齐脱敏/表达式/JSON 解析展开算子，打破 ETL Worker 仅支持 MySQL/PG 的硬编码限制，升级 HTTP Source 企业级认证与分页。
4. **生产级运维、告警与编排（P6）**：告警多通道持久化与作业级规则、跨作业依赖 DAG 可视化、自动重试策略、实时运行日志流与监控趋势大盘。
5. **异构生态与大规模处理（P7）**：Excel/Parquet、对象存储（S3/OSS/MinIO）、非关系型（Mongo/ES/Redis）接入 ETL、全链路脏数据重放与有状态算子磁盘溢出。

---

## 二、分期路线与依赖关系

```mermaid
flowchart LR
    P02["P0-P2 基线 (已完成 e7f5b24)"] --> P3["P3 条件分支 + 外发通道\n(file-dag-v7)"]
    P02 --> P4["P4 交互式 SQL 工作台\n+ 库表治理"]
    P3 --> P5["P5 高价值算子\n+ ETL 多库方言 / HTTP 认证"]
    P4 --> P5
    P5 --> P6["P6 多通道告警中心\n+ 作业编排 DAG / 实时日志"]
    P6 --> P7["P7 异构生态与规模化\n(Parquet/OSS/NoSQL/溢出)"]
```

| 阶段 | 规格文档 | 核心能力 | 管理库 Schema | Worker 协议 / 能力 | 当前状态 |
|---|---|---|---|---|---|
| **P3** | [P3-route-and-outbound-sinks.md](./P3-route-and-outbound-sinks.md) | `ROUTE` 分支 + 4 类外发 Sink | 无变更（沿用 v9） | `file-dag-v7` | ✅ 已完成 |
| **P4** | [P4-sql-workbench-and-schema-governance.md](./P4-sql-workbench-and-schema-governance.md) | SQL 工作台 + 一键转 ETL + Schema Diff + 数据字典 / ER 图 | v10（查询历史/收藏表） | 无变更 | ✅ 已完成 |
| **P5** | [P5-transforms-and-connectors.md](./P5-transforms-and-connectors.md) | `MASK` / `EXPRESSION` / `JSON_EXTRACT` / `UNNEST` + 多库 JDBC 方言 + HTTP 认证 | 无变更（复用 Secret） | `file-dag-v8` / `http-auth-v2` | ✅ 已完成 |
| **P6** | [P6-alerting-orchestration-and-observability.md](./P6-alerting-orchestration-and-observability.md) | 告警通道与规则中心 + 作业 DAG 编排 + 自动重试 + SSE 实时日志 + 监控大盘 | v11（告警通道/规则/历史表） | Worker 事件/日志增强 | ✅ 已完成 |
| **P7** | [P7-ecosystem-and-scale.md](./P7-ecosystem-and-scale.md) | Excel/Parquet + S3/OSS/MinIO + Mongo/ES/Redis ETL + 全链路 Reject 重放 + 磁盘溢出 | 无破坏性变更（文件系统归档） | `file-dag-v9` / 新连接器 | ✅ 已完成 |

---

## 三、全局工程红线（所有阶段强制遵守）

1. **向后兼容**：既有 `file-dag-v1` ～ `file-dag-v6` 图定义、旧版管理库（v9）与现有 API 契约必须零破坏；新增能力按能力版本或独立路由演进。
2. **离线与依赖可控**：本地 `.m2` 无外网拉包条件时，新增协议/驱动优先采用轻量零外部重依赖方案或已打包依赖（如 `httpclient5`、`jackson`），禁止引入导致离线编译失败的未缓存传递依赖。
3. **安全与凭据隔离**：所有外部认证（MQ、HTTP、SMTP、对象存储、Webhook 签名密钥）必须通过 `SecretService` 引用 `secretRef`，禁止明文落库、禁止入日志或响应体。
4. **防回归三模块门禁**（每批合并前必须全部退出码 0）：
   - 后端（JDK 8）：`mvn -f sql-manager-backend/pom.xml test`
   - Worker（JDK 21）：`mvn -f sql-manager-etl-worker/pom.xml clean test`
   - 前端：`npm --prefix sql-manager-frontend run lint && npm --prefix sql-manager-frontend run test && npm --prefix sql-manager-frontend run build`
   - 用户可见改动必须起真实本轮服务并在浏览器完成交互/截图验收，高危改动（Schema 迁移、鉴权、SQL 执行护栏）必须通过独立只读对抗审查。

---

## 四、执行台账

| 阶段 | 分支 / Worktree | 进度 | 验收证据 |
|---|---|---|---|
| P3 | `feat/p3-route-and-mq-sinks` (`5b6708f`) | ✅ 已完成 | 后端 JDK8 4119 绿；Worker JDK21 3360 绿；前端 lint/i18n/1701 测/build 全绿 |
| P4 | `feat/p3-route-and-mq-sinks` (`21fa63f`) | ✅ 已完成 | SQL 工作台 + Schema Diff/数据字典/ER 图 + v10 迁移；三模块全量门禁全绿 |
| P5 | `feat/p3-route-and-mq-sinks` (`0588a9f`) | ✅ 已完成 | 4 类高价值算子 + 9 方言 JDBC + HTTP Auth v2；三模块全量门禁全绿 |
| P6 | `feat/p3-route-and-mq-sinks` (`112cff6`) | ✅ 已完成 | 告警中心 + v11 迁移 + 跨作业 DAG + SSE 实时日志 + Prometheus；后端 4135 绿，前端 1806 i18n 全绿 |
| P7 | `feat/p3-route-and-mq-sinks` (`a808fdb`) | ✅ 已完成 | Excel/远程存储/NoSQL 连接器 + 外部溢出 + Reject 重放 API/UI；后端 4138 绿，Worker 3369 绿，前端 1816 i18n/52 套件/build 全绿 |
| 收口加固 | `feat/p3-route-and-mq-sinks` (`79b32f3`) | ✅ 已完成 | 独立对抗审查缺陷全量修复（v10/v11 迁移幂等与兼容性、SQL 护栏防注释放行、管理员鉴权、`EtlJobStore` DAG 查询与侧边栏导航挂载）；后端 JDK8 4139 绿，Worker JDK21 3369 绿，前端 lint/i18n/52 套件/build 全绿 |
| 实机浏览器与联调验收 | `feat/p3-route-and-mq-sinks` (`1f963f1`) | ✅ 已完成 | 独占端口 `19180`（真 JDK8 Spring Boot + H2 v8→v11 迁移）+ `5201`（Vite 代理）：9 个实机 API 200 OK + 404 负对照通过；浏览器真登录验证 4 个侧边栏入口、4 个页面与 404 负对照全通过；实机发现并修复 `request.js` `responseType:'text'` 拦截器放行与 `ScheduleDagView.vue` `Promise.allSettled`，Prometheus 真实指标加载零报错；前端 lint/i18n/52 套件/build 全绿（`FIX_FE_EXIT=0,0,0,0`） |
| 持续调研与深度闭环加固（R2–R3） | `feat/p3-route-and-mq-sinks` (`66f75f6`) | ✅ 已完成 | 跨层断点全清 + 独立对抗审查 7 项实锤缺陷全量修复：P4 SQL 工作台转 ETL 草稿在 `FlowDesigner` 消费（支持引号 `schema.table`）；P5 4 算子在 `FileDagProgram`/`flowDefinition`/`DagNodeConfigForm` 统一 `rules`/`targetField` 契约并扩展 18 种 JDBC 方言（修复 `EtlJdbcCompiler.serverIdentity` 多方言路径）；P6 告警触发接入 `EtlRunService` 有界异步执行器、SSE 一次性票据认证+严格路径正则+`onerror` 防死循环、`runLogBuffers` 256 容量 LRU、写接口补齐角色鉴权；P7 `RunRejectArtifact` 挂载 `RejectReplayDrawer`（`immediate: true` 首开即加载）；前后端与 Worker 统一 SSRF 防护（云元数据/IPv6 ULA `fc00::/7`/CGNAT `100.64.0.0/10`/TCP Sink/ES NDJSON 严格转义）。三模块门禁全绿：后端 JDK8 4139 测（0 失败），Worker JDK21 3369 测（0 失败），前端 lint/i18n/52 套件 1709 测/build 全绿 |
| 终轮生产接线、对抗复检与实机验收（G1–G7） | `feat/p3-route-and-mq-sinks` (`48eb454`) | ✅ 已完成 | 补齐 3 项生产接线（`EtlScheduleService` 接入 `EtlRetryPolicy` 并剥离 `retryPolicy` 参数防契约冲突；`OutboundSinkExecutor` + `FileDagProgram` + `EtlDagContract` + `EtlRouteOutboundContract` 全链路打通 `ELASTICSEARCH_SINK` / `REDIS_SINK` / `OBJECT_STORAGE_SINK`；`ScheduleDagView` 新增「生态与连接器能力」本地化页签）；两轮独立对抗审查发现的 13 项 P0/P1/P2 缺陷全部清零（RBAC 统一 `ADMIN`/`DBA`、`HttpSourceV2Executor` 禁用 3xx 重定向、`OBJECT_STORAGE_SINK` 仅放行 HTTP/HTTPS + 16 MiB 单对象上限 + `{batch}` 模板、Redis 写前校验非空 `keyField` + 5s 连接超时 + `keyPrefix` 默认对齐、ES `_bulk` 校验 `errors:true` + 1 MiB 响应上限、`Authorization` 头解析、`vite.config.js` 环境变量优先级）。最终三模块全绿：后端 JDK8 4139 测（0 失败）、Worker JDK21 3369 测（0 失败）、前端 lint/i18n(1825)/test/build 全绿；实机 `1440x900` 浏览器 4/4 页面零溢出零报错，已认证 200 vs 404 负对照通过 |
| Round 4 深度全栈巡检、安全加固与 UX 收口 | `feat/p3-route-and-mq-sinks` (`29f1994`) | ✅ 已完成 | 双线调研 + 独立对抗审查（`8b034055`）+ 实机 `1440x900` 浏览器全量复核（`71b97c82`）闭环：前端 FlowDesigner 自由画布补齐 P7 三类 Sink（ES/Redis/对象存储）可视化节点与配置面板、`ScheduleList` 新增失败自动重试与渐进展开退避策略表单、`AlertCenter` 支持邮箱/钉钉/企业微信/飞书/Webhook 全通道结构化编辑并消除 `vue-i18n` 花括号编译报错、`ScheduleDagView` 补齐空态提示与默认 SSE 断开态标签；Worker 侧 `RemoteObjectStorageClient` 禁用 3xx 重定向并接入 `WorkerNetworkGuard` 校验 + 16 MiB 响应上限、`HttpSourceV2Executor` 校验 OAuth2 `tokenUrl` SSRF + 64 MiB 分页响应上限、`NonRelationalEtlSink` Redis RESP 流式读与超时保护、`ExternalSpillEngine` 磁盘配额守卫、`RejectReplayExecutor` 按 `jobId` 隔离防跨作业误重放并补齐契约/加固单测（Backend +4 / Worker +4）。最终三模块全绿：后端 JDK8 4143 测（0 失败）、Worker JDK21 3373 测（0 失败）、前端 lint/i18n(1842 键)/52 套件 1709 测/build 全绿；实机 `1440x900` 浏览器零报错零溢出，认证 API 200 vs 404 负对照通过 |
| R5–R9 P0 信任闭环（Query Source、受控回放回执、全量/抽样对账、双 JRE Docker 交付与 v12/v13 迁移） | `feat/p3-route-and-mq-sinks` (`0b55117` 及后续收口加固) | ✅ 已完成 | 完成管理库 v12/v13 迁移（含 `t_etl_replay_receipt` 持久化回执、`DataSourceCredentialReadService` 兼容上限对齐 `MAX_COMPATIBLE_SCHEMA_VERSION=13`、MySQL `utf8mb4 LONGTEXT` 元数据校验与 PG 脚本完整词法切分）；R9-B2 参数化 `QUERY` Source（后端 AST 拦截系统目录/未限定 `pg_*`/跨库语法 + Worker JDK21 `R9QueryWorkerIT` 实测 PG16）；R9-B3 统一拒绝行重放管道与受控恢复（`GET /rejects/receipts`、`POST .../resolve` 仅限 `ADMIN` 结案 `UNKNOWN`、先鉴权后查库 403/400/404 边界与前端 `RejectReplayDrawer` 独立世代守卫）；R9-B4 端到端数据对账（`MATCHED`/`MISMATCH` 篡改实测与 `SCHEMA_FINGERPRINT_MISMATCH` 跨引擎告警）；R9-B5 双 JRE `Dockerfile`（Temurin 8 + 21）与 `docker-compose.yml`（含 ETL 文件/产物持久化目录与基础镜像参数化）真机 `docker compose build + up` 三容器全 `healthy` 实测；独立只读对抗审查 P0/P1/P2 全量清零；真 Docker Compose 全栈实测 `FILE_SOURCE → ASSERT(REJECT) → FILE_SINK` 产出 2 条真实拒收行并在浏览器实机验收 `RejectReplayDrawer` 展示拒收行与 ADMIN 人工裁决（`UNKNOWN → FAILED_KNOWN`）；三模块全量打包门禁全绿（后端 JDK8 4239 测 / Worker JDK21 3410 测 / 前端 58 套件 1748 测） |
