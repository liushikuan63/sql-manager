# Compose 安装、重启、备份与轮换

适用范围：独占的 Linux/POSIX 卷、官方 MySQL 8.0 镜像、单实例后端及同一镜像内的 worker。使用支持多次 `--env-file`、`--wait` 的 Compose v2，在仓库根的 Bash 终端逐段操作。不是自动投产脚本。已有库不得执行空库安装；不要把数据库目录直接挂给不同版本的 MySQL。外部 PostgreSQL 或非容器入口见[安装与运行](安装与运行.md)。

| 入口 | 身份、权限 | 生命周期 |
| --- | --- | --- |
| `docker-compose.init.yml` | MySQL 本地 DBA 仅在数据库容器经 socket 创建账号；应用以 `etl_mig` 初始化，使用受限数据库级 DDL/DML | 仅空库。内网、不发布端口，初始化时临时关闭 binlog 以便创建触发器，不授 `SUPER`。封存后必须撤掉该项目。 |
| `docker-compose.yml` | 后端以 `etl_rt` 逐表访问，无建库、改表、改账本、执行完整离线清理或篡改历史审计事件的权限 | 日常唯一入口。不含数据库管理员、安装、初始管理员或维护凭据；关闭 SQL 初始化、管理员引导和所有增量迁移。 |
| `docker-compose.maintenance.yml` | 仅叠加到常驻项目；`etl_guard` 只读 owner、更新清理列并追加 owner 审计 | 只在确认停机并独立对账后单次运行。默认命令仅帮助，不挂 ETL 卷，不运行 Spring 初始化。 |

`etl_rt` 可更新 owner 的 `owner_token`、`state`、`claimed_at`，供应用认领；不得用它手工修改 owner。列授权不能限制 `state` 的写入方向，不能替代受控网络、凭据保护、独立对账和对 owner 审计的核验。

`deploy/mysql/provision.sh` 的 `prepare` 和 `seal` 只适用于此全新安装方案。`deploy/mysql/seal.sql` 是部署白名单，不是任意旧库的升级脚本。封存后移除 `etl_mig` 的数据及表结构权限并锁定账号；它仍是追加保护触发器的定义者，保留 `TRIGGER`，不要删除或改名。MySQL 强制安全传输；JDBC `sslMode=REQUIRED` 加密但不验证服务端身份，跨信任边界须先部署受信证书、主机名验证和 `VERIFY_IDENTITY`，限制数据库网络。容器内应用以 UID/GID 10001 运行。Docker 管理者可见环境，必须限制 daemon、宿主和凭据文件访问。

## 1. 准备与构建

1. 复制 `deploy/.env.runtime.example`、`deploy/.env.install.example` 到仓库及构建上下文外的私有目录，分别命名为 `runtime.env`、`install.env`。只允许当前操作人读取，密钥由保密系统填充，不在命令行、构建参数、聊天、日志或版本库中传递。不要 `source` 环境文件；不要输出展开后的 `compose config`、`inspect` 或开启 shell 跟踪。检查当前 shell 无同名变量覆盖环境文件。
2. 为新部署分配两个不同且从未使用的外部卷名 `MYSQL_VOLUME`、`ETL_VOLUME`。运行、迁移、维护、DBA 四个数据库口令分别随机生成 32–64 个十六进制字符；首次管理员另设 12 字符以上且最多 72 个 UTF-8 字节。`JWT_SECRET` 至少 32 个随机字节，`DATA_SOURCE_ENCRYPTION_KEY` 是 32 个随机字节的 Base64。应用密钥独立于数据库口令。`APP_ALLOWED_ORIGINS` 必须匹配浏览器实际来源。
3. 以下变量仅代表路径、项目名、卷名和镜像引用：`private` 指向该私有目录，`site` 为本部署唯一的 Compose 项目标识，`dbvol`、`etlvol` 分别等于两个文件卷配置值，`backend` 等于已验证的后端镜像引用。先用 `docker volume ls`、`docker compose ls --all` 确认所有名称未占用；**不得依赖 `volume create` 检测重名**，它可能直接复用旧卷。下方两个 `volume create` 仅限新库，日常和恢复不执行。

```bash
set -eu
set -o pipefail
set +x
umask 077
: "${private:?}" "${site:?}" "${dbvol:?}" "${etlvol:?}" "${backend:?}"
test "$dbvol" != "$etlvol"
run=(docker compose -p "$site" --env-file "$private/runtime.env" -f docker-compose.yml)
install=(docker compose -p "$site-init" --env-file "$private/runtime.env" --env-file "$private/install.env" -f docker-compose.init.yml)
"${run[@]}" config --quiet
"${install[@]}" config --quiet
"${run[@]}" build --no-cache backend frontend
docker volume create "$dbvol"
docker volume create "$etlvol"
```

构建时为两个应用配置本批独占的可写镜像标签。使用预构建发行镜像时，改用已在本机核验并加载的不可变引用，不执行 `build`；`pull_policy: never` 防止意外下载同名应用镜像。安装和常驻必须使用相同的后端镜像及数据库版本。发布前核对文末镜像和兼容性清单。

## 2. 只在空卷安装一次

```bash
"${install[@]}" up -d --wait --wait-timeout 240 mysql
"${install[@]}" exec -T mysql bash /opt/deploy/provision.sh prepare
```

确认 `INSTALL_ACCOUNTS_PREPARED`。准备脚本检查空库、同名账号、服务器设置及现有会话；没有绕过或覆盖模式。首次创建 owner 也需要人工确认所有应用、worker、JDBC 写入均已停止，所有提交结果已独立核实。把本次授权操作人、原因、证据编号填入非敏感变量 `operator`、`reason`、`evidence`，不得把敏感信息写入这三项。**只有满足上述条件才单次执行**：

```bash
"${install[@]}" run --rm --no-deps bootstrap --management-guard-maintenance=initialize \
  --confirm-all-processes-workers-jdbc-stopped \
  --confirm-all-commit-outcomes-independently-reconciled \
  --operator="${operator:?}" --reason="${reason:?}" --evidence="${evidence:?}"
```

退出 0 后才能启动一次初始化进程。等待真正的 `/sql-manager/api/health/ready` 就绪，不能只看容器为 running。确认初始化没有在途工作后停掉应用，再封存：

```bash
"${install[@]}" up -d --wait --wait-timeout 360 bootstrap
"${install[@]}" stop bootstrap
"${install[@]}" exec -T mysql bash /opt/deploy/provision.sh seal
```

必须看到 `INSTALL_ACCOUNTS_SEALED`。脚本要求版本账本 `13/7`、1 个启用的初始管理员、已认领的 `UNCLEAN` owner、20 个安装账号定义的触发器。SQL 先锁迁移账号，最后才解锁常驻和维护账号。DBA 通过受保护的本地管理通道核对三个账号的 `SHOW GRANTS`、锁状态和开关；核准后执行：

```bash
"${install[@]}" down
```

禁止 `down -v`。移除安装上下文中的一次性凭据，归档受管 DBA、维护凭据；初始管理员首次登录后改密。不要在初始化实例还使用卷时启动常驻数据库。中途失败可能已有非事务性 DDL 或 owner 变更；保留并隔离失败卷，先核查再决定修复或换全新卷重装，不能反复 `prepare`、`initialize`、`seal`。

## 3. 封存后的首次启动及每次重启

首次切到常驻时直接启动下方数据库。日常重启先阻止新提交和调度，排空作业、核对外部目标与提交记录，执行 `"${run[@]}" stop frontend backend`，核实旧容器、子 worker 和 JDBC 会话均已停止。若要备份，先执行第 4 节。不要使用自动重启、滚动双实例或无条件 `restart`。

```bash
"${run[@]}" up -d --wait --wait-timeout 240 mysql
```

通过 DBA 受保护通道核查 `@@log_bin=1`、`@@require_secure_transport=1`、`t_management_schema_version`、`t_runtime_owner` 的唯一 `scope='management-runtime-v1'` 及 `t_runtime_owner_audit`。正常停机也保留 `UNCLEAN`。在外部目标、断点和提交结果全部独立对账后，才可从本次数据库精确取回该 owner 的 token，通过保密通道填入按 `deploy/.env.maintenance.example` 创建的私有 `maintenance.env`，并仅加入 `GUARD_DB_PASSWORD`。不得回显 token、复用上次文件、把确认标志写入启动脚本或定时任务。已核实为 `CLEAN` 的状态不执行 `clear`；缺行、多行、状态不明或存在未知提交均停下处理。

以下只用于已授权的 **`UNCLEAN` 单次清理**，每次重新填写本次独立证据：

```bash
maint=(docker compose -p "$site" --env-file "$private/runtime.env" --env-file "$private/maintenance.env" -f docker-compose.yml -f docker-compose.maintenance.yml)
"${maint[@]}" run --rm --no-deps guard --management-guard-maintenance=clear \
  --confirm-all-processes-workers-jdbc-stopped \
  --confirm-all-commit-outcomes-independently-reconciled \
  --operator="${operator:?}" --reason="${reason:?}" --evidence="${evidence:?}"
```

拒绝时退出 2；连接中断或确认丢失也先独立读回状态和审计，不能盲目重放。`clear` 只按精确 token 清 owner 并追加审计，不修复任何业务事实。核实 `CLEAN`、审计与本次证据对应后销毁单次环境文件，再只用常驻配置：

```bash
"${run[@]}" up -d --no-build --wait --wait-timeout 360
"${run[@]}" ps
```

通过前端端口的 `/sql-manager/` 登录、核实 `/sql-manager/api/health/ready` 与业务读取、确认 owner 被新实例唯一认领为 `UNCLEAN`。对照不存在的 API 不应返回健康响应。核对数据库连接用户为 `etl_rt`、未重新引导管理员、账本和种子未重写，检查[上传边界](反向代理-API-WebSocket.md)。启动失败后重新检查 owner 和日志，不得自动清理。

## 4. 同一停写点备份、异卷恢复与回退

备份范围包括整个 MySQL 数据卷（含账号授权、触发器及 owner）、ETL 文件和产物卷、应用镜像摘要及对应密钥版本引用。备份和元数据均按敏感数据加密保存，密钥本身分开托管。源库、目标库及外部副作用不在这两个卷内，需单独保护和对账。

1. 在隔离演练环境用应用写入可识别的标记（例如带唯一名称的流程草稿并引用一个上传资产）；另保留可复核的成功运行与下载记录。记下草稿 ID/版本、资产 ID、长度、SHA-256、产物摘要、账本和审计位置。按第 3 节停止前后端、确认无活动写入，再 `"${run[@]}" stop mysql`，检查数据库干净关机、无其他实例占卷；未确认干净停机不得复制数据目录。
2. 优先使用存储系统的一致性快照。以下是冷备示例：`backup` 必须是新建、受限、已加密的空目录；先核验后端镜像提供 GNU tar。一次性离线归档工具以文件系统管理员身份保留各 UID/GID，禁网络且只读挂载源卷，不启动 Java 或数据库。不要从正在运行的 MySQL 卷打包。

```bash
: "${backup:?}"
mkdir -m 700 "$backup"
for vol in "$dbvol" "$etlvol"; do
  docker volume inspect --format '{{.Name}}' "$vol"
  docker run --rm --network none --user 0:0 --entrypoint /bin/tar \
    --mount "type=volume,src=$vol,dst=/source,readonly,volume-nocopy" "$backend" \
    --numeric-owner --acls --xattrs -cpf - -C /source . > "$backup/$vol.tar"
  test -s "$backup/$vol.tar"
done
(cd "$backup" && sha256sum "$dbvol.tar" "$etlvol.tar" > SHA256SUMS)
```

3. 在可信独立位置签存这份清单及应用标记。恢复前先核验签存记录、两卷同批次、原镜像与密钥版本。选择两个**不同且未使用**的恢复卷 `restoredb`、`restoreetl`，核对 `docker volume ls` 确保不含任一恢复名，负对照原卷仍存在。以下仅从可信的本批备份解包，目标必须为空，原卷始终不写：

```bash
: "${restoredb:?}" "${restoreetl:?}"
test "$restoredb" != "$restoreetl"
(cd "$backup" && sha256sum --check SHA256SUMS)
for vol in "$restoredb" "$restoreetl"; do
  test "$vol" != "$dbvol" && test "$vol" != "$etlvol" || exit 1
  src=$dbvol
  if [ "$vol" = "$restoreetl" ]; then src=$etlvol; fi
  docker volume create "$vol"
  docker run --rm -i --network none --user 0:0 --entrypoint /bin/sh \
    --mount "type=volume,src=$vol,dst=/restore,volume-nocopy" "$backend" \
    -ec 'test -z "$(ls -A /restore)"; exec /bin/tar --numeric-owner --acls --xattrs -xpf - -C /restore' \
    < "$backup/$src.tar"
done
```

4. 建新私有运行配置，替换两个卷名、项目名和回环端口，匹配 CORS 与备份时的凭据版本。使用独立隔离网络，阻断对真实源库、目标、通知渠道的出站访问；保持旧实例停机。保留容器内 `/app/data/etl-files`、`/app/data/etl-artifacts` 路径不变，核对 UID/GID 10001、目录 0700、文件权限、硬链接与清单。不能把逐文件复制当作运行中的文件身份未变。
5. 在新会话按新变量重建 `run` 数组，只按第 3 节启动恢复数据库，核验授权、定义者、版本、owner 及审计，再独立对账和按需清理。**不运行安装步骤**。通过应用读回原草稿、资产和历史产物，核对长度与摘要；缺卷、缺历史密钥、签存摘要不符都应阻断切流。验证失败保留恢复现场；确认恢复侧无写入后，按第 3 节用原镜像、原配置和原卷对回退。若切流后已有新写入，先对账并保全增量，不能直接切旧卷。

## 5. 凭据轮换

- **数据库运行身份**：先完成可恢复备份，停旧后端并核对 owner。DBA 在受保护的凭据管理通道核实精确的 `etl_rt` 账号、Host 和原授权；对支持双密码的 MySQL 8.0.14+，将独立生成的新口令设为主口令并临时 `RETAIN CURRENT PASSWORD`。不得在 CLI 参数、历史或普通 SQL 文件内出现口令。以新版本更新私有 `runtime.env`，确保没有旧 shell 覆盖；按第 3 节重新创建应用容器并用新建连接验证就绪、登录、标记及读写。确认没有旧连接后 DBA 对该账号执行 `DISCARD OLD PASSWORD`，核对无第二口令且授权未变，停用旧版本。撤旧前失败可恢复旧配置再按 owner 规程重建；撤旧后只能再签发新值。恢复旧备份会恢复当时的账号状态，切流前必须重新轮换。
- **维护与安装身份**：分别由 DBA 独立轮换，不解锁封存的 `etl_mig`，不把 DBA 或 `etl_guard` 添加到常驻环境。下一次授权维护使用新版本。应用管理员改密使用应用自身流程，不重新开启引导。
- **应用密钥**：JWT 换签会使旧会话失效，要求重新登录。数据密钥不能靠覆盖环境变量原地轮换。保留 `DATA_SOURCE_ENCRYPTION_KEY` 对应的 `legacy-v1`，给 `APP_SECRET_ENCRYPTION_KEYS_JSON` 增加不同 ID 的 32 字节 Base64 新密钥，保留旧 ID，确认各读取方可读取后再切换 `APP_SECURITY_ACTIVE_SECRET_KEY_ID`。这不重写既有数据源密文。验证旧快照、新写入和备份可读；回退先切回活动 ID，但保留所有已用于写入的密钥。在历史引用及备份保留期清零前不得撤旧。

## 6. 版本兼容与发行前检查

- 正常构建使用 Node **24 LTS，24.12+** 和锁文件；镜像 `NODE_BUILD_IMAGE=node:24-alpine`。仅应急兼容验证可同时设置 `NODE_BUILD_IMAGE=node:22-bookworm` 和 `NODE_COMPAT_22=true`（22.20+）。低版本或仅替换镜像应失败。Alpine/musl 和 Debian/glibc 原生依赖不可互借 `node_modules`。回退优先选择之前验证过的完整静态镜像，不能把应急版本当新基线。
- 默认 tag 便于本地开发，**不是**已核验发行摘要。发布者应逐项从受信仓库记录平台、版本、支持渠道及 `RepoDigests`：`BACKEND_BUILD_IMAGE`、`WORKER_BUILD_IMAGE`、`JRE8_IMAGE`、`JRE21_IMAGE`、`NODE_BUILD_IMAGE`、`NGINX_IMAGE`、`MYSQL_IMAGE`。在私有环境中以 `仓库@sha256:摘要` 覆盖并做无缓存构建；记录源码提交、锁文件哈希、`docker image inspect --format '{{.Id}} {{json .RepoDigests}}'` 加逐个镜像引用的结果。仅本地构建无仓库摘要时记录 Image ID 并明确缺项，不冒充发布摘要。确认 Node 发布线和原生包、Eclipse Temurin 各 JDK/JRE、Spring 补丁渠道、MySQL 与 Nginx 的实际维护状态；支持凭据、平台或镜像摘要缺失不得宣布发行就绪。
- 当前后端 Spring Boot 2.7.18/JDK 8 与 worker JDK 21 分离。2.7 已结束社区维护，应单独核实受支持补丁来源和安全修复；不能仅换基础镜像就视为框架升级。升级候选另开兼容分支：先验证旧框架在 JDK 17 的构建和运行，再迁移 Spring Boot 3 所需的 `javax` → `jakarta`、安全配置、MyBatis、JDBC、序列化与探针；不随前端切换直接升级 Java 主版本。后端与 worker 作为整对发布。
- 在隔离副本上跑后端 JDK 8、worker JDK 21 的 `clean verify`，前端干净 `npm ci`、lint、i18n、测试和生产构建，再跑真实镜像、owner 重启、轮换、恢复、代理边界。选升级前实际发布的旧快照，固定快照摘要、协议、凭据版本和隔离目标，核对读取、重放、行数、产物摘要、审计及拒绝未知协议。旧镜像必须在升级前副本上重复同一用例；若不能读新账本、密文或协议，不得直连新卷降级。保留上次镜像、匹配卷对和密钥版本，按第 4 节演练回退。这些是验收要求，文档本身不表示已经实测。
