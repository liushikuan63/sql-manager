# SQL Manager

SQL Manager 是一个部署在受控网络中的数据库迁移管理应用。它提供数据源、迁移项目与任务、DDL 预览、断点续传、进度查询、数据校验和审计记录管理。

项目由 Vue 3/Vite 前端、Spring Boot 后端和独立的应用管理数据库组成。它不是云托管服务；任何真实迁移都必须先完成权限、网络、备份、版本和数据特征验证。

## 当前边界

| 项目 | 当前实现 | 验证边界 |
| --- | --- | --- |
| 后端运行时 | Java 8、Spring Boot 2.7.18、Maven | 以 `mvn verify` 为本地代码门禁。 |
| 前端运行时 | Node.js 20、Vue 3、Vite | `npm run check:i18n` 和生产构建验证词条与打包。 |
| 应用管理数据库 | PostgreSQL、MySQL 8.3、H2 本地冒烟 | 运行时按 `APP_MANAGEMENT_DATABASE_PLATFORM` 选取对应 schema/data；H2 不代表真实数据库验收。 |
| 源库元数据 | MySQL、Oracle、HighGo 专用采集；PostgreSQL、SQL Server 标准 JDBC 采集 | 数据库特有分区、表达式索引、方言注释等仍需按实际版本验证。 |
| 目标 DDL | MySQL、PostgreSQL、HighGo、SQL Server、达梦；生成字段、主键、受支持的唯一/非唯一二级索引，并在强关联任务组完成后按目标方言延迟补建外键 | `CHECK` 与触发器仍不重建；外键补建失败会写 `deferredConstraintFailed` 告警码而不改变任务完成态。默认值只转换受控的安全表达式，未知跨方言表达式不会原样注入 DDL。达梦需确认 `CREATE TABLE IF NOT EXISTS` 的版本前提（DM 8.1.2.70+）以及实例 `LENGTH_IN_CHAR` 与页大小。 |
| 类型与容量规划 | 类型声明按目标方言校验；六类源库到五类可执行目标库的 30 个方向均有规则；SQL Server Unicode 内置规则按 UTF-16 最坏情况扩容；MySQL/SQL Server 在建表前校验索引键预算，MySQL 超行宽的非索引字符列可回退大文本 | 自定义映射不会被静默扩容；进入主键、唯一约束或索引的列不能通过大文本回退绕过目标库限制。 |
| 项目级依赖调度 | 根据源库物理外键建立项目内 DAG，依赖组原子排队并按拓扑顺序执行；子表等待所选父表完成，组结束后统一补建外键 | 数据型子任务要求父任务覆盖完整源数据；未选且未完成的父表、项目外父表仍失败关闭。循环依赖与自引用仅在环内成员全部重建目标结构时可延迟补建执行，环内出现仅数据任务时仍失败关闭。不推断逻辑关系。 |
| 数据源配置一致性 | 数据源被迁移项目引用后，连接身份字段冻结，只允许修改显示名称 | 库类型、主机、端口、库名、用户名、字符集或密码需要变化时，复制数据源并创建新项目，避免依赖规划与实际执行连接到不同数据库。 |
| 达梦 | 可选 JDBC 元数据适配；可作为可执行目标库（列、主键、受支持二级索引、`IDENTITY(1,1)` 身份列、`COMMENT ON`、达梦方言默认值） | 仅当运行环境另行提供 `dm.jdbc.driver.DmDriver`；当前不随构建分发驱动，也不作端到端承诺。目标端要求 DM 8.1.2.70+（`CREATE TABLE IF NOT EXISTS`）并确认实例 `LENGTH_IN_CHAR` 与页大小；写入身份列时使用单连接 `SET IDENTITY_INSERT`。 |
| 数据写入与校验 | 通用 JDBC 写入、主键分片校验和抽样校验；批次提交前持久化提交意图；仅观察到源端明确耗尽后才允许完成 | Oracle/达梦无主键数据迁移使用 `ROWID`；其他源库无主键时只允许结构迁移。`commit()` 异常不自动重试；重启发现未确认提交会标记 `commitOutcomeUnknown`。旧毫秒时间断点等不可证明安全的位点会标记 `checkpointReconciliationRequired`；两类状态均拒绝启动/继续/重试并要求人工核对。Oracle、达梦、SQL Server 等真实驱动、权限、LOB、性能与恢复场景必须在隔离环境验收。 |
| 部署拓扑 | 当前仅支持一个后端实例独占同一应用管理库；`/health` 为存活探针，`/health/ready` 反映管理库可应答性并返回 200/503 | 尚无跨实例任务 owner/lease；禁止多实例、滚动部署或多个进程同时消费同一任务库。仓库提供后端 `Dockerfile`，但镜像构建依赖 Docker，未在本机验证。 |

完整约束见 [兼容性矩阵](docs/wiki/兼容性矩阵.md)。UI 选项、JDBC 依赖或单条类型规则都不能单独证明某个源到目标组合已经验收。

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

### 前置条件

- JDK 8
- Maven 3.8 或更高版本
- Node.js 20 与随附 npm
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

MySQL 8.3 示例：

```text
APP_MANAGEMENT_DATABASE_PLATFORM=MYSQL
APP_DB_URL=jdbc:mysql://<host>:3306/<database>?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
```

应用会在启动前检查平台和 URL 是否匹配，避免把一种方言的 schema 误用于另一种数据库。它不会创建或切换 MySQL 数据库；请由数据库管理员先创建空的专用管理库和最小权限账号。

在 Windows 的新建本机 MySQL 实例中，可使用 [`scripts/provision-local-mysql.ps1`](scripts/provision-local-mysql.ps1) 通过 `mysql_config_editor` 的加密登录路径完成一次性预配。该脚本生成最小权限应用账号、Git 忽略的本地运行配置和受保护的初始 `admin` 凭据，并按 `-FrontendPort` 将 `localhost` 与 `127.0.0.1` 的精确 Origin 写入 CORS 白名单；脚本会拒绝覆盖已有数据库、账号或本地配置。完整边界见[安装与运行](docs/wiki/安装与运行.md)。

对空白管理数据库首次初始化时，才额外设置：

```text
SQL_INIT_MODE=always
APP_BOOTSTRAP_ENABLED=true
INITIAL_ADMIN_USERNAME=<管理员账号>
INITIAL_ADMIN_PASSWORD=<至少 12 位的随机强密码>
```

用户名和展示名最多 64 个字符；密码必须至少 12 位且不超过 BCrypt 的 72 个 UTF-8 字节。首次成功启动后将 `SQL_INIT_MODE` 改回 `never`，将 `APP_BOOTSTRAP_ENABLED` 改回 `false`。初始化只创建不存在的管理员，绝不重置已有账号的密码或角色。

### 2. 启动后端

```powershell
mvn -f sql-manager-backend/pom.xml spring-boot:run
```

后端默认只监听 `http://localhost:9080/sql-manager/api/health`。跨主机或容器部署必须显式设置 `SERVER_ADDRESS`，并通过网络策略拒绝绕过反向代理的直连访问。详见[反向代理、API 与 WebSocket](docs/wiki/反向代理-API-WebSocket.md)。

### 3. 启动前端

```powershell
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run dev
```

开发服务器默认地址为 `http://localhost:3010/sql-manager/`，会将 `/sql-manager/api` 和 WebSocket 请求代理到本地后端。

界面提供简体中文与 English 两种语言。选择保存在浏览器 `localStorage` 的 `sql-manager.locale`，请求会携带相应的 `Accept-Language`。固定界面文案、Element Plus、路由标题和已知任务失败码会随语言切换；数据库名、表名、审计内容及原始驱动诊断会保留原文以避免损失排障信息。

### 4. 构建发布产物

```powershell
mvn -B -ntp -f sql-manager-backend/pom.xml verify
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run check:i18n
npm --prefix sql-manager-frontend run build
```

前端构建产物位于 `sql-manager-frontend/dist/`。部署前请阅读[反向代理、API 与 WebSocket](docs/wiki/反向代理-API-WebSocket.md)，尤其是 `/sql-manager/` 路径、TLS 和 WebSocket Upgrade 配置。

## H2 本地冒烟

H2 只用于临时本地冒烟，不是生产管理库，也不能证明 PostgreSQL、MySQL、Oracle、HighGo、SQL Server 或达梦迁移正确。使用 H2 时选择显式平台和对应脚本：

```text
APP_MANAGEMENT_DATABASE_PLATFORM=H2
APP_DB_URL=jdbc:h2:mem:sql_manager;DB_CLOSE_DELAY=-1
SQL_INIT_MODE=always
```

`schema-h2.sql` 使用 H2 2.x 原生 identity 语法，不依赖 PostgreSQL 兼容模式；如开发环境需要
`MODE=MySQL`，同一脚本也可初始化。

详细环境要求和边界见[安装与运行](docs/wiki/安装与运行.md)。

## 文档与 Wiki

本地 Wiki 源文件位于 [`docs/wiki/`](docs/wiki/Home.md)，与 GitHub Wiki 页面一一对应：

- [安装与运行](docs/wiki/安装与运行.md)
- [配置与密钥](docs/wiki/配置与密钥.md)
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
