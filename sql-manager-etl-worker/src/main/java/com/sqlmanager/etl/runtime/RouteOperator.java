package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * P3: Conditional multi-branch router. Evaluates ordered case predicates against each row and
 * returns the matched source port(s) according to {@code matchMode} ({@code FIRST_MATCH} or
 * {@code ALL_MATCH}), falling back to {@code defaultPort} when no case matches.
 */
final class RouteOperator {
    enum MatchMode { FIRST_MATCH, ALL_MATCH }

    record RouteCase(String port, String label, Predicate<TypedRecord> predicate) { }

    private final MatchMode matchMode;
    private final String defaultPort;
    private final List<RouteCase> cases;
    private final Set<String> validPorts;

    private RouteOperator(MatchMode matchMode, String defaultPort, List<RouteCase> cases, Set<String> validPorts) {
        this.matchMode = matchMode;
        this.defaultPort = defaultPort;
        this.cases = List.copyOf(cases);
        this.validPorts = Set.copyOf(validPorts);
    }

    static RouteOperator compile(JsonNode config, List<RecordSnapshotSupport.FieldSpec> inputFields, int budget)
            throws IOException {
        WorkerJson.allowed(config, "matchMode", "defaultPort", "cases");
        String modeText = WorkerJson.text(config, "matchMode", 16, false);
        MatchMode mode;
        switch (modeText) {
            case "FIRST_MATCH" -> mode = MatchMode.FIRST_MATCH;
            case "ALL_MATCH" -> mode = MatchMode.ALL_MATCH;
            default -> throw WorkerJson.invalid();
        }
        String defaultPort = config.has("defaultPort") && !config.get("defaultPort").isNull()
                ? WorkerJson.text(config, "defaultPort", 16, false) : "default";
        if (!"default".equals(defaultPort)) throw WorkerJson.invalid();
        ArrayNode casesNode = WorkerJson.array(config, "cases", 1, 8);
        List<RouteCase> compiledCases = new ArrayList<>(casesNode.size());
        Set<String> ports = new HashSet<>();
        ports.add(defaultPort);
        for (int i = 0; i < casesNode.size(); i++) {
            JsonNode c = casesNode.get(i);
            WorkerJson.allowed(c, "port", "label", "predicate");
            String port = WorkerJson.text(c, "port", 16, false);
            if (!port.matches("case_[0-7]") || !ports.add(port)) throw WorkerJson.invalid();
            String label = c.has("label") && !c.get("label").isNull()
                    ? WorkerJson.text(c, "label", 64, true) : port;
            JsonNode predNode = c.get("predicate");
            if (predNode == null || !predNode.isObject()) throw WorkerJson.invalid();
            Predicate<TypedRecord> predicate = TransformChain.compilePredicate(predNode, inputFields, budget);
            compiledCases.add(new RouteCase(port, label, predicate));
        }
        return new RouteOperator(mode, defaultPort, compiledCases, ports);
    }

    boolean isValidPort(String port) {
        return validPorts.contains(port);
    }

    Set<String> validPorts() {
        return validPorts;
    }

    List<String> evaluate(TypedRecord row) {
        if (matchMode == MatchMode.FIRST_MATCH) {
            for (RouteCase c : cases) {
                if (c.predicate().test(row)) {
                    return List.of(c.port());
                }
            }
            return List.of(defaultPort);
        }
        List<String> matched = new ArrayList<>();
        for (RouteCase c : cases) {
            if (c.predicate().test(row)) {
                matched.add(c.port());
            }
        }
        if (matched.isEmpty()) {
            return List.of(defaultPort);
        }
        return matched;
    }
}
