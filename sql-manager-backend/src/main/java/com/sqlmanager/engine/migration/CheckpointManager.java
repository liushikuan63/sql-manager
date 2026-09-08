package com.sqlmanager.engine.migration;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationTaskMapper;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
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

    /** 内存位点存储（运行期间快速读取） */
    private final Map<Long, CheckpointInfo> checkpointStore = new ConcurrentHashMap<>();

    @Resource
    private MigrationTaskMapper taskMapper;

    /**
     * 保存位点信息（双层写入：内存 + 数据库）
     *
     * @param taskId       任务 ID
     * @param lastPkValue  最后成功迁移记录的主键值（复合主键为 Object[]，无主键降级时为偏移量）
     * @param migratedRows 已迁移总行数
     */
    public void saveCheckpoint(Long taskId, Object lastPkValue, long migratedRows) {
        // 1. 写入内存
        CheckpointInfo info = CheckpointInfo.builder()
                .taskId(taskId)
                .lastPkValue(lastPkValue)
                .migratedRows(migratedRows)
                .updateTime(System.currentTimeMillis())
                .build();
        checkpointStore.put(taskId, info);

        // 2. 持久化到数据库（保证服务重启后可恢复）
        try {
            MigrationTask task = new MigrationTask();
            task.setId(taskId);
            task.setMigratedRows(migratedRows);
            task.setLastPkValue(serializePk(lastPkValue));
            task.setCheckpointTime(LocalDateTime.now());
            taskMapper.updateById(task);
        } catch (Exception e) {
            log.warn("断点持久化到数据库失败: taskId={}, 内存位点仍可用", taskId, e);
        }

        log.debug("断点位点更新: taskId={}, lastPk={}, migratedRows={}", taskId, serializePk(lastPkValue), migratedRows);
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
        return lastPkValue.toString();
    }

    /** v3.32：转义单个主键值中的 \ 与 |（先转义 \ 再转义 |，保证可逆） */
    static String escapePkValue(Object v) {
        String s = v != null ? v.toString() : "";
        return s.replace("\\", "\\\\").replace("|", "\\|");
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
            return memInfo;
        }

        // 2. 内存没有，尝试从数据库恢复（服务重启场景）
        try {
            MigrationTask task = taskMapper.selectById(taskId);
            if (task != null && task.getLastPkValue() != null && task.getMigratedRows() != null && task.getMigratedRows() > 0) {
                CheckpointInfo dbInfo = CheckpointInfo.builder()
                        .taskId(taskId)
                        .lastPkValue(task.getLastPkValue())
                        .migratedRows(task.getMigratedRows())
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
        } catch (Exception e) {
            log.warn("从数据库加载断点失败: taskId={}", taskId, e);
        }

        return null;
    }

    /**
     * 清除位点（迁移成功完成后调用，同时清除内存和数据库）
     */
    public void clearCheckpoint(Long taskId) {
        checkpointStore.remove(taskId);

        // 清除数据库中的断点信息：必须用条件更新显式 SET NULL，
        // updateById 会跳过 null 字段，导致旧断点残留（已完成任务误报可续传）
        try {
            taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .set(MigrationTask::getLastPkValue, null)
                    .set(MigrationTask::getCheckpointTime, null));
        } catch (Exception e) {
            log.warn("清除数据库断点失败: taskId={}", taskId, e);
        }

        log.info("断点位点已清除: taskId={}", taskId);
    }

    /**
     * 检查是否存在可恢复的位点
     */
    public boolean hasCheckpoint(Long taskId) {
        if (checkpointStore.containsKey(taskId)) {
            return true;
        }
        // 检查数据库
        try {
            MigrationTask task = taskMapper.selectById(taskId);
            return task != null && task.getLastPkValue() != null && task.getMigratedRows() != null && task.getMigratedRows() > 0;
        } catch (Exception e) {
            return false;
        }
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
