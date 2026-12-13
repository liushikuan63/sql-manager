package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationShardCkpt;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TaskDiagnosticsServiceTest {
    @Test
    void exportPreservesGenerationAndMainShardEvidenceWithoutRawSecretsOrWrites() throws Exception {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "diagnostic"), MigrationShardCkpt.class);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        DataSourceMapper sources = mock(DataSourceMapper.class);
        MigrationShardCkptMapper shards = mock(MigrationShardCkptMapper.class);
        TaskPhaseService phases = mock(TaskPhaseService.class);
        MigrationProject project = new MigrationProject(); project.setId(2L); project.setSrcSourceId(3L); project.setDestSourceId(4L);
        DataSource source = new DataSource(); source.setId(3L); source.setDbType("POSTGRESQL");
        source.setHost("private-host"); source.setUsername("private-user"); source.setPassword("private-secret");
        DataSource target = new DataSource(); target.setId(4L); target.setDbType("MYSQL");
        when(projects.selectById(2L)).thenReturn(project); when(sources.selectById(3L)).thenReturn(source); when(sources.selectById(4L)).thenReturn(target);
        MigrationTask task = new MigrationTask(); task.setId(1L); task.setProjectId(2L); task.setExecutionGeneration(9L);
        task.setFailureCode("task.commitPending"); task.setFailureArgs("batch=part-1,nextMigratedRows=17");
        task.setLastPkValue("private-row-key"); task.setLastError("jdbc:postgresql://private-host/private-db?password=private-secret");
        task.setSrcSchema("s"); task.setSrcTable("orders"); task.setDestSchema("d"); task.setDestTable("orders_copy");
        MigrationShardCkpt shard = new MigrationShardCkpt(); shard.setTaskId(1L); shard.setShardNo(0); shard.setStatus(3); shard.setLastPkValue("private-row-key");
        when(shards.selectList(any())).thenReturn(Collections.singletonList(shard));
        when(phases.view(1L, 9L)).thenReturn(Collections.emptyList());
        Map<String, Object> snapshot = new TaskDiagnosticsService(projects, sources, shards, phases,
                mock(com.sqlmanager.service.validation.ValidationRepairGuard.class)).snapshot(task);
        assertEquals(9L, snapshot.get("executionGeneration"));
        assertEquals(true, snapshot.get("requiresManualReconciliation"));
        assertEquals(true, ((Map<?, ?>) snapshot.get("main")).get("commitIntent"));
        assertEquals(17L, ((Map<?, ?>) ((Map<?, ?>) snapshot.get("main")).get("intent")).get("nextMigratedRows"));
        String text = new ObjectMapper().findAndRegisterModules().writeValueAsString(snapshot);
        for (String secret : new String[]{"private-host", "private-user", "private-secret", "private-row-key", "jdbc:", "lastError", "failureArgs"}) assertFalse(text.contains(secret), secret);
        assertTrue(text.contains("shardCommitPending")); assertTrue(text.contains("sha256"));
        verify(projects, never()).update(any(), any()); verify(sources, never()).update(any(), any()); verify(shards, never()).update(any(), any());
        verify(phases, never()).record(any(), any(), any(), any(), any(), any());
    }
}
