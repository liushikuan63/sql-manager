package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.DataSource;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface DataSourceMapper extends BaseMapper<DataSource> {
}
