package com.sqlmanager.engine.migration;

import com.sqlmanager.mapper.MigrationShardCkptMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = CheckpointManagerTransactionTest.TestConfiguration.class)
class CheckpointManagerTransactionTest {

    @Autowired
    private CheckpointManager checkpointManager;

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private MigrationShardCkptMapper shardMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS t_migration_task ("
                + "id BIGINT PRIMARY KEY, status INT, migrated_rows BIGINT, "
                + "last_pk_value VARCHAR(256))");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS t_migration_shard_ckpt ("
                + "task_id BIGINT, shard_no INT, status INT, PRIMARY KEY(task_id, shard_no))");
        jdbcTemplate.update("DELETE FROM t_migration_shard_ckpt");
        jdbcTemplate.update("DELETE FROM t_migration_task");
        jdbcTemplate.update("INSERT INTO t_migration_task(id,status,migrated_rows,last_pk_value) "
                + "VALUES (1,2,100,'pk-100')");
        jdbcTemplate.update("INSERT INTO t_migration_shard_ckpt(task_id,shard_no,status) VALUES (1,0,2)");

        reset(taskMapper, shardMapper);
        when(shardMapper.selectCount(any())).thenReturn(0L);
        when(taskMapper.update(isNull(), any())).thenAnswer(invocation -> jdbcTemplate.update(
                "UPDATE t_migration_task SET status=3,migrated_rows=200,last_pk_value=NULL "
                        + "WHERE id=1 AND status=2"));
        when(shardMapper.delete(any())).thenAnswer(invocation -> {
            jdbcTemplate.update("DELETE FROM t_migration_shard_ckpt WHERE task_id=1");
            throw new IllegalStateException("simulated shard checkpoint delete failure");
        });
    }

    @Test
    void shardCleanupFailureRollsBackCompletedStatusAndCheckpointRemoval() {
        assertThrows(CommitOutcomeUnknownException.class,
                () -> checkpointManager.completeTaskAndClearCheckpoint(
                        1L, 200L, 200L, LocalDateTime.of(2026, 9, 11, 12, 0)));

        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT status FROM t_migration_task WHERE id=1", Integer.class));
        assertEquals(100L, jdbcTemplate.queryForObject(
                "SELECT migrated_rows FROM t_migration_task WHERE id=1", Long.class));
        assertEquals("pk-100", jdbcTemplate.queryForObject(
                "SELECT last_pk_value FROM t_migration_task WHERE id=1", String.class));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM t_migration_shard_ckpt WHERE task_id=1", Integer.class));
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class TestConfiguration {

        @Bean
        DataSource dataSource() {
            DriverManagerDataSource dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.h2.Driver");
            dataSource.setUrl("jdbc:h2:mem:checkpoint_tx;MODE=MySQL;DB_CLOSE_DELAY=-1");
            dataSource.setUsername("sa");
            dataSource.setPassword("");
            return dataSource;
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        MigrationTaskMapper migrationTaskMapper() {
            return mock(MigrationTaskMapper.class);
        }

        @Bean
        MigrationShardCkptMapper migrationShardCkptMapper() {
            return mock(MigrationShardCkptMapper.class);
        }

        @Bean
        CheckpointManager checkpointManager(MigrationTaskMapper taskMapper,
                                            MigrationShardCkptMapper shardMapper) {
            CheckpointManager manager = new CheckpointManager();
            ReflectionTestUtils.setField(manager, "taskMapper", taskMapper);
            ReflectionTestUtils.setField(manager, "shardCkptMapper", shardMapper);
            return manager;
        }
    }
}
