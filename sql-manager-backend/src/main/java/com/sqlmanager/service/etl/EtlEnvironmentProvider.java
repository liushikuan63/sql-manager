package com.sqlmanager.service.etl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Supplies the current deployment environment; configured once, never switched at runtime. */
@Component
public class EtlEnvironmentProvider {
    private final EtlEnvironment current;

    public EtlEnvironmentProvider(
            @Value("${sql-manager.etl.environment.code:local}") String code,
            @Value("${sql-manager.etl.environment.name:Local}") String name) {
        this.current = new EtlEnvironment(code, name);
    }

    public EtlEnvironment current() { return current; }
}