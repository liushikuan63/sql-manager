package com.sqlmanager.common.security;

import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.entity.DataSource;
import org.springframework.stereotype.Component;

import java.sql.Connection;

/** Centralizes the transition from stored encrypted credentials to JDBC connections. */
@Component
public class JdbcConnectionFactory {

    private final DataSourcePasswordCipher passwordCipher;

    public JdbcConnectionFactory(DataSourcePasswordCipher passwordCipher) {
        this.passwordCipher = passwordCipher;
    }

    /** Opens a connection using a password read from persistent storage. */
    public Connection getConnection(DataSource dataSource) throws Exception {
        return JdbcUtil.getConnection(dataSource, passwordCipher.decrypt(dataSource.getPassword()));
    }

    /** Opens a transient connection using a password supplied by the current request. */
    public Connection getConnectionWithPlainPassword(DataSource dataSource, String password) throws Exception {
        return JdbcUtil.getConnection(dataSource, password);
    }
}
