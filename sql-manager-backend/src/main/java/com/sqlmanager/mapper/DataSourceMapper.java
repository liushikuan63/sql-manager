package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.DataSource;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface DataSourceMapper extends BaseMapper<DataSource> {

    /** Locks one non-deleted data source for project/reference lifecycle changes. */
    @Select("SELECT * FROM t_data_source WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    DataSource selectActiveByIdForUpdate(@Param("id") Long id);
}
