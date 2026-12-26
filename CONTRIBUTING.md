# 贡献指南

## 开始前

提交前请先阅读 [README.md](README.md)、[安全策略](SECURITY.md) 和对应 Wiki 页面。此项目处理数据库连接与迁移任务，任何贡献都必须以可回滚、可审计和不泄露信息为前提。

请勿提交：

- `.env`、外部 `config/application.yml`、本地 profile、私钥、证书、令牌或数据库导出；
- 真实连接串、用户名、密码、生产表名、客户数据、截图或含敏感请求头的日志；
- `node_modules`、`target`、`dist`、IDE 文件或仅用于本机的临时文件；
- 未经确认的数据库驱动二进制或第三方代码副本。

## 开发环境

- 后端：JDK 8、Maven 3.8 或更高版本。
- 前端：Node.js 20 与 npm。
- 管理数据库：PostgreSQL 是当前基线；H2 仅可用于本地冒烟，不用于兼容性结论。

后端和前端可独立工作：

```powershell
mvn -B -ntp -f sql-manager-backend/pom.xml verify
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run build
```

需要本地启动时，使用环境变量注入数据库与密钥配置；不要把值写回仓库文件。详细变量说明见 [配置与密钥](docs/wiki/配置与密钥.md)。

## 修改原则

1. 先明确涉及的是元数据采集、DDL、迁移执行、鉴权、前端交互还是文档；一个提交只处理一个可独立评审的主题。
2. 改动 API、权限、数据库 schema、配置变量或部署路径时，同步更新 README、Wiki 和测试。
3. 不以 UI 下拉项、JDBC 依赖或单个类型规则推断完整数据库兼容性。新增支持必须补齐元数据、DDL、执行路径、隔离环境测试和兼容性矩阵。
4. 对可能修改目标表结构或数据的行为，提供明确的前置检查、失败语义和回滚/恢复说明。
5. 保持当前编码与行尾约定；不要把格式化、依赖升级和业务修复混入同一提交。
6. 新增页面、弹窗或交互状态时，遵循[界面设计与验收规范](docs/wiki/界面设计与验收规范.md)，检查中英文、深浅模式、键盘操作及窄屏。列表表格应验证实际溢出时的名称、键盘入口和滚动反馈，并确认无溢出时不会增加 Tab 停靠点。PR 附脱敏验收记录，标明视口、入口、角色、模拟或真实接口和未验证范围。

## 本地检查

至少执行与改动范围匹配的检查：

```powershell
# 后端：编译、单元测试和打包生命周期
mvn -B -ntp -f sql-manager-backend/pom.xml verify

# 前端：使用锁文件安装，检查样式规则、交互、词条并构建
npm --prefix sql-manager-frontend ci
npm --prefix sql-manager-frontend run lint
npm --prefix sql-manager-frontend run check:i18n
npm --prefix sql-manager-frontend test
npm --prefix sql-manager-frontend run build

# 文档与换行空白检查
git diff --check

# 如本机已安装 Gitleaks，扫描当前仓库可达历史并对输出脱敏
gitleaks git --redact --no-banner
```

当前自动化测试覆盖安全组件和迁移游标等局部逻辑；它们不能证明真实数据库、跨库数据正确性、性能或生产部署。请在 Pull Request 中明确未测试的边界。

Gitleaks 是 CI 的必需发布门。新建公开远端或迁移已有仓库时，不能只扫描当前 diff：必须扫描所有拟推送的分支和标签。若发现历史秘密，先轮换受影响凭据，再用不含旧对象的净化历史或新仓库发布；不要推送仍可达旧提交的引用。

## Pull Request 要求

- 标题清楚说明范围，例如 `fix(auth): ...`、`docs(wiki): ...`。
- 说明问题、解决方式、风险、回滚方式和验证命令/结果。
- 说明是否涉及数据库 schema、持久化数据、迁移任务、权限或外部接口。
- 不在 PR 文本、截图或 CI 输出中暴露秘密。
- 文档变更需检查 Wiki 的 `_Sidebar.md` 链接；新页面需从 Home 或侧栏可达。
- 首次公开发布前，维护者须在 GitHub 设置中启用 Secret Scanning、Push Protection、私密漏洞报告和默认分支保护，并确认 CI 秘密扫描通过。

安全漏洞请不要创建公开 Pull Request，改按 [SECURITY.md](SECURITY.md) 的流程报告。
