package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationModeTest {

    @Test
    void acceptsOnlyTheThreePersistedModesAndKeepsTheLegacyNullDefault() {
        assertEquals(MigrationMode.STRUCTURE_AND_DATA, MigrationMode.requireValid(null));
        assertTrue(MigrationMode.migratesStructure(1));
        assertFalse(MigrationMode.migratesData(1));
        assertTrue(MigrationMode.migratesData(2));
        assertFalse(MigrationMode.migratesStructure(2));
        assertTrue(MigrationMode.migratesData(3));
        assertTrue(MigrationMode.migratesStructure(3));

        assertThrows(IllegalArgumentException.class, () -> MigrationMode.requireValid(0));
        assertThrows(IllegalArgumentException.class, () -> MigrationMode.requireValid(4));
    }
}
