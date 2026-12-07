# SQL Manager Wiki

本目录保存可审查、可随代码提交的 Wiki 源文件。发布到 GitHub Wiki 时，应将这些 Markdown 文件同步到对应的 Wiki 仓库；本目录不会自动推送任何远端内容。

## 项目定位

SQL Manager 是一个部署在受控网络中的数据库迁移管理应用。它集中管理数据源、迁移项目、迁移任务、DDL 预览、断点、校验和审计记录。

它不替代数据库备份、灾备、审批、网络隔离、变更管理或业务数据验收。任何真实迁移都应先在隔离环境验证同版本、同权限模型和同数据特征，并保留回滚路径。

## 当前发布边界

- 后端为 Java 8、Spring Boot 2.7.18 和 Maven；前端为 Node.js 20、Vue 3 与 Vite。
- ETL 使用独立 Java 21 worker，支持 JDBC/FILE/HTTP 到 JDBC 或 CSV/JSON_ARRAY/NDJSON 的版本化线性链及受限 FILE UNION_ALL DAG。线性算子包括 MAP / FILTER / TYPE_CAST / NULL_POLICY / STRING / NUMBER / TEXT / DATE / ASSERT。作业列表和设计器提供搜索、复制、定义包导入导出、精确版本差异与 CAS 恢复。FILE worker 与可信产物根要求 Linux/POSIX。格式、capability 与已完成的真实验收见 [ETL 完整性对照](ETL完整性对照.md)，商业/开源功能、来源及待实施批次见 [扩展矩阵](../research/etl-expansion-matrix/research.md)，配置见 [ETL 部署](安装与运行.md#etl-一期部署)。
- 管理库在 API 与业务恢复前启用会话锁及持久 owner 门禁；首次初始化、每次停机对账与重启前精确 token 清理见[离线 owner 初始化与重启](安装与运行.md#离线-owner-初始化与重启)。
- 应用管理数据库支持受控的 PostgreSQL、MySQL 8.3 和 H2 本地冒烟。`APP_MANAGEMENT_DATABASE_PLATFORM`、JDBC URL 与运行时 SQL 脚本必须一致。
- MySQL、Oracle、HighGo 有专用源库元数据采集器；PostgreSQL、SQL Server 使用标准 JDBC 元数据采集；达梦为不随构建分发驱动的可选适配。
- MySQL、PostgreSQL、HighGo、SQL Server、达梦有目标 DDL 生成器；达梦驱动由部署环境另行提供。未知跨方言默认表达式不会原样写入目标 DDL。
- 创建向导支持源 Schema 多选、逐源 Schema 映射目标 Schema、v1 JSON 模板和实时预检。提交以预检哈希和持久化幂等键绑定配置，映射后的目标表冲突会明确拒绝。
- 任务 API 支持行数、单列主键集合和前 N 行字段抽样，并保存范围快照、异步状态与历史。`result=0` 为未完成，`1/2` 保留一致/差异含义，`3` 为失败/取消/中断且未判定。受限修复基于服务端重新读取的 typed manifest，提供预览、一次性提交和全量复验，范围见迁移与恢复页。
- 固定界面文案支持简体中文与 English；数据库对象名、审计内容和原始驱动诊断保留原文。
- 工作台提供星云夜幕、极地光谱和曜石熔光三套外观，并支持浅色与深色模式；外观偏好只保存在当前浏览器。
- JDBC 驱动、下拉选项和类型规则不能独自证明完整的源到目标组合已在真实数据库验收。

不要在 Wiki 中填写真实主机、端口、账号、密码、令牌、内部表名、客户数据或生产压测结果。

## 阅读顺序

1. [安装与运行](安装与运行)：准备运行环境、管理数据库和首次管理员。
2. [配置与密钥](配置与密钥)：配置变量、密钥和账号初始化约束。
3. [兼容性矩阵](兼容性矩阵)：确认计划迁移的技术边界和验收要求。
4. [迁移与恢复](迁移与恢复)：按可回滚流程创建、执行、校验和恢复任务。
5. [反向代理、API 与 WebSocket](反向代理-API-WebSocket)：部署路径、TLS、API 与实时通道。
6. [开发、测试与发布](开发测试与发布)：本地质量门、提交拆分和公开发布前检查。

安全问题不要在 Wiki 或公开 Issue 中披露，按仓库根目录 `SECURITY.md` 的私密流程报告。

内部稳定使用的实施顺序、完成条件与验证边界见仓库根目录 `VIBECODING.md`。
