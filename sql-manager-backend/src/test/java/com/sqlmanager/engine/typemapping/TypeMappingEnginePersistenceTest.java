package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.entity.TypeMapping;
import com.sqlmanager.mapper.TypeMappingMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        } finally {
            continueReload.countDown();
            reload.get(5, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
    }
}
