package com.sqlmanager.service.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.PostgreSQLMetadataExtractor;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.sqlmanager.service.etl.EtlAdmissionGuard;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.DestinationIdentityGuard;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Real JDBC transactions exercise the boundary between the management ledger and target commit. */
class ValidationRepairServiceTest {
    @Test
    void previewAndApplyPreserveTypedValuesAndUseTheSourceScopeInsteadOfDisplayDetails() throws Exception {
        try (Fixture f = new Fixture()) {
            String originalReport = f.report.getDiffDetail();
            ValidationRepairView preview = f.preview();

            assertEquals("PREVIEWED", preview.getStatus());
            assertEquals("UNTOUCHED", preview.getTargetState());
            assertEquals(0L, preview.getExecutionGeneration());
            assertEquals(3, preview.getSourceRows());
            assertEquals(2, preview.getTargetRows());
            assertEquals(4, preview.getChanges().size());
            assertEquals("0", preview.getChanges().get(0).getKey());
            assertEquals("0", preview.getChanges().get(0).getAfter().get(2).getValue());
            assertEquals("false", preview.getChanges().get(0).getAfter().get(3).getValue());
            assertNull(preview.getChanges().get(1).getAfter().get(1).getValue());
            assertEquals("9007199254740993", preview.getChanges().get(3).getKey());
            assertEquals(2, f.targetJdbc.queryForObject("SELECT COUNT(*) FROM items", Integer.class));
            assertEquals(0, f.targetCommits.get());

            ValidationRepairView completed = f.service.apply(preview.getId(), 7L, true);

            assertEquals("SUCCEEDED", completed.getStatus());
            assertEquals("COMMITTED", completed.getTargetState());
            assertEquals("MATCH", completed.getResult().get("verification"));
            assertEquals(3, completed.getResult().get("verifiedRows"));
            assertEquals(4, completed.getResult().get("verifiedColumns"));
            assertEquals(2, completed.getResult().get("insertCount"));
            assertEquals(1, completed.getResult().get("updateCount"));
            assertEquals(1, completed.getResult().get("deleteCount"));
            assertEquals(Arrays.asList(0L, 1L, 9007199254740993L), f.keys());
            assertNull(f.targetJdbc.queryForObject("SELECT name FROM items WHERE id=1", String.class));
            assertEquals(new BigDecimal("12345678901234567890.123456"), f.targetJdbc.queryForObject("SELECT amount FROM items WHERE id=9007199254740993", BigDecimal.class));
            assertEquals(originalReport, f.report.getDiffDetail());
            assertEquals("SUCCEEDED", f.service.apply(preview.getId(), 7L, true).getStatus());
            assertEquals(1, f.targetCommits.get(), "A repair UUID cannot replay its target transaction");
        }
    }

    @Test
    void confirmationAndCreatorAreCheckedBeforeAnyTargetWrite() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            expectProblem(400, "confirmationRequired", () -> f.service.apply(preview.getId(), 7L, false));
            expectProblem(403, "forbidden", () -> f.service.apply(preview.getId(), 8L, true));
            expectProblem(403, "forbidden", () -> f.service.detail(preview.getId(), 8L));
            assertTrue(f.service.history(41L, 8L).isEmpty());
            assertEquals("PREVIEWED", f.service.detail(preview.getId(), 7L).getStatus());
            assertEquals(0, f.targetCommits.get());
        }
    }

    @Test
    void changedSourceTargetSchemaConfigurationOrGenerationInvalidatesWithoutWriting() throws Exception {
        for (String change : Arrays.asList("source", "target", "schema", "bothSchemas", "configuration", "generation")) {
            try (Fixture f = new Fixture()) {
                ValidationRepairView preview = f.preview();
                if ("source".equals(change)) f.sourceJdbc.update("UPDATE items SET name='changed' WHERE id=1");
                if ("target".equals(change)) f.targetJdbc.update("UPDATE items SET name='changed' WHERE id=1");
                if ("schema".equals(change)) f.targetJdbc.execute("ALTER TABLE items ALTER COLUMN name VARCHAR(101)");
                if ("bothSchemas".equals(change)) {
                    f.sourceJdbc.execute("ALTER TABLE items ALTER COLUMN name VARCHAR(101)");
                    f.targetJdbc.execute("ALTER TABLE items ALTER COLUMN name VARCHAR(101)");
                }
                if ("configuration".equals(change)) f.task.setWhereCondition("id=0");
                if ("generation".equals(change)) f.task.setExecutionGeneration(1L);

                ValidationRepairView result = f.service.apply(preview.getId(), 7L, true);

                assertTrue(Arrays.asList("INVALIDATED", "FAILED").contains(result.getStatus()), change);
                assertEquals(0, f.targetCommits.get(), change);
                assertEquals(Arrays.asList(1L, 2L), f.keys(), change);
            }
        }
    }

    @Test
    void aLaterStatementFailureRollsBackEarlierChangesInTheSameTransaction() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceJdbc.update("UPDATE items SET name='blocked' WHERE id=1");
            f.targetJdbc.execute("ALTER TABLE items ADD CONSTRAINT no_blocked CHECK(name<>'blocked')");
            ValidationRepairView preview = f.preview();

            ValidationRepairView result = f.service.apply(preview.getId(), 7L, true);

            assertEquals("FAILED", result.getStatus());
            assertEquals("ROLLED_BACK", result.getTargetState());
            assertEquals(Arrays.asList(1L, 2L), f.keys());
            assertEquals("old", f.targetJdbc.queryForObject("SELECT name FROM items WHERE id=1", String.class));
            assertEquals(0, f.targetCommits.get());
            f.protection.assertTaskSafe(1L);
        }
    }

    @Test
    void targetCommitSeesAnIndependentlyCommittedIntentAndEndpointProtection() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            f.beforeTargetCommit = () -> {
                assertEquals("COMMITTING", f.persistedStatus(preview.getId()));
                assertEquals("UNCONFIRMED", f.jdbc.queryForObject("SELECT target_state FROM t_validation_repair WHERE id=?", String.class, preview.getId()));
                expectProblem(409, "protected", () -> f.protection.assertTaskSafe(1L));
                expectProblem(409, "protected", () -> f.protection.assertProjectSafe(11L));
                expectProblem(409, "protected", () -> f.protection.assertDataSourceSafe(21L));
                expectProblem(409, "protected", () -> f.protection.assertDataSourceSafe(22L));
            };

            assertEquals("SUCCEEDED", f.service.apply(preview.getId(), 7L, true).getStatus());
            assertEquals(1, f.targetCommits.get());
            f.protection.assertNoUnresolvedRepairs();
        }
    }

    @Test
    void aRunningMigrationIntoASourceAliasBlocksBothPreviewAndApply() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            DataSource alias = Fixture.endpoint(23L);
            alias.setHost("127.0.0.1");
            alias.setDbName(f.source.getDbName());
            when(f.sources.selectById(23L)).thenReturn(alias);
            f.jdbc.update("INSERT INTO t_data_source(id,name,db_type,host,port,db_name,username,password,create_by) VALUES(23,'source alias','POSTGRESQL','127.0.0.1',5432,?,'fixture','fixture',7)", alias.getDbName());
            f.jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by) VALUES(12,'other project',22,23,7)");
            f.jdbc.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status,migrate_mode,execution_generation) VALUES(2,12,'public','items','public','items',2,2,0)");

            expectProblem(409, "targetBusy", f::preview);
            expectProblem(409, "targetBusy", () -> f.service.apply(preview.getId(), 7L, true));

            assertEquals("PREVIEWED", f.service.detail(preview.getId(), 7L).getStatus());
            assertEquals(0, f.targetCommits.get());
        }
    }

    @Test
    void sourceAndTargetLeasesCloseTheQueueAdmissionRaceDuringApply() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            ExecutorService executor = Executors.newSingleThreadExecutor();
            f.beforeTargetCommit = () -> {
                for (DataSource endpoint : Arrays.asList(f.source, f.target)) {
                    try {
                        assertFalse(executor.submit(() -> {
                            try (DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(endpoint)) {
                                return lease != null;
                            }
                        }).get(2, TimeUnit.SECONDS));
                    } catch (Exception failure) { throw new AssertionError(failure); }
                }
            };
            try {
                assertEquals("SUCCEEDED", f.service.apply(preview.getId(), 7L, true).getStatus());
                assertTrue(executor.submit(() -> {
                    try (DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(f.source)) {
                        return lease != null;
                    }
                }).get(2, TimeUnit.SECONDS));
            } finally { executor.shutdownNow(); }
        }
    }

    @Test
    void commitAcknowledgementLossKeepsUnknownWhetherTheTargetCommittedOrNot() throws Exception {
        for (boolean commitFirst : Arrays.asList(false, true)) {
            try (Fixture f = new Fixture()) {
                ValidationRepairView preview = f.preview();
                f.failCommitBefore = !commitFirst;
                f.failCommitAfter = commitFirst;

                ValidationRepairView result = f.service.apply(preview.getId(), 7L, true);

                assertEquals("UNKNOWN", result.getStatus());
                assertEquals("UNKNOWN", result.getTargetState());
                assertEquals(commitFirst ? Arrays.asList(0L, 1L, 9007199254740993L) : Arrays.asList(1L, 2L), f.keys());
                expectProblem(409, "protected", f.protection::assertNoUnresolvedRepairs);
                assertEquals("UNKNOWN", f.service.apply(preview.getId(), 7L, true).getStatus());
                assertEquals(1, f.targetCommits.get());
            }
        }
    }

    @Test
    void closeFailureAfterCommitKeepsCommittedEvidenceAndProtectsTheUnknownOutcome() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            f.failCloseAfterCommit = true;

            ValidationRepairView result = f.service.apply(preview.getId(), 7L, true);

            assertEquals("UNKNOWN", result.getStatus());
            assertEquals("COMMITTED", result.getTargetState());
            expectProblem(409, "protected", f.protection::assertNoUnresolvedRepairs);
            assertEquals(Arrays.asList(0L, 1L, 9007199254740993L), f.keys());
        }
    }

    @Test
    void postCommitMismatchCannotBeReportedAsSuccessfulOrReplayed() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            f.afterTargetCommit = () -> f.sourceJdbc.update("UPDATE items SET name='after commit' WHERE id=1");

            ValidationRepairView result = f.service.apply(preview.getId(), 7L, true);

            assertEquals("UNKNOWN", result.getStatus());
            assertEquals("COMMITTED", result.getTargetState());
            assertEquals("UNKNOWN", f.service.apply(preview.getId(), 7L, true).getStatus());
            assertEquals(1, f.targetCommits.get());
        }
    }

    @Test
    void aLostManagementCommitAcknowledgementIsReadBackBeforeTheSingleTargetCommit() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            f.loseManagementCommitAck.set(true);

            assertEquals("SUCCEEDED", f.service.apply(preview.getId(), 7L, true).getStatus());
            assertFalse(f.loseManagementCommitAck.get());
            assertEquals(1, f.targetCommits.get());
        }
    }

    @Test
    void postgresBooleanMetadataReportedAsBitUsesTheDeclaredOneBitWidth() throws Exception {
        try (Fixture f = new Fixture()) {
            when(f.metadata.getExtractor(anyString())).thenReturn(new PostgreSQLMetadataExtractor() {
                @Override public List<ColumnMeta> extractColumns(Connection connection, String schema, String table) {
                    List<ColumnMeta> columns = super.extractColumns(connection, schema, table);
                    for (ColumnMeta column : columns) {
                        if ("enabled".equals(column.getColumnName())) {
                            column.setJdbcType(Types.BIT);
                            column.setPrecision(null);
                        }
                    }
                    return columns;
                }
            });

            ValidationRepairView preview = f.preview();

            assertEquals("SUCCEEDED", f.service.apply(preview.getId(), 7L, true).getStatus());
            assertEquals(Boolean.FALSE, f.targetJdbc.queryForObject("SELECT enabled FROM items WHERE id=0", Boolean.class));
        }
    }

    @Test
    void postgresAndMysqlSignedBigintMetadataCanRepairDespiteDifferentDisplayPrecision() throws Exception {
        try (Fixture f = new Fixture()) {
            when(f.metadata.getExtractor(anyString())).thenReturn(new PostgreSQLMetadataExtractor() {
                @Override public List<ColumnMeta> extractColumns(Connection connection, String schema, String table) {
                    List<ColumnMeta> columns = super.extractColumns(connection, schema, table);
                    try {
                        boolean target = connection.getMetaData().getURL().equals(f.targetKeepAlive.getMetaData().getURL());
                        for (ColumnMeta column : columns) {
                            if ("id".equals(column.getColumnName())) {
                                column.setOriginalTypeName(target ? "BIGINT(20)" : "int8");
                                column.setPrecision(target ? 19 : null);
                                column.setScale(target ? 0 : null);
                            }
                        }
                    } catch (SQLException failure) { throw new AssertionError(failure); }
                    return columns;
                }
            });

            ValidationRepairView preview = f.preview();

            assertEquals("PREVIEWED", preview.getStatus());
            assertEquals("9007199254740993", preview.getChanges().get(3).getKey());
            assertEquals("SUCCEEDED", f.service.apply(preview.getId(), 7L, true).getStatus());
            assertEquals(Arrays.asList(0L, 1L, 9007199254740993L), f.keys());
            assertEquals(1, f.targetCommits.get());
        }
    }

    @Test
    void integerRangesDecimalPrecisionScaleAndCharacterLengthMustRemainCompatible() throws Exception {
        for (String boundary : Arrays.asList("unsignedSource", "unsignedTarget", "zerofill", "mediumint",
                "unknownInteger", "decimalPrecision", "decimalScale", "characterLength", "jdbcType")) {
            try (Fixture f = new Fixture()) {
                when(f.metadata.getExtractor(anyString())).thenReturn(new PostgreSQLMetadataExtractor() {
                    @Override public List<ColumnMeta> extractColumns(Connection connection, String schema, String table) {
                        List<ColumnMeta> columns = super.extractColumns(connection, schema, table);
                        try {
                            boolean target = connection.getMetaData().getURL().equals(f.targetKeepAlive.getMetaData().getURL());
                            for (ColumnMeta column : columns) {
                                if ("id".equals(column.getColumnName())) {
                                    if ("unsignedSource".equals(boundary) && !target) column.setOriginalTypeName("BIGINT UNSIGNED");
                                    if ("unsignedTarget".equals(boundary) && target) column.setOriginalTypeName("BIGINT(20) UNSIGNED");
                                    if ("zerofill".equals(boundary) && target) column.setOriginalTypeName("BIGINT(20) ZEROFILL");
                                    if ("mediumint".equals(boundary)) {
                                        column.setJdbcType(Types.INTEGER);
                                        column.setOriginalTypeName(target ? "MEDIUMINT(9)" : "int4");
                                    }
                                    if ("unknownInteger".equals(boundary) && target) column.setOriginalTypeName("CUSTOM_BIGINT");
                                    if ("jdbcType".equals(boundary) && target) {
                                        column.setJdbcType(Types.SMALLINT);
                                        column.setOriginalTypeName("SMALLINT");
                                    }
                                }
                                if (target && "amount".equals(column.getColumnName())) {
                                    if ("decimalPrecision".equals(boundary)) column.setPrecision(29);
                                    if ("decimalScale".equals(boundary)) column.setScale(5);
                                }
                                if (target && "name".equals(column.getColumnName()) && "characterLength".equals(boundary)) {
                                    column.setCharMaxLength(80);
                                }
                            }
                        } catch (SQLException failure) { throw new AssertionError(failure); }
                        return columns;
                    }
                });

                expectProblem(422, "unsupported", f::preview);

                assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM t_validation_repair", Integer.class), boundary);
                assertEquals(0, f.targetCommits.get(), boundary);
            }
        }
    }

    @Test
    void concurrentRequestsForOneUuidCommitOnlyOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView preview = f.preview();
            CountDownLatch committing = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            f.beforeTargetCommit = () -> {
                committing.countDown();
                try { assertTrue(release.await(2, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
            };
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<ValidationRepairView> first = executor.submit(() -> f.service.apply(preview.getId(), 7L, true));
                assertTrue(committing.await(2, TimeUnit.SECONDS));
                Future<ValidationRepairView> second = executor.submit(() -> f.service.apply(preview.getId(), 7L, true));
                release.countDown();
                assertEquals("SUCCEEDED", first.get(3, TimeUnit.SECONDS).getStatus());
                assertTrue(Arrays.asList("APPLYING", "COMMITTING", "VERIFYING", "SUCCEEDED").contains(second.get(3, TimeUnit.SECONDS).getStatus()));
                assertEquals("SUCCEEDED", f.service.detail(preview.getId(), 7L).getStatus());
                assertEquals(1, f.targetCommits.get());
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void restartConvertsEveryInflightStateToUnknownAndPreservesProtectionAfterOwnerDeletion() throws Exception {
        for (String status : Arrays.asList("APPLYING", "COMMITTING", "VERIFYING")) {
            try (Fixture f = new Fixture()) {
                ValidationRepairView preview = f.preview();
                String targetState = "VERIFYING".equals(status) ? "COMMITTED"
                        : "COMMITTING".equals(status) ? "UNCONFIRMED" : "UNTOUCHED";
                f.jdbc.update("UPDATE t_validation_repair SET status=?,target_state=? WHERE id=?",
                        status, targetState, preview.getId());

                f.service.recover();

                ValidationRepairView recovered = f.service.detail(preview.getId(), 7L);
                assertEquals("UNKNOWN", recovered.getStatus());
                assertEquals("VERIFYING".equals(status) ? "COMMITTED" : "UNKNOWN", recovered.getTargetState());
                assertEquals("UNKNOWN", f.service.apply(preview.getId(), 7L, true).getStatus());
                f.jdbc.update("UPDATE t_migration_project SET deleted=1 WHERE id=11");
                f.jdbc.update("UPDATE t_migration_task SET deleted=1 WHERE id=1");
                expectProblem(409, "protected", () -> f.protection.assertDataSourceSafe(21L));
                EtlFlowException refused = assertThrows(EtlFlowException.class, f.admission::checkWorkerMayWrite);
                assertEquals(409, refused.getStatus());
                assertEquals(0, f.targetCommits.get());
            }
        }
    }

    @Test
    void unrecognizedLedgerStatesFailClosedAndCannotBeHiddenByNewerPreviews() throws Exception {
        try (Fixture f = new Fixture()) {
            ValidationRepairView first = f.preview();
            for (int index = 0; index < 21; index++) f.preview();
            f.jdbc.update("UPDATE t_validation_repair SET status='UNKNOWN' WHERE id=?", first.getId());
            assertEquals(first.getId(), f.service.history(41L, 7L).get(0).getId());
            f.jdbc.update("UPDATE t_validation_repair SET status='FUTURE_UNSAFE' WHERE id=?", first.getId());
            expectProblem(503, "unavailable", f.protection::assertNoUnresolvedRepairs);
            expectProblem(503, "unavailable", () -> f.protection.assertTaskSafe(1L));
            EtlFlowException refused = assertThrows(EtlFlowException.class, f.admission::checkWorkerMayWrite);
            assertEquals(503, refused.getStatus());
        }
    }

    @Test
    void foldedCountReportRepairsOnlyTheActualWriteTarget() throws Exception {
        try (Fixture f = new Fixture()) {
            f.selectUppercaseTwin();
            f.report.setCheckType(1);
            f.setReportStatus("SUCCEEDED", "items");

            ValidationRepairView preview = f.preview();
            ValidationRepairView result = f.service.apply(preview.getId(), 7L, true);

            assertEquals("SUCCEEDED", result.getStatus());
            assertEquals(Arrays.asList(0L, 1L, 9007199254740993L), f.keys());
            assertEquals(0, f.targetJdbc.queryForObject("SELECT COUNT(*) FROM \"ITEMS\"", Integer.class));
            assertEquals("ITEMS", f.task.getDestTable());
        }
    }

    @Test
    void unchangedTargetKeepsPreexistingReportRepairable() throws Exception {
        for (int type : Arrays.asList(1, 2, 3)) {
            try (Fixture f = new Fixture()) {
                f.report.setCheckType(type);
                ValidationRepairView preview = f.preview();
                assertEquals("SUCCEEDED", f.service.apply(preview.getId(), 7L, true).getStatus());
                assertEquals(Arrays.asList(0L, 1L, 9007199254740993L), f.keys());
            }
        }
    }

    @Test
    void changingOnlyConfiguredCaseInvalidatesCountPreview() throws Exception {
        try (Fixture f = new Fixture()) {
            f.selectUppercaseTwin();
            f.report.setCheckType(1);
            f.setReportStatus("SUCCEEDED", "items");
            ValidationRepairView preview = f.preview();

            f.task.setDestTable("items");

            expectProblem(422, "reportUnsupported", f::preview);
            assertEquals("INVALIDATED", f.service.apply(preview.getId(), 7L, true).getStatus());
            assertEquals(0, f.targetCommits.get());
        }
    }

    @Test
    void preexistingCountReportCannotRepairAnUppercaseTwinOfTheActualWriteTarget() throws Exception {
        try (Fixture f = new Fixture()) {
            f.selectUppercaseTwin();
            f.report.setCheckType(1);

            expectProblem(422, "reportUnsupported", f::preview);
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM t_validation_repair", Integer.class));
        }
    }

    @Test
    void legacyPreviewsCannotWriteTheUppercaseTwin() throws Exception {
        for (int type : Arrays.asList(1, 2, 3)) {
            try (Fixture f = new Fixture()) {
                f.selectUppercaseTwin();
                f.report.setCheckType(type);
                expectProblem(422, "reportUnsupported", f::preview);
                // 原版本在此夹具上生成的仅配置名哈希。按当时的大写目标构建持久化清单。
                ValidationRepairManifest old = new ValidationRepairSnapshot(f.metadata, f.json).inspect(
                        f.sourceKeepAlive, f.targetKeepAlive, f.task, f.source, f.target);
                old.setReportId(41L);
                old.setConfigurationHash("84a4b7441f3d068af4d60c4014b3e80b9bc278198d45e420a1873a05559a8bdb");
                String id = java.util.UUID.randomUUID().toString();
                f.jdbc.update("INSERT INTO t_validation_repair(id,report_id,task_id,execution_generation,create_by,"
                        + "status,target_state,manifest,create_time,update_time) VALUES(?,41,1,0,7,'PREVIEWED',"
                        + "'UNTOUCHED',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", id, f.json.writeValueAsString(old));

                ValidationRepairView result = f.service.apply(id, 7L, true);
                assertEquals("INVALIDATED", result.getStatus());
                assertEquals("UNTOUCHED", result.getTargetState());
                assertEquals(0, f.targetCommits.get());
                assertEquals(Arrays.asList(1L, 2L), f.keys());
                assertEquals(0, f.targetJdbc.queryForObject("SELECT COUNT(*) FROM \"ITEMS\"", Integer.class));
            }
        }
    }

    @Test
    void legacyReportsActiveTasksAndUnsupportedTablesCannotCreateAnExecutablePreview() throws Exception {
        for (String boundary : Arrays.asList("legacy", "reportStatus", "taskStatus", "database", "autoIncrement", "compositeKey", "foreignKey", "generated", "rowLimit", "changeLimit")) {
            try (Fixture f = new Fixture()) {
                if ("legacy".equals(boundary)) f.report.setDiffDetail("[{\"sql\":\"DELETE FROM items\"}]");
                if ("reportStatus".equals(boundary)) f.setReportStatus("RUNNING");
                if ("taskStatus".equals(boundary)) f.task.setStatus(2);
                if ("database".equals(boundary)) { f.source.setDbType("ORACLE"); f.setReportStatus("SUCCEEDED"); }
                if ("autoIncrement".equals(boundary)) {
                    f.targetJdbc.execute("DROP TABLE items");
                    f.targetJdbc.execute("CREATE TABLE items(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,name VARCHAR(100),amount DECIMAL(30,6),enabled BOOLEAN)");
                }
                if ("compositeKey".equals(boundary)) {
                    f.targetJdbc.execute("ALTER TABLE items DROP PRIMARY KEY");
                    f.targetJdbc.execute("ALTER TABLE items ALTER COLUMN amount SET NOT NULL");
                    f.targetJdbc.execute("ALTER TABLE items ADD PRIMARY KEY(id,amount)");
                }
                if ("foreignKey".equals(boundary)) {
                    f.targetJdbc.execute("CREATE TABLE parent(id BIGINT PRIMARY KEY)");
                    f.targetJdbc.execute("INSERT INTO parent VALUES(1),(2)");
                    f.targetJdbc.execute("ALTER TABLE items ADD FOREIGN KEY(id) REFERENCES parent(id)");
                }
                if ("generated".equals(boundary)) f.targetJdbc.execute("ALTER TABLE items ADD derived BIGINT GENERATED ALWAYS AS(id+1)");
                if ("rowLimit".equals(boundary)) for (int index = 10; index < 511; index++) f.targetJdbc.update("INSERT INTO items VALUES(?,'too many',0,false)", index);
                if ("changeLimit".equals(boundary)) for (int index = 10; index < 111; index++) f.targetJdbc.update("INSERT INTO items VALUES(?,'too many',0,false)", index);

                ValidationRepairException failure = assertThrows(ValidationRepairException.class, f::preview, boundary);
                assertTrue(Arrays.asList(409, 422).contains(failure.getStatus()), boundary);
                assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM t_validation_repair", Integer.class), boundary);
                assertEquals(0, f.targetCommits.get(), boundary);
            }
        }
    }

    private static void expectProblem(int status, String reason, Runnable operation) {
        ValidationRepairException failure = assertThrows(ValidationRepairException.class, operation::run);
        assertEquals(status, failure.getStatus());
        assertEquals("validation.repairFlow." + reason, failure.getMessageKey());
    }

    private static final class Fixture implements AutoCloseable {
        final DriverManagerDataSource manager = database("manager", false);
        final DriverManagerDataSource sourceDb = database("source", true);
        final DriverManagerDataSource targetDb = database("target", true);
        final Connection managerKeepAlive;
        final Connection sourceKeepAlive;
        final Connection targetKeepAlive;
        final JdbcTemplate jdbc = new JdbcTemplate(manager);
        final JdbcTemplate sourceJdbc = new JdbcTemplate(sourceDb);
        final JdbcTemplate targetJdbc = new JdbcTemplate(targetDb);
        final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        final MigrationTask task = new MigrationTask();
        final MigrationProject project = new MigrationProject();
        final DataSource source = endpoint(21L);
        final DataSource target = endpoint(22L);
        final ValidationReport report = new ValidationReport();
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final RuntimeExecutionGate gate = TestExecutionGate.ready();
        final ValidationRepairGuard protection;
        final EtlAdmissionGuard admission;
        final ValidationRepairService service;
        final MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
        final AtomicInteger targetCommits = new AtomicInteger();
        final AtomicBoolean loseManagementCommitAck = new AtomicBoolean();
        Runnable beforeTargetCommit = () -> { };
        Runnable afterTargetCommit = () -> { };
        boolean failCommitBefore;
        boolean failCommitAfter;
        boolean failCloseAfterCommit;

        Fixture() throws Exception {
            managerKeepAlive = manager.getConnection();
            sourceKeepAlive = sourceDb.getConnection();
            targetKeepAlive = targetDb.getConnection();
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(managerKeepAlive);
            for (DataSource endpoint : Arrays.asList(source, target)) {
                jdbc.update("INSERT INTO t_data_source(id,name,db_type,host,port,db_name,username,password,create_by) VALUES(?,?,'POSTGRESQL','localhost',5432,?,'fixture','fixture',7)", endpoint.getId(), "endpoint" + endpoint.getId(), endpoint.getDbName());
            }
            jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by) VALUES(11,'repair project',21,22,7)");
            jdbc.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status,migrate_mode,execution_generation) VALUES(1,11,'public','items','public','items',3,2,0)");
            for (JdbcTemplate endpoint : Arrays.asList(sourceJdbc, targetJdbc)) endpoint.execute("CREATE TABLE items(id BIGINT PRIMARY KEY,name VARCHAR(100),amount DECIMAL(30,6),enabled BOOLEAN)");
            sourceJdbc.execute("INSERT INTO items VALUES(0,'zero',0,false),(1,NULL,1.234567,true),(9007199254740993,'large',12345678901234567890.123456,false),(9,'excluded',9,true)");
            targetJdbc.execute("INSERT INTO items VALUES(1,'old',2.1,NULL),(2,'extra',0,true)");
            task.setId(1L); task.setProjectId(11L); task.setStatus(3); task.setMigrateMode(2); task.setExecutionGeneration(0L);
            task.setSrcSchema("public"); task.setSrcTable("items"); task.setDestSchema("public"); task.setDestTable("items");
            task.setWhereCondition("id=0 OR id=1 OR id=9007199254740993");
            project.setId(11L); project.setSrcSourceId(21L); project.setDestSourceId(22L);
            report.setId(41L); report.setTaskId(1L); report.setResult(2); report.setCheckType(2); report.setCreateTime(LocalDateTime.now());
            setReportStatus("SUCCEEDED");
            MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
            MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
            ValidationReportMapper reports = mock(ValidationReportMapper.class);
            when(tasks.selectById(1L)).thenReturn(task);
            when(projects.selectById(11L)).thenReturn(project);
            when(sources.selectById(21L)).thenReturn(source);
            when(sources.selectById(22L)).thenReturn(target);
            when(reports.selectById(41L)).thenReturn(report);
            JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
            when(connections.getConnection(source)).thenAnswer(invocation -> sourceDb.getConnection());
            when(connections.getConnection(target)).thenAnswer(invocation -> targetConnection());
            ValidationJobService jobs = ValidationServiceTestSupport.wire(tasks, projects, sources, reports, connections);
            when(metadata.getExtractor(anyString())).thenReturn(new PostgreSQLMetadataExtractor());
            protection = new ValidationRepairGuard(jdbc, gate);
            admission = new EtlAdmissionGuard(mock(EtlFlowStore.class), jdbc, gate, protection);
            DataSourceTransactionManager transactions = new DataSourceTransactionManager(manager) {
                @Override protected void doCommit(DefaultTransactionStatus status) {
                    super.doCommit(status);
                    if (loseManagementCommitAck.get() && jdbc.queryForObject("SELECT COUNT(*) FROM t_validation_repair WHERE status='COMMITTING'", Integer.class) == 1
                            && loseManagementCommitAck.compareAndSet(true, false)) throw new TransactionSystemException("management commit acknowledgement lost");
                }
            };
            service = new ValidationRepairService(jdbc, transactions, gate, tasks, projects, sources, reports, connections,
                    json, jobs, admission, protection, new ValidationRepairSnapshot(metadata, json));
        }

        ValidationRepairView preview() { return service.preview(41L, 7L); }
        List<Long> keys() { return targetJdbc.queryForList("SELECT id FROM items ORDER BY id", Long.class); }
        String persistedStatus(String id) { return jdbc.queryForObject("SELECT status FROM t_validation_repair WHERE id=?", String.class, id); }

        void selectUppercaseTwin() throws Exception {
            task.setDestTable("ITEMS");
            targetJdbc.execute("CREATE TABLE \"ITEMS\"(id BIGINT PRIMARY KEY,name VARCHAR(100),amount DECIMAL(30,6),enabled BOOLEAN)");
            setReportStatus("SUCCEEDED");
        }

        void setReportStatus(String status) throws Exception {
            setReportStatus(status, task.getDestTable());
        }

        void setReportStatus(String status, String targetTable) throws Exception {
            ValidationEnvelope envelope = new ValidationEnvelope();
            envelope.setStatus(status);
            Map<String, Object> src = scopeEndpoint(source);
            src.put("whereCondition", task.getWhereCondition()); src.put("timeField", task.getTimeField());
            src.put("timeStart", task.getTimeStart()); src.put("timeEnd", task.getTimeEnd());
            envelope.getScope().put("source", src);
            Map<String, Object> dest = scopeEndpoint(target);
            dest.put("table", targetTable);
            if (!targetTable.equals(task.getDestTable())) {
                dest.put("configuredSchema", task.getDestSchema());
                dest.put("configuredTable", task.getDestTable());
            }
            envelope.getScope().put("target", dest);
            envelope.getScope().put("executionGeneration", task.getExecutionGeneration());
            Map<String, Object> untrustedDetail = new LinkedHashMap<>();
            untrustedDetail.put("sql", "DELETE FROM items");
            envelope.getDetails().add(untrustedDetail);
            report.setDiffDetail(json.writeValueAsString(envelope));
        }

        Connection targetConnection() throws Exception {
            Connection delegate = targetDb.getConnection();
            AtomicBoolean committed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, arguments) -> {
                if ("commit".equals(method.getName())) {
                    targetCommits.incrementAndGet();
                    beforeTargetCommit.run();
                    if (failCommitBefore) throw new SQLException("target commit acknowledgement lost before commit");
                    delegate.commit();
                    committed.set(true);
                    afterTargetCommit.run();
                    if (failCommitAfter) throw new SQLException("target commit acknowledgement lost after commit");
                    return null;
                }
                if ("close".equals(method.getName()) && failCloseAfterCommit && committed.get()) {
                    delegate.close();
                    throw new SQLException("target close acknowledgement lost");
                }
                try { return method.invoke(delegate, arguments); }
                catch (InvocationTargetException failure) { throw failure.getCause(); }
            });
        }

        private static Map<String, Object> scopeEndpoint(DataSource endpoint) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("dataSourceId", endpoint.getId()); value.put("dbType", endpoint.getDbType());
            value.put("schema", "public"); value.put("table", "items");
            return value;
        }

        private static DataSource endpoint(Long id) {
            DataSource endpoint = new DataSource();
            endpoint.setId(id); endpoint.setDbType("POSTGRESQL"); endpoint.setHost("localhost"); endpoint.setPort(5432);
            endpoint.setDbName("repair" + id); endpoint.setUsername("fixture"); endpoint.setCharset("UTF8");
            return endpoint;
        }

        private static DriverManagerDataSource database(String role, boolean postgresMode) {
            return new DriverManagerDataSource("jdbc:h2:mem:repair-" + role + "-" + UUID.randomUUID()
                    + (postgresMode ? ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE" : ""), "sa", "");
        }

        @Override public void close() throws Exception {
            sourceKeepAlive.close(); targetKeepAlive.close(); managerKeepAlive.close();
        }
    }
}
