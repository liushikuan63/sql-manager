package com.sqlmanager.service.validation;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.PostgreSQLMetadataExtractor;
import com.sqlmanager.engine.validation.*;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.*;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public final class ValidationServiceTestSupport {
    private ValidationServiceTestSupport() { }

    public static ValidationJobService wire(MigrationTaskMapper tasks, MigrationProjectMapper projects,
                                             DataSourceMapper sources, ValidationReportMapper reports,
                                             JdbcConnectionFactory connections) {
        if (TableInfoHelper.getTableInfo(ValidationReport.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "validation-jobs-test"), ValidationReport.class);
        }
        ValidationJobService service = com.sqlmanager.config.TestExecutionGate.wire(new ValidationJobService());
        ReflectionTestUtils.setField(service, "taskMapper", tasks);
        ReflectionTestUtils.setField(service, "projectMapper", projects);
        ReflectionTestUtils.setField(service, "sourceMapper", sources);
        ReflectionTestUtils.setField(service, "reportMapper", reports);
        ReflectionTestUtils.setField(service, "connections", connections);
        ReflectionTestUtils.setField(service, "json", new ObjectMapper().findAndRegisterModules());
        ReflectionTestUtils.setField(service, "rowCount", new RowCountValidator());
        ReflectionTestUtils.setField(service, "keySet", new PrimaryKeyHashValidator());
        ReflectionTestUtils.setField(service, "sample", new SamplingValidator());
        MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
        when(metadata.getExtractor(anyString())).thenReturn(new PostgreSQLMetadataExtractor());
        ReflectionTestUtils.setField(service, "metadata", metadata);
        return service;
    }
}
