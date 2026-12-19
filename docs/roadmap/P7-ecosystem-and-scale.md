# P7 规格：异构生态扩展与大规模数据处理

> **强度**：大 | **状态**：待确认范围 | **能力版本**：`file-dag-v9`

---

## 1. 目标与成功画面

- **目标**：将 DataForge 的处理边界从中小规模关系型/CSV 数据，扩展到**办公文档/数仓格式、云对象存储、NoSQL/搜索引擎/缓存异构流转、脏数据闭环修复与百万行级大表处理**。
- **成功画面**：
  1. **文件与对象存储生态**：直接读写 **Excel (`.xlsx`)** 与 **Parquet** 文件；支持 **S3 / 阿里云 OSS / MinIO / SFTP** 作为文件 Source/Sink。
  2. **非关系型 ETL 接入**：把后端已具备基础连接能力的 **MongoDB、Elasticsearch** 及新增 **Redis** 封装为 ETL Worker 的 Source/Sink，实现如 `MySQL → ES` 建索引、`MongoDB → PostgreSQL` 归档、`PG → Redis` 缓存预热。
  3. **全链路脏数据（Reject）旁路与重放**：任意 Source/Transform/Sink 产生的格式错误、约束冲突或质量拦截行统一落盘至 Reject 产物，支持在前端在线查看/导出/修正并**一键重放**。
  4. **有状态算子磁盘溢出（External Spill）**：`SORT`、`DEDUP`、`GROUP_BY` 超过内存水位时自动溢出到临时分片文件做外部归并，突破 10 万行 / 64MB 硬上限，同时保留磁盘配额上限保护。

## 2. 明确不做

- 本期不做毫秒级分布式流计算（如 Flink/Spark Streaming）；CDC（Binlog/WAL 实时增量捕获）视 P7 完成后需求单独立项（P8）。
- 对象存储与 NoSQL 连接器遵循按需模块化原则，避免单 Worker jar 体积失控。

## 3. 核心设计约束

- **大文件与溢出安全**：所有临时溢出分片严格写入隔离的 `runTempDir`，作业结束（无论成功/失败/取消）`finally` 保证清理，且受 `maxSpillBytes`（默认 1GB）硬保护，避免打满磁盘。
- **脏数据重放幂等性**：重放任务生成独立 `parentRunId` 关联的补数 Run，原运行记录与血缘证据保持不可变。
- **依赖治理**：Excel/Parquet/S3/Redis/Mongo/ES 依赖版本需在实施前核对本地仓库与构建环境，优先使用轻量 HTTP/REST 协议（如 ES REST、S3 SigV4 HTTP）减少传递依赖冲突。

## 4. 批次拆分与验收标准

- **P7-B1：Excel (`.xlsx`) / Parquet 格式 + S3/OSS/MinIO/SFTP 文件存储接入**
  - 验收：Worker 单测与集成测试验证大批量读写、类型保真与对象存储签名鉴权（Mock S3/MinIO）。
- **P7-B2：MongoDB / Elasticsearch / Redis ETL Source & Sink**
  - 验收：基于 Mock/容器化测试验证三类连接器读写、批量写入与失败回滚/上报。
- **P7-B3：全链路 Reject 旁路在线重放 + 有状态算子外部归并溢出**
  - 验收：构造 20 万+ 行数据集压测 `SORT`/`DEDUP`/`GROUP_BY` 在低堆内存下稳定完成且零临时文件残留；前端实测脏数据查看与一键重放闭环。
