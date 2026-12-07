package com.sqlmanager.controller;

import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFileStore;
import com.sqlmanager.service.etl.EtlFlowException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EtlFileControllerTest {
    private static final byte[] DATA = "id\n1\n".getBytes(StandardCharsets.UTF_8);
    private static final String HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ASSET = "10000000-0000-8000-8000-000000000001";
    private EtlFileStore files;
    private RuntimeExecutionGate gate;
    private MockMvc http;

    @BeforeEach
    void setup() {
        files = mock(EtlFileStore.class);
        gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        http = MockMvcBuilders.standaloneSetup(new EtlFileController(files, gate))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
    }

    @Test
    void operatorUploadPassesOnlyTrustedActorAndRawBytesToTheStore() throws Exception {
        when(files.put(eq(7L), eq("upload-1"), eq(5L), eq(HASH), any())).thenAnswer(call -> {
            InputStream input = call.getArgument(4);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int value;
            while ((value = input.read()) != -1) bytes.write(value);
            assertArrayEquals(DATA, bytes.toByteArray());
            return Collections.singletonMap("assetId", ASSET);
        });
        http.perform(upload().header("userId", "999").header("X-Filename", "../../outside.csv"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.assetId").value(ASSET));
        verify(files).put(eq(7L), eq("upload-1"), eq(5L), eq(HASH), any());
    }

    @Test
    void viewerCannotUploadInspectOrReconcileAssets() throws Exception {
        http.perform(upload().requestAttr("role", "VIEWER")).andExpect(status().isForbidden());
        http.perform(get("/etl/files/" + ASSET).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        http.perform(get("/etl/files/upload").requestAttr("role", "VIEWER")
                .requestAttr("userId", 7L).header("Idempotency-Key", "upload-1"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(files);
    }

    @Test
    void unauthenticatedAndForgedActorsAreRejected() throws Exception {
        http.perform(post("/etl/files").contentType(MediaType.APPLICATION_OCTET_STREAM).content(DATA))
                .andExpect(status().isUnauthorized());
        http.perform(upload().requestAttr("userId", "7").header("userId", "7"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("ETL_AUTH_REQUIRED"));
        verifyNoInteractions(files);
    }

    @Test
    void administratorsHaveTheSameUploadContract() throws Exception {
        when(files.put(anyLong(), anyString(), anyLong(), anyString(), any()))
                .thenReturn(Collections.singletonMap("assetId", ASSET));
        http.perform(upload().requestAttr("role", "ADMIN")).andExpect(status().isCreated());
        verify(files).put(eq(7L), eq("upload-1"), eq(5L), eq(HASH), any());
    }

    @Test
    void requiresExactlyOneCanonicalIdempotencyKey() throws Exception {
        for (String invalid : new String[]{"", " upload-1", "upload/1", "upload,1"}) {
            http.perform(base().header("Idempotency-Key", invalid).header("X-File-Size", "5")
                    .header("X-File-SHA256", HASH)).andExpect(status().isBadRequest());
        }
        http.perform(base().header("X-File-Size", "5").header("X-File-SHA256", HASH))
                .andExpect(status().isBadRequest());
        http.perform(upload().header("Idempotency-Key", "second")).andExpect(status().isBadRequest());
        verifyNoInteractions(files);
    }

    @Test
    void rejectsMalformedAndOversizedLengthsBeforeReading() throws Exception {
        for (String invalid : new String[]{"0", "-1", "05", "+5", "5.0", " 5", "67108865", "99999999999999999999"}) {
            http.perform(base().header("Idempotency-Key", "upload-1").header("X-File-Size", invalid)
                    .header("X-File-SHA256", HASH)).andExpect(status().isPayloadTooLarge());
        }
        http.perform(base().header("Idempotency-Key", "upload-1").header("X-File-Size", "5", "5")
                .header("X-File-SHA256", HASH)).andExpect(status().isBadRequest());
        verifyNoInteractions(files);
    }

    @Test
    void rejectsLengthMismatchAndMissingHeaders() throws Exception {
        http.perform(base().header("Idempotency-Key", "upload-1").header("X-File-Size", "6")
                .header("X-File-SHA256", HASH)).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("ETL_FILE_SIZE_MISMATCH"));
        http.perform(base().header("Idempotency-Key", "upload-1").header("X-File-SHA256", HASH))
                .andExpect(status().isBadRequest());
        http.perform(base().header("Idempotency-Key", "upload-1").header("X-File-Size", "5"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(files);
    }

    @Test
    void digestMustBeSingleLowercaseSha256() throws Exception {
        for (String invalid : new String[]{"", "abc", HASH.toUpperCase(), HASH + "0", " " + HASH}) {
            http.perform(base().header("Idempotency-Key", "upload-1").header("X-File-Size", "5")
                    .header("X-File-SHA256", invalid)).andExpect(status().isBadRequest());
        }
        http.perform(upload().header("X-File-SHA256", HASH)).andExpect(status().isBadRequest());
        verifyNoInteractions(files);
    }

    @Test
    void encodedAndNonBinaryBodiesAreNotSilentlyDecoded() throws Exception {
        http.perform(upload().header("Content-Encoding", "gzip")).andExpect(status().isUnsupportedMediaType());
        http.perform(upload().header("Content-Encoding", "identity", "identity"))
                .andExpect(status().isUnsupportedMediaType());
        http.perform(upload().contentType(MediaType.APPLICATION_JSON)).andExpect(status().isUnsupportedMediaType());
        verifyNoInteractions(files);
    }

    @Test
    void uncertainUploadCanBeReadBackWithoutReplayingItsBody() throws Exception {
        when(files.inspectUpload(7L, "upload-1")).thenReturn(Collections.singletonMap("assetId", ASSET));
        http.perform(get("/etl/files/upload").requestAttr("role", "DBA").requestAttr("userId", 7L)
                .header("Idempotency-Key", "upload-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.assetId").value(ASSET));
        verify(files).inspectUpload(7L, "upload-1");
        verify(files, never()).put(anyLong(), anyString(), anyLong(), anyString(), any());
    }

    @Test
    void assetInspectionDoesNotExposeAnUncontrolledDownloadRoute() throws Exception {
        when(files.inspect(ASSET)).thenReturn(Collections.singletonMap("assetId", ASSET));
        http.perform(get("/etl/files/" + ASSET).requestAttr("role", "DBA"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.assetId").value(ASSET));
        http.perform(get("/etl/files/" + ASSET + "/download").requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
    }

    @Test
    void safeStoreFailuresPreserveStatusAndCode() throws Exception {
        when(files.put(anyLong(), anyString(), anyLong(), anyString(), any()))
                .thenThrow(new EtlFlowException("ETL_FILE_ID_CONFLICT", 409));
        http.perform(upload()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("ETL_FILE_ID_CONFLICT"));
        when(files.inspectUpload(7L, "missing")).thenThrow(new EtlFlowException("ETL_FILE_NOT_FOUND", 404));
        http.perform(get("/etl/files/upload").requestAttr("role", "DBA").requestAttr("userId", 7L)
                .header("Idempotency-Key", "missing")).andExpect(status().isNotFound());
    }

    @Test
    void unexpectedFailuresNeverExposeServerPathsOrBodyContent() throws Exception {
        when(files.put(anyLong(), anyString(), anyLong(), anyString(), any()))
                .thenThrow(new IllegalStateException("private/path SECRET"));
        http.perform(upload()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("ETL_FILE_STORAGE_UNAVAILABLE"))
                .andExpect(content().string(not(containsString("SECRET"))))
                .andExpect(content().string(not(containsString("private/path"))));
    }

    @Test
    void lostRuntimeOwnershipStopsUploadBeforeStoreAccess() throws Exception {
        doThrow(new IllegalStateException("private proof")).when(gate).assertReady();
        when(gate.isReady()).thenReturn(false);
        http.perform(upload()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("ETL_RUNTIME_UNAVAILABLE"));
        verifyNoInteractions(files);
    }

    private MockHttpServletRequestBuilder upload() {
        return base().header("Idempotency-Key", "upload-1").header("X-File-Size", "5").header("X-File-SHA256", HASH);
    }

    private MockHttpServletRequestBuilder base() {
        return post("/etl/files").requestAttr("role", "DBA").requestAttr("userId", 7L)
                .contentType(MediaType.APPLICATION_OCTET_STREAM).content(DATA);
    }
}
