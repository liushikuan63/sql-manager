package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * R8-B12 (REQ-R8-18):
 * 1. Post-run automatic reconciliation persisted durably in v12 t_etl_reconcile_report.
 * 2. Standalone dual-table validation decoupled from migration tasks, with read-only repair SQL artifact export.
 *
 * Never masks a source/target query failure as 0 rows or MATCHED, and never auto-executes repair SQL.
 */
@Service
public class EtlReconcileService {

    private static final Logger LOG = LoggerFactory.getLogger(EtlReconcileService.class);
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,127}$");
    private static final int DEFAULT_SAMPLE_LIMIT = 500;
    private static final int MAX_SAMPLE_LIMIT = 2000;

    private final JdbcTemplate jdbc;
    private final DataSourceMapper dataSourceMapper;
    private final JdbcConnectionFactory connectionFactory;
    private final EtlFlowStore flowStore;
    private final ObjectMapper objectMapper;

    @Autowired
    public EtlReconcileService(JdbcTemplate jdbc,
                               @Autowired(required = false) DataSourceMapper dataSourceMapper,
                               @Autowired(required = false) JdbcConnectionFactory connectionFactory,
                               @Autowired(required = false) EtlFlowStore flowStore,
                               ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.dataSourceMapper = dataSourceMapper;
        this.connectionFactory = connectionFactory;
        this.flowStore = flowStore;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    /**
     * Trigger post-run reconciliation for an ETL run and persist result into t_etl_reconcile_report.
     */
    public Map<String, Object> reconcileRun(String runId) {
        if (runId == null || runId.trim().isEmpty()) {
            throw new IllegalArgumentException("runId is required");
        }
        String trimmedRunId = runId.trim();
        if (flowStore == null) {
            throw new IllegalStateException("EtlFlowStore is not configured");
        }
        Map<String, Object> run = flowStore.getRunFacts(trimmedRunId);
        if (run == null || run.isEmpty() || (run.get("id") != null && !trimmedRunId.equals(run.get("id")))) {
            throw new IllegalArgumentException("ETL run not found: " + trimmedRunId);
        }
        ReportRun identity = new ReportRun(trimmedRunId, run);
        if (!EtlFlowStore.terminalForReconciliation(identity.status) || identity.generation == null
                || identity.generation < 1L || identity.hash == null || identity.hash.isEmpty()) {
            throw new EtlFlowException("ETL_RECONCILE_CONFLICT", 409);
        }
        long rejectCount = longVal(run, "rejectedRows");
        long readRows = longVal(run, "readRows");
        long writtenRows = longVal(run, "writtenRows");
        boolean metricsPresent = rejectCount >= 0 && readRows >= 0 && writtenRows >= 0;
        JsonNode snapshot = null;
        boolean multiEndpoint;

        // Attempt JDBC-to-JDBC table reconciliation if snapshot exposes both JDBC endpoints
        try {
            String snapshotJson = run.get("snapshotJson") == null ? null : String.valueOf(run.get("snapshotJson"));
            if ((snapshotJson == null || snapshotJson.trim().isEmpty()) && run.get("flowId") != null && run.get("versionId") != null && flowStore != null) {
                Map<String, Object> version = flowStore.getVersion(String.valueOf(run.get("flowId")), String.valueOf(run.get("versionId")));
                if (version != null && Objects.equals(run.get("snapshotHash"), version.get("snapshotHash")) && version.get("snapshot") instanceof JsonNode) {
                    snapshotJson = ((JsonNode) version.get("snapshot")).toString();
                } else {
                    throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
                }
            }
            if (snapshotJson != null && !snapshotJson.trim().isEmpty()) snapshot = objectMapper.readTree(snapshotJson);
            multiEndpoint = EtlRunFacts.multiEndpoint(snapshot);
            // The RESULT of a fan-in/out counts sink inputs, not rows read from the physical sources.
            // Never pick a single pair from a DAG, open its endpoints or replay its queries.
            if (multiEndpoint) {
                readRows = -1L;
                metricsPresent = false;
            } else if (snapshot != null && EtlRunFacts.completeTableInput(snapshot) && dataSourceMapper != null && connectionFactory != null) {
                JsonNode plan = snapshot.path("plan");
                JsonNode sources = plan.path("sources");
                JsonNode sinks = plan.path("sinks");
                JsonNode source = (sources.isArray() && sources.size() > 0) ? sources.get(0) : plan.path("source");
                JsonNode sink = (sinks.isArray() && sinks.size() > 0) ? sinks.get(0) : plan.path("sink");
                Long srcDsId = endpointId(source);
                Long dstDsId = endpointId(sink);
                if (srcDsId != null || dstDsId != null) {
                    Map<Long, DataSource> validated = validateFrozenConnectionHashes(snapshot);
                    if (srcDsId != null && dstDsId != null && EtlRunFacts.countersApplicable(snapshot)) {
                        // Open the validated objects, not a second (possibly changed) mapper lookup.
                        DataSource src = validated.get(srcDsId), dst = validated.get(dstDsId);
                        try (Connection srcConn = connectionFactory.getConnection(src);
                             Connection dstConn = connectionFactory.getConnection(dst)) {
                            String from = frozenTable(source, src, srcConn, false);
                            String to = frozenTable(sink, dst, dstConn, true);
                            return reconcileConnections(identity, srcConn, from, dstConn, to, rejectCount, DEFAULT_SAMPLE_LIMIT);
                        }
                    }
                }
            }
        } catch (EtlFlowException ex) {
            throw ex;
        } catch (Exception ex) {
            LOG.warn("Snapshot JDBC inspection failed for runId={}, recording ERROR report: {}", trimmedRunId, ex.getMessage());
            return persistErrorReport(identity, rejectCount, "RECONCILE_SNAPSHOT_ERROR: " + ex.getMessage());
        }

        boolean applicable = "SUCCEEDED".equals(run.get("status")) && EtlRunFacts.countersApplicable(snapshot);
        long diffCount = -1L;
        if (applicable && metricsPresent) {
            BigInteger gap = BigInteger.valueOf(readRows).subtract(BigInteger.valueOf(writtenRows))
                    .subtract(BigInteger.valueOf(rejectCount)).abs();
            if (gap.bitLength() < 64) diffCount = gap.longValue();
        }
        String status = diffCount < 0 ? "INCOMPLETE" : diffCount == 0 ? "COUNTER_ONLY" : "MISMATCH";
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("mode", "COUNTER_BASED");
        detail.put("coverageMode", "COUNTERS_ONLY");
        detail.put("scanComplete", false);
        detail.put("readRows", measured(readRows));
        detail.put("writtenRows", measured(writtenRows));
        detail.put("rejectCount", measured(rejectCount));
        detail.put("matched", false);
        detail.put("metricsPresent", metricsPresent);
        detail.put("counterApplicable", applicable);
        if (diffCount < 0) detail.put("inconclusiveReason", multiEndpoint ? "MULTI_ENDPOINT" : !applicable ? "COUNTERS_NOT_APPLICABLE"
                : !metricsPresent ? "MISSING_COUNTERS" : "COUNTER_OVERFLOW");
        return persistReport(identity, readRows, writtenRows, rejectCount, diffCount, status, detail);
    }

    private Map<Long, DataSource> validateFrozenConnectionHashes(JsonNode snapshot) {
        JsonNode refs = snapshot.path("connections");
        if (!refs.isArray() || refs.isEmpty()) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
        JsonNode plan = snapshot.path("plan");
        Set<Long> expectedIds = new java.util.HashSet<>();
        collectConnectionIds(plan.path("source"), expectedIds);
        collectConnectionIds(plan.path("sink"), expectedIds);
        JsonNode sources = plan.path("sources");
        if (sources.isArray()) for (JsonNode source : sources) collectConnectionIds(source, expectedIds);
        JsonNode sinks = plan.path("sinks");
        if (sinks.isArray()) for (JsonNode sink : sinks) collectConnectionIds(sink, expectedIds);
        Map<Long, DataSource> validated = new LinkedHashMap<>();
        for (JsonNode ref : refs) {
            JsonNode key = ref.path("id");
            if (!key.isIntegralNumber() || !key.canConvertToLong()) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
            long id = key.longValue();
            if (id < 1L || validated.containsKey(id)) throw new IllegalStateException("ETL_CONNECTION_CHANGED");
            DataSource current = dataSourceMapper.selectById(id);
            if (current == null || !Long.valueOf(id).equals(current.getId()) || !Integer.valueOf(0).equals(current.getDeleted())
                    || !EtlJdbcCompiler.configurationHash(current).equals(ref.path("configurationHash").asText())
                    || !ref.path("credentialRef").asText("").equals("datasource:" + id)) {
                throw new IllegalStateException("ETL_CONNECTION_CHANGED");
            }
            validated.put(id, current);
        }
        if (!validated.keySet().equals(expectedIds)) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
        return validated;
    }

    private static void collectConnectionIds(JsonNode endpoint, Set<Long> expectedIds) {
        Long id = endpointId(endpoint);
        if (id != null) expectedIds.add(id);
    }

    /**
     * Execute real JDBC count + canonical row checksum reconciliation between source & target tables.
     * Any query failure persists status=ERROR (never 0/MATCHED).
     */
    public Map<String, Object> reconcileJdbcTables(String runId,
                                                   Long sourceDataSourceId,
                                                   String sourceSchema,
                                                   String sourceTable,
                                                   Long targetDataSourceId,
                                                   String targetSchema,
                                                   String targetTable,
                                                   long rejectCount,
                                                   int sampleLimit) {
        return reconcileJdbcTables(new ReportRun(runId, null), sourceDataSourceId, sourceSchema, sourceTable,
                targetDataSourceId, targetSchema, targetTable, rejectCount, sampleLimit);
    }

    private Map<String, Object> reconcileJdbcTables(ReportRun runId, Long sourceDataSourceId, String sourceSchema,
                                                  String sourceTable, Long targetDataSourceId, String targetSchema,
                                                  String targetTable, long rejectCount, int sampleLimit) {
        if (dataSourceMapper == null || connectionFactory == null) {
            return persistErrorReport(runId, rejectCount, "JDBC connection factory unavailable");
        }
        DataSource srcDs = dataSourceMapper.selectById(sourceDataSourceId);
        DataSource dstDs = dataSourceMapper.selectById(targetDataSourceId);
        if (srcDs == null || dstDs == null
                || !Integer.valueOf(0).equals(srcDs.getDeleted())
                || !Integer.valueOf(0).equals(dstDs.getDeleted())) {
            return persistErrorReport(runId, rejectCount, "Source or target datasource not found");
        }
        String qualifiedSrc = qualifyTable(srcDs, sourceSchema, sourceTable);
        String qualifiedDst = qualifyTable(dstDs, targetSchema, targetTable);
        int boundedLimit = Math.max(1, Math.min(sampleLimit <= 0 ? DEFAULT_SAMPLE_LIMIT : sampleLimit, MAX_SAMPLE_LIMIT));

        try (Connection srcConn = connectionFactory.getConnection(srcDs);
             Connection dstConn = connectionFactory.getConnection(dstDs)) {
            return reconcileConnections(runId, srcConn, qualifiedSrc, dstConn, qualifiedDst, rejectCount, boundedLimit);
        } catch (EtlFlowException ex) {
            throw ex;
        } catch (Exception ex) {
            return persistErrorReport(runId, rejectCount, "JDBC_RECONCILE_FAILED: " + ex.getMessage());
        }
    }

    /**
     * Package-visible helper also used directly by unit tests with isolated H2 connections.
     */
    public Map<String, Object> reconcileConnections(String runId,
                                                    Connection srcConn,
                                                    String qualifiedSrc,
                                                    Connection dstConn,
                                                    String qualifiedDst,
                                                    long rejectCount,
                                                    int sampleLimit) {
        return reconcileConnections(new ReportRun(runId, null), srcConn, qualifiedSrc, dstConn, qualifiedDst,
                rejectCount, sampleLimit);
    }

    private Map<String, Object> reconcileConnections(ReportRun runId, Connection srcConn, String qualifiedSrc,
                                                       Connection dstConn, String qualifiedDst, long rejectCount, int sampleLimit) {
        int boundedLimit = Math.max(1, Math.min(sampleLimit <= 0 ? DEFAULT_SAMPLE_LIMIT : sampleLimit, MAX_SAMPLE_LIMIT));
        try {
            TableShape source = inspectTable(srcConn, qualifiedSrc);
            TableShape target = inspectTable(dstConn, qualifiedDst);
            String sourceSchemaFingerprint = source.fingerprint;
            String targetSchemaFingerprint = target.fingerprint;
            long srcCount = queryCount(srcConn, qualifiedSrc);
            long dstCount = queryCount(dstConn, qualifiedDst);
            if (!sourceSchemaFingerprint.equals(targetSchemaFingerprint) || !source.labels.equals(target.labels)) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("mode", "JDBC_TABLE_CHECKSUM");
                detail.put("sourceTable", qualifiedSrc);
                detail.put("targetTable", qualifiedDst);
                detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
                detail.put("targetSchemaFingerprint", targetSchemaFingerprint);
                detail.put("coverageMode", "COUNTERS_ONLY");
                detail.put("scanComplete", false);
                detail.put("schemaCompatible", false);
                detail.put("matched", false);
                detail.put("inconclusiveReason", "SCHEMA_FINGERPRINT_MISMATCH");
                return persistReport(runId, srcCount, dstCount, rejectCount, 1L, "MISMATCH", detail);
            }
            if (srcCount != dstCount) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("mode", "JDBC_TABLE_CHECKSUM");
                detail.put("sourceTable", qualifiedSrc);
                detail.put("targetTable", qualifiedDst);
                detail.put("coverageMode", "COUNTERS_ONLY");
                detail.put("scanComplete", false);
                detail.put("matched", false);
                detail.put("schemaCompatible", true);
                detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
                detail.put("targetSchemaFingerprint", targetSchemaFingerprint);

                detail.put("sampledRowsSource", 0);
                detail.put("sampledRowsTarget", 0);
                return persistReport(runId, srcCount, dstCount, rejectCount, Math.abs(srcCount - dstCount), "MISMATCH", detail);
            }
            if (srcCount > boundedLimit) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("mode", "JDBC_TABLE_CHECKSUM");
                detail.put("sourceTable", qualifiedSrc);
                detail.put("targetTable", qualifiedDst);
                detail.put("coverageMode", "BOUNDED_SAMPLE");
                detail.put("scanComplete", false);
                detail.put("matched", false);
                detail.put("schemaCompatible", true);
                detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
                detail.put("targetSchemaFingerprint", targetSchemaFingerprint);

                detail.put("sampledRowsSource", 0);
                detail.put("sampledRowsTarget", 0);
                detail.put("inconclusiveReason", "STABLE_SHARED_KEY_REQUIRED");
                return persistReport(runId, srcCount, dstCount, rejectCount, -1L, "INCOMPLETE", detail);
            }
            List<Map<String, Object>> srcRows = queryOrderedRows(srcConn, qualifiedSrc, source, 0, boundedLimit + 1);
            List<Map<String, Object>> dstRows = queryOrderedRows(dstConn, qualifiedDst, target, 0, boundedLimit + 1);
            boolean sourceComplete = srcRows.size() <= boundedLimit;
            boolean targetComplete = dstRows.size() <= boundedLimit;
            if (!sourceComplete) srcRows = new ArrayList<>(srcRows.subList(0, boundedLimit));
            if (!targetComplete) dstRows = new ArrayList<>(dstRows.subList(0, boundedLimit));
            boolean countMatchesScan = srcRows.size() == srcCount && dstRows.size() == dstCount;
            if (!countMatchesScan) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("mode", "JDBC_TABLE_CHECKSUM");
                detail.put("sourceTable", qualifiedSrc);
                detail.put("targetTable", qualifiedDst);
                detail.put("coverageMode", "INCONSISTENT_SNAPSHOT");
                detail.put("scanComplete", false);
                detail.put("matched", false);
                detail.put("schemaCompatible", true);
                detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
                detail.put("targetSchemaFingerprint", targetSchemaFingerprint);
                detail.put("sampledRowsSource", srcRows.size());
                detail.put("sampledRowsTarget", dstRows.size());
                detail.put("inconclusiveReason", "CONCURRENT_MUTATION_DETECTED");
                return persistReport(runId, srcCount, dstCount, rejectCount,
                        Math.max(Math.abs(srcCount - srcRows.size()), Math.abs(dstCount - dstRows.size())),
                        "INCOMPLETE", detail);
            }
            String sourceChecksum = canonicalChecksum(srcRows);
            String dstChecksum = canonicalChecksum(dstRows);
            boolean checksumMatched = sourceChecksum.equals(dstChecksum);
            long rowDiff = Math.abs(srcCount - dstCount);
            long diffCount = rowDiff > 0L ? rowDiff : (checksumMatched ? 0L : 1L);
            boolean fullCoverage = sourceComplete && targetComplete && countMatchesScan;
            boolean matched = fullCoverage && srcCount == dstCount && checksumMatched && rejectCount == 0L;
            String status = matched ? "MATCHED" : (rowDiff > 0L || !checksumMatched || rejectCount > 0L ? "MISMATCH" : "INCOMPLETE");
            Map<String, Object> detail = new LinkedHashMap<>();
            if (rejectCount < 0 && checksumMatched) detail.put("inconclusiveReason", "MISSING_REJECT_COUNT");
            detail.put("mode", "JDBC_TABLE_CHECKSUM");
            detail.put("sourceTable", qualifiedSrc);
            detail.put("targetTable", qualifiedDst);
            detail.put("sourceChecksum", sourceChecksum);
            detail.put("targetChecksum", dstChecksum);
            detail.put("checksumMatched", checksumMatched);
            detail.put("schemaCompatible", true);
            detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
            detail.put("targetSchemaFingerprint", targetSchemaFingerprint);

            detail.put("sampledRowsSource", srcRows.size());
            detail.put("sampledRowsTarget", dstRows.size());
            detail.put("coverageMode", fullCoverage ? "FULL" : "BOUNDED_SAMPLE");
            detail.put("scanComplete", fullCoverage);
            detail.put("matched", matched);
            return persistReport(runId, srcCount, dstCount, rejectCount, diffCount, status, detail);
        } catch (EtlFlowException ex) {
            throw ex;
        } catch (Exception ex) {
            return persistErrorReport(runId, rejectCount, "JDBC_QUERY_FAILED: " + ex.getMessage());
        }
    }

    /**
     * R8-B12: Free dual-table validation (no migration task required) + read-only repair SQL artifact generation.
     */
    public Map<String, Object> runStandaloneValidation(Long sourceDataSourceId,
                                                       String sourceSchema,
                                                       String sourceTable,
                                                       Long targetDataSourceId,
                                                       String targetSchema,
                                                       String targetTable,
                                                       String primaryKey,
                                                       Integer sampleLimit) {
        if (sourceDataSourceId == null || targetDataSourceId == null) {
            throw new IllegalArgumentException("sourceDataSourceId and targetDataSourceId are required");
        }
        if (dataSourceMapper == null || connectionFactory == null) {
            throw new IllegalStateException("JDBC connection factory unavailable");
        }
        DataSource srcDs = dataSourceMapper.selectById(sourceDataSourceId);
        DataSource dstDs = dataSourceMapper.selectById(targetDataSourceId);
        if (srcDs == null || dstDs == null
                || !Integer.valueOf(0).equals(srcDs.getDeleted())
                || !Integer.valueOf(0).equals(dstDs.getDeleted())) {
            throw new IllegalArgumentException("Source or target datasource not found");
        }
        String qualifiedSrc = qualifyTable(srcDs, sourceSchema, sourceTable);
        String qualifiedDst = qualifyTable(dstDs, targetSchema, targetTable);
        int boundedLimit = sampleLimit == null ? DEFAULT_SAMPLE_LIMIT : Math.max(1, Math.min(sampleLimit, MAX_SAMPLE_LIMIT));

        try (Connection srcConn = connectionFactory.getConnection(srcDs);
             Connection dstConn = connectionFactory.getConnection(dstDs)) {
            return runStandaloneOnConnections(srcConn, sourceSchema, sourceTable, qualifiedSrc,
                    dstConn, targetSchema, targetTable, qualifiedDst, primaryKey, boundedLimit);
        } catch (Exception ex) {
            throw new IllegalStateException("Standalone validation JDBC query failed: " + ex.getMessage(), ex);
        }
    }

    /**
     * Core standalone dual-table comparison on real JDBC connections (callable in unit tests too).
     * Throws SQLException on query error — never returns 0/MATCHED on query failure.
     */
    public Map<String, Object> runStandaloneOnConnections(Connection srcConn,
                                                          String sourceSchema,
                                                          String sourceTable,
                                                          String qualifiedSrc,
                                                          Connection dstConn,
                                                          String targetSchema,
                                                          String targetTable,
                                                          String qualifiedDst,
                                                          String explicitPrimaryKey,
                                                          int sampleLimit) throws SQLException {
        String jobId = "standalone-" + UUID.randomUUID().toString();
        int boundedLimit = Math.max(1, Math.min(sampleLimit <= 0 ? DEFAULT_SAMPLE_LIMIT : sampleLimit, MAX_SAMPLE_LIMIT));

        long srcCount = queryCount(srcConn, qualifiedSrc);
        long dstCount = queryCount(dstConn, qualifiedDst);
        TableShape source = inspectTable(srcConn, qualifiedSrc);
        TableShape target = inspectTable(dstConn, qualifiedDst);
        String sourceSchemaFingerprint = source.fingerprint;
        String targetSchemaFingerprint = target.fingerprint;
        if (!sourceSchemaFingerprint.equals(targetSchemaFingerprint) || !source.labels.equals(target.labels)) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("mode", "STANDALONE_DUAL_TABLE");
            detail.put("sourceTable", qualifiedSrc);
            detail.put("targetTable", qualifiedDst);
            detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
            detail.put("targetSchemaFingerprint", targetSchemaFingerprint);
            detail.put("coverageMode", "COUNTERS_ONLY");
            detail.put("scanComplete", false);
            detail.put("schemaCompatible", false);
            detail.put("matched", false);
            detail.put("inconclusiveReason", "SCHEMA_FINGERPRINT_MISMATCH");
            detail.put("repairSqlReadOnly", true);
            detail.put("repairSqlAutoApplied", false);
            detail.put("repairStatementCount", 0);
            detail.put("repairSql", "-- Schema mismatch; no repair statements generated.\n");
            Map<String, Object> saved = persistReport(jobId, srcCount, dstCount, 0L, 1L, "MISMATCH", detail);
            saved.put("jobId", jobId);
            saved.put("matched", false);
            saved.put("diffs", Collections.emptyList());
            saved.put("repairSqlAvailable", false);
            saved.put("repairStatementCount", 0);
            saved.put("repairSqlReadOnly", true);
            saved.put("repairSqlAutoApplied", false);
            return saved;
        }
        List<String> pkColumns = primaryKeyColumns(srcConn, sourceSchema, sourceTable, explicitPrimaryKey);
        int pkPosition = pkColumns.isEmpty() ? 0 : source.position(pkColumns.get(0), true);
        if (pkPosition < 0) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    -1L, "INCOMPLETE", "PRIMARY_KEY_NOT_UNAMBIGUOUS");
        }
        List<Map<String, Object>> srcRows = queryOrderedRows(srcConn, qualifiedSrc, source, pkPosition, boundedLimit + 1);
        List<Map<String, Object>> dstRows = queryOrderedRows(dstConn, qualifiedDst, target, pkPosition, boundedLimit + 1);
        boolean sourceComplete = srcRows.size() <= boundedLimit;
        boolean targetComplete = dstRows.size() <= boundedLimit;
        boolean fullCoverage = sourceComplete && targetComplete;
        if (fullCoverage && (srcRows.size() != srcCount || dstRows.size() != dstCount)) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    Math.max(Math.abs(srcCount - srcRows.size()), Math.abs(dstCount - dstRows.size())),
                    "INCOMPLETE", "CONCURRENT_MUTATION_DETECTED");
        }
        if (!fullCoverage && srcCount != dstCount) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    Math.abs(srcCount - dstCount), "MISMATCH", "COUNT_MISMATCH");
        }
        if (pkColumns.isEmpty() && !fullCoverage) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    0L, "INCOMPLETE", "STABLE_SHARED_KEY_REQUIRED");
        }
        if (pkColumns.size() > 1) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    0L, "INCOMPLETE", fullCoverage ? "COMPOSITE_KEY_UNSUPPORTED" : "COMPOSITE_KEY_SAMPLE_UNSUPPORTED");
        }
        if (!sourceComplete) srcRows = new ArrayList<>(srcRows.subList(0, boundedLimit));
        if (!targetComplete) dstRows = new ArrayList<>(dstRows.subList(0, boundedLimit));

        // The historical id heuristic is for full scans only; never guess between case-distinct keys.
        if (pkPosition == 0 && !srcRows.isEmpty()) pkPosition = source.position("id", false);
        if (pkPosition <= 0) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    0L, "INCOMPLETE", "PRIMARY_KEY_REQUIRED_FOR_DIFFS");
        }

        String pkCol = source.rowKeys.get(pkPosition - 1);
        List<Map<String, Object>> diffs = new ArrayList<>();
        List<String> repairStatements = new ArrayList<>();
        boolean binary = containsBinary(srcRows) || containsBinary(dstRows);
        Map<String, String> repairColumns = fullCoverage && !binary ? target.repairColumns(dstConn) : Collections.emptyMap();
        if (pkCol != null && !pkCol.isEmpty()) {
            Map<CanonicalValue, Map<String, Object>> srcByPk = indexByPk(srcRows, pkCol);
            Map<CanonicalValue, Map<String, Object>> dstByPk = indexByPk(dstRows, pkCol);
            if (srcByPk.size() != srcRows.size() || dstByPk.size() != dstRows.size()) {
                return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                        0L, "INCOMPLETE", "NULL_OR_DUPLICATE_PRIMARY_KEY");
            }

            for (Map.Entry<CanonicalValue, Map<String, Object>> entry : srcByPk.entrySet()) {
                Map<String, Object> srcRow = entry.getValue();
                String pkVal = entry.getKey().display(srcRow.get(pkCol));
                Map<String, Object> dstRow = dstByPk.get(entry.getKey());
                if (dstRow == null) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("pk", pkVal);
                    d.put("diffType", "MISSING_IN_TARGET");
                    d.put("sourceRow", srcRow);
                    d.put("targetRow", null);
                    diffs.add(d);
                    if (!repairColumns.isEmpty()) repairStatements.add(buildInsertSql(qualifiedDst, srcRow, repairColumns));
                } else if (!rowsEqual(srcRow, dstRow)) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("pk", pkVal);
                    d.put("diffType", "VALUE_MISMATCH");
                    d.put("sourceRow", srcRow);
                    d.put("targetRow", dstRow);
                    diffs.add(d);
                    if (!repairColumns.isEmpty()) repairStatements.add(buildUpdateSql(qualifiedDst, pkCol, srcRow, repairColumns));
                }
            }
            for (Map.Entry<CanonicalValue, Map<String, Object>> entry : dstByPk.entrySet()) {
                if (!srcByPk.containsKey(entry.getKey())) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("pk", entry.getKey().display(entry.getValue().get(pkCol)));
                    d.put("diffType", "EXTRA_IN_TARGET");
                    d.put("sourceRow", null);
                    d.put("targetRow", entry.getValue());
                    diffs.add(d);
                    if (!repairColumns.isEmpty()) repairStatements.add("-- REVIEW BEFORE EXECUTING: DELETE FROM " + qualifiedDst
                            + " WHERE " + repairColumns.get(pkCol) + " = " + sqlLiteral(entry.getValue().get(pkCol)) + ";");
                }
            }
        }

        String sourceChecksum = canonicalChecksum(srcRows);
        String dstChecksum = canonicalChecksum(dstRows);
        boolean checksumMatched = sourceChecksum.equals(dstChecksum);
        boolean standaloneFullCoverage = sourceComplete && targetComplete;
        String status = standaloneFullCoverage && srcCount == dstCount && checksumMatched && diffs.isEmpty()
                ? "MATCHED" : (!diffs.isEmpty() || srcCount != dstCount || !checksumMatched ? "MISMATCH" : "SAMPLED_MATCH");
        long diffCount = !diffs.isEmpty() ? diffs.size()
                : (srcCount != dstCount ? Math.abs(srcCount - dstCount) : (checksumMatched ? 0L : 1L));

        StringBuilder sqlArtifact = new StringBuilder();
        sqlArtifact.append("-- READ-ONLY REPAIR SQL ARTIFACT (jobId=").append(jobId).append(")\n");
        sqlArtifact.append("-- Generated for human review & manual approval. NOT auto-applied.\n");
        sqlArtifact.append("-- Source: ").append(qualifiedSrc).append(" -> Target: ").append(qualifiedDst).append("\n");
        sqlArtifact.append("-- Coverage: ").append(standaloneFullCoverage ? "FULL" : "BOUNDED_SAMPLE").append("; scanned ")
                .append(srcRows.size()).append(" source and ").append(dstRows.size()).append(" target rows.\n");
        if (!standaloneFullCoverage) sqlArtifact.append("-- Sample-derived only; not a complete repair set. Do not execute as a full-table repair.\n");
        if (!diffs.isEmpty() && binary) {
            sqlArtifact.append("-- BINARY values require dialect-specific literals; no repair statements generated.\n");
        } else if (!diffs.isEmpty() && repairColumns.isEmpty()) {
            sqlArtifact.append("-- No repair statements generated: full coverage and precise column quoting required.\n");
        } else if (repairStatements.isEmpty()) {
            sqlArtifact.append("-- No repair statements required.\n");
        } else {
            for (String stmt : repairStatements) {
                sqlArtifact.append(stmt).append("\n");
            }
        }

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("mode", "STANDALONE_DUAL_TABLE");
        detail.put("jobId", jobId);
        detail.put("sourceTable", qualifiedSrc);
        detail.put("targetTable", qualifiedDst);
        detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
        detail.put("targetSchemaFingerprint", targetSchemaFingerprint);
        detail.put("schemaCompatible", true);
        detail.put("primaryKey", pkCol);
        detail.put("sourceChecksum", sourceChecksum);
        detail.put("targetChecksum", dstChecksum);
        detail.put("checksumMatched", checksumMatched);
        detail.put("sampleLimit", boundedLimit);
        detail.put("sampledRowsSource", srcRows.size());
        detail.put("sampledRowsTarget", dstRows.size());
        detail.put("coverageMode", standaloneFullCoverage ? "FULL" : "BOUNDED_SAMPLE");
        detail.put("scanComplete", standaloneFullCoverage);
        detail.put("matched", standaloneFullCoverage && "MATCHED".equals(status));
        detail.put("diffs", diffs);
        detail.put("repairSqlReadOnly", true);
        detail.put("repairSqlAutoApplied", false);
        detail.put("repairStatementCount", repairStatements.size());
        detail.put("repairSql", sqlArtifact.toString());

        Map<String, Object> saved = persistReport(jobId, srcCount, dstCount, 0L, diffCount, status, detail);
        saved.put("jobId", jobId);
        saved.put("matched", standaloneFullCoverage && "MATCHED".equals(status));
        saved.put("primaryKey", pkCol);
        saved.put("diffs", diffs);
        saved.put("repairSqlAvailable", !repairStatements.isEmpty());
        saved.put("repairStatementCount", repairStatements.size());
        saved.put("repairSqlReadOnly", true);
        saved.put("repairSqlAutoApplied", false);
        return saved;
    }

    private Map<String, Object> standaloneIncompleteReport(String jobId, String sourceTable, String targetTable,
                                                           int sampleLimit, long sourceCount, long targetCount,
                                                           long diffCount, String status, String reason) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("mode", "STANDALONE_DUAL_TABLE");
        detail.put("jobId", jobId);
        detail.put("sourceTable", sourceTable);
        detail.put("targetTable", targetTable);
        detail.put("sampleLimit", sampleLimit);
        detail.put("sampledRowsSource", 0);
        detail.put("sampledRowsTarget", 0);
        detail.put("coverageMode", "BOUNDED_SAMPLE");
        detail.put("scanComplete", false);
        detail.put("matched", false);
        detail.put("inconclusiveReason", reason);
        detail.put("diffs", Collections.emptyList());
        detail.put("repairSqlReadOnly", true);
        detail.put("repairSqlAutoApplied", false);
        detail.put("repairStatementCount", 0);
        detail.put("repairSql", "-- Incomplete comparison; no repair statements generated.\n");
        Map<String, Object> saved = persistReport(jobId, sourceCount, targetCount, 0L, diffCount, status, detail);
        saved.put("jobId", jobId);
        saved.put("matched", false);
        saved.put("diffs", Collections.emptyList());
        saved.put("repairSqlAvailable", false);
        saved.put("repairStatementCount", 0);
        saved.put("repairSqlReadOnly", true);
        saved.put("repairSqlAutoApplied", false);
        return saved;
    }

    /**
     * Retrieve durable reconciliation or standalone validation report from t_etl_reconcile_report.
     */
    public Map<String, Object> getReport(String runId) {
        if (runId == null || runId.trim().isEmpty()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT run_id, source_count, target_count, reject_count, diff_count, status, detail_json, created_at "
                        + "FROM t_etl_reconcile_report WHERE run_id = ?",
                runId.trim());
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> report = mapRow(rows.get(0));
        if (flowStore != null && report.get("executionGeneration") != null) {
            Map<String, Object> current = flowStore.getRun(runId.trim());
            Object status = ((Map<?, ?>) report.get("detail")).get("runStatus");
            if (current == null || !EtlFlowStore.terminalForReconciliation((String) current.get("status"))
                    || (status != null && !status.equals(current.get("status")))
                    || !Objects.equals(current.get("executionGeneration"), report.get("executionGeneration"))
                    || !Objects.equals(current.get("snapshotHash"), report.get("snapshotHash"))) return null;
        }
        return report;
    }

    /**
     * Export read-only repair SQL artifact for a standalone validation job.
     */
    public Map<String, Object> getRepairSql(String jobId) {
        Map<String, Object> report = getReport(jobId);
        if (report == null) {
            return null;
        }
        Object detailObj = report.get("detail");
        String sql = "-- No repair SQL available.\n";
        int statementCount = 0;
        if (detailObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> detail = (Map<String, Object>) detailObj;
            if (detail.get("repairSql") != null) {
                sql = String.valueOf(detail.get("repairSql"));
            }
            if (detail.get("repairStatementCount") instanceof Number) {
                statementCount = ((Number) detail.get("repairStatementCount")).intValue();
            }
        }
        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("jobId", jobId);
        artifact.put("status", report.get("status"));
        artifact.put("readOnly", true);
        artifact.put("autoApplied", false);
        artifact.put("statementCount", statementCount);
        artifact.put("sql", sql);
        return artifact;
    }

    private static final class ReportRun {
        final String id;
        final Long generation;
        final String hash;
        final String status;

        ReportRun(String id, Map<String, Object> run) {
            this.id = id;
            generation = run == null ? null : measured(longVal(run, "executionGeneration"));
            hash = run == null ? null : (String) run.get("snapshotHash");
            status = run == null ? null : (String) run.get("status");
        }
    }

    private Map<String, Object> persistErrorReport(ReportRun runId, long rejectCount, String errorMessage) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("matched", false);
        detail.put("error", errorMessage);
        return persistReport(runId, -1L, -1L, rejectCount, -1L, "ERROR", detail);
    }

    private Map<String, Object> persistReport(String runId,
                                              long sourceCount,
                                              long targetCount,
                                              long rejectCount,
                                              long diffCount,
                                              String status,
                                              Map<String, Object> detail) {
        return persistReport(new ReportRun(runId, null), sourceCount, targetCount, rejectCount, diffCount, status, detail);
    }

    private Map<String, Object> persistReport(ReportRun identity, long sourceCount, long targetCount, long rejectCount,
                                               long diffCount, String status, Map<String, Object> detail) {
        String runId = identity.id;
        detail.put("factsVersion", 2);
        if (identity.generation != null) {
            detail.put("executionGeneration", identity.generation);
            detail.put("snapshotHash", identity.hash);
            detail.put("runStatus", identity.status);
        }
        String detailJson;
        try {
            detailJson = objectMapper.writeValueAsString(detail);
        } catch (Exception ex) {
            throw new IllegalStateException("RECONCILIATION_SERIALIZATION_FAILED", ex);
        }
        if (identity.generation != null) {
            return flowStore.publishReconciliation(runId, identity.generation, identity.hash, identity.status,
                    () -> writeReport(runId, sourceCount, targetCount, rejectCount, diffCount, status, detail, detailJson));
        }
        return writeReport(runId, sourceCount, targetCount, rejectCount, diffCount, status, detail, detailJson);
    }

    private Map<String, Object> writeReport(String runId, long sourceCount, long targetCount, long rejectCount,
                                            long diffCount, String status, Map<String, Object> detail, String detailJson) {
        Timestamp now = Timestamp.from(Instant.now());
        int updated = jdbc.update(
                "UPDATE t_etl_reconcile_report SET source_count = ?, target_count = ?, reject_count = ?, "
                        + "diff_count = ?, status = ?, detail_json = ?, created_at = ? WHERE run_id = ?",
                sourceCount, targetCount, rejectCount, diffCount, status, detailJson, now, runId);
        if (updated == 0) {
            try {
                jdbc.update(
                        "INSERT INTO t_etl_reconcile_report (run_id, source_count, target_count, reject_count, diff_count, status, detail_json, created_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        runId, sourceCount, targetCount, rejectCount, diffCount, status, detailJson, now);
            } catch (org.springframework.dao.DuplicateKeyException raceInsert) {
                jdbc.update(
                        "UPDATE t_etl_reconcile_report SET source_count = ?, target_count = ?, reject_count = ?, "
                                + "diff_count = ?, status = ?, detail_json = ?, created_at = ? WHERE run_id = ?",
                        sourceCount, targetCount, rejectCount, diffCount, status, detailJson, now, runId);
            }
        }
        return reportView(runId, sourceCount, targetCount, rejectCount, diffCount, status, detail, now);
    }

    private Map<String, Object> mapRow(Map<String, Object> row) {
        String runId = stringVal(row, "run_id");
        String status = stringVal(row, "status");
        String detailJson = stringVal(row, "detail_json");
        Map<String, Object> detail;
        if (detailJson != null && !detailJson.trim().isEmpty()) {
            try {
                detail = objectMapper.readValue(detailJson, Map.class);
            } catch (Exception ignored) {
                detail = Collections.singletonMap("raw", detailJson);
            }
        } else {
            detail = Collections.emptyMap();
        }
        return reportView(runId, longVal(row, "source_count"), longVal(row, "target_count"),
                longVal(row, "reject_count"), longVal(row, "diff_count"), status, detail,
                lookupIgnoreCase(row, "created_at"));
    }

    /** User-entered names retain the standalone API's single-identifier allowlist. */
    private static String qualifyTable(DataSource ds, String schema, String table) {
        String name = requireSafeIdentifier(table, "table");
        String namespace = schema == null || schema.isEmpty() ? "" : requireSafeIdentifier(schema, "schema");
        return qualifiedName(dialect(ds), namespace, name);
    }

    private static String dialect(DataSource ds) {
        return ds.getDbType() == null ? "" : ds.getDbType().toUpperCase(Locale.ROOT);
    }

    private static String qualifiedName(String dialect, String namespace, String table) {
        return (namespace.isEmpty() ? "" : quote(dialect, namespace) + ".") + quote(dialect, table);
    }

    // Match the worker's JdbcDialect. Never normalize the case of a quoted physical name.
    private static String quote(String dialect, String name) {
        switch (dialect) {
            case "": return requireSafeIdentifier(name, "identifier"); // legacy datasource without a dialect
            case "MSSQL": case "SQLSERVER": return "[" + name.replace("]", "]]") + "]";
            case "TIDB": case "OCEANBASE": case "GBASE8A": case "DORIS": case "STARROCKS": case "CLICKHOUSE":
                return EtlJdbcCompiler.quoted("MYSQL", name);
            default: return EtlJdbcCompiler.quoted(dialect, name);
        }
    }

    private static String requireSafeIdentifier(String value, String label) {
        if (value == null || !SAFE_IDENTIFIER.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException("Invalid SQL identifier for " + label + ": " + value);
        }
        return value.trim();
    }

    private static final class TableShape {
        final String fingerprint;
        final List<String> labels;
        final List<String> rowKeys = new ArrayList<>();

        TableShape(String fingerprint, List<String> labels) throws SQLException {
            this.fingerprint = fingerprint;
            this.labels = labels;
            Set<String> folded = new LinkedHashSet<>();
            Set<String> collisions = new LinkedHashSet<>();
            for (String label : labels) {
                if (label == null || label.isEmpty()) throw new SQLException("Missing JDBC column label");
                String key = label.toLowerCase(Locale.ROOT);
                if (!folded.add(key)) collisions.add(key);
            }
            // Keep legacy lower-case keys except where they would overwrite another column.
            for (String label : labels) {
                String key = label.toLowerCase(Locale.ROOT);
                rowKeys.add(collisions.contains(key) ? label : key);
            }
            if (new LinkedHashSet<>(rowKeys).size() != labels.size()) throw new SQLException("Duplicate JDBC column label");
        }

        int position(String name, boolean preferExact) {
            if (name == null || name.isEmpty()) return -1;
            if (preferExact && labels.contains(name)) return labels.indexOf(name) + 1;
            int found = -1;
            String folded = name.toLowerCase(Locale.ROOT);
            for (int i = 0; i < labels.size(); i++) {
                if (labels.get(i).toLowerCase(Locale.ROOT).equals(folded)) {
                    if (found > 0) return -1;
                    found = i + 1;
                }
            }
            return found;
        }

        Map<String, String> repairColumns(Connection target) {
            // Prefer no repair artifact over guessing how this driver quotes case-sensitive names.
            String quote;
            try {
                quote = target.getMetaData().getIdentifierQuoteString();
            } catch (SQLException unsupported) {
                return Collections.emptyMap();
            }
            if (!"\"".equals(quote) && !"`".equals(quote) && !"[".equals(quote)) return Collections.emptyMap();
            String end = "[".equals(quote) ? "]" : quote;
            Map<String, String> result = new LinkedHashMap<>();
            for (int i = 0; i < labels.size(); i++) {
                result.put(rowKeys.get(i), quote + labels.get(i).replace(end, end + end) + end);
            }
            return result;
        }
    }

    private static TableShape inspectTable(Connection conn, String qualifiedTable) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement("SELECT * FROM " + qualifiedTable + " WHERE 1=0");
             ResultSet rows = statement.executeQuery()) {
            ResultSetMetaData meta = rows.getMetaData();
            StringBuilder canonical = new StringBuilder().append(meta.getColumnCount()).append(';');
            List<String> labels = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                String label = meta.getColumnLabel(i);
                labels.add(label);
                canonical.append(label).append('|')
                        .append(meta.getColumnType(i)).append('|')
                        .append(meta.getColumnTypeName(i)).append('|')
                        .append(meta.isNullable(i)).append('|')
                        .append(meta.getPrecision(i)).append('|')
                        .append(meta.getScale(i)).append(';');
            }
            return new TableShape(hex(MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8))), labels);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static long queryCount(Connection conn, String qualifiedTable) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + qualifiedTable);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("COUNT(*) returned no row for " + qualifiedTable);
            }
            return rs.getLong(1);
        }
    }

    private static List<Map<String, Object>> queryOrderedRows(Connection conn, String qualifiedTable, TableShape shape,
                                                               int orderPosition, int limit) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT * FROM " + qualifiedTable;
        if (orderPosition > 0) sql += " ORDER BY " + orderPosition + " ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int cols = meta.getColumnCount();
                if (cols != shape.labels.size()) throw new SQLException("JDBC column count changed during scan");
                for (int i = 1; i <= cols; i++) {
                    if (!shape.labels.get(i - 1).equals(meta.getColumnLabel(i))) throw new SQLException("JDBC column label changed during scan");
                }
                while (rs.next() && rows.size() < limit) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) row.put(shape.rowKeys.get(i - 1), rs.getObject(i));
                    rows.add(row);
                }
            }
        }
        // Keep the look-ahead row last until the sample is trimmed. canonicalChecksum sorts its own copy.
        return rows;
    }

    private static List<String> primaryKeyColumns(Connection conn, String schema, String table, String explicitPrimaryKey) {
        if (explicitPrimaryKey != null && !explicitPrimaryKey.trim().isEmpty()) {
            return Collections.singletonList(requireSafeIdentifier(explicitPrimaryKey, "primaryKey"));
        }
        List<String> columns = new ArrayList<>();
        try {
            DatabaseMetaData meta = conn.getMetaData();
            String product = meta.getDatabaseProductName();
            boolean mysql = "MySQL".equalsIgnoreCase(product);
            boolean postgres = "PostgreSQL".equalsIgnoreCase(product);
            String namespace = schema == null || schema.isEmpty() ? null : schema.trim();
            String catalog = mysql && namespace != null ? namespace : (mysql || postgres ? conn.getCatalog() : null);
            if (postgres && namespace == null) namespace = conn.getSchema();
            // A differently cased table, or the default MySQL catalog, may have a different primary key.
            String[] candidates = mysql || postgres ? new String[]{table.trim()}
                    : new String[]{table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT)};
            for (String candidate : candidates) {
                try (ResultSet rs = meta.getPrimaryKeys(catalog, mysql ? null : namespace, candidate)) {
                    while (rs.next()) columns.add(rs.getString("COLUMN_NAME"));
                }
                if (!columns.isEmpty()) break;
            }
        } catch (SQLException ignored) { return Collections.emptyList(); }
        return columns;
    }

    private static boolean containsBinary(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            for (Object value : row.values()) if (value instanceof byte[] || value instanceof ByteBuffer) return true;
        }
        return false;
    }

    private static Map<CanonicalValue, Map<String, Object>> indexByPk(List<Map<String, Object>> rows, String pkCol) {
        Map<CanonicalValue, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object key = row.get(pkCol);
            if (key != null) {
                map.put(canonicalValue(key), row);
            }
        }
        return map;
    }

    private static boolean rowsEqual(Map<String, Object> a, Map<String, Object> b) {
        return canonicalRowString(a).equals(canonicalRowString(b));
    }

    private static String buildInsertSql(String qualifiedTarget, Map<String, Object> row, Map<String, String> repairColumns) {
        List<String> cols = new ArrayList<>(row.keySet());
        StringBuilder sb = new StringBuilder();
        sb.append("INSERT INTO ").append(qualifiedTarget).append(" (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(repairColumns.get(cols.get(i)));
        }
        sb.append(") VALUES (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(sqlLiteral(row.get(cols.get(i))));
        }
        sb.append(");");
        return sb.toString();
    }

    private static String buildUpdateSql(String qualifiedTarget, String pkCol, Map<String, Object> srcRow,
                                         Map<String, String> repairColumns) {
        StringBuilder sb = new StringBuilder();
        sb.append("UPDATE ").append(qualifiedTarget).append(" SET ");
        int setCount = 0;
        for (Map.Entry<String, Object> entry : srcRow.entrySet()) {
            if (pkCol.equals(entry.getKey())) continue;
            if (setCount++ > 0) sb.append(", ");
            sb.append(repairColumns.get(entry.getKey())).append(" = ").append(sqlLiteral(entry.getValue()));
        }
        sb.append(" WHERE ").append(repairColumns.get(pkCol)).append(" = ").append(sqlLiteral(srcRow.get(pkCol))).append(";");
        return sb.toString();
    }

    private static String sqlLiteral(Object val) {
        if (val == null) return "NULL";
        if (val instanceof Number || val instanceof Boolean) return String.valueOf(val);
        return "'" + String.valueOf(val).replace("'", "''") + "'";
    }

    /** Length-framed, typed row encoding. Unknown JDBC value types fail closed instead of using object identity text. */
    private static byte[] canonicalRowBytes(Map<String, Object> row) throws IOException {
        TreeMap<String, Object> sorted = new TreeMap<>(row);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(sorted.size());
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                writeFrame(out, entry.getKey().getBytes(StandardCharsets.UTF_8));
                CanonicalValue value = canonicalValue(entry.getValue());
                writeFrame(out, value.type.getBytes(StandardCharsets.US_ASCII));
                writeFrame(out, value.bytes);
            }
        }
        return bytes.toByteArray();
    }

    private static CanonicalValue canonicalValue(Object value) {
        if (value == null) return new CanonicalValue("NULL", new byte[0]);
        if (value instanceof CharSequence) return textValue("STRING", value.toString());
        if (value instanceof Boolean) return textValue("BOOLEAN", value.toString());
        if (value instanceof Number) return textValue("NUMBER", canonicalNumber((Number) value));
        if (value instanceof byte[]) return new CanonicalValue("BINARY", ((byte[]) value).clone());
        if (value instanceof ByteBuffer) {
            ByteBuffer duplicate = ((ByteBuffer) value).duplicate();
            byte[] data = new byte[duplicate.remaining()];
            duplicate.get(data);
            return new CanonicalValue("BINARY", data);
        }
        if (value instanceof java.sql.Timestamp) return textValue("TIMESTAMP", ((java.sql.Timestamp) value).toLocalDateTime().toString());
        if (value instanceof java.sql.Date) return textValue("DATE", ((java.sql.Date) value).toLocalDate().toString());
        if (value instanceof java.sql.Time) return textValue("TIME", ((java.sql.Time) value).toLocalTime().toString());
        if (value instanceof LocalDate) return textValue("DATE", value.toString());
        if (value instanceof LocalTime) return textValue("TIME", value.toString());
        if (value instanceof LocalDateTime) return textValue("TIMESTAMP", value.toString());
        if (value instanceof Instant) return textValue("INSTANT", value.toString());
        if (value instanceof OffsetDateTime) return textValue("INSTANT", ((OffsetDateTime) value).toInstant().toString());
        if (value instanceof ZonedDateTime) return textValue("INSTANT", ((ZonedDateTime) value).toInstant().toString());
        if (value instanceof OffsetTime) return textValue("OFFSET_TIME", ((OffsetTime) value).toString());
        if (value instanceof java.util.Date) return textValue("INSTANT", ((java.util.Date) value).toInstant().toString());
        throw new IllegalArgumentException("Unsupported JDBC canonical value type: " + value.getClass().getName());
    }

    private static String canonicalNumber(Number value) {
        BigDecimal decimal;
        if (value instanceof BigDecimal) decimal = (BigDecimal) value;
        else if (value instanceof BigInteger) decimal = new BigDecimal((BigInteger) value);
        else if (value instanceof Float) {
            float number = value.floatValue();
            if (!Float.isFinite(number)) throw new IllegalArgumentException("Non-finite JDBC number is unsupported");
            decimal = new BigDecimal(Float.toString(number));
        } else if (value instanceof Double) {
            double number = value.doubleValue();
            if (!Double.isFinite(number)) throw new IllegalArgumentException("Non-finite JDBC number is unsupported");
            decimal = BigDecimal.valueOf(number);
        } else decimal = new BigDecimal(value.toString());
        if (decimal.signum() == 0) return "0";
        return decimal.stripTrailingZeros().toPlainString();
    }

    private static CanonicalValue textValue(String type, String value) {
        return new CanonicalValue(type, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeFrame(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String canonicalRowString(Map<String, Object> row) {
        try {
            return hex(canonicalRowBytes(row));
        } catch (IOException failure) {
            throw new IllegalStateException("Canonical row encoding failed", failure);
        }
    }

    private static String canonicalChecksum(List<Map<String, Object>> rows) {
        try {
            List<byte[]> encoded = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) encoded.add(canonicalRowBytes(row));
            encoded.sort(EtlReconcileService::compareUnsigned);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(ByteBuffer.allocate(4).putInt(encoded.size()).array());
            for (byte[] row : encoded) {
                md.update(ByteBuffer.allocate(4).putInt(row.length).array());
                md.update(row);
            }
            return hex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        } catch (IOException failure) {
            throw new IllegalStateException("Canonical checksum encoding failed", failure);
        }
    }

    private static int compareUnsigned(byte[] left, byte[] right) {
        int length = Math.min(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int a = left[i] & 0xff;
            int b = right[i] & 0xff;
            if (a != b) return Integer.compare(a, b);
        }
        return Integer.compare(left.length, right.length);
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(String.format("%02x", value & 0xff));
        return out.toString();
    }

    private static final class CanonicalValue {
        private final String type;
        private final byte[] bytes;
        private CanonicalValue(String type, byte[] bytes) { this.type = type; this.bytes = bytes; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof CanonicalValue)) return false;
            CanonicalValue value = (CanonicalValue) other;
            return type.equals(value.type) && java.util.Arrays.equals(bytes, value.bytes);
        }
        @Override public int hashCode() { return 31 * type.hashCode() + java.util.Arrays.hashCode(bytes); }
        String display(Object original) { return "BINARY".equals(type) ? "0x" + hex(bytes) : String.valueOf(original); }
    }

    private static Long measured(long count) {
        // The v12 numeric columns are NOT NULL. -1 is the existing storage sentinel, never a measurement.
        return count < 0 ? null : Long.valueOf(count);
    }

    /** One interpretation for the POST response and every reload, including pre-versioned reports. */
    private static Map<String, Object> reportView(String runId, long source, long target, long rejects, long diff,
                                                   String status, Map<String, Object> saved, Object createdAt) {
        Map<String, Object> detail = saved == null ? new LinkedHashMap<>() : new LinkedHashMap<>(saved);
        boolean current = longVal(detail, "factsVersion") == 2L;
        boolean counters = "COUNTER_BASED".equals(detail.get("mode"));
        boolean jdbc = "JDBC_TABLE_CHECKSUM".equals(detail.get("mode"));
        boolean standalone = "STANDALONE_DUAL_TABLE".equals(detail.get("mode"));
        boolean full = "FULL".equals(detail.get("coverageMode")) && Boolean.TRUE.equals(detail.get("scanComplete"));
        boolean sample = "BOUNDED_SAMPLE".equals(detail.get("coverageMode"));
        boolean error = "ERROR".equals(status);
        boolean completeMetrics = Boolean.TRUE.equals(detail.get("metricsPresent"));
        if (!current && counters && !completeMetrics) {
            // Old writers flattened all absent metrics to 0. A nonzero observation can still be preserved.
            source = source == 0 ? -1 : source;
            target = target == 0 ? -1 : target;
            rejects = rejects == 0 ? -1 : rejects;
            detail.put("readRows", measured(source));
            detail.put("writtenRows", measured(target));
            detail.put("rejectCount", measured(rejects));
        }
        if (!current && !counters && rejects == 0) rejects = -1;
        if (standalone) rejects = -1; // Independent validation has no ETL reject stream.
        if (!current && !counters && !jdbc && !standalone) {
            if (source == 0) source = -1;
            if (target == 0) target = -1;
        }
        Long delta = (jdbc || standalone) && source >= 0 && target >= 0 ? Long.valueOf(Math.abs(source - target)) : null;
        boolean checked = (jdbc && full) || (standalone && (full || sample) && detail.containsKey("sourceChecksum"));
        Object checksum = checked ? detail.get("checksumMatched") : null;
        if (checked && checksum == null && detail.get("sourceChecksum") instanceof String
                && detail.get("targetChecksum") instanceof String) {
            checksum = detail.get("sourceChecksum").equals(detail.get("targetChecksum"));
        }
        if (!(checksum instanceof Boolean)) checksum = null;
        if (jdbc || standalone) detail.put("checksumMatched", checksum);
        boolean rowsCompared = standalone && detail.get("diffs") instanceof List && detail.get("primaryKey") != null
                && detail.get("inconclusiveReason") == null && checked;
        Long rows = rowsCompared ? Long.valueOf(((List<?>) detail.get("diffs")).size()) : null;
        Long gap = counters && completeMetrics && Boolean.TRUE.equals(detail.get("counterApplicable")) ? measured(diff) : null;
        String kind = "UNKNOWN";
        if (gap != null) kind = "COUNTER_GAP";
        else if (rowsCompared) kind = full ? "EXACT_ROWS" : "SAMPLED_ROWS";
        else if (Boolean.FALSE.equals(detail.get("schemaCompatible"))) kind = "SCHEMA_INDICATOR";
        else if (delta != null && delta != 0L) kind = "ROW_COUNT_DELTA";
        else if (checksum != null) kind = "CHECKSUM_INDICATOR";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        out.put("executionGeneration", measured(longVal(detail, "executionGeneration")));
        out.put("snapshotHash", detail.get("snapshotHash"));
        // Preserve the documented ERROR sentinel for legacy clients; other missing counts are null.
        out.put("sourceCount", error ? Long.valueOf(-1) : measured(source));
        out.put("targetCount", error ? Long.valueOf(-1) : measured(target));
        out.put("rejectCount", measured(rejects));
        out.put("diffCount", "UNKNOWN".equals(kind) ? null : measured(diff));
        out.put("diffCountKind", kind);
        out.put("rowCountDelta", delta);
        out.put("counterGap", gap);
        out.put("checksumMatched", checksum);
        out.put("exactDiffCount", full ? rows : null);
        out.put("sampleDiffCount", sample ? rows : null);
        out.put("status", status);
        out.put("matched", "MATCHED".equals(status) && full && Boolean.TRUE.equals(detail.get("matched")));
        out.put("detail", detail);
        out.put("createdAt", createdAt instanceof Timestamp ? ((Timestamp) createdAt).toInstant().toString()
                : createdAt == null ? null : String.valueOf(createdAt));
        return out;
    }

    private static Long endpointId(JsonNode endpoint) {
        Long id = null;
        for (String field : new String[]{"connectionId", "dataSourceId", "datasourceId"}) {
            if (!endpoint.has(field)) continue;
            JsonNode value = endpoint.get(field);
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1L
                    || (id != null && id != value.longValue())) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
            id = value.longValue();
        }
        if (id == null && (endpoint.has("table") || endpoint.has("tableName") || endpoint.has("tableIdentity"))) {
            throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
        }
        return id;
    }

    private static String frozenName(JsonNode endpoint, String field, String alias) {
        JsonNode value = endpoint.get(field);
        if (alias != null && endpoint.has(alias)) {
            if (value != null && !value.equals(endpoint.get(alias))) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
            value = endpoint.get(alias);
        }
        if (value == null) return "";
        String text = value.textValue();
        if (text == null || (!text.isEmpty() && text.trim().isEmpty()) || text.length() > 128
                || text.chars().anyMatch(Character::isISOControl)) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
        return text;
    }

    private static String frozenTable(JsonNode endpoint, DataSource ds, Connection connection, boolean target) throws Exception {
        String dialect = dialect(ds);
        String table = frozenName(endpoint, "table", "tableName");
        String schema = frozenName(endpoint, "schema", "schemaName");
        String catalog = frozenName(endpoint, "catalog", null);
        if (table.isEmpty()) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
        if (endpoint.has("configurationHash") && !EtlJdbcCompiler.configurationHash(ds).equals(endpoint.get("configurationHash").textValue())) {
            throw new IllegalStateException("ETL_CONNECTION_CHANGED");
        }
        // Pre-physical snapshots carry only table/schema aliases and a frozen connection reference.
        boolean physical = endpoint.has("dialect") || endpoint.has("catalog") || endpoint.has("serverIdentity")
                || endpoint.has("tableIdentity") || endpoint.has("driverName");
        if (!physical) return qualifyTable(ds, schema, table);
        if (!EtlP5TransformContract.isSupportedJdbcDialect(dialect) || !dialect.equals(endpoint.path("dialect").textValue())
                || catalog.isEmpty()) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
        boolean mysql = "MYSQL".equals(dialect);
        if (mysql ? !schema.isEmpty() : schema.isEmpty() || !catalog.equals(connection.getCatalog())) {
            throw new IllegalStateException("ETL_NAMESPACE_MISMATCH");
        }
        String namespace = mysql ? catalog : schema;
        if (endpoint.has("serverIdentity") || endpoint.has("tableIdentity") || endpoint.has("driverName")) {
            EtlJdbcCompiler.ServerIdentity identity = EtlJdbcCompiler.serverIdentity(connection, dialect, namespace, table, target);
            if (!identity.serverIdentity.equals(endpoint.path("serverIdentity").textValue())
                    || !identity.tableIdentity.equals(endpoint.path("tableIdentity").textValue())) {
                throw new IllegalStateException("ETL_TABLE_IDENTITY_CHANGED");
            }
        }
        return qualifiedName(dialect, namespace, table);
    }

    private static Object lookupIgnoreCase(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) return entry.getValue();
        }
        return null;
    }

    private static String stringVal(Map<String, Object> row, String key) {
        Object v = lookupIgnoreCase(row, key);
        return v == null ? null : String.valueOf(v);
    }

    private static long longVal(Map<String, Object> row, String key) {
        Object v = lookupIgnoreCase(row, key);
        return v instanceof Number ? ((Number) v).longValue() : -1L;
    }
}
