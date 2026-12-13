package com.sqlmanager.engine.migration;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CheckpointPausedCommitTest {
    @ParameterizedTest
    @ValueSource(ints = {2, 5, 8})
    void acknowledgedBatchAdvancesCheckpointWhileCurrentWorkerStops(int stoppingStatus) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.manager.markCommitPending(fixture.taskId, 2000L, "second-batch");
            fixture.setStatus(stoppingStatus);

            fixture.manager.completeCommittedBatch(fixture.taskId, 2000L, 2000L);

            MigrationTask persisted = fixture.read();
            assertEquals(stoppingStatus, persisted.getStatus());
            assertEquals(11L, persisted.getExecutionGeneration());
            assertEquals(2000L, persisted.getMigratedRows());
            assertEquals("2000", persisted.getLastPkValue());
            assertNotNull(persisted.getCheckpointTime());
            assertNull(persisted.getFailureCode());
            assertNull(persisted.getFailureArgs());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 4, 6, 7})
    void unrelatedTaskStatesCannotAcknowledgeACommit(int status) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.manager.markCommitPending(fixture.taskId, 2000L, "second-batch");
            fixture.setStatus(status);

            assertThrows(CommitOutcomeUnknownException.class,
                    () -> fixture.manager.completeCommittedBatch(fixture.taskId, 2000L, 2000L));

            MigrationTask persisted = fixture.read();
            assertEquals(status, persisted.getStatus());
            assertEquals(1000L, persisted.getMigratedRows());
            assertEquals("1000", persisted.getLastPkValue());
            assertEquals(CheckpointManager.COMMIT_PENDING_CODE, persisted.getFailureCode());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 8})
    void stoppingDoesNotAdmitANewBatchOrClearAnUnknownOutcome(int stoppingStatus) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.setStatus(stoppingStatus);
            assertThrows(IllegalStateException.class,
                    () -> fixture.manager.markCommitPending(fixture.taskId, 2000L, "late-batch"));
            try (java.sql.Statement update = fixture.session.getConnection().createStatement()) {
                update.executeUpdate("UPDATE t_migration_task SET failure_code='commitOutcomeUnknown' WHERE id=" + fixture.taskId);
            }

            assertThrows(CommitOutcomeUnknownException.class,
                    () -> fixture.manager.completeCommittedBatch(fixture.taskId, 2000L, 2000L));

            MigrationTask persisted = fixture.read();
            assertEquals(1000L, persisted.getMigratedRows());
            assertEquals(CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE, persisted.getFailureCode());
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Connection keepAlive;
        private final SqlSession session;
        private final MigrationTaskMapper tasks;
        private final CheckpointManager manager = new CheckpointManager();
        private final Long taskId;

        private Fixture() throws Exception {
            DriverManagerDataSource database = new DriverManagerDataSource(
                    "jdbc:h2:mem:paused-commit-" + UUID.randomUUID(), "sa", "");
            keepAlive = database.getConnection();
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(keepAlive);
            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(database);
            factory.setConfiguration(configuration);
            org.apache.ibatis.session.SqlSessionFactory sessions = factory.getObject();
            sessions.getConfiguration().addMapper(MigrationTaskMapper.class);
            session = sessions.openSession(true);
            tasks = session.getMapper(MigrationTaskMapper.class);
            ReflectionTestUtils.setField(manager, "taskMapper", tasks);
            MigrationTask task = new MigrationTask();
            task.setProjectId(1L);
            task.setSrcSchema("source");
            task.setSrcTable("rows");
            task.setDestSchema("target");
            task.setDestTable("rows");
            task.setMigrateMode(2);
            task.setStatus(2);
            task.setExecutionGeneration(11L);
            task.setMigratedRows(1000L);
            task.setLastPkValue("1000");
            task.setCreateTime(LocalDateTime.now());
            task.setUpdateTime(LocalDateTime.now());
            tasks.insert(task);
            taskId = task.getId();
        }

        private void setStatus(int status) throws Exception {
            try (java.sql.PreparedStatement update = session.getConnection().prepareStatement(
                    "UPDATE t_migration_task SET status=? WHERE id=?")) {
                update.setInt(1, status);
                update.setLong(2, taskId);
                assertEquals(1, update.executeUpdate());
            }
        }

        private MigrationTask read() {
            session.clearCache();
            return tasks.selectById(taskId);
        }

        @Override
        public void close() throws Exception {
            session.close();
            keepAlive.close();
        }
    }
}
