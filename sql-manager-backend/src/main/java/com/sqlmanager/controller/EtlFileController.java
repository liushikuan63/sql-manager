package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFileStore;
import com.sqlmanager.service.etl.EtlFlowException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Enumeration;

@RestController
@RequestMapping("/etl/files")
@RequireRoles({"ADMIN", "DBA"})
public class EtlFileController {
    private final EtlFileStore files;
    private final RuntimeExecutionGate gate;

    public EtlFileController(EtlFileStore files, RuntimeExecutionGate gate) {
        this.files = files;
        this.gate = gate;
    }

    @PostMapping(consumes = "application/octet-stream")
    public ResponseEntity<Result<?>> upload(HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        String key = key(request);
        String length = header(request, "X-File-Size", "ETL_FILE_SIZE_INVALID");
        if (!length.matches("[1-9][0-9]{0,8}")) throw new EtlFlowException("ETL_FILE_SIZE_INVALID", 413);
        long size = Long.parseLong(length);
        if (size > EtlFileStore.MAX_FILE_BYTES) throw new EtlFlowException("ETL_FILE_SIZE_INVALID", 413);
        if (request.getContentLengthLong() >= 0 && request.getContentLengthLong() != size) {
            throw new EtlFlowException("ETL_FILE_SIZE_MISMATCH", 422);
        }
        String hash = header(request, "X-File-SHA256", "ETL_FILE_DIGEST_INVALID");
        if (!hash.matches("[0-9a-f]{64}")) throw new EtlFlowException("ETL_FILE_DIGEST_INVALID", 400);
        Enumeration<String> encodings = request.getHeaders("Content-Encoding");
        if (encodings.hasMoreElements() && (!"identity".equals(encodings.nextElement()) || encodings.hasMoreElements())) {
            throw new EtlFlowException("ETL_FILE_ENCODING_UNSUPPORTED", 415);
        }
        return ResponseEntity.status(201).body(Result.success(files.put(actor, key, size, hash, request.getInputStream())));
    }

    @GetMapping("/upload")
    public Result<?> uploadStatus(HttpServletRequest request) {
        gate.assertReady();
        return Result.success(files.inspectUpload(actor(request), key(request)));
    }

    @GetMapping("/{assetId}")
    public Result<?> inspect(@PathVariable String assetId) {
        gate.assertReady();
        return Result.success(files.inspect(assetId));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<?>> rejected(Exception error) {
        int status;
        String code;
        if (error instanceof EtlFlowException) {
            status = ((EtlFlowException) error).getStatus();
            code = ((EtlFlowException) error).getCode();
        } else {
            status = 503;
            code = gate.isReady() ? "ETL_FILE_STORAGE_UNAVAILABLE" : "ETL_RUNTIME_UNAVAILABLE";
        }
        return ResponseEntity.status(status).body(Result.localizedFail(status, code, "etl.error." + code));
    }

    private static long actor(HttpServletRequest request) {
        Object actor = request.getAttribute("userId");
        if (!(actor instanceof Long) || (Long) actor < 1) throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        return (Long) actor;
    }

    private static String key(HttpServletRequest request) {
        String key = header(request, "Idempotency-Key", "ETL_IDEMPOTENCY_KEY_REQUIRED");
        if (!key.matches("[A-Za-z0-9_.:-]{1,128}")) throw new EtlFlowException("ETL_IDEMPOTENCY_KEY_REQUIRED", 400);
        return key;
    }

    private static String header(HttpServletRequest request, String name, String code) {
        Enumeration<String> values = request.getHeaders(name);
        if (!values.hasMoreElements()) throw new EtlFlowException(code, 400);
        String value = values.nextElement();
        if (values.hasMoreElements()) throw new EtlFlowException(code, 400);
        return value;
    }
}
