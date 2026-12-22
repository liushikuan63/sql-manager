package com.sqlmanager.performance;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/** Counts actual executions (not preparations) while forwarding all JDBC calls to PGJDBC. */
final class PgStatementProbe {
    final List<Integer> keys = new ArrayList<>();
    final List<Integer> sourceKeys = new ArrayList<>();
    final List<Integer> batchSizes = new ArrayList<>();
    int queries;
    int closedStatements;
    long delayNs;
    String sqlState;
    private final int delayMs;
    private final boolean source;

    PgStatementProbe(int delayMs) {
        this(delayMs, false);
    }

    PgStatementProbe(int delayMs, boolean source) {
        this.delayMs = delayMs;
        this.source = source;
    }

    Connection wrap(Connection db) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    Object value = call(db, method, args);
                    return value instanceof Statement ? instrument((Statement) value) : value;
                });
    }

    private Statement instrument(Statement statement) {
        boolean prepared = statement instanceof PreparedStatement;
        Class<?> api = prepared ? PreparedStatement.class : Statement.class;
        Map<Integer, Integer> bindings = new TreeMap<>();
        return (Statement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{api},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (prepared && "setObject".equals(name)) {
                        bindings.put((int) args[0], (Integer) args[1]);
                    } else if ("clearParameters".equals(name)) {
                        bindings.clear();
                    } else if ("executeQuery".equals(name) || "execute".equals(name)) {
                        queries++;
                        if (prepared) {
                            keys.addAll(bindings.values());
                            batchSizes.add(bindings.size());
                            // Simulated extra round-trip per target lookup, not a real WAN claim.
                            if (delayMs > 0) {
                                long before = System.nanoTime();
                                TimeUnit.MILLISECONDS.sleep(delayMs);
                                delayNs += System.nanoTime() - before;
                            }
                        }
                    }
                    try {
                        Object value = call(statement, method, args);
                        if (source && value instanceof ResultSet && "executeQuery".equals(name)) {
                            ResultSet rows = (ResultSet) value;
                            if ("id".equals(rows.getMetaData().getColumnLabel(1))) return observe(rows);
                        }
                        if ("close".equals(name) && statement.isClosed()) closedStatements++;
                        return value;
                    } catch (SQLException e) {
                        sqlState = e.getSQLState();
                        throw e;
                    }
                });
    }

    // Observe the source cursor as consumed, independently of target parameter binding.
    private ResultSet observe(ResultSet rows) {
        return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    Object value = call(rows, method, args);
                    if ("next".equals(method.getName()) && Boolean.TRUE.equals(value)) {
                        sourceKeys.add(rows.getInt(1));
                    }
                    return value;
                });
    }

    private static Object call(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException ex) {
            throw ex.getCause();
        }
    }
}
