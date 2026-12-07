package com.sqlmanager.config;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/** Checks a fresh ownership lease before each JDBC operation; cleanup is always permitted.
 * This is NOT target-database fencing: an already in-flight target operation can still commit.
 */
public final class OwnershipCheckedJdbc {
    private OwnershipCheckedJdbc() { }

    public static Connection wrap(Connection connection, Runnable check) {
        return (Connection) proxy(connection, Connection.class, check);
    }

    private static Object proxy(Object delegate, Class<?> type, Runnable check) {
        return Proxy.newProxyInstance(OwnershipCheckedJdbc.class.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                if ("toString".equals(name)) { return "OwnershipCheckedJdbc[" + type.getSimpleName() + "]"; }
                if ("hashCode".equals(name)) { return System.identityHashCode(self); }
                if ("equals".equals(name)) { return self == args[0]; }
            }
            if (!"close".equals(name) && !"rollback".equals(name) && !"abort".equals(name)
                    && !"cancel".equals(name) && !"isClosed".equals(name)) { check.run(); }
            if ("unwrap".equals(name) && args != null && ((Class<?>) args[0]).isInstance(self)) { return self; }
            if ("isWrapperFor".equals(name) && args != null && ((Class<?>) args[0]).isInstance(self)) { return true; }
            try {
                Object result = method.invoke(delegate, args);
                // Native vendor APIs (notably PostgreSQL COPY) require their real interface.
                // Lease checks at batch entry and before commit still apply; this is not fencing.
                if ("unwrap".equals(name)) { return result; }
                if (result instanceof Connection) { return proxy(result, Connection.class, check); }
                if (result instanceof CallableStatement) { return proxy(result, CallableStatement.class, check); }
                if (result instanceof PreparedStatement) { return proxy(result, PreparedStatement.class, check); }
                if (result instanceof Statement) { return proxy(result, Statement.class, check); }
                if (result instanceof ResultSet) { return proxy(result, ResultSet.class, check); }
                if (result instanceof DatabaseMetaData) { return proxy(result, DatabaseMetaData.class, check); }
                return result;
            } catch (InvocationTargetException failure) { throw failure.getCause(); }
        });
    }
}
