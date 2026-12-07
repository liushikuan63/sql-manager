package com.sqlmanager.engine.migration;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.MigrationShardCkpt;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 断点续传管理器（参考 SeaTunnel Checkpoint 机制 + DataX 位点管理）
 *
 * 核心原理：
 * 1. 每批数据写入成功后，记录该批最后一条记录的主键值作为"位点"
 * 2. 中断后重启时，从位点继续：WHERE pk > lastPk ORDER BY pk LIMIT batchSize
 * 3. 这保证了幂等性：同一批数据不会重复写入
 *
 * 位点存储策略（双层存储）：
 * - 内存层（ConcurrentHashMap）：运行期间快速读取，无 IO 开销
 * - 持久化层（t_migration_task 表）：每批写入后同步更新 DB，服务重启后可恢复
 *
 * 为什么使用主键游标而非 OFFSET：
 * - OFFSET 方案：SELECT * FROM t LIMIT 10000 OFFSET 50000 → 需扫描并跳过前 50000 行
 * - 游标方案：SELECT * FROM t WHERE id > 12345 ORDER BY id LIMIT 10000 → 利用索引直接定位
 * - 游标方案在大表上性能优势巨大（参考 DataX RdbmsReader 的分块策略）
 */
@Slf4j
@Component
public class CheckpointManager {

    static final String BINARY_CHECKPOINT_PREFIX = "B64:";

    public static final String COMMIT_PENDING_CODE = "commitPending";
    public static final String COMMIT_OUTCOME_UNKNOWN_CODE = "commitOutcomeUnknown";
    public static final String TARGET_ROW_MISMATCH_CODE = "targetRowMismatch";
    public static final String CHECKPOINT_RECONCILIATION_CODE = "checkpointReconciliationRequired";
    public static final List<String> UNRESOLVED_FAILURE_CODES = Collections.unmodifiableList(Arrays.asList(
            COMMIT_PENDING_CODE, COMMIT_OUTCOME_UNKNOWN_CODE, TARGET_ROW_MISMATCH_CODE,
            CHECKPOINT_RECONCILIATION_CODE, "task." + COMMIT_PENDING_CODE,
            "task." + COMMIT_OUTCOME_UNKNOWN_CODE, "task." + TARGET_ROW_MISMATCH_CODE,
            "task." + CHECKPOINT_RECONCILIATION_CODE));

    public static boolean hasUnresolvedFailureCode(String code) {
        return UNRESOLVED_FAILURE_CODES.contains(code);
    }

    public void assertNoUnresolvedState(Long taskId) {
        Long tasks = taskMapper.selectCount(new LambdaQueryWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .in(MigrationTask::getFailureCode, UNRESOLVED_FAILURE_CODES));
        Long shards = shardCkptMapper.selectCount(new LambdaQueryWrapper<MigrationShardCkpt>()
                .eq(MigrationShardCkpt::getTaskId, taskId)
                .eq(MigrationShardCkpt::getStatus, 3));
        if (tasks == null || shards == null || tasks != 0L || shards != 0L) {
            throw new CheckpointReconciliationRequiredException(
                    "提交状态未确认，禁止清除断点或重新写入目标: taskId=" + taskId);
        }
    }

    /** 内存位点存储（运行期间快速读取） */
    private final Map<Long, CheckpointInfo> checkpointStore = new ConcurrentHashMap<>();

    @Resource
    private MigrationTaskMapper taskMapper;

    @Resource
    private MigrationShardCkptMapper shardCkptMapper;

    /**
     * 在调用目标库 commit 前持久化提交意图。进程若在 commit 与断点更新之间退出，
     * 启动恢复会看到该标记并要求人工核对，绝不按旧断点自动重放。
     */
    public void markCommitPending(Long taskId, long nextMigratedRows, String batchTag) {
        String args = "batch=" + safeTag(batchTag) + ",nextMigratedRows=" + nextMigratedRows;
        try {
            int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .eq(MigrationTask::getStatus, 2)
                    .set(MigrationTask::getFailureCode, COMMIT_PENDING_CODE)
                    .set(MigrationTask::getFailureArgs, args));
            if (updated != 1) {
                throw new IllegalStateException("任务不再处于运行中状态");
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("无法持久化批次提交意图，目标库尚未写入: taskId="
                    + taskId + ", " + e.getMessage(), e);
        }
    }

    /**
     * 目标 commit 已成功后，将新断点与提交意图清除放进同一次管理库更新。
     * 更新失败意味着旧断点可能导致重复写入，必须进入人工核对状态。
     */
    public void completeCommittedBatch(Long taskId, Object lastPkValue, long migratedRows)
            throws CommitOutcomeUnknownException {
        String serialized;
        LocalDateTime checkpointTime;
        try {
            // Serialization is part of the post-commit acknowledgement window:
            // any failure here must keep the old checkpoint from being replayed.
            serialized = serializePk(lastPkValue);
            if (serialized == null) {
                throw new IllegalStateException("已提交批次缺少稳定游标");
            }
            checkpointTime = LocalDateTime.now();
            int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    // Pause/cancel can arrive after the target has committed. The
                    // live worker still owns its pending batch until JDBC cleanup
                    // finishes, so acknowledge that batch without changing status.
                    .in(MigrationTask::getStatus, 2, 5, 8)
                    .eq(MigrationTask::getFailureCode, COMMIT_PENDING_CODE)
                    .set(MigrationTask::getMigratedRows, migratedRows)
                    .set(MigrationTask::getLastPkValue, serialized)
                    .set(MigrationTask::getCheckpointTime, checkpointTime)
                    .set(MigrationTask::getFailureCode, null)
                    .set(MigrationTask::getFailureArgs, null));
            if (updated != 1) {
                throw new IllegalStateException("任务状态或提交意图已改变");
            }
        } catch (RuntimeException e) {
            throw new CommitOutcomeUnknownException(
                    "目标批次已提交，但断点未能持久化，禁止自动重试: taskId=" + taskId, e);
        }

        checkpointStore.put(taskId, CheckpointInfo.builder()
                .taskId(taskId)
                .lastPkValue(lastPkValue)
                .migratedRows(migratedRows)
                .updateTime(java.sql.Timestamp.valueOf(checkpointTime).getTime())
                .build());
        log.debug("提交与断点已确认: taskId={}, lastPk={}, migratedRows={}",
                taskId, serialized, migratedRows);
    }

    /**
     * Moves a known failed task back to pending without discarding durable progress.
     * A retry is a checkpoint resume; restarting from zero requires an explicit
     * target rebuild workflow, otherwise already committed batches could be replayed.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean resetFailedTaskForRetry(Long taskId) {
        Long pendingShardCommits = shardCkptMapper.selectCount(
                new LambdaQueryWrapper<MigrationShardCkpt>()
                        .eq(MigrationShardCkpt::getTaskId, taskId)
                        .eq(MigrationShardCkpt::getStatus, 3));
        if (pendingShardCommits != null && pendingShardCommits > 0L) {
            return false;
        }
        int reset = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getStatus, 4)
                .and(w -> w.isNull(MigrationTask::getFailureCode)
                        .or().notIn(MigrationTask::getFailureCode, UNRESOLVED_FAILURE_CODES))
                .notInSql(MigrationTask::getId,
                        "SELECT task_id FROM t_migration_shard_ckpt WHERE status = 3")
                .set(MigrationTask::getStatus, 1)
                .set(MigrationTask::getFailureCode, null)
                .set(MigrationTask::getFailureArgs, null)
                .set(MigrationTask::getLastError, null));
        return reset == 1;
    }

    /**
     * 目标写入失败且 rollback 已明确成功时清除提交意图。条件仅匹配当前
     * commitPending 标记，避免覆盖并发写入的其他失败原因或人工核对状态。
     */
    public void clearCommitPendingAfterKnownRollback(Long taskId)
            throws CommitOutcomeUnknownException {
        try {
            int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .eq(MigrationTask::getFailureCode, COMMIT_PENDING_CODE)
                    .set(MigrationTask::getFailureCode, null)
                    .set(MigrationTask::getFailureArgs, null));
            if (updated != 1) {
                throw new IllegalStateException("任务提交意图已改变或不存在");
            }
        } catch (RuntimeException e) {
            // The target rollback is known, but the management database no longer
            // proves that this batch is retryable. Escalate instead of allowing the
            // ordinary failure handler to overwrite an unresolved durable marker.
            throw new CommitOutcomeUnknownException(
                    "已确认目标回滚，但无法清除提交意图，禁止自动重试: taskId=" + taskId, e);
        }
    }

    private String safeTag(String batchTag) {
        String value = batchTag == null ? "unknown" : batchTag.replace(',', '_');
        return value.length() <= 80 ? value : value.substring(0, 80);
    }

    /**
     * 序列化主键位点：复合主键用 | 拼接各列值，供断点恢复时拆回各列参数。
     * v3.32：对值内的 \ 与 | 做转义（\ → \\，| → \|），避免字符串主键包含分隔符时
     * 恢复拆分段数错位（旧格式未转义，值含 | 会误判为旧断点或绑定错位参数）。
     * 时间游标断点（TS|ts|rowid）不含复合主键，不受影响。
     */
    private String serializePk(Object lastPkValue) {
        if (lastPkValue == null) {
            return null;
        }
        if (lastPkValue instanceof Object[]) {
            Object[] arr = (Object[]) lastPkValue;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) sb.append('|');
                sb.append(escapePkValue(arr[i]));
            }
            return sb.toString();
        }
        return encodePkValue(lastPkValue);
    }

    /** v3.32：转义单个主键值中的 \ 与 |（先转义 \ 再转义 |，保证可逆） */
    static String escapePkValue(Object v) {
        String s = v != null ? encodePkValue(v) : "";
        return s.replace("\\", "\\\\").replace("|", "\\|");
    }

    private static String encodePkValue(Object value) {
        if (value instanceof byte[]) {
            return BINARY_CHECKPOINT_PREFIX + java.util.Base64.getUrlEncoder()
                    .withoutPadding().encodeToString((byte[]) value);
        }
        return value.toString();
    }

    /**
     * v3.32：按未转义 | 分割复合主键断点，并还原 \| → |、\\ → \。
     * 兼容旧格式：旧断点值不含 \ 与 | 时，行为与 split("\\|", -1) 完全一致。
     * 供 BatchReader/MigrationExecutor 恢复复合主键断点复用，避免各处理点口径漂移。
     */
    public static String[] splitPkValues(String s) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '|') {
                cur.append('|');
                i += 2;
            } else if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '\\') {
                cur.append('\\');
                i += 2;
            } else if (c == '|') {
                parts.add(cur.toString());
                cur.setLength(0);
                i++;
            } else {
                cur.append(c);
                i++;
            }
        }
        parts.add(cur.toString());
        return parts.toArray(new String[0]);
    }

    /**
     * 加载位点信息（优先内存，其次数据库）
     *
     * 场景：
     * - 运行中暂停后恢复 → 内存中有位点，直接返回
     * - 服务重启后恢复 → 内存为空，从 DB 加载
     *
     * @param taskId 任务 ID
     * @return 位点信息，不存在时返回 null（表示从头开始）
     */
    public CheckpointInfo loadCheckpoint(Long taskId) {
        // 1. 优先从内存读取
        CheckpointInfo memInfo = checkpointStore.get(taskId);
        if (memInfo != null) {
            validateCheckpoint(taskId, memInfo.getLastPkValue(), memInfo.getMigratedRows(), true);
            return memInfo;
        }

        // 2. 内存没有，尝试从数据库恢复（服务重启场景）。读取异常与
        // 本地一致性校验必须分开处理，避免把 Mapper 的 IllegalStateException
        // 原样泄漏为含义不清的错误，也绝不能把它降级成“没有断点”。
        MigrationTask task;
        try {
            task = taskMapper.selectById(taskId);
        } catch (RuntimeException e) {
            throw new IllegalStateException("无法从管理库读取断点，拒绝按无断点任务从头执行: taskId="
                    + taskId, e);
        }
        if (task == null) {
            return null;
        }
        boolean hasCursorState = task.getLastPkValue() != null || task.getCheckpointTime() != null;
        // COMPLETED keeps migrated_rows as a final statistic, not as a replay cursor.
        // Any residual cursor fields on a completed task remain visible and are
        // validated as an inconsistency instead of being silently ignored.
        if (!hasCursorState && Integer.valueOf(3).equals(task.getStatus())) {
            return null;
        }
        boolean hasAnyCheckpointState = hasCursorState
                || (task.getMigratedRows() != null && task.getMigratedRows() > 0L);
        if (hasAnyCheckpointState) {
            long migratedRows = task.getMigratedRows() == null ? 0L : task.getMigratedRows();
            validateCheckpoint(taskId, task.getLastPkValue(), migratedRows, false);
            CheckpointInfo dbInfo = CheckpointInfo.builder()
                    .taskId(taskId)
                    .lastPkValue(task.getLastPkValue())
                    .migratedRows(migratedRows)
                    .updateTime(task.getCheckpointTime() != null
                            ? java.sql.Timestamp.valueOf(task.getCheckpointTime()).getTime()
                            : System.currentTimeMillis())
                    .build();
            // 回填到内存，后续读取更快
            checkpointStore.put(taskId, dbInfo);
            log.info("从数据库恢复断点位点: taskId={}, lastPk={}, migratedRows={}",
                    taskId, dbInfo.getLastPkValue(), dbInfo.getMigratedRows());
            return dbInfo;
        }

        return null;
    }

    private void validateCheckpoint(Long taskId, Object lastPkValue, long migratedRows,
                                    boolean inMemory) {
        if (lastPkValue == null || migratedRows <= 0L) {
            throw new IllegalStateException((inMemory ? "内存" : "管理库")
                    + "断点状态不完整，拒绝从头执行: taskId=" + taskId
                    + ", lastPk=" + lastPkValue + ", migratedRows=" + migratedRows);
        }
    }

    /**
     * 清除位点（迁移成功完成后调用，同时清除内存和数据库）
     */
    @Transactional(rollbackFor = Exception.class)
    public void clearCheckpoint(Long taskId) {
        assertNoUnresolvedState(taskId);
        // 清除数据库中的断点信息：必须用条件更新显式 SET NULL，
        // updateById 会跳过 null 字段，导致旧断点残留（已完成任务误报可续传）
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .and(w -> w.isNull(MigrationTask::getFailureCode)
                        .or().notIn(MigrationTask::getFailureCode, UNRESOLVED_FAILURE_CODES))
                .notInSql(MigrationTask::getId,
                        "SELECT task_id FROM t_migration_shard_ckpt WHERE status = 3")
                .set(MigrationTask::getMigratedRows, 0L)
                .set(MigrationTask::getLastPkValue, null)
                .set(MigrationTask::getCheckpointTime, null));
        if (updated != 1) {
            assertNoUnresolvedState(taskId);
            MigrationTask current = taskMapper.selectById(taskId);
            boolean alreadyClear = current != null
                    && !hasUnresolvedFailureCode(current.getFailureCode())
                    && (current.getMigratedRows() == null || current.getMigratedRows() == 0L)
                    && current.getLastPkValue() == null
                    && current.getCheckpointTime() == null;
            if (!alreadyClear) {
                throw new IllegalStateException("无法清除断点：任务不存在或断点仍未清除: taskId=" + taskId);
            }
        }
        shardCkptMapper.delete(new LambdaQueryWrapper<MigrationShardCkpt>()
                .eq(MigrationShardCkpt::getTaskId, taskId)
                .and(w -> w.isNull(MigrationShardCkpt::getStatus)
                        .or().ne(MigrationShardCkpt::getStatus, 3)));
        assertNoUnresolvedState(taskId);
        checkpointStore.remove(taskId);

        log.info("断点位点已清除: taskId={}", taskId);
    }

    /**
     * Makes completion and checkpoint removal one management-database transaction.
     * A task can never become COMPLETED while a stale replay cursor remains.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean completeTaskAndClearCheckpoint(Long taskId, long migratedRows,
                                                   long totalRows, LocalDateTime endTime)
            throws CommitOutcomeUnknownException {
        long unfinishedShards = countUnfinishedShards(taskId);
        if (unfinishedShards > 0L) {
            throw new CommitOutcomeUnknownException(
                    "任务仍有未完成或待确认的分片断点，禁止标记完成: taskId=" + taskId,
                    new IllegalStateException("unfinishedShards=" + unfinishedShards));
        }
        int completed;
        try {
            completed = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .eq(MigrationTask::getStatus, 2)
                    .isNull(MigrationTask::getFailureCode)
                    .notInSql(MigrationTask::getId,
                            "SELECT task_id FROM t_migration_shard_ckpt "
                                    + "WHERE status IS NULL OR status <> 2")
                    .set(MigrationTask::getStatus, 3)
                    .set(MigrationTask::getEndTime, endTime)
                    .set(MigrationTask::getMigratedRows, migratedRows)
                    .set(MigrationTask::getTotalRows, totalRows)
                    .set(MigrationTask::getLastPkValue, null)
                    .set(MigrationTask::getCheckpointTime, null)
                    .set(MigrationTask::getFailureCode, null)
                    .set(MigrationTask::getFailureArgs, null)
                    .set(MigrationTask::getLastError, null));
        } catch (RuntimeException e) {
            throw new CommitOutcomeUnknownException(
                    "无法确认任务完成状态，禁止自动重试: taskId=" + taskId, e);
        }
        if (completed != 1) {
            if (countUnfinishedShards(taskId) > 0L) {
                throw new CommitOutcomeUnknownException(
                        "任务完成状态竞争期间出现未完成分片，禁止自动重试: taskId=" + taskId,
                        new IllegalStateException("unfinished shard checkpoint"));
            }
            return false;
        }
        try {
            shardCkptMapper.delete(new LambdaQueryWrapper<MigrationShardCkpt>()
                    .eq(MigrationShardCkpt::getTaskId, taskId));
        } catch (RuntimeException e) {
            throw new CommitOutcomeUnknownException(
                    "任务完成状态已更新但分片断点清理失败，禁止自动重试: taskId=" + taskId, e);
        }
        checkpointStore.remove(taskId);
        return true;
    }

    private long countUnfinishedShards(Long taskId) throws CommitOutcomeUnknownException {
        try {
            Long count = shardCkptMapper.selectCount(new LambdaQueryWrapper<MigrationShardCkpt>()
                    .eq(MigrationShardCkpt::getTaskId, taskId)
                    .and(w -> w.isNull(MigrationShardCkpt::getStatus)
                            .or().ne(MigrationShardCkpt::getStatus, 2)));
            return count == null ? 0L : count;
        } catch (RuntimeException e) {
            throw new CommitOutcomeUnknownException(
                    "无法核对分片断点完成状态，禁止自动重试: taskId=" + taskId, e);
        }
    }

    /**
     * 检查是否存在可恢复的位点
     */
    public boolean hasCheckpoint(Long taskId) {
        return loadCheckpoint(taskId) != null;
    }

    /**
     * 位点信息
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CheckpointInfo {
        /** 任务 ID */
        private Long taskId;
        /** 最后成功迁移的主键值（支持多种类型：Long/String/Date 等） */
        private Object lastPkValue;
        /** 已迁移行数 */
        private long migratedRows;
        /** 位点更新时间戳 */
        private long updateTime;
    }
}
