package com.sqlmanager.engine.migration;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.entity.MigrationShardCkpt;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MigrationExecutorShardSafetyTest {

    @BeforeAll
    static void initializeMybatisPlusLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationShardCkpt.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "migration-shard-safety-test"),
                    MigrationShardCkpt.class);
        }
    }

    @Test
    void cancelledShardKeepsResumableCheckpointInsteadOfMarkingCompleted() throws Exception {
        MigrationShardCkpt checkpoint = new MigrationShardCkpt();
        checkpoint.setTaskId(31L);
        checkpoint.setShardNo(0);
        checkpoint.setLastPkValue("10");
        checkpoint.setMigratedRows(10L);
        checkpoint.setStatus(1);

        MigrationShardCkptMapper mapper = mock(MigrationShardCkptMapper.class);
        when(mapper.selectOne(any())).thenReturn(checkpoint);
        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        MigrationContext context = MigrationContext.builder()
                .taskId(31L)
                .cancelled(true)
                .srcConnSupplier(() -> source)
                .destConnSupplier(() -> target)
                .build();
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        Long migrated = ReflectionTestUtils.invokeMethod(
                executor, "runShard", context, "id", 1L, 100L, 0, 31L);

        assertEquals(10L, migrated);
        verify(mapper, never()).update(any(MigrationShardCkpt.class), any(Wrapper.class));
        verify(source).close();
        verify(target).close();
        assertTrue(context.isCancelled());
    }

    @Test
    void interruptedShardIntervalStopsBeforeTheNextReadAndKeepsTheCheckpoint() throws Exception {
        MigrationShardCkptMapper mapper = mock(MigrationShardCkptMapper.class);
        when(mapper.selectOne(any())).thenReturn(new MigrationShardCkpt());
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);
        Connection target = mock(Connection.class);
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:;DATABASE_TO_LOWER=TRUE");
             Statement statement = source.createStatement()) {
            statement.execute("CREATE TABLE records(id BIGINT PRIMARY KEY)");
            statement.execute("INSERT INTO records VALUES(1), (2)");
            MigrationContext context = MigrationContext.builder()
                    .taskId(38L).srcConnSupplier(() -> source).destConnSupplier(() -> target)
                    .srcDbType("POSTGRESQL").destDbType("POSTGRESQL").srcTable("records")
                    .primaryKeyColumns(Collections.singletonList("id"))
                    .columnMappings(Collections.singletonList(MigrationContext.ColumnMapping.builder()
                            .srcColumnName("id").destColumnName("id").srcJdbcType(Types.BIGINT)
                            .destJdbcType(Types.BIGINT).destTypeName("BIGINT").build()))
                    .readBatchSize(1).batchSize(2).batchIntervalMs(1000).build();
            Thread.currentThread().interrupt();
            try {
                IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
                        ReflectionTestUtils.invokeMethod(executor, "runShard", context, "id", 1L, 2L, 0, 38L));
                assertTrue(failure.getMessage().contains("未观察到源区间耗尽"), failure.getMessage());
                assertTrue(Thread.currentThread().isInterrupted());
                verify(mapper, never()).update(any(), any());
                verify(target, never()).commit();
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void targetConnectionAcquisitionFailureStillClosesTheSourceConnection() throws Exception {
        MigrationShardCkptMapper mapper = mock(MigrationShardCkptMapper.class);
        Connection source = mock(Connection.class);
        MigrationContext context = MigrationContext.builder()
                .taskId(32L)
                .srcConnSupplier(() -> source)
                .destConnSupplier(() -> {
                    throw new IllegalStateException("target pool unavailable");
                })
                .build();
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(
                executor, "runShard", context, "id", 1L, 100L, 0, 32L));

        verify(source).close();
        verify(mapper, never()).selectOne(any());
    }

    @Test
    void interruptClosesPrivateShardConnectionsAndRejectsLateRegistrations() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        Connection late = mock(Connection.class);

        executor.registerShardConnection(33L, source);
        executor.registerShardConnection(33L, target);

        executor.interruptShardConnections(33L);

        verify(source).close();
        verify(target).close();
        SQLException rejected = assertThrows(SQLException.class,
                () -> executor.registerShardConnection(33L, late));
        assertEquals("57014", rejected.getSQLState());
        verify(late).close();
    }

    @Test
    void pauseClosesOnlySourcesAndRejectsLateSourcesWhileTargetsCanFinish() throws Exception {
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        Connection lateSource = mock(Connection.class);
        Connection lateTarget = mock(Connection.class);
        executor.registerShardSourceConnection(330L, source);
        executor.registerShardConnection(330L, target);

        executor.interruptShardSourceConnections(330L);

        verify(source).close();
        verify(target, never()).close();
        SQLException rejected = assertThrows(SQLException.class,
                () -> executor.registerShardSourceConnection(330L, lateSource));
        assertEquals("57014", rejected.getSQLState());
        verify(lateSource).close();
        executor.registerShardConnection(330L, lateTarget);
        verify(lateTarget, never()).close();

        executor.interruptShardConnections(330L);
        verify(target).close();
        verify(lateTarget).close();
    }

    @Test
    void shardBoundsCoverAnUnevenRangeWithoutGaps() {
        long[][] bounds = MigrationExecutor.calculateShardBounds(1L, 8L, 3);

        assertArrayEquals(new long[]{1L, 3L}, bounds[0]);
        assertArrayEquals(new long[]{4L, 6L}, bounds[1]);
        assertArrayEquals(new long[]{7L, 8L}, bounds[2]);
    }

    @Test
    void shardBoundsHandleTheEntireSignedLongRangeWithoutOverflow() {
        long[][] bounds = MigrationExecutor.calculateShardBounds(Long.MIN_VALUE, Long.MAX_VALUE, 4);

        assertArrayEquals(new long[]{Long.MIN_VALUE, -4611686018427387905L}, bounds[0]);
        assertArrayEquals(new long[]{-4611686018427387904L, -1L}, bounds[1]);
        assertArrayEquals(new long[]{0L, 4611686018427387903L}, bounds[2]);
        assertArrayEquals(new long[]{4611686018427387904L, Long.MAX_VALUE}, bounds[3]);
    }

    @Test
    void shardBoundsRejectMoreShardsThanDistinctKeys() {
        assertNull(MigrationExecutor.calculateShardBounds(10L, 11L, 4));
    }

    @Test
    void numericShardKeyUsesExactPhysicalIdentifierBeforeCaseFoldedFallback() {
        MigrationContext context = MigrationContext.builder()
                .primaryKeyColumns(Collections.singletonList("code"))
                .sourceTableMeta(TableMeta.builder()
                        .columns(Arrays.asList(
                                ColumnMeta.builder().columnName("Code")
                                        .originalTypeName("BIGINT").jdbcType(Types.BIGINT).build(),
                                ColumnMeta.builder().columnName("code")
                                        .originalTypeName("VARCHAR").jdbcType(Types.VARCHAR).build()))
                        .build())
                .build();

        assertNull(ReflectionTestUtils.invokeMethod(
                com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()), "findNumericPkColumn", context));
    }

    @Test
    void shardKeyAcceptsOnlyExactIntegersThatFitTheSupportedRange() {
        assertEquals("id", findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("BIGINT").jdbcType(Types.BIGINT).build()));
        assertEquals("id", findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("BIGINT").jdbcType(Types.NUMERIC)
                .precision(19).scale(0).build()));
        assertEquals("id", findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("NUMERIC").jdbcType(Types.NUMERIC)
                .precision(18).scale(0).build()));
        assertEquals("id", findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("DECIMAL").jdbcType(Types.DECIMAL)
                .precision(16).scale(-2).build()));

        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("FLOAT").jdbcType(Types.FLOAT).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("REAL").jdbcType(Types.REAL).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("DOUBLE PRECISION").jdbcType(Types.DOUBLE).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("BIGINT UNSIGNED").jdbcType(Types.BIGINT).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("BIGINT UNSIGNED").jdbcType(Types.NUMERIC)
                .precision(18).scale(0).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("NUMBER").jdbcType(Types.NUMERIC).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("NUMBER").jdbcType(Types.NUMERIC)
                .precision(0).scale(-127).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("NUMERIC").jdbcType(Types.NUMERIC)
                .precision(18).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("DECIMAL").jdbcType(Types.DECIMAL)
                .precision(18).scale(1).build()));
        assertNull(findNumericShardKey(ColumnMeta.builder().columnName("id")
                .originalTypeName("DECIMAL").jdbcType(Types.DECIMAL)
                .precision(17).scale(-2).build()));
    }

    @Test
    void caseInsensitiveShardKeyFallbackReturnsThePhysicalIdentifier() {
        MigrationContext context = MigrationContext.builder()
                .primaryKeyColumns(Collections.singletonList("ORDER"))
                .sourceTableMeta(TableMeta.builder()
                        .columns(Collections.singletonList(ColumnMeta.builder()
                                .columnName("Order").originalTypeName("BIGINT")
                                .jdbcType(Types.BIGINT).build()))
                        .build())
                .build();

        assertEquals("Order", ReflectionTestUtils.invokeMethod(
                com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()), "findNumericPkColumn", context));
    }

    @Test
    void persistedShardsRejectAnUnsafeCurrentPrimaryKeyInsteadOfFallingBack() {
        MigrationShardCkpt checkpoint = new MigrationShardCkpt();
        checkpoint.setTaskId(34L);
        checkpoint.setShardNo(0);
        checkpoint.setLoKey("1");
        checkpoint.setHiKey("100");
        checkpoint.setStatus(1);

        MigrationShardCkptMapper mapper = mock(MigrationShardCkptMapper.class);
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(checkpoint));
        MigrationContext context = MigrationContext.builder()
                .taskId(34L)
                .tableShardParallel(2)
                .primaryKeyColumns(Collections.singletonList("id"))
                .sourceTableMeta(TableMeta.builder()
                        .columns(Collections.singletonList(ColumnMeta.builder()
                                .columnName("id").originalTypeName("DOUBLE")
                                .jdbcType(Types.DOUBLE).build()))
                        .build())
                .build();
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(
                        executor, "tryShardParallel", context, 1_000L, (Object) null));

        assertTrue(error.getMessage().contains("已存在持久分片"));
        verify(mapper).selectList(any());
    }

    @Test
    void persistedShardsRejectCurrentLobClassificationInsteadOfFallingBack() throws Exception {
        MigrationShardCkptMapper mapper = mapperWithPersistedShard(35L);
        MigrationContext context = persistedShardContext(35L, true, true);
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(executor, "tryShardParallel",
                        context, 1_000L, identitySession(false)));

        assertTrue(error.getMessage().contains("LOB"));
        verify(mapper).selectList(any());
    }

    @Test
    void persistedShardsRejectIdentitySingleConnectionRequirementInsteadOfFallingBack() throws Exception {
        MigrationShardCkptMapper mapper = mapperWithPersistedShard(36L);
        MigrationContext context = persistedShardContext(36L, false, true);
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(executor, "tryShardParallel",
                        context, 1_000L, identitySession(true)));

        assertTrue(error.getMessage().contains("IDENTITY_INSERT"));
        verify(mapper).selectList(any());
    }

    @Test
    void persistedShardsRejectMissingConnectionSuppliersInsteadOfFallingBack() throws Exception {
        MigrationShardCkptMapper mapper = mapperWithPersistedShard(37L);
        MigrationContext context = persistedShardContext(37L, false, false);
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(executor, "tryShardParallel",
                        context, 1_000L, identitySession(false)));

        assertTrue(error.getMessage().contains("独立源/目标连接"));
        verify(mapper).selectList(any());
    }

    @Test
    void existingSingleThreadCheckpointCannotSwitchToFullRangeSharding() throws Exception {
        MigrationShardCkptMapper mapper = mock(MigrationShardCkptMapper.class);
        when(mapper.selectList(any())).thenReturn(Collections.emptyList());
        MigrationContext context = persistedShardContext(38L, false, true);
        context.setMigratedRows(250L);
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);
        ReflectionTestUtils.setField(executor, "largeTableThreshold", 1L);

        Boolean sharded = ReflectionTestUtils.invokeMethod(executor, "tryShardParallel",
                context, 1_000L, identitySession(false));

        assertEquals(Boolean.FALSE, sharded);
        verify(mapper).selectList(any());
        verify(mapper, never()).insert(any(MigrationShardCkpt.class));
    }

    @Test
    void ambiguousCaseFoldedShardKeyIsRejected() {
        MigrationContext context = MigrationContext.builder()
                .primaryKeyColumns(Collections.singletonList("CODE"))
                .sourceTableMeta(TableMeta.builder()
                        .columns(Arrays.asList(
                                ColumnMeta.builder().columnName("Code")
                                        .originalTypeName("BIGINT").jdbcType(Types.BIGINT).build(),
                                ColumnMeta.builder().columnName("code")
                                        .originalTypeName("BIGINT").jdbcType(Types.BIGINT).build()))
                        .build())
                .build();

        assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(
                com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()), "findNumericPkColumn", context));
    }

    @Test
    void persistedShardResumeRejectsATruncatedTargetEvenWithIgnoreDuplicate() throws Exception {
        long taskId = 39L;
        MigrationShardCkptMapper mapper = mapperWithProgressedShards(taskId);
        MigrationContext context = progressedShardContext(taskId, true);
        Statement statement = mock(Statement.class);
        ResultSet rows = mock(ResultSet.class);
        when(context.getTargetConnection().createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT COUNT(*) FROM \"orders_copy\"")).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getLong(1)).thenReturn(0L);
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(executor, "tryShardParallel",
                        context, 1_000L, identitySession(false)));

        assertTrue(error.getMessage().contains("分片累计=25"), error.getMessage());
        assertTrue(error.getMessage().contains("ignore_dup=true"), error.getMessage());
        verify(mapper, never()).update(any(MigrationShardCkpt.class), any(Wrapper.class));
    }

    @Test
    void persistedShardResumeRejectsUnknownTargetCount() throws Exception {
        long taskId = 40L;
        MigrationShardCkptMapper mapper = mapperWithProgressedShards(taskId);
        MigrationContext context = progressedShardContext(taskId, false);
        when(context.getTargetConnection().createStatement())
                .thenThrow(new SQLException("count timed out", "57014"));
        MigrationExecutor executor = com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor());
        ReflectionTestUtils.setField(executor, "shardCkptMapper", mapper);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(executor, "tryShardParallel",
                        context, 1_000L, identitySession(false)));

        assertTrue(error.getMessage().contains("无法确认目标表当前行数"), error.getMessage());
        assertTrue(error.getMessage().contains("已保留原断点"), error.getMessage());
        verify(mapper, never()).update(any(MigrationShardCkpt.class), any(Wrapper.class));
    }

    private String findNumericShardKey(ColumnMeta column) {
        MigrationContext context = MigrationContext.builder()
                .primaryKeyColumns(Collections.singletonList("id"))
                .sourceTableMeta(TableMeta.builder()
                        .columns(Collections.singletonList(column))
                        .build())
                .build();
        return ReflectionTestUtils.invokeMethod(
                com.sqlmanager.config.TestExecutionGate.wire(new MigrationExecutor()), "findNumericPkColumn", context);
    }

    private MigrationShardCkptMapper mapperWithPersistedShard(long taskId) {
        MigrationShardCkpt checkpoint = new MigrationShardCkpt();
        checkpoint.setTaskId(taskId);
        checkpoint.setShardNo(0);
        checkpoint.setLoKey("1");
        checkpoint.setHiKey("100");
        checkpoint.setStatus(1);
        MigrationShardCkptMapper mapper = mock(MigrationShardCkptMapper.class);
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(checkpoint));
        return mapper;
    }

    private MigrationShardCkptMapper mapperWithProgressedShards(long taskId) {
        MigrationShardCkpt first = new MigrationShardCkpt();
        first.setTaskId(taskId);
        first.setShardNo(0);
        first.setLoKey("1");
        first.setHiKey("100");
        first.setLastPkValue("10");
        first.setMigratedRows(10L);
        first.setStatus(1);
        MigrationShardCkpt second = new MigrationShardCkpt();
        second.setTaskId(taskId);
        second.setShardNo(1);
        second.setLoKey("101");
        second.setHiKey("200");
        second.setLastPkValue("115");
        second.setMigratedRows(15L);
        second.setStatus(1);
        MigrationShardCkptMapper mapper = mock(MigrationShardCkptMapper.class);
        when(mapper.selectList(any())).thenReturn(Arrays.asList(first, second));
        return mapper;
    }

    private MigrationContext progressedShardContext(long taskId, boolean ignoreDuplicate) {
        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        return MigrationContext.builder()
                .taskId(taskId)
                .tableShardParallel(2)
                .srcDbType("MYSQL")
                .destDbType("H2")
                .destTable("orders_copy")
                .targetConnection(target)
                .ignoreDup(ignoreDuplicate)
                .primaryKeyColumns(Collections.singletonList("id"))
                .sourceTableMeta(TableMeta.builder()
                        .columns(Collections.singletonList(ColumnMeta.builder()
                                .columnName("id").originalTypeName("BIGINT")
                                .jdbcType(Types.BIGINT).build()))
                        .build())
                .srcConnSupplier(() -> source)
                .destConnSupplier(() -> target)
                .build();
    }

    private MigrationContext persistedShardContext(long taskId, boolean lobTable,
                                                     boolean withSuppliers) {
        MigrationContext.MigrationContextBuilder builder = MigrationContext.builder()
                .taskId(taskId)
                .tableShardParallel(2)
                .lobTable(lobTable)
                .primaryKeyColumns(Collections.singletonList("id"))
                .sourceTableMeta(TableMeta.builder()
                        .columns(Collections.singletonList(ColumnMeta.builder()
                                .columnName("id").originalTypeName("BIGINT")
                                .jdbcType(Types.BIGINT).build()))
                        .build());
        if (withSuppliers) {
            builder.srcConnSupplier(() -> mock(Connection.class))
                    .destConnSupplier(() -> mock(Connection.class));
        }
        return builder.build();
    }

    private IdentityColumnSupport.Session identitySession(boolean enabled) throws Exception {
        // 会话现在保存身份列目标表名（null 表示未开启），而不是布尔开关
        java.lang.reflect.Constructor<IdentityColumnSupport.Session> constructor =
                IdentityColumnSupport.Session.class.getDeclaredConstructor(String.class, java.util.List.class);
        constructor.setAccessible(true);
        return constructor.newInstance(enabled ? "\"APP\".\"ORDERS\"" : null, Collections.emptyList());
    }
}
