package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigInteger;

/** Immutable policy only. Counters belong to a single execution, never to a compiled stage. */
record AssertionQualityPolicy(Action action, Long maxFailures, Integer maxFailureRatioBps) {
    enum Action { WARN, DROP, REJECT }

    static AssertionQualityPolicy parse(JsonNode config) throws IOException {
        JsonNode policy = WorkerJson.object(config, "quality");
        WorkerJson.allowed(policy, "action", "maxFailures", "maxFailureRatioBps");
        Action action;
        try { action = Action.valueOf(WorkerJson.text(policy, "action", 16, false)); }
        catch (IllegalArgumentException failure) { throw WorkerJson.invalid(); }
        Long count = policy.has("maxFailures") ? WorkerJson.integer(policy, "maxFailures", 0, Long.MAX_VALUE) : null;
        Integer ratio = policy.has("maxFailureRatioBps")
                ? (int) WorkerJson.integer(policy, "maxFailureRatioBps", 0, 10_000) : null;
        return new AssertionQualityPolicy(action, count, ratio);
    }

    boolean exceeded(long input, long failures) {
        if (input < 0 || failures < 0 || failures > input) throw new IllegalArgumentException("QUALITY_STATE_INVALID");
        if (maxFailures != null && failures > maxFailures) return true;
        // Compare integers without rounding or long multiplication overflow. Empty input is 0%.
        return maxFailureRatioBps != null && BigInteger.valueOf(failures).multiply(BigInteger.valueOf(10_000))
                .compareTo(BigInteger.valueOf(input).multiply(BigInteger.valueOf(maxFailureRatioBps))) > 0;
    }
}
