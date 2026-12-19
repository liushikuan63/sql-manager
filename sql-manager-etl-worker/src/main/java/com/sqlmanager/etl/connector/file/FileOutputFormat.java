package com.sqlmanager.etl.connector.file;

/** Server-selected formats only; neither suffix nor minimum size comes from a client pathname. */
public enum FileOutputFormat {
    CSV(".csv", 1),
    JSON_ARRAY(".json", 2),
    NDJSON(".ndjson", 0),
    XLSX(".xlsx", 64);

    private final String extension;
    private final int minimumBytes;

    FileOutputFormat(String extension, int minimumBytes) {
        this.extension = extension;
        this.minimumBytes = minimumBytes;
    }

    public String extension() { return extension; }
    public int minimumBytes() { return minimumBytes; }
}
