package com.sqlmanager.service.alert;

import java.util.Map;
import java.util.UUID;

/**
 * A stable business key goes to the receiver; each transport attempt has a separate v11 receipt.
 * A UUID + generation (19 digits at most) + one digit attempt fits delivery_log.id VARCHAR(64).
 */
final class TerminalReceipt {
    private static final String PREFIX = "alt:";
    final String key;
    final long generation;
    final int attempt;

    TerminalReceipt(String key, long generation, int attempt) {
        this.key = key;
        this.generation = generation;
        this.attempt = attempt;
    }

    String prefix() {
        return PREFIX + key.substring("ALERT:".length()) + ":" + generation + ":";
    }

    String id() {
        return prefix() + attempt;
    }

    String sameGenerationPattern() {
        return PREFIX + "%:" + generation + ":%";
    }

    static void describe(Map<String, Object> delivery) {
        String id = String.valueOf(delivery.get("id"));
        if (!id.startsWith(PREFIX)) return; // sample/test channels and pre-upgrade receipts
        String[] parts = id.split(":");
        if (parts.length != 4) return;
        try {
            String key = "ALERT:" + UUID.fromString(parts[1]);
            long generation = Long.parseLong(parts[2]);
            int attempt = Integer.parseInt(parts[3]);
            delivery.put("deliveryKey", key);
            delivery.put("executionGeneration", generation);
            delivery.put("attempt", attempt);
        } catch (IllegalArgumentException ignored) {
            // Keep non-standard historical receipts readable.
        }
    }
}
