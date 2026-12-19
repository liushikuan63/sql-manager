package com.sqlmanager.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.SqlManagerApplication;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementLockSession;
import com.sqlmanager.entity.MigrationTask;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real TCP/JWT/production filter + interceptor acceptance on a unique process-local H2 database. */
class ProjectAclRandomPortHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static ConfigurableApplicationContext context;
    private static RestTemplate http;
    private static String base;
    private static String adminToken;
    private static String outsiderToken;
    private static Long projectId;
    private static Long outsiderProjectId;
    private static Long sourceA;
    private static Long targetA;
    private static Long sourceB;
    private static Long targetB;
    private static String databaseUrl;

    @BeforeAll
    static void startIsolatedApplication() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String adminName = "r9admin_" + suffix.substring(0, 12);
        String outsiderName = "r9out_" + suffix.substring(0, 12);
        String adminPassword = randomSecret();
        String outsiderPassword = randomSecret();
        databaseUrl = "jdbc:h2:mem:r9-acl-" + suffix + ";DB_CLOSE_DELAY=-1";
        assertFreshDatabase(databaseUrl);
        try (ManagementLockSession owner = ManagementLockSession.open(
                ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", databaseUrl, "sa", "", 2000)) {
            assertTrue(owner.acquire() && owner.proveHeld());
            owner.initializeOwner("ProjectAclRandomPortHttpTest", "initialize unique process-local H2",
                    "JUnit isolated ACL HTTP acceptance");
        }
        // Keep MyBatis-Plus lambda metadata deterministic in this isolated, mapper-without-XML smoke.
        MybatisConfiguration metadataConfiguration = new MybatisConfiguration();
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(metadataConfiguration, "r9-acl-http-test");
        assistant.setCurrentNamespace("r9-acl-http-test");
        TableInfoHelper.initTableInfo(assistant, MigrationTask.class);

        Map<String, Object> properties = new HashMap<>();
        properties.put("spring.config.location", "classpath:/application.yml");
        properties.put("server.address", "127.0.0.1");
        properties.put("server.port", "0");
        properties.put("management.server.port", "0");
        properties.put("spring.datasource.url", databaseUrl);
        properties.put("spring.datasource.username", "sa");
        properties.put("spring.datasource.password", "");
        properties.put("spring.sql.init.mode", "always");
        properties.put("app.management-database.platform", "H2");
        properties.put("app.management-guard.mode", "SINGLE_PROCESS_SMOKE");
        properties.put("app.schema-migration.enabled", "false");
        properties.put("app.bootstrap.enabled", "true");
        properties.put("app.bootstrap.admin-username", adminName);
        properties.put("app.bootstrap.admin-password", adminPassword);
        properties.put("app.bootstrap.admin-real-name", "R9 ACL isolated admin");
        properties.put("jwt.secret", randomSecret());
        properties.put("app.security.data-source-encryption-key", randomSecret());
        properties.put("mybatis-plus.configuration.log-impl", "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        properties.put("logging.level.root", "OFF");
        properties.put("spring.main.banner-mode", "off");

        SpringApplication app = new SpringApplication(SqlManagerApplication.class);
        app.setDefaultProperties(properties);
        app.addInitializers(initializer -> initializer.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("r9AclRandomPort", properties)));
        context = app.run();
        org.springframework.boot.web.context.WebServerApplicationContext webContext =
                (org.springframework.boot.web.context.WebServerApplicationContext) context;
        int port = webContext.getWebServer().getPort();
        if (port < 1) throw new IllegalStateException("R9_ACL_RANDOM_PORT_UNAVAILABLE");
        base = "http://127.0.0.1:" + port + "/sql-manager/api";
        http = new RestTemplate();
        org.springframework.jdbc.core.JdbcTemplate jdbc = context.getBean(org.springframework.jdbc.core.JdbcTemplate.class);

        adminToken = login(adminName, adminPassword);
        String outsiderTokenLocal;
        Long adminId = jdbc.queryForObject("SELECT id FROM t_sys_user WHERE username=?", Long.class, adminName);
        Map<String, Object> adminRow = jdbc.queryForMap("SELECT role,status,deleted,password FROM t_sys_user WHERE username=?", adminName);
        if (!"ADMIN".equals(adminRow.get("role")) || ((Number) adminRow.get("status")).intValue() != 1
                || ((Number) adminRow.get("deleted")).intValue() != 0
                || !cn.hutool.crypto.digest.BCrypt.checkpw(adminPassword, (String) adminRow.get("password"))) {
            throw new IllegalStateException("R9_ACL_BOOTSTRAP_ADMIN_ROW_INVALID");
        }
        com.sqlmanager.entity.SysUser loadedAdmin = context.getBean(com.sqlmanager.mapper.SysUserMapper.class)
                .selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.sqlmanager.entity.SysUser>()
                        .eq(com.sqlmanager.entity.SysUser::getUsername, adminName));
        if (loadedAdmin == null || loadedAdmin.getStatus() == null || loadedAdmin.getStatus() != 1
                || !"ADMIN".equals(loadedAdmin.getRole())
                || !cn.hutool.crypto.digest.BCrypt.checkpw(adminPassword, loadedAdmin.getPassword())) {
            throw new IllegalStateException("R9_ACL_MYBATIS_ADMIN_LOOKUP_INVALID");
        }
        jdbc.update("INSERT INTO t_sys_user(username,password,real_name,role,status,create_time,update_time) "
                        + "VALUES(?,?,?,'DBA',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                outsiderName, cn.hutool.crypto.digest.BCrypt.hashpw(outsiderPassword), "R9 ACL outsider");
        Long outsiderId = jdbc.queryForObject("SELECT id FROM t_sys_user WHERE username=?", Long.class, outsiderName);
        outsiderTokenLocal = login(outsiderName, outsiderPassword);
        projectId = nextProjectId(jdbc);
        outsiderProjectId = projectId + 1;
        sourceA = projectId * 2;
        targetA = sourceA + 1;
        sourceB = outsiderProjectId * 2;
        targetB = sourceB + 1;
        insertProject(jdbc, projectId, "r9-acl-a-" + suffix, sourceA, targetA, adminId);
        insertProject(jdbc, outsiderProjectId, "r9-acl-b-" + suffix, sourceB, targetB, adminId);
        jdbc.update("INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,create_time,update_time,deleted) "
                        + "VALUES(?,?, 'OWNER',1,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",
                projectId, adminId, adminId, adminId);
        jdbc.update("INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,create_time,update_time,deleted) "
                        + "VALUES(?,?, 'OWNER',1,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",
                outsiderProjectId, outsiderId, outsiderId, outsiderId);
        outsiderToken = outsiderTokenLocal;
    }

    @AfterAll
    static void stopIsolatedApplication() {
        if (context != null) context.close();
        if (databaseUrl != null) {
            try (Connection connection = DriverManager.getConnection(databaseUrl, "sa", "");
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            } catch (Exception ignored) { /* process-local disposable database may already be closed */ }
        }
    }

    @Test
    void realJwtAndTcpAclRejectForeignProjectAndPreviewScopeConflict() throws Exception {
        JsonNode adminProject = request("GET", "/projects/" + projectId, adminToken, null);
        assertEquals(200, adminProject.path("httpStatus").asInt());
        JsonNode outsiderRead = request("GET", "/projects/" + projectId, outsiderToken, null);
        assertEquals(404, outsiderRead.path("httpStatus").asInt());
        assertEquals(404, outsiderRead.path("body").path("code").asInt());

        ObjectNode mismatch = JSON.createObjectNode().put("projectId", outsiderProjectId)
                .put("sourceId", sourceA).put("destSourceId", targetA)
                .put("tableName", "r9_acl_does_not_execute").put("destDbType", "MYSQL");
        JsonNode denied = request("POST", "/projects/preview-ddl", adminToken, mismatch);
        assertEquals(404, denied.path("httpStatus").asInt());
        assertEquals("project.notFound", denied.path("body").path("messageKey").asText());

        JsonNode anonymous = request("GET", "/projects/" + projectId, null, null);
        assertEquals(401, anonymous.path("httpStatus").asInt());
        JsonNode missing = request("GET", "/__r9_acl_missing_route__", adminToken, null);
        assertEquals(404, missing.path("httpStatus").asInt());
        assertFalse(missing.path("contentType").asText().toLowerCase().contains("text/html"));
    }

    private static String login(String username, String password) throws Exception {
        ObjectNode body = JSON.createObjectNode().put("username", username).put("password", password);
        JsonNode response = request("POST", "/auth/login", null, body);
        assertEquals(200, response.path("httpStatus").asInt());
        String token = response.path("body").path("data").path("token").asText();
        if (token.isEmpty()) {
            JsonNode envelope = response.path("body");
            java.util.List<String> rootKeys = new java.util.ArrayList<>();
            envelope.fieldNames().forEachRemaining(rootKeys::add);
            java.util.List<String> dataKeys = new java.util.ArrayList<>();
            envelope.path("data").fieldNames().forEachRemaining(dataKeys::add);
            throw new IllegalStateException("R9_ACL_LOGIN_TOKEN_EMPTY status=" + response.path("httpStatus").asInt()
                    + " contentType=" + response.path("contentType").asText()
                    + " code=" + envelope.path("code").asInt(-1)
                    + " messageKey=" + envelope.path("messageKey").asText()
                    + " rootKeys=" + rootKeys + " dataKeys=" + dataKeys);
        }
        return token;
    }

    private static JsonNode request(String method, String path, String token, JsonNode body) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(java.util.Collections.singletonList(MediaType.APPLICATION_JSON));
        if (token != null) headers.setBearerAuth(token);
        if (body != null) headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<String> entity = new HttpEntity<>(body == null ? null : body.toString(), headers);
        try {
            org.springframework.http.ResponseEntity<String> response = http.exchange(base + path,
                    org.springframework.http.HttpMethod.valueOf(method), entity, String.class);
            return result(response.getStatusCodeValue(), response.getHeaders().getContentType(), response.getBody());
        } catch (HttpStatusCodeException response) {
            return result(response.getRawStatusCode(), response.getResponseHeaders() == null ? null
                    : response.getResponseHeaders().getContentType(), response.getResponseBodyAsString());
        }
    }

    private static JsonNode result(int status, MediaType contentType, String body) throws Exception {
        ObjectNode result = JSON.createObjectNode().put("httpStatus", status)
                .put("contentType", contentType == null ? "" : contentType.toString());
        if (body != null && contentType != null && contentType.toString().toLowerCase().contains("json")) {
            result.set("body", JSON.readTree(body));
        }
        return result;
    }

    private static void assertFreshDatabase(String url) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC'")) {
            assertTrue(rows.next() && rows.getInt(1) == 0, "unique in-memory H2 must start empty");
        }
    }

    private static Long nextProjectId(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        Long maximum = jdbc.queryForObject("SELECT COALESCE(MAX(id),0)+1000 FROM t_migration_project", Long.class);
        return maximum == null ? 1000L : maximum;
    }

    private static void insertProject(org.springframework.jdbc.core.JdbcTemplate jdbc, Long id, String name,
                                      Long source, Long target, Long actor) {
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted) "
                        + "VALUES(?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)", id, name, source, target, actor);
    }

    private static String randomSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return java.util.Base64.getEncoder().encodeToString(bytes);
    }
}
