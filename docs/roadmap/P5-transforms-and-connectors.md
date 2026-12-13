# P5 规格：高价值数据加工算子与多库/HTTP 连接器破局

> **强度**：大 | **状态**：待确认范围 | **协议演进**：`file-dag-v8` / `http-auth-v2`

---

## 1. 目标与成功画面

- **目标**：
  1. 补齐企业数据集成中最高频的**脱敏、表达式计算、半结构化解析**算子，让复杂清洗无需写外部脚本。
  2. 打破 ETL Worker 仅支持 `MYSQL8` / `POSTGRESQL16` 的方言硬编码，让已纳管的 **Oracle、SQL Server、ClickHouse、Doris、StarRocks、达梦（Dameng）、人大金仓（Kingbase）** 真正可用于 ETL 读写。
  3. 升级 HTTP Source 为企业级 API 接入能力（支持认证凭据、POST 请求体、Cursor/Offset 分页与 JSONPath 提取）。
- **成功画面**：
  - 用户可在画布中对手机号/身份证做 `MASK` 脱敏、用 `EXPRESSION` 计算派生列（如 `amount * rate` 或 `CASE WHEN`）、用 `JSON_EXTRACT` / `UNNEST` 拆解嵌套 JSON 数组；
  - 可将 Oracle/SQL Server/达梦/ClickHouse 等表直接作为 ETL `JDBC_SOURCE` 或 `JDBC_SINK`；
  - 可配置带 Bearer Token / API Key（引用 `secretRef`）的外部 REST API 作为分页 `HTTP_SOURCE`。

## 2. 明确不做

- 表达式算子**禁止**引入任意代码执行引擎（如 Groovy / Nashorn / SpEL 无沙箱执行），仅实现受控白名单 AST 表达式求值器（防 RCE）。
- 不在本期捆绑闭源商业驱动 jar 到仓库（继续沿用 `JdbcDriverController` 动态加载驱动机制）。
- 非关系型（Mongo/ES/Redis）ETL 接入归入 P7，本期聚焦关系型/分析型 JDBC 与 HTTP。

## 3. 核心设计契约

### 3.1 新增 4 个高频加工算子（`TransformChain`）
1. **`MASK`（脱敏与哈希）**：
   - 预设规则：`PHONE`（保留前 3 后 4）、`ID_CARD`（保留前 6 后 4）、`EMAIL`、`BANK_CARD`、`FIXED_REPLACE`、`SHA256`、`MD5`、`AES_GCM`（密钥取自 `secretRef`）。
2. **`EXPRESSION`（安全表达式计算）**：
   - 白名单函数：算术（`+ - * / %`）、字符串（`CONCAT`/`SUBSTR`/`TRIM`/`UPPER`/`LOWER`/`REPLACE`）、日期（`FORMAT_DATE`/`DATE_DIFF`）、空值（`COALESCE`）、条件（`IF(cond, a, b)`）。
   - 编译期做词法/语法校验与字段存在性检查，运行期无反射调用。
3. **`JSON_EXTRACT`（JSON 字段提取）**：
   - 从 `STRING` 列按 JSONPath（如 `$.user.name`、`$.items[0].price`）提取标量或子对象到目标列，支持解析失败策略（置空 / 进 Reject）。
4. **`UNNEST`（数组行展开）**：
   - 将 JSON 数组或分隔符字符串列按行炸裂（1 行变 N 行），可选 `preserveEmpty`（空数组是否保留原行）与 `ordinalColumn`（序号列）。

### 3.2 ETL JDBC 方言矩阵扩展
重构 `sql-manager-etl-worker/.../JdbcDialect.java` 为可扩展方言 SPI/枚举：
- **首批打通**：`MYSQL8`、`POSTGRESQL16`、`ORACLE`、`SQLSERVER`、`CLICKHOUSE`、`DORIS`、`STARROCKS`、`DAMENG`、`KINGBASE`。
- **核心方言差异抽象**：标识符引号（`` ` `` / `"` / `[]`）、分页/采样语法（`LIMIT` / `FETCH FIRST` / `TOP`）、`UPSERT / MERGE` 语法（`ON DUPLICATE KEY` / `ON CONFLICT` / `MERGE INTO`）、批量写入与类型映射。

### 3.3 HTTP Source 企业级升级（`http-auth-v2`）
- **认证**：`NONE`、`BEARER`、`BASIC`、`API_KEY_HEADER`、`API_KEY_QUERY`、`OAUTH2_CLIENT_CREDENTIALS`（密钥统一从 `secretRef` 解析，运行时不落盘不打日志）。
- **请求与分页**：支持 `GET` / `POST` + JSON Body；分页支持 `LINK_HEADER`、`PAGE_NUMBER`、`OFFSET_LIMIT`、`CURSOR_JSONPATH`；记录数组提取支持 `recordsPath`（如 `$.data.list`）。

## 4. 批次拆分与验收标准

- **P5-B1：4 类加工算子后端契约 + Worker 执行器**
  - 验收：后端契约测试 + Worker 算子单测全绿（含注入攻击/非法表达式/畸形 JSON 负对照测试）。
- **P5-B2：ETL JDBC 多方言扩展（Oracle/SQLServer/ClickHouse/Doris/StarRocks/达梦/金仓）**
  - 验收：方言 SQL 生成与 `UPSERT/MERGE` 单元测试 100% 覆盖 9 种方言；H2/MySQL/PG 兼容回归零失败。
- **P5-B3：HTTP Source 认证/POST/分页升级 + 前端画布与表单支持**
  - 验收：Mock HTTP Server 测试覆盖 5 种认证方式与 4 种分页模式；前端 `lint + test + build` 全绿并完成浏览器实跑截图。
