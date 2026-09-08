# FAQ

## 为什么后端启动后没有自动创建表？

`SQL_INIT_MODE` 默认是 `never`，这是为了避免日常启动修改已有管理数据库。只有面对空白 PostgreSQL 管理数据库、完成备份和变更确认后，才临时设置 `SQL_INIT_MODE=always`。详见[安装与运行](安装与运行)。

## 是否有默认管理员账号和密码？

没有。只有显式开启 `APP_BOOTSTRAP_ENABLED=true` 并提供 `INITIAL_ADMIN_USERNAME` 与至少 12 位的 `INITIAL_ADMIN_PASSWORD` 时，系统才会创建不存在的初始管理员。已有账号不会在重启时被重置。

## 为什么必须设置两个密钥？

`JWT_SECRET` 用于签发登录令牌；`DATA_SOURCE_ENCRYPTION_KEY` 用于加密保存的数据源密码。两者用途不同，不能共用，也不能留空。详细格式和轮换限制见[配置与密钥](配置与密钥)。

## 可以把 `APP_ALLOWED_ORIGINS` 设为 `*` 吗？

不可以。应用要求至少一个明确 Origin，并拒绝通配符。生产环境应填实际 HTTPS 站点的 Origin，不带路径。

## 可以把后端路径改成其他前缀吗？

后端有 `APP_CONTEXT_PATH` 与 `API_SERVLET_PATH` 配置，但前端当前固定使用 `/sql-manager`。只改后端会导致前端路由、REST 或 WebSocket 失配。需要新路径时，必须同步改前端并重新构建。

## H2 能代替 PostgreSQL 吗？

不能。H2 仅作本地冒烟。应用管理数据库的生产基线是 PostgreSQL，schema、种子数据、升级和真实迁移均需在 PostgreSQL 及实际源/目标数据库环境验证。

## UI 中可以选择 SQL Server 或达梦，是否表示已完全支持？

不表示。当前代码没有对应的完整元数据采集与 DDL 生成实现，达梦驱动也未在当前 POM 中启用。请以[兼容性矩阵](兼容性矩阵)为准，不要把 UI 选项或单条类型规则视为端到端支持。

## WebSocket 为什么带有查询参数？

该参数是后端签发的短期一次性握手票据，而不是 JWT。票据成功握手后即被消费，减少 URL 中长期凭据的风险；反向代理仍应对查询参数脱敏。详见[反向代理、API 与 WebSocket](反向代理-API-WebSocket)。

## 任务失败后是否可以直接重试？

不应默认直接重试。先检查源表/目标表状态、schema、连接、权限、锁、容量、断点和目标数据影响。对于结构或数据已变化的任务，可能需要从备份恢复、重建目标表或人工补偿。见[迁移与恢复](迁移与恢复)。

## 仓库中旧的 `docs/sql` 脚本能直接用于当前部署吗？

不能假定如此。当前 PostgreSQL 权威运行时路径是后端资源目录中的 `schema.sql` 与 `data.sql`；旧手工脚本需先逐项比对当前 schema，再决定是否用于隔离环境。不要和 `SQL_INIT_MODE=always` 混用。
