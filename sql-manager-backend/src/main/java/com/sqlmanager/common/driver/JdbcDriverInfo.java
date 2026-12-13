package com.sqlmanager.common.driver;

/** 驱动管理页面使用的产品驱动状态。 */
public final class JdbcDriverInfo {

    /** BUNDLED: 应用已内置驱动；IMPORTED: 已导入外部驱动；MISSING: 当前不可用。 */
    public static final String STATUS_BUNDLED = "BUNDLED";
    public static final String STATUS_IMPORTED = "IMPORTED";
    public static final String STATUS_MISSING = "MISSING";

    private final String dbType;
    private final String driverClass;
    private final String status;
    private final String jarFileName;
    private final String sha256;
    private final long sizeBytes;
    private final String uploadedAt;
    private final String urlTemplate;
    private final boolean driverImportRequired;

    public JdbcDriverInfo(String dbType, String driverClass, String status, String jarFileName,
                          String sha256, long sizeBytes, String uploadedAt, String urlTemplate,
                          boolean driverImportRequired) {
        this.dbType = dbType;
        this.driverClass = driverClass;
        this.status = status;
        this.jarFileName = jarFileName;
        this.sha256 = sha256;
        this.sizeBytes = sizeBytes;
        this.uploadedAt = uploadedAt;
        this.urlTemplate = urlTemplate;
        this.driverImportRequired = driverImportRequired;
    }

    public String getDbType() {
        return dbType;
    }

    public String getDriverClass() {
        return driverClass;
    }

    public String getStatus() {
        return status;
    }

    public String getJarFileName() {
        return jarFileName;
    }

    public String getSha256() {
        return sha256;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getUploadedAt() {
        return uploadedAt;
    }

    public String getUrlTemplate() {
        return urlTemplate;
    }

    public boolean isDriverImportRequired() {
        return driverImportRequired;
    }
}
