package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.sql.Connection;
import java.util.List;

/**
 * 迁移上下文（单次迁移任务的完整运行环境）
 *
 * 设计决策：
 * 参考 SeaTunnel 的 TaskContext 设计，将一次迁移任务所需的所有信息
 * 封装在一个不可变上下文中，避免方法间传递大量参数。
 *
 * 包含：
 * - 源/目标数据库连接
 * - 源/目标表元数据
 * - 迁移配置（批大小、过滤条件等）
 * - 运行时状态（进度、速率、错误计数）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MigrationContext {

    // ===== 任务标识 =====
    /** 任务 ID */
    private Long taskId;
    /** 项目 ID */
    private Long projectId;

    /** 本次执行认领的代次，对应 t_migration_task.execution_generation */
    private Long executionGeneration;

    // ===== 数据源连接 =====
    /** 源数据库 JDBC 连接 */
    private Connection sourceConnection;
    /** 目标数据库 JDBC 连接 */
    private Connection targetConnection;

    // ===== 数据库类型 =====
    /** 源数据库类型 */
    private String srcDbType;
    /** 目标数据库类型 */
    private String destDbType;

    // ===== 表映射 =====
    /** 源 schema */
    private String srcSchema;
    /** 源表名 */
    private String srcTable;
    /** 目标 schema */
    private String destSchema;
    /** 目标表名 */
    private String destTable;

    // ===== 元数据 =====
    /** 源表完整元数据（列定义、主键、索引等） */
    private TableMeta sourceTableMeta;
    /** 目标表元数据（类型已映射转换后的） */
    private TableMeta targetTableMeta;
    /** 源表主键列名列表（用于断点续传的游标定位） */
    private List<String> primaryKeyColumns;
    /** 转换后的列映射关系（源列 → 目标列，按顺序对应） */
    private List<ColumnMapping> columnMappings;

    // ===== 迁移配置 =====
    /** 每批拉取行数（写批次，默认 10000）：读小批聚合够此数后一次性批量写，保写吞吐与提交/断点频率 */
    private int batchSize;
    /**
     * 每批读取行数（读批次，默认 1000）：v3.15 引入——缩小单条 SELECT 的扫描深度与执行时长，
     * 从源头降低源库瞬时压力，避免 Oracle JDBC 驱动因查询过慢主动 cancel 触发 ORA-01013。
     * 与写批次 batchSize 分离：读小批(1000)薄扫源库，攒够 writeBatchSize(10000) 再一次性批量
     * INSERT 到目标库，兼顾「源库低压力」与「目标库高吞吐」；默认 1000，可由 application.yml
     * migration.read-batch-size 覆盖，任务级无独立字段，沿用全局默认。
     */
    private int readBatchSize;
    /**
     * v3.18：BLOB/CLOB 大字段表专用读批次（默认 300）。LOB 表每行含大对象，单批读取过大会因
     * 网络传输与 LOB 反射读取（getSubString/流式读）耗时激增、拉长单批时长触发 ORA-01013；
     * lobTable=true 时优先生效。无主键 LOB 表同时采用 ROWID 游标（O(1) 物理定位替代 OFFSET O(n²)）。
     * 由 application.yml migration.lob-read-batch-size 提供。
     */
    private int lobReadBatchSize;
    /** v3.18：BLOB/CLOB 大字段表专用写批聚合阈值（默认 1500）：避免大字段聚合成大批次造成单次 INSERT/commit 长事务 */
    private int lobWriteBatchSize;
    /** v3.18：是否为含 BLOB/CLOB 等大对象列的宽表（由 TaskController 依据源表元数据判定） */
    private boolean lobTable;
    /** 批次间隔毫秒数（0=不间隔，避免对源/目标库造成过大压力） */
    private int batchIntervalMs;
    /** WHERE 过滤条件（可选） */
    private String whereCondition;
    /**
     * v3.19：按时间范围迁移——源表时间列名（如 CREATE_TIME/create_time）。
     * 仅迁移 timeField ∈ [timeStart, timeEnd] 的行；timeField 为空则整表迁移。
     * 兼容 DATE/TIMESTAMP/VARCHAR(可排序字符串) 等列；列名必须为合法标识符（防注入）。
     */
    private String timeField;
    /** v3.19：时间范围起始（含），字面值内联并转义单引号 */
    private String timeStart;
    /** v3.19：时间范围结束（含），字面值内联并转义单引号 */
    private String timeEnd;
    /** v3.25：写入目标时忽略重复主键（PG/HighGo 用 ON CONFLICT DO NOTHING）；与任务级 ignoreDup 透传 */
    private boolean ignoreDup;
    /** v3.31：时间列是否已确认有索引（时间列游标前置探测结果；仅当 timeField 非空时探测一次并缓存） */
    private volatile boolean timeCursorIndexed;
    /** v3.31：时间列游标使用的索引名（探测到的时间列首列索引，LOCAL/全局均可） */
    private volatile String timeCursorIndexName;
    /**
     * v3.19：单大表表内分片并行读分片数（0/1=关）。
     * 仅当源表为「数字单列主键」且足够大且本值>=2 时启用；每分片独立断点(t_migration_shard_ckpt)。
     */
    private int tableShardParallel;
    /** v3.19：分片并行时用于打开各分片独有源连接的工厂（由 TaskController 注入 DataSource 的 getConnection） */
    private java.util.function.Supplier<java.sql.Connection> srcConnSupplier;
    /** v3.19：分片并行时用于打开各分片独有目标连接的工厂 */
    private java.util.function.Supplier<java.sql.Connection> destConnSupplier;
    /** DDL 冲突策略（旧字段，仅建表策略=1自动建表时参考）：1=跳过 2=覆盖 3=报错 */
    private int conflictStrategy;
    /** 建表策略：1=自动建表 2=覆盖建表(DROP+CREATE) 3=跳过建表 4=仅当不存在时建表 */
    private int createTableStrategy;
    /** 迁移模式：1=仅结构 2=仅数据 3=结构+数据 */
    private int migrateMode;

    // ===== 运行时状态（volatile 保证线程可见性） =====
    /** 源表总行数 */
    private volatile long totalRows;
    /** 已迁移行数（断点位点） */
    private volatile long migratedRows;
    /** 错误行数 */
    private volatile long errorRows;
    /** 迁移开始时间戳 */
    private volatile long startTime;
    /** 是否被取消 */
    private volatile boolean cancelled;
    /** 当前批次编号（用于前端展示） */
    private volatile int currentBatchNumber;
    /** 最后一批写入行数（用于前端展示速率） */
    private volatile long lastBatchRows;
    /** 最后一批耗时毫秒（用于前端展示速率） */
    private volatile long lastBatchMs;

    // ===== 自适应读批大小（v3.27） =====
    /** 自适应读批大小是否启用 */
    private boolean adaptiveReadBatchEnabled;
    /** 当前自适应读批大小（动态调整，初始值=effectiveReadBatchSize） */
    private volatile int currentReadBatchSize;
    /** 自适应读批大小上限 */
    private int maxAdaptiveReadBatchSize;
    /** 自适应读批大小下限 */
    private int minAdaptiveReadBatchSize;
    /** 快速批阈值（毫秒），连续 fastThresholdCount 次在此阈值以下视为快速 → 升档 */
    private long adaptiveFastThresholdMs;
    /** 慢速批阈值（毫秒），连续 slowThresholdCount 次在此阈值以上视为慢速 → 降档 */
    private long adaptiveSlowThresholdMs;
    /** 连续快速批次数（transient 不参与序列化） */
    private transient int consecutiveFastBatches;
    /** 连续慢速批次数（transient 不参与序列化） */
    private transient int consecutiveSlowBatches;
    /** 升档所需连续快速批次数 */
    private int adaptiveFastThresholdCount;
    /** 降档所需连续慢速批次数 */
    private int adaptiveSlowThresholdCount;

    // ===== v3.28：自适应写批大小（动态升降档，写批快的表自动加大聚合阈值，慢/超时自动降级）=====
    /** 自适应写批大小是否启用 */
    private boolean adaptiveWriteBatchEnabled;
    /** 当前自适应写批大小（动态调整，初始值=effectiveWriteBatchSize） */
    private volatile int currentWriteBatchSize;
    /** 自适应写批大小上限 */
    private int maxAdaptiveWriteBatchSize;
    /** 自适应写批大小下限 */
    private int minAdaptiveWriteBatchSize;
    /** 写快速批阈值（毫秒），连续 N 次在此阈值以下视为快速 → 升档 */
    private long adaptiveWriteFastThresholdMs;
    /** 写慢速批阈值（毫秒），连续 M 次在此阈值以上视为慢速 → 降档 */
    private long adaptiveWriteSlowThresholdMs;
    /** 连续写快速批次数 */
    private transient int consecutiveWriteFastBatches;
    /** 连续写慢速批次数 */
    private transient int consecutiveWriteSlowBatches;
    /** 升档所需连续写快速批次数 */
    private int adaptiveWriteFastThresholdCount;
    /** 降档所需连续写慢速批次数 */
    private int adaptiveWriteSlowThresholdCount;

    /**
     * 列映射关系
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnMapping {
        /** 源列名 */
        private String srcColumnName;
        /** 源列 JDBC 类型码 */
        private int srcJdbcType;
        /** 源列原始类型名 */
        private String srcTypeName;
        /** 目标列名 */
        private String destColumnName;
        /** 目标列类型（映射后的） */
        private String destTypeName;
        /** 目标列 JDBC 类型码 */
        private int destJdbcType;
        /** 列在表中的序号 */
        private int ordinalPosition;
    }

    /**
     * 计算迁移进度百分比
     */
    public double getProgressPercent() {
        if (totalRows <= 0) return 0.0;
        return Math.min(100.0, (double) migratedRows / totalRows * 100);
    }

    /**
     * 计算迁移速率（行/秒）
     */
    public double getSpeed() {
        long elapsed = System.currentTimeMillis() - startTime;
        if (elapsed <= 0) return 0.0;
        return (double) migratedRows / elapsed * 1000;
    }

    /**
     * 估算剩余时间（毫秒）
     */
    public long getEstimatedRemainingMs() {
        double speed = getSpeed();
        if (speed <= 0) return -1;
        long remaining = totalRows - migratedRows;
        return (long) (remaining / speed * 1000);
    }

    /**
     * v3.18：源表是否含 BLOB/CLOB 等大对象列（LOB 表判定）。用于切换到独立的更小读写批次路径。
     * v3.18 扩展：覆盖全大字段类型——含 TEXT/LONG/LONGTEXT/LONGBLOB/LONGVARCHAR/LONGVARBINARY、
     * BLOB/CLOB/NCLOB、BINARY/VARBINARY、IMAGE、BYTEA、XMLTYPE/XML、JSON/JSONB 等。
     * 依据：列的 JDBC 类型为 BLOB/CLOB/NCLOB/SQLXML/LONGVARCHAR/LONGVARBINARY/LONGNVARCHAR/BINARY/VARBINARY，
     * 或原始类型名含 BLOB/CLOB/NCLOB/LONG/TEXT/BINARY/VARBINARY/IMAGE/BYTEA/XMLTYPE/JSON 等标识。
     * 统一大字段判定，使这些表共享同一套独立更小读写批次 +（无主键）ROWID 游标，避免超时/内存溢出。
     */
    public static boolean hasLobColumn(com.sqlmanager.engine.metadata.model.TableMeta meta) {
        if (meta == null || meta.getColumns() == null) {
            return false;
        }
        for (com.sqlmanager.engine.metadata.model.ColumnMeta col : meta.getColumns()) {
            int jt = col.getJdbcType();
            if (jt == java.sql.Types.BLOB || jt == java.sql.Types.CLOB || jt == java.sql.Types.NCLOB
                    || jt == java.sql.Types.SQLXML
                    || jt == java.sql.Types.LONGVARCHAR || jt == java.sql.Types.LONGVARBINARY
                    || jt == java.sql.Types.LONGNVARCHAR
                    || jt == java.sql.Types.BINARY || jt == java.sql.Types.VARBINARY) {
                return true;
            }
            String t = col.getOriginalTypeName();
            if (t != null) {
                String up = t.toUpperCase();
                if (up.contains("BLOB") || up.contains("CLOB") || up.contains("NCLOB")
                        || up.contains("LONG") || up.contains("TEXT")
                        || up.contains("BINARY") || up.contains("VARBINARY")
                        || up.contains("IMAGE") || up.contains("BYTEA")
                        || up.contains("XMLTYPE") || up.contains("JSON")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** v3.18：有效读批次——LOB 表用 lobReadBatchSize，否则回退全局 readBatchSize；
     *  v3.27：启用自适应时返回 currentReadBatchSize（动态调整值） */
    public int effectiveReadBatchSize() {
        if (adaptiveReadBatchEnabled && currentReadBatchSize > 0) {
            return currentReadBatchSize;
        }
        return lobTable ? lobReadBatchSize : readBatchSize;
    }

    /** v3.18：有效写批聚合阈值——LOB 表用 lobWriteBatchSize，否则回退全局 batchSize
     *  v3.28：启用自适应时返回 currentWriteBatchSize（动态调整值） */
    public int effectiveWriteBatchSize() {
        if (adaptiveWriteBatchEnabled && currentWriteBatchSize > 0) {
            return currentWriteBatchSize;
        }
        return lobTable ? lobWriteBatchSize : batchSize;
    }
}
