package com.sqlmanager.engine.validation;

import com.sqlmanager.entity.MigrationTask;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ValidationQueryScopeTest {
    @ParameterizedTest
    @ValueSource(strings = {"id = 1; DELETE FROM records", "id = 1 -- comment", "id IN (SELECT id FROM records)",
            "sleep(10) = 0", "CURRENT_TIMESTAMP > '2026-01-01'", "CURRENT_USER = 'admin'", "id = ?"})
    void nonLiteralOrAmbiguousPredicatesAreRejectedRatherThanChangingTheComparedRange(String filter) {
        MigrationTask task = new MigrationTask(); task.setWhereCondition(filter);
        assertThrows(ValidationScopeException.class, () -> ValidationQueryScope.sourcePredicate(task, "POSTGRESQL"));
    }
}
