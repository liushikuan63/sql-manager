package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.MigrationTask;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface MigrationTaskMapper extends BaseMapper<MigrationTask> {

    @Data
    class StatusCount {
        private Long projectId;
        private Integer status;
        private int taskCount;
    }

    /** 仅汇总已通过项目可见性过滤的非空分页，显式排除逻辑删除的任务。 */
    @Select({"<script>",
            "SELECT project_id, status, COUNT(*) AS task_count FROM t_migration_task",
            "WHERE deleted = 0 AND project_id IN",
            "<foreach collection='projectIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>",
            "GROUP BY project_id, status",
            "</script>"})
    List<StatusCount> countByProjectAndStatus(@Param("projectIds") List<Long> projectIds);
}
