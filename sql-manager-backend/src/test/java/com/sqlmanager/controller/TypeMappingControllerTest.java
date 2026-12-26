package com.sqlmanager.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeRuleSnapshot;
import com.sqlmanager.entity.TypeMapping;
import com.sqlmanager.mapper.TypeMappingMapper;
import com.sqlmanager.service.audit.OperationEventService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TypeMappingControllerTest {

    private TypeMappingController controller;
    private TypeMappingEngine engine;
    private TypeMappingMapper mapper;

    @BeforeEach
    void setUp() {
        engine = mock(TypeMappingEngine.class);
        mapper = mock(TypeMappingMapper.class);
        controller = new TypeMappingController();
        ReflectionTestUtils.setField(controller, "typeMappingEngine", engine);
        ReflectionTestUtils.setField(controller, "typeMappingMapper", mapper);
        ReflectionTestUtils.setField(controller, "audit", mock(OperationEventService.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listFiltersAndPaginatesTheEffectiveRuntimeCatalog() {
        when(engine.getRuleSnapshot()).thenReturn(Arrays.asList(
                rule(42L, "MYSQL", "POSTGRESQL", "INT", "BIGINT", 100, false),
                rule(null, "MYSQL", "POSTGRESQL", "INT", "INTEGER", 100, true),
                rule(null, "MYSQL", "SQLSERVER", "INT", "INT", 100, true),
                rule(null, "ORACLE", "POSTGRESQL", "DATE", "TIMESTAMP", 300, true)));

        Result<?> result = controller.list(" mysql ", "postgresql", 2, 1);

        assertEquals(0, result.getCode());
        Page<TypeMapping> page = (Page<TypeMapping>) result.getData();
        assertEquals(2L, page.getTotal());
        assertEquals(2L, page.getCurrent());
        assertEquals(1L, page.getSize());
        assertEquals(1, page.getRecords().size());
        TypeMapping record = page.getRecords().get(0);
        assertNull(record.getId());
        assertEquals("INTEGER", record.getDestType());
        assertEquals(Integer.valueOf(1), record.getIsSystem());
        verifyNoInteractions(mapper);
    }

    @Test
    void createUsesAnOverrideCapableDefaultPriorityWhenClientOmitsIt() {
        TypeMapping mapping = new TypeMapping();
        mapping.setSrcDbType("MYSQL");
        mapping.setDestDbType("SQLSERVER");
        mapping.setSrcType("VARCHAR(n)");
        mapping.setDestType("NVARCHAR(n)");

        when(mapper.insert(mapping)).thenAnswer(invocation -> {
            mapping.setId(42L);
            return 1;
        });
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(
                new DriverManagerDataSource("jdbc:h2:mem:")));
        Result<?> result = transaction.execute(status -> controller.create(mapping, 1L));

        assertEquals(0, result.getCode());
        ArgumentCaptor<TypeMapping> saved = ArgumentCaptor.forClass(TypeMapping.class);
        verify(mapper).insert(saved.capture());
        assertEquals(Integer.valueOf(400), saved.getValue().getPriority());
        assertEquals(Integer.valueOf(0), saved.getValue().getIsSystem());
        verify(engine).reloadRules();
    }

    @Test
    void createRejectsDialectInvalidTypeEvenAtOverridePriority() {
        String[][] invalidDestinations = {
                {"SQLSERVER", "FLOAT(54)"},
                {"SQLSERVER", "TIME(8)"},
                {"SQLSERVER", "INT NOT NULL UNIQUE"},
                {"SQLSERVER", "INT GENERATED ALWAYS AS IDENTITY"},
                {"MYSQL", "INT AUTO_INCREMENT"},
                {"POSTGRESQL", "TIMESTAMP(7) WITH TIME ZONE"},
                {"HIGHGO", "TIME(7)"},
                {"MYSQL", "BOGUS(n)"},
                {"MYSQL", "VARCHAR2(n)"},
                {"POSTGRESQL", "NVARCHAR(n)"},
                {"SQLSERVER", "JSONB"},
                {"ORACLE", "BYTEA"},
                {"DB2", "VARCHAR(n)"}
        };

        for (String[] invalidDestination : invalidDestinations) {
            TypeMapping mapping = new TypeMapping();
            mapping.setSrcDbType("MYSQL");
            mapping.setDestDbType(invalidDestination[0]);
            mapping.setSrcType("VARCHAR(n)");
            mapping.setDestType(invalidDestination[1]);
            mapping.setPriority(400);

            Result<?> result = controller.create(mapping, 1L);

            assertEquals(400, result.getCode(), invalidDestination[1] + " should not be persisted");
        }
        verifyNoInteractions(mapper, engine);
    }

    @Test
    @SuppressWarnings("unchecked")
    void directionSummaryAggregatesRuleCountsPerDatabasePair() {
        when(engine.getRuleSnapshot()).thenReturn(Arrays.asList(
                rule(null, "mysql", "POSTGRESQL", "INT", "INTEGER", 100, true),
                rule(null, "MYSQL", "postgresql", "VARCHAR(n)", "VARCHAR(n)", 200, true),
                rule(null, "ORACLE", "DAMENG", "DATE", "TIMESTAMP", 300, true),
                rule(null, null, "DAMENG", "DATE", "TIMESTAMP", 300, true)));

        Result<?> result = controller.directionSummary();

        assertEquals(0, result.getCode());
        java.util.List<java.util.Map<String, Object>> directions =
                (java.util.List<java.util.Map<String, Object>>) result.getData();
        assertEquals(2, directions.size());
        assertEquals("MYSQL", directions.get(0).get("srcDbType"));
        assertEquals("POSTGRESQL", directions.get(0).get("destDbType"));
        assertEquals(2, directions.get(0).get("ruleCount"));
        assertEquals("ORACLE", directions.get(1).get("srcDbType"));
        assertEquals("DAMENG", directions.get(1).get("destDbType"));
        assertEquals(1, directions.get(1).get("ruleCount"));
    }

    private TypeRuleSnapshot rule(Long id, String sourceDatabase, String destinationDatabase,
                                  String sourceType, String destinationType, int priority,
                                  boolean system) {
        return new TypeRuleSnapshot(id, sourceDatabase, destinationDatabase, sourceType,
                destinationType, priority, system);
    }
}
