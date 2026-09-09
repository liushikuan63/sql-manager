package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.config.WsEventEndpoint;
import com.sqlmanager.controller.TaskController;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskRecoveryServiceTest {

    @BeforeAll
    static void initializeMybatisPlusLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "migration-task-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void broadcastsOnlyTasksWhoseCompareAndSetRecoverySucceeded() {
        MigrationTaskMapper mapper = mock(MigrationTaskMapper.class);
        WsEventEndpoint endpoint = mock(WsEventEndpoint.class);
        MigrationTask recovered = task(11L, 101L, "recovered_table");
        MigrationTask claimedByAnotherNode = task(12L, 101L, "claimed_table");

        when(mapper.selectList(any()))
                .thenReturn(Arrays.asList(recovered, claimedByAnotherNode))
                .thenReturn(Collections.emptyList())
                .thenReturn(Collections.emptyList());
        // First update finalizes CANCELLING tasks; following calls are per-task CAS updates.
        when(mapper.update(isNull(), any())).thenReturn(0, 1, 0);

        TaskRecoveryService service = new TaskRecoveryService();
        ReflectionTestUtils.setField(service, "taskMapper", mapper);
        ReflectionTestUtils.setField(service, "wsEventEndpoint", endpoint);
        ReflectionTestUtils.setField(service, "rowCountPrefetchService", mock(RowCountPrefetchService.class));
        ReflectionTestUtils.setField(service, "taskController", mock(TaskController.class));
        ReflectionTestUtils.setField(service, "autoResumePendingOnStartup", false);

        service.recoverOrphanTasks();

        verify(endpoint).publishTaskStatus(11L, 101L, "recovered_table", 1,
                null, null, null, "restartInterrupted", null);
        verify(endpoint, never()).publishTaskStatus(12L, 101L, "claimed_table", 1,
                null, null, null, "restartInterrupted", null);
    }

    private MigrationTask task(long id, long projectId, String table) {
        MigrationTask task = new MigrationTask();
        task.setId(id);
        task.setProjectId(projectId);
        task.setSrcTable(table);
        return task;
    }
}
