package com.sqlmanager.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.MybatisPlusConfig;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.StreamUtils;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.servlet.DispatcherType;
import javax.servlet.Filter;
import javax.servlet.ServletException;
import javax.servlet.ServletRegistration;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F24: mvn -Dtest=ProjectDashboardPerfIT -Ddf28.variant=baseline test (or candidate).
 * Use the same JDK/fork settings on both revisions, alternating runs. No production application,
 * login, scheduler or external DB: only GET /projects with the full-view data fixture. Other dashboard
 * endpoints, browser rendering, refresh coalescing and stale response handling are separate checks.
 * Cold = first list wave on a new seeded H2 pool, not a cold JVM. Hot = identical wave on that pool.
 * Client time includes the overlap barrier, SQL probes, MVC serialization and reading the entire body;
 * setup, correctness checks, summary logging and database statistics reads are outside that interval.
 */
class ProjectDashboardPerfIT {
    private static final int ROUNDS = 20;
    private static final String ROOT = "/sql-manager";
    private static final String LIST = ROOT + "/api/projects";
    private static final String ABSENT = ROOT + "/api/df28-no-such-route";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DelegatingDataSource database = new DelegatingDataSource();
    private final SqlCounts queries = new SqlCounts();
    private final Map<String, List<Wave>> groups = new LinkedHashMap<>();
    private final ExecutorService clients = Executors.newFixedThreadPool(3);
    private volatile Wave active;
    private String base;
    private String variant;

    @Test
    void listFirstPageAndOverlappingRefreshes(@TempDir File temporary) throws Exception {
        variant = System.getProperty("df28.variant");
        assertTrue("baseline".equals(variant) || "candidate".equals(variant), "Set -Ddf28.variant=baseline or candidate");
        // Avoid logging each of the baseline's many SqlSessionTemplate calls in the timed region.
        Logger logger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        Level previous = logger.getLevel();
        logger.setLevel(Level.WARN);
        try (AnnotationConfigWebApplicationContext mvc = new AnnotationConfigWebApplicationContext()) {
            WebServer server = createServer(mvc, temporary);
            try {
                server.start();
                assertTrue(server.getPort() > 0);
                base = "http://127.0.0.1:" + server.getPort();
                HttpURLConnection missing = open(ABSENT);
                try {
                    assertEquals(404, missing.getResponseCode(), "Spring MVC negative control");
                } finally {
                    missing.disconnect();
                }
                System.out.printf("F24 env variant=%s java=%s os=%s arch=%s cpus=%d heap=%d port=%d page=1 size=500 rounds=%d negativeHttp=404%n",
                        variant, System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.arch"),
                        Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory(), server.getPort(), ROUNDS);
                pair(0, 10, 1); // Discard JVM/MVC/MyBatis warmup; still check the opposite SQL budget fails.
                for (int round = 1; round <= ROUNDS; round++) {
                    for (int size : new int[]{10, 100, 500}) {
                        pair(round, size, 1);
                        pair(round, size, 3);
                    }
                }
                assertEquals(12, groups.size());
                groups.forEach(this::report);
            } finally {
                clients.shutdownNow();
                server.stop();
                assertTrue(clients.awaitTermination(35, TimeUnit.SECONDS), "client threads still alive");
            }
        } finally {
            logger.setLevel(previous);
        }
    }

    private WebServer createServer(AnnotationConfigWebApplicationContext mvc, File temporary) throws Exception {
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setLogImpl(NoLoggingImpl.class);
        config.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor(ManagementDatabasePlatform.H2));
        config.addInterceptor(queries);
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(database);
        bean.setConfiguration(config);
        SqlSessionTemplate sessions = new SqlSessionTemplate(bean.getObject());
        config.addMapper(MigrationProjectMapper.class);
        config.addMapper(MigrationTaskMapper.class);
        ProjectController controller = new ProjectController();
        ReflectionTestUtils.setField(controller, "projectMapper", sessions.getMapper(MigrationProjectMapper.class));
        ReflectionTestUtils.setField(controller, "taskMapper", sessions.getMapper(MigrationTaskMapper.class));
        mvc.register(Mvc.class);
        mvc.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("projects", controller));

        TomcatServletWebServerFactory tomcat = new TomcatServletWebServerFactory(0);
        tomcat.setAddress(InetAddress.getByName("127.0.0.1"));
        tomcat.setContextPath(ROOT);
        tomcat.setBaseDirectory(temporary);
        tomcat.setDocumentRoot(temporary);
        return tomcat.getWebServer(context -> {
            ServletRegistration.Dynamic dispatcher = context.addServlet("dispatcher", new DispatcherServlet(mvc));
            dispatcher.addMapping("/api/*");
            dispatcher.setLoadOnStartup(1);
            Filter filter = (request, response, chain) -> {
                HttpServletRequest http = (HttpServletRequest) request;
                String path = http.getRequestURI();
                if ("GET".equals(http.getMethod()) && ABSENT.equals(path)) {
                    chain.doFilter(request, response);
                    return;
                }
                Wave wave = active;
                String id = http.getHeader("X-F24-Request");
                if (!"GET".equals(http.getMethod()) || !LIST.equals(path) || wave == null || !wave.calls.containsKey(id)) {
                    ((HttpServletResponse) response).sendError(404);
                    return;
                }
                Call call = wave.calls.get(id);
                call.arrival = wave.http.incrementAndGet();
                // A client-side race alone would not prove overlapping requests reached the server.
                try {
                    wave.arrivals.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new ServletException("requests did not overlap", e);
                }
                queries.current.set(call);
                try {
                    chain.doFilter(request, response);
                } finally {
                    queries.current.remove();
                }
            };
            context.addFilter("f24", filter).addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Mvc implements WebMvcConfigurer {
        @Override
        public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
            for (HttpMessageConverter<?> converter : converters) {
                if (converter instanceof MappingJackson2HttpMessageConverter) {
                    ((MappingJackson2HttpMessageConverter) converter).getObjectMapper()
                            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
                            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
                }
            }
        }
    }

    private void pair(int round, int projects, int concurrency) throws Exception {
        try (HikariDataSource pool = new HikariDataSource()) {
            pool.setJdbcUrl("jdbc:h2:mem:f24-" + UUID.randomUUID());
            pool.setMaximumPoolSize(4);
            pool.setMinimumIdle(0);
            // No open wave while switching. One factory prevents stale cached pagination statements.
            database.setTargetDataSource(pool);
            try (Connection keeper = pool.getConnection(); Statement sql = keeper.createStatement()) {
                if (round == 0) System.out.println("F24 H2=" + keeper.getMetaData().getDatabaseProductVersion());
                new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(keeper);
                assertEquals(projects, sql.executeUpdate("INSERT INTO t_migration_project "
                        + "(id,name,src_source_id,dest_source_id,src_schema,dest_schema,create_by,create_time,update_time) "
                        + "SELECT x,CONCAT('project-',x),11,12,'src','dst',1,DATEADD('SECOND',-x,TIMESTAMP '2026-01-02 00:00:00'),"
                        + "TIMESTAMP '2026-01-02 00:00:00' FROM SYSTEM_RANGE(1," + projects + ")"));
                // No tasks on project 1. Repeated, unmapped, unknown and logically deleted states on 2.
                String insert = "INSERT INTO t_migration_task (project_id,src_schema,src_table,dest_schema,dest_table,status,deleted) ";
                assertEquals(11, sql.executeUpdate(insert + "SELECT 2,'src','a','dst','b',s,d FROM "
                        + "(VALUES (1,0),(2,0),(2,0),(3,0),(4,0),(5,0),(6,0),(7,0),(8,0),(9,0),(4,1)) t(s,d)"));
                assertEquals(projects - 2, sql.executeUpdate(insert + "SELECT x,'src','a','dst','b',MOD(x,8)+1,0 "
                        + "FROM SYSTEM_RANGE(3," + projects + ")"));
                sql.execute("SET QUERY_STATISTICS TRUE");
                runWave(round, projects, concurrency, "cold", sql);
                runWave(round, projects, concurrency, "hot", sql);
            }
        }
    }

    private void runWave(int round, int projects, int concurrency, String phase, Statement sql) throws Exception {
        Wave wave = new Wave(concurrency);
        int before = selects(sql);
        active = wave;
        try {
            List<Future<?>> jobs = new ArrayList<>();
            wave.calls.forEach((id, call) -> jobs.add(clients.submit(() -> request(wave, id, call))));
            for (Future<?> job : jobs) job.get(45, TimeUnit.SECONDS);
        } finally {
            active = null;
        }
        int measured = selects(sql) - before;
        String key = "variant=" + variant + " projects=" + projects + " liveTasks=" + (projects + 8)
                + " deletedTasks=1 concurrency=" + concurrency + " phase=" + phase;
        boolean baseline = "baseline".equals(variant);
        for (Call call : wave.calls.values()) {
            if (call.error != null) continue;
            try {
                verifyResponse(call, projects);
                if (round == 0) assertThrows(AssertionError.class, () -> verifySql(call, projects, !baseline));
                verifySql(call, projects, baseline);
            } catch (Exception | AssertionError e) {
                call.error = e;
            }
        }
        int expected = concurrency * (2 + (baseline ? projects : 1));
        System.out.printf("F24 raw %s round=%d http=%d dbSelects=%d waveUs=%d errors=%d calls=%s%n",
                key, round, wave.http.get(), measured, wave.micros(), wave.errors(), wave.calls);
        for (Call call : wave.calls.values()) {
            if (call.error != null) throw new AssertionError(key + " round=" + round, call.error);
            call.body = null;
        }
        assertEquals(concurrency, wave.http.get(), key);
        assertEquals(expected, measured, "H2 physical SELECT count: " + key);
        if (round > 0) groups.computeIfAbsent(key, k -> new ArrayList<>()).add(wave);
    }

    private static int selects(Statement sql) throws Exception {
        try (ResultSet rs = sql.executeQuery("SELECT SUM(EXECUTION_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS "
                + "WHERE LOWER(SQL_STATEMENT) LIKE 'select %' AND LOWER(SQL_STATEMENT) NOT LIKE '%query_statistics%'")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private HttpURLConnection open(String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(base + path).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(30000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Connection", "close");
        return connection;
    }

    private void request(Wave wave, String id, Call call) {
        HttpURLConnection connection = null;
        call.start = System.nanoTime();
        try {
            connection = open(LIST + "?page=1&size=500");
            connection.setRequestProperty("X-F24-Request", id);
            call.status = connection.getResponseCode();
            call.contentType = connection.getContentType();
            try (InputStream stream = call.status == 200 ? connection.getInputStream() : connection.getErrorStream()) {
                call.body = StreamUtils.copyToByteArray(stream);
            }
        } catch (Exception e) {
            call.error = e;
        } finally {
            call.end = System.nanoTime();
            call.finish = wave.finished.incrementAndGet();
            if (connection != null) connection.disconnect();
        }
    }

    private static void verifySql(Call call, int projects, boolean baseline) {
        assertEquals(baseline ? projects : 1, call.tasks, "task queries");
        assertEquals(baseline ? 0 : 1, call.grouped, "group by project_id,status");
        assertEquals(2 + call.tasks, call.total, "count + page + task queries");
    }

    private static void verifyResponse(Call call, int projects) throws Exception {
        assertEquals(200, call.status);
        assertTrue(call.contentType != null && call.contentType.startsWith("application/json"), call.contentType);
        assertTrue(call.body.length > 0);
        JsonNode result = JSON.readTree(call.body);
        assertEquals(0, result.required("code").asInt(-1));
        JsonNode page = result.required("data");
        assertEquals(1, page.required("current").asInt());
        assertEquals(500, page.required("size").asInt());
        assertEquals(projects, page.required("total").asInt());
        JsonNode records = page.required("records");
        assertTrue(records.isArray());
        assertEquals(projects, records.size());
        LocalDateTime epoch = LocalDateTime.of(2026, 1, 2, 0, 0);
        for (int id = 1; id <= projects; id++) {
            ObjectNode row = JSON.createObjectNode().put("id", id).put("name", "project-" + id)
                    .put("srcSourceId", 11).put("destSourceId", 12).put("srcSchema", "src").put("destSchema", "dst")
                    .put("status", 1).put("conflictStrategy", 1).put("createTableStrategy", 1).put("createBy", 1)
                    .put("createTime", epoch.minusSeconds(id).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                    .put("updateTime", epoch.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                    .put("taskTotal", id == 1 ? 0 : id == 2 ? 10 : 1);
            for (int status : new int[]{1, 2, 3, 4, 7, 8}) {
                int count = id == 1 ? 0 : id == 2 ? (status == 2 ? 2 : 1) : (id % 8 + 1 == status ? 1 : 0);
                row.put(STATUS_FIELDS[status], count);
            }
            assertEquals(row, records.get(id - 1), "project " + id);
        }
    }

    private static final String[] STATUS_FIELDS = {null, "taskPending", "taskRunning", "taskCompleted", "taskFailed",
            null, null, "taskQueued", "taskCancelling"};

    private void report(String key, List<Wave> waves) {
        assertEquals(ROUNDS, waves.size());
        long[] http = waves.stream().flatMap(w -> w.calls.values().stream()).mapToLong(Call::micros).sorted().toArray();
        long[] refresh = waves.stream().mapToLong(Wave::micros).sorted().toArray();
        int errors = waves.stream().mapToInt(Wave::errors).sum();
        System.out.printf(Locale.ROOT, "F24 summary %s waves=%d http=%d errors=%d errorRate=%.5f httpUs=%s waveUs=%s%n",
                key, refresh.length, http.length, errors, (double) errors / http.length, stats(http), stats(refresh));
    }

    private static String stats(long[] sorted) {
        assertTrue(sorted.length >= ROUNDS && sorted[0] > 0);
        return "min/p50/p95/max:" + sorted[0] + "/" + sorted[(int) Math.ceil(sorted.length * .50) - 1]
                + "/" + sorted[(int) Math.ceil(sorted.length * .95) - 1] + "/" + sorted[sorted.length - 1];
    }

    private static final class Wave {
        final AtomicInteger http = new AtomicInteger();
        final AtomicInteger finished = new AtomicInteger();
        final Map<String, Call> calls = new LinkedHashMap<>();
        final CyclicBarrier arrivals;

        Wave(int concurrency) {
            arrivals = new CyclicBarrier(concurrency);
            for (String id : Arrays.asList("first", "poll", "realtime").subList(0, concurrency)) calls.put(id, new Call());
        }

        long micros() {
            return (calls.values().stream().mapToLong(c -> c.end).max().getAsLong()
                    - calls.values().stream().mapToLong(c -> c.start).min().getAsLong()) / 1000;
        }

        int errors() {
            return (int) calls.values().stream().filter(c -> c.error != null).count();
        }
    }

    private static final class Call {
        volatile int arrival, total, tasks, grouped;
        int finish, status;
        String contentType;
        long start, end;
        byte[] body;
        Throwable error;

        long micros() {
            return (end - start) / 1000;
        }

        @Override public String toString() {
            return "in:" + arrival + "/out:" + finish + "/status:" + status + "/bytes:" + (body == null ? 0 : body.length)
                    + "/sql:" + total + "/tasks:" + tasks + "/grouped:" + grouped + "/us:" + micros();
        }
    }

    @Intercepts(@Signature(type = StatementHandler.class, method = "query", args = {Statement.class, ResultHandler.class}))
    static class SqlCounts implements Interceptor {
        final ThreadLocal<Call> current = new ThreadLocal<>();

        @Override public Object intercept(Invocation invocation) throws Throwable {
            Call call = current.get();
            String sql = ((StatementHandler) invocation.getTarget()).getBoundSql().getSql().toLowerCase(Locale.ROOT);
            call.total++;
            if (sql.contains("t_migration_task")) {
                call.tasks++;
                if (sql.contains("group") && sql.replaceAll("\\s+", "").contains("groupbyproject_id,status")) call.grouped++;
            }
            return invocation.proceed();
        }
    }
}
