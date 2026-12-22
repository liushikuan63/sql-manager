# 智汇数工坊（DataForge）

智汇数工坊（DataForge，原 SQL Manager）是一个部署在受控网络中的多源数据集成、可视化 ETL 编排与跨库迁移管理平台。它提供异构数据源管理、迁移项目与任务、可视化 ETL 流程编排与版本发布、DDL 预览、断点续传、进度查询、数据校验与审计记录管理（技术模块与默认上下文路径仍保留 `sql-manager` 以保持部署兼容）。

项目由 Vue 3/Vite 前端、Spring Boot 后端和独立的应用管理数据库组成。它不是云托管服务；任何真实迁移都必须先完成权限、网络、备份、版本和数据特征验证。

- **部署**：[裸机安装与运行](docs/wiki/安装与运行.md) · [Compose 空卷安装、封存和重启](docs/wiki/Compose-部署与恢复.md) · [已有管理库升级](docs/wiki/迁移与恢复.md#管理数据库升级)
- **使用**：[数据源选择与状态核对](docs/wiki/运行与数据核对.md#选择数据源与核对状态) · [跨库合并订单、分流写入两张表](docs/wiki/多源工作流.md) · [SQL 快照与重查导出](docs/wiki/运行与数据核对.md#工作台导出) · [个人历史与审计](docs/wiki/运行与数据核对.md#个人历史与审计) · [拒绝行查看与写回](docs/wiki/运行与数据核对.md#拒绝行与写回)
- **运维**：[移除调度依赖](docs/wiki/运行与数据核对.md#移除调度依赖) · [运行监控](docs/wiki/运行与数据核对.md#运行监控) · [对账报告](docs/wiki/运行与数据核对.md#对账报告) · [告警回执](docs/wiki/运行与数据核对.md#告警与回执)

## 当前边界

| 项目 | 当前实现 | 验证边界 |
| --- | --- | --- |
| 后端运行时 | Java 8、Spring Boot 2.7.18、Maven | 以 `mvn verify` 为本地代码门禁。 |
| ETL 多源工作流 | 创建作业即可在画布上为每个源和目标分别选择连接、库表，使用 MAP 选列、改名和重排。支持普通分支、ROUTE 条件分流、JOIN 按键关联、LOOKUP 查找补列和 UNION_ALL 追加。 | [PostgreSQL 与 MySQL 实例](docs/wiki/多源工作流.md#示例跨库找出缺少客户资料的订单)演示分支后分别映射写入。每个 JDBC 目标独立提交，不保证跨库原子性；部分提交或结果未知时[先核对再处理](docs/wiki/运行与数据核对.md#运行监控)。 |
| ETL 一期 | 独立 Java 21 worker，支持 JDBC/FILE/HTTP 三类源到 JDBC 或 CSV/JSON_ARRAY/NDJSON 的版本化线性链，包含 MAP / FILTER / TYPE_CAST / NULL_POLICY / STRING / NUMBER / TEXT / DATE / ASSERT，以及受限 FILE UNION_ALL DAG。界面提供精确数值、复合谓词、自定义图身份、搜索、复制、定义包导入导出、精确版本差异与恢复草稿。可用组合、算子和写入模式取决于已发布快照。 | 一期 JDBC 目标为单表 INSERT。FILE/HTTP 输入及文件输出支持 CSV/JSON_ARRAY/NDJSON，NDJSON 空结果为零字节。FILE worker 和操作员配置的可信根要求 Linux/POSIX。文件主输出的拒绝行只读；向 JDBC 写回须另行发布[单表 `INSERT` 质检流程](docs/wiki/兼容性矩阵.md#拒绝行支持范围)。早期 MySQL 8、PostgreSQL 16 等组合的验收范围见 [ETL 完整性对照](docs/wiki/ETL完整性对照.md)，规划见[扩展矩阵](docs/research/etl-expansion-matrix/research.md)，部署见 [ETL 一期部署](docs/wiki/安装与运行.md#etl-一期部署)。 |
| 前端构建 | Node.js 24 LTS（24.12+）、Vue 3、Vite | 使用锁文件和 `npm ci`。生产前端提供静态文件，不依赖 Node 常驻进程。 |
| 应用管理数据库 | PostgreSQL、MySQL 8、H2 本地冒烟 | 按 `APP_MANAGEMENT_DATABASE_PLATFORM` 选取平台脚本。完整安装目标为 `schema_version=13`、`minimum_runtime_version=7`；v7 是基线，不是升级终点。旧版隔离测试范围见[兼容性矩阵](docs/wiki/兼容性矩阵.md)。 |
| 源库元数据 | MySQL、Oracle、HighGo 专用采集；PostgreSQL、SQL Server 标准 JDBC 采集 | 数据库特有分区、表达式索引、方言注释等仍需按实际版本验证。 |
| 目标 DDL | MySQL、PostgreSQL、HighGo、SQL Server、达梦；生成字段、主键、受支持的唯一/非唯一二级索引，并在强关联任务组完成后按目标方言延迟补建外键 | `CHECK` 与触发器仍不重建；外键补建失败会写 `deferredConstraintFailed` 告警码而不改变任务完成态。默认值只转换受控的安全表达式，未知跨方言表达式不会原样注入 DDL。达梦需确认 `CREATE TABLE IF NOT EXISTS` 的版本前提（DM 8.1.2.70+）以及实例 `LENGTH_IN_CHAR` 与页大小。 |
| 类型与容量规划 | 六类数据库之间共有 30 个异构方向规则组（不计同库方向）；其中五类已实现目标 DDL 的数据库覆盖 25 个异构可执行方向。类型声明按目标方言校验，SQL Server Unicode 内置规则按 UTF-16 最坏情况扩容；MySQL/SQL Server 在建表前校验索引键预算，MySQL 超行宽的非索引字符列可回退大文本 | Oracle 目标规则不等于具备目标 DDL 或可执行迁移能力；上述计数也不代表真实库验收。自定义映射不会被静默扩容；进入主键、唯一约束或索引的列不能通过大文本回退绕过目标库限制。 |
| 项目级依赖调度 | 根据源库物理外键建立项目内依赖组并原子排队；无环依赖按拓扑顺序执行，子表等待所选父表完成；组结束后统一补建外键 | 数据型子任务要求父任务覆盖完整源数据；未选且未完成的父表、项目外父表仍失败关闭。循环依赖与自引用仅在环内成员全部重建目标结构时可延迟补建执行，环内出现仅数据任务时仍失败关闭。不推断逻辑关系。 |
| 数据源配置一致性 | 数据源被迁移项目引用后，连接身份字段冻结，只允许修改显示名称 | 库类型、主机、端口、库名、用户名、字符集或密码需要变化时，复制数据源并创建新项目，避免依赖规划与实际执行连接到不同数据库。 |
| 达梦 | 可选 JDBC 元数据适配；可作为可执行目标库（列、主键、受支持二级索引、`IDENTITY(1,1)` 身份列、`COMMENT ON`、达梦方言默认值） | 仅当运行环境另行提供 `dm.jdbc.driver.DmDriver`；当前不随构建分发驱动，也不作端到端承诺。目标端要求 DM 8.1.2.70+（`CREATE TABLE IF NOT EXISTS`）并确认实例 `LENGTH_IN_CHAR` 与页大小；写入身份列时使用单连接 `SET IDENTITY_INSERT`。 |
| 数据写入与恢复 | 通用 JDBC 写入；批次提交前持久化提交意图；仅观察到源端明确耗尽后才允许完成 | Oracle/达梦无主键数据迁移使用 `ROWID`；其他源库无主键时只允许结构迁移。`commit()` 异常不自动重试；重启发现未确认提交会标记 `commitOutcomeUnknown`。旧毫秒时间断点等不可证明安全的位点会标记 `checkpointReconciliationRequired`；两类状态均拒绝启动/继续/重试并要求人工核对。Oracle、达梦、SQL Server 等真实驱动、权限、LOB、性能与恢复场景必须在隔离环境验收。 |
| 数据校验与修复 | 任务 API 已接入行数、单列主键集合和前 N 行字段抽样，以及可追踪异步作业；保留 `result=1/2` 的一致/不一致含义，未完成记为 `result=0`，失败/取消/中断记为 `result=3`（数据一致性未判定），未知计数为 `null` | 行数一致不证明内容一致；主键集合不检查非键字段，前 N 行抽样可能遗漏样本外差异，均不能作为全表字段一致的证明。受限修复使用服务端 typed manifest，提供逐项预览、一次性目标事务及提交后全量复验。当前仅支持 MySQL/PostgreSQL、单列整数主键、兼容标量列，两端各不超过 500 行且差异不超过 100 项，源静止和目标专用须明确确认。 |
| 部署拓扑 | 当前仅支持一个后端实例独占同一应用管理库；`/health` 为存活探针，`/health/ready` 反映管理库可应答性及 owner 锁保护并返回 200/503 | 启动前通过管理库会话锁及持久 owner 拒绝第二实例，锁丢失立即停止接单。即使正常停机也要独立核对提交，按精确 token 离线清理 `UNCLEAN`。常驻关闭建表、引导及各版本迁移；不要让旧程序直连升级后的库。 |

完整约束见 [兼容性矩阵](docs/wiki/兼容性矩阵.md)。UI 选项、JDBC 依赖或单条类型规则都不能单独证明某个源到目标组合已经验收。

创建向导支持源 Schema 多选，并为每个源 Schema 显式选择目标 Schema。DDL 预览、实时预检和项目提交使用同一规范化映射，最终仍落入同一目标表的配置会在提交前拒绝。向导支持不含凭据的 v1 JSON 模板，导入后重新读取元数据和预检。提交携带预检哈希及持久化幂等键，网络重试可查回已创建项目。切换源库或源 Schema 会清空旧选择与时间窗口，旧异步响应不会覆盖新的选择。

## 架构

```text
浏览器
  |
  +-- /sql-manager/ ----------> Vite 构建后的静态前端
  |
  +-- /sql-manager/api/ ------> Spring Boot API :9080
                                      |
                                      +-- PostgreSQL / MySQL 应用管理数据库
                                      +-- 受控的源库 / 目标库 JDBC 连接
```

默认公开路径约定：

- 前端：`/sql-manager/`
- REST API：`/sql-manager/api/`
- 健康检查：`/sql-manager/api/health`
- WebSocket：`/sql-manager/api/ws`

前端将 `/sql-manager` 作为构建基址、路由基址和 API 基址。修改 `APP_CONTEXT_PATH` 或 `API_SERVLET_PATH` 时，必须同步调整并重新构建前端。

## 快速开始

### 先选部署方式

- **Compose**：仓库根镜像已配好双 JRE 和两个 jar，后端用 JRE 8，独立 worker 用 JRE 21。仅全新空卷使用独立的 `docker-compose.init.yml`，安装后封存迁移账号、撤下安装项目。切换到低权限 `etl_rt` 常驻前及以后每次重启，都要先停写、核账、按需离线清理 owner。`docker-compose.yml` 不是安装器。请直接执行[Compose 指南](docs/wiki/Compose-部署与恢复.md)的分阶段流程，不要套用下方裸机开关。
- **裸机**：按下方步骤分别准备后端、前端与 worker。若已有管理库，先读[升级与回退](docs/wiki/迁移与恢复.md#管理数据库升级)，跳过空库引导。

### 裸机前置条件

- JDK 8（后端）；启用 ETL 时另需 JDK 21（独立 worker），不要替换后端运行时
- Maven 3.8 或更高版本
- Node.js 24 LTS（24.12+）与随附 npm
- 一个只用于应用管理数据的 PostgreSQL 或 MySQL 实例

不要将真实连接串、密码、JWT 密钥或数据源加密密钥写进 `application.yml`、`.env` 或 Git 历史。使用环境变量、受控外部配置或密钥管理系统。

### 1. 配置后端环境变量

所有部署都需要：

| 变量 | 要求 |
| --- | --- |
| `APP_DB_URL` | 与管理库平台匹配的 JDBC URL。 |
| `APP_DB_USERNAME` / `APP_DB_PASSWORD` | 管理数据库的最小权限账号。 |
| `APP_MANAGEMENT_DATABASE_PLATFORM` | `POSTGRESQL`、`MYSQL` 或 `H2`；必须与 JDBC URL 前缀匹配。 |
| `JWT_SECRET` | 至少 32 个 UTF-8 字节的随机密钥。 |
| `DATA_SOURCE_ENCRYPTION_KEY` | Base64 编码的随机 32 字节 AES 密钥。 |
| `APP_ALLOWED_ORIGINS` | 精确、逗号分隔的浏览器 Origin，例如 `http://localhost:3010`；不能使用 `*`。 |

PostgreSQL 示例：

```text
APP_MANAGEMENT_DATABASE_PLATFORM=POSTGRESQL
APP_DB_URL=jdbc:postgresql://<host>:5432/<database>
```

MySQL 8 示例：

```text
APP_MANAGEMENT_DATABASE_PLATFORM=MYSQL
APP_DB_URL=jdbc:mysql://<host>:3306/<database>?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
```

应用会在启动前检查平台和 URL 是否匹配，避免把一种方言的 schema 误用于另一种数据库。它不会创建或切换 MySQL 数据库；请由数据库管理员先创建空的专用管理库和最小权限账号。

在 Windows 的新建本机 MySQL 实例中，仓库保留 [`scripts/provision-local-mysql.ps1`](scripts/provision-local-mysql.ps1) 的受控预配入口，但当前脚本未接入持久 owner 的离线初始化，不能作为本版本的一键启动保证。请优先按[安装与运行](docs/wiki/安装与运行.md)的显式环境注入、离线维护和启动顺序操作；不要重复预配或放宽门禁。

对空白管理数据库首次初始化时，才额外设置：

```text
SQL_INIT_MODE=always
APP_BOOTSTRAP_ENABLED=true
INITIAL_ADMIN_USERNAME=<管理员账号>
INITIAL_ADMIN_PASSWORD=<至少 12 位的随机强密码>
```

用户名和展示名最多 64 个字符；密码必须至少 12 位且不超过 BCrypt 的 72 个 UTF-8 字节。初始化只创建不存在的管理员，不重置已有账号的密码或角色。空库安装时保留 v8–v13 增量开关开启。核实账本 `13/7` 和管理员后撤去一次性凭据，切换到低权限账号并应用[常驻配置](docs/wiki/配置与密钥.md#管理数据库与初始化)：`SQL_INIT_MODE=never`、`APP_BOOTSTRAP_ENABLED=false`、基线和六项增量迁移开关全部关闭。只改 `SQL_INIT_MODE` 不能关闭增量迁移。

### 2. 启动后端

启动前须完成[离线 owner 初始化与重启流程](docs/wiki/安装与运行.md#离线-owner-初始化与重启)。首次建表开关不能替代 owner 初始化；即使正常停机，重启前也必须独立核对提交结果并按精确 owner token 清理 `UNCLEAN`，不可自动跳过守卫。

```powershell
mvn -f sql-manager-backend/pom.xml spring-boot:run
```

后端默认只监听本机回环地址。用 `http://localhost:9080/sql-manager/api/health` 检查存活，另查 `/sql-manager/api/health/ready` 确认就绪。跨主机或容器部署必须显式设置 `SERVER_ADDRESS`，并通过网络策略拒绝绕过反向代理的直连访问。详见[反向代理、API 与 WebSocket](docs/wiki/反向代理-API-WebSocket.md)。

### 3. 启动前端

```powershell
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run dev
```

开发服务器默认地址为 `http://localhost:3010/sql-manager/`，会将 `/sql-manager/api` 和 WebSocket 请求代理到本地后端。

界面提供简体中文与 English 两种语言。选择保存在浏览器 `localStorage` 的 `sql-manager.locale`，请求会携带相应的 `Accept-Language`。固定界面文案、Element Plus、路由标题和已知任务失败码会随语言切换；数据库对象名保留原文。SQL 工作台的执行和重查错误使用安全提示与关联号，不回显原始驱动诊断。

工作台外观提供“星云夜幕”“极地光谱”“曜石熔光”三套风格，并支持浅色与深色模式。风格偏好存储在当前浏览器的 `sql-manager.visual-style`，明暗模式存储在 `theme`，不会改变账号或服务端数据。

### 4. 构建发布产物

```powershell
mvn -B -ntp -f sql-manager-backend/pom.xml verify
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run check:i18n
npm --prefix sql-manager-frontend run build
```

启用 ETL 时，还须在使用 JDK 21 的独立终端构建 worker（以上后端构建仍使用 JDK 8）：

```powershell
mvn -B -ntp -f sql-manager-etl-worker/pom.xml clean verify
```

部署 `sql-manager-etl-worker/target/sql-manager-etl-worker-1.0.0-SNAPSHOT.jar`，并按[ETL 一期部署](docs/wiki/安装与运行.md#etl-一期部署)配置 `APP_ETL_JAVA_EXECUTABLE`、`APP_ETL_WORKER_JAR` 的绝对路径。后端 jar 与前端 dist 本身不包含 worker 或 JDK 21。

前端构建产物位于 `sql-manager-frontend/dist/`。部署前请阅读[反向代理、API 与 WebSocket](docs/wiki/反向代理-API-WebSocket.md)，尤其是 `/sql-manager/` 路径、TLS 和 WebSocket Upgrade 配置。

## H2 本地冒烟

H2 只用于临时本地冒烟，不是生产管理库，也不能证明 PostgreSQL、MySQL、Oracle、HighGo、SQL Server 或达梦迁移正确。使用 H2 时选择显式平台和对应脚本：

```text
APP_MANAGEMENT_DATABASE_PLATFORM=H2
APP_MANAGEMENT_GUARD_MODE=SINGLE_PROCESS_SMOKE
APP_DB_URL=jdbc:h2:file:<专用冒烟文件库绝对路径>
SQL_INIT_MODE=always
```

H2 冒烟也须按离线流程初始化 owner；CLI 与应用必须连接同一文件库并使用同一账号。独立 JVM 的 `mem:` 数据库不能承接离线初始化结果，不能作为本版本的完整启动示例。`SINGLE_PROCESS_SMOKE` 没有跨进程保护，只限单进程开发冒烟。

`schema-h2.sql` 使用 H2 2.x 原生 identity 语法，不依赖 PostgreSQL 兼容模式；如开发环境需要
`MODE=MySQL`，同一脚本也可初始化。

详细环境要求和边界见[安装与运行](docs/wiki/安装与运行.md)。

## 文档与 Wiki

本地 Wiki 源文件位于 [`docs/wiki/`](docs/wiki/Home.md)，与 GitHub Wiki 页面一一对应：

- [安装与运行](docs/wiki/安装与运行.md)
- [Compose 部署与恢复](docs/wiki/Compose-部署与恢复.md)
- [配置与密钥](docs/wiki/配置与密钥.md)
- [多源工作流：分支、合并与跨库写入](docs/wiki/多源工作流.md)
- [运行与数据核对](docs/wiki/运行与数据核对.md)
- [迁移与恢复](docs/wiki/迁移与恢复.md)
- [兼容性矩阵](docs/wiki/兼容性矩阵.md)
- [反向代理、API 与 WebSocket](docs/wiki/反向代理-API-WebSocket.md)
- [开发、测试与发布](docs/wiki/开发测试与发布.md)
- [FAQ](docs/wiki/FAQ.md)

## 贡献与安全问题

- 提交规范、测试命令和文档同步要求见 [CONTRIBUTING.md](CONTRIBUTING.md)。
- 不要在公开 Issue、PR、日志或 Wiki 中提交漏洞细节、密钥、数据库连接信息或真实数据。安全问题请按 [SECURITY.md](SECURITY.md) 的私密披露流程处理。

## 许可证

本项目以 [Apache License 2.0](LICENSE) 发布。分发或再发布时请保留 [LICENSE](LICENSE) 与版权声明。
