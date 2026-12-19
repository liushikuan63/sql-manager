package com.sqlmanager.config;

import com.sqlmanager.common.util.JwtUtil;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.SysUserMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

class R8B1SchemaV12AndTokenRevocationTest {

    @Test
    void v12MigratorAdvancesAuthoritativeLedgerAndCreatesV12Tables() {
        String db = "r8b1_" + UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + db + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_management_schema_version ("
                + "scope VARCHAR(32) PRIMARY KEY, "
                + "schema_version INT NOT NULL, "
                + "minimum_runtime_version INT NOT NULL, "
                + "validated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("INSERT INTO t_management_schema_version (scope, schema_version, minimum_runtime_version) "
                + "VALUES ('management', 11, 7)");
        jdbc.execute("CREATE TABLE t_sys_user ("
                + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                + "username VARCHAR(64) NOT NULL, "
                + "role VARCHAR(32) NOT NULL, "
                + "status INT NOT NULL DEFAULT 1)");

        ManagementSchemaV12Migrator migrator = new ManagementSchemaV12Migrator(ds, ManagementDatabasePlatform.H2);
        migrator.migrate(11);
        // Second call must be idempotent
        migrator.migrate(12);

        Integer version = jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope = 'management'",
                Integer.class);
        assertEquals(Integer.valueOf(12), version);
        assertEquals(13, ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION);

        jdbc.update("INSERT INTO t_sys_user (username, role, status) VALUES ('alice', 'DBA', 1)");
        Integer tv = jdbc.queryForObject(
                "SELECT token_version FROM t_sys_user WHERE username = 'alice'", Integer.class);
        assertEquals(Integer.valueOf(0), tv);
    }

    @Test
    void jwtInterceptorRejectsDisabledUserAndStaleTokenVersionImmediately() throws Exception {
        String db = "r8b1_jwt_" + UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + db + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_sys_user (id BIGINT PRIMARY KEY, status INT NOT NULL, token_version INT NOT NULL DEFAULT 0)");
        jdbc.update("INSERT INTO t_sys_user (id, status, token_version) VALUES (42, 1, 1)");

        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret",
                String.join("-", "unit", "test", "hmac", "only", "for", "h2", "revocation", "spec"));
        ReflectionTestUtils.setField(jwtUtil, "expiration", 3600_000L);
        jwtUtil.validateConfiguration();

        SysUserMapper mapper = Mockito.mock(SysUserMapper.class);
        SysUser activeUser = new SysUser();
        activeUser.setId(42L);
        activeUser.setUsername("bob");
        activeUser.setRole("DBA");
        activeUser.setStatus(1);
        when(mapper.selectById(42L)).thenReturn(activeUser);

        JwtInterceptor interceptor = new JwtInterceptor();
        ReflectionTestUtils.setField(interceptor, "jwtUtil", jwtUtil);
        ReflectionTestUtils.setField(interceptor, "userMapper", mapper);
        ReflectionTestUtils.setField(interceptor, "jdbcTemplate", jdbc);

        String tokenV1 = jwtUtil.generateToken(42L, "bob", "DBA", 1);

        // 1. Active user with matching tokenVersion passes
        MockHttpServletRequest reqOk = new MockHttpServletRequest("GET", "/etl/flows");
        reqOk.addHeader("Authorization", "Bearer " + tokenV1);
        MockHttpServletResponse respOk = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(reqOk, respOk, new Object()));

        // 2. Password reset bumps token_version -> old JWT immediately 401
        jdbc.update("UPDATE t_sys_user SET token_version = 2 WHERE id = 42");
        MockHttpServletRequest reqStale = new MockHttpServletRequest("GET", "/etl/flows");
        reqStale.addHeader("Authorization", "Bearer " + tokenV1);
        MockHttpServletResponse respStale = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(reqStale, respStale, new Object()));
        assertEquals(401, respStale.getStatus());

        // 3. Disabling user -> even fresh tokenVersion JWT immediately 401
        String tokenV2 = jwtUtil.generateToken(42L, "bob", "DBA", 2);
        activeUser.setStatus(0);
        MockHttpServletRequest reqDisabled = new MockHttpServletRequest("GET", "/etl/flows");
        reqDisabled.addHeader("Authorization", "Bearer " + tokenV2);
        MockHttpServletResponse respDisabled = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(reqDisabled, respDisabled, new Object()));
        assertEquals(401, respDisabled.getStatus());
    }
}
