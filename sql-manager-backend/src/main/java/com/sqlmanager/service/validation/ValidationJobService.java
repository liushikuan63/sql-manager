package com.sqlmanager.service.validation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.validation.*;
import com.sqlmanager.entity.*;
import com.sqlmanager.mapper.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Single-instance, bounded validation jobs. The report row is the durable job record.
 * JSON equality in every update is a portable CAS: cancellation cannot be overwritten by a stale worker.
 * No source/target transaction is represented as an atomic shared snapshot. */
@Slf4j
@Service
public class ValidationJobService {
    @Autowired private com.sqlmanager.config.RuntimeExecutionGate executionGate;
    @Autowired private MigrationTaskMapper taskMapper;
    @Autowired private MigrationProjectMapper projectMapper;
    @Autowired private DataSourceMapper sourceMapper;
    @Autowired private ValidationReportMapper reportMapper;
    @Autowired private JdbcConnectionFactory connections;
    @Autowired private MetadataExtractorFactory metadata;
    @Autowired private ObjectMapper json;
    @Autowired private RowCountValidator rowCount;
    @Autowired private PrimaryKeyHashValidator keySet;
    @Autowired private SamplingValidator sample;
    @Autowired private com.sqlmanager.service.TaskPhaseService taskPhases;
    @Autowired private ValidationRepairGuard repairGuard;
    @Value("${validation.worker-count:2}") private int workerCount = 2;
    @Value("${validation.queue-capacity:16}") private int queueCapacity = 16;
    @Value("${validation.query-timeout-seconds:60}") private int queryTimeoutSeconds = 60;
    @Value("${validation.job-timeout-ms:300000}") private long jobTimeoutMs = 300000;
    @Value("${validation.sync-wait-timeout-ms:30000}") private long syncWaitTimeoutMs = 30000;

    private final ConcurrentMap<Long, Job> byTask = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Job> byReport = new ConcurrentHashMap<>();
    private ThreadPoolExecutor workers;
    private ThreadPoolExecutor cancellations;
    private ScheduledExecutorService deadlineScanner;
    private LongSupplier nanoTime = System::nanoTime;
    private volatile boolean accepting;

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(20)
    public synchronized void initialize() {
        if (workers != null) return;
        try {
        executionGate.assertOwnershipHeld();
        if (workerCount < 1 || workerCount > 8 || queueCapacity < 1 || queueCapacity > 100
                || queryTimeoutSeconds < 1 || jobTimeoutMs < 1 || syncWaitTimeoutMs < 1) {
            throw new IllegalStateException("Invalid bounded validation executor configuration");
        }
        // Only result=0 belongs to unfinished jobs. Recovery must succeed before accepting new work.
        List<ValidationReport> unfinished = reportMapper.selectList(new LambdaQueryWrapper<ValidationReport>()
                .eq(ValidationReport::getResult, 0));
        for (ValidationReport record : unfinished) {
            ValidationEnvelope envelope = readEnvelope(record);
            if (envelope == null) envelope = new ValidationEnvelope();
            envelope.setStatus("INTERRUPTED"); envelope.setErrorKey("validation.interrupted");
            envelope.setFinishedAt(LocalDateTime.now().toString());
            if (!persist(record, envelope, 3, null)) throw new IllegalStateException("Validation recovery CAS failed");
        }
        workers = new ThreadPoolExecutor(workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), daemonFactory("validation-worker"), new ThreadPoolExecutor.AbortPolicy());
        cancellations = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(workerCount + queueCapacity), daemonFactory("validation-cancel"), new ThreadPoolExecutor.AbortPolicy());
        deadlineScanner = Executors.newSingleThreadScheduledExecutor(daemonFactory("validation-deadline"));
        accepting = true;
        deadlineScanner.scheduleWithFixedDelay(() -> {
            for (Job job : byReport.values()) {
                if (job.control.expired() && job.control.cancellationKey() == null) requestCancellation(job, "validation.timeout");
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
        executionGate.assertOwnershipHeld();
        executionGate.complete(com.sqlmanager.config.RuntimeExecutionGate.Stage.VALIDATION_RECOVERY_COMPLETE);
        } catch (RuntimeException failure) {
            accepting = false;
            executionGate.failClosed("VALIDATION_RECOVERY_FAILED");
            shutdown();
            throw failure;
        }
    }

    public Result<?> submit(Long taskId, Map<String, Object> params) {
        if (!executionGate.isReady()) return failure(503, "validation.serviceUnavailable", null);
        MigrationTask observed = taskMapper.selectById(taskId);
        if (observed == null) return Result.fail(404, "任务不存在");
        MigrationProject project = projectMapper.selectById(observed.getProjectId());
        DataSource target = project == null ? null : sourceMapper.selectById(project.getDestSourceId());
        if (target == null) return failure(422, "validation.unsupportedScope", null);
        com.sqlmanager.service.DestinationIdentityGuard.Lease lease = com.sqlmanager.service.DestinationIdentityGuard.tryAcquire(target);
        if (lease == null) return failure(409, "validation.targetBusy", null);
        try (com.sqlmanager.service.DestinationIdentityGuard.Lease ignored = lease) {
            repairGuard.assertTaskSafe(taskId);
            return submitLocked(taskId, params);
        } catch (ValidationRepairException protectedRepair) {
            return failure(protectedRepair.getStatus(), protectedRepair.getMessageKey(), null);
        }
    }

    public boolean hasActiveJobs(Set<Long> taskIds) {
        for (Long taskId : taskIds) if (byTask.containsKey(taskId)) return true;
        return false;
    }

    private Result<?> submitLocked(Long taskId, Map<String, Object> params) {
        if (!executionGate.isReady()) return failure(503, "validation.serviceUnavailable", null);
        Request request;
        try { request = Request.parse(params); }
        catch (ValidationScopeException invalid) { return failure(400, invalid.getMessageKey(), null); }
        if (!accepting) return failure(503, "validation.serviceUnavailable", null);
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) return Result.fail(404, "任务不存在");
        if (!Integer.valueOf(3).equals(task.getStatus())) return Result.fail(400, "只有已完成的任务才能发起校验");
        MigrationProject project = projectMapper.selectById(task.getProjectId());
        if (project == null) return failure(422, "validation.unsupportedScope", null);
        DataSource source = sourceMapper.selectById(project.getSrcSourceId());
        DataSource target = sourceMapper.selectById(project.getDestSourceId());
        if (source == null || target == null) return failure(422, "validation.unsupportedScope", null);
        MigrationTask snapshot = json.convertValue(task, MigrationTask.class);
        ValidationEnvelope envelope = envelope(snapshot, source, target, request);
        String predicate;
        try {
            if (Integer.valueOf(1).equals(task.getMigrateMode())) throw new ValidationScopeException("validation.unsupportedScope");
            predicate = ValidationQueryScope.sourcePredicate(snapshot, source.getDbType());
        } catch (ValidationScopeException unsupported) { return failure(422, unsupported.getMessageKey(), null); }

        ValidationReport record = new ValidationReport();
        record.setTaskId(taskId); record.setCheckType(request.checkType); record.setResult(0);
        record.setCreateTime(LocalDateTime.now());
        try { record.setDiffDetail(writeEnvelope(envelope)); }
        catch (ValidationScopeException oversized) { return failure(422, oversized.getMessageKey(), null); }
        Job job = new Job(record, envelope, snapshot, source, target, predicate, request,
                new ValidationControl(jobTimeoutMs, queryTimeoutSeconds, nanoTime));
        Job existing = byTask.putIfAbsent(taskId, job);
        if (existing != null) return failure(409, "validation.alreadyRunning", view(existing.record));
        try {
            if (reportMapper.insert(record) != 1 || record.getId() == null) throw new IllegalStateException("Job insertion not confirmed");
        } catch (Exception failure) {
            byTask.remove(taskId, job);
            log.error("保存校验任务失败: taskId={}", taskId, failure);
            return failure(500, "validation.executionFailed", null);
        }
        byReport.put(record.getId(), job);
        try { taskPhases.record(taskId, snapshot.getExecutionGeneration(), "VALIDATION", "PENDING", null, record.getId()); }
        catch (RuntimeException phaseFailure) {
            synchronized (job) { finish(job, "FAILED", "validation.executionFailed", null); }
            if (job.releaseAllowed) release(job);
            return failure(503, "validation.serviceUnavailable", view(record));
        }
        job.work = new FutureTask<>(() -> { run(job); return null; });
        try { workers.execute(job.work); }
        catch (RejectedExecutionException full) {
            synchronized (job) { finish(job, "REJECTED", "validation.queueFull", null); }
            if (job.releaseAllowed) release(job);
            return failure(503, "validation.queueFull", view(record));
        }
        if (request.async) {
            synchronized (job) {
                ValidationReportView current = view(record);
                return Integer.valueOf(3).equals(record.getResult())
                        ? failure(failureCode(current.getStatus()), current.getErrorKey(), current)
                        : Result.localizedSuccess(current, "校验任务已受理", "validation.accepted");
            }
        }
        try {
            ValidationReportView completed = job.completion.get(syncWaitTimeoutMs, TimeUnit.MILLISECONDS);
            return legacyResponse(completed);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failure(408, "validation.waitTimeout", legacyData(view(record)));
        } catch (ExecutionException executionFailed) {
            return failure(500, "validation.executionFailed", legacyData(view(record)));
        } catch (TimeoutException waiting) {
            return failure(408, "validation.waitTimeout", legacyData(view(record)));
        }
    }

    private void run(Job job) {
        Connection rawSource = null;
        Connection rawTarget = null;
        ValidationExecutor.ValidationResult result = null;
        String failureKey = null;
        String failureStatus = "FAILED";
        job.thread = Thread.currentThread();
        try {
            executionGate.assertOwnershipHeld();
            synchronized (job) {
                job.control.check();
                job.envelope.setStatus("RUNNING"); job.envelope.setStartedAt(LocalDateTime.now().toString());
                if (!persist(job.record, job.envelope, 0, null)) throw new IllegalStateException("Job ownership changed");
                taskPhases.record(job.task.getId(), job.task.getExecutionGeneration(), "VALIDATION", "RUNNING", null, job.record.getId());
            }
            MigrationTask current = taskMapper.selectById(job.task.getId());
            if (current == null || !Integer.valueOf(3).equals(current.getStatus()) || !sameTaskScope(current, job.task)) {
                throw new ValidationScopeException("validation.taskChanged");
            }
            rawSource = connections.getConnection(job.source);
            job.control.check();
            rawTarget = connections.getConnection(job.target);
            Connection source = job.control.wrap(rawSource, cancellations);
            Connection target = job.control.wrap(rawTarget, cancellations);
            ValidationExecutor.ValidationContext context = ValidationExecutor.ValidationContext.builder()
                    .taskId(job.task.getId()).sourceConnection(source).targetConnection(target)
                    .srcDbType(job.source.getDbType()).destDbType(job.target.getDbType())
                    .srcSchema(job.task.getSrcSchema()).srcTable(job.task.getSrcTable())
                    .destSchema(job.task.getDestSchema()).destTable(job.task.getDestTable())
                    .sourcePredicate(job.predicate).sampleSize(job.request.sampleSize).shardSize(job.request.shardSize).build();
            if (job.request.checkType != 1) prepareKeyStrategy(job, context);
            result = (job.request.checkType == 1 ? rowCount : job.request.checkType == 2 ? keySet : sample).validate(context);
            job.control.check();
            if (result == null || (result.getResult() != 1 && result.getResult() != 2)) {
                failureKey = result == null || result.getErrorKey() == null ? "validation.executionFailed" : result.getErrorKey();
            }
        } catch (ValidationScopeException unsupported) {
            failureKey = unsupported.getMessageKey(); failureStatus = "UNSUPPORTED";
        } catch (Exception failure) {
            failureKey = "validation.executionFailed";
            log.error("校验任务执行失败: reportId={}", job.record.getId(), failure);
        } finally {
            // Do not release the per-task claim merely because cancellation was requested.
            // The worker reaches this point only after its JDBC calls returned.
            boolean closed = close(rawSource) & close(rawTarget);
            synchronized (job) {
                job.jdbcClosed = closed;
                if (!closed) { failureKey = "validation.executionFailed"; job.releaseAllowed = false; }
                String cancelled = job.control.cancellationKey();
                if (cancelled != null) finish(job, cancellationStatus(cancelled), cancelled, null);
                else finish(job, failureKey == null ? "SUCCEEDED" : failureStatus, failureKey, failureKey == null ? result : null);
            }
            if (job.releaseAllowed) release(job);
            job.thread = null;
            // Clear only this worker's interrupt flag before the thread pool reuses it.
            Thread.interrupted();
        }
    }

    private void prepareKeyStrategy(Job job, ValidationExecutor.ValidationContext context) {
        TableMeta source = metadata.getExtractor(job.source.getDbType()).extractFullTable(
                context.getSourceConnection(), job.task.getSrcSchema(), job.task.getSrcTable());
        TableMeta target = metadata.getExtractor(job.target.getDbType()).extractFullTable(
                context.getTargetConnection(), writeTargetName(job.target, job.task.getDestSchema()),
                writeTargetName(job.target, job.task.getDestTable()));
        if (source == null || source.getPrimaryKey() == null || source.getPrimaryKey().getColumnNames().size() != 1
                || target == null || target.getPrimaryKey() == null || target.getPrimaryKey().getColumnNames().size() != 1
                || !source.getPrimaryKey().getColumnNames().get(0).equalsIgnoreCase(target.getPrimaryKey().getColumnNames().get(0))) {
            throw new ValidationScopeException("validation.unsupportedPrimaryKey");
        }
        context.setPrimaryKeyColumns(new ArrayList<>(source.getPrimaryKey().getColumnNames()));
        // Bind both strategies to the exact objects whose keys the metadata extractors resolved.
        // A case variant of the source key can be an unrelated column on the target.
        if (source.getSchemaName() != null) context.setSrcSchema(source.getSchemaName());
        if (target.getSchemaName() != null) context.setDestSchema(target.getSchemaName());
        if (source.getTableName() != null) context.setSrcTable(source.getTableName());
        if (target.getTableName() != null) context.setDestTable(target.getTableName());
        context.setDestPrimaryKeyColumn(target.getPrimaryKey().getColumnNames().get(0));
        if (job.request.checkType == 3) {
            if (source.getColumns() == null || target.getColumns() == null) throw new ValidationScopeException("validation.unsupportedColumns");
            int[] indexes = SamplingValidator.targetColumnIndexes(context,
                    source.getColumns().stream().map(ColumnMeta::getColumnName).toArray(String[]::new),
                    target.getColumns().stream().map(ColumnMeta::getColumnName).toArray(String[]::new));
            for (int i = 0; i < indexes.length; i++) {
                if (unsupportedValue(source.getColumns().get(i).getJdbcType())
                        || unsupportedValue(target.getColumns().get(indexes[i]).getJdbcType()))
                    throw new ValidationScopeException("validation.unsupportedColumns");
            }
        }
    }

    private boolean unsupportedValue(Integer type) {
        return type == null || type == Types.BLOB || type == Types.CLOB || type == Types.NCLOB
                || type == Types.ARRAY || type == Types.JAVA_OBJECT || type == Types.OTHER || type == Types.SQLXML;
    }

    public Result<?> cancel(Long reportId) {
        Job job = byReport.get(reportId);
        if (job != null) {
            requestCancellation(job, "validation.cancelled");
            synchronized (job) {
                ValidationReportView current = view(job.record);
                return Integer.valueOf(0).equals(current.getResult()) && !"CANCELLING".equals(current.getStatus())
                        ? failure(500, "validation.executionFailed", current) : Result.success(current);
            }
        }
        ValidationReport record = reportMapper.selectById(reportId);
        return record == null ? failure(404, "validation.reportNotFound", null) : Result.success(view(record));
    }

    private void requestCancellation(Job job, String reason) {
        synchronized (job) {
            if (!Integer.valueOf(0).equals(job.record.getResult())) return;
            job.control.requestCancel(reason);
            job.envelope.setStatus("CANCELLING"); job.envelope.setErrorKey(reason);
            try { persist(job.record, job.envelope, 0, null); }
            catch (RuntimeException failure) { log.error("保存校验取消意图失败: reportId={}", job.record.getId(), failure); }
            if (job.work != null && workers.remove(job.work)) {
                finish(job, cancellationStatus(reason), reason, null);
                if (job.releaseAllowed) release(job);
                return;
            }
            // A prior terminal acknowledgement exhausted its bounded retries. JDBC has
            // already returned; a later explicit cancel is an operator recovery attempt.
            if (job.thread == null && job.completion.isDone()) {
                finish(job, cancellationStatus(reason), reason, null);
                if (job.releaseAllowed) release(job);
                return;
            }
            Thread thread = job.thread;
            if (thread != null) thread.interrupt();
            try { cancellations.execute(job.control::cancelStatements); }
            catch (RejectedExecutionException busy) { /* Statement and network deadlines remain installed. */ }
        }
    }

    private void finish(Job job, String status, String key, ValidationExecutor.ValidationResult result) {
        job.envelope.setStatus(status); job.envelope.setErrorKey(key); job.envelope.setFinishedAt(LocalDateTime.now().toString());
        job.envelope.setDetails(result == null || result.getDetails() == null ? Collections.emptyList() : result.getDetails());
        job.envelope.getCoverage().put("detailsTruncated", result != null && result.isDetailsTruncated());
        job.envelope.getCoverage().put("sampledRows", result == null ? null : result.getSampledRows());
        job.record.setDurationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - job.createdNanos));
        RuntimeException lastFailure = new IllegalStateException("Validation terminal state was not confirmed");
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (persist(job.record, job.envelope, result == null ? 3 : result.getResult(), result)) {
                    recordValidationPhase(job);
                    job.releaseAllowed = job.jdbcClosed;
                    job.completion.complete(view(job.record));
                    return;
                }
            } catch (RuntimeException failure) {
                lastFailure = failure;
            }
            try {
                ValidationReport observed = reportMapper.selectById(job.record.getId());
                if (observed != null && observed.getResult() != null && observed.getResult() != 0) {
                    // An UPDATE can commit and still lose its acknowledgement. Never replay
                    // it blindly, and never overwrite an independently confirmed terminal row.
                    job.record = observed;
                    recordValidationPhase(job);
                    job.releaseAllowed = job.jdbcClosed;
                    job.completion.complete(view(observed));
                    return;
                }
                if (observed != null) {
                    ValidationEnvelope persisted = readEnvelope(observed);
                    if (persisted == null || !sameScope(persisted.getScope(), job.envelope.getScope())) break;
                    if ("CANCELLING".equals(persisted.getStatus())) {
                        String reason = persisted.getErrorKey() == null ? "validation.cancelled" : persisted.getErrorKey();
                        job.control.requestCancel(reason);
                        job.envelope.setStatus(cancellationStatus(reason)); job.envelope.setErrorKey(reason);
                        job.envelope.setDetails(Collections.emptyList()); result = null;
                    }
                    observed.setDurationMs(job.record.getDurationMs());
                    job.record = observed;
                }
            } catch (RuntimeException readFailure) { lastFailure = readFailure; }
        }
        // Persistent unknown state is fail-closed: keep the task claim. An explicit
        // cancel can reconcile it after the management DB recovers, or startup recovery
        // will mark the durable result=0 row INTERRUPTED after the old process exits.
        job.releaseAllowed = false;
        log.error("无法确认校验终态，保留任务互斥: reportId={}", job.record.getId(), lastFailure);
        job.completion.completeExceptionally(lastFailure);
    }

    private void recordValidationPhase(Job job) {
        ValidationReportView observed = view(job.record);
        String state = "SUCCEEDED".equals(observed.getStatus()) ? "SUCCEEDED"
                : "INTERRUPTED".equals(observed.getStatus()) || "CANCELLED".equals(observed.getStatus()) ? "INTERRUPTED" : "FAILED";
        taskPhases.record(job.task.getId(), job.task.getExecutionGeneration(), "VALIDATION", state,
                "SUCCEEDED".equals(state) ? null : "VALIDATION_" + state, job.record.getId());
    }

    private boolean persist(ValidationReport record, ValidationEnvelope envelope, int conclusion,
                            ValidationExecutor.ValidationResult result) {
        executionGate.assertOwnershipHeld();
        String encoded = writeEnvelope(envelope);
        LambdaUpdateWrapper<ValidationReport> update = new LambdaUpdateWrapper<ValidationReport>()
                .eq(ValidationReport::getId, record.getId()).eq(ValidationReport::getResult, record.getResult());
        if (record.getDiffDetail() == null) update.isNull(ValidationReport::getDiffDetail);
        else update.eq(ValidationReport::getDiffDetail, record.getDiffDetail());
        update.set(ValidationReport::getResult, conclusion).set(ValidationReport::getDiffDetail, encoded)
                .set(ValidationReport::getSrcCount, result == null ? null : result.getSrcCount())
                .set(ValidationReport::getDestCount, result == null ? null : result.getDestCount())
                .set(ValidationReport::getDiffCount, result == null ? null : result.getDiffCount())
                .set(ValidationReport::getDurationMs, record.getDurationMs());
        if (reportMapper.update(null, update) != 1) return false;
        record.setResult(conclusion); record.setDiffDetail(encoded);
        record.setSrcCount(result == null ? null : result.getSrcCount());
        record.setDestCount(result == null ? null : result.getDestCount());
        record.setDiffCount(result == null ? null : result.getDiffCount());
        return true;
    }

    public ValidationReportView detail(Long reportId) {
        ValidationReport record = reportMapper.selectById(reportId); return record == null ? null : view(record);
    }

    public ValidationReportView latest(Long taskId) {
        ValidationReport record = reportMapper.selectOne(new LambdaQueryWrapper<ValidationReport>()
                .eq(ValidationReport::getTaskId, taskId).orderByDesc(ValidationReport::getCreateTime)
                .orderByDesc(ValidationReport::getId).last("LIMIT 1"));
        return record == null ? null : view(record);
    }

    public Map<String, Object> history(Long taskId, int page, int size) {
        Page<ValidationReport> rows = reportMapper.selectPage(new Page<>(Math.max(1, page), Math.max(1, Math.min(100, size))),
                new LambdaQueryWrapper<ValidationReport>().eq(ValidationReport::getTaskId, taskId)
                        .orderByDesc(ValidationReport::getCreateTime).orderByDesc(ValidationReport::getId));
        List<ValidationReportView> records = new ArrayList<>();
        for (ValidationReport record : rows.getRecords()) records.add(view(record));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("records", records); data.put("total", rows.getTotal()); data.put("current", rows.getCurrent()); data.put("size", rows.getSize());
        return data;
    }

    public ValidationReportView view(ValidationReport record) {
        ValidationReportView view = new ValidationReportView();
        view.setId(record.getId()); view.setReportId(record.getId()); view.setJobId(record.getId()); view.setTaskId(record.getTaskId());
        view.setCheckType(record.getCheckType()); view.setResult(record.getResult()); view.setCreateTime(record.getCreateTime());
        view.setDurationMs(record.getDurationMs()); view.setDiffDetail(record.getDiffDetail());
        boolean compared = Integer.valueOf(1).equals(record.getResult()) || Integer.valueOf(2).equals(record.getResult());
        if (compared) { view.setSrcCount(record.getSrcCount()); view.setDestCount(record.getDestCount()); view.setDiffCount(record.getDiffCount()); }
        ValidationEnvelope envelope = readEnvelope(record);
        view.setLegacy(envelope == null);
        if (envelope != null) {
            view.setStatus(envelope.getStatus()); view.setScope(envelope.getScope()); view.setCoverage(envelope.getCoverage());
            view.setDetails(envelope.getDetails()); view.setErrorKey(envelope.getErrorKey());
            view.setStartedAt(envelope.getStartedAt()); view.setFinishedAt(envelope.getFinishedAt());
        } else {
            view.setStatus(compared ? "SUCCEEDED" : Integer.valueOf(3).equals(record.getResult()) ? "FAILED" : "UNKNOWN");
            view.setScope(Collections.singletonMap("consistency", "LEGACY_UNKNOWN")); view.setCoverage(Collections.emptyMap());
            view.setDetails(Collections.emptyList());
            if (record.getDiffDetail() != null && record.getDiffDetail().trim().startsWith("[")) {
                try { view.setDetails(json.readValue(record.getDiffDetail(), new TypeReference<List<Map<String, Object>>>() { })); }
                catch (Exception invalid) { /* Original diffDetail remains available to legacy consumers. */ }
            }
            if (Integer.valueOf(3).equals(record.getResult())) view.setErrorKey("validation.executionFailed");
        }
        return view;
    }

    static String writeTargetName(DataSource target, String name) {
        // 与 BatchWriter 共用方言规则，包括 KINGBASE 保留大小写的例外。
        String quoted = SqlDialectUtil.quoteIdentifier(name, target.getDbType());
        if (quoted == null || quoted.isEmpty()) return quoted;
        String physical = quoted.substring(1, quoted.length() - 1);
        return quoted.charAt(0) == '[' ? physical.replace("]]", "]") : physical;
    }

    private ValidationEnvelope envelope(MigrationTask task, DataSource source, DataSource target, Request request) {
        ValidationEnvelope envelope = new ValidationEnvelope(); envelope.setStatus("QUEUED");
        Map<String, Object> src = endpoint(source, task.getSrcSchema(), task.getSrcTable());
        src.put("whereCondition", task.getWhereCondition()); src.put("timeField", task.getTimeField());
        src.put("timeStart", task.getTimeStart()); src.put("timeEnd", task.getTimeEnd());
        // 所有策略绑定 BatchWriter 的实际目标。原始配置仍用于检测排队期间的任务变更。
        String schema = writeTargetName(target, task.getDestSchema());
        String table = writeTargetName(target, task.getDestTable());
        Map<String, Object> dest = endpoint(target, schema, table);
        if (!Objects.equals(schema, task.getDestSchema()) || !Objects.equals(table, task.getDestTable())) {
            dest.put("configuredSchema", task.getDestSchema());
            dest.put("configuredTable", task.getDestTable());
        }
        dest.put("mode", "FULL_TARGET_TABLE");
        envelope.getScope().put("source", src); envelope.getScope().put("target", dest);
        envelope.getScope().put("consistency", "LIVE_READS_NO_SHARED_SNAPSHOT");
        envelope.getScope().put("dedicatedTargetAssumption", true);
        envelope.getScope().put("executionGeneration", task.getExecutionGeneration());
        envelope.getCoverage().put("strategy", request.checkType == 1 ? "ROW_COUNT" : request.checkType == 2 ? "PRIMARY_KEY_SET" : "LEADING_PK_SAMPLE");
        envelope.getCoverage().put("sampleSize", request.checkType == 3 ? request.sampleSize : null);
        envelope.getCoverage().put("sampledRows", null); envelope.getCoverage().put("detailLimit", 100);
        envelope.getCoverage().put("detailsTruncated", false);
        return envelope;
    }

    private Map<String, Object> endpoint(DataSource source, String schema, String table) {
        Map<String, Object> endpoint = new LinkedHashMap<>(); endpoint.put("dataSourceId", source.getId());
        endpoint.put("dbType", source.getDbType()); endpoint.put("schema", schema); endpoint.put("table", table); return endpoint;
    }

    private ValidationEnvelope readEnvelope(ValidationReport record) {
        try {
            ValidationEnvelope envelope = json.readValue(record.getDiffDetail(), ValidationEnvelope.class);
            return envelope.getVersion() == 1 && "VALIDATION_JOB".equals(envelope.getKind()) && envelope.getStatus() != null ? envelope : null;
        } catch (Exception legacy) { return null; }
    }

    private String writeEnvelope(ValidationEnvelope envelope) {
        try {
            String encoded = json.writeValueAsString(envelope);
            // MySQL's existing TEXT column has a byte limit. Reserve room at admission
            // for terminal timestamps/error metadata, and never truncate the scope itself.
            if ("QUEUED".equals(envelope.getStatus()) && utf8Length(encoded) > 58000)
                throw new ValidationScopeException("validation.unsupportedScope");
            if (utf8Length(encoded) <= 60000) return encoded;
            List<Map<String, Object>> rows = new ArrayList<>(envelope.getDetails());
            envelope.setDetails(rows); envelope.getCoverage().put("detailsTruncated", true);
            while (!rows.isEmpty()) {
                rows.remove(rows.size() - 1);
                encoded = json.writeValueAsString(envelope);
                if (utf8Length(encoded) <= 60000) return encoded;
            }
            throw new ValidationScopeException("validation.unsupportedScope");
        }
        catch (ValidationScopeException oversized) { throw oversized; }
        catch (Exception failure) { throw new IllegalStateException("Cannot encode validation job", failure); }
    }

    private int utf8Length(String value) { return value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length; }
    private boolean sameScope(Map<String, Object> left, Map<String, Object> right) {
        try {
            // JSON round trips may represent an ID as Integer instead of Long;
            // identical persisted scopes must not fail reconciliation because of that Java detail.
            return json.writeValueAsString(left).equals(json.writeValueAsString(right));
        } catch (Exception invalid) { throw new IllegalStateException("Cannot compare validation scopes", invalid); }
    }
    private String cancellationStatus(String reason) {
        return "validation.timeout".equals(reason) ? "FAILED" : "validation.interrupted".equals(reason) ? "INTERRUPTED" : "CANCELLED";
    }

    private boolean sameTaskScope(MigrationTask current, MigrationTask snapshot) {
        return Objects.equals(current.getExecutionGeneration(), snapshot.getExecutionGeneration())
                && Objects.equals(current.getProjectId(), snapshot.getProjectId())
                && Objects.equals(current.getSrcSchema(), snapshot.getSrcSchema()) && Objects.equals(current.getSrcTable(), snapshot.getSrcTable())
                && Objects.equals(current.getDestSchema(), snapshot.getDestSchema()) && Objects.equals(current.getDestTable(), snapshot.getDestTable())
                && Objects.equals(current.getWhereCondition(), snapshot.getWhereCondition()) && Objects.equals(current.getTimeField(), snapshot.getTimeField())
                && Objects.equals(current.getTimeStart(), snapshot.getTimeStart()) && Objects.equals(current.getTimeEnd(), snapshot.getTimeEnd());
    }

    private Result<?> legacyResponse(ValidationReportView view) {
        Map<String, Object> data = legacyData(view);
        if (Integer.valueOf(1).equals(view.getResult()) || Integer.valueOf(2).equals(view.getResult())) return Result.success(data);
        return failure(Integer.valueOf(0).equals(view.getResult()) ? 408 : failureCode(view.getStatus()),
                view.getErrorKey() == null ? "validation.executionFailed" : view.getErrorKey(), data);
    }

    private Map<String, Object> legacyData(ValidationReportView view) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reportId", view.getReportId()); data.put("jobId", view.getJobId()); data.put("status", view.getStatus());
        data.put("checkType", view.getCheckType()); data.put("srcCount", view.getSrcCount()); data.put("destCount", view.getDestCount());
        data.put("diffCount", view.getDiffCount()); data.put("durationMs", view.getDurationMs());
        data.put("result", Integer.valueOf(1).equals(view.getResult()) ? "一致" : Integer.valueOf(2).equals(view.getResult()) ? "不一致" : "未判定");
        return data;
    }

    private Result<?> failure(int code, String key, Object data) {
        return new Result<>(code, "校验未能完成，请查看报告或重试", data, key == null ? "validation.executionFailed" : key);
    }
    private int failureCode(String status) { return "UNSUPPORTED".equals(status) ? 422 : "REJECTED".equals(status) ? 503 : "CANCELLED".equals(status) ? 409 : 500; }
    private boolean close(Connection connection) {
        if (connection == null) return true;
        try { connection.close(); return true; }
        catch (Exception failure) { log.error("关闭校验连接失败，保留同任务执行互斥", failure); return false; }
    }
    private void release(Job job) { byReport.remove(job.record.getId(), job); byTask.remove(job.task.getId(), job); }
    private ThreadFactory daemonFactory(String prefix) {
        java.util.concurrent.atomic.AtomicInteger index = new java.util.concurrent.atomic.AtomicInteger();
        return work -> { Thread thread = new Thread(work, prefix + "-" + index.incrementAndGet()); thread.setDaemon(true); return thread; };
    }

    @PreDestroy
    public synchronized void shutdown() {
        accepting = false;
        for (Job job : byReport.values()) requestCancellation(job, "validation.interrupted");
        if (deadlineScanner != null) deadlineScanner.shutdownNow();
        if (workers != null) workers.shutdown();
        if (cancellations != null) cancellations.shutdown();
    }

    private static final class Request {
        int checkType = 1; int sampleSize = 100; int shardSize = 1000; boolean async;
        static Request parse(Map<String, Object> params) {
            Request request = new Request(); if (params == null) return request;
            Set<String> allowed = new HashSet<>(Arrays.asList("checkType", "checkTypes", "sampleSize", "shardSize", "async"));
            if (!allowed.containsAll(params.keySet())) invalid();
            if (params.containsKey("checkType") && params.containsKey("checkTypes")) invalid();
            if (params.containsKey("checkTypes")) {
                Object types = params.get("checkTypes");
                if (!(types instanceof List) || ((List<?>) types).size() != 1) throw new ValidationScopeException("validation.multipleStrategiesUnsupported");
                request.checkType = number(((List<?>) types).get(0), 1, 3);
            } else if (params.containsKey("checkType")) request.checkType = number(params.get("checkType"), 1, 3);
            if (params.containsKey("sampleSize")) request.sampleSize = number(params.get("sampleSize"), 1, 1000);
            if (params.containsKey("shardSize")) request.shardSize = number(params.get("shardSize"), 1, 1000);
            if (params.containsKey("async")) { if (!(params.get("async") instanceof Boolean)) invalid(); request.async = (Boolean) params.get("async"); }
            return request;
        }
        static int number(Object value, int min, int max) {
            if (!(value instanceof Number)) invalid();
            double number = ((Number) value).doubleValue();
            if (number < min || number > max || number != Math.floor(number)) invalid();
            return ((Number) value).intValue();
        }
        static void invalid() { throw new ValidationScopeException("validation.requestInvalid"); }
    }

    private static final class Job {
        volatile ValidationReport record; final ValidationEnvelope envelope; final MigrationTask task;
        final DataSource source; final DataSource target; final String predicate; final Request request;
        final ValidationControl control; final long createdNanos = System.nanoTime();
        final CompletableFuture<ValidationReportView> completion = new CompletableFuture<>();
        volatile Thread thread; FutureTask<Void> work; boolean releaseAllowed = true; boolean jdbcClosed = true;
        Job(ValidationReport record, ValidationEnvelope envelope, MigrationTask task, DataSource source, DataSource target,
            String predicate, Request request, ValidationControl control) {
            this.record = record; this.envelope = envelope; this.task = task; this.source = source; this.target = target;
            this.predicate = predicate; this.request = request; this.control = control;
        }
    }
}
