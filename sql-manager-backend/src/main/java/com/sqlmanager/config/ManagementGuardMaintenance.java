package com.sqlmanager.config;

import java.io.PrintStream;
import java.util.HashMap;
import java.util.Map;

/** Offline maintenance, deliberately invoked before Spring or any business initializer starts. */
public final class ManagementGuardMaintenance {
    private static final String PREFIX = "--management-guard-maintenance=";
    private ManagementGuardMaintenance() { }

    public static boolean requested(String[] args) {
        for (String arg : args) { if (arg.startsWith("--management-guard-maintenance")) { return true; } }
        return false;
    }

    public static int run(String[] args, Map<String, String> environment, PrintStream output) {
        Map<String, String> options = new HashMap<>();
        boolean stopped = false;
        boolean reconciled = false;
        try {
            for (String arg : args) {
                if ("--confirm-all-processes-workers-jdbc-stopped".equals(arg) && !stopped) { stopped = true; }
                else if ("--confirm-all-commit-outcomes-independently-reconciled".equals(arg) && !reconciled) { reconciled = true; }
                else {
                    String key;
                    String value;
                    if (arg.startsWith(PREFIX)) { key = "action"; value = arg.substring(PREFIX.length()); }
                    else if (arg.startsWith("--operator=")) { key = "operator"; value = arg.substring(11); }
                    else if (arg.startsWith("--reason=")) { key = "reason"; value = arg.substring(9); }
                    else if (arg.startsWith("--evidence=")) { key = "evidence"; value = arg.substring(11); }
                    else { throw new IllegalArgumentException(); }
                    if (options.put(key, value) != null) { throw new IllegalArgumentException(); }
                }
            }
            String action = options.get("action");
            if ("help".equals(action)) { usage(output); return 0; }
            if ((!"initialize".equals(action) && !"clear".equals(action)) || !stopped || !reconciled) {
                throw new IllegalArgumentException();
            }
            // Validate all human acknowledgements/evidence before even opening a management connection.
            require(options.get("operator")); require(options.get("reason")); require(options.get("evidence"));
            String url = require(environment.get("APP_DB_URL"));
            ManagementDatabasePlatform platform = ManagementDatabasePlatform.from(
                    environment.containsKey("APP_MANAGEMENT_DATABASE_PLATFORM")
                            ? environment.get("APP_MANAGEMENT_DATABASE_PLATFORM") : "POSTGRESQL");
            String mode = environment.containsKey("APP_MANAGEMENT_GUARD_MODE")
                    ? environment.get("APP_MANAGEMENT_GUARD_MODE") : "GUARDED";
            String token = "clear".equals(action)
                    ? require(environment.get("APP_MANAGEMENT_GUARD_EXPECTED_OWNER_TOKEN")) : null;
            try (ManagementLockSession session = ManagementLockSession.open(platform, mode, url,
                    environment.get("APP_DB_USERNAME"), environment.get("APP_DB_PASSWORD"), 2000)) {
                if (!session.acquire() || !session.proveHeld()) { throw new IllegalStateException(); }
                if ("initialize".equals(action)) {
                    session.initializeOwner(options.get("operator"), options.get("reason"), options.get("evidence"));
                } else {
                    session.clearOwner(token, options.get("operator"), options.get("reason"), options.get("evidence"));
                }
            }
            output.println("Management guard maintenance completed. Task/checkpoint/commit-intent state was not modified.");
            return 0;
        } catch (Exception refused) {
            // Driver errors, URLs, credentials, owner tokens and evidence must not enter logs.
            output.println("Management guard maintenance REFUSED. Verify offline shutdown, independent commit reconciliation, "
                    + "exact owner token, database platform and lock availability. Inspect durable owner state before retrying; "
                    + "a maintenance commit acknowledgement may itself be uncertain. No application startup was attempted.");
            usage(output);
            return 2;
        }
    }

    private static String require(String value) {
        if (value == null || value.trim().isEmpty()) { throw new IllegalArgumentException(); }
        return value;
    }

    private static void usage(PrintStream output) {
        output.println("Offline entry: java -Dfile.encoding=UTF-8 -jar sql-manager-backend-1.0.0.jar "
                + "--management-guard-maintenance=initialize|clear "
                + "--confirm-all-processes-workers-jdbc-stopped "
                + "--confirm-all-commit-outcomes-independently-reconciled "
                + "--operator=<operator> --reason=<reason> --evidence=<independent-check-reference>");
        output.println("Supply APP_DB_URL / APP_DB_USERNAME / APP_DB_PASSWORD / APP_MANAGEMENT_DATABASE_PLATFORM via environment. "
                + "clear additionally requires APP_MANAGEMENT_GUARD_EXPECTED_OWNER_TOKEN from an independent database inspection. "
                + "Never run while any old process, worker or JDBC operation can still execute. "
                + "H2 requires explicit APP_MANAGEMENT_GUARD_MODE=SINGLE_PROCESS_SMOKE and has no cross-process protection.");
    }
}
