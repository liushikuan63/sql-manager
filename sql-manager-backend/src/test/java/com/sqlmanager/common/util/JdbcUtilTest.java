package com.sqlmanager.common.util;

import org.junit.jupiter.api.Test;

import java.sql.DriverPropertyInfo;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcUtilTest {

    @Test
    void mysqlDoesNotForceTlsOffOrEnableUntrustedPublicKeyRetrieval() throws Exception {
        String url = JdbcUtil.buildJdbcUrl("MYSQL", "127.0.0.1", 3306, "source");

        assertFalse(url.contains("useSSL=false"));
        assertFalse(url.contains("sslMode=DISABLED"));
        assertFalse(url.contains("allowPublicKeyRetrieval=true"));
        assertEquals("PREFERRED", mysqlProperty(url, "sslMode"));
        assertEquals("false", mysqlProperty(url, "allowPublicKeyRetrieval"));
    }

    @Test
    void mysqlRetainsTimeoutsBatchingEncodingAndDetectsTheActualSessionTimeZone() throws Exception {
        String url = JdbcUtil.buildJdbcUrl("mysql", "127.0.0.1", 13326, "source");

        assertTrue(url.startsWith("jdbc:mysql://127.0.0.1:13326/source?"));
        assertTrue(url.contains("useUnicode=true&characterEncoding=utf8"));
        assertEquals("SERVER", mysqlProperty(url, "connectionTimeZone"));
        assertEquals("true", mysqlProperty(url, "preserveInstants"));
        assertFalse(url.contains("Asia/Shanghai"));
        assertTrue(url.contains("rewriteBatchedStatements=true"));
        assertTrue(url.contains("connectTimeout=" + JdbcUtil.DEFAULT_LOGIN_TIMEOUT_SECONDS * 1000));
        assertTrue(url.contains("socketTimeout=" + JdbcUtil.DEFAULT_SOCKET_TIMEOUT_MS));
    }

    @Test
    void postgresUrlRemainsUnchanged() {
        assertEquals("jdbc:postgresql://127.0.0.1:15446/target?connectTimeout="
                        + JdbcUtil.DEFAULT_LOGIN_TIMEOUT_SECONDS
                        + "&socketTimeout=600&reWriteBatchedInserts=true",
                JdbcUtil.buildJdbcUrl("POSTGRESQL", "127.0.0.1", 15446, "target"));
    }

    private String mysqlProperty(String url, String name) throws Exception {
        for (DriverPropertyInfo property : new com.mysql.cj.jdbc.Driver().getPropertyInfo(url, new Properties())) {
            if (name.equals(property.name)) return property.value;
        }
        throw new AssertionError("Driver property missing: " + name);
    }
}
