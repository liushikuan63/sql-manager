package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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

/**
 * Bounded in-memory execution service for EXP-07 read-only node sample previews.
 * Never writes management run/lock tables, never opens target sinks, and marks
 * cleanupState=CLEANED only after the child worker process has exited.
 */
@Service
public class EtlPreviewService {
    private static final Logger LOG = LoggerFactory.getLogger(EtlPreviewService.class);
    private static final JsonNodeFactory EXACT_NODES = JsonNodeFactory.withExactBigDecimals(true);
    private static final int MAX_RETAINED_PREVIEWS = 64;
    private static final int MAX_IDEMPOTENCY_ENTRIES = 128;
    private static final Set<String> TERMINAL = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("SUCCEEDED", "FAILED", "CANCELLED")));

    interface WorkerLauncher {
        Process launch(String[] command) throws IOException;
    }

    private final EtlFlowStore store;
    private final EtlPreviewCompiler compiler;
    private final EtlFileStore fileStore;
    private final EtlHttpPolicy httpPolicy;
    private final DataSourceMapper dataSources;
    private final DataSourcePasswordCipher cipher;
    private volatile com.sqlmanager.common.security.DataSourceCredentialResolver credentialResolver;
    private final RuntimeExecutionGate gate;
    private volatile com.sqlmanager.common.driver.JdbcDriverStore driverStore;
    private final String javaExecutable;
    private final String workerJar;
    private final WorkerLauncher launcher;
    private final SecureRandom random = new SecureRandom();
    private final Object stateLock = new Object();
    private final LinkedHashMap<String, PreviewSession> sessions = new LinkedHashMap<>();
    private final LinkedHashMap<String, IdempotencyRecord> idempotency = new LinkedHashMap<>();
    private final ConcurrentMap<String, PreviewSession> active = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4),
            daemonThreads("etl-preview-"), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(
            daemonThreads("etl-preview-deadline-"));
    private volatile boolean closing;

    @Autowired
    public EtlPreviewService(EtlFlowStore store, EtlPreviewCompiler compiler, EtlFileStore fileStore,
                             EtlHttpPolicy httpPolicy,
                             DataSourceMapper dataSources, DataSourcePasswordCipher cipher,
                             RuntimeExecutionGate gate,
                             @Value("${app.etl.java-executable:}") String javaExecutable,
                             @Value("${app.etl.worker-jar:}") String workerJar) {
        this(store, compiler, fileStore, httpPolicy, dataSources, cipher, gate,
                javaExecutable, workerJar, null);
    }

    EtlPreviewService(EtlFlowStore store, EtlPreviewCompiler compiler, EtlFileStore fileStore,
                      EtlHttpPolicy httpPolicy,
                      DataSourceMapper dataSources, DataSourcePasswordCipher cipher,
                      RuntimeExecutionGate gate, String javaExecutable, String workerJar,
                      WorkerLauncher customLauncher) {
        this.store = store;
        this.compiler = compiler;
        this.fileStore = fileStore;
        this.httpPolicy = httpPolicy;
        this.dataSources = dataSources;
        this.cipher = cipher;
        this.credentialResolver = null;
        this.gate = gate;
        this.javaExecutable = javaExecutable;
        this.workerJar = workerJar;
        this.launcher = customLauncher != null ? customLauncher : new WorkerLauncher() {
            @Override
            public Process launch(String[] command) throws IOException {
                ProcessBuilder pb = new ProcessBuilder(
                        command[0], "-Xms32m", "-Xmx256m", "-Dfile.encoding=UTF-8", "-jar", command[1]);
                pb.environment().put("SQL_MANAGER_ETL_NODE_DIAGNOSTICS", "1");
                pb.environment().put("SQL_MANAGER_ETL_PREVIEW", "1");
                return pb.start();
            }
        };
    }

    @Autowired(required = false)
    public void setCredentialResolver(com.sqlmanager.common.security.DataSourceCredentialResolver value) {
        this.credentialResolver = value;
    }

    @Autowired(required = false)
    public void setDriverStore(com.sqlmanager.common.driver.JdbcDriverStore driverStore) {
        this.driverStore = driverStore;
    }

    public ObjectNode createPreview(long actorId, String flowId, long expectedRevision, String nodeId,
                                    JsonNode rawBudgets, String idempotencyKey) {
        gate.assertReady();
        if (closing) throw new EtlFlowException("ETL_RUNTIME_UNAVAILABLE", 503);
        ObjectNode requestEnvelope = EXACT_NODES.objectNode()
                .put("flowId", flowId)
                .put("expectedRevision", expectedRevision)
                .put("nodeId", nodeId);
        if (rawBudgets != null) requestEnvelope.set("budgets", rawBudgets.deepCopy());
        String requestHash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(requestEnvelope).toString());
        String idemKey = actorId + ":" + flowId + ":" + EtlJdbcCompiler.hash(idempotencyKey);

        synchronized (stateLock) {
            IdempotencyRecord existing = idempotency.get(idemKey);
            if (existing != null) {
                if (!existing.requestHash.equals(requestHash)) {
                    throw new EtlFlowException("ETL_IDEMPOTENCY_CONFLICT", 409);
                }
                return existing.acceptedResponse.deepCopy();
            }
        }

        String[] command = installation();
        Map<String, Object> draft = store.getDraftForValidation(flowId, expectedRevision);
        JsonNode definition = (JsonNode) draft.get("definition");
        EtlPreviewCompiler.CompiledPreview compiled = compiler.compile(definition, nodeId, rawBudgets);

        String previewId = UUID.randomUUID().toString();
        String nonce = randomHex32();
        ObjectNode startFrame = buildStartFrame(previewId, compiled, nonce);
        PreviewSession session = new PreviewSession(previewId, flowId, actorId, expectedRevision, compiled, nonce, startFrame);

        synchronized (stateLock) {
            IdempotencyRecord existing = idempotency.get(idemKey);
            if (existing != null) {
                if (!existing.requestHash.equals(requestHash)) {
                    throw new EtlFlowException("ETL_IDEMPOTENCY_CONFLICT", 409);
                }
                return existing.acceptedResponse.deepCopy();
            }
            pruneLocked();
            if (sessions.size() >= MAX_RETAINED_PREVIEWS) {
                throw new EtlFlowException("ETL_PREVIEW_BUSY", 409);
            }
            active.put(previewId, session);
            try {
                workers.execute(new Runnable() {
                    @Override public void run() { executeSession(session, command); }
                });
            } catch (RejectedExecutionException full) {
                active.remove(previewId, session);
                throw new EtlFlowException("ETL_PREVIEW_BUSY", 409);
            }
            sessions.put(previewId, session);
            ObjectNode accepted = session.toJson();
            if (idempotency.size() >= MAX_IDEMPOTENCY_ENTRIES) {
                Iterator<String> it = idempotency.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); }
            }
            idempotency.put(idemKey, new IdempotencyRecord(requestHash, accepted));
            return accepted.deepCopy();
        }
    }

    public ObjectNode getPreview(long actorId, String role, String flowId, String previewId) {
        gate.assertReady();
        PreviewSession session = findAuthorized(actorId, role, flowId, previewId);
        return session.toJson();
    }

    public ObjectNode cancelPreview(long actorId, String role, String flowId, String previewId) {
        gate.assertReady();
        PreviewSession session = findAuthorized(actorId, role, flowId, previewId);
        session.requestCancel();
        session.awaitCleaned(2000L);
        return session.toJson();
    }

    @PreDestroy
    public void shutdown() {
        closing = true;
        for (PreviewSession session : active.values()) {
            session.requestCancel();
        }
        workers.shutdownNow();
        deadlines.shutdownNow();
    }

    private PreviewSession findAuthorized(long actorId, String role, String flowId, String previewId) {
        if (flowId == null || previewId == null) throw new EtlFlowException("ETL_NOT_FOUND", 404);
        PreviewSession session;
        synchronized (stateLock) {
            session = sessions.get(previewId);
        }
        if (session == null || !session.flowId.equals(flowId)) {
            throw new EtlFlowException("ETL_NOT_FOUND", 404);
        }
        if (!"ADMIN".equals(role) && session.actorId != actorId) {
            throw new EtlFlowException("ETL_PREVIEW_FORBIDDEN", 403);
        }
        return session;
    }

    private void pruneLocked() {
        if (sessions.size() < MAX_RETAINED_PREVIEWS) return;
        Iterator<Map.Entry<String, PreviewSession>> it = sessions.entrySet().iterator();
        while (sessions.size() >= MAX_RETAINED_PREVIEWS && it.hasNext()) {
            PreviewSession candidate = it.next().getValue();
            if (candidate.isCleanedTerminal()) {
                it.remove();
            }
        }
    }

    private void executeSession(final PreviewSession session, String[] command) {
        Process process = null;
        ScheduledFuture<?> timeoutTask = null;
        try {
            if (session.isCancelRequested() || closing || !gate.isReady()) {
                session.failBeforeWorker(session.isCancelRequested() ? "CANCELLED" : "ETL_RUNTIME_UNAVAILABLE");
                return;
            }
            process = launcher.launch(command);
            session.attachProcess(process);
            final Process owned = process;
            timeoutTask = deadlines.schedule(new Runnable() {
                @Override
                public void run() {
                    session.markTimedOut();
                    destroyOwned(owned);
                }
            }, session.compiled.timeoutSeconds + 5L, TimeUnit.SECONDS);

            try (InputStream rawIn = new BufferedInputStream(process.getInputStream());
                 OutputStream rawOut = process.getOutputStream()) {
                EtlWorkerProtocol.Handshake hello = EtlWorkerProtocol.readHandshake(rawIn, true, false, true);
                if (hello.diagnosticsVersion != EtlNodeDiagnostics.VERSION
                        || hello.previewVersion != EtlWorkerProtocol.PREVIEW_VERSION) {
                    throw new IOException("ETL_WORKER_PROTOCOL_FAILED");
                }
                EtlWorkerProtocol protocol = new EtlWorkerProtocol(
                        session.previewId, 1L, session.compiled.snapshotHash, session.nonce);
                protocol.enablePreview(hello, session.startFrame, session.compiled);
                ObjectNode sealed = EtlWorkerProtocol.sealStart(session.startFrame, hello.key, random);
                EtlWorkerProtocol.write(sealed, EtlWorkerProtocol.START_BYTES, rawOut);

                boolean resultReceived = false;
                for (;;) {
                    ObjectNode frame = protocol.read(rawIn);
                    if (frame == null) break;
                    String type = frame.get("type").textValue();
                    if ("MAY_WRITE".equals(type)) {
                        String decision = session.isCancelRequested() ? "CANCELLED"
                                : (!gate.isReady() ? "LEASE_LOST" : "ACKNOWLEDGED");
                        protocol.acknowledge(frame, decision, rawOut);
                    } else if ("PREVIEW_RESULT".equals(type)) {
                        session.applyWorkerResult(frame);
                        protocol.acknowledge(frame, "ACKNOWLEDGED", rawOut);
                        resultReceived = true;
                        break;
                    } else {
                        throw new IOException("ETL_WORKER_PROTOCOL_FAILED");
                    }
                }
                if (!resultReceived) {
                    session.applyTransportFailure("ETL_WORKER_EXECUTION_STOPPED");
                }
            }
        } catch (Throwable failure) {
            LOG.warn("ETL preview stopped: previewId={}, type={}", session.previewId, failure.getClass().getSimpleName());
            session.applyTransportFailure("ETL_WORKER_EXECUTION_STOPPED");
        } finally {
            if (timeoutTask != null) timeoutTask.cancel(false);
            if (process != null) {
                destroyAndAwait(process);
            }
            active.remove(session.previewId, session);
            session.markCleaned();
        }
    }

    private ObjectNode buildStartFrame(String previewId, EtlPreviewCompiler.CompiledPreview compiled, String nonce) {
        ObjectNode start = EXACT_NODES.objectNode()
                .put("protocolVersion", 1)
                .put("type", "START")
                .put("runId", previewId)
                .put("generation", 1L)
                .put("snapshotHash", compiled.snapshotHash)
                .put("nonce", nonce)
                .put("diagnosticsVersion", EtlNodeDiagnostics.VERSION)
                .put("previewVersion", EtlWorkerProtocol.PREVIEW_VERSION);
        start.set("snapshot", compiled.snapshot.deepCopy());

        JsonNode source = compiled.snapshot.path("plan").path("source");
        if ("FILE_SOURCE".equals(compiled.sourceKind)) {
            String assetId = source.get("assetId").textValue();
            long sizeBytes = source.get("sizeBytes").longValue();
            String sha256 = source.get("sha256").textValue();
            String storageIdentity = source.get("storageIdentity").textValue();
            Map<String, Object> bootstrap = fileStore.bootstrap(assetId, sizeBytes, sha256, storageIdentity);
            ObjectNode fileNode = EXACT_NODES.objectNode()
                    .put("assetId", (String) bootstrap.get("assetId"))
                    .put("sizeBytes", ((Number) bootstrap.get("sizeBytes")).longValue())
                    .put("sha256", (String) bootstrap.get("sha256"))
                    .put("storageIdentity", (String) bootstrap.get("storageIdentity"))
                    .put("root", (String) bootstrap.get("root"));
            start.set("file", fileNode);
        } else if ("HTTP_SOURCE".equals(compiled.sourceKind)) {
            Map<String, Object> bootstrap = httpPolicy.bootstrap(
                    source.get("url").textValue(),
                    source.get("origin").textValue(),
                    source.get("policyId").textValue(),
                    source.get("policyHash").textValue());
            ObjectNode httpNode = EXACT_NODES.objectNode()
                    .put("policyId", (String) bootstrap.get("policyId"))
                    .put("policyHash", (String) bootstrap.get("policyHash"));
            ArrayNode origins = httpNode.putArray("allowedOrigins");
            @SuppressWarnings("unchecked")
            Iterable<String> allowed = (Iterable<String>) bootstrap.get("allowedOrigins");
            for (String origin : allowed) origins.add(origin);
            start.set("http", httpNode);
        }

        ArrayNode credentials = start.putArray("connections");
        for (JsonNode ref : compiled.snapshot.withArray("connections")) {
            long dsId = ref.get("id").longValue();
            DataSource ds = dataSources.selectById(dsId);
            if (ds == null || Integer.valueOf(1).equals(ds.getDeleted())) {
                throw new EtlFlowException("ETL_CONNECTION_NOT_FOUND", 404);
            }
            try {
                if (credentialResolver != null) credentialResolver.assertLegacySnapshotCredentialUnchanged(ds);
            } catch (RuntimeException unproven) {
                throw new EtlFlowException("ETL_CONNECTION_CHANGED", 409);
            }
            if (!EtlJdbcCompiler.configurationHash(ds).equals(ref.path("configurationHash").asText())) {
                throw new EtlFlowException("ETL_CONNECTION_CHANGED", 409);
            }
            String dialect = ds.getDbType() == null ? "" : ds.getDbType().toUpperCase(Locale.ROOT);
            boolean supportedDialect = "MYSQL".equals(dialect) || "POSTGRESQL".equals(dialect)
                    || "ORACLE".equals(dialect) || "SQLSERVER".equals(dialect)
                    || "CLICKHOUSE".equals(dialect) || "DAMENG".equals(dialect) || "KINGBASE".equals(dialect);
            if (!supportedDialect) {
                throw new EtlFlowException("ETL_CONNECTOR_UNAVAILABLE", 422);
            }
            try {
                String password = credentialResolver == null
                        ? cipher.decrypt(ds.getPassword()) : credentialResolver.password(ds);
                credentials.addObject()
                        .put("id", dsId)
                        .put("url", JdbcUtil.buildJdbcUrl(dialect, ds.getHost(), ds.getPort(), ds.getDbName()))
                        .put("username", ds.getUsername() == null ? "" : ds.getUsername())
                        .put("password", password == null ? "" : password);
                ObjectNode connNode = (ObjectNode) credentials.get(credentials.size() - 1);
                if (driverStore != null) {
                    com.sqlmanager.common.driver.ImportedJdbcDriver importedDriver = driverStore.find(ds.getDbType());
                    if (importedDriver == null && !dialect.isEmpty()) {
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
                throw new EtlFlowException("ETL_CONNECTION_UNAVAILABLE", 503);
            }
        }
        return start;
    }

    private String[] installation() {
        if (launcher != null && (javaExecutable == null || javaExecutable.startsWith("synthetic:"))) {
            return new String[]{javaExecutable == null ? "" : javaExecutable, workerJar == null ? "" : workerJar};
        }
        try {
            if (javaExecutable == null || workerJar == null
                    || javaExecutable.trim().isEmpty() || workerJar.trim().isEmpty()) {
                throw new EtlFlowException("ETL_WORKER_NOT_CONFIGURED", 503);
            }
            Path java = Paths.get(javaExecutable).normalize();
            Path jar = Paths.get(workerJar).normalize();
            if (!java.isAbsolute() || !jar.isAbsolute() || !Files.isRegularFile(java) || !Files.isRegularFile(jar)) {
                throw new EtlFlowException("ETL_WORKER_NOT_CONFIGURED", 503);
            }
            return new String[]{java.toString(), jar.toString()};
        } catch (EtlFlowException known) {
            throw known;
        } catch (RuntimeException invalid) {
            throw new EtlFlowException("ETL_WORKER_NOT_CONFIGURED", 503);
        }
    }

    private String randomHex32() {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : raw) sb.append(String.format(Locale.ROOT, "%02x", b & 255));
        return sb.toString();
    }

    private static void destroyOwned(Process process) {
        if (process == null) return;
        try {
            if (process.isAlive()) process.destroyForcibly();
        } catch (RuntimeException ignored) { }
    }

    private static void destroyAndAwait(Process process) {
        try {
            if (process.isAlive()) {
                process.destroy();
                if (!process.waitFor(1500L, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(3000L, TimeUnit.MILLISECONDS);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            destroyOwned(process);
        } catch (RuntimeException ignored) { }
    }

    private static ThreadFactory daemonThreads(final String prefix) {
        final AtomicInteger seq = new AtomicInteger();
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
    }

    private static final class IdempotencyRecord {
        final String requestHash;
        final ObjectNode acceptedResponse;
        IdempotencyRecord(String requestHash, ObjectNode acceptedResponse) {
            this.requestHash = requestHash;
            this.acceptedResponse = acceptedResponse.deepCopy();
        }
    }

    private static final class PreviewSession {
        final String previewId;
        final String flowId;
        final long actorId;
        final long draftRevision;
        final EtlPreviewCompiler.CompiledPreview compiled;
        final String nonce;
        final ObjectNode startFrame;

        private String status = "RUNNING";
        private String cleanupState = "ACTIVE";
        private String failureCode;
        private Long readRows;
        private Integer sampleRows;
        private Long valueBytes;
        private Long elapsedMillis;
        private boolean truncated;
        private String truncationReason = "NONE";
        private ArrayNode rows;
        private ObjectNode nodeDiagnostics;
        private boolean cancelRequested;
        private boolean timedOut;
        private Process process;

        PreviewSession(String previewId, String flowId, long actorId, long draftRevision,
                       EtlPreviewCompiler.CompiledPreview compiled, String nonce, ObjectNode startFrame) {
            this.previewId = previewId;
            this.flowId = flowId;
            this.actorId = actorId;
            this.draftRevision = draftRevision;
            this.compiled = compiled;
            this.nonce = nonce;
            this.startFrame = startFrame;
        }

        synchronized void attachProcess(Process child) {
            this.process = child;
            if (cancelRequested) {
                destroyOwned(child);
            }
        }

        synchronized boolean isCancelRequested() {
            return cancelRequested;
        }

        synchronized void markTimedOut() {
            if (!TERMINAL.contains(status)) {
                timedOut = true;
                cleanupState = "CLEANING";
            }
        }

        synchronized void requestCancel() {
            if (TERMINAL.contains(status)) return;
            cancelRequested = true;
            status = "CANCEL_REQUESTED";
            cleanupState = "CLEANING";
            if (process != null) {
                destroyOwned(process);
            }
        }

        synchronized void failBeforeWorker(String code) {
            if ("CANCELLED".equals(code) || cancelRequested) {
                status = "CANCELLED";
                failureCode = "CANCELLED";
            } else {
                status = "FAILED";
                failureCode = code;
            }
            truncated = false;
            truncationReason = "NONE";
            rows = null;
        }

        synchronized void applyWorkerResult(ObjectNode frame) {
            String workerStatus = frame.get("status").textValue();
            String workerCode = frame.get("code").textValue();
            readRows = Long.valueOf(frame.get("readRows").longValue());
            elapsedMillis = Long.valueOf(frame.get("elapsedMillis").longValue());
            nodeDiagnostics = (ObjectNode) frame.get("diagnostics").deepCopy();

            if ("SUCCEEDED".equals(workerStatus) && !cancelRequested) {
                status = "SUCCEEDED";
                failureCode = null;
                sampleRows = Integer.valueOf(frame.get("sampleRows").intValue());
                valueBytes = Long.valueOf(frame.get("valueBytes").longValue());
                truncated = frame.get("truncated").booleanValue();
                truncationReason = frame.get("truncationReason").textValue();
                rows = (ArrayNode) frame.get("rows").deepCopy();
            } else if ("CANCELLED".equals(workerCode) || cancelRequested) {
                status = "CANCELLED";
                failureCode = "CANCELLED";
                sampleRows = null;
                valueBytes = null;
                truncated = false;
                truncationReason = "NONE";
                rows = null;
            } else {
                status = "FAILED";
                failureCode = timedOut && !"TIMEOUT".equals(workerCode) ? "TIMEOUT" : workerCode;
                sampleRows = null;
                valueBytes = null;
                truncated = false;
                truncationReason = "NONE";
                rows = null;
            }
        }

        synchronized void applyTransportFailure(String fallbackCode) {
            if (TERMINAL.contains(status)) return;
            if (cancelRequested) {
                status = "CANCELLED";
                failureCode = "CANCELLED";
            } else if (timedOut) {
                status = "FAILED";
                failureCode = "TIMEOUT";
            } else {
                status = "FAILED";
                failureCode = fallbackCode;
            }
            truncated = false;
            truncationReason = "NONE";
            rows = null;
        }

        synchronized void markCleaned() {
            if (!TERMINAL.contains(status)) {
                status = cancelRequested ? "CANCELLED" : "FAILED";
                if (failureCode == null) {
                    failureCode = cancelRequested ? "CANCELLED" : (timedOut ? "TIMEOUT" : "ETL_WORKER_EXECUTION_STOPPED");
                }
            }
            if (process == null || !process.isAlive()) {
                cleanupState = "CLEANED";
            }
            notifyAll();
        }

        synchronized void awaitCleaned(long timeoutMillis) {
            long deadline = System.currentTimeMillis() + timeoutMillis;
            while (!"CLEANED".equals(cleanupState)) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) break;
                try {
                    wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        synchronized boolean isCleanedTerminal() {
            return TERMINAL.contains(status) && "CLEANED".equals(cleanupState);
        }

        synchronized ObjectNode toJson() {
            ObjectNode out = EXACT_NODES.objectNode();
            out.put("previewId", previewId);
            out.put("flowId", flowId);
            out.put("draftRevision", draftRevision);
            out.put("nodeId", compiled.targetNodeId);
            out.put("capabilityVersion", compiled.capabilityVersion);
            out.put("status", status);
            out.put("cleanupState", cleanupState);
            if (failureCode == null) out.putNull("failureCode"); else out.put("failureCode", failureCode);
            out.set("budgets", compiled.budgets.deepCopy());
            out.set("outputFields", compiled.outputFields.deepCopy());
            if (readRows == null) out.putNull("readRows"); else out.put("readRows", readRows.longValue());
            if (sampleRows == null) out.putNull("sampleRows"); else out.put("sampleRows", sampleRows.intValue());
            if (valueBytes == null) out.putNull("valueBytes"); else out.put("valueBytes", valueBytes.longValue());
            if (elapsedMillis == null) out.putNull("elapsedMillis"); else out.put("elapsedMillis", elapsedMillis.longValue());
            out.put("truncated", truncated);
            out.put("truncationReason", truncationReason);
            if (rows == null) out.putNull("rows"); else out.set("rows", rows.deepCopy());
            if (nodeDiagnostics == null) out.putNull("nodeDiagnostics"); else out.set("nodeDiagnostics", nodeDiagnostics.deepCopy());
            return out;
        }
    }
}
