package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.util.RawValue;
import com.sqlmanager.etl.connector.file.TextValueCodec;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.PreviewLimitReached;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded read-only node sample collector.
 * Never opens target sinks, never writes files, and preserves exact INT64/DECIMAL lexemes.
 */
final class PreviewExecutor {

    record PreviewOutcome(String status, FailureCode code, String targetNodeId,
                          long readRows, int sampleRows, long valueBytes, long elapsedMillis,
                          boolean truncated, PreviewLimitReached.Reason truncationReason,
                          ArrayNode fields, ArrayNode rows) { }

    PreviewOutcome execute(PreviewSnapshotPlan plan, String fileRoot, HttpEndpointPolicy httpPolicy,
                           Connection jdbcSourceConnection, ExecutionHooks hooks,
                           long startedNanos, NodeMetrics metrics) {
        return execute(plan, fileRoot, httpPolicy, jdbcSourceConnection, null, hooks, startedNanos, metrics);
    }

    PreviewOutcome execute(PreviewSnapshotPlan plan, RecordSource customRawSource, ExecutionHooks hooks,
                           long startedNanos, NodeMetrics metrics) {
        return execute(plan, null, null, null, java.util.Objects.requireNonNull(customRawSource), hooks, startedNanos, metrics);
    }

    private PreviewOutcome execute(PreviewSnapshotPlan plan, String fileRoot, HttpEndpointPolicy httpPolicy,
                                   Connection jdbcSourceConnection, RecordSource injectedSource,
                                   ExecutionHooks hooks, long startedNanos, NodeMetrics metrics) {
        AtomicBoolean sampleFull = new AtomicBoolean(false);
        long[] rawDelivered = new long[1];
        List<byte[]> encodedRows = new ArrayList<>(Math.min(plan.budgets.maxSampleRows(), 32));
        long[] totalSampleBytes = new long[1];
        PreviewLimitReached.Reason truncation = PreviewLimitReached.Reason.NONE;
        long timeoutNanos = TimeUnit.SECONDS.toNanos(plan.budgets.timeoutSeconds());

        RecordSource raw = null;
        RecordSource pipeline = null;
        try {
            if (injectedSource != null) {
                raw = injectedSource;
            } else {
                if (plan.jdbcSource != null) {
                    PhysicalConnectionVerifier.verify(jdbcSourceConnection, plan.jdbcSource);
                    hooks.checkMayWrite();
                }
                raw = plan.rawSource(fileRoot, httpPolicy, jdbcSourceConnection, hooks, startedNanos, sampleFull::get);
            }
            final RecordSource innerRaw = raw;
            RecordSource cappedRaw = new RecordSource() {
                @Override public void read(RowConsumer consumer) throws Exception {
                    innerRaw.read(row -> {
                        checkActive(startedNanos, timeoutNanos);
                        if (sampleFull.get()) {
                            throw new PreviewLimitReached(PreviewLimitReached.Reason.SAMPLE_ROW_LIMIT);
                        }
                        if (rawDelivered[0] >= plan.budgets.maxReadRows()) {
                            throw new PreviewLimitReached(PreviewLimitReached.Reason.READ_ROW_LIMIT);
                        }
                        if (plan.transform == null) {
                            hooks.checkMayWrite();
                        }
                        rawDelivered[0]++;
                        consumer.accept(row);
                    });
                }
                @Override public void close() throws Exception { innerRaw.close(); }
            };

            RecordSource observed = ObservedRecordSource.wrap(cappedRaw, metrics, plan.sourceNodeId, plan.sourceKind);
            pipeline = plan.transform == null
                    ? observed
                    : new ChainRecordSource(observed, plan.transform, hooks, startedNanos, plan.budgets.timeoutSeconds(), metrics);

            try {
                pipeline.read(row -> {
                    checkActive(startedNanos, timeoutNanos);
                    RecordSnapshotSupport.checkRow(plan.outputSchema, plan.outputFields, row, "PREVIEW_OUTPUT_SCHEMA");
                    byte[] rowJson = encodeRow(row, plan.budgets.maxValueBytes());
                    if (totalSampleBytes[0] + rowJson.length > plan.budgets.maxSampleTotalBytes()) {
                        if (encodedRows.isEmpty()) {
                            throw new RecordSource.LimitExceeded(FailureCode.BATCH_LIMIT_EXCEEDED);
                        }
                        sampleFull.set(true);
                        throw new PreviewLimitReached(PreviewLimitReached.Reason.SAMPLE_ROW_LIMIT);
                    }
                    encodedRows.add(rowJson);
                    totalSampleBytes[0] += rowJson.length;
                    if (encodedRows.size() >= plan.budgets.maxSampleRows()) {
                        sampleFull.set(true);
                    }
                });
            } catch (PreviewLimitReached stopped) {
                truncation = stopped.reason();
            }

            checkActive(startedNanos, timeoutNanos);
            hooks.checkMayWrite();
            pipeline.close();
            pipeline = null;
            raw = null;

            ArrayNode rowsArray = WorkerJson.JSON.createArrayNode();
            for (byte[] jsonBytes : encodedRows) {
                rowsArray.addRawValue(new RawValue(new String(jsonBytes, StandardCharsets.UTF_8)));
            }
            boolean isTruncated = truncation != PreviewLimitReached.Reason.NONE;
            return new PreviewOutcome("SUCCEEDED", FailureCode.NONE, plan.targetNodeId,
                    rawDelivered[0], encodedRows.size(), totalSampleBytes[0], elapsedMillis(startedNanos),
                    isTruncated, truncation, plan.outputFieldsJson.deepCopy(), rowsArray);
        } catch (Throwable failure) {
            if (pipeline != null) {
                try { pipeline.close(); } catch (Throwable ignored) { }
            } else if (raw != null) {
                try { raw.close(); } catch (Throwable ignored) { }
            }
            FailureCode code = classifyFailure(failure, startedNanos, timeoutNanos);
            return new PreviewOutcome("FAILED", code, plan.targetNodeId,
                    rawDelivered[0], 0, 0L, elapsedMillis(startedNanos),
                    false, PreviewLimitReached.Reason.NONE,
                    plan.outputFieldsJson.deepCopy(), WorkerJson.JSON.createArrayNode());
        }
    }

    private static void checkActive(long startedNanos, long timeoutNanos) throws Exception {
        if (Thread.currentThread().isInterrupted()) {
            throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
        }
        if (System.nanoTime() - startedNanos >= timeoutNanos) {
            throw new SQLTimeoutException("PREVIEW_TIMEOUT");
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static FailureCode classifyFailure(Throwable failure, long startedNanos, long timeoutNanos) {
        if (failure instanceof ExecutionHooks.Halt halt) return halt.code();
        if (failure instanceof PhysicalConnectionVerifier.PreflightFailure preflight) return preflight.code;
        if (failure instanceof RecordSource.LimitExceeded limit) return limit.code();
        if (failure.getMessage() != null) {
            try { return FailureCode.valueOf(failure.getMessage()); } catch (IllegalArgumentException ignored) { }
        }
        if (failure instanceof SQLTimeoutException || System.nanoTime() - startedNanos >= timeoutNanos) {
            return FailureCode.TIMEOUT;
        }
        if (failure instanceof InterruptedIOException || Thread.currentThread().isInterrupted()) {
            return FailureCode.CANCELLED;
        }
        String msg = failure.getMessage();
        if (msg != null) {
            if (msg.contains("TRANSFORM_VALUE_INVALID") || msg.contains("QUALITY_THRESHOLD_EXCEEDED")
                    || msg.contains("JSON_VALUE") || msg.contains("CSV_VALUE") || msg.contains("FIELD_LIMIT")
                    || msg.contains("PREVIEW_OUTPUT_SCHEMA")) {
                return FailureCode.INVALID_VALUE;
            }
            if (msg.contains("VALUE_BYTES") || msg.contains("JSON_FIELD_BYTES")) {
                return FailureCode.VALUE_LIMIT_EXCEEDED;
            }
            if (msg.contains("HOOK_FAILED")) {
                return FailureCode.HOOK_FAILED;
            }
            if (msg.contains("DEADLINE") || msg.contains("TIMEOUT")) {
                return FailureCode.TIMEOUT;
            }
        }
        if (failure instanceof IllegalArgumentException) return FailureCode.INVALID_VALUE;
        if (failure instanceof IOException) return FailureCode.READ_FAILED;
        return FailureCode.INTERNAL_ERROR;
    }

    private static byte[] encodeRow(TypedRecord record, int maxFieldBytes) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
        try (JsonGenerator generator = WorkerJson.JSON.getFactory().createGenerator(bytes, JsonEncoding.UTF8)) {
            generator.writeStartObject();
            for (int i = 0; i < record.size(); i++) {
                FieldDefinition field = record.schema().field(i);
                Object value = record.get(i);
                if (value instanceof String text && text.getBytes(StandardCharsets.UTF_8).length > maxFieldBytes) {
                    throw new RecordSource.LimitExceeded(FailureCode.VALUE_LIMIT_EXCEEDED);
                }
                if (value instanceof byte[] binary && ((long) binary.length + 2) / 3 * 4 > maxFieldBytes) {
                    throw new RecordSource.LimitExceeded(FailureCode.VALUE_LIMIT_EXCEEDED);
                }
                String formatted = TextValueCodec.format(field, value);
                if (formatted != null && formatted.getBytes(StandardCharsets.UTF_8).length > maxFieldBytes) {
                    throw new RecordSource.LimitExceeded(FailureCode.VALUE_LIMIT_EXCEEDED);
                }
                generator.writeFieldName(field.name());
                if (formatted == null) {
                    generator.writeNull();
                } else {
                    switch (field.type()) {
                        case INT64, DECIMAL -> generator.writeNumber(formatted);
                        case BOOLEAN -> generator.writeBoolean((Boolean) value);
                        default -> generator.writeString(formatted);
                    }
                }
            }
            generator.writeEndObject();
        }
        return bytes.toByteArray();
    }
}
