package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.MigrationProject;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MigrationProjectMapper extends BaseMapper<MigrationProject> {

    /**
     * Locks one active project while a related task is being created, queued, or deleted.
     *
     * <p>The project row is the synchronization point for lifecycle operations because
     * the schema intentionally uses logical deletion instead of a database foreign key.
     */
    @Select("SELECT * FROM t_migration_project WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    MigrationProject selectActiveByIdForUpdate(@Param("id") Long id);
}
