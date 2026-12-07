package com.sqlmanager.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;

/** Parses the explicit browser origins accepted by HTTP CORS and WebSocket handshakes. */
@Component
public class AllowedOrigins {

    private final String[] values;

    public AllowedOrigins(@Value("${app.security.allowed-origins:http://localhost:3010}") String configuredOrigins) {
        this.values = Arrays.stream(configuredOrigins.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toArray(String[]::new);
        if (values.length == 0 || Arrays.stream(values).anyMatch("*"::equals)) {
            throw new IllegalStateException("APP_ALLOWED_ORIGINS 必须是至少一个明确来源，不能使用 *");
        }
    }

    public String[] values() {
        return values.clone();
    }
}
