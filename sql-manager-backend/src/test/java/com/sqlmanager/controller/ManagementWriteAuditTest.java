package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sqlmanager.common.exception.GlobalExceptionHandler;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.MybatisPlusConfig;
import com.sqlmanager.engine.typemapping.TypeExpressionParser;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeMappingEngineImpl;
import com.sqlmanager.mapper.MigrationConfigMapper;
import com.sqlmanager.mapper.SysUserMapper;
import com.sqlmanager.mapper.TypeMappingMapper;
import com.sqlmanager.service.audit.OperationEventService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@SpringJUnitConfig(ManagementWriteAuditTest.Context.class)
class ManagementWriteAuditTest {
    private static final String CREATE_USER = "{\"username\":\"sample_user\",\"password\":\"synthetic-only\"}";
    private static final String RULE = "{\"srcDbType\":\"MYSQL\",\"destDbType\":\"POSTGRESQL\","
            + "\"srcType\":\"INT\",\"destType\":\"BIGINT\"}";
    private static final String CONFIG = "{\"configValue\":\"test-replacement\"}";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserController users;
    @Autowired private ConfigController configs;
    @Autowired private TypeMappingController mappings;
    @Autowired private TypeMappingEngine engine;
    @Autowired private OperationEventService audit;
    @Autowired private DataSourceTransactionManager manager;
    private MockMvc mvc;

    @BeforeEach
    void init() {
        mvc = MockMvcBuilders.standaloneSetup(users, configs, mappings)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        jdbc.update("DELETE FROM t_operation_event");
        jdbc.update("DELETE FROM t_operation_event_head");
        jdbc.update("INSERT INTO t_operation_event_head VALUES (1,0,?,0,CURRENT_TIMESTAMP)", OperationEventService.ZERO_HASH);
        jdbc.update("DELETE FROM t_sys_user");
        jdbc.update("DELETE FROM t_type_mapping");
        engine.reloadRules();
        jdbc.update("DELETE FROM t_migration_config");
        jdbc.update("INSERT INTO t_migration_config(id,config_key,config_value,config_label) VALUES (9,'example','old-value','test')");
    }

    @Test
    void onlySuccessfulWritesAppendOneRedactedEventPerMutation() throws Exception {
        check(post("/users").content(CREATE_USER), 0);
        Long user = jdbc.queryForObject("SELECT id FROM t_sys_user", Long.class);
        check(post("/users").content(CREATE_USER), 409);
        check(put("/users/{id}/status", user).content("{\"status\":0}"), 0);
        check(put("/users/{id}/password", user).content("{\"password\":\"replacement-only\"}"), 0);
        check(put("/configs/unknown").content(CONFIG), 404);
        check(put("/configs/example").content(CONFIG), 0);
        check(post("/type-mappings").content(RULE), 0);
        Long rule = jdbc.queryForObject("SELECT id FROM t_type_mapping", Long.class);
        assertTrue(hasCustomRule("BIGINT"));
        check(put("/type-mappings/{id}", rule).content(RULE.replace("BIGINT", "INTEGER")), 0);
        assertTrue(hasCustomRule("INTEGER"));
        check(delete("/type-mappings/{id}", rule), 0);
        assertFalse(hasCustomRule("INTEGER"));
        check(delete("/type-mappings/{id}", rule), 404);

        assertEquals(7, audit.verify());
        assertEquals(Arrays.asList("USER_CREATE", "USER_STATUS_CHANGE", "USER_CREDENTIAL_RESET", "CONFIG_UPDATE",
                        "TYPE_MAPPING_CREATE", "TYPE_MAPPING_UPDATE", "TYPE_MAPPING_DELETE"),
                jdbc.queryForList("SELECT action FROM t_operation_event WHERE actor_id=47 ORDER BY sequence_no", String.class));
        assertEquals(Arrays.asList(user, user, user, 9L, rule, rule, rule),
                jdbc.queryForList("SELECT target_id FROM t_operation_event ORDER BY sequence_no", Long.class));
        String details = jdbc.queryForList("SELECT detail_json FROM t_operation_event", String.class).toString();
        for (String sensitive : Arrays.asList("sample_user", "synthetic-only", "replacement-only", "old-value",
                "test-replacement", jdbc.queryForObject("SELECT password FROM t_sys_user", String.class))) {
            assertFalse(details.contains(sensitive));
        }
    }

    @Test
    void concurrentDisablesKeepOneActiveAdminAndOnlyAuditTheAcceptedChange() throws Exception {
        jdbc.update("INSERT INTO t_sys_user(id,username,password,role,deleted) VALUES "
                + "(1,'first','original','ADMIN',0),(2,'second','original','ADMIN',0),(3,'removed','original','ADMIN',1)");
        String message = whileWriteIsUncommitted(
                () -> users.updateStatus(1L, Collections.singletonMap("status", 0), actor()),
                () -> users.updateStatus(2L, Collections.singletonMap("status", 0), actor()).getMessage());
        assertEquals("LAST_ADMIN_PROTECTED", message);
        assertEquals(Arrays.asList(2L), jdbc.queryForList(
                "SELECT id FROM t_sys_user WHERE role='ADMIN' AND status=1 AND deleted=0", Long.class));
        assertEquals(0, jdbc.queryForObject("SELECT token_version FROM t_sys_user WHERE id=2", Integer.class));
        assertEquals(1, audit.verify());
    }

    @Test
    void concurrentResetCannotRestoreStaleEnabledStatus() throws Exception {
        jdbc.update("INSERT INTO t_sys_user(id,username,password) VALUES (1,'target','original')");
        Result<Map<String, Object>> result = whileWriteIsUncommitted(
                () -> users.updateStatus(1L, Collections.singletonMap("status", 0), actor()),
                () -> users.resetPassword(1L, Collections.singletonMap("password", "replacement-only"), actor()));
        assertEquals(0, result.getCode());
        assertEquals("DISABLED", result.getData().get("status"));
        assertEquals(0, jdbc.queryForObject("SELECT status FROM t_sys_user WHERE id=1", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT token_version FROM t_sys_user WHERE id=1", Integer.class));
        assertEquals(2, audit.verify());
    }

    @Test
    void concurrentDisableCannotRestoreThePreviousPassword() throws Exception {
        jdbc.update("INSERT INTO t_sys_user(id,username,password) VALUES (1,'target','original')");
        int code = whileWriteIsUncommitted(
                () -> users.resetPassword(1L, Collections.singletonMap("password", "replacement-only"), actor()),
                () -> users.updateStatus(1L, Collections.singletonMap("status", 0), actor()).getCode());
        assertEquals(0, code);
        assertEquals(0, jdbc.queryForObject("SELECT status FROM t_sys_user WHERE id=1", Integer.class));
        assertTrue(cn.hutool.crypto.digest.BCrypt.checkpw("replacement-only",
                jdbc.queryForObject("SELECT password FROM t_sys_user WHERE id=1", String.class)));
        assertEquals(2, jdbc.queryForObject("SELECT token_version FROM t_sys_user WHERE id=1", Integer.class));
        assertEquals(2, audit.verify());
    }

    @Test
    void schemaBeforeV12CanDisableAUserWithAnAuditEvent() throws Exception {
        jdbc.execute("ALTER TABLE t_sys_user DROP COLUMN token_version");
        try {
            jdbc.update("INSERT INTO t_sys_user(id,username,password) VALUES (1,'target','original')");
            check(put("/users/1/status").content("{\"status\":0}"), 0);
            assertEquals(0, jdbc.queryForObject("SELECT status FROM t_sys_user WHERE id=1", Integer.class));
            assertEquals(1, audit.verify());
        } finally {
            jdbc.execute("ALTER TABLE t_sys_user ADD COLUMN token_version INT NOT NULL DEFAULT 0");
        }
    }

    @Test
    void invalidStatusCannotDisableAUserOrAppendAnEvent() throws Exception {
        jdbc.update("INSERT INTO t_sys_user(id,username,password) VALUES (1,'target','original')");
        check(put("/users/1/status").content("{\"status\":2}"), 400);
        check(put("/users/1/status").content("{\"status\":0.9}"), 400);
        assertEquals(1, jdbc.queryForObject("SELECT status FROM t_sys_user WHERE id=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT token_version FROM t_sys_user WHERE id=1", Integer.class));
        assertEquals(0, audit.verify());
    }

    private MockHttpServletRequest actor() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("userId", 47L);
        return request;
    }

    // Wait for an actual conflicting DB lock before committing, without guessing the thread schedule.
    private <T> T whileWriteIsUncommitted(Callable<Result<?>> initial, Callable<T> other) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        TransactionStatus first = manager.getTransaction(new DefaultTransactionDefinition());
        try {
            assertEquals(0, initial.call().getCode());
            Future<T> second = pool.submit(other);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS "
                    + "WHERE BLOCKER_ID=SESSION_ID()", Integer.class) == 0) {
                if (second.isDone()) throw new AssertionError("Expected overlapping writes, got " + second.get());
                assertTrue(System.nanoTime() < deadline, "Concurrent writer never waited for a database lock");
                Thread.sleep(10);
            }
            manager.commit(first);
            return second.get(10, TimeUnit.SECONDS);
        } finally {
            if (!first.isCompleted()) manager.rollback(first);
            pool.shutdownNow();
        }
    }

    @Test
    void unavailableAuditRollsBackUserStateAndTokenVersion() throws Exception {
        jdbc.update("INSERT INTO t_sys_user(id,username,password) VALUES (7,'target','original')");
        jdbc.update("DELETE FROM t_operation_event_head");
        check(put("/users/7/status").content("{\"status\":0}"), 503);
        assertEquals(1, jdbc.queryForObject("SELECT status FROM t_sys_user WHERE id=7", Integer.class));
        check(put("/users/7/password").content("{\"password\":\"replacement-only\"}"), 503);
        assertEquals("original", jdbc.queryForObject("SELECT password FROM t_sys_user WHERE id=7", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT token_version FROM t_sys_user WHERE id=7", Integer.class));
        check(post("/users").content(CREATE_USER), 503);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_sys_user", Integer.class));
    }

    @Test
    void unavailableAuditPreservesConfigurationAndRules() throws Exception {
        check(post("/type-mappings").content(RULE), 0);
        Long id = jdbc.queryForObject("SELECT id FROM t_type_mapping", Long.class);
        jdbc.update("DELETE FROM t_operation_event_head");
        check(put("/configs/example").content(CONFIG), 503);
        assertEquals("old-value", jdbc.queryForObject("SELECT config_value FROM t_migration_config", String.class));
        check(put("/type-mappings/{id}", id).content(RULE.replace("BIGINT", "INTEGER")), 503);
        check(delete("/type-mappings/{id}", id), 503);
        check(post("/type-mappings").content(RULE.replace("BIGINT", "INTEGER")), 503);
        assertEquals("BIGINT", jdbc.queryForObject("SELECT dest_type FROM t_type_mapping", String.class));
        assertTrue(hasCustomRule("BIGINT"));
        assertFalse(hasCustomRule("INTEGER"));
    }

    @Test
    void pendingAndRolledBackRulesNeverReachReaders() {
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            try {
                check(post("/type-mappings").content(RULE), 0);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            assertFalse(hasCustomRule("BIGINT"));
            tx.setRollbackOnly();
        });
        assertFalse(hasCustomRule("BIGINT"));
        assertEquals(0, audit.verify());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_type_mapping", Integer.class));
    }

    private boolean hasCustomRule(String type) {
        return engine.getRuleSnapshot().stream().anyMatch(rule -> !rule.isSystem() && type.equals(rule.getDestType()));
    }

    private void check(MockHttpServletRequestBuilder request, int code) throws Exception {
        mvc.perform(request.requestAttr("userId", 47L).contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(code));
    }

    @Configuration
    @EnableTransactionManagement
    @Import({UserController.class, ConfigController.class, TypeMappingController.class, OperationEventService.class,
            TypeMappingEngineImpl.class, TypeExpressionParser.class})
    static class Context {
        @Bean
        DataSource dataSource() {
            DataSource db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                    new ClassPathResource("sql/migration/v8-h2.sql")).execute(db);
            new JdbcTemplate(db).execute("ALTER TABLE t_sys_user ADD COLUMN token_version INT NOT NULL DEFAULT 0");
            return db;
        }

        @Bean JdbcTemplate jdbcTemplate(DataSource db) { return new JdbcTemplate(db); }
        @Bean DataSourceTransactionManager transactionManager(DataSource db) { return new DataSourceTransactionManager(db); }
        @Bean SysUserMapper sysUserMapper(SqlSessionTemplate sql) { return sql.getMapper(SysUserMapper.class); }
        @Bean TypeMappingMapper typeMappingMapper(SqlSessionTemplate sql) { return sql.getMapper(TypeMappingMapper.class); }
        @Bean MigrationConfigMapper migrationConfigMapper(SqlSessionTemplate sql) { return sql.getMapper(MigrationConfigMapper.class); }

        @Bean
        SqlSessionTemplate sqlSession(DataSource db) throws Exception {
            MybatisConfiguration config = new MybatisConfiguration();
            MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
            bean.setDataSource(db);
            bean.setConfiguration(config);
            bean.setGlobalConfig(GlobalConfigUtils.defaults().setMetaObjectHandler(new MybatisPlusConfig().metaObjectHandler()));
            SqlSessionTemplate sql = new SqlSessionTemplate(bean.getObject());
            config.addMapper(SysUserMapper.class);
            config.addMapper(TypeMappingMapper.class);
            config.addMapper(MigrationConfigMapper.class);
            return sql;
        }
    }
}
