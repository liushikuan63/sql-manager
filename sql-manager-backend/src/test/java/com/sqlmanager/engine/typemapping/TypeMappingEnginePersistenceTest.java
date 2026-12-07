package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.entity.TypeMapping;
import com.sqlmanager.mapper.TypeMappingMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TypeMappingEnginePersistenceTest {

    @Test
    void customRuleOverridesBuiltInRuleAtTheSamePriority() {
        TypeMapping custom = new TypeMapping();
        custom.setId(42L);
        custom.setSrcDbType("MYSQL");
        custom.setDestDbType("POSTGRESQL");
        custom.setSrcType("INT");
        custom.setDestType("BIGINT");
        custom.setPriority(100);
        custom.setIsSystem(0);

        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.singletonList(custom));
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        TypeMatchResult result = engine.mapType("MYSQL", "POSTGRESQL",
                ColumnMeta.builder().originalTypeName("INT").build());

        assertEquals("BIGINT", result.getDestType());
        assertEquals(Long.valueOf(42L), result.getMatchedRuleId());

        List<TypeRuleSnapshot> matchingRules = engine.getRuleSnapshot().stream()
                .filter(rule -> "MYSQL".equals(rule.getSrcDbType()))
                .filter(rule -> "POSTGRESQL".equals(rule.getDestDbType()))
                .filter(rule -> "INT".equals(rule.getSrcType()))
                .collect(java.util.stream.Collectors.toList());
        assertEquals(Long.valueOf(42L), matchingRules.get(0).getId());
        assertFalse(matchingRules.get(0).isSystem());
        assertTrue(matchingRules.get(1).isSystem());
    }

    @Test
    void persistedSystemDisplayRowsCannotOverrideTheRuntimeCatalog() {
        TypeMapping staleSystemRule = new TypeMapping();
        staleSystemRule.setId(9L);
        staleSystemRule.setSrcDbType("MYSQL");
        staleSystemRule.setDestDbType("POSTGRESQL");
        staleSystemRule.setSrcType("INT");
        staleSystemRule.setDestType("TEXT");
        staleSystemRule.setPriority(100);
        staleSystemRule.setIsSystem(1);

        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.singletonList(staleSystemRule));
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        TypeMatchResult result = engine.mapType("MYSQL", "POSTGRESQL",
                ColumnMeta.builder().originalTypeName("INT").build());

        assertEquals("INTEGER", result.getDestType());
        assertFalse(engine.getRuleSnapshot().stream()
                .anyMatch(rule -> Long.valueOf(9L).equals(rule.getId())));
    }

    @Test
    void invalidPersistedDestinationTypeCannotEnterTheRuntimeCatalog() {
        TypeMapping unsafe = new TypeMapping();
        unsafe.setId(77L);
        unsafe.setSrcDbType("MYSQL");
        unsafe.setDestDbType("POSTGRESQL");
        unsafe.setSrcType("INT");
        unsafe.setDestType("INTEGER); DROP TABLE t_user;--");
        unsafe.setPriority(500);
        unsafe.setIsSystem(0);

        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.singletonList(unsafe));
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        TypeMatchResult result = engine.mapType("MYSQL", "POSTGRESQL",
                ColumnMeta.builder().originalTypeName("INT").build());

        assertEquals("INTEGER", result.getDestType());
    }

    @Test
    void reloadKeepsThePreviousSnapshotVisibleUntilTheNewOneIsComplete() throws Exception {
        TypeMapping custom = new TypeMapping();
        custom.setId(42L);
        custom.setSrcDbType("MYSQL");
        custom.setDestDbType("POSTGRESQL");
        custom.setSrcType("INT");
        custom.setDestType("BIGINT");
        custom.setPriority(100);
        custom.setIsSystem(0);

        CountDownLatch reloadEnteredPersistentLoad = new CountDownLatch(1);
        CountDownLatch continueReload = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenAnswer(invocation -> {
            if (loads.incrementAndGet() == 1) {
                return Collections.singletonList(custom);
            }
            reloadEnteredPersistentLoad.countDown();
            assertTrue(continueReload.await(5, TimeUnit.SECONDS));
            return Collections.singletonList(custom);
        });

        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> reload = executor.submit(engine::reloadRules);
        try {
            assertTrue(reloadEnteredPersistentLoad.await(5, TimeUnit.SECONDS));

            TypeMatchResult duringReload = engine.mapType("MYSQL", "POSTGRESQL",
                    ColumnMeta.builder().originalTypeName("INT").build());
            assertEquals("BIGINT", duringReload.getDestType());
            assertTrue(engine.getRuleSnapshot().stream()
                    .anyMatch(rule -> Long.valueOf(42L).equals(rule.getId())));
        } finally {
            continueReload.countDown();
            reload.get(5, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
    }

    @Test
    void exposedCatalogIsAnImmutableDeepSnapshot() {
        TypeMapping first = customRule(41L, "BIGINT");
        TypeMapping second = customRule(42L, "NUMERIC(20,0)");
        AtomicReference<List<TypeMapping>> persisted = new AtomicReference<>(Collections.singletonList(first));

        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenAnswer(invocation -> persisted.get());
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        List<TypeRuleSnapshot> firstSnapshot = engine.getRuleSnapshot();
        assertThrows(UnsupportedOperationException.class, () -> firstSnapshot.clear());
        assertTrue(firstSnapshot.stream().anyMatch(rule -> Long.valueOf(41L).equals(rule.getId())));

        persisted.set(Collections.singletonList(second));
        engine.reloadRules();

        assertTrue(firstSnapshot.stream().anyMatch(rule -> Long.valueOf(41L).equals(rule.getId())));
        assertFalse(firstSnapshot.stream().anyMatch(rule -> Long.valueOf(42L).equals(rule.getId())));
        assertTrue(engine.getRuleSnapshot().stream()
                .anyMatch(rule -> Long.valueOf(42L).equals(rule.getId())));
    }

    @Test
    void legacyDriverSpecificCustomRulesStillMatchAfterSourceNormalization() {
        TypeMapping pgAlias = mapping(51L, "POSTGRESQL", "MYSQL", "int4", "BIGINT", 400);
        TypeMapping mysqlDisplayWidth = mapping(
                52L, "MYSQL", "POSTGRESQL", "tinyint(1)", "BOOLEAN", 400);
        TypeMapping sqlServerRowVersion = mapping(
                53L, "SQLSERVER", "MYSQL", "timestamp", "VARBINARY(8)", 400);

        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Arrays.asList(
                pgAlias, mysqlDisplayWidth, sqlServerRowVersion));
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        assertEquals(Long.valueOf(51L), engine.mapType("POSTGRESQL", "MYSQL",
                ColumnMeta.builder().originalTypeName("int4").jdbcType(java.sql.Types.INTEGER).build())
                .getMatchedRuleId());
        assertEquals(Long.valueOf(52L), engine.mapType("MYSQL", "POSTGRESQL",
                ColumnMeta.builder().originalTypeName("tinyint(1)").jdbcType(java.sql.Types.TINYINT).build())
                .getMatchedRuleId());
        assertEquals(Long.valueOf(53L), engine.mapType("SQLSERVER", "MYSQL",
                ColumnMeta.builder().originalTypeName("timestamp").jdbcType(java.sql.Types.BINARY).build())
                .getMatchedRuleId());
    }

    @Test
    void explicitCustomSqlServerUnicodeLengthIsNotSilentlyExpanded() {
        TypeMapping custom = mapping(
                61L, "MYSQL", "SQLSERVER", "VARCHAR(n)", "NVARCHAR(n)", 400);
        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.singletonList(custom));
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        TypeMatchResult result = engine.mapType("MYSQL", "SQLSERVER",
                ColumnMeta.builder()
                        .originalTypeName("varchar(64)")
                        .jdbcType(java.sql.Types.VARCHAR)
                        .charMaxLength(64)
                        .build());

        assertEquals("NVARCHAR(64)", result.getDestType());
        assertEquals(Long.valueOf(61L), result.getMatchedRuleId());
    }

    private TypeMapping customRule(long id, String destinationType) {
        return mapping(id, "MYSQL", "POSTGRESQL", "INT", destinationType, 100);
    }

    private TypeMapping mapping(long id, String sourceDatabase, String destinationDatabase,
                                String sourceType, String destinationType, int priority) {
        TypeMapping mapping = new TypeMapping();
        mapping.setId(id);
        mapping.setSrcDbType(sourceDatabase);
        mapping.setDestDbType(destinationDatabase);
        mapping.setSrcType(sourceType);
        mapping.setDestType(destinationType);
        mapping.setPriority(priority);
        mapping.setIsSystem(0);
        return mapping;
    }
}
