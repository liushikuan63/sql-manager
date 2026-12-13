package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.DataSource;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface DataSourceMapper extends BaseMapper<DataSource> {

    /** Locks one non-deleted data source for project/reference lifecycle changes. */
    @Select("SELECT * FROM t_data_source WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    DataSource selectActiveByIdForUpdate(@Param("id") Long id);

    /** EXP-08B: exact-name resolution inside the current deployment; deleted rows never match. */
    @Select("SELECT * FROM t_data_source WHERE name = #{name} AND deleted = 0")
    List<DataSource> selectActiveByName(@Param("name") String name);
}
