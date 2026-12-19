package com.sqlmanager.service.etl;

/** Fixed server-side output formats. Never derive a pathname or content type from arbitrary input. */
public enum EtlArtifactFormat {
    CSV("file-output-v1", "http-file-output-v1", "jdbc-file-output-v1",
            "file-output-v3", "http-file-output-v3", "jdbc-file-output-v3", 5, ".csv", "text/csv;charset=UTF-8", 1),
    JSON_ARRAY("file-output-v2", "http-file-output-v2", "jdbc-file-output-v2",
            "file-output-v4", "http-file-output-v4", "jdbc-file-output-v4", 6, ".json", "application/json;charset=UTF-8", 2),
    NDJSON("file-output-v7", "http-file-output-v7", "jdbc-file-output-v7",
            "file-output-v8", "http-file-output-v8", "jdbc-file-output-v8", 9, ".ndjson", "application/x-ndjson;charset=UTF-8", 0),
    XLSX("file-output-v10", "http-file-output-v10", "jdbc-file-output-v10",
            "file-output-v11", "http-file-output-v11", "jdbc-file-output-v11", 12, ".xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", 64);

    private final String capability;
    private final String httpCapability;
    private final String jdbcCapability;
    private final String transformCapability;
    private final String httpTransformCapability;
    private final String jdbcTransformCapability;
    private final int advancedVersion;
    private final String extension;
    private final String contentType;
    private final int minimumBytes;

    EtlArtifactFormat(String capability, String httpCapability, String jdbcCapability,
                      String transformCapability, String httpTransformCapability, String jdbcTransformCapability,
                      int advancedVersion, String extension, String contentType, int minimumBytes) {
        this.capability = capability;
        this.httpCapability = httpCapability;
        this.jdbcCapability = jdbcCapability;
        this.transformCapability = transformCapability;
        this.httpTransformCapability = httpTransformCapability;
        this.jdbcTransformCapability = jdbcTransformCapability;
        this.advancedVersion = advancedVersion;
        this.extension = extension;
        this.contentType = contentType;
        this.minimumBytes = minimumBytes;
    }

    public String capability() { return capability; }
    String capability(String sourceKind) {
        return capability(sourceKind, false);
    }
    String capability(String sourceKind, boolean valueTransforms) {
        if ("FILE_SOURCE".equals(sourceKind)) return valueTransforms ? transformCapability : capability;
        if ("HTTP_SOURCE".equals(sourceKind)) return valueTransforms ? httpTransformCapability : httpCapability;
        if ("JDBC_SOURCE".equals(sourceKind)) return valueTransforms ? jdbcTransformCapability : jdbcCapability;
        throw EtlGraphContract.invalid("ETL_FILE_OUTPUT_INVALID");
    }

    String capability(String sourceKind, com.fasterxml.jackson.databind.JsonNode graph) {
        String selected = EtlChainPlanner.hasAdvancedTransforms(graph) ? advancedCapability(sourceKind)
                : capability(sourceKind, EtlChainPlanner.hasValueTransforms(graph));
        return EtlQualityContract.capability(
                "HTTP_SOURCE".equals(sourceKind) ? EtlHttpRetryContract.capability(selected, graph) : selected, graph);
    }

    private String advancedCapability(String sourceKind) {
        String prefix;
        if ("FILE_SOURCE".equals(sourceKind)) prefix = "file-output-v";
        else if ("HTTP_SOURCE".equals(sourceKind)) prefix = "http-file-output-v";
        else if ("JDBC_SOURCE".equals(sourceKind)) prefix = "jdbc-file-output-v";
        else throw EtlGraphContract.invalid("ETL_FILE_OUTPUT_INVALID");
        return prefix + advancedVersion;
    }

    static boolean supports(String capability, String sourceKind) {
        String expected = EtlHttpRetryContract.baseCapability(capability);
        for (EtlArtifactFormat format : values()) {
            if (format.capability(sourceKind).equals(expected) || format.capability(sourceKind, true).equals(expected)
                    || format.advancedCapability(sourceKind).equals(expected)) return true;
        }
        return false;
    }
    public String extension() { return extension; }
    public String contentType() { return contentType; }
    public int minimumBytes() { return minimumBytes; }

    public static EtlArtifactFormat fromName(String name) {
        for (EtlArtifactFormat format : values()) if (format.name().equals(name)) return format;
        throw EtlGraphContract.invalid("ETL_FILE_OUTPUT_INVALID");
    }

    static EtlArtifactFormat fromCapability(String capability) {
        capability = EtlHttpRetryContract.baseCapability(capability);
        for (EtlArtifactFormat format : values()) {
            if (format.capability.equals(capability) || format.httpCapability.equals(capability)
                    || format.jdbcCapability.equals(capability) || format.transformCapability.equals(capability)
                    || format.httpTransformCapability.equals(capability) || format.jdbcTransformCapability.equals(capability)
                    || format.advancedCapability("FILE_SOURCE").equals(capability)
                    || format.advancedCapability("HTTP_SOURCE").equals(capability)
                    || format.advancedCapability("JDBC_SOURCE").equals(capability)) return format;
        }
        throw EtlGraphContract.invalid("ETL_FILE_OUTPUT_INVALID");
    }
}
