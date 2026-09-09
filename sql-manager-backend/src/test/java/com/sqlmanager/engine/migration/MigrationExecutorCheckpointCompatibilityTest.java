package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationExecutorCheckpointCompatibilityTest {

    @Test
    void keepsValidNanosecondAndLegacyTimeCursorsForOracleFamily() {
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS2|1710000000|987654321|AAABbbAACAAABCDAAA", "ORACLE", true, "IDX_CREATED_AT"));
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS|1710000000123|AAABbbAACAAABCDAAA", "DAMENG", true, "IDX_CREATED_AT"));
    }

    @Test
    void clearsMalformedTimeCursorAndLegacyRowidWhenTimeIndexIsAvailable() {
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "TS2|1710000000|1000000000|rowid", "ORACLE", true, "IDX_CREATED_AT"));
        assertTrue(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "DAMENG", true, "IDX_CREATED_AT"));
    }

    @Test
    void leavesCheckpointsAloneWithoutAnOracleFamilyTimeCursor() {
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "POSTGRESQL", true, "IDX_CREATED_AT"));
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "ORACLE", false, "IDX_CREATED_AT"));
        assertFalse(MigrationExecutor.requiresTimeCursorCheckpointReset(
                "AAABbbAACAAABCDAAA", "ORACLE", true, null));
    }
}
