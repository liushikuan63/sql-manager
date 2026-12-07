package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class EtlFileSchema {
    private EtlFileSchema() { }

    static ArrayNode validateConfig(JsonNode config) {
        EtlGraphContract.fields(config, "assetId", "format", "fields");
        String assetId = EtlGraphContract.text(config, "assetId", 36, false);
        if (!assetId.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            throw EtlGraphContract.invalid("ETL_FILE_ID_INVALID");
        }
        String format = EtlGraphContract.text(config, "format", 16, false);
        if (!Arrays.asList("CSV", "JSON_ARRAY", "NDJSON").contains(format)) {
            throw EtlGraphContract.invalid("ETL_FILE_FORMAT_UNAVAILABLE");
        }
        return validateFields(config.get("fields"));
    }

    static ArrayNode validateHttpConfig(JsonNode config) {
        EtlGraphContract.fields(config, "url", "format", "fields", "maxBytes", "maxPages", "retry");
        EtlGraphContract.text(config, "url", 4096, false);
        String format = EtlGraphContract.text(config, "format", 16, false);
        if (!Arrays.asList("CSV", "JSON_ARRAY", "NDJSON").contains(format)) {
            throw EtlGraphContract.invalid("ETL_HTTP_FORMAT_UNAVAILABLE");
        }
        EtlGraphContract.integer(config, "maxBytes", 1, 67108864);
        httpMaxPages(config);
        if (config.has("retry")) EtlHttpRetryContract.validate(config.get("retry"));
        return validateFields(config.get("fields"));
    }

    static int httpMaxPages(JsonNode config) {
        return config != null && config.has("maxPages")
                ? (int) EtlGraphContract.integer(config, "maxPages", 1, 100) : 1;
    }

    static ArrayNode validateFields(JsonNode fields) {
        if (fields == null || !fields.isArray() || fields.size() < 1 || fields.size() > 256) {
            throw EtlGraphContract.invalid("ETL_INVALID_ARRAY");
        }
        Set<String> names = new HashSet<>();
        for (JsonNode field : fields) {
            EtlGraphContract.fields(field, "name", "type", "nullable", "precision", "scale", "maxLength", "fractionalSecondPrecision");
            String name = EtlGraphContract.identifier(field, "name", false);
            if (!names.add(name)) throw EtlGraphContract.invalid("ETL_FILE_DUPLICATE_FIELD");
            String type = EtlGraphContract.text(field, "type", 32, false);
            if (!field.has("nullable") || !field.get("nullable").isBoolean()) {
                throw EtlGraphContract.invalid("ETL_FILE_SCHEMA_INVALID");
            }
            switch (type) {
                case "DECIMAL":
                    EtlGraphContract.fields(field, "name", "type", "nullable", "precision", "scale");
                    long precision = EtlGraphContract.integer(field, "precision", 1, 1000);
                    EtlGraphContract.integer(field, "scale", 0, precision);
                    break;
                case "STRING":
                case "BINARY":
                    EtlGraphContract.fields(field, "name", "type", "nullable", "maxLength");
                    EtlGraphContract.integer(field, "maxLength", 1, 1048576);
                    break;
                case "TIME":
                case "LOCAL_DATETIME":
                case "INSTANT":
                    EtlGraphContract.fields(field, "name", "type", "nullable", "fractionalSecondPrecision");
                    EtlGraphContract.integer(field, "fractionalSecondPrecision", 0, 9);
                    break;
                case "BOOLEAN":
                case "INT64":
                case "DATE":
                    EtlGraphContract.fields(field, "name", "type", "nullable");
                    break;
                default:
                    throw EtlGraphContract.invalid("ETL_FILE_TYPE_UNAVAILABLE");
            }
        }
        return (ArrayNode) fields;
    }
}
