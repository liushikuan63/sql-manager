package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.ddl.DamengDDLGenerator;
import com.sqlmanager.engine.ddl.MySQLDDLGenerator;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.TypeExpressionParser;
import com.sqlmanager.engine.typemapping.TypeMappingEngineImpl;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.TypeMappingMapper;
import com.sqlmanager.service.TargetTablePlanner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.Types;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProjectControllerPreviewDDLTest {

    private ProjectController controller;
    private DataSourceMapper dataSourceMapper;
    private JdbcConnectionFactory connectionFactory;
    private MetadataExtractor extractor;
    private DDLGeneratorFactory ddlGeneratorFactory;
    private Connection connection;
    private TableMeta sourceTable;

    @BeforeEach
    void setUp() throws Exception {
        dataSourceMapper = mock(DataSourceMapper.class);
        connectionFactory = mock(JdbcConnectionFactory.class);
        MetadataExtractorFactory extractorFactory = mock(MetadataExtractorFactory.class);
        extractor = mock(MetadataExtractor.class);
        ddlGeneratorFactory = mock(DDLGeneratorFactory.class);
        connection = mock(Connection.class);

        DataSource source = dataSource(1L, "POSTGRESQL");
        DataSource target = dataSource(2L, "MYSQL");
        when(dataSourceMapper.selectById(1L)).thenReturn(source);
        when(dataSourceMapper.selectById(2L)).thenReturn(target);
        when(connectionFactory.getConnection(source)).thenReturn(connection);
        when(extractorFactory.getExtractor("POSTGRESQL")).thenReturn(extractor);
        when(ddlGeneratorFactory.isSupported("MYSQL")).thenReturn(true);
        when(ddlGeneratorFactory.getGenerator("MYSQL")).thenReturn(new MySQLDDLGenerator());

        sourceTable = TableMeta.builder()
                .schemaName("public")
                .tableName("events")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("id")
                        .originalTypeName("int4")
                        .jdbcType(Types.INTEGER)
                        .nullable(false)
                        .autoIncrement(true)
                        .ordinalPosition(1)
                        .build()))
                .build();
        when(extractor.extractFullTable(connection, "public", "events")).thenReturn(sourceTable);

        controller = new ProjectController();
        ReflectionTestUtils.setField(controller, "dataSourceMapper", dataSourceMapper);
        ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connectionFactory);
        ReflectionTestUtils.setField(controller, "metadataExtractorFactory", extractorFactory);
        ReflectionTestUtils.setField(controller, "ddlGeneratorFactory", ddlGeneratorFactory);
        ReflectionTestUtils.setField(controller, "targetTablePlanner", planner());
    }

    @Test
    void previewUsesDedicatedExtractorSharedPlannerAndTargetDialectGenerator() {
        Map<String, Object> params = new HashMap<>();
        params.put("sourceId", 1L);
        params.put("destSourceId", 2L);
        params.put("tableName", "events");
        params.put("sourceSchema", "public");
        params.put("destSchema", "archive");
        params.put("destTable", "events_copy");

        Result<?> result = controller.previewDDL(params);

        assertEquals(0, result.getCode());
        String ddl = String.valueOf(result.getData());
        assertTrue(ddl.contains("CREATE TABLE `archive`.`events_copy`"));
        assertTrue(ddl.contains("`id` INT AUTO_INCREMENT NOT NULL"));
        verify(extractor).extractFullTable(connection, "public", "events");
        verify(ddlGeneratorFactory).getGenerator("MYSQL");
    }

    @Test
    void previewRejectsTargetsWithoutADdlGenerator() {
        DataSource unsupported = dataSource(3L, "ORACLE");
        when(dataSourceMapper.selectById(3L)).thenReturn(unsupported);
        Map<String, Object> params = new HashMap<>();
        params.put("sourceId", 1L);
        params.put("destSourceId", 3L);
        params.put("tableName", "events");

        Result<?> result = controller.previewDDL(params);

        assertEquals(422, result.getCode());
        assertTrue(result.getMessage().contains("当前不支持生成 ORACLE"));
        assertEquals("preview.destination.unsupported", result.getMessageKey());
    }

    @Test
    void previewGeneratesDamengDdlThroughTheSharedPlannerAndGenerator() {
        DataSource dameng = dataSource(4L, "DAMENG");
        when(dataSourceMapper.selectById(4L)).thenReturn(dameng);
        when(ddlGeneratorFactory.isSupported("DAMENG")).thenReturn(true);
        when(ddlGeneratorFactory.getGenerator("DAMENG")).thenReturn(new DamengDDLGenerator());
        Map<String, Object> params = new HashMap<>();
        params.put("sourceId", 1L);
        params.put("destSourceId", 4L);
        params.put("tableName", "events");
        params.put("sourceSchema", "public");
        params.put("destSchema", "APP");
        params.put("destTable", "EVENTS");

        Result<?> result = controller.previewDDL(params);

        assertEquals(0, result.getCode());
        String ddl = String.valueOf(result.getData());
        assertTrue(ddl.contains("CREATE TABLE \"APP\".\"EVENTS\""));
        // 源 int4 自增列在达梦目标上生成为整数 + IDENTITY(1,1)
        assertTrue(ddl.contains("\"id\" INT NOT NULL IDENTITY(1,1)"));
        verify(ddlGeneratorFactory).getGenerator("DAMENG");
    }

    private TargetTablePlanner planner() {
        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.emptyList());
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        TargetTablePlanner planner = new TargetTablePlanner();
        ReflectionTestUtils.setField(planner, "typeMappingEngine", engine);
        return planner;
    }

    private DataSource dataSource(Long id, String dbType) {
        DataSource dataSource = new DataSource();
        dataSource.setId(id);
        dataSource.setDbType(dbType);
        return dataSource;
    }
}
