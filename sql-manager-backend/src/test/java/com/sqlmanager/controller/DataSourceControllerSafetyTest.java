package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.service.validation.ValidationRepairException;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataSourceControllerSafetyTest {

    @Test
    void unresolvedRepairRejectsSourceUpdateBeforeCredentialsOrIdentityChange() {
        DataSourceMapper sources = mock(DataSourceMapper.class);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        ValidationRepairGuard repairs = mock(ValidationRepairGuard.class);
        when(sources.selectActiveByIdForUpdate(7L)).thenReturn(source("Primary", "db.internal", "v1:ciphertext", "utf8mb4"));
        doThrow(new ValidationRepairException(409, "protected")).when(repairs).assertDataSourceSafe(7L);
        DataSourceController controller = controller(sources, projects, cipher);
        ReflectionTestUtils.setField(controller, "repairGuard", repairs);

        ValidationRepairException rejected = assertThrows(ValidationRepairException.class,
                () -> controller.update(7L, source("Renamed", "new-db.internal", "******", null)));

        assertEquals(409, rejected.getStatus());
        verify(sources, never()).updateById(any(DataSource.class));
        verify(cipher, never()).encrypt(any());
    }

    @Test
    void repairLookupFailureRejectsSourceDeletionEvenWhenNoLiveProjectReferencesRemain() {
        DataSourceMapper sources = mock(DataSourceMapper.class);
        ValidationRepairGuard repairs = mock(ValidationRepairGuard.class);
        when(sources.selectActiveByIdForUpdate(7L)).thenReturn(source("Primary", "db.internal", "v1:ciphertext", "utf8mb4"));
        doThrow(new ValidationRepairException(503, "unavailable")).when(repairs).assertDataSourceSafe(7L);
        DataSourceController controller = controller(sources, mock(MigrationProjectMapper.class), mock(DataSourcePasswordCipher.class));
        ReflectionTestUtils.setField(controller, "repairGuard", repairs);

        ValidationRepairException rejected = assertThrows(ValidationRepairException.class, () -> controller.delete(7L));

        assertEquals(503, rejected.getStatus());
        verify(sources, never()).deleteById(any(java.io.Serializable.class));
    }

    @Test
    void referencedDataSourceRejectsConnectionIdentityChanges() {
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        DataSourcePasswordCipher passwordCipher = mock(DataSourcePasswordCipher.class);
        DataSource existing = source("Primary", "db.internal", "v1:ciphertext", "utf8mb4");
        when(dataSourceMapper.selectActiveByIdForUpdate(7L)).thenReturn(existing);
        when(projectMapper.selectCount(any(Wrapper.class))).thenReturn(2L);
        DataSourceController controller = controller(dataSourceMapper, projectMapper, passwordCipher);

        DataSource requested = source("Primary", "other.internal", "******", null);
        Result<?> result = controller.update(7L, requested);

        assertEquals(409, result.getCode());
        assertEquals("datasource.connectionImmutable", result.getMessageKey());
        assertEquals(2L, result.getMessageArgs()[0]);
        verify(dataSourceMapper, never()).updateById(any(DataSource.class));
        verify(passwordCipher, never()).encrypt(any());
    }

    @Test
    void referencedDataSourceAllowsNameOnlyChangeAndPreservesCredentialsAndCharset() {
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        DataSourcePasswordCipher passwordCipher = mock(DataSourcePasswordCipher.class);
        DataSource existing = source("Primary", "db.internal", "v1:ciphertext", "utf8mb4");
        when(dataSourceMapper.selectActiveByIdForUpdate(7L)).thenReturn(existing);
        when(projectMapper.selectCount(any(Wrapper.class))).thenReturn(1L);
        when(passwordCipher.isEncrypted("v1:ciphertext")).thenReturn(true);
        DataSourceController controller = controller(dataSourceMapper, projectMapper, passwordCipher);

        DataSource requested = source("Renamed", "db.internal", "", null);
        Result<?> result = controller.update(7L, requested);

        assertEquals(0, result.getCode());
        ArgumentCaptor<DataSource> update = ArgumentCaptor.forClass(DataSource.class);
        verify(dataSourceMapper).updateById(update.capture());
        assertEquals("Renamed", update.getValue().getName());
        assertEquals("v1:ciphertext", update.getValue().getPassword());
        assertEquals("utf8mb4", update.getValue().getCharset());
        assertNull(update.getValue().getDeleted());
        assertNull(update.getValue().getCreateBy());
    }

    @Test
    void referencedDataSourceRejectsPasswordReplacementEvenWhenAddressIsUnchanged() {
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        DataSourcePasswordCipher passwordCipher = mock(DataSourcePasswordCipher.class);
        DataSource existing = source("Primary", "db.internal", "v1:ciphertext", "utf8mb4");
        when(dataSourceMapper.selectActiveByIdForUpdate(7L)).thenReturn(existing);
        when(projectMapper.selectCount(any(Wrapper.class))).thenReturn(1L);
        DataSourceController controller = controller(dataSourceMapper, projectMapper, passwordCipher);

        DataSource requested = source("Primary", "db.internal", "replacement-secret", "utf8mb4");
        Result<?> result = controller.update(7L, requested);

        assertEquals(409, result.getCode());
        assertEquals("datasource.connectionImmutable", result.getMessageKey());
        verify(dataSourceMapper, never()).updateById(any(DataSource.class));
        verify(passwordCipher, never()).encrypt(any());
    }

    @Test
    void unreferencedDataSourceCanMoveToANewConnection() {
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        DataSourcePasswordCipher passwordCipher = mock(DataSourcePasswordCipher.class);
        DataSource existing = source("Primary", "db.internal", "v1:ciphertext", "utf8mb4");
        when(dataSourceMapper.selectActiveByIdForUpdate(7L)).thenReturn(existing);
        when(projectMapper.selectCount(any(Wrapper.class))).thenReturn(0L);
        when(passwordCipher.encrypt("replacement-secret")).thenReturn("v1:replacement");
        DataSourceController controller = controller(dataSourceMapper, projectMapper, passwordCipher);

        DataSource requested = source("Primary", "new-db.internal", "replacement-secret", "utf8mb4");
        Result<?> result = controller.update(7L, requested);

        assertEquals(0, result.getCode());
        ArgumentCaptor<DataSource> update = ArgumentCaptor.forClass(DataSource.class);
        verify(dataSourceMapper).updateById(update.capture());
        assertEquals("new-db.internal", update.getValue().getHost());
        assertEquals("v1:replacement", update.getValue().getPassword());
    }

    private DataSourceController controller(DataSourceMapper dataSourceMapper,
                                            MigrationProjectMapper projectMapper,
                                            DataSourcePasswordCipher passwordCipher) {
        DataSourceController controller = new DataSourceController();
        ReflectionTestUtils.setField(controller, "dataSourceMapper", dataSourceMapper);
        ReflectionTestUtils.setField(controller, "projectMapper", projectMapper);
        ReflectionTestUtils.setField(controller, "passwordCipher", passwordCipher);
        ReflectionTestUtils.setField(controller, "repairGuard", mock(ValidationRepairGuard.class));
        return controller;
    }

    private DataSource source(String name, String host, String password, String charset) {
        DataSource source = new DataSource();
        source.setId(7L);
        source.setName(name);
        source.setDbType("MYSQL");
        source.setHost(host);
        source.setPort(3306);
        source.setDbName("migration_test");
        source.setUsername("migration_user");
        source.setPassword(password);
        source.setCharset(charset);
        return source;
    }
}
