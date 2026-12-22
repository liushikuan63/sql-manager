package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** The backend prepares the table. The worker validates its declaration and only writes the frozen target. */
final class JdbcSinkContract {
    private static final String CREATION = "tableCreation";
    private static final Pattern NAME = Pattern.compile("[\\p{L}_][\\p{L}\\p{Nd}_]*");
    private static final Set<String> PG_SYSTEM_COLUMNS = Set.of("ctid", "xmin", "xmax", "cmin", "cmax", "tableoid");

    private JdbcSinkContract() { }

    static void configFields(JsonNode config, boolean routeOutbound) throws IOException {
        if (routeOutbound) {
            WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "writeMode",
                    "conflictKeys", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes", CREATION);
        } else {
            WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "writeMode",
                    "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes", CREATION);
        }
    }

    static void checkBudget(JsonNode budget, SnapshotPlan.FrozenTable sink, JsonNode config,
                            List<JdbcBatchPlan.Mapping> mappings) throws IOException {
        if (!config.has(CREATION)) {
            WorkerJson.fieldsWithBinding(budget, "schema", "table", "writeMode", "batchSize", "maxRows",
                    "timeoutSeconds", "maxValueBytes");
            return;
        }
        WorkerJson.fieldsWithBinding(budget, "schema", "table", "writeMode", "batchSize", "maxRows",
                "timeoutSeconds", "maxValueBytes", CREATION);
        JsonNode option = WorkerJson.object(config, CREATION);
        WorkerJson.fields(option, "mode", "primaryKeys");
        String mode = WorkerJson.text(option, "mode", 16, false);
        if (!("BEFORE_PUBLISH".equals(mode) || "ON_RUN".equals(mode)) || !option.equals(budget.get(CREATION))
                || !config.path("dataSourceRef").equals(budget.path("dataSourceRef"))
                || !sink.jdbc.schema().equals(WorkerJson.identifier(config, "schema", false))) throw WorkerJson.invalid();

        // JdbcTable rejects nullable or repeated keys. Each adapter already checked mapped key coverage.
        ArrayNode keys = WorkerJson.array(option, "primaryKeys", 1, 16);
        List<String> primaryKey = sink.jdbc.primaryKey();
        if (keys.size() != primaryKey.size()) throw WorkerJson.invalid();
        for (int i = 0; i < keys.size(); i++) {
            if (!primaryKey.get(i).equals(keys.get(i).textValue())) throw WorkerJson.invalid();
        }

        // Some non-native dialects share the DML adapter but cannot opt into this contract.
        boolean postgres = switch (sink.protocolDialect) {
            case "POSTGRESQL" -> true;
            case "MYSQL" -> false;
            default -> throw WorkerJson.invalid();
        };
        checkLength(sink.jdbc.schema(), postgres);
        checkName(sink.jdbc.table(), postgres);
        Set<String> names = new HashSet<>();
        for (JdbcBatchPlan.Mapping mapping : mappings) {
            checkName(mapping.target(), postgres);
            String folded = mapping.target().toLowerCase(Locale.ROOT);
            if (!names.add(folded) || (postgres && PG_SYSTEM_COLUMNS.contains(folded))) throw WorkerJson.invalid();
        }
    }

    private static void checkName(String name, boolean postgres) throws IOException {
        checkLength(name, postgres);
        if (!NAME.matcher(name).matches()) throw WorkerJson.invalid();
    }

    private static void checkLength(String name, boolean postgres) throws IOException {
        if (postgres ? name.getBytes(StandardCharsets.UTF_8).length > 63 : name.length() > 64) throw WorkerJson.invalid();
    }
}
