package com.sqlmanager.common.dialect;

/**
 * A database product entry. The family decides SQL dialect; verification is deliberately separate
 * from the family so a new same-family product can be added without being labelled "supported".
 */
public final class DatabaseProduct {

    /** Verification level from the database support expansion plan (L0..L4). */
    public enum Verification {
        NONE, RESEARCHED, L1, L2, L3, L4
    }

    private final String code;
    private final DatabaseDialectFamily family;
    private final String driverClass;
    private final String jdbcScheme;
    private final int defaultPort;
    private final boolean targetDdlSupported;
    private final boolean acceptsDataSource;
    private final Verification verification;

    public DatabaseProduct(String code, DatabaseDialectFamily family, String driverClass,
                           String jdbcScheme, int defaultPort, boolean targetDdlSupported,
                           boolean acceptsDataSource, Verification verification) {
        this.code = code;
        this.family = family;
        this.driverClass = driverClass;
        this.jdbcScheme = jdbcScheme;
        this.defaultPort = defaultPort;
        this.targetDdlSupported = targetDdlSupported;
        this.acceptsDataSource = acceptsDataSource;
        this.verification = verification;
    }

    public String getCode() { return code; }
    public DatabaseDialectFamily getFamily() { return family; }
    public String getDriverClass() { return driverClass; }
    public String getJdbcScheme() { return jdbcScheme; }
    public int getDefaultPort() { return defaultPort; }
    public boolean isTargetDdlSupported() { return targetDdlSupported; }
    public boolean acceptsDataSource() { return acceptsDataSource; }
    public Verification getVerification() { return verification; }
}
