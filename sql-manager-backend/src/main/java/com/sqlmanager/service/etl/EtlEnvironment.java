package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Deployment-scoped environment identity (EXP-08B). This is not master data: one running
 * deployment resolves logical data source references against its own t_data_source namespace.
 */
public final class EtlEnvironment {
    public static final String RESOLUTION = "DATA_SOURCE_NAME";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private final String code;
    private final String name;

    public EtlEnvironment(String code, String name) {
        String normalizedCode = code == null ? "" : code.trim();
        String normalizedName = name == null ? "" : name.trim();
        if (!CODE.matcher(normalizedCode).matches()) {
            throw new IllegalArgumentException("invalid ETL environment code");
        }
        if (normalizedName.isEmpty() || normalizedName.length() > 128) {
            throw new IllegalArgumentException("invalid ETL environment name");
        }
        for (int i = 0; i < normalizedName.length(); i++) {
            char character = normalizedName.charAt(i);
            if (Character.isISOControl(character) || Character.isSurrogate(character)) {
                throw new IllegalArgumentException("invalid ETL environment name");
            }
        }
        this.code = normalizedCode;
        this.name = normalizedName;
    }

    public String getCode() { return code; }

    public String getName() { return name; }

    public ObjectNode describe() {
        return JSON.createObjectNode().put("code", code).put("name", name).put("resolution", RESOLUTION);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof EtlEnvironment)) return false;
        EtlEnvironment that = (EtlEnvironment) other;
        return code.equals(that.code) && name.equals(that.name);
    }

    @Override
    public int hashCode() { return Objects.hash(code, name); }

    @Override
    public String toString() { return code + " (" + name + ")"; }
}