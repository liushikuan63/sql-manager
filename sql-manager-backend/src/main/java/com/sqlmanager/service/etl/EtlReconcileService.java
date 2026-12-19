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
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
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
        Map<String, Object> run = flowStore.getRun(trimmedRunId);
        if (run == null) {
            throw new IllegalArgumentException("ETL run not found: " + trimmedRunId);
        }

        long rejectCount = extractMetric(run, "rejectedRows", "rejectCount");
        long readRows = extractMetric(run, "readRows", "rowsRead");
        long writtenRows = extractMetric(run, "writtenRows", "rowsWritten", "batchedRows");
        boolean metricsPresent = hasMetric(run, "rejectedRows", "rejectCount")
                && hasMetric(run, "readRows", "rowsRead") && hasMetric(run, "writtenRows", "rowsWritten", "batchedRows");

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
            if (snapshotJson != null && !snapshotJson.trim().isEmpty() && dataSourceMapper != null && connectionFactory != null) {
                JsonNode snapshot = objectMapper.readTree(snapshotJson);
                JsonNode plan = snapshot.path("plan");
                JsonNode sources = plan.path("sources");
                JsonNode sinks = plan.path("sinks");
                if ((sources.isArray() && sources.size() > 1) || (sinks.isArray() && sinks.size() > 1)) {
                    throw new IllegalStateException("ETL_RECONCILE_MULTI_ENDPOINT_UNSUPPORTED");
                }
                JsonNode source = (sources.isArray() && sources.size() > 0) ? sources.get(0) : plan.path("source");
                JsonNode sink = (sinks.isArray() && sinks.size() > 0) ? sinks.get(0) : plan.path("sink");
                Long srcDsId = extractLongId(source, "connectionId", "dataSourceId", "datasourceId");
                String srcTable = extractText(source, "table", "tableName");
                String srcSchema = extractText(source, "schema", "schemaName");
                Long dstDsId = extractLongId(sink, "connectionId", "dataSourceId", "datasourceId");
                String dstTable = extractText(sink, "table", "tableName");
                String dstSchema = extractText(sink, "schema", "schemaName");
                if (srcDsId != null || dstDsId != null) {
                    validateFrozenConnectionHashes(snapshot);
                }
                if (srcDsId != null && srcTable != null && dstDsId != null && dstTable != null) {
                    return reconcileJdbcTables(trimmedRunId, srcDsId, srcSchema, srcTable, dstDsId, dstSchema, dstTable, rejectCount, DEFAULT_SAMPLE_LIMIT);
                }
            }
        } catch (Exception ex) {
            LOG.warn("Snapshot JDBC inspection failed for runId={}, recording ERROR report: {}", trimmedRunId, ex.getMessage());
            return persistErrorReport(trimmedRunId, rejectCount, "RECONCILE_SNAPSHOT_ERROR: " + ex.getMessage());
        }

        // Non-JDBC run fallback: reconcile run counters honestly
        long diffCount = Math.abs(readRows - writtenRows - rejectCount);
        String status = !metricsPresent ? "INCOMPLETE" : (diffCount == 0L && rejectCount == 0L ? "COUNTER_ONLY" : "MISMATCH");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("mode", "COUNTER_BASED");
        detail.put("coverageMode", "COUNTERS_ONLY");
        detail.put("scanComplete", false);
        detail.put("readRows", readRows);
        detail.put("writtenRows", writtenRows);
        detail.put("rejectCount", rejectCount);
        detail.put("matched", false);
        detail.put("metricsPresent", metricsPresent);
        return persistReport(trimmedRunId, readRows, writtenRows, rejectCount, diffCount, status, detail);
    }

    private void validateFrozenConnectionHashes(JsonNode snapshot) {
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
        Set<Long> seen = new java.util.HashSet<>();
        for (JsonNode ref : refs) {
            long id = ref.path("id").asLong(-1L);
            if (id < 1L || !seen.add(id) || dataSourceMapper == null) throw new IllegalStateException("ETL_CONNECTION_CHANGED");
            DataSource current = dataSourceMapper.selectById(id);
            if (current == null || !Integer.valueOf(0).equals(current.getDeleted())
                    || !EtlJdbcCompiler.configurationHash(current).equals(ref.path("configurationHash").asText())
                    || !ref.path("credentialRef").asText("").equals("datasource:" + id)) {
                throw new IllegalStateException("ETL_CONNECTION_CHANGED");
            }
        }
        if (!seen.equals(expectedIds)) throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
    }

    private static void collectConnectionIds(JsonNode endpoint, Set<Long> expectedIds) {
        if (endpoint == null || !endpoint.isObject()) return;
        long id = extractLongId(endpoint, "connectionId", "dataSourceId", "datasourceId") == null
                ? -1L : extractLongId(endpoint, "connectionId", "dataSourceId", "datasourceId");
        if (id > 0L && !expectedIds.add(id)) return;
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
        String qualifiedSrc = qualifyTable(sourceSchema, sourceTable);
        String qualifiedDst = qualifyTable(targetSchema, targetTable);
        int boundedLimit = Math.max(1, Math.min(sampleLimit <= 0 ? DEFAULT_SAMPLE_LIMIT : sampleLimit, MAX_SAMPLE_LIMIT));

        try (Connection srcConn = connectionFactory.getConnection(srcDs);
             Connection dstConn = connectionFactory.getConnection(dstDs)) {
            return reconcileConnections(runId, srcConn, qualifiedSrc, dstConn, qualifiedDst, rejectCount, boundedLimit);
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
        int boundedLimit = Math.max(1, Math.min(sampleLimit <= 0 ? DEFAULT_SAMPLE_LIMIT : sampleLimit, MAX_SAMPLE_LIMIT));
        try {
            String sourceSchemaFingerprint = schemaFingerprint(srcConn, qualifiedSrc);
            String targetSchemaFingerprint = schemaFingerprint(dstConn, qualifiedDst);
            long srcCount = queryCount(srcConn, qualifiedSrc);
            long dstCount = queryCount(dstConn, qualifiedDst);
            if (!sourceSchemaFingerprint.equals(targetSchemaFingerprint)) {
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
                detail.put("checksumMatched", false);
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
                detail.put("checksumMatched", false);
                detail.put("schemaCompatible", true);
                detail.put("sourceSchemaFingerprint", sourceSchemaFingerprint);
                detail.put("targetSchemaFingerprint", targetSchemaFingerprint);

                detail.put("sampledRowsSource", 0);
                detail.put("sampledRowsTarget", 0);
                detail.put("inconclusiveReason", "STABLE_SHARED_KEY_REQUIRED");
                return persistReport(runId, srcCount, dstCount, rejectCount, 0L, "INCOMPLETE", detail);
            }
            List<Map<String, Object>> srcRows = queryOrderedRows(srcConn, qualifiedSrc, boundedLimit + 1);
            List<Map<String, Object>> dstRows = queryOrderedRows(dstConn, qualifiedDst, boundedLimit + 1);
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
                detail.put("checksumMatched", false);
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
            String status = matched ? "MATCHED" : (rowDiff > 0L || !checksumMatched || rejectCount > 0L ? "MISMATCH" : "SAMPLED_MATCH");

            Map<String, Object> detail = new LinkedHashMap<>();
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
        String qualifiedSrc = qualifyTable(sourceSchema, sourceTable);
        String qualifiedDst = qualifyTable(targetSchema, targetTable);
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
        String sourceSchemaFingerprint = schemaFingerprint(srcConn, qualifiedSrc);
        String targetSchemaFingerprint = schemaFingerprint(dstConn, qualifiedDst);
        if (!sourceSchemaFingerprint.equals(targetSchemaFingerprint)) {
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
        String resolvedPk = resolvePrimaryKey(srcConn, sourceSchema, sourceTable, explicitPrimaryKey, Collections.<Map<String, Object>>emptyList());

        List<Map<String, Object>> srcRows = queryOrderedRows(srcConn, qualifiedSrc, resolvedPk, boundedLimit + 1);
        List<Map<String, Object>> dstRows = queryOrderedRows(dstConn, qualifiedDst, resolvedPk, boundedLimit + 1);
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
        if (resolvedPk == null && (srcCount > boundedLimit || dstCount > boundedLimit)) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    0L, "INCOMPLETE", "STABLE_SHARED_KEY_REQUIRED");
        }
        if (resolvedPk != null) {
            List<String> pkColumns = primaryKeyColumns(srcConn, sourceSchema, sourceTable, explicitPrimaryKey);
            if (pkColumns.size() > 1) {
                return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                        0L, "INCOMPLETE", fullCoverage ? "COMPOSITE_KEY_UNSUPPORTED" : "COMPOSITE_KEY_SAMPLE_UNSUPPORTED");
            }
            if (!fullCoverage && pkColumns.size() != 1) {
                return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                        0L, "INCOMPLETE", "COMPOSITE_KEY_SAMPLE_UNSUPPORTED");
            }
        }
        if (!sourceComplete) srcRows = new ArrayList<>(srcRows.subList(0, boundedLimit));
        if (!targetComplete) dstRows = new ArrayList<>(dstRows.subList(0, boundedLimit));

        String pkCol = resolvedPk != null ? resolvedPk : resolvePrimaryKey(srcConn, sourceSchema, sourceTable, explicitPrimaryKey, srcRows);
        List<Map<String, Object>> diffs = new ArrayList<>();
        List<String> repairStatements = new ArrayList<>();
        if (sourceComplete && targetComplete && pkCol == null) {
            return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                    0L, "INCOMPLETE", "PRIMARY_KEY_REQUIRED_FOR_DIFFS");
        }

        if (pkCol != null && !pkCol.isEmpty()) {
            Map<String, Map<String, Object>> srcByPk = indexByPk(srcRows, pkCol);
            Map<String, Map<String, Object>> dstByPk = indexByPk(dstRows, pkCol);
            if (srcByPk.size() != srcRows.size() || dstByPk.size() != dstRows.size()) {
                return standaloneIncompleteReport(jobId, qualifiedSrc, qualifiedDst, boundedLimit, srcCount, dstCount,
                        0L, "INCOMPLETE", "NULL_OR_DUPLICATE_PRIMARY_KEY");
            }

            for (Map.Entry<String, Map<String, Object>> entry : srcByPk.entrySet()) {
                String pkVal = entry.getKey();
                Map<String, Object> srcRow = entry.getValue();
                Map<String, Object> dstRow = dstByPk.get(pkVal);
                if (dstRow == null) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("pk", pkVal);
                    d.put("diffType", "MISSING_IN_TARGET");
                    d.put("sourceRow", srcRow);
                    d.put("targetRow", null);
                    diffs.add(d);
                    repairStatements.add(buildInsertSql(qualifiedDst, srcRow));
                } else if (!rowsEqual(srcRow, dstRow)) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("pk", pkVal);
                    d.put("diffType", "VALUE_MISMATCH");
                    d.put("sourceRow", srcRow);
                    d.put("targetRow", dstRow);
                    diffs.add(d);
                    repairStatements.add(buildUpdateSql(qualifiedDst, pkCol, srcRow));
                }
            }
            for (Map.Entry<String, Map<String, Object>> entry : dstByPk.entrySet()) {
                if (!srcByPk.containsKey(entry.getKey())) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("pk", entry.getKey());
                    d.put("diffType", "EXTRA_IN_TARGET");
                    d.put("sourceRow", null);
                    d.put("targetRow", entry.getValue());
                    diffs.add(d);
                    repairStatements.add("-- REVIEW BEFORE EXECUTING: DELETE FROM " + qualifiedDst
                            + " WHERE " + pkCol + " = " + sqlLiteral(entry.getValue().get(pkCol)) + ";");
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
        if (!standaloneFullCoverage) repairStatements.clear();

        StringBuilder sqlArtifact = new StringBuilder();
        sqlArtifact.append("-- READ-ONLY REPAIR SQL ARTIFACT (jobId=").append(jobId).append(")\n");
        sqlArtifact.append("-- Generated for human review & manual approval. NOT auto-applied.\n");
        sqlArtifact.append("-- Source: ").append(qualifiedSrc).append(" -> Target: ").append(qualifiedDst).append("\n");
        sqlArtifact.append("-- Coverage: ").append(standaloneFullCoverage ? "FULL" : "BOUNDED_SAMPLE").append("; scanned ")
                .append(srcRows.size()).append(" source and ").append(dstRows.size()).append(" target rows.\n");
        if (!standaloneFullCoverage) sqlArtifact.append("-- Sample-derived only; not a complete repair set. Do not execute as a full-table repair.\n");
        if (repairStatements.isEmpty()) {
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
        return mapRow(rows.get(0));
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

    private Map<String, Object> persistErrorReport(String runId, long rejectCount, String errorMessage) {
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
        String detailJson;
        try {
            detailJson = objectMapper.writeValueAsString(detail);
        } catch (Exception ex) {
            detailJson = "{\"error\":\"SERIALIZATION_FAILED\"}";
        }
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
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        out.put("sourceCount", sourceCount);
        out.put("targetCount", targetCount);
        out.put("rejectCount", rejectCount);
        out.put("diffCount", diffCount);
        out.put("status", status);
        out.put("matched", "MATCHED".equals(status) && "FULL".equals(String.valueOf(detail.getOrDefault("coverageMode", "LEGACY_UNKNOWN"))));
        out.put("detail", detail);
        out.put("createdAt", now.toInstant().toString());
        return out;
    }

    private Map<String, Object> mapRow(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        String runId = stringVal(row, "run_id");
        String status = stringVal(row, "status");
        out.put("runId", runId);
        out.put("sourceCount", longVal(row, "source_count"));
        out.put("targetCount", longVal(row, "target_count"));
        out.put("rejectCount", longVal(row, "reject_count"));
        out.put("diffCount", longVal(row, "diff_count"));
        out.put("status", status);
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
        out.put("matched", "MATCHED".equals(status) && "FULL".equals(String.valueOf(detail.getOrDefault("coverageMode", "LEGACY_UNKNOWN"))));
        out.put("detail", detail);
        Object createdAt = lookupIgnoreCase(row, "created_at");
        out.put("createdAt", createdAt == null ? null : String.valueOf(createdAt));
        return out;
    }

    private static String qualifyTable(String schema, String table) {
        String safeTable = requireSafeIdentifier(table, "table");
        if (schema != null && !schema.trim().isEmpty()) {
            return requireSafeIdentifier(schema, "schema") + "." + safeTable;
        }
        return safeTable;
    }

    private static String requireSafeIdentifier(String value, String label) {
        if (value == null || !SAFE_IDENTIFIER.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException("Invalid SQL identifier for " + label + ": " + value);
        }
        return value.trim();
    }

    private static String schemaFingerprint(Connection conn, String qualifiedTable) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement("SELECT * FROM " + qualifiedTable + " WHERE 1=0");
             ResultSet rows = statement.executeQuery()) {
            ResultSetMetaData meta = rows.getMetaData();
            StringBuilder canonical = new StringBuilder().append(meta.getColumnCount()).append(';');
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                canonical.append(meta.getColumnLabel(i)).append('|')
                        .append(meta.getColumnType(i)).append('|')
                        .append(meta.getColumnTypeName(i)).append('|')
                        .append(meta.isNullable(i)).append('|')
                        .append(meta.getPrecision(i)).append('|')
                        .append(meta.getScale(i)).append(';');
            }
            return hex(MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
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

    private static List<Map<String, Object>> queryOrderedRows(Connection conn, String qualifiedTable, int limit) throws SQLException {
        return queryOrderedRows(conn, qualifiedTable, null, limit);
    }

    private static List<Map<String, Object>> queryOrderedRows(Connection conn, String qualifiedTable, String orderColumn, int limit) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT * FROM " + qualifiedTable;
        if (orderColumn != null && SAFE_IDENTIFIER.matcher(orderColumn.trim()).matches()) sql += " ORDER BY " + orderColumn.trim() + " ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int cols = meta.getColumnCount();
                while (rs.next() && rows.size() < limit) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) row.put(meta.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                    rows.add(row);
                }
            }
        }
        rows.sort((left, right) -> compareUnsigned(canonicalRowBytesUnchecked(left), canonicalRowBytesUnchecked(right)));
        return rows;
    }

    private static byte[] canonicalRowBytesUnchecked(Map<String, Object> row) {
        try { return canonicalRowBytes(row); }
        catch (IOException failure) { throw new IllegalStateException("Canonical row encoding failed", failure); }
    }

    private static List<String> primaryKeyColumns(Connection conn, String schema, String table, String explicitPrimaryKey) {
        if (explicitPrimaryKey != null && !explicitPrimaryKey.trim().isEmpty()) return Collections.singletonList(requireSafeIdentifier(explicitPrimaryKey, "primaryKey").toLowerCase(Locale.ROOT));
        List<String> columns = new ArrayList<>();
        try {
            DatabaseMetaData meta = conn.getMetaData();
            String candidate = table;
            try (ResultSet rs = meta.getPrimaryKeys(null, schema, candidate)) {
                while (rs.next()) columns.add(rs.getString("KEY_SEQ") != null ? rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT) : "");
            }
            if (columns.isEmpty()) {
                try (ResultSet rs = meta.getPrimaryKeys(null, schema, table.toUpperCase(Locale.ROOT))) {
                    while (rs.next()) columns.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
        } catch (SQLException ignored) { return Collections.emptyList(); }
        return columns;
    }

    private static String resolvePrimaryKey(Connection conn,
                                            String schema,
                                            String table,
                                            String explicitPrimaryKey,
                                            List<Map<String, Object>> sampleRows) {
        if (explicitPrimaryKey != null && !explicitPrimaryKey.trim().isEmpty()) {
            return requireSafeIdentifier(explicitPrimaryKey, "primaryKey").toLowerCase(Locale.ROOT);
        }
        try {
            DatabaseMetaData meta = conn.getMetaData();
            String[] tableCandidates = new String[]{table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT)};
            for (String candidate : tableCandidates) {
                try (ResultSet rs = meta.getPrimaryKeys(null, schema, candidate)) {
                    if (rs.next()) {
                        String col = rs.getString("COLUMN_NAME");
                        if (col != null && !col.trim().isEmpty()) {
                            return col.trim().toLowerCase(Locale.ROOT);
                        }
                    }
                }
            }
        } catch (SQLException ignored) {
            // Fall through to id column heuristic
        }
        if (!sampleRows.isEmpty() && sampleRows.get(0).containsKey("id")) {
            return "id";
        }
        return null;
    }

    private static Map<String, Map<String, Object>> indexByPk(List<Map<String, Object>> rows, String pkCol) {
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object key = row.get(pkCol);
            if (key != null) {
                map.put(String.valueOf(key), row);
            }
        }
        return map;
    }

    private static boolean rowsEqual(Map<String, Object> a, Map<String, Object> b) {
        return canonicalRowString(a).equals(canonicalRowString(b));
    }

    private static String buildInsertSql(String qualifiedTarget, Map<String, Object> row) {
        List<String> cols = new ArrayList<>(row.keySet());
        StringBuilder sb = new StringBuilder();
        sb.append("INSERT INTO ").append(qualifiedTarget).append(" (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(cols.get(i));
        }
        sb.append(") VALUES (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(sqlLiteral(row.get(cols.get(i))));
        }
        sb.append(");");
        return sb.toString();
    }

    private static String buildUpdateSql(String qualifiedTarget, String pkCol, Map<String, Object> srcRow) {
        StringBuilder sb = new StringBuilder();
        sb.append("UPDATE ").append(qualifiedTarget).append(" SET ");
        int setCount = 0;
        for (Map.Entry<String, Object> entry : srcRow.entrySet()) {
            if (pkCol.equalsIgnoreCase(entry.getKey())) continue;
            if (setCount++ > 0) sb.append(", ");
            sb.append(entry.getKey()).append(" = ").append(sqlLiteral(entry.getValue()));
        }
        sb.append(" WHERE ").append(pkCol).append(" = ").append(sqlLiteral(srcRow.get(pkCol))).append(";");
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
    }

    private static boolean hasMetric(Map<String, Object> run, String... keys) {
        for (String key : keys) if (run.containsKey(key) && run.get(key) instanceof Number) return true;
        Object summary = run.get("summary");
        if (summary instanceof Map) {
            Map<?, ?> values = (Map<?, ?>) summary;
            for (String key : keys) if (values.containsKey(key) && values.get(key) instanceof Number) return true;
        }
        return false;
    }

    private static long extractMetric(Map<String, Object> run, String... keys) {
        for (String key : keys) {
            if (run.containsKey(key) && run.get(key) instanceof Number) {
                return ((Number) run.get(key)).longValue();
            }
        }
        Object summaryObj = run.get("summary");
        if (summaryObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) summaryObj;
            for (String key : keys) {
                if (summary.containsKey(key) && summary.get(key) instanceof Number) {
                    return ((Number) summary.get(key)).longValue();
                }
            }
        }
        return 0L;
    }

    private static Long extractLongId(JsonNode node, String... keys) {
        if (node == null || node.isMissingNode()) return null;
        for (String key : keys) {
            if (node.has(key)) {
                JsonNode candidate = node.get(key);
                if (candidate != null && candidate.canConvertToLong()) {
                    return candidate.longValue();
                }
            }
        }
        return null;
    }

    private static String extractText(JsonNode node, String primary, String secondary) {
        if (node == null || node.isMissingNode()) return null;
        JsonNode candidate = node.has(primary) ? node.get(primary) : node.get(secondary);
        if (candidate != null && candidate.isTextual() && !candidate.asText().trim().isEmpty()) {
            return candidate.asText().trim();
        }
        return null;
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
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }
}
