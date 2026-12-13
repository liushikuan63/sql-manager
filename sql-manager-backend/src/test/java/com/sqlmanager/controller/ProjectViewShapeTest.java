package com.sqlmanager.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * EXP-15A field allowlist: a VIEWER member must receive the minimal summary only, while an
 * EDITOR/ADMIN keeps the full representation. The effective role is the one published by
 * {@code ProjectAclInterceptor}.
 */
class ProjectViewShapeTest {

    private final MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
    private final MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void viewerDetailHidesSourceIdsAndSchemaNames() {
        asRole("VIEWER");
        ProjectController controller = controller();

        Object data = controller.detail(1L).getData();

        assertTrue(data instanceof Map, "a VIEWER must receive the shaped summary, not the entity");
        Map<?, ?> view = (Map<?, ?>) data;
        assertFalse(view.containsKey("srcSourceId"));
        assertFalse(view.containsKey("destSourceId"));
        assertFalse(view.containsKey("srcSchema"));
        assertFalse(view.containsKey("destSchema"));
        assertEquals("alpha", view.get("name"));
    }

    @Test
    void editorDetailKeepsTheFullProject() {
        asRole("EDITOR");
        ProjectController controller = controller();

        Object data = controller.detail(1L).getData();

        assertTrue(data instanceof MigrationProject);
        assertEquals("private-src", ((MigrationProject) data).getSrcSchema());
    }

    @Test
    void viewerTaskListDropsFiltersAndTableNames() {
        asRole("VIEWER");
        ProjectController controller = controller();
        Page<MigrationTask> page = new Page<>(1, 20);
        MigrationTask task = new MigrationTask();
        task.setId(11L);
        task.setProjectId(1L);
        task.setSrcTable("orders");
        task.setWhereCondition("state = 'READY'");
        task.setStatus(1);
        page.setRecords(Collections.singletonList(task));
        when(tasks.selectPage(any(), any())).thenReturn(page);

        Object data = controller.taskList(1L, 1, 20, "all").getData();

        assertTrue(data instanceof Map);
        List<?> records = (List<?>) ((Map<?, ?>) data).get("records");
        assertEquals(1, records.size());
        assertTrue(records.get(0) instanceof Map);
        Map<?, ?> record = (Map<?, ?>) records.get(0);
        assertFalse(record.containsKey("whereCondition"));
        assertFalse(record.containsKey("srcTable"));
        assertFalse(record.containsKey("lastError"));
        assertEquals(11L, record.get("id"));
    }

    private ProjectController controller() {
        ProjectController controller = new ProjectController();
        MigrationProject project = new MigrationProject();
        project.setId(1L);
        project.setName("alpha");
        project.setSrcSourceId(7L);
        project.setDestSourceId(8L);
        project.setSrcSchema("private-src");
        project.setDestSchema("private-dst");
        project.setStatus(1);
        when(projects.selectById(1L)).thenReturn(project);
        ReflectionTestUtils.setField(controller, "projectMapper", projects);
        ReflectionTestUtils.setField(controller, "taskMapper", tasks);
        return controller;
    }

    private void asRole(String role) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("projectAclRole", role);
        request.setAttribute("role", role);
        request.setAttribute("userId", 9L);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
}
