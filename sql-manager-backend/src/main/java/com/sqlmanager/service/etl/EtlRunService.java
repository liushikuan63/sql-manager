package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.DataSourceCredentialResolver;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class EtlRunService {
    private static final Logger LOG = LoggerFactory.getLogger(EtlRunService.class);
    private static final Set<String> TERMINAL = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "SUCCEEDED", "FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED")));
    /** EXP-12B: only a settled run can be rerun; an in-flight run must be cancelled or awaited. */
    private static final Set<String> RERUNNABLE = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "SUCCEEDED", "FAILED", "CANCELLED")));
    private static final Set<String> ACTIVE = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED")));
    private final EtlFlowStore store;
    private final EtlFileStore fileStore;
    private final EtlArtifactStore artifacts;
    private final EtlRejectArtifactStore rejected;
    private final EtlHttpPolicy httpPolicy;
    private final EtlAdmissionGuard admission;
    private EtlJdbcCompiler tableCompiler;

    @Autowired
    public void setTableCompiler(EtlJdbcCompiler value) { this.tableCompiler = value; }
    private final DataSourceMapper dataSources;
    private final DataSourcePasswordCipher cipher;
    private volatile com.sqlmanager.common.security.DataSourceCredentialResolver credentialResolver;
    private final RuntimeExecutionGate gate;
    private final ObjectMapper json;
    private final String javaExecutable;
    private final String workerJar;
    private final ConcurrentMap<String, Execution> active = new ConcurrentHashMap<>();
    private volatile ThreadPoolExecutor workers = buildWorkerExecutor(2, 16);
    private volatile int workerMaxConcurrency = 2;
    private volatile int workerQueueCapacity = 16;
    private volatile String workerXms = "64m";
    private volatile String workerXmx = "512m";

    public java.util.Map<String, Object> runtimeSnapshot() {
        ThreadPoolExecutor pool = this.workers;
        java.util.Map<String, Object> snap = new java.util.LinkedHashMap<>();
        snap.put("activeRuns", active.size());
        snap.put("workerActiveThreads", pool.getActiveCount());
        snap.put("workerPoolSize", pool.getPoolSize());
        snap.put("workerMaxConcurrency", workerMaxConcurrency);
        snap.put("workerQueuedTasks", pool.getQueue().size());
        snap.put("workerQueueCapacity", workerQueueCapacity);
        snap.put("workerXms", workerXms);
        snap.put("workerXmx", workerXmx);
        return snap;
    }
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(daemonThreads("etl-deadline-"));
    // Best-effort log/reconciliation only. Terminal alerts use EtlAlertDispatcher's durable queue.
    private final ThreadPoolExecutor postRunNotifier = new ThreadPoolExecutor(
            1, 2, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            daemonThreads("etl-post-run-"),
            new ThreadPoolExecutor.AbortPolicy());
    private final SecureRandom random = new SecureRandom();
    private final Object lifecycle = new Object();
    private volatile boolean recovered;
    private volatile boolean closing;
    private EtlWatermarkStore watermarks;
    /** EXP-16A: optional read-only target evidence; a failure never blocks a run. */
    private EtlRunEvidenceService evidence;
    /** R6-B1 (REQ-03): optional external JDBC driver store for sealing trusted JAR paths to worker. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sqlmanager.common.driver.JdbcDriverStore driverStore;

    public void setDriverStore(com.sqlmanager.common.driver.JdbcDriverStore driverStore) {
        this.driverStore = driverStore;
    }
    /** P6: optional observability hooks; failures never block run teardown. */
    private com.sqlmanager.service.observability.ObservabilityService observabilityService;
    /** R8-B12: optional post-run automatic reconciliation persisted in t_etl_reconcile_report. */
    private EtlReconcileService reconcileService;
    private volatile boolean autoReconcileEnabled = true;
    /** R5-B2: optional secret vault service for runtime-only sealed secretRef delivery. */
    private com.sqlmanager.service.SecretService secretService;
    /** EXP-13A: the cursor each run loaded at START, used as the advance CAS expectation. */
    private final java.util.Map<String, java.util.Map<String, Object>> expectedWatermarks = new java.util.concurrent.ConcurrentHashMap<>();
    /** EXP-13C: bounded read-only memory of the cursor each run loaded at START, kept for audit. */
    private final java.util.Map<String, java.util.Map<String, Object>> loadedWatermarks =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, java.util.Map<String, Object>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, java.util.Map<String, Object>> eldest) {
                    return size() > 256;
                }
            });

    public EtlRunService(EtlFlowStore store, EtlFileStore fileStore, EtlHttpPolicy httpPolicy,
                         EtlAdmissionGuard admission, DataSourceMapper dataSources,
                         DataSourcePasswordCipher cipher, RuntimeExecutionGate gate, ObjectMapper json,
                         @Value("${app.etl.java-executable:}") String javaExecutable,
                         @Value("${app.etl.worker-jar:}") String workerJar) {
        this(store, fileStore, new EtlArtifactStore(""), httpPolicy, admission, dataSources, cipher,
                gate, json, javaExecutable, workerJar);
    }

    public EtlRunService(EtlFlowStore store, EtlFileStore fileStore, EtlArtifactStore artifacts,
                         EtlHttpPolicy httpPolicy, EtlAdmissionGuard admission, DataSourceMapper dataSources,
                         DataSourcePasswordCipher cipher, RuntimeExecutionGate gate, ObjectMapper json,
                         @Value("${app.etl.java-executable:}") String javaExecutable,
                         @Value("${app.etl.worker-jar:}") String workerJar) {
        this(store, fileStore, artifacts, null, httpPolicy, admission, dataSources, cipher, gate, json,
                javaExecutable, workerJar);
    }

    @Autowired
    public EtlRunService(EtlFlowStore store, EtlFileStore fileStore, EtlArtifactStore artifacts,
                         EtlRejectArtifactStore rejected, EtlHttpPolicy httpPolicy, EtlAdmissionGuard admission,
                         DataSourceMapper dataSources, DataSourcePasswordCipher cipher, RuntimeExecutionGate gate,
                         ObjectMapper json, @Value("${app.etl.java-executable:}") String javaExecutable,
                         @Value("${app.etl.worker-jar:}") String workerJar) {
        this.store = store;
        this.fileStore = fileStore;
        this.artifacts = artifacts;
        this.rejected = rejected;
        this.httpPolicy = httpPolicy;
        this.admission = admission;
        this.dataSources = dataSources;
        this.cipher = cipher;
        this.gate = gate;
        this.json = json;
        this.javaExecutable = javaExecutable;
        this.workerJar = workerJar;
    }

    @Autowired(required = false)
    public void setSecretService(com.sqlmanager.service.SecretService secretService) {
        this.secretService = secretService;
    }

    @Autowired(required = false)
    public void configureWorkerRuntime(
            @Value("${sql-manager.etl.worker.max-concurrency:4}") int maxConcurrency,
            @Value("${sql-manager.etl.worker.queue-capacity:32}") int queueCapacity,
            @Value("${sql-manager.etl.worker.xms:64m}") String xms,
            @Value("${sql-manager.etl.worker.xmx:512m}") String xmx) {
        int clampedConcurrency = Math.max(1, Math.min(32, maxConcurrency));
        int clampedQueue = Math.max(4, Math.min(256, queueCapacity));
        String safeXms = sanitizeHeapOption(xms, "64m");
        String safeXmx = sanitizeHeapOption(xmx, "512m");
        this.workerMaxConcurrency = clampedConcurrency;
        this.workerQueueCapacity = clampedQueue;
        this.workerXms = safeXms;
        this.workerXmx = safeXmx;
        ThreadPoolExecutor previous = this.workers;
        this.workers = buildWorkerExecutor(clampedConcurrency, clampedQueue);
        if (previous != null) {
            previous.shutdown();
        }
    }

    private static ThreadPoolExecutor buildWorkerExecutor(int concurrency, int queueCapacity) {
        return new ThreadPoolExecutor(concurrency, concurrency, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), daemonThreads("etl-supervisor-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    static String sanitizeHeapOption(String raw, String fallback) {
        if (raw == null) return fallback;
        String trimmed = raw.trim();
        return trimmed.matches("^[1-9][0-9]{0,5}[mMgG]$") ? trimmed : fallback;
    }

    @Autowired(required = false)
    public void setDataSourceCredentialResolver(com.sqlmanager.common.security.DataSourceCredentialResolver value) {
        this.credentialResolver = value;
    }

    /** EXP-13A: optional so existing tests that construct the service directly keep working. */
    @Autowired(required = false)
    public void setWatermarkStore(EtlWatermarkStore value) { this.watermarks = value; }

    @Autowired(required = false)
    public void setEvidenceService(EtlRunEvidenceService value) { this.evidence = value; }

    @Autowired(required = false)
    public void setObservabilityService(com.sqlmanager.service.observability.ObservabilityService value) { this.observabilityService = value; }

    @Autowired(required = false)
    public void setReconcileService(EtlReconcileService value) { this.reconcileService = value; }

    public void setAutoReconcileEnabled(boolean enabled) { this.autoReconcileEnabled = enabled; }

    /** EXP-15B: binds exact secret versions inside the same run-creation transaction. */
    @Autowired(required = false)
    public void setRunSecretBindingService(EtlRunSecretBindingService value) {
        if (value != null) store.setRunInsertListener(value);
    }

    /** EXP-16A: BASELINE evidence is advisory; an unreachable target or store never blocks the run. */
    private void baselineEvidence(String runId) {
        if (evidence == null) return;
        try {
            evidence.observe(0L, "baseline-" + runId, runId, "BASELINE");
        } catch (RuntimeException failure) {
            LOG.warn("ETL baseline evidence could not be recorded; the run continues: runId={}", runId);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverUnfinishedRuns() {
        try {
            admission.admitRun(() -> {
                if (recovered || closing) return null;
                for (;;) {
                    List<Map<String, Object>> unfinished = store.listUnfinishedRuns(100);
                    if (unfinished.isEmpty()) break;
                    for (Map<String, Object> run : unfinished) {
                        boolean queued = "QUEUED".equals(run.get("status"));
                        store.transitionRun((String) run.get("id"), generation(run), (String) run.get("status"),
                                queued ? "FAILED" : "COMMIT_OUTCOME_UNKNOWN", queued
                                        ? EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED : EtlFlowStore.OutcomeEvidence.NONE);
                    }
                }
                recovered = true;
                return null;
            });
        } catch (RuntimeException unsafe) {
            gate.failClosed("ETL_RECOVERY_FAILED");
            throw new EtlFlowException("ETL_RECOVERY_FAILED", 503);
        }
    }

    public Map<String, Object> createRun(long actorId, String flowId, String versionId, String idempotencyKey) {
        return createRun(actorId, flowId, versionId, idempotencyKey, null);
    }

    /**
     * Parameters are resolved against the frozen published definition before admission, so an
     * unknown, missing, mistyped or out-of-range value is rejected without touching the store, the
     * worker or a target lock. The same definition read feeds the admission callback, so the legacy
     * no-parameter path performs exactly the one version read it always did.
     */
    public Map<String, Object> createRun(long actorId, String flowId, String versionId, String idempotencyKey,
                                        JsonNode overrides) {
        if (!recovered || closing) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
        JsonNode snapshot = (JsonNode) store.getVersion(flowId, versionId).get("snapshot");
        if (snapshot == null) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        ObjectNode resolved = EtlParameterContract.resolve(snapshot.get("definition"), overrides);
        return admitRun(actorId, flowId, versionId, idempotencyKey, snapshot, resolved, null);
    }

    private Map<String, Object> admitRun(long actorId, String flowId, String versionId, String idempotencyKey,
                                         JsonNode snapshot, ObjectNode resolved, String rerunOf) {
        if (EtlJdbcCompiler.queryChainCapability(snapshot.path("capabilityVersion").asText())
                && snapshot.at("/plan/source/parameterSchema").size() != (resolved == null ? 0 : resolved.size())) {
            throw failure("ETL_PARAMETER_REQUIRED", 422);
        }
        EtlFlowStore.ResolvedParameters parameters = resolved == null ? null
                : new EtlFlowStore.ResolvedParameters(resolved, EtlParameterContract.hash(resolved));
        return admission.admitRun(() -> {
            Runnable beforeNewRun = () -> {
                admission.checkNewRun();
                if (EtlRejectSnapshotContract.supports(snapshot.path("capabilityVersion").asText())) {
                    if (rejected == null) throw failure("ETL_REJECT_RUNTIME_UNAVAILABLE", 422);
                    rejected.checkReady(snapshot);
                }
                installation();
                if (EtlJdbcCompiler.httpJdbcCapability(snapshot.path("capabilityVersion").asText())
                        || EtlJdbcCompiler.httpChainCapability(snapshot.path("capabilityVersion").asText())
                        || EtlFileOutputContract.httpSource(snapshot.path("capabilityVersion").asText())) {
                    httpBootstrap(snapshot);
                }
                if (EtlFileOutputContract.supports(snapshot.path("capabilityVersion").asText())) {
                    artifacts.checkReady(snapshot);
                }
                if (closing || workers.getQueue().remainingCapacity() == 0) throw failure("ETL_WORKER_CAPACITY", 503);
            };
            Map<String, Object> accepted = rerunOf == null
                    ? store.createRun(actorId, flowId, versionId, idempotencyKey, parameters, beforeNewRun)
                    : store.createRerun(actorId, flowId, versionId, idempotencyKey, parameters, beforeNewRun, rerunOf);
            return scheduleAccepted(accepted, rerunOf);
        });
    }

    /**
     * EXP-12B: validate the frozen identity before admission. The store commits the child and its
     * link together before the run can enter the worker queue.
     */
    public Map<String, Object> rerun(long actorId, String runId, String idempotencyKey) {
        if (!recovered || closing) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
        gate.assertReady();
        Map<String, Object> original = store.getRun(runId);
        String status = (String) original.get("status");
        if ("COMMIT_OUTCOME_UNKNOWN".equals(status) || "PARTIALLY_COMMITTED".equals(status)) {
            throw failure("ETL_RUN_OUTCOME_UNRESOLVED", 409);
        }
        if (ACTIVE.contains(status)) { throw failure("ETL_RUN_RERUN_CONFLICT", 409); }
        if (!RERUNNABLE.contains(status)) { throw failure("ETL_RUN_RERUN_CONFLICT", 409); }

        final String flowId = (String) original.get("flowId");
        final String versionId = (String) original.get("versionId");
        final String snapshotHash = (String) original.get("snapshotHash");
        final String parametersHash = (String) original.get("parametersHash");
        final JsonNode parameters = (JsonNode) original.get("parameters");
        final Map<String, Object> version;
        try {
            version = store.getVersion(flowId, versionId);
        } catch (EtlFlowException missing) {
            throw failure("ETL_RUN_RERUN_CONFLICT", 409);
        }
        if (!Objects.equals(snapshotHash, version.get("snapshotHash"))) {
            throw failure("ETL_RUN_RERUN_CONFLICT", 409);
        }
        JsonNode snapshot = (JsonNode) version.get("snapshot");
        ObjectNode resolved;
        try {
            resolved = EtlParameterContract.resolve(snapshot.get("definition"), parameters);
        } catch (RuntimeException invalid) {
            throw failure("ETL_RUN_RERUN_CONFLICT", 409);
        }
        if ((parameters == null) != (resolved == null)
                || !Objects.equals(parametersHash, resolved == null ? null : EtlParameterContract.hash(resolved))) {
            throw failure("ETL_RUN_RERUN_CONFLICT", 409);
        }
        return admitRun(actorId, flowId, versionId, idempotencyKey, snapshot, resolved, (String) original.get("id"));
    }

    /** EXP-16C: durable UNKNOWN recovery link; run creation and link CAS are owned by EtlFlowStore. */
    public Map<String, Object> supersede(long actorId, String runId, String versionId, JsonNode parameters,
                                         String relation, String idempotencyKey) {
        if (!recovered || closing) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
        gate.assertReady();
        Map<String, Object> original = store.getRun(runId);
        if (!Objects.equals(versionId, original.get("versionId"))) throw failure("ETL_RUN_LINK_CONFLICT", 422);
        Map<String, Object> result = admission.admitRun(() -> {
            JsonNode overrides = parameters == null ? (JsonNode) original.get("parameters") : parameters;
            Map<String, Object> accepted = store.supersede(actorId, runId, versionId, overrides, relation, idempotencyKey, () -> {
                admission.checkNewRun();
                if (closing || workers.getQueue().remainingCapacity() == 0) throw failure("ETL_WORKER_CAPACITY", 503);
            });
            if ("MATERIALIZED".equals(accepted.get("status")) && accepted.get("newRunId") != null) {
                Map<String, Object> current = store.getRun((String) accepted.get("newRunId"));
                accepted = new LinkedHashMap<>(accepted);
                accepted.put("newRunStatus", current.get("status"));
                scheduleAccepted(current, null);
            }
            return accepted;
        });
        return result;
    }

    private Map<String, Object> scheduleAccepted(Map<String, Object> accepted, String rerunOf) {
        String id = (String) accepted.get("newRunId");
        if (id == null) id = (String) accepted.get("id");
        if (id == null) throw failure("ETL_STORE_UNAVAILABLE", 503);
        Map<String, Object> current = store.getRun(id);
        if (rerunOf != null && (!rerunOf.equals(accepted.get("rerunOfRunId"))
                || !rerunOf.equals(current.get("rerunOfRunId")))) {
            throw failure("ETL_RUN_RERUN_CONFLICT", 409);
        }
        if (!"QUEUED".equals(current.get("status"))) return accepted;
        Execution execution = new Execution(id);
        if (active.putIfAbsent(id, execution) == null) {
            try {
                workers.execute(() -> execute(execution));
            } catch (RejectedExecutionException rejected) {
                active.remove(id, execution);
                failBeforeStart(id);
                throw failure("ETL_WORKER_CAPACITY", 503);
            }
        }
        return accepted;
    }

    /** Independent parameter identity read; values are the exact frozen texts, never re-derived. */
    public Map<String, Object> runParameters(String runId) {
        if (!recovered || closing) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
        gate.assertReady();
        return store.runParameters(runId);
    }

    public Map<String, Object> cancel(String runId) {
        if (!recovered || closing) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
        gate.assertReady();
        Map<String, Object> run = store.getRun(runId);
        String status = (String) run.get("status");
        if ("COMMITTING".equals(status) || "COMMIT_OUTCOME_UNKNOWN".equals(status)) {
            throw failure("ETL_COMMIT_OUTCOME_UNRESOLVED", 409);
        }
        if ("PARTIALLY_COMMITTED".equals(status)) {
            throw failure("ETL_PARTIAL_COMMIT_UNRESOLVED", 409);
        }
        if (TERMINAL.contains(status) || "CANCEL_REQUESTED".equals(status)) return run;
        return store.transitionRun(runId, generation(run), status,
                "QUEUED".equals(status) ? "CANCELLED" : "CANCEL_REQUESTED", "QUEUED".equals(status)
                        ? EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED : EtlFlowStore.OutcomeEvidence.NONE);
    }

    private void execute(Execution execution) {
        execution.started = true;
        EtlRunSession session = null;
        ScheduledFuture<?> deadline = null;
        Thread stderr = null;
        try {
            gate.assertReady();
            Map<String, Object> queued = store.getRun(execution.runId);
            if (!"QUEUED".equals(queued.get("status"))) return;
            Map<String, Object> run = store.transitionRun(execution.runId, generation(queued), "QUEUED", "STARTING", EtlFlowStore.OutcomeEvidence.NONE);
            Map<String, Object> version = store.getVersion((String) run.get("flowId"), (String) run.get("versionId"));
            String hash = (String) run.get("snapshotHash");
            JsonNode snapshot = (JsonNode) version.get("snapshot");
            if (snapshot == null || !hash.equals(version.get("snapshotHash"))
                    || !hash.equals(EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()))) {
                throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            }
            boolean prepareTables = EtlTargetPlans.automatic(snapshot);
            if (!prepareTables) baselineEvidence(execution.runId);
            String nonce = nonce();
            boolean reject = EtlRejectSnapshotContract.supports(snapshot.path("capabilityVersion").asText());
            execution.generation = generation(run);
            execution.snapshotHash = hash;
            execution.reject = reject;
            session = new EtlRunSession(store, admission, gate, execution.runId, generation(run), hash, nonce, snapshot, artifacts, rejected);
            ObjectNode start = start(run, snapshot, nonce);
            String[] command = installation();
            if (prepareTables) {
                if (tableCompiler == null) throw failure("ETL_TABLE_CREATION_UNSUPPORTED", 422);
                // The target lease is already durable. Recheck it, the scheduler's current authority
                // and cancellation immediately before every statement, not just at admission.
                tableCompiler.prepareTargets(snapshot, store::resolveSubflow, start.has("watermark"), () -> {
                    if (closing || Thread.currentThread().isInterrupted()) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
                    admission.checkWorkerMayWrite();
                    store.checkTablePreparationLease(execution.runId, generation(run), hash);
                    store.authorizeTableConnections((String) run.get("flowId"), ((Number) run.get("createBy")).longValue(),
                            snapshot.get("connections"));
                }, (nodeId, state) -> store.recordTablePreparation(execution.runId, generation(run), hash, nodeId, state));
                baselineEvidence(execution.runId);
            }
            Process process;
            synchronized (lifecycle) {
                if (closing) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
                execution.launchAttempted = true;
                process = startWorker(command, reject);
                execution.process = process;
                session.bindProcess(process);
                if (closing) throw failure("ETL_RUNTIME_UNAVAILABLE", 503);
            }
            final String targetRunId = execution.runId;
            if (observabilityService != null) {
                session.bindTelemetry(new EtlRunSession.TelemetrySink() {
                    @Override
                    public void onLog(String rId, String level, String nodeId, String message) {
                        observabilityService.publishRunLog(rId, level, nodeId, message);
                    }

                    @Override
                    public void onProgress(String rId, String nodeId, long rowsRead, long rowsWritten, long durationMs) {
                        observabilityService.recordNodeMetric(rId, nodeId, rowsRead, rowsWritten, durationMs);
                    }
                });
            }
            stderr = daemonThreads("etl-stderr-").newThread(() -> captureStderr(targetRunId, process.getErrorStream()));
            stderr.start();
            long timeout = budgetTimeout(snapshot);
            boolean multiSinkRun = EtlDagPlanner.MULTI_SINK_CAPABILITY.equals(snapshot.path("capabilityVersion").asText())
                    || EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(snapshot.path("capabilityVersion").asText());
            long maxTimeout = multiSinkRun ? 4830L : 600L;
            if (timeout < 1 || timeout > maxTimeout) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            deadline = deadlines.schedule(() -> {
                synchronized (execution) {
                    if (closing || execution.stopping || !process.isAlive()) return;
                    // Publish the winner before killing the child: the kill itself can trigger EOF.
                    execution.hardDeadline = true;
                }
                process.destroyForcibly();
            }, timeout + 30L, TimeUnit.SECONDS);
            BufferedInputStream workerInput = new BufferedInputStream(process.getInputStream()) {
                @Override public int read() throws IOException { return observed(super.read()); }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    return observed(super.read(b, off, len));
                }
                private int observed(int count) {
                    if (count < 0) {
                        synchronized (execution) {
                            execution.workerEof = true;
                            execution.stopping = true;
                        }
                    }
                    return count;
                }
            };
            ObjectNode protectedStart = null;
            try {
                EtlWorkerProtocol.Handshake handshake = EtlWorkerProtocol.readHandshake(workerInput, true, reject);
                if (handshake.diagnosticsVersion != 0) {
                    start.put("diagnosticsVersion", handshake.diagnosticsVersion);
                    session.enableDiagnostics(snapshot);
                }
                if (reject) {
                    start.put("rejectArtifactVersion", handshake.rejectArtifactVersion);
                    session.enableRejectArtifact(handshake, start);
                }
                protectedStart = EtlWorkerProtocol.sealStart(start, handshake.key, random);
                EtlWorkerProtocol.write(protectedStart, EtlWorkerProtocol.START_BYTES, process.getOutputStream());
            } finally {
                start.remove("connections");
                start.remove("queryParameters");
                start.remove("queryParametersHash");
                start.remove("secrets");
                start.remove("file");
                start.remove("files");
                start.remove("httpSources");
                start.remove("output");
                start.remove("outputs");
                start.remove("rejectOutput");
                start.remove("http");
                if (protectedStart != null) {
                    protectedStart.remove("sealedConnections");
                    protectedStart.remove("file");
                    protectedStart.remove("files");
                    protectedStart.remove("output");
                    protectedStart.remove("rejectOutput");
                    protectedStart.remove("http");
                }
            }
            session.exchange(workerInput, process.getOutputStream());
            advanceWatermark(execution.runId, session, snapshot);
            process.getOutputStream().close();
            if (!process.waitFor(10L, TimeUnit.SECONDS)) stopWorker(execution);
        } catch (Exception unsafe) {
            EtlRunSession.SupervisorStop cause = stopCause(execution, unsafe);
            stopWorker(execution);
            reconcileWorkerStopped(execution.runId, session, cause);
            if (unsafe instanceof InterruptedException) Thread.currentThread().interrupt();
        } catch (Error unsafe) {
            try {
                stopWorker(execution);
                reconcileWorkerStopped(execution.runId, session, null);
            } finally {
                throw unsafe;
            }
        } finally {
            if (deadline != null) deadline.cancel(false);
            Process process = execution.process;
            if (process != null) {
                stopWorker(execution);
                close(process.getInputStream());
                close(process.getErrorStream());
            }
            if (session != null && session.executionExited()) {
                EtlRunSession.ClosedExecution closed = session.closedExecution();
                if (closed != null) {
                    if (closed.rejectRole()) {
                        try { store.releaseClosedRejectExecution(closed); }
                        catch (RuntimeException unresolved) {
                            LOG.warn("ETL independent role reservation retained: runId={}", execution.runId);
                        }
                    } else {
                        try { store.releaseUncommittedSinkLocks(closed); }
                        catch (RuntimeException unresolved) {
                            LOG.warn("ETL uncommitted sink reservation retained: runId={}", execution.runId);
                        }
                    }
                }
            }
            if (execution.reject && !execution.launchAttempted && execution.process == null) {
                // This execute invocation has reached its final block without entering launch.
                // No child or START exists, and no later action in this invocation can spawn one.
                try { store.releaseUnstartedRejectExecution(new UnstartedExecution(this, execution)); }
                catch (RuntimeException unresolved) {
                    LOG.warn("ETL unstarted role reservation retained: runId={}", execution.runId);
                }
            }
            if (stderr != null) stderr.interrupt();
            expectedWatermarks.remove(execution.runId);
            active.remove(execution.runId, execution);
            schedulePostRunNotify(execution.runId);
        }
    }

    void schedulePostRunNotify(String runId) {
        if (observabilityService == null && reconcileService == null) {
            return;
        }
        try {
            postRunNotifier.execute(() -> notifyRunFinished(runId));
        } catch (RuntimeException ex) {
            LOG.warn("P6 post-run log/reconciliation skipped for runId={}", runId);
        }
    }

    private void notifyRunFinished(String runId) {
        if (observabilityService == null && reconcileService == null) {
            return;
        }
        try {
            Map<String, Object> finalRun = store.getRun(runId);
            if (finalRun == null) {
                return;
            }
            String status = finalRun.get("status") == null ? "UNKNOWN" : String.valueOf(finalRun.get("status"));
            if (observabilityService != null) {
                String level = "SUCCEEDED".equals(status) ? "INFO" : "ERROR";
                observabilityService.publishRunLog(runId, level, "supervisor", "Run finished with status=" + status);
            }
            if (reconcileService != null && autoReconcileEnabled && "SUCCEEDED".equals(status)) {
                try {
                    Map<String, Object> recon = reconcileService.reconcileRun(runId);
                    if (observabilityService != null && recon != null) {
                        observabilityService.publishRunLog(runId, "INFO", "reconciler",
                                "Post-run reconciliation status=" + recon.get("status")
                                        + ", source=" + recon.get("sourceCount")
                                        + ", target=" + recon.get("targetCount")
                                        + ", diff=" + recon.get("diffCount"));
                    }
                } catch (RuntimeException reconEx) {
                    LOG.warn("R8-B12 post-run reconciliation failed for runId={}: {}", runId, reconEx.getMessage());
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("P6 post-run observability hook failed for runId={}", runId);
        }
    }

    /**
     * EXP-11D: a v6 run commits its sinks serially, so the supervisor deadline must cover the sum
     * of the frozen per-sink budgets instead of the only legacy single-sink budget.
     */
    private static long budgetTimeout(JsonNode snapshot) {
        JsonNode sinks = snapshot.path("plan").path("sinks");
        if (sinks.isArray() && sinks.size() >= 1) {
            long total = 0L;
            for (JsonNode sink : sinks) {
                JsonNode budgets = sink.path("budgets");
                long budget = budgets.isObject() && budgets.has("timeoutSeconds")
                        ? budgets.path("timeoutSeconds").asLong(300L)
                        : sink.path("config").path("timeoutSeconds").asLong(300L);
                if (budget < 1L || budget > 600L) return 330L;
                total += budget;
            }
            return total < 1L || total > 4800L ? 4830L : total + 30L;
        }
        return snapshot.path("plan").path("budgets").path("timeoutSeconds").asLong(300L);
    }

    /**
     * EXP-13A: advance only after the run reached SUCCEEDED (the commit ACK is already durable).
     * The version stays blocked if RESULT, cursor storage, or settlement is lost. Never undo a data commit.
     */
    private void advanceWatermark(String runId, EtlRunSession session, JsonNode snapshot) {
        if (session != null) { advanceWatermark(runId, session.resultWatermark(), snapshot); }
    }

    /** EXP-13C: the cursor this run loaded at START; retained (bounded) after the CAS expectation is consumed. */
    java.util.Map<String, Object> loadedWatermark(String runId) {
        return runId == null ? null : loadedWatermarks.get(runId);
    }

    /** Package-private: the SUCCEEDED status gate is the A5/A6 contract and is tested directly. */
    void advanceWatermark(String runId, JsonNode cursor, JsonNode snapshot) {
        Map<String, Object> expected = expectedWatermarks.remove(runId);
        if (watermarks == null) { return; }
        JsonNode source = snapshot.path("plan").path("source");
        if (!source.has("watermarkMode")) { return; }
        Map<String, Object> run = store.getRun(runId);
        if (!"SUCCEEDED".equals(run.get("status"))) { return; }
        if (cursor == null) {
            // A missing cursor is valid only after a persisted, committed, empty RESULT.
            JsonNode result = (JsonNode) store.getRunDetails(runId).get("resultSummary");
            if (result != null && result.path("readRows").asLong(-1) == 0
                    && "COMMITTED".equals(result.path("targetState").textValue())) store.confirmCheckpoint(run);
            return;
        }
        if (!source.path("watermarkColumns").equals(cursor.path("cols"))) return;
        java.util.List<String> columns = new java.util.ArrayList<>();
        java.util.List<String> tags = new java.util.ArrayList<>();
        java.util.List<Object> values = new java.util.ArrayList<>();
        for (JsonNode column : cursor.path("cols")) { columns.add(column.asText()); }
        for (JsonNode tag : cursor.path("typeTags")) { tags.add(tag.asText()); }
        for (JsonNode value : cursor.path("values")) {
            if (value.isBoolean()) values.add(value.booleanValue());
            else values.add(value.isNumber() ? value.decimalValue() : value.asText());
        }
        if (source.has("columns")) {
            for (int i = 0; i < columns.size(); i++) {
                boolean found = false;
                for (JsonNode field : source.path("columns")) {
                    if (columns.get(i).equals(field.path("name").textValue()) && tags.get(i).equals(field.path("type").textValue())) {
                        found = true;
                        break;
                    }
                }
                if (!found) return;
            }
        }
        String expectedHash = expected == null ? null : (String) expected.get("cursorHash");
        long expectedGeneration = expected == null ? 0L
                : ((Number) expected.get("committedGeneration")).longValue();
        try {
            if (expected != null && tags.contains("STRING")) {
                watermarks.advanceText((String) run.get("flowId"), (String) run.get("versionId"),
                        source.path("nodeId").asText(), expectedHash, expectedGeneration, runId,
                        ((Number) run.get("executionGeneration")).longValue(), columns, tags, values, tableCompiler, source);
            } else {
                watermarks.advance((String) run.get("flowId"), (String) run.get("versionId"),
                        source.path("nodeId").asText(), expectedHash, expectedGeneration, runId,
                        ((Number) run.get("executionGeneration")).longValue(), columns, tags, values);
            }
            store.confirmCheckpoint(run);
        } catch (RuntimeException failure) {
            LOG.warn("ETL checkpoint unconfirmed; same-version incremental runs are blocked: runId={}", runId);
        }
    }

    /** Observe before cleanup: killing a child for a local protocol error cannot prove a worker exit. */
    private EtlRunSession.SupervisorStop stopCause(Execution execution, Exception failure) {
        synchronized (execution) {
            execution.stopping = true;
            if (closing || failure instanceof InterruptedException || Thread.currentThread().isInterrupted()) return null;
            if (execution.hardDeadline) return EtlRunSession.SupervisorStop.TIMEOUT;
            if (!execution.workerEof) return null;
        }
        // EOF can precede publication of the exit status on some JVMs. A live worker that merely
        // closed stdout is a protocol failure, not a proven exit. Never use our own cleanup as proof.
        Process child = execution.process;
        try {
            if (child.waitFor(1L, TimeUnit.SECONDS) && !child.isAlive() && !closing) {
                return EtlRunSession.SupervisorStop.WORKER_EXITED;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private void reconcileWorkerStopped(String runId, EtlRunSession session, EtlRunSession.SupervisorStop cause) {
        try {
            if (session == null) failBeforeStart(runId); else session.interrupted(cause);
        } catch (RuntimeException unknown) {
            LOG.warn("ETL state could not be reconciled; reservations retained: runId={}", runId);
        }
        LOG.warn("ETL worker stopped: runId={}, code=ETL_WORKER_EXECUTION_STOPPED", runId);
    }

    Process startWorker(String[] command) throws IOException {
        ProcessBuilder process = new ProcessBuilder(command[0], "-Xms" + workerXms, "-Xmx" + workerXmx, "-Dfile.encoding=UTF-8", "-jar", command[1]);
        // Child-only request: an old worker ignores it and retains the exact legacy HELLO/RESULT.
        process.environment().put("SQL_MANAGER_ETL_NODE_DIAGNOSTICS", "1");
        process.environment().put("SQL_MANAGER_ETL_TELEMETRY", "1");
        return process.start();
    }

    Process startWorker(String[] command, boolean reject) throws IOException {
        if (!reject) return startWorker(command);
        ProcessBuilder process = new ProcessBuilder(command[0], "-Xms" + workerXms, "-Xmx" + workerXmx, "-Dfile.encoding=UTF-8", "-jar", command[1]);
        process.environment().put("SQL_MANAGER_ETL_NODE_DIAGNOSTICS", "1");
        process.environment().put("SQL_MANAGER_ETL_REJECT_ARTIFACT", "1");
        process.environment().put("SQL_MANAGER_ETL_TELEMETRY", "1");
        return process.start();
    }

    private ObjectNode start(Map<String, Object> run, JsonNode snapshot, String nonce) {
        JsonNode capability = snapshot.get("capabilityVersion");
        if (capability == null || !capability.isTextual()) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        boolean reject = EtlRejectSnapshotContract.supports(capability.textValue());
        boolean jdbcReject = EtlRejectSnapshotContract.jdbc(capability.textValue());
        boolean fileOutput = (reject && !jdbcReject) || EtlFileOutputContract.supports(capability.textValue());
        boolean fileChain = EtlJdbcCompiler.fileChainCapability(capability.textValue());
        boolean httpChain = EtlJdbcCompiler.httpChainCapability(capability.textValue());
        boolean jdbcChain = EtlJdbcCompiler.jdbcChainCapability(capability.textValue());
        if (reject || fileOutput) {
            try {
                if (reject) EtlRejectSnapshotContract.validateSnapshot(snapshot);
                else EtlFileOutputContract.validateSnapshot(snapshot);
            }
            catch (EtlGraphContract.ContractException unsafe) { throw failure("ETL_SNAPSHOT_CORRUPT", 503); }
        } else if (fileChain || httpChain || jdbcChain) {
            try { EtlChainPlanner.validateSnapshot(snapshot); }
            catch (EtlGraphContract.ContractException unsafe) { throw failure("ETL_SNAPSHOT_CORRUPT", 503); }
        }
        boolean fileDag = EtlDagPlanner.supports(capability.textValue());
        if (fileDag) {
            try { EtlDagPlanner.validateSnapshot(snapshot, store::resolveSubflow); }
            catch (EtlGraphContract.ContractException unsafe) {
                if ("ETL_SUBFLOW_STALE".equals(unsafe.getCode())) throw failure("ETL_SUBFLOW_STALE", 409);
                if ("ETL_SUBFLOW_INVALID".equals(unsafe.getCode())) throw failure("ETL_SUBFLOW_INVALID", 422);
                throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            }
        }
        boolean httpOutput = EtlFileOutputContract.httpSource(capability.textValue());
        boolean jdbcFileOutput = EtlFileOutputContract.jdbcSource(capability.textValue());
        boolean fileSource = jdbcReject || fileChain || "file-jdbc-v1".equals(capability.textValue());
        boolean httpSource = httpChain || EtlJdbcCompiler.httpJdbcCapability(capability.textValue()) || httpOutput;
        boolean inputFile = fileSource || fileOutput && !httpOutput && !jdbcFileOutput;
        if (!fileOutput && !fileSource && !fileDag && !httpSource && !jdbcChain && !"jdbc-batch-v1".equals(capability.textValue())) {
            throw failure("ETL_CONNECTOR_UNAVAILABLE", 422);
        }
        boolean fileDagV7 = EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(capability.textValue());
        JsonNode references = snapshot.path("connections");
        if (!references.isArray() || (fileOutput ? references.size() != (jdbcFileOutput ? 1 : 0)
                : fileDagV7 ? references.size() > 16
                : references.size() < 1 || references.size() > (fileSource || fileDag || httpSource ? 1 : 2))) {
            throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
        if (jdbcFileOutput) {
            JsonNode sourceId = snapshot.path("plan").path("source").path("connectionId");
            JsonNode referenceId = references.get(0).path("id");
            if (!sourceId.isIntegralNumber() || !sourceId.canConvertToLong() || sourceId.longValue() < 1
                    || !referenceId.isIntegralNumber() || !referenceId.canConvertToLong()
                    || referenceId.longValue() != sourceId.longValue()) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
        if (!fileOutput && (fileSource || httpSource)) {
            JsonNode sinkId = snapshot.path("plan").path("sink").path("connectionId");
            JsonNode referenceId = references.get(0).path("id");
            if (!sinkId.isIntegralNumber() || !sinkId.canConvertToLong() || sinkId.longValue() < 1
                    || !referenceId.isIntegralNumber() || !referenceId.canConvertToLong()
                    || referenceId.longValue() != sinkId.longValue()) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
        ObjectNode file = inputFile ? fileBootstrap(snapshot.path("plan").path("source")) : null;
        ObjectNode http = httpSource ? httpBootstrap(snapshot) : null;
        if (reject) {
            if (rejected == null) throw failure("ETL_REJECT_RUNTIME_UNAVAILABLE", 422);
            rejected.checkReady(snapshot);
        }
        ObjectNode output = reject && !jdbcReject ? artifacts.bootstrapRejectPrimary(snapshot, (String) run.get("id"), generation(run),
                (String) run.get("snapshotHash")) : fileOutput ? artifacts.bootstrap(snapshot, (String) run.get("id"), generation(run),
                (String) run.get("snapshotHash")) : null;
        ObjectNode start = json.createObjectNode().put("protocolVersion", 1).put("type", "START")
                .put("runId", (String) run.get("id")).put("generation", generation(run))
                .put("snapshotHash", (String) run.get("snapshotHash")).put("nonce", nonce);
        start.set("snapshot", snapshot.deepCopy());
        if (fileDag) {
            ArrayNode bootstrap = start.putArray("files");
            ArrayNode httpBootstrapList = null;
            for (JsonNode source : snapshot.get("plan").get("sources")) {
                String sKind = source.path("kind").asText("FILE_SOURCE");
                if ("FILE_SOURCE".equals(sKind)) {
                    bootstrap.addObject().put("nodeId", source.get("nodeId").textValue()).set("file", fileBootstrap(source));
                } else if ("HTTP_SOURCE".equals(sKind)) {
                    if (httpBootstrapList == null) httpBootstrapList = start.putArray("httpSources");
                    ObjectNode hb = httpBootstrapForSource(source);
                    httpBootstrapList.addObject().put("nodeId", source.get("nodeId").textValue()).set("http", hb);
                }
            }
            if (fileDagV7 && snapshot.path("plan").path("sinks").isArray()) {
                ArrayNode dagOutputs = null;
                for (JsonNode sink : snapshot.path("plan").path("sinks")) {
                    if ("FILE_SINK".equals(sink.path("kind").asText())) {
                        if (dagOutputs == null) dagOutputs = start.putArray("outputs");
                        String sinkNodeId = sink.get("nodeId").textValue();
                        String artifactId = EtlFileOutputContract.artifactId(
                                (String) run.get("id"), generation(run), (String) run.get("snapshotHash"), sinkNodeId);
                        ObjectNode entry = dagOutputs.addObject();
                        entry.put("nodeId", sinkNodeId);
                        entry.putObject("output")
                                .put("root", artifacts.rootPath())
                                .put("storageIdentity", sink.get("storageIdentity").textValue())
                                .put("artifactId", artifactId);
                    }
                }
            }
        }
        resolveAndAttachSecrets(snapshot, (String) run.get("flowId"), start);
        if (file != null) start.set("file", file);
        if (output != null) start.set("output", output);
        if (reject) {
            EtlRejectArtifactContract.Plan plan = store.rejectPlan((String) run.get("id"), generation(run), (String) run.get("snapshotHash"));
            ObjectNode rejectOutput = jdbcReject ? json.createObjectNode().put("root", artifacts.rootPath())
                    .put("storageIdentity", plan.identity().path("storageIdentity").textValue()) : output.deepCopy();
            start.set("rejectOutput", rejectOutput.put("artifactId", plan.identity().path("artifactId").textValue()));
        }
        if (http != null) start.set("http", http);
        ArrayNode connections = start.putArray("connections");
        Set<Long> ids = new HashSet<>();
        for (JsonNode reference : references) {
            JsonNode id = reference.get("id");
            if (id == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() < 1 || !ids.add(id.longValue())) {
                throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            }
            DataSource source = dataSources.selectById(id.longValue());
            if (source == null || Integer.valueOf(1).equals(source.getDeleted())) throw failure("ETL_CONNECTION_NOT_FOUND", 404);
            try {
                if (credentialResolver != null) credentialResolver.assertLegacySnapshotCredentialUnchanged(source);
            } catch (RuntimeException unproven) {
                throw failure("ETL_CONNECTION_CHANGED", 409);
            }
            if (!EtlJdbcCompiler.configurationHash(source).equals(reference.path("configurationHash").asText())
                    || !("datasource:" + id.longValue()).equals(reference.path("credentialRef").asText())) {
                throw failure("ETL_CONNECTION_CHANGED", 409);
            }
            String dialect = source.getDbType() == null ? "" : source.getDbType().toUpperCase(Locale.ROOT);
            if (!(fileDagV7 ? EtlP5TransformContract.isSupportedJdbcDialect(dialect)
                    : ("MYSQL".equals(dialect) || "POSTGRESQL".equals(dialect)))) {
                throw failure("ETL_CONNECTOR_UNAVAILABLE", 422);
            }
            try {
                String password = credentialResolver == null
                        ? cipher.decrypt(source.getPassword()) : credentialResolver.password(source);
                ObjectNode connNode = connections.addObject().put("id", id.longValue())
                        .put("url", JdbcUtil.buildJdbcUrl(dialect, source.getHost(), source.getPort(), source.getDbName()))
                        .put("username", source.getUsername() == null ? "" : source.getUsername())
                        .put("password", password == null ? "" : password);
                if (driverStore != null) {
                    com.sqlmanager.common.driver.ImportedJdbcDriver importedDriver = driverStore.find(source.getDbType());
                    if (importedDriver == null && dialect != null) {
                        importedDriver = driverStore.find(dialect);
                    }
                    if (importedDriver != null && importedDriver.getJarPath() != null
                            && !importedDriver.getJarPath().isEmpty()
                            && importedDriver.getDriverClass() != null
                            && importedDriver.getSha256() != null) {
                        connNode.put("driverJarPath", importedDriver.getJarPath())
                                .put("driverClass", importedDriver.getDriverClass())
                                .put("driverSha256", importedDriver.getSha256());
                    }
                }
            } catch (RuntimeException unsafe) {
                throw failure("ETL_CONNECTION_UNAVAILABLE", 503);
            }
        }
        if (snapshot.path("plan").path("source").has("watermarkMode")) {
            if (watermarks == null) throw failure("ETL_CHECKPOINT_UNAVAILABLE", 503);
            Map<String, Object> cursor = watermarks.load((String) run.get("flowId"), (String) run.get("versionId"),
                    snapshot.path("plan").path("source").path("nodeId").asText());
            if (cursor != null && cursor.get("cursor") != null) {
                start.set("watermark", EtlWatermarkStore.forWorker((JsonNode) cursor.get("cursor")));
                expectedWatermarks.put((String) run.get("id"), cursor);
                loadedWatermarks.put((String) run.get("id"), cursor);
            }
        }
        if (EtlJdbcCompiler.queryChainCapability(capability.textValue())) {
            Map<String, Object> identity = store.runParameters((String) run.get("id"));
            JsonNode storedValues = (JsonNode) identity.get("parameters");
            String storedHash = (String) identity.get("parametersHash");
            ObjectNode resolved;
            try {
                resolved = EtlParameterContract.resolve(snapshot.path("definition"),
                        storedValues == null || storedValues.isNull() ? null : storedValues);
                if (!java.util.Objects.equals(EtlParameterContract.hash(resolved), storedHash)) {
                    throw failure("ETL_SNAPSHOT_CORRUPT", 503);
                }
            } catch (EtlGraphContract.ContractException corrupt) {
                throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            }
            if (resolved != null) start.set("queryParameters", resolved);
            if (storedHash != null) start.put("queryParametersHash", storedHash);
        }
        return start;
    }

    private ObjectNode httpBootstrapForSource(JsonNode source) {
        try {
            String url = EtlGraphContract.text(source, "url", 4096, false);
            String origin = EtlGraphContract.text(source, "origin", 4096, false);
            String policyId = EtlGraphContract.text(source, "policyId", 64, false);
            String policyHash = EtlGraphContract.text(source, "policyHash", 64, false);
            Map<String, Object> bootstrap = httpPolicy.bootstrap(url, origin, policyId, policyHash);
            return json.valueToTree(bootstrap);
        } catch (EtlGraphContract.ContractException corrupt) {
            throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
    }

    private void resolveAndAttachSecrets(JsonNode snapshot, String flowId, ObjectNode start) {
        JsonNode nodes = snapshot.path("definition").path("nodes");
        if (!nodes.isArray()) return;
        Set<String> refs = new java.util.LinkedHashSet<String>();
        for (JsonNode node : nodes) {
            JsonNode refNode = node.path("config").path("secretRef");
            if (refNode.isTextual()) {
                String ref = refNode.textValue().trim();
                if (!ref.isEmpty()) refs.add(ref);
            }
        }
        if (refs.isEmpty()) return;
        if (secretService == null) {
            throw failure("ETL_SECRET_UNAVAILABLE", 422);
        }
        Long flowProjectId = flowId == null ? null : store.flowProjectId(flowId);
        ObjectNode secrets = start.putObject("secrets");
        for (String ref : refs) {
            try {
                com.sqlmanager.service.SecretService.ResolvedSecret resolved = secretService.resolveReference(ref, flowProjectId);
                secrets.put(ref, resolved.plaintext == null ? "" : resolved.plaintext);
            } catch (RuntimeException unavailable) {
                throw failure("ETL_SECRET_UNAVAILABLE", 422);
            }
        }
    }

    private ObjectNode httpBootstrap(JsonNode snapshot) {
        JsonNode source = snapshot.path("plan").path("source");
        JsonNode config = null;
        String url;
        String origin;
        String policyId;
        String policyHash;
        try {
            String capability = EtlGraphContract.text(snapshot, "capabilityVersion", 64, false);
            EtlGraphContract.fields(source, "nodeId", "url", "origin", "policyId", "policyHash", "format", "maxBytes", "maxPages", "fields", "retry", "secretRef", "authType", "authHeader",
                    "method", "requestBody", "paginationMode", "pageParam", "sizeParam", "startPage", "pageSize", "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl");
            int expectedSize = 8 + (source.has("maxPages") ? 1 : 0)
                    + (EtlHttpRetryContract.requiresRetry(capability) ? 1 : 0)
                    + (source.has("secretRef") ? 1 : 0)
                    + (source.has("authType") ? 1 : 0)
                    + (source.has("authHeader") ? 1 : 0);
            for (String v2Key : EtlFileSchema.HTTP_V2_OPTIONAL_FIELDS) {
                if (source.has(v2Key)) expectedSize++;
            }
            if (source.size() != expectedSize) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            String nodeId = EtlGraphContract.text(source, "nodeId", 128, false);
            url = EtlGraphContract.text(source, "url", 4096, false);
            origin = EtlGraphContract.text(source, "origin", 4096, false);
            policyId = EtlGraphContract.text(source, "policyId", 64, false);
            policyHash = EtlGraphContract.text(source, "policyHash", 64, false);
            ObjectNode projected = json.createObjectNode();
            for (String field : Arrays.asList("url", "format", "maxBytes", "fields")) projected.set(field, source.get(field));
            if (source.has("maxPages")) projected.set("maxPages", source.get("maxPages"));
            if (source.has("retry")) projected.set("retry", source.get("retry"));
            if (source.has("secretRef")) projected.set("secretRef", source.get("secretRef"));
            if (source.has("authType")) projected.set("authType", source.get("authType"));
            if (source.has("authHeader")) projected.set("authHeader", source.get("authHeader"));
            for (String v2Key : EtlFileSchema.HTTP_V2_OPTIONAL_FIELDS) {
                if (source.has(v2Key)) projected.set(v2Key, source.get(v2Key));
            }
            EtlFileSchema.validateHttpConfig(projected);
            ObjectNode definition = EtlGraphContract.validate(snapshot.get("definition"));
            int protocol = EtlJdbcCompiler.httpChainCapability(snapshot.path("capabilityVersion").asText())
                    || EtlFileOutputContract.httpSource(snapshot.path("capabilityVersion").asText()) ? 2 : 1;
            EtlGraphContract.integer(snapshot, "protocolVersion", protocol, protocol);
            EtlGraphContract.integer(definition, "protocolVersion", protocol, protocol);
            for (JsonNode node : definition.withArray("nodes")) {
                if ("HTTP_SOURCE".equals(node.path("kind").asText()) && nodeId.equals(node.path("id").asText())) {
                    config = node.get("config");
                }
            }
            if (config == null || !source.get("format").equals(config.get("format"))
                    || source.get("maxBytes").longValue() != config.get("maxBytes").longValue()
                    || EtlFileSchema.httpMaxPages(source) != EtlFileSchema.httpMaxPages(config)
                    || !source.get("fields").equals(config.get("fields"))) {
                throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            }
            EtlHttpRetryContract.bind(capability, config, source);
        } catch (EtlGraphContract.ContractException unsafe) {
            throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
        Map<String, Object> bootstrap = httpPolicy.bootstrap(url, origin, policyId, policyHash);
        Map<String, Object> frozen;
        try {
            frozen = httpPolicy.freeze(EtlGraphContract.text(config, "url", 4096, false));
        } catch (EtlFlowException unsafe) {
            throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
        if (!url.equals(frozen.get("url"))) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        return json.valueToTree(bootstrap);
    }

    private ObjectNode fileBootstrap(JsonNode source) {
        String assetId;
        long sizeBytes;
        String sha256;
        String storageIdentity;
        try {
            EtlGraphContract.fields(source, "kind", "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
            if (source.has("kind") && !"FILE_SOURCE".equals(source.path("kind").asText())) {
                throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            }
            int expected = source.has("kind") ? 8 : 7;
            if (source.size() != expected) throw failure("ETL_SNAPSHOT_CORRUPT", 503);
            assetId = EtlGraphContract.text(source, "assetId", 36, false);
            sizeBytes = EtlGraphContract.integer(source, "sizeBytes", 1, EtlFileStore.MAX_FILE_BYTES);
            sha256 = EtlGraphContract.text(source, "sha256", 64, false);
            storageIdentity = EtlGraphContract.text(source, "storageIdentity", 64, false);
        } catch (EtlGraphContract.ContractException unsafe) {
            throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
        if (!assetId.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                || !sha256.matches("[0-9a-f]{64}") || !storageIdentity.matches("[0-9a-f]{64}")) {
            throw failure("ETL_SNAPSHOT_CORRUPT", 503);
        }
        ObjectNode file = json.valueToTree(fileStore.bootstrap(assetId, sizeBytes, sha256, storageIdentity));
        return file.retain("assetId", "sizeBytes", "sha256", "storageIdentity", "root");
    }

    private String[] installation() {
        try {
            if (javaExecutable == null || workerJar == null || javaExecutable.trim().isEmpty() || workerJar.trim().isEmpty()) {
                throw failure("ETL_WORKER_NOT_CONFIGURED", 503);
            }
            Path java = Paths.get(javaExecutable).normalize();
            Path jar = Paths.get(workerJar).normalize();
            if (!java.isAbsolute() || !jar.isAbsolute() || !Files.isRegularFile(java) || !Files.isExecutable(java)
                    || !Files.isRegularFile(jar) || !Files.isReadable(jar)) throw failure("ETL_WORKER_NOT_CONFIGURED", 503);
            return new String[]{java.toString(), jar.toString()};
        } catch (EtlFlowException safe) {
            throw safe;
        } catch (RuntimeException unsafe) {
            throw failure("ETL_WORKER_NOT_CONFIGURED", 503);
        }
    }

    private void failBeforeStart(String runId) {
        Map<String, Object> run = store.getRun(runId);
        String status = (String) run.get("status");
        if ("QUEUED".equals(status) || "STARTING".equals(status) || "CANCEL_REQUESTED".equals(status)) {
            store.transitionRun(runId, generation(run), status, "CANCEL_REQUESTED".equals(status) ? "CANCELLED" : "FAILED",
                    EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
        }
    }

    @PreDestroy
    public void close() {
        closing = true;
        workers.shutdownNow();
        synchronized (lifecycle) {
            for (Execution execution : active.values()) {
                if (execution.process != null) stopWorker(execution);
                if (!execution.started) {
                    try { failBeforeStart(execution.runId); }
                    catch (RuntimeException unsafe) { LOG.warn("ETL queued reservation retained on shutdown: runId={}", execution.runId); }
                }
            }
        }
        try { workers.awaitTermination(5L, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        deadlines.shutdownNow();
        postRunNotifier.shutdownNow();
    }

    private String nonce() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        StringBuilder value = new StringBuilder(64);
        for (byte item : bytes) value.append(String.format(Locale.ROOT, "%02x", item & 255));
        return value.toString();
    }

    private static boolean stopWorker(Execution execution) {
        Process process = execution.process;
        if (process == null) return true;
        boolean interrupted = Thread.interrupted();
        try {
            close(process.getOutputStream());
            if (process.isAlive()) process.destroyForcibly();
            return process.waitFor(10L, TimeUnit.SECONDS) && !process.isAlive();
        } catch (InterruptedException stopped) {
            interrupted = true;
            return false;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static long generation(Map<String, Object> run) { return ((Number) run.get("executionGeneration")).longValue(); }
    private static EtlFlowException failure(String code, int status) { return new EtlFlowException(code, status); }
    private static void close(java.io.Closeable stream) { try { stream.close(); } catch (IOException ignored) { } }
    private void captureStderr(String runId, InputStream input) {
        if (input == null) return;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(input, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            int count = 0;
            while ((line = reader.readLine()) != null) {
                if (observabilityService != null && count < 64 && !line.trim().isEmpty()) {
                    String clipped = line.length() > 512 ? line.substring(0, 512) : line;
                    observabilityService.publishRunLog(runId, "WARN", "worker-stderr", clipped);
                    count++;
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void discard(InputStream input) {
        try { byte[] buffer = new byte[1024]; while (input.read(buffer) >= 0) { } }
        catch (IOException ignored) { }
    }
    private static ThreadFactory daemonThreads(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
    private static final class Execution {
        final String runId;
        volatile boolean started;
        volatile Process process;
        // Guarded by this invocation, never shared with reruns or a later claimant.
        boolean stopping;
        boolean hardDeadline;
        boolean workerEof;
        boolean reject;
        boolean launchAttempted;
        long generation;
        String snapshotHash;
        Execution(String runId) { this.runId = runId; }
    }

    /** Minted only by execute's final block after a claimed invocation never entered launch. */
    static final class UnstartedExecution {
        private final EtlFlowStore owner;
        private final String runId, snapshotHash;
        private final long generation;
        private UnstartedExecution(EtlRunService service, Execution execution) {
            if (!execution.reject || execution.launchAttempted || execution.process != null
                    || execution.generation < 2L || execution.snapshotHash == null) {
                throw new IllegalStateException("ETL_WORKER_LAUNCH_UNRESOLVED");
            }
            owner = service.store; runId = execution.runId; generation = execution.generation;
            snapshotHash = execution.snapshotHash;
        }
        boolean belongsTo(EtlFlowStore store) { return owner == store; }
        String runId() { return runId; }
        long generation() { return generation; }
        String snapshotHash() { return snapshotHash; }
    }
}
