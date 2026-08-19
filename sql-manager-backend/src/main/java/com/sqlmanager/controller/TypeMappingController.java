package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.entity.TypeMapping;
import com.sqlmanager.mapper.TypeMappingMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * 类型映射规则管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/type-mappings")
@Api(tags = "类型映射规则管理")
public class TypeMappingController {

    @Autowired
    private TypeMappingMapper typeMappingMapper;

    @ApiOperation("分页查询映射规则")
    @GetMapping
    public Result<?> list(@RequestParam(required = false) String srcDbType,
                          @RequestParam(required = false) String destDbType,
                          @RequestParam(defaultValue = "1") Integer page,
                          @RequestParam(defaultValue = "20") Integer size) {
        Page<TypeMapping> pageObj = new Page<>(page, size);
        LambdaQueryWrapper<TypeMapping> wrapper = new LambdaQueryWrapper<>();
        if (srcDbType != null && !srcDbType.isEmpty()) {
            wrapper.eq(TypeMapping::getSrcDbType, srcDbType);
        }
        if (destDbType != null && !destDbType.isEmpty()) {
            wrapper.eq(TypeMapping::getDestDbType, destDbType);
        }
        wrapper.orderByDesc(TypeMapping::getPriority);
        return Result.success(typeMappingMapper.selectPage(pageObj, wrapper));
    }

    @ApiOperation("新增自定义映射规则")
    @PostMapping
    public Result<?> create(@RequestBody TypeMapping mapping) {
        mapping.setIsSystem(0);
        typeMappingMapper.insert(mapping);
        return Result.success("创建成功");
    }

    @ApiOperation("更新映射规则")
    @PutMapping("/{id}")
    public Result<?> update(@PathVariable Long id, @RequestBody TypeMapping mapping) {
        // 系统内置规则不可修改
        TypeMapping existing = typeMappingMapper.selectById(id);
        if (existing != null && existing.getIsSystem() == 1) {
            return Result.fail(403, "系统内置规则不可修改");
        }
        mapping.setId(id);
        typeMappingMapper.updateById(mapping);
        return Result.success("更新成功");
    }

    @ApiOperation("删除映射规则")
    @DeleteMapping("/{id}")
    public Result<?> delete(@PathVariable Long id) {
        TypeMapping existing = typeMappingMapper.selectById(id);
        if (existing != null && existing.getIsSystem() == 1) {
            return Result.fail(403, "系统内置规则不可删除");
        }
        typeMappingMapper.deleteById(id);
        return Result.success("删除成功");
    }
}
