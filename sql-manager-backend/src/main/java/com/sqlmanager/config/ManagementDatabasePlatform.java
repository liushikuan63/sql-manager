package com.sqlmanager.config;

import com.baomidou.mybatisplus.annotation.DbType;

import java.util.Locale;

/** Supported application-management database platforms. */
public enum ManagementDatabasePlatform {

    POSTGRESQL(DbType.POSTGRE_SQL, "postgresql"),
    MYSQL(DbType.MYSQL, "mysql"),
    H2(DbType.H2, "h2");

    private final DbType mybatisDbType;
    private final String resourceSuffix;

    ManagementDatabasePlatform(DbType mybatisDbType, String resourceSuffix) {
        this.mybatisDbType = mybatisDbType;
        this.resourceSuffix = resourceSuffix;
    }

    public DbType getMybatisDbType() {
        return mybatisDbType;
    }

    public String getSchemaLocation() {
        return "classpath:sql/schema-" + resourceSuffix + ".sql";
    }

    public String getDataLocation() {
        return "classpath:sql/data-" + resourceSuffix + ".sql";
    }

    public static ManagementDatabasePlatform from(String configuredPlatform) {
        if (configuredPlatform == null || configuredPlatform.trim().isEmpty()) {
            throw unsupported(configuredPlatform);
        }
        String normalized = configuredPlatform.trim().toUpperCase(Locale.ROOT);
        for (ManagementDatabasePlatform platform : values()) {
            if (platform.name().equals(normalized)) {
                return platform;
            }
        }
        throw unsupported(configuredPlatform);
    }

    private static IllegalArgumentException unsupported(String configuredPlatform) {
        return new IllegalArgumentException(
                "app.management-database.platform must be one of MYSQL, POSTGRESQL, H2; was: "
                        + configuredPlatform);
    }
}
