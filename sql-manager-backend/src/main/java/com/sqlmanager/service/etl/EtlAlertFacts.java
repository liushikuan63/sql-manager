package com.sqlmanager.service.etl;

import java.util.Map;

/** Committed, generation-checked run facts. Missing metrics and schedule IDs remain unknown. */
@FunctionalInterface
public interface EtlAlertFacts {
    Map<String, Object> getRunFacts(String runId);
}
