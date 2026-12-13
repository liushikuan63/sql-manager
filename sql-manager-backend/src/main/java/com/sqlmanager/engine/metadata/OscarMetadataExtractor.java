package com.sqlmanager.engine.metadata;

import org.springframework.stereotype.Component;

/**
 * 神通 OSCAR 元数据采集器（DBX-02）。
 *
 * <p>OSCAR 属于 Oracle 兼容族，但厂商数据字典（{@code ALL_TAB_COLUMNS} 等）与 Oracle 是否
 * 完全一致没有实测证据。这里只使用 JDBC 标准元数据接口，避免在真实实例上返回空结果；
 * 驱动由管理员导入（类名随版本可能不同，默认 {@code com.oscar.Driver}）。</p>
 */
@Component
public class OscarMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "OSCAR";
    }
}
