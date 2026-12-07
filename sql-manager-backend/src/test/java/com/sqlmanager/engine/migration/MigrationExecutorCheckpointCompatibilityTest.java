package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MigrationExecutorCheckpointCompatibilityTest {

    @Test
    void timeFieldAloneDoesNotCreateATimeBoundary() {
        MigrationContext context = MigrationContext.builder().timeField("CREATED_AT").build();
        assertFalse(BatchReader.hasTimeBoundary(context));

        context.setTimeStart("  ");
        context.setTimeEnd("2024-12-31 23:59:59");
        assertTrue(BatchReader.hasTimeBoundary(context));
    }

    @Test
    void keepsValidNanosecondCursorButRejectsLegacyMillisecondCursor() {
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS2|1710000000|987654321|AAABbbAACAAABCDAAA", "ORACLE", true, "IDX_CREATED_AT", true));
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS|1710000000123|AAABbbAACAAABCDAAA", "DAMENG", true, "IDX_CREATED_AT", true));
    }

    @Test
    void legacyMillisecondCursorRequiresManualReconciliationAndPreservesCheckpoint() throws Exception {
        MigrationContext context = baseContext("ORACLE", Collections.emptyList(), true);
        CheckpointManager checkpointManager = mock(CheckpointManager.class);
        when(checkpointManager.loadCheckpoint(91L)).thenReturn(checkpoint(
                "TS|1710000000123|AAABbbAACAAABCDAAA", 12L));

        CheckpointReconciliationRequiredException failure = assertThrows(
                CheckpointReconciliationRequiredException.class,
                () -> executor(checkpointManager).execute(context));

        assertTrue(failure.getMessage().contains("微秒/纳秒精度"), failure.getMessage());
        assertTrue(failure.getMessage().contains("已保留原断点"), failure.getMessage());
        verify(checkpointManager, never()).clearCheckpoint(anyLong());
        verify(context.getTargetConnection(), never()).createStatement();
    }

    @Test
    void clearsMalformedTimeCursorAndLegacyRowidWhenTimeIndexIsAvailable() {
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS2|1710000000|1000000000|rowid", "ORACLE", true, "IDX_CREATED_AT", true));
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "DAMENG", true, "IDX_CREATED_AT", true));
    }

    @Test
    void leavesRowidCheckpointsAloneWithoutAnOracleFamilyTimeCursor() {
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "POSTGRESQL", true, "IDX_CREATED_AT", true));
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "ORACLE", false, "IDX_CREATED_AT", true));
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "ORACLE", true, null, true));
    }

    @Test
    void resetsTimeCheckpointWhenABoundedTaskFallsBackToRowid() {
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS2|1710000000|987654321|AAABbbAACAAABCDAAA", "ORACLE", false, null, true));
    }

    @Test
    void unboundedTimeFieldKeepsRowidButResetsTimeCursorCheckpoints() {
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "ORACLE", true, "IDX_CREATED_AT", false));
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "DAMENG", false, null, false));
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS2|1710000000|987654321|AAABbbAACAAABCDAAA", "ORACLE", false, null, false));
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS|broken", "DAMENG", false, null, false));
    }

    @Test
    void targetCountFailureBlocksTimeCursorResetAndPreservesCheckpoint() throws Exception {
        MigrationContext context = baseContext("ORACLE", Collections.emptyList(), false);
        CheckpointManager.CheckpointInfo checkpoint = checkpoint(
                "TS2|1710000000|987654321|AAABbbAACAAABCDAAA", 12L);

        assertDestinationCountFailurePreservesCheckpoint(context, checkpoint);
    }

    @Test
    void targetCountFailureBlocksLegacyCompositeResetAndPreservesCheckpoint() throws Exception {
        MigrationContext context = baseContext("MYSQL", Arrays.asList("tenant_id", "id"), false);
        CheckpointManager.CheckpointInfo checkpoint = checkpoint("legacy-single-value", 12L);

        assertDestinationCountFailurePreservesCheckpoint(context, checkpoint);
    }

    @Test
    void targetCountFailureBlocksOrdinaryResumeAndPreservesCheckpoint() throws Exception {
        MigrationContext context = baseContext("MYSQL", Collections.singletonList("id"), false);
        CheckpointManager.CheckpointInfo checkpoint = checkpoint("12", 12L);

        assertDestinationCountFailurePreservesCheckpoint(context, checkpoint);
    }

    @Test
    void ignoreDuplicateCannotResumeWhenTargetCountIsBelowCheckpoint() throws Exception {
        MigrationContext context = baseContext("MYSQL", Collections.singletonList("id"), true);
        Statement statement = mock(Statement.class);
        ResultSet rows = mock(ResultSet.class);
        when(context.getTargetConnection().createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT COUNT(*) FROM \"orders_copy\"")).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getLong(1)).thenReturn(0L);

        CheckpointManager checkpointManager = mock(CheckpointManager.class);
        when(checkpointManager.loadCheckpoint(91L)).thenReturn(checkpoint("12", 12L));
        MigrationExecutor executor = executor(checkpointManager);

        RuntimeException failure = assertThrows(RuntimeException.class, () -> executor.execute(context));

        assertTrue(failure.getMessage().contains("即使 ignore_dup=true"), failure.getMessage());
        verify(checkpointManager, never()).clearCheckpoint(anyLong());
    }

    @Test
    void unsupportedOracleFilterStopsBeforeIndexProbeCheckpointOrTargetSession() {
        for (String sourceType : Arrays.asList("ORACLE", "DAMENG")) {
            MigrationContext context = baseContext(sourceType, Collections.singletonList("id"), false);
            context.setWhereCondition("state = 'READY'");
            context.setTimeField("CREATED_AT");
            context.setTimeStart("2026-01-01 00:00:00");
            CheckpointManager checkpointManager = mock(CheckpointManager.class);
            MigrationExecutor executor = executor(checkpointManager);
            ReflectionTestUtils.setField(executor, "timeCursorEnabled", true);

            RuntimeException failure = assertThrows(RuntimeException.class, () -> executor.execute(context));

            assertTrue(failure.getMessage().contains("过滤范围"), failure.getMessage());
            verifyNoInteractions(context.getSourceConnection(), context.getTargetConnection(), checkpointManager);
        }
    }

    private void assertDestinationCountFailurePreservesCheckpoint(
            MigrationContext context, CheckpointManager.CheckpointInfo checkpoint) throws Exception {
        when(context.getTargetConnection().createStatement())
                .thenThrow(new SQLException("count permission denied", "42501"));
        CheckpointManager checkpointManager = mock(CheckpointManager.class);
        when(checkpointManager.loadCheckpoint(91L)).thenReturn(checkpoint);
        MigrationExecutor executor = executor(checkpointManager);

        RuntimeException failure = assertThrows(RuntimeException.class, () -> executor.execute(context));

        assertTrue(failure.getMessage().contains("无法确认目标表当前行数"), failure.getMessage());
        assertTrue(failure.getMessage().contains("已保留原断点"), failure.getMessage());
        verify(checkpointManager, never()).clearCheckpoint(anyLong());
    }

    private MigrationExecutor executor(CheckpointManager checkpointManager) {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "checkpointManager", checkpointManager);
        return executor;
    }

    private MigrationContext baseContext(String sourceDbType, java.util.List<String> primaryKeys,
                                         boolean ignoreDuplicate) {
        return MigrationContext.builder()
                .taskId(91L)
                .sourceConnection(mock(Connection.class))
                .targetConnection(mock(Connection.class))
                .srcDbType(sourceDbType)
                .destDbType("H2")
                .srcTable("orders")
                .destTable("orders_copy")
                .primaryKeyColumns(primaryKeys)
                .totalRows(100L)
                .ignoreDup(ignoreDuplicate)
                .build();
    }

    private CheckpointManager.CheckpointInfo checkpoint(Object lastPk, long migratedRows) {
        return CheckpointManager.CheckpointInfo.builder()
                .taskId(91L)
                .lastPkValue(lastPk)
                .migratedRows(migratedRows)
                .build();
    }
}
