package com.sqlmanager.controller;

import com.sqlmanager.service.validation.ValidationRepairException;
import com.sqlmanager.service.validation.ValidationRepairService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ValidationRepairControllerTest {
    @Test
    void previewAcceptsOnlyTheServerOwnedScopeAndAuthenticatedActor() {
        ValidationRepairService service = mock(ValidationRepairService.class);
        ValidationRepairController controller = new ValidationRepairController(service);
        MockHttpServletRequest request = actor(7L);

        controller.preview(41L, null, request);
        controller.preview(41L, Collections.emptyMap(), request);
        ValidationRepairException refused = assertThrows(ValidationRepairException.class,
                () -> controller.preview(41L, Collections.singletonMap("sql", "DELETE FROM items"), request));

        assertEquals(400, refused.getStatus());
        verify(service, times(2)).preview(41L, 7L);
        verifyNoMoreInteractions(service);
    }

    @Test
    void applyRequiresTheSingleExplicitBooleanConfirmationAndKeepsTheUuid() {
        ValidationRepairService service = mock(ValidationRepairService.class);
        ValidationRepairController controller = new ValidationRepairController(service);
        MockHttpServletRequest request = actor(7L);
        for (Object value : Arrays.asList(null, false, "true", 1)) {
            Map<String, Object> body = Collections.singletonMap("confirmDedicatedTarget", value);
            assertEquals(400, assertThrows(ValidationRepairException.class,
                    () -> controller.apply("repair-uuid", body, request)).getStatus());
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("confirmDedicatedTarget", true);
        extra.put("changes", Collections.emptyList());
        assertEquals(400, assertThrows(ValidationRepairException.class,
                () -> controller.apply("repair-uuid", extra, request)).getStatus());
        verifyNoInteractions(service);

        controller.apply("repair-uuid", Collections.singletonMap("confirmDedicatedTarget", true), request);

        verify(service).apply("repair-uuid", 7L, true);
    }

    @Test
    void everyEntryPointRejectsMissingOrInvalidRequestIdentity() {
        ValidationRepairService service = mock(ValidationRepairService.class);
        ValidationRepairController controller = new ValidationRepairController(service);
        for (Object value : Arrays.asList(null, "7", 7, 0L, -1L)) {
            MockHttpServletRequest request = actor(value);
            assertEquals(401, assertThrows(ValidationRepairException.class, () -> controller.preview(41L, null, request)).getStatus());
            assertEquals(401, assertThrows(ValidationRepairException.class, () -> controller.detail("uuid", request)).getStatus());
            assertEquals(401, assertThrows(ValidationRepairException.class, () -> controller.history(41L, request)).getStatus());
            assertEquals(401, assertThrows(ValidationRepairException.class,
                    () -> controller.apply("uuid", Collections.singletonMap("confirmDedicatedTarget", true), request)).getStatus());
        }
        verifyNoInteractions(service);
    }

    @Test
    void historyAndDetailPassTheAuthenticatedActorToTheDurableLedger() {
        ValidationRepairService service = mock(ValidationRepairService.class);
        ValidationRepairController controller = new ValidationRepairController(service);

        controller.history(41L, actor(7L));
        controller.detail("repair-uuid", actor(7L));

        verify(service).history(41L, 7L);
        verify(service).detail("repair-uuid", 7L);
        verifyNoMoreInteractions(service);
    }

    private static MockHttpServletRequest actor(Object userId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (userId != null) request.setAttribute("userId", userId);
        return request;
    }
}
