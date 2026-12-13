# EXP-15B / 15C 新增 API 契约矩阵（实现版）

> 本文件记录**已实现**端点的方法、路由、权限、幂等与状态码。它是 `D:\tmp\etl-exp15b-contract-v1.6.md` §10.5 与
> `D:\tmp\etl-exp15c-contract-v1.md` §8 的实现摘要，不替代合同。所有写请求必须携带
> `Idempotency-Key`（16–64 位 `[A-Za-z0-9_-]`）；缺失为 400，同键不同体为 409，重放同键同体返回原响应并带
> `replayed=true`。

## 1. 密钥 API（EXP-15B v8，ADMIN only）

| 方法 | 路由 | 权限 | 成功 | 主要失败 |
|---|---|---|---|---|
| POST | `/secrets` | ADMIN | 200，`secretId/scopeType/scopeId/name/lifecycleState/activeVersionNo/revision` | 400 参数；409 同名；403 非 ADMIN；503 审计不可用 |
| GET | `/secrets?scopeType=&scopeId=` | ADMIN | 200，列表（不含密文/密钥/摘要） | 400 scope；403 |
| GET | `/secrets/{secretId}` | ADMIN | 200，元数据 | 404；403 |
| GET | `/secrets/{secretId}/versions` | ADMIN | 200，版本元数据（versionNo/keyId/digestAlgorithm/createdAt/active） | 404 |
| POST | `/secrets/{secretId}/versions` | ADMIN | 200，追加新版本并 CAS `activeVersionNo` | 400；404；409 revision/幂等；503 |
| POST | `/secrets/{secretId}/disable` | ADMIN | 200，`lifecycleState=DISABLED` | 404；409；503 |
| POST | `/secrets/{secretId}/restore` | ADMIN | 200，`lifecycleState=ACTIVE`（含软删除恢复） | 404；409；503 |
| DELETE | `/secrets/{secretId}?expectedRevision=` | ADMIN | 200，软删除（名称唯一性保留） | 404；409；503 |

安全约束：
- DTO 永不返回 `value`、`cipherText`、`keyId`（列表/详情）、`credentialDigest`。
- 密文为 `v2:<keyId>:<base64url(nonce+cipher+tag)>`；AAD 绑定 `v2\nS\n<scopeType>\n<scopeId>\n<secretId>\n<versionNo>`。
- 轮换只追加版本，旧版本密文逐字节不变；停用/删除后 `resolveVersion` 拒绝。
- 审计事件动作：`SECRET_CREATE`、`SECRET_ROTATE`、`SECRET_ACTIVE`、`SECRET_DISABLED`、`SECRET_DELETED`。

## 2. 资产 API（EXP-15C v9）

| 方法 | 路由 | 权限 | 成功 | 主要失败 |
|---|---|---|---|---|
| POST | `/etl/assets` | ADMIN / 项目 OWNER·EDITOR（GLOBAL 仅 ADMIN） | 200，DRAFT 资产 + 版本 1 | 400；403；409 同名；503 |
| GET | `/etl/assets?scopeType=&scopeId=` | 同上读权限 | 200，资产列表 | 400；403 |
| GET | `/etl/assets/{assetId}` | 同上 | 200，资产详情 + 版本元数据 | 404；403 |
| GET | `/etl/assets/{assetId}/versions` | 同上 | 200，版本元数据 | 404 |
| POST | `/etl/assets/{assetId}/draft` | 项目 OWNER·EDITOR | 200，追加版本并回到 DRAFT | 400；404；409；503 |
| POST | `/etl/assets/{assetId}/publish` | 项目 OWNER·EDITOR | 200，PUBLISHED；LATEST 扇出 ≤100 | 422 `ETL_ASSET_FANOUT_LIMIT` 零写入；409；404；503 |
| POST | `/etl/assets/{assetId}/archive` | 项目 OWNER·EDITOR | 200，ARCHIVED | 409 `ETL_ASSET_IN_USE`；404；503 |
| POST | `/etl/assets/{assetId}/unarchive` | 项目 OWNER·EDITOR | 200，DRAFT | 409；404；503 |
| GET | `/etl/assets/{assetId}/shares` | 资产所属项目写权限 | 200，共享状态 | 404；403 |
| POST | `/etl/assets/{assetId}/shares` | 资产所属项目写权限 | 200，GRANTED | 400；403；404；409；503 |
| DELETE | `/etl/assets/{assetId}/shares/{targetProjectId}` | 资产所属项目写权限 | 200，REVOKED | 400；403；404；409；503 |
| GET | `/etl/assets/{assetId}/consumers` | 资产读权限 | 200，仅返回调用者可读项目的消费者；非 ADMIN 不泄露跨项目身份 | 404 |
| PUT | `/etl/assets/flows/{flowId}/versions/{flowVersionNo}/refs` | 流程所属项目写权限 | 200，追加完整修订并 CAS | 400；403；404；409；503 |
| POST | `/etl/assets/flows/{flowId}/project` | ADMIN | 200，绑定/转移（CAS） | 400；404；409 |
| GET | `/etl/assets/flows/{flowId}/lifecycle` | 流程读权限 | 200，ACTIVE/ARCHIVED | 404 |
| POST | `/etl/assets/flows/{flowId}/archive` | 流程所属项目写权限 | 200，ARCHIVED，当前引用固定为 IMMUTABLE | 409；404；503 |
| POST | `/etl/assets/flows/{flowId}/unarchive` | 流程所属项目写权限 | 200，ACTIVE（不自动恢复 LATEST） | 409；404；503 |

引用规则：
- `mode=IMMUTABLE` 必须给 `versionNo`；`mode=LATEST` 解析为资产当前版本。
- 只能引用 `PUBLISHED` 资产；跨项目必须存在 `GRANTED` 的 `t_etl_asset_share_head`。
- 每次引用变更都追加 `t_etl_consumer_revision` + 完整 `t_etl_asset_ref` 集合并 CAS `t_etl_consumer_head`；
  历史修订与引用行永不修改/删除。
- 发布扇出计数为“当前 ACTIVE 流程版本 owner 去重数”（IMMUTABLE 与 LATEST 都计入）；101 拒绝且零写入，
  只对 LATEST owner 追加新修订。
- 资产归档仅检查当前 consumer head 指向的引用；历史修订不计入。

## 3. 仍未实现/未验证

- `t_etl_run_secret_binding` 已接入 `EtlFlowStore.insertRun` 同一事务；URI 语法为按契约实现的 `secret://<uuid>@<version>`，需产品方最终确认。
- 逐端点分页上限、DTO 白名单的完整可执行矩阵未覆盖全部 25+28 个既有端点。
- 15B/15C 独立只读评审 GO 未获得。
