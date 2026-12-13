package com.sqlmanager.common.security;

/** Stable status/message pair for ETL asset API failures (EXP-15C v9). */
public class EtlAssetException extends RuntimeException {

    private final int status;
    private final String errorCode;

    public EtlAssetException(int status, String errorCode, String message) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
    }

    public int getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public static EtlAssetException notFound() {
        return new EtlAssetException(404, "ETL_ASSET_NOT_FOUND", "资产不存在或无权访问");
    }

    public static EtlAssetException forbidden() {
        return new EtlAssetException(403, "ETL_ASSET_FORBIDDEN", "当前用户无权执行该资产操作");
    }

    public static EtlAssetException conflict(String code, String message) {
        return new EtlAssetException(409, code, message);
    }

    public static EtlAssetException invalid(String code, String message) {
        return new EtlAssetException(400, code, message);
    }

    public static EtlAssetException fanoutLimit() {
        return new EtlAssetException(422, "ETL_ASSET_FANOUT_LIMIT", "LATEST 消费者超过 100 个上限，本次发布未写入任何数据");
    }

    public static EtlAssetException unavailable() {
        return new EtlAssetException(503, "ETL_ASSET_AUDIT_UNAVAILABLE", "审计服务不可用，资产操作已取消");
    }
}
