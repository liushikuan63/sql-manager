package com.sqlmanager.controller;

import com.sqlmanager.common.security.DataSourceCredentialResolver;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** S1 safety barrier: old datasource edit/copy paths must not write the legacy column after pointer activation. */
class DataSourceControllerCredentialPointerTest {

    @Test
    void versionedDatasourceCannotUseTransientCredentialTestRoute() {
        DataSourceController controller = controllerWithVersionedSource(44L);
        DataSourceMapper mapper = versionedMapper(44L);
        ReflectionTestUtils.setField(controller, "dataSourceMapper", mapper);
        DataSource request = source(44L);
        request.setPassword("attacker-supplied-transient-secret");

        com.sqlmanager.common.result.Result<?> result = controller.testConnection(request);

        assertEquals(409, result.getCode());
        verify(mapper, never()).insert(any());
    }

    @Test
    void versionedDatasourceCannotBeCopiedThroughLegacyColumnPath() {
        DataSourceController controller = controllerWithVersionedSource(42L);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "passwordCipher",
                mock(com.sqlmanager.common.security.DataSourcePasswordCipher.class));
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "dataSourceMapper",
                versionedMapper(42L));

        com.sqlmanager.common.result.Result<?> result = controller.copySource(42L, 9L);

        assertEquals(409, result.getCode());
        verify(versionedMapperRef(controller), never()).insert(any());
    }

    private DataSourceMapper versionedMapperRef(DataSourceController controller) {
        return (DataSourceMapper) org.springframework.test.util.ReflectionTestUtils.getField(controller, "dataSourceMapper");
    }

    private DataSourceMapper versionedMapper(Long id) {
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        when(mapper.selectById(id)).thenReturn(source(id));
        return mapper;
    }

    @Test
    void versionedDatasourceMetadataAndConnectionTestsFailClosed() {
        DataSourceController controller = controllerWithVersionedSource(43L);
        DataSourceMapper mapper = versionedMapper(43L);
        ReflectionTestUtils.setField(controller, "dataSourceMapper", mapper);

        assertEquals(409, controller.getSchemas(43L).getCode());
        assertEquals(409, controller.getTables(43L, null).getCode());
        assertEquals(409, controller.testConnectionById(43L).getCode());
        assertEquals(409, controller.getColumns(43L, "schema", "table").getCode());
        assertEquals(409, controller.getTimeFields(43L, "schema", "table").getCode());
        verify(mapper, never()).selectActiveByName(any());
    }

    @Test
    void versionedDatasourcePasswordUpdateFailsBeforeLegacyColumnWrite() {
        DataSourceController controller = controllerWithVersionedSource(41L);
        DataSource request = source(41L);
        request.setPassword("replacement-secret");

        com.sqlmanager.common.result.Result<?> result = controller.updateLockedForTest(41L, source(41L), request);

        assertEquals(409, result.getCode());
        verify(controllerMapper(controller), never()).updateById(any());
    }

    private DataSourceController controllerWithVersionedSource(Long id) {
        DataSourceController controller = new DataSourceController();
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        DataSourceCredentialResolver resolver = mock(DataSourceCredentialResolver.class);
        when(resolver.isVersioned(id)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "dataSourceMapper", mapper);
        ReflectionTestUtils.setField(controller, "credentialResolver", resolver);
        return controller;
    }

    private DataSourceMapper controllerMapper(DataSourceController controller) {
        return (DataSourceMapper) ReflectionTestUtils.getField(controller, "dataSourceMapper");
    }

    private static DataSource source(Long id) {
        DataSource source = new DataSource();
        source.setId(id);
        source.setName("test-source");
        source.setDbType("MYSQL");
        source.setHost("localhost");
        source.setPort(3306);
        source.setDbName("test");
        source.setUsername("user");
        source.setPassword("v1:encrypted");
        source.setCharset("utf8mb4");
        return source;
    }
}
