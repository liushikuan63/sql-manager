package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.MigrationConfig;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MigrationConfigMapper extends BaseMapper<MigrationConfig> {
}
