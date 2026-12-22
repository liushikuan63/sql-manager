package com.sqlmanager.engine.migration;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.engine.metadata.MySQLMetadataExtractor;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.StreamUtils;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅显式 -Dtest=MySqlDateTimeCheckpointIT 运行。使用专用 df28- 容器和动态回环映射，
 * DF28_MYSQL_{CONTAINER,PORT,USER,PASSWORD} 必填。不接受 URL/库名，不复用或清理已有对象。
 */
class MySqlDateTimeCheckpointIT {
    private static final List<String> KEYS = Arrays.asList(
            "2026-12-19T15:30:45.123455", "2026-12-19T15:30:45.123456",
            "2026-12-19T15:30:45.123457", "2026-12-19T15:30:45.123458");

    @Test
    void resumesAfterFirstJvmExitsWithoutRepeatingOrSkippingKeys(@TempDir Path logs) throws Exception {
        String database = "df28_cursor_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection owner = connect(); Statement sql = owner.createStatement()) {
            // 连接级锁随父连接自动释放。子进程只能使用本轮刚创建且仍由父连接持有的库。
            String ownerId = scalar(owner, "SELECT CONNECTION_ID()");
            assertEquals("0", scalar(owner, "SELECT COUNT(*) FROM information_schema.schemata"
                    + " WHERE schema_name='" + database + "'"));
            sql.execute("CREATE DATABASE `" + database + "`");
            assertEquals("1", scalar(owner, "SELECT GET_LOCK('" + database + "', 0)"));
            owner.setCatalog(database);
            assertEquals(database, scalar(owner, "SELECT DATABASE()"));
            initialize(owner);
            assertEquals(KEYS, keys(owner, "source_events"));
            assertEquals(Collections.emptyList(), keys(owner, "target_events"));
            System.out.println("F06 database=" + database + " MySQL=" + owner.getMetaData().getDatabaseProductVersion()
                    + " driver=" + owner.getMetaData().getDriverVersion());

            runJvm(logs, "first", database, ownerId);
            verifyDurableState(owner, 2);
            runJvm(logs, "resume", database, ownerId);
            verifyDurableState(owner, KEYS.size());
        }
    }

    private static void initialize(Connection owner) throws Exception {
        // 只取项目管理库脚本中的任务表，不运行与断点无关的初始化脚本。
        String schema;
        try (InputStream stream = new ClassPathResource("sql/schema-mysql.sql").getInputStream()) {
            schema = StreamUtils.copyToString(stream, StandardCharsets.UTF_8);
        }
        int start = schema.indexOf("CREATE TABLE IF NOT EXISTS `t_migration_task` (");
        assertTrue(start >= 0);
        try (Statement sql = owner.createStatement()) {
            sql.execute(schema.substring(start, schema.indexOf(';', start)));
            sql.execute("CREATE TABLE source_events (event_time DATETIME(6) NOT NULL PRIMARY KEY) ENGINE=InnoDB");
            sql.execute("CREATE TABLE target_events LIKE source_events");
            sql.executeUpdate("INSERT INTO t_migration_task"
                    + " (id,project_id,src_schema,src_table,dest_schema,dest_table,migrate_mode,status)"
                    + " VALUES (1,1,DATABASE(),'source_events',DATABASE(),'target_events',2,2)");
        }
        try (PreparedStatement insert = owner.prepareStatement("INSERT INTO source_events VALUES (?)")) {
            for (String key : KEYS) {
                insert.setString(1, key.replace('T', ' '));
                assertEquals(1, insert.executeUpdate());
            }
        }
    }

    private static void verifyDurableState(Connection owner, int count) throws Exception {
        List<String> target = keys(owner, "target_events");
        assertEquals(KEYS.subList(0, count), target);
        assertEquals(KEYS.get(count - 1), scalar(owner, "SELECT last_pk_value FROM t_migration_task WHERE id=1"
                + " AND migrated_rows=" + count + " AND checkpoint_time IS NOT NULL AND failure_code IS NULL"));
        System.out.println("F06 target=" + target);
    }

    private static List<String> keys(Connection connection, String table) throws Exception {
        List<String> keys = new ArrayList<>();
        try (Statement sql = connection.createStatement(); ResultSet rows = sql.executeQuery(
                "SELECT DATE_FORMAT(event_time,'%Y-%m-%dT%H:%i:%s.%f') FROM " + table + " ORDER BY event_time")) {
            while (rows.next()) keys.add(rows.getString(1));
        }
        return keys;
    }

    private static String scalar(Connection connection, String query) throws Exception {
        try (Statement sql = connection.createStatement(); ResultSet rows = sql.executeQuery(query)) {
            assertTrue(rows.next(), query);
            String value = rows.getString(1);
            assertFalse(rows.next(), query);
            return value;
        }
    }

    private static void runJvm(Path logs, String phase, String database, String ownerId) throws Exception {
        File java = new File(System.getProperty("java.home"), File.separatorChar == '\\' ? "bin/java.exe" : "bin/java");
        Path log = logs.resolve(phase + ".log");
        Process process = new ProcessBuilder(java.getAbsolutePath(), "-Xmx256m", "-Dfile.encoding=UTF-8",
                "-Duser.timezone=" + ("first".equals(phase) ? "Asia/Shanghai" : "America/New_York"),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                MySqlDateTimeCheckpointIT.class.getName(), phase, database, ownerId)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), phase + " 子进程超时");
            String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            assertTrue(output.contains("F06 " + phase + " committed"), output);
            for (String line : output.split("\\R")) {
                if (line.startsWith("F06 ")) System.out.println(line);
            }
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static void main(String[] args) throws Exception {
        assertEquals(3, args.length);
        assertTrue("first".equals(args[0]) || "resume".equals(args[0]));
        String database = args[1];
        assertTrue(database.matches("df28_cursor_[0-9a-f]{32}"));
        assertTrue(args[2].matches("[1-9][0-9]*"));
        try (Connection connection = connect(); Connection management = connect()) {
            for (Connection c : Arrays.asList(connection, management)) {
                assertEquals(args[2], scalar(c, "SELECT IS_USED_LOCK('" + database + "')"));
                c.setCatalog(database);
                assertEquals(database, scalar(c, "SELECT DATABASE()"));
            }
            try (SqlSession session = openSession(management)) {
                CheckpointManager checkpoints = new CheckpointManager();
                ReflectionTestUtils.setField(checkpoints, "taskMapper", session.getMapper(MigrationTaskMapper.class));
                migrate(connection, checkpoints, "resume".equals(args[0]));
            }
            System.out.println("F06 " + args[0] + " committed");
        }
    }

    private static SqlSession openSession(Connection management) throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(new SingleConnectionDataSource(management, true));
        factory.setConfiguration(configuration);
        SqlSessionFactory sessions = factory.getObject();
        sessions.getConfiguration().addMapper(MigrationTaskMapper.class);
        return sessions.openSession(true);
    }

    private static void migrate(Connection connection, CheckpointManager checkpoints, boolean resume) throws Exception {
        String database = connection.getCatalog();
        List<ColumnMeta> columns = new MySQLMetadataExtractor().extractColumns(connection, database, "source_events");
        assertEquals(1, columns.size());
        ColumnMeta key = columns.get(0);
        assertTrue(key.isPrimaryKey());
        assertEquals(Types.TIMESTAMP, key.getJdbcType());
        assertEquals("DATETIME(6)", key.getOriginalTypeName());
        MigrationContext context = MigrationContext.builder()
                .srcDbType("MYSQL").srcSchema(database).srcTable("source_events")
                .destDbType("MYSQL").destSchema(database).destTable("target_events")
                .primaryKeyColumns(Collections.singletonList(key.getColumnName()))
                .sourceTableMeta(TableMeta.builder().columns(columns).build())
                .columnMappings(Collections.singletonList(MigrationContext.ColumnMapping.builder()
                        .srcColumnName(key.getColumnName()).srcTypeName(key.getOriginalTypeName()).srcJdbcType(key.getJdbcType())
                        .destColumnName(key.getColumnName()).destTypeName(key.getOriginalTypeName()).destJdbcType(key.getJdbcType())
                        .build())).readBatchSize(2).batchSize(2).ignoreDup(false).build();

        CheckpointManager.CheckpointInfo saved = checkpoints.loadCheckpoint(1L);
        if (resume) {
            assertNotNull(saved);
            assertEquals(2, saved.getMigratedRows());
            assertEquals(KEYS.get(1), saved.getLastPkValue());
        } else {
            assertNull(saved);
        }
        BatchReader reader = new BatchReader();
        List<Object> bindings = new ArrayList<>();
        BatchReader.BatchResult batch = reader.readBatch(recordBindings(connection, bindings), context,
                resume ? saved.getLastPkValue() : null);
        assertEquals(resume ? Collections.singletonList(LocalDateTime.parse(KEYS.get(1))) : Collections.emptyList(), bindings);
        System.out.println("F06 bindings=" + bindings);
        int count = resume ? 4 : 2;
        assertEquals(2, batch.getRows().size());
        assertEquals(LocalDateTime.parse(KEYS.get(count - 2)), batch.getRows().get(0)[0]);
        assertEquals(LocalDateTime.parse(KEYS.get(count - 1)), batch.getLastPkValue());
        connection.setAutoCommit(false);
        new BatchWriter().writeBatch(connection, context, batch.getRows());
        checkpoints.markCommitPending(1L, count, "cursor");
        connection.commit();
        checkpoints.completeCommittedBatch(1L, batch.getLastPkValue(), count);
        if (resume) {
            assertTrue(reader.readBatch(connection, context, batch.getLastPkValue()).getRows().isEmpty());
        }
    }

    // 仅旁录驱动实际收到的 setObject；所有调用都转发给 Connector/J，包括 executeQuery。
    private static Connection recordBindings(Connection real, List<Object> bindings) {
        return (Connection) Proxy.newProxyInstance(MySqlDateTimeCheckpointIT.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (!"prepareStatement".equals(method.getName())) return result;
                    return Proxy.newProxyInstance(MySqlDateTimeCheckpointIT.class.getClassLoader(),
                            new Class<?>[]{PreparedStatement.class}, (ps, call, params) -> {
                                Object value = invoke(result, call, params);
                                if ("setObject".equals(call.getName())) {
                                    assertEquals(1, params[0]);
                                    bindings.add(params[1]);
                                }
                                return value;
                            });
                });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static Connection connect() throws Exception {
        String name = required("DF28_MYSQL_CONTAINER");
        String port = required("DF28_MYSQL_PORT");
        String user = required("DF28_MYSQL_USER");
        String password = required("DF28_MYSQL_PASSWORD");
        validateTarget(name, port);
        Process inspect = new ProcessBuilder("docker", "container", "inspect", "--format",
                "{{.Name}} {{.State.Running}} {{.Config.Hostname}} {{json .NetworkSettings.Ports}}", name).start();
        String host;
        try {
            assertTrue(inspect.waitFor(15, TimeUnit.SECONDS), "容器核验超时");
            assertEquals(0, inspect.exitValue(), "无法核验隔离容器");
            String info = StreamUtils.copyToString(inspect.getInputStream(), StandardCharsets.UTF_8).trim();
            host = checkedHostname(name, port, info);
        } finally {
            if (inspect.isAlive()) inspect.destroyForcibly();
        }
        String url = "jdbc:mysql://127.0.0.1:" + port + "/?connectionTimeZone=SERVER&preserveInstants=true"
                + "&connectTimeout=5000&socketTimeout=15000";
        Connection connection = DriverManager.getConnection(url, user, password);
        try {
            assertEquals(host, scalar(connection, "SELECT @@hostname"));
            assertNull(scalar(connection, "SELECT DATABASE()"));
            return connection;
        } catch (Exception | AssertionError failure) {
            connection.close();
            throw failure;
        }
    }

    static void validateTarget(String name, String port) {
        assertTrue(name.matches("df28-[A-Za-z0-9][A-Za-z0-9_.-]*"));
        assertTrue(port.matches("[1-9][0-9]{3,4}") && Integer.parseInt(port) > 1023
                && Integer.parseInt(port) <= 65535 && !"3306".equals(port));
    }

    static String checkedHostname(String name, String port, String info) throws Exception {
        String[] fields = info.split(" ", 4);
        assertEquals(4, fields.length);
        assertEquals("/" + name, fields[0]);
        assertEquals("true", fields[1]);
        assertFalse(fields[2].isEmpty());
        JsonNode ports = new ObjectMapper().readTree(fields[3]);
        JsonNode mysql = ports.path("3306/tcp");
        assertTrue(mysql.isArray());
        assertEquals(1, mysql.size());
        assertEquals(port, mysql.get(0).path("HostPort").asText());
        for (JsonNode mappings : ports) {
            for (JsonNode binding : mappings) assertEquals("127.0.0.1", binding.path("HostIp").asText());
        }
        return fields[2];
    }

    private static String required(String key) {
        String value = System.getenv(key);
        assertTrue(value != null && !value.trim().isEmpty(), "缺少环境变量 " + key);
        return value;
    }
}
