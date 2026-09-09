package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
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

    @Autowired
    private TypeMappingEngine typeMappingEngine;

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
        ValidationError validationError = validateAndNormalize(mapping);
        if (validationError != null) {
            return Result.localizedFail(400, validationError.fallbackMessage, validationError.messageKey);
        }
        mapping.setIsSystem(0);
        if (mapping.getPriority() == null) {
            mapping.setPriority(100);
        }
        typeMappingMapper.insert(mapping);
        typeMappingEngine.reloadRules();
        return Result.success();
    }

    @ApiOperation("更新映射规则")
    @PutMapping("/{id}")
    public Result<?> update(@PathVariable Long id, @RequestBody TypeMapping mapping) {
        // 系统内置规则不可修改
        TypeMapping existing = typeMappingMapper.selectById(id);
        if (existing == null) {
            return Result.localizedFail(404, "映射规则不存在", "error.typeMapping.ruleNotFound");
        }
        if (Integer.valueOf(1).equals(existing.getIsSystem())) {
            return Result.localizedFail(403, "系统内置规则不可修改", "error.typeMapping.systemProtected");
        }
        ValidationError validationError = validateAndNormalize(mapping);
        if (validationError != null) {
            return Result.localizedFail(400, validationError.fallbackMessage, validationError.messageKey);
        }
        mapping.setIsSystem(0);
        mapping.setId(id);
        typeMappingMapper.updateById(mapping);
        typeMappingEngine.reloadRules();
        return Result.success();
    }

    @ApiOperation("删除映射规则")
    @DeleteMapping("/{id}")
    public Result<?> delete(@PathVariable Long id) {
        TypeMapping existing = typeMappingMapper.selectById(id);
        if (existing == null) {
            return Result.localizedFail(404, "映射规则不存在", "error.typeMapping.ruleNotFound");
        }
        if (Integer.valueOf(1).equals(existing.getIsSystem())) {
            return Result.localizedFail(403, "系统内置规则不可删除", "error.typeMapping.systemProtected");
        }
        typeMappingMapper.deleteById(id);
        typeMappingEngine.reloadRules();
        return Result.success();
    }

    private boolean isComplete(TypeMapping mapping) {
        return mapping != null
                && hasText(mapping.getSrcDbType())
                && hasText(mapping.getDestDbType())
                && hasText(mapping.getSrcType())
                && hasText(mapping.getDestType());
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * Type declarations are inserted into generated DDL and cannot be bound as
     * JDBC parameters. Keep only the supported declaration grammar here and
     * normalize it before it is persisted.
     */
    private ValidationError validateAndNormalize(TypeMapping mapping) {
        if (!isComplete(mapping)) {
            return new ValidationError(
                    "validation.typeMapping.required",
                    "源库、目标库、源类型和目标类型均不能为空");
        }
        SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                mapping.getDestType(), mapping.getDestDbType(), true);
        if (!validation.isValid()) {
            log.warn("拒绝不安全的自定义目标类型映射: destDbType={}, destType={}, reason={}",
                    mapping.getDestDbType(), mapping.getDestType(), validation.getReason());
            return new ValidationError(
                    "validation.typeMapping.unsafe",
                    "目标类型表达式不安全或不受支持");
        }
        mapping.setSrcDbType(mapping.getSrcDbType().trim());
        mapping.setDestDbType(mapping.getDestDbType().trim());
        mapping.setSrcType(mapping.getSrcType().trim());
        mapping.setDestType(validation.getNormalized());
        return null;
    }

    private static final class ValidationError {
        private final String messageKey;
        private final String fallbackMessage;

        private ValidationError(String messageKey, String fallbackMessage) {
            this.messageKey = messageKey;
            this.fallbackMessage = fallbackMessage;
        }
    }
}
