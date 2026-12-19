# P4 规格：交互式 SQL 工作台与库表治理（Schema Diff / 数据字典 / ER 图）

> **强度**：大 | **状态**：待确认范围 | **Schema 迁移**：管理库 `v10`

---

## 1. 目标与成功画面

- **目标**：补齐「智汇数工坊」在**日常数据库开发与库表结构治理**上的最大体验空白，让用户在同一个平台内完成“查库 → 验证 SQL → 对比结构 → 导出字典 → 一键转 ETL 同步”的完整工作流。
- **成功画面**：
  1. **SQL 工作台**：左侧数据源/库/表/列树，右侧多 Tab SQL 编辑器（语法高亮、表/列补全、格式化、执行计划 `EXPLAIN`），底部展示分页结果集并支持一键导出 CSV/JSON；提供**「转为 ETL 作业」**按钮，直接把当前 `SELECT` 预填为 `JDBC_SOURCE` 草稿。
  2. **库表结构对比（Schema Diff）**：选择源库与目标库（可跨环境/跨方言），一键展示新增表、缺失表、列类型/长度/可空性/默认值/索引差异，并自动生成可审核的增量同步 DDL 脚本。
  3. **在线数据字典与 ER 图**：按库/Schema 生成可搜索的数据字典，支持一键导出 Markdown / Excel（或 CSV）；基于外键与命名关联渲染可视化 ER 关系图（复用已安装的 `@vue-flow/core`）。

## 2. 明确不做

- 不提供无限制的全表无条件 `DROP`/`TRUNCATE` 一键执行；DDL/DML 变更默认受安全护栏保护。
- 本期不做跨库联邦 SQL 引擎（SQL 执行下推至目标数据源原生执行）。
- 不替代专业 DBA 性能剖析工具（仅提供标准 `EXPLAIN` 文本/表格结果）。

## 3. 数据、安全与行为约束

- **SQL 执行安全护栏**：
  - 默认启用**只读/受限模式**：非只读语句（`INSERT`/`UPDATE`/`DELETE`/`DROP`/`ALTER`/`TRUNCATE`）在后端语法预检层默认拦截；仅当数据源允许写入且用户在界面二次确认并带显式 `allowWrite=true` 令牌时放行，且**严禁无 `WHERE` 的 `DELETE`/`UPDATE`**。
  - **强制行上限与超时**：所有查询默认注入/截断 `maxRows`（默认 500，上限 5000）与 `queryTimeoutSeconds`（默认 30s，上限 120s），防止大表拖拽打垮后端内存。
  - **完整审计**：每次 SQL 执行（数据源、SQL 摘要、影响行数、耗时、执行人、结果状态）自动写入 `AuditLogService`。
- **管理库 `v10` 迁移**（支持 H2 / MySQL 5.7+ / PostgreSQL 12+）：
  - `sql_query_history`：保存用户近期执行记录（保留最近 200 条/人或按天清理）。
  - `sql_saved_snippets`：保存个人/项目收藏的常用 SQL 片段。
- **Schema Diff 复用既有引擎**：复用后端 `engine/metadata/` 读取表/列/主键/索引元数据，结合 `engine/ddl/` + `TypeMappingService` 生成目标方言增量 DDL。

## 4. 接口与交互契约

| 路由 | 方法 | 用途 | 关键约束 |
|---|---|---|---|
| `/api/workbench/execute` | POST | 执行 SQL 查询/EXPLAIN | 校验数据源权限、只读护栏、`maxRows`、超时；返回列元数据、行数据、耗时、是否截断 |
| `/api/workbench/export` | POST | 流式导出查询结果（CSV/JSON） | 独立导出上限（如 50,000 行），带审计记录 |
| `/api/workbench/history` | GET | 查询个人/项目执行历史 | 支持按数据源、关键字分页 |
| `/api/workbench/snippets` | GET/POST/DELETE | 收藏 SQL 片段管理 | 归属项目或个人 |
| `/api/schema/diff` | POST | 源/目标库表结构对比 | 返回结构化差异列表 + 目标方言同步 DDL 预览 |
| `/api/schema/dictionary` | GET | 获取库表数据字典及导出 | 支持 JSON / Markdown 下载 |
| `/api/schema/er-graph` | GET | 获取库表关系图数据（节点+外键边） | 供前端 Vue Flow ER 图渲染 |

## 5. 批次拆分与验收标准

- **P4-B1：管理库 v10 迁移 + SQL 执行引擎与安全护栏（后端）**
  - 验收：v10 迁移在 H2/MySQL/PG 脚本校验通过；单测覆盖只读拦截、无 `WHERE` 写语句拒绝、`maxRows` 截断、超时取消与审计落库。
- **P4-B2：Schema Diff + 数据字典 + ER 图 API（后端）**
  - 验收：单测构造两套 H2/模拟元数据，验证新增列/修改类型/缺失索引差异识别与目标 DDL 生成准确无误。
- **P4-B3：SQL 工作台与库表治理前端页面 + 一键转 ETL 联动**
  - 验收：前端 `lint + test + build` 全绿；浏览器实测完成“连接库 → 执行 `SELECT` → 导出结果 → 点击一键转 ETL 进入画布预填 → 打开 Schema Diff 与 ER 图”全流程并留存截图。
