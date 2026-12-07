package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.http.HttpRecordSource;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** One immutable HTTP input contract shared by JDBC and file-output capabilities. */
final class HttpSourcePlan {
    final String nodeId;
    final String url;
    final String origin;
    final String policyId;
    final String policyHash;
    final long maxBytes;
    final int maxPages;
    final int maxRetries;
    final FileRecordSource.Format format;
    final List<FieldSpec> fields;
    final RecordSchema schema;

    private HttpSourcePlan(JsonNode source, int maxRetries) throws IOException {
        nodeId = SnapshotPlan.nodeId(source, "nodeId");
        url = WorkerJson.text(source, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false);
        origin = WorkerJson.text(source, "origin", HttpEndpointPolicy.MAX_URL_LENGTH, false);
        policyId = WorkerJson.text(source, "policyId", 64, false);
        policyHash = lowerHash(source, "policyHash");
        maxBytes = WorkerJson.integer(source, "maxBytes", 1, RecordFileLimits.MAX_BYTES);
        maxPages = (int) SnapshotPlan.optionalInteger(source, "maxPages", 1, 1, 100);
        this.maxRetries = maxRetries;
        format = FileRecordSource.Format.valueOf(WorkerJson.text(source, "format", 32, false));
        fields = List.copyOf(RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256)));
        schema = RecordSnapshotSupport.schema(fields);
    }

    static HttpSourcePlan parse(JsonNode source, JsonNode sourceNode, String capability) throws IOException {
        try {
            WorkerJson.allowed(source, "nodeId", "url", "origin", "policyId", "policyHash", "format", "maxBytes", "maxPages", "fields", "retry");
            JsonNode config = WorkerJson.object(sourceNode, "config");
            WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry");
            int maxRetries = HttpRetryContract.maxRetries(source, capability);
            if (maxRetries != HttpRetryContract.maxRetries(config, capability)) throw WorkerJson.invalid();
            String url = WorkerJson.text(source, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false);
            if (!"HTTP_SOURCE".equals(WorkerJson.text(sourceNode, "kind", 32, false))
                    || !SnapshotPlan.nodeId(source, "nodeId").equals(SnapshotPlan.nodeId(sourceNode, "id"))
                    || !url.equals(HttpEndpointPolicy.canonicalUrl(url))
                    || !url.equals(HttpEndpointPolicy.canonicalUrl(WorkerJson.text(config, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false)))
                    || !WorkerJson.text(source, "origin", HttpEndpointPolicy.MAX_URL_LENGTH, false).equals(HttpEndpointPolicy.canonicalOrigin(url))
                    || !"http-public-v1".equals(WorkerJson.text(source, "policyId", 64, false))
                    || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(config, "format", 32, false))
                    || WorkerJson.integer(source, "maxBytes", 1, RecordFileLimits.MAX_BYTES) != WorkerJson.integer(config, "maxBytes", 1, RecordFileLimits.MAX_BYTES)
                    || SnapshotPlan.optionalInteger(source, "maxPages", 1, 1, 100) != SnapshotPlan.optionalInteger(config, "maxPages", 1, 1, 100)
                    || !WorkerJson.array(source, "fields", 1, 256).equals(WorkerJson.array(config, "fields", 1, 256))) throw WorkerJson.invalid();
            return new HttpSourcePlan(source, maxRetries);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    HttpEndpointPolicy policy(JsonNode http) throws IOException {
        try {
            WorkerJson.fields(http, "policyId", "policyHash", "allowedOrigins");
            if (!policyId.equals(WorkerJson.text(http, "policyId", 64, false))
                    || !WorkerJson.sameHash(policyHash, lowerHash(http, "policyHash"))) throw WorkerJson.invalid();
            ArrayNode allowed = WorkerJson.array(http, "allowedOrigins", 1, HttpEndpointPolicy.MAX_ORIGINS);
            List<String> origins = new ArrayList<>(allowed.size());
            String previous = null;
            for (JsonNode value : allowed) {
                if (!value.isTextual()) throw WorkerJson.invalid();
                String current = value.textValue();
                if (!current.equals(HttpEndpointPolicy.canonicalOrigin(current))
                        || previous != null && previous.compareTo(current) >= 0) throw WorkerJson.invalid();
                origins.add(current);
                previous = current;
            }
            if (!origins.contains(origin) || !WorkerJson.sameHash(policyHash, WorkerJson.snapshotHash(allowed))) throw WorkerJson.invalid();
            return new HttpEndpointPolicy(new LinkedHashSet<>(origins), InetAddress::getAllByName);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    RecordSource source(HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos,
                        long maxRows, int maxValueBytes, int timeoutSeconds) {
        RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES, maxRows,
                maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
        long deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        return checkedSource(new HttpRecordSource(url, schema, limits, format, maxBytes, maxPages, maxRetries, policy, hooks, deadlineNanos));
    }

    RecordSource checkedSource(RecordSource delegate) {
        return new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                delegate.read(row -> {
                    RecordSnapshotSupport.checkRow(schema, fields, row, "HTTP_FIELD_LIMIT");
                    consumer.accept(row);
                });
            }
            @Override public void close() throws Exception { delegate.close(); }
        };
    }

    private static String lowerHash(JsonNode node, String field) throws IOException {
        String hash = WorkerJson.text(node, field, 64, false);
        if (!hash.matches("[0-9a-f]{64}")) throw WorkerJson.invalid();
        return hash;
    }
}
