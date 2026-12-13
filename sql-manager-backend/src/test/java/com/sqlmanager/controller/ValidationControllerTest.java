package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.ValidationReportMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ValidationControllerTest {

    private ValidationController controller;
    private ValidationReportMapper mapper;

    @BeforeEach
    void setUp() {
        controller = new ValidationController();
        mapper = mock(ValidationReportMapper.class);
        ReflectionTestUtils.setField(controller, "reportMapper", mapper);
        com.sqlmanager.service.validation.ValidationJobService jobs = new com.sqlmanager.service.validation.ValidationJobService();
        ReflectionTestUtils.setField(jobs, "json", new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        ReflectionTestUtils.setField(controller, "jobs", jobs);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 99})
    void unsupportedRepairNeverClaimsSubmissionOrChangesTheReport(int reportResult) {
        assertUnsupportedRepair(reportResult);
    }

    @Test
    void reportWithoutAConclusionCannotPretendToSubmitRepair() {
        assertUnsupportedRepair(null);
    }

    @Test
    void missingReportStillReturnsNotFound() {
        Result<?> result = controller.repair(7L);

        assertEquals(404, result.getCode());
        assertNull(result.getData());
        verify(mapper).selectById(7L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void matchingReportStillRejectsUnnecessaryRepair() {
        ValidationReport report = new ValidationReport();
        report.setId(7L);
        report.setResult(1);
        when(mapper.selectById(7L)).thenReturn(report);

        Result<?> result = controller.repair(7L);

        assertEquals(400, result.getCode());
        assertNull(result.getData());
        verify(mapper).selectById(7L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void latestReportReturnsNewFailureWhenReportsHaveTheSameTimestamp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:validation-report-order-" + UUID.randomUUID(), "sa", "");
        // Keep this isolated database alive while real mapper sessions use it.
        try (Connection schemaConnection = dataSource.getConnection()) {
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"))
                    .populate(schemaConnection);
            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(dataSource);
            factoryBean.setConfiguration(configuration);
            SqlSessionFactory factory = factoryBean.getObject();
            factory.getConfiguration().addMapper(ValidationReportMapper.class);

            try (SqlSession session = factory.openSession(true)) {
                ValidationReportMapper persistentMapper = session.getMapper(ValidationReportMapper.class);
                LocalDateTime sameSecond = LocalDateTime.of(2026, 10, 31, 10, 0, 0);
                ValidationReport matching = persistedReport(1, sameSecond);
                matching.setSrcCount(0L);
                matching.setDestCount(0L);
                matching.setDiffCount(0L);
                assertEquals(1, persistentMapper.insert(matching));
                ValidationReport failed = persistedReport(3, sameSecond);
                assertEquals(1, persistentMapper.insert(failed));
                ReflectionTestUtils.setField(controller, "reportMapper", persistentMapper);

                Result<?> response = controller.getReport(11L);
                com.sqlmanager.service.validation.ValidationReportView data =
                        (com.sqlmanager.service.validation.ValidationReportView) response.getData();

                assertEquals(0, response.getCode());
                assertEquals(failed.getId(), data.getId());
                assertEquals(Integer.valueOf(3), data.getResult());
                assertNull(data.getSrcCount());
                assertNull(data.getDestCount());
                assertNull(data.getDiffCount());
            }
        }
    }

    private ValidationReport persistedReport(int result, LocalDateTime createTime) {
        ValidationReport report = new ValidationReport();
        report.setTaskId(11L);
        report.setCheckType(1);
        report.setResult(result);
        report.setDurationMs(12L);
        report.setCreateTime(createTime);
        return report;
    }

    private void assertUnsupportedRepair(Integer reportResult) {
        ValidationReport report = new ValidationReport();
        report.setId(7L);
        report.setTaskId(11L);
        report.setResult(reportResult);
        when(mapper.selectById(7L)).thenReturn(report);

        Result<?> result = controller.repair(7L);

        assertEquals(501, result.getCode());
        assertEquals("validation.repairUnsupported", result.getMessageKey());
        assertNull(result.getData());
        assertEquals(reportResult, report.getResult());
        verify(mapper).selectById(7L);
        verifyNoMoreInteractions(mapper);
    }
}
