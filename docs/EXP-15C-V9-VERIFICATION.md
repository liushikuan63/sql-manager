# EXP-15C v9 方言与锁序验证记录（2026-12-13）

本轮用**真实数据库**冻结并验证了 v9 物理 DDL 与 §5.2 全局锁序，取代此前“DDL 未冻结、锁序未测”的状态。
所有结论来自本轮命令与退出码，未使用 H2 替代方言、权限或并发证据。

## 1. 环境

| 项 | 值 |
|---|---|
| MySQL | 容器 `etl-mysql57`，`5.7.44`，`127.0.0.1:13306` |
| PostgreSQL | 容器 `etl-pg12`，`12.22`，`127.0.0.1:15432` |
| JDK | `1.8.0_504` |
| 驱动 | `mysql-connector-j-8.0.33`、`postgresql-42.7.1` |

## 2. 产物

| 文件 | 说明 |
|---|---|
| `sql/migration/v9-mysql57.sql` | 8 表 + 8 仅追加触发器 |
| `sql/migration/v9-pg12.sql` | 同上，PG 方言 |
| `sql/migration/v9-h2.sql` | H2 结构镜像（无触发器，仅结构） |
| `D:\tmp\etl-15b-ddl\LockOrderProbe.java` | 锁序与归档/幻读探针 |

## 3. DDL 执行结果

| 判据 | MySQL 5.7.44 | PostgreSQL 12.22 | H2 2.1.214 |
|---|---|---|---|
| v7 基线 | PASS | PASS | PASS |
| v8 增量 | PASS | PASS | PASS |
| v9 增量 | PASS，退出码 0 | PASS，退出码 0 | PASS，退出码 0 |
| v9 表数 | 8 | 8 | 8 |
| 仅追加触发器 | 8 | 8 | 0（有意，H2 不证权限） |
| 重跑幂等 | PASS，退出码 0 | PASS，退出码 0 | PASS |

v9 对象：`t_etl_asset`、`t_etl_asset_version`、`t_etl_consumer_revision`、`t_etl_consumer_head`、
`t_etl_asset_ref`、`t_etl_asset_share_event`、`t_etl_asset_share_head`、`t_etl_flow_lifecycle_head`。

## 4. 锁序与并发（真实两连接以上）

探针按 §5.2 顺序加锁：project 行 → asset 身份 → share head → consumer head → flow lifecycle head → audit head。

| 判据 | MySQL 5.7.44 | PostgreSQL 12.22 |
|---|---|---|
| 种子含 1 条 ACTIVE 入向引用 | PASS | PASS |
| 4 线程 × 15 次有序争用，无死锁 | PASS（4×`ok=15`） | PASS（4×`ok=15`） |
| 归档 CAS 生效 | PASS | PASS |
| 归档后不再计入 ACTIVE 入向引用 | PASS（计数 1→0） | PASS（计数 1→0） |
| **逆序确实危险** | PASS：A 侧 `Deadlock found` | PASS：B 侧 `deadlock detected` |

逆序负对照的意义：它证明 §5.2 的顺序要求不是形式条款 —— 把 lifecycle head 放在 asset 之前，
两款引擎都会真实死锁。正向 4×15 次争用零死锁，说明遵守顺序可安全并发。

## 5. Java 服务实现与真实库服务探针（2026-12-13 第三轮）

新增产品代码 `service/EtlAssetService.java` 与 `controller/EtlAssetController.java`，实现：
资产创建/草稿版本/发布/归档/取消归档、跨项目共享授权与撤销、消费者完整引用集追加、
LATEST fanout 100 上限、IMMUTABLE 不漂移、流程归档固定引用、流程项目绑定/转移、审计同事务。

真实库探针 `D:\tmp\etl-15b-ddl\V9ServiceProbe.java` 直接实例化上述服务类，对两款引擎执行：

| 判据 | MySQL 5.7.44 | PostgreSQL 12.22 |
|---|---|---|
| SECRET_OK（创建→轮换→旧版本仍可读） | PASS | PASS |
| ASSET_OK（创建→发布→LATEST 引用→扇出到 v2） | PASS | PASS |
| fanout 101 拒绝且零写入 | PASS | PASS |
| FANOUT_100_OK（100 个 owner 全部推进） | PASS，`advanced=100` | PASS，`advanced=100` |
| AUDIT_OK（链校验事件数） | PASS，`events=213` | PASS，`events=213` |
| `PROBE_RESULT` | **PASS** | **PASS** |

H2 服务测试：`EtlAssetServiceTest` 9 项、`OperationEventServiceTest` 8 项、`SecretServiceTest` 9 项、
`SecretCipherTest` 6 项全部通过（backend verify 3989/0/0/84）。

## 6. 仍未验证（不得据此声称完成）

- 逐端点统一状态码/DTO 白名单/分页上限的可执行矩阵。
- 15B 独立评审 GO 与 v9 自身独立评审（合同放行条件）；`ManagementSchemaManager` 运行期版本上限当前保持 v8，v9 迁移脚本尚未接入启动自动迁移。
- 索引字节预算的逐索引核对（v9 最宽索引为 `(asset_id, consumer_revision_id, ref_slot)`）。
- `ProjectMemberController`、`SecretController`、`EtlAssetController` 当前仅完成后端 API 与服务测试，尚无前端页面入口。
- 运行密钥绑定（`t_etl_run_secret_binding`）：代码已通过 `EtlRunSecretBindingService` 接入 `EtlRunService` / `EtlFlowStore.insertRun` 同一事务；但 `EtlRunSecretBindingServiceTest` 目前仅直接调用 `afterRunInserted(...)` 覆盖服务逻辑，尚未补测经 `EtlRunService` / `EtlFlowStore.createRun` 的 Spring 装配与绑定失败时建运行事务原子回滚。

## 7. 复现命令

```powershell
# MySQL
docker exec etl-mysql57 sh -c "mysql -uroot -p*** etl_v9 < /tmp/schema.sql"
docker exec etl-mysql57 sh -c "mysql -uroot -p*** etl_v9 < /tmp/v8.sql"
docker exec etl-mysql57 sh -c "mysql -uroot -p*** etl_v9 < /tmp/v9.sql"
java -cp ".;mysql-connector-j-8.0.33.jar" LockOrderProbe "MySQL 5.7" "jdbc:mysql://127.0.0.1:13306/etl_v9?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC" root ***

# PostgreSQL
docker exec etl-pg12 psql -U postgres -d etl_v9 -v ON_ERROR_STOP=1 -f /tmp/v9pg.sql
java -cp ".;postgresql-42.7.1.jar" LockOrderProbe "PG12" "jdbc:postgresql://127.0.0.1:15432/etl_v9" postgres ***
```
