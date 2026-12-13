package com.sqlmanager.common.exception;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.service.validation.ValidationRepairException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ValidationRepairExceptionHandlerTest {
    @Test
    void preservesProtectedConflictAndUnavailableResultContracts() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        Result<?> protectedResult = handler.handleValidationRepair(new ValidationRepairException(409, "protected"));
        assertEquals(409, protectedResult.getCode());
        assertEquals("validation.repairFlow.protected", protectedResult.getMessageKey());

        Result<?> unavailableResult = handler.handleValidationRepair(new ValidationRepairException(503, "unavailable"));
        assertEquals(503, unavailableResult.getCode());
        assertEquals("validation.repairFlow.unavailable", unavailableResult.getMessageKey());
    }
}
