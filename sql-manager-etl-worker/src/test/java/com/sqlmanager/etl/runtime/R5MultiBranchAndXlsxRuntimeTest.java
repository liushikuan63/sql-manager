package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.ExcelXlsxCodec;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R5MultiBranchAndXlsxRuntimeTest {

    private static ArrayNode tagFieldsJson() {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "tags").put("type", "STRING").put("nullable", false).put("maxLength", 128);
        fields.addObject().put("name", "phone").put("type", "STRING").put("nullable", true).put("maxLength", 32);
        return fields;
    }

    @Test
    void outboundSinkInvokesCommitHandshakeAndInjectsSecretRef() throws Exception {
        List<String> authHeaders = new CopyOnWriteArrayList<>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v7/sink", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            RecordSchema schema = new RecordSchema(List.of(
                    new FieldDefinition("id", ValueType.INT64, false),
                    new FieldDefinition("name", ValueType.STRING, false)));
            ObjectNode cfg = WorkerJson.JSON.createObjectNode();
            cfg.put("url", "http://127.0.0.1:" + port + "/v7/sink");
            cfg.put("method", "POST");
            cfg.put("batchSize", 10);
            cfg.put("timeoutSeconds", 10);
            cfg.put("retryCount", 0);
            cfg.put("secretRef", "secret://sink-token@1");

            RecordSource src = new RecordSource() {
                @Override
                public void read(RowConsumer consumer) throws Exception {
                    consumer.accept(new TypedRecord(schema, List.of(1L, "alice")));
                }
                @Override
                public void close() { }
            };

            AtomicInteger beforeCalls = new AtomicInteger();
            AtomicInteger afterCalls = new AtomicInteger();
            AtomicInteger rollbackCalls = new AtomicInteger();
            ExecutionHooks hooks = new ExecutionHooks() {
                @Override public void checkMayWrite() { }
                @Override public CommitDecision beforeCommit() {
                    beforeCalls.incrementAndGet();
                    return CommitDecision.ACKNOWLEDGED;
                }
                @Override public void afterCommit() { afterCalls.incrementAndGet(); }
                @Override public void afterRollback() { rollbackCalls.incrementAndGet(); }
                @Override public void outcomeUnknown() { }
            };

            JdbcBudgets budgets = new JdbcBudgets(10, 100L, 10, 65536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
            ExecutionResult ok = new OutboundSinkExecutor().execute(
                    "sink_http", "HTTP_SINK", cfg, schema, src, budgets, hooks, System.nanoTime(), null,
                    Map.of("secret://sink-token@1", "super-secret-jwt"));
            assertEquals(ExecutionResult.Status.SUCCEEDED, ok.status());
            assertEquals(1, beforeCalls.get());
            assertEquals(1, afterCalls.get());
            assertEquals(0, rollbackCalls.get());
            assertEquals(List.of("Bearer super-secret-jwt"), authHeaders);
            assertEquals(1, bodies.size());

            // Negative control: REJECTED from beforeCommit prevents HTTP delivery and triggers afterRollback
            AtomicInteger abortRollbacks = new AtomicInteger();
            ExecutionHooks rejectHooks = new ExecutionHooks() {
                @Override public void checkMayWrite() { }
                @Override public CommitDecision beforeCommit() { return CommitDecision.REJECTED; }
                @Override public void afterCommit() { }
                @Override public void afterRollback() { abortRollbacks.incrementAndGet(); }
                @Override public void outcomeUnknown() { }
            };
            ExecutionResult aborted = new OutboundSinkExecutor().execute(
                    "sink_http", "HTTP_SINK", cfg, schema, src, budgets, rejectHooks, System.nanoTime(), null,
                    Map.of("secret://sink-token@1", "super-secret-jwt"));
            assertEquals(ExecutionResult.Status.FAILED, aborted.status());
            assertEquals(1, abortRollbacks.get());
            assertEquals(1, bodies.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void dagUnnestMaskRouteAndNodeMetricsExpandWithoutNpe() throws Exception {
        ObjectNode snapshot = WorkerJson.JSON.createObjectNode();
        snapshot.put("protocolVersion", 2);
        snapshot.put("capabilityVersion", FileDagProgram.ROUTE_OUTBOUND_CAPABILITY);

        ObjectNode def = snapshot.putObject("definition");
        def.put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE")
                .putObject("config").put("assetId", "00000000-0000-8000-8000-000000000001")
                .put("format", "CSV").set("fields", tagFieldsJson());
        ObjectNode unnestCfg = WorkerJson.JSON.createObjectNode()
                .put("sourceField", "tags").put("targetField", "tag").put("delimiter", ",");
        nodes.addObject().put("id", "expand").put("kind", "UNNEST").set("config", unnestCfg);
        ObjectNode maskCfg = WorkerJson.JSON.createObjectNode();
        maskCfg.putArray("rules").addObject()
                .put("field", "phone").put("strategy", "CUSTOM").put("prefixKeep", 2).put("suffixKeep", 2).put("maskChar", "*");
        nodes.addObject().put("id", "mask").put("kind", "MASK").set("config", maskCfg);
        nodes.addObject().put("id", "sink_a").put("kind", "HTTP_SINK")
                .putObject("config").put("url", "http://127.0.0.1:18080/a").put("timeoutSeconds", 10);

        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "src").put("sourcePort", "out").put("target", "expand").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "expand").put("sourcePort", "out").put("target", "mask").put("targetPort", "in");
        edges.addObject().put("id", "e3").put("source", "mask").put("sourcePort", "out").put("target", "sink_a").put("targetPort", "in");

        ArrayNode afterUnnest = WorkerJson.JSON.createArrayNode();
        afterUnnest.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        afterUnnest.addObject().put("name", "tags").put("type", "STRING").put("nullable", false).put("maxLength", 128);
        afterUnnest.addObject().put("name", "phone").put("type", "STRING").put("nullable", true).put("maxLength", 32);
        afterUnnest.addObject().put("name", "tag").put("type", "STRING").put("nullable", true).put("maxLength", 1024);

        ObjectNode plan = snapshot.putObject("plan");
        plan.putArray("sources").addObject().put("nodeId", "src")
                .put("assetId", "00000000-0000-8000-8000-000000000001")
                .put("sizeBytes", 64).put("sha256", "a".repeat(64)).put("storageIdentity", "b".repeat(64))
                .put("format", "CSV").set("fields", tagFieldsJson());
        ArrayNode steps = plan.putArray("steps");
        ObjectNode s1 = steps.addObject().put("nodeId", "expand").put("kind", "UNNEST");
        s1.set("config", unnestCfg.deepCopy());
        s1.set("inputFields", tagFieldsJson());
        s1.set("outputFields", afterUnnest.deepCopy());
        ObjectNode s2 = steps.addObject().put("nodeId", "mask").put("kind", "MASK");
        s2.set("config", maskCfg.deepCopy());
        s2.set("inputFields", afterUnnest.deepCopy());
        s2.set("outputFields", afterUnnest.deepCopy());

        ObjectNode sink = plan.putArray("sinks").addObject();
        sink.put("nodeId", "sink_a").put("kind", "HTTP_SINK").put("targetKey", "1".repeat(64));
        sink.putObject("config").put("url", "http://127.0.0.1:18080/a").put("timeoutSeconds", 10);
        sink.set("outputFields", afterUnnest.deepCopy());
        ArrayNode mappings = sink.putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "id");
        mappings.addObject().put("source", "tags").put("target", "tags");
        mappings.addObject().put("source", "phone").put("target", "phone");
        mappings.addObject().put("source", "tag").put("target", "tag");
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add("1".repeat(64));

        FileDagSnapshotPlan parsed = FileDagSnapshotPlan.parse(snapshot);
        FileDagProgram projected = parsed.sink("sink_a").program;
        RecordSchema srcSchema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(tagFieldsJson()));
        RecordSource in = new RecordSource() {
            @Override
            public void read(RowConsumer consumer) throws Exception {
                consumer.accept(new TypedRecord(srcSchema, List.of(7L, "red,green,blue", "13800138000")));
            }
            @Override
            public void close() { }
        };
        ExecutionHooks noop = new ExecutionHooks() {
            @Override public void checkMayWrite() { }
            @Override public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
            @Override public void afterCommit() { }
            @Override public void afterRollback() { }
            @Override public void outcomeUnknown() { }
        };
        NodeMetrics metrics = NodeMetrics.fromSnapshot(snapshot);
        List<TypedRecord> out = new ArrayList<>();
        try (FileDagRecordSource dag = new FileDagRecordSource(
                projected, Map.of("src", in),
                new JdbcBudgets(10, 100L, 10, 65536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200),
                noop, System.nanoTime(), metrics)) {
            dag.read(out::add);
        }
        assertEquals(3, out.size());
        assertEquals("red", out.get(0).get(3));
        assertEquals("green", out.get(1).get(3));
        assertEquals("blue", out.get(2).get(3));
        assertEquals("13*******00", out.get(0).get(2));
        List<NodeMetrics.Snapshot> snaps = metrics.snapshots();
        assertEquals(4, snaps.size());
        NodeMetrics.Snapshot unnestSnap = snaps.stream()
                .filter(s -> "expand".equals(s.nodeId())).findFirst().orElseThrow();
        assertEquals(1L, unnestSnap.input());
        assertEquals(3L, unnestSnap.output());
    }

    @Test
    void multiSinkRealSourceCacheReplaysOnceAndRespectsMaxSinkRows() throws Exception {
        List<String> sinkABodies = new CopyOnWriteArrayList<>();
        List<String> sinkBBodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sink/a", exchange -> {
            sinkABodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.createContext("/sink/b", exchange -> {
            sinkBBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.start();
        String jdbcUrl = "jdbc:h2:mem:r5_cache_" + java.util.UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        String serverId = "1234567890123456789";
        try (java.sql.Connection seed = java.sql.DriverManager.getConnection(jdbcUrl, "sa", "");
             java.sql.Statement st = seed.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"orders\" (\"id\" BIGINT PRIMARY KEY, \"tags\" VARCHAR(64), \"phone\" VARCHAR(64))");
            st.execute("INSERT INTO \"PUBLIC\".\"orders\" (\"id\", \"tags\", \"phone\") VALUES (1, 'vip', '13800138000'), (2, 'std', '13900139000')");
            int port = server.getAddress().getPort();
            java.sql.DatabaseMetaData md = seed.getMetaData();
            String pgServer = WorkerJson.hash("POSTGRESQL\u0000" + serverId);
            String catalog = seed.getCatalog();
            String tableIdentity = WorkerJson.hash("jdbc-target-v1\u0000" + pgServer + "\u0000" + catalog + "\u0000PUBLIC\u0000orders");
            String cfgHash = "c".repeat(64);

            ObjectNode snapshot = WorkerJson.JSON.createObjectNode();
            snapshot.put("protocolVersion", 2);
            snapshot.put("capabilityVersion", FileDagProgram.ROUTE_OUTBOUND_CAPABILITY);

            ObjectNode def = snapshot.putObject("definition");
            def.put("protocolVersion", 2);
            ArrayNode nodes = def.putArray("nodes");
            nodes.addObject().put("id", "src_db").put("kind", "JDBC_SOURCE")
                    .putObject("config").put("dataSourceId", 10).put("schema", "PUBLIC").put("table", "orders");
            ObjectNode routeCfg = WorkerJson.JSON.createObjectNode().put("matchMode", "FIRST_MATCH").put("defaultPort", "default");
            routeCfg.putArray("cases").addObject().put("port", "case_0").put("label", "VIP")
                    .putObject("predicate").put("op", "EQ").put("field", "tags").put("value", "vip");
            nodes.addObject().put("id", "router").put("kind", "ROUTE").set("config", routeCfg);
            nodes.addObject().put("id", "sink_a").put("kind", "HTTP_SINK")
                    .putObject("config").put("url", "http://127.0.0.1:" + port + "/sink/a").put("timeoutSeconds", 10);
            nodes.addObject().put("id", "sink_b").put("kind", "HTTP_SINK")
                    .putObject("config").put("url", "http://127.0.0.1:" + port + "/sink/b").put("timeoutSeconds", 10);

            ArrayNode edges = def.putArray("edges");
            edges.addObject().put("id", "e0").put("source", "src_db").put("sourcePort", "out").put("target", "router").put("targetPort", "in");
            edges.addObject().put("id", "e1").put("source", "router").put("sourcePort", "case_0").put("target", "sink_a").put("targetPort", "in");
            edges.addObject().put("id", "e2").put("source", "router").put("sourcePort", "default").put("target", "sink_b").put("targetPort", "in");

            ObjectNode plan = snapshot.putObject("plan");
            ObjectNode frozenDb = plan.putArray("sources").addObject();
            frozenDb.put("nodeId", "src_db").put("kind", "JDBC_SOURCE").put("connectionId", 10)
                    .put("configurationHash", cfgHash).put("dialect", "POSTGRESQL")
                    .put("catalog", catalog).put("schema", "PUBLIC").put("table", "orders")
                    .put("serverIdentity", pgServer).put("tableIdentity", tableIdentity)
                    .put("driverName", md.getDriverName()).put("driverVersion", md.getDriverVersion())
                    .put("serverMajorVersion", 16);
            ArrayNode cols = frozenDb.putArray("columns");
            try (java.sql.ResultSet rs = md.getColumns(catalog, "PUBLIC", "orders", null)) {
                while (rs.next()) {
                    String cname = rs.getString("COLUMN_NAME");
                    cols.addObject().put("name", cname)
                            .put("sqlType", rs.getInt("DATA_TYPE"))
                            .put("typeName", rs.getString("TYPE_NAME"))
                            .put("precision", rs.getInt("COLUMN_SIZE"))
                            .put("scale", rs.getInt("DECIMAL_DIGITS"))
                            .put("nullable", rs.getInt("NULLABLE") == java.sql.DatabaseMetaData.columnNullable)
                            .put("autoIncrement", false).put("generated", false)
                            .put("defaultPresent", false).put("unsigned", false)
                            .put("type", "id".equals(cname) ? "INT64" : "STRING");
                }
            }
            frozenDb.putArray("primaryKeys").add("id");
            frozenDb.put("whereCondition", "");

            ArrayNode dbFields = JdbcChainSnapshotPlan.fields(SnapshotPlan.table(frozenDb, true));
            ObjectNode routeStep = plan.putArray("steps").addObject().put("nodeId", "router").put("kind", "ROUTE");
            routeStep.set("config", routeCfg.deepCopy());
            routeStep.set("inputFields", dbFields.deepCopy());
            routeStep.set("outputFields", dbFields.deepCopy());

            ArrayNode sinks = plan.putArray("sinks");
            for (String[] pair : List.of(new String[]{"sink_a", "/sink/a", "1"}, new String[]{"sink_b", "/sink/b", "2"})) {
                ObjectNode sn = sinks.addObject().put("nodeId", pair[0]).put("kind", "HTTP_SINK")
                        .put("targetKey", pair[2].repeat(64));
                sn.putObject("config").put("url", "http://127.0.0.1:" + port + pair[1]).put("timeoutSeconds", 10);
                sn.set("outputFields", dbFields.deepCopy());
                ArrayNode m = sn.putArray("mappings");
                m.addObject().put("source", "id").put("target", "id");
                m.addObject().put("source", "tags").put("target", "tags");
                m.addObject().put("source", "phone").put("target", "phone");
            }
            snapshot.putArray("connections").addObject().put("id", 10)
                    .put("configurationHash", cfgHash).put("credentialRef", "datasource:10");
            snapshot.putArray("targetKeys").add("1".repeat(64)).add("2".repeat(64));

            FileDagSnapshotPlan parsed = FileDagSnapshotPlan.parse(snapshot);
            Map<String, List<TypedRecord>> cache = new ConcurrentHashMap<>();
            AtomicInteger jdbcOpens = new AtomicInteger();
            MultiSinkExecutor.Connections h2Conns = id -> {
                assertEquals(10L, id);
                jdbcOpens.incrementAndGet();
                return pgShim(java.sql.DriverManager.getConnection(jdbcUrl, "sa", ""), serverId);
            };
            ExecutionHooks noop = new ExecutionHooks() {
                @Override public void checkMayWrite() { }
                @Override public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
                @Override public void afterCommit() { }
                @Override public void afterRollback() { }
                @Override public void outcomeUnknown() { }
            };
            MultiSinkExecutor.SinkSelection selection = new MultiSinkExecutor.SinkSelection() {
                @Override public void selectSink(String sinkNodeId) { }
                @Override public void clearSink() { }
            };
            long started = System.nanoTime();
            NodeMetrics metrics = NodeMetrics.fromSnapshot(snapshot);
            long maxCachedRows = parsed.maxSinkRows();
            java.util.concurrent.atomic.AtomicReference<Throwable> readErr = new java.util.concurrent.atomic.AtomicReference<>();
            MultiSinkExecutor.Outcome res = new MultiSinkExecutor().execute(
                    parsed,
                    sink -> {
                        RecordSource inner = sink.source(Map.of(), Map.of(), h2Conns, Map.of(), cache, maxCachedRows, noop, started, metrics);
                        return new RecordSource() {
                            @Override public void read(RowConsumer consumer) throws Exception {
                                try { inner.read(consumer); }
                                catch (Throwable t) { readErr.compareAndSet(null, t); throw t; }
                            }
                            @Override public void close() throws Exception { inner.close(); }
                        };
                    },
                    h2Conns, noop, selection, started, metrics,
                    Map.of(), null, Map.of());

            assertEquals(ExecutionResult.Status.SUCCEEDED, res.primary.status(),
                    "primary=" + res.primary + " err=" + readErr.get() + " sinks=" + res.sinks);
            assertEquals(1, jdbcOpens.get(), "JDBC_SOURCE must be queried once and replayed via sourceCache");
            assertTrue(cache.containsKey("src_db"));
            assertEquals(2, cache.get("src_db").size());
            assertEquals(1, sinkABodies.size());
            assertEquals(1, sinkBBodies.size());
            assertTrue(sinkABodies.get(0).contains("\"vip\""));
            assertTrue(sinkBBodies.get(0).contains("\"std\""));
            assertEquals(2, res.sinks.size());
        } finally {
            server.stop(0);
        }
    }

    private static java.sql.Connection pgShim(java.sql.Connection raw, String serverId) {
        int[] timeout = {0};
        boolean[] readOnly = {false};
        int[] isolation = {java.sql.Connection.TRANSACTION_READ_COMMITTED};
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                R5MultiBranchAndXlsxRuntimeTest.class.getClassLoader(),
                new Class<?>[]{java.sql.Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getMetaData": {
                            java.sql.DatabaseMetaData md = raw.getMetaData();
                            return java.lang.reflect.Proxy.newProxyInstance(
                                    R5MultiBranchAndXlsxRuntimeTest.class.getClassLoader(),
                                    new Class<?>[]{java.sql.DatabaseMetaData.class},
                                    (p, m, a) -> switch (m.getName()) {
                                        case "getDatabaseProductName" -> "PostgreSQL";
                                        case "getDatabaseMajorVersion" -> 16;
                                        case "supportsTransactions" -> true;
                                        case "supportsResultSetHoldability" -> true;
                                        case "supportsResultSetConcurrency" -> true;
                                        case "supportsResultSetType" -> true;
                                        default -> invokeUnwrapped(md, m, a);
                                    });
                        }
                        case "createStatement": {
                            java.sql.Statement delegate = (java.sql.Statement) invokeUnwrapped(raw, method, args);
                            return java.lang.reflect.Proxy.newProxyInstance(
                                    R5MultiBranchAndXlsxRuntimeTest.class.getClassLoader(),
                                    new Class<?>[]{java.sql.Statement.class},
                                    (p, m, a) -> {
                                        if ("executeQuery".equals(m.getName()) && a != null && a.length == 1
                                                && String.valueOf(a[0]).contains("pg_control_system")) {
                                            boolean[] done = {false};
                                            return java.lang.reflect.Proxy.newProxyInstance(
                                                    R5MultiBranchAndXlsxRuntimeTest.class.getClassLoader(),
                                                    new Class<?>[]{java.sql.ResultSet.class},
                                                    (rp, rm, ra) -> switch (rm.getName()) {
                                                        case "next" -> { boolean r = !done[0]; done[0] = true; yield r; }
                                                        case "getString" -> serverId;
                                                        case "getInt" -> 0;
                                                        case "wasNull" -> false;
                                                        default -> null;
                                                    });
                                        }
                                        return invokeUnwrapped(delegate, m, a);
                                    });
                        }
                        case "unwrap": {
                            Class<?> iface = (Class<?>) args[0];
                            if ("org.postgresql.PGConnection".equals(iface.getName())) {
                                Object extended = Enum.valueOf((Class) Class.forName("org.postgresql.jdbc.PreferQueryMode"), "EXTENDED");
                                return java.lang.reflect.Proxy.newProxyInstance(
                                        iface.getClassLoader(), new Class<?>[]{iface},
                                        (p, m, a) -> "getPreferQueryMode".equals(m.getName()) ? extended : null);
                            }
                            return invokeUnwrapped(raw, method, args);
                        }
                        case "setNetworkTimeout": timeout[0] = (Integer) args[1]; return null;
                        case "getNetworkTimeout": return timeout[0];
                        case "setReadOnly": readOnly[0] = (Boolean) args[0]; return null;
                        case "isReadOnly": return readOnly[0];
                        case "setTransactionIsolation": isolation[0] = (Integer) args[0]; return null;
                        case "getTransactionIsolation": return isolation[0];
                        default: return invokeUnwrapped(raw, method, args);
                    }
                });
    }

    private static Object invokeUnwrapped(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            throw ex.getTargetException();
        }
    }

    @Test
    void outboundSinkEntersBeforeCommitBeforeAnyBatchLeavesProcess() throws Exception {
        RecordSchema schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(tagFieldsJson()));
        ObjectNode cfg = WorkerJson.JSON.createObjectNode().put("url", "https://example.invalid/hook")
                .put("batchSize", 1).put("timeoutSeconds", 10);
        AtomicInteger sends = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();
        OutboundTransport transport = (kind, c, msgs) -> sends.incrementAndGet();
        ExecutionHooks rejectCommit = new ExecutionHooks() {
            @Override public void checkMayWrite() { }
            @Override public CommitDecision beforeCommit() { return CommitDecision.REJECTED; }
            @Override public void afterCommit() { }
            @Override public void afterRollback() { rollbacks.incrementAndGet(); }
            @Override public void outcomeUnknown() { }
        };
        RecordSource twoRows = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                consumer.accept(new TypedRecord(schema, List.of(1L, "vip", "138")));
                consumer.accept(new TypedRecord(schema, List.of(2L, "std", "139")));
            }
            @Override public void close() { }
        };
        ExecutionResult res = new OutboundSinkExecutor(transport).execute(
                "sink_http", "HTTP_SINK", cfg, schema, twoRows,
                new JdbcBudgets(1, 100L, 10, 65536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200),
                rejectCommit, System.nanoTime(), null);
        assertEquals(ExecutionResult.Status.FAILED, res.status());
        assertEquals(ExecutionResult.TargetState.NOT_STARTED, res.targetState());
        assertEquals(0, sends.get(), "No outbound batch may be sent before hooks.beforeCommit() acknowledges");
        assertEquals(1, rollbacks.get());
    }

    @Test
    void xlsxSparseCellsBooleansAndErrorsPreserveColumnAlignment() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new java.util.zip.ZipEntry("xl/worksheets/sheet1.xml"));
            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>"
                    + "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>a</t></is></c>"
                    + "<c r=\"B1\" t=\"inlineStr\"><is><t>b</t></is></c>"
                    + "<c r=\"C1\" t=\"inlineStr\"><is><t>c</t></is></c>"
                    + "<c r=\"D1\" t=\"inlineStr\"><is><t>d</t></is></c></row>"
                    + "<row r=\"2\"><c r=\"A2\"><v>10</v></c>"
                    + "<c r=\"C2\" t=\"b\"><v>1</v></c>"
                    + "<c r=\"D2\" t=\"e\"><v>#DIV/0!</v></c></row>"
                    + "</sheetData></worksheet>";
            zos.write(xml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        List<Map<String, String>> rows = ExcelXlsxCodec.readRowsAsMaps(new ByteArrayInputStream(bos.toByteArray()));
        assertEquals(1, rows.size());
        assertEquals("10", rows.get(0).get("a"));
        assertNull(rows.get(0).get("b"));
        assertEquals("true", rows.get(0).get("c"));
        assertNull(rows.get(0).get("d"));
    }

    @Test
    void unnestExpansionAbove1024RowsDoesNotHitQueueCeiling() throws Exception {
        StringBuilder csvTags = new StringBuilder();
        for (int i = 0; i < 1200; i++) {
            if (i > 0) csvTags.append(',');
            csvTags.append('a');
        }
        ArrayNode wideFields = WorkerJson.JSON.createArrayNode();
        wideFields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        wideFields.addObject().put("name", "tags").put("type", "STRING").put("nullable", true).put("maxLength", 16384);
        wideFields.addObject().put("name", "phone").put("type", "STRING").put("nullable", true).put("maxLength", 64);

        ObjectNode def = WorkerJson.JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE")
                .putObject("config").put("assetId", "12345678-1234-8123-8123-1234567890ab").put("format", "CSV")
                .set("fields", wideFields.deepCopy());
        nodes.addObject().put("id", "expand").put("kind", "UNNEST")
                .putObject("config").put("sourceField", "tags").put("targetField", "tag")
                .put("delimiter", ",").put("maxExpandPerRow", 2000);
        nodes.addObject().put("id", "sink").put("kind", "HTTP_SINK")
                .putObject("config").put("url", "https://example.invalid/hook").put("timeoutSeconds", 10);
        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "src").put("sourcePort", "out").put("target", "expand").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "expand").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");

        ArrayNode afterUnnest = wideFields.deepCopy();
        afterUnnest.addObject().put("name", "tag").put("type", "STRING").put("nullable", true).put("maxLength", 1024);
        ArrayNode steps = WorkerJson.JSON.createArrayNode();
        ObjectNode st = steps.addObject().put("nodeId", "expand").put("kind", "UNNEST");
        st.putObject("config").put("sourceField", "tags").put("targetField", "tag").put("delimiter", ",").put("maxExpandPerRow", 2000);
        st.set("inputFields", wideFields.deepCopy());
        st.set("outputFields", afterUnnest);

        ObjectNode snap = WorkerJson.JSON.createObjectNode()
                .put("protocolVersion", 2)
                .put("capabilityVersion", FileDagProgram.ROUTE_OUTBOUND_CAPABILITY);
        snap.set("definition", def);
        ObjectNode plan = snap.putObject("plan");
        plan.putArray("sources").addObject()
                .put("nodeId", "src").put("kind", "FILE_SOURCE")
                .put("assetId", "12345678-1234-8123-8123-1234567890ab")
                .put("format", "CSV").put("sizeBytes", 16)
                .put("sha256", "a".repeat(64)).put("storageIdentity", "b".repeat(64))
                .set("fields", wideFields.deepCopy());
        plan.set("steps", steps);
        ObjectNode sn = plan.putArray("sinks").addObject().put("nodeId", "sink").put("kind", "HTTP_SINK")
                .put("targetKey", "9".repeat(64));
        sn.putObject("config").put("url", "https://example.invalid/hook").put("timeoutSeconds", 10);
        sn.set("outputFields", afterUnnest.deepCopy());
        ArrayNode maps = sn.putArray("mappings");
        for (com.fasterxml.jackson.databind.JsonNode f : afterUnnest) {
            String name = f.get("name").asText();
            maps.addObject().put("source", name).put("target", name);
        }
        snap.putArray("connections");
        snap.putArray("targetKeys").add("9".repeat(64));
        FileDagProgram program = FileDagProgram.parse(snap).project("sink");
        RecordSchema srcSchema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(wideFields));
        RecordSource src = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                consumer.accept(new TypedRecord(srcSchema, List.of(1L, csvTags.toString(), "138")));
            }
            @Override public void close() { }
        };
        ExecutionHooks noop = new ExecutionHooks() {
            @Override public void checkMayWrite() { }
            @Override public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
            @Override public void afterCommit() { }
            @Override public void afterRollback() { }
            @Override public void outcomeUnknown() { }
        };
        List<TypedRecord> out = new ArrayList<>();
        try (FileDagRecordSource dag = new FileDagRecordSource(program, Map.of("src", src),
                new JdbcBudgets(100, 5000L, 10, 65536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200),
                noop, System.nanoTime(), null)) {
            dag.read(out::add);
        }
        assertEquals(1200, out.size());
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    @Test
    void xlsxRoundTripPreservesNullAndRejectsCorruptBytes() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ExcelXlsxCodec.writeRows(bos,
                List.of("id", "name", "note"),
                List.of(
                        Arrays.asList(1L, "汉字,\"quote\"", null),
                        Arrays.asList(2L, "plain", "")));
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("id", ValueType.INT64, false),
                new FieldDefinition("name", ValueType.STRING, false),
                new FieldDefinition("note", ValueType.STRING, true)));
        List<TypedRecord> rows = new ArrayList<>();
        FileRecordSource.readXlsx(new ByteArrayInputStream(bos.toByteArray()), schema,
                new RecordFileLimits(1024 * 1024, 100, 4096, 65536), rows::add);
        assertEquals(2, rows.size());
        assertEquals(1L, rows.get(0).get(0));
        assertEquals("汉字,\"quote\"", rows.get(0).get(1));
        assertNull(rows.get(0).get(2));
        assertEquals("", rows.get(1).get(2));

        // Negative control: corrupt non-ZIP payload must fail
        assertThrows(Exception.class, () -> FileRecordSource.readXlsx(
                new ByteArrayInputStream("not-a-valid-xlsx-zip".getBytes(StandardCharsets.UTF_8)),
                schema, new RecordFileLimits(1024 * 1024, 100, 4096, 65536), r -> { }));
    }
}
