package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationShardCkpt;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only, explicit allowlist. Never serialize entities, raw JDBC errors, credentials or row keys. */
@Service
public class TaskDiagnosticsService {
    private final MigrationProjectMapper projects;
    private final DataSourceMapper sources;
    private final MigrationShardCkptMapper shards;
    private final TaskPhaseService phases;
    private final com.sqlmanager.service.validation.ValidationRepairGuard repairs;

    public TaskDiagnosticsService(MigrationProjectMapper projects, DataSourceMapper sources,
                                  MigrationShardCkptMapper shards, TaskPhaseService phases,
                                  com.sqlmanager.service.validation.ValidationRepairGuard repairs) {
        this.projects = projects; this.sources = sources; this.shards = shards; this.phases = phases;
        this.repairs = repairs;
    }

    public Map<String, Object> snapshot(MigrationTask task) {
        MigrationProject project = projects.selectById(task.getProjectId());
        DataSource source = project == null ? null : sources.selectById(project.getSrcSourceId());
        DataSource target = project == null ? null : sources.selectById(project.getDestSourceId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("formatVersion", 1); result.put("capturedAt", LocalDateTime.now());
        result.put("consistency", "MANAGEMENT_RECORDS_NO_TARGET_QUERY");
        result.put("taskId", task.getId()); result.put("projectId", task.getProjectId());
        result.put("executionGeneration", task.getExecutionGeneration()); result.put("status", task.getStatus());
        result.put("source", endpoint(source, task.getSrcSchema(), task.getSrcTable()));
        result.put("target", endpoint(target, task.getDestSchema(), task.getDestTable()));
        result.put("migratedRows", task.getMigratedRows()); result.put("totalRows", task.getTotalRows());
        Map<String, Object> main = new LinkedHashMap<>();
        main.put("checkpoint", keyEvidence(task.getLastPkValue())); main.put("checkpointTime", task.getCheckpointTime());
        String code = task.getFailureCode();
        List<String> reasons = new ArrayList<>();
        if (CheckpointManager.hasUnresolvedFailureCode(code)) reasons.add(code.startsWith("task.") ? code.substring(5) : code);
        main.put("commitIntent", CheckpointManager.COMMIT_PENDING_CODE.equals(code)
                || ("task." + CheckpointManager.COMMIT_PENDING_CODE).equals(code));
        main.put("protectionCode", reasons.isEmpty() ? null : reasons.get(0));
        // The main intent contains only an engine-authored batch tag and a row count. Raw args stay private.
        Map<String, Object> intent = new LinkedHashMap<>();
        String args = task.getFailureArgs();
        if (main.get("commitIntent").equals(Boolean.TRUE) && args != null
                && args.matches("batch=[A-Za-z0-9_.-]{1,120},nextMigratedRows=[0-9]{1,18}")) {
            int delimiter = args.indexOf(",nextMigratedRows=");
            intent.put("batchTag", args.substring(6, delimiter));
            intent.put("nextMigratedRows", Long.valueOf(args.substring(delimiter + 18)));
        }
        main.put("intent", intent); result.put("main", main);
        List<Map<String, Object>> shardViews = new ArrayList<>();
        List<MigrationShardCkpt> rows = shards.selectList(new LambdaQueryWrapper<MigrationShardCkpt>()
                .eq(MigrationShardCkpt::getTaskId, task.getId()).orderByAsc(MigrationShardCkpt::getShardNo));
        if (rows == null) throw new IllegalStateException("Shard diagnostic read was not confirmed");
        for (MigrationShardCkpt shard : rows) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("shardNo", shard.getShardNo()); view.put("status", shard.getStatus());
            view.put("migratedRows", shard.getMigratedRows()); view.put("updatedAt", shard.getUpdateTime());
            view.put("lowerBound", keyEvidence(shard.getLoKey())); view.put("upperBound", keyEvidence(shard.getHiKey()));
            view.put("checkpoint", keyEvidence(shard.getLastPkValue()));
            boolean pending = Integer.valueOf(3).equals(shard.getStatus()); view.put("commitIntent", pending);
            if (pending && !reasons.contains("shardCommitPending")) reasons.add("shardCommitPending");
            shardViews.add(view);
        }
        List<Map<String, Object>> repairViews = repairs.diagnostics(task.getId());
        if (repairViews == null) throw new IllegalStateException("Repair diagnostic read was not confirmed");
        result.put("repairs", repairViews);
        for (Map<String, Object> repair : repairViews) {
            if (Arrays.asList("APPLYING", "COMMITTING", "VERIFYING", "UNKNOWN").contains(repair.get("status"))) {
                if (!reasons.contains("validationRepairUnresolved")) reasons.add("validationRepairUnresolved");
            }
        }
        result.put("shards", shardViews); result.put("protectionReasons", reasons);
        result.put("requiresManualReconciliation", !reasons.isEmpty());
        result.put("phases", phases.view(task.getId(), task.getExecutionGeneration()));
        result.put("reconciliationSteps", Arrays.asList("VERIFY_TASK_GENERATION_AND_ENDPOINTS", "PRESERVE_MAIN_AND_SHARD_COMMIT_INTENTS",
                "COMPARE_TARGET_KEYS_AND_ROW_COUNTS_WITH_SOURCE_SCOPE", "CONFIRM_TARGET_TRANSACTION_OUTCOME", "RECONCILE_OFFLINE_BEFORE_RETRY"));
        return result;
    }

    private static Map<String, Object> endpoint(DataSource source, String schema, String table) {
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("dataSourceId", source == null ? null : source.getId());
        endpoint.put("dbType", source == null ? null : source.getDbType());
        endpoint.put("schema", schema); endpoint.put("table", table);
        return endpoint;
    }

    private static Map<String, Object> keyEvidence(String value) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("present", value != null);
        if (value != null) {
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
                StringBuilder text = new StringBuilder();
                for (byte part : hash) text.append(String.format(java.util.Locale.ROOT, "%02x", part & 255));
                evidence.put("sha256", text.toString());
            } catch (java.security.NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException("SHA-256 unavailable", unavailable);
            }
        }
        return evidence;
    }
}
