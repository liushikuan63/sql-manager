# SQL Manager

SQL Manager 是一个面向受控网络环境的数据库迁移管理应用。它提供数据源管理、迁移项目与任务管理、DDL 预览、断点续传、进度查询、数据校验和审计日志等能力。

本仓库当前由 Vue 3/Vite 前端、Spring Boot 后端和 PostgreSQL 管理数据库组成。它不是云托管服务，也不应在未完成权限、网络、备份和兼容性验证前直接用于生产数据迁移。

## 当前边界

| 项目 | 当前状态 | 说明 |
| --- | --- | --- |
| 后端运行时 | 已提供 | Java 8、Spring Boot 2.7.18、Maven 构建。 |
| 前端运行时 | 已提供 | Node.js 20、npm、Vue 3、Vite。 |
| 应用管理数据库 | PostgreSQL 基线 | 内置 `schema.sql` 与 `data.sql` 是 PostgreSQL 路径的权威初始化来源。 |
| H2 | 仅本地冒烟 | 仅用于本地启动和基础连通性检查，不代表 PostgreSQL 或异构迁移验收。 |
| 源库元数据采集 | MySQL、Oracle、HighGo | 仓库中存在对应的 `MetadataExtractor` 实现。 |
| 目标库 DDL 生成 | MySQL、PostgreSQL、HighGo | 仓库中存在对应的 `DDLGenerator` 实现。 |
| SQL Server、达梦、其他组合 | 未作为端到端支持承诺 | 页面选项、类型规则或 JDBC 依赖的存在不等于完整迁移路径已验证。 |

完整说明见 [兼容性矩阵](docs/wiki/兼容性矩阵.md)。所有迁移组合都应先在隔离的、可回滚的环境中验证。

## 架构

```text
浏览器
  |
  +-- /sql-manager/ ----------> Vite 构建后的静态前端
  |
  +-- /sql-manager/api/ ------> Spring Boot API :9080
                                      |
                                      +-- PostgreSQL 管理数据库
                                      +-- 受控的源库/目标库 JDBC 连接
```

默认公开路径约定为：

- 前端：`/sql-manager/`
- REST API：`/sql-manager/api/`
- 健康检查：`/sql-manager/api/health`
- WebSocket：`/sql-manager/api/ws`

前端目前将 `/sql-manager` 作为构建基址、路由基址和 API 基址。不要仅修改后端的 `APP_CONTEXT_PATH` 或 `API_SERVLET_PATH`；若需要改变路径，必须同步调整并重新构建前端。

## 快速开始

### 前置条件

- JDK 8
- Maven 3.8 或更高版本
- Node.js 20 与随附 npm
- 一个仅用于应用管理数据的 PostgreSQL 实例

不要将真实连接串、密码、JWT 密钥或数据源加密密钥写进 `application.yml`、`.env` 或提交记录。使用环境变量、CI Secret、系统服务密钥注入或受控的外部配置文件。

### 1. 配置后端环境变量

最少需要设置以下变量：

| 变量 | 要求 |
| --- | --- |
| `APP_DB_URL` | PostgreSQL JDBC URL。 |
| `APP_DB_USERNAME` / `APP_DB_PASSWORD` | 应用管理数据库的最小权限账号。 |
| `JWT_SECRET` | 至少 32 个 UTF-8 字节的随机密钥。 |
| `DATA_SOURCE_ENCRYPTION_KEY` | Base64 编码的随机 32 字节 AES 密钥；已保存的数据源密码依赖此密钥。 |
| `APP_ALLOWED_ORIGINS` | 逗号分隔的精确浏览器 Origin，例如 `http://localhost:3010`；不得使用 `*`。 |

对一个空白的 PostgreSQL 管理数据库，才可额外设置：

```text
SQL_INIT_MODE=always
APP_BOOTSTRAP_ENABLED=true
INITIAL_ADMIN_USERNAME=<自定义管理员账号>
INITIAL_ADMIN_PASSWORD=<至少 12 位的随机强密码>
```

首次成功启动后，应将 `APP_BOOTSTRAP_ENABLED` 改回 `false`。初始化逻辑只创建不存在的管理员，绝不会重置已有用户密码。更多变量、密钥生成和轮换要求见[配置与密钥](docs/wiki/配置与密钥.md)。

### 2. 启动后端

```powershell
mvn -f sql-manager-backend/pom.xml spring-boot:run
```

后端默认只监听 `http://localhost:9080/sql-manager/api/health`，使同机 Nginx 成为唯一入口。跨主机或容器部署必须显式设置 `SERVER_ADDRESS`，并用网络策略或防火墙拒绝绕过反向代理的直连访问；详见[反向代理、API 与 WebSocket](docs/wiki/反向代理-API-WebSocket.md)。健康检查可用于本地和反向代理探活，但不替代数据库迁移验收。

### 3. 启动前端

```powershell
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run dev
```

开发服务器默认使用 `http://localhost:3010/sql-manager/`，并将 `/sql-manager/api` 与 WebSocket 请求代理到本地后端。

### 4. 构建发布产物

```powershell
mvn -B -ntp -f sql-manager-backend/pom.xml verify
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run build
```

前端构建产物位于 `sql-manager-frontend/dist/`。部署前请阅读[反向代理、API 与 WebSocket](docs/wiki/反向代理-API-WebSocket.md)，尤其是 `/sql-manager/` 路径、TLS 和 WebSocket Upgrade 配置。

## 本地 H2 冒烟

H2 是后端的运行时依赖，只用于本地冒烟。它不是生产数据库，也不能证明 PostgreSQL、Oracle、MySQL、HighGo、SQL Server 或达梦迁移的正确性。使用 H2 时应通过 `SQL_DATA_LOCATIONS=classpath:sql/empty-data.sql` 跳过 PostgreSQL 专用种子数据，并保留独立的临时数据目录或内存库。具体边界与示例见[安装与运行](docs/wiki/安装与运行.md)。

## 文档与 Wiki

本地 Wiki 源文件位于 [`docs/wiki/`](docs/wiki/Home.md)。它们与 GitHub Wiki 页面一一对应：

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
