package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;

/**
 * Non-activated coordinator: stage one complete rejection set, never commit or publish either
 * target. B5b must bind this prerequisite to admitted snapshots and independent durable ACKs.
 */
final class RejectArtifactStager {
    enum Completion { PASSED, QUALITY_THRESHOLD_EXCEEDED }
    private RejectArtifactStager() { }

    static Completion stage(RecordSource raw, TransformChain chain, NodeMetrics metrics,
                            RejectArtifactWriter reject, RecordSource.RowConsumer primary,
                            ExecutionHooks hooks, long startedNanos, int timeoutSeconds) throws Exception {
        if (raw == null || chain == null || reject == null || primary == null || hooks == null) {
            throw new IllegalArgumentException("QUALITY_REJECT_STAGE_ARGUMENT");
        }
        boolean lifecycleOwnsRaw = false, sealed = false;
        try {
            // Empty input still needs the same destination and complete schema as nonempty input.
            if (!reject.matches(chain)) throw new java.io.IOException("QUALITY_REJECT_STAGE_PLAN_INVALID");
            TransformChain.Execution execution = chain.execution(metrics, reject);
            boolean[] thresholdExceeded = {false};
            // Only this exact completion callback can classify a threshold failure as complete input.
            // A source/sink exception with the same text never earns that classification.
            try (ChainRecordSource source = ChainRecordSource.route(raw, (row, consumer) -> {
                TypedRecord result = execution.apply(row);
                if (result != null) consumer.accept(result);
            }, () -> {
                try { execution.finish(); }
                catch (IllegalArgumentException threshold) {
                    if (!"QUALITY_THRESHOLD_EXCEEDED".equals(threshold.getMessage())) throw threshold;
                    thresholdExceeded[0] = true;
                }
            }, hooks, startedNanos, timeoutSeconds)) {
                lifecycleOwnsRaw = true;
                source.read(primary);
            }
            // EOF, close and cancellation all precede seal. A complete threshold-failed set may
            // later publish independently, but this method never publishes or commits either target.
            hooks.checkMayWrite();
            reject.seal();
            sealed = true;
            return thresholdExceeded[0] ? Completion.QUALITY_THRESHOLD_EXCEEDED : Completion.PASSED;
        } catch (Exception | Error failure) {
            if (!lifecycleOwnsRaw) {
                try { raw.close(); }
                catch (Throwable closeFailure) {
                    failure.addSuppressed(new java.io.IOException("QUALITY_REJECT_SOURCE_CLOSE_FAILED"));
                }
            }
            throw failure;
        } finally {
            if (!sealed) reject.invalidateStage();
        }
    }
}
