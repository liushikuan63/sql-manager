package com.sqlmanager.engine.metadata;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Trino metadata extractor (DBX-03).
 *
 * <p>Trino is a federated query engine, not a storage: it has no target DDL and no
 * multi-statement transaction of its own. What it does expose is standard JDBC metadata, so the
 * generic extractor is reused with the one Trino-specific difference: objects are addressed as
 * {@code catalog.schema.table}, and the catalog must come from the connection because it is part
 * of the JDBC URL, not of the schema name.</p>
 */
@Component
@Slf4j
public class TrinoMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "TRINO";
    }

    @Override
    protected String resolveCatalog(Connection conn, String schema) throws SQLException {
        String catalog = conn.getCatalog();
        if (catalog == null || catalog.trim().isEmpty()) {
            log.warn("Trino 连接未返回 catalog，catalog 维度元数据将退化为 schema 维度");
            return null;
        }
        return catalog;
    }
}
