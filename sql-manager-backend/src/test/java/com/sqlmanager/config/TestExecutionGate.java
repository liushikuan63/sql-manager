package com.sqlmanager.config;

import org.springframework.test.util.ReflectionTestUtils;

/** Explicit fixture ownership for manually constructed components; never a production fallback. */
public final class TestExecutionGate {
    private TestExecutionGate() { }
    public static RuntimeExecutionGate ready() {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000, () -> 0L);
        gate.confirmOwnership();
        for (RuntimeExecutionGate.Stage stage : RuntimeExecutionGate.Stage.values()) { gate.complete(stage); }
        return gate;
    }
    public static <T> T wire(T component) {
        ReflectionTestUtils.setField(component, "executionGate", ready());
        if (component instanceof com.sqlmanager.controller.TaskController) {
            ReflectionTestUtils.setField(component, "etlAdmission",
                    org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlAdmissionGuard.class));
        }
        if (component instanceof com.sqlmanager.controller.TaskController
                || component instanceof com.sqlmanager.service.validation.ValidationJobService) {
            ReflectionTestUtils.setField(component, "taskPhases", org.mockito.Mockito.mock(com.sqlmanager.service.TaskPhaseService.class));
            ReflectionTestUtils.setField(component, "repairGuard", org.mockito.Mockito.mock(com.sqlmanager.service.validation.ValidationRepairGuard.class));
        }
        return component;
    }
}
