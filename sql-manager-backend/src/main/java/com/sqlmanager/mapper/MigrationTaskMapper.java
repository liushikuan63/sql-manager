package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.MigrationTask;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MigrationTaskMapper extends BaseMapper<MigrationTask> {
}
