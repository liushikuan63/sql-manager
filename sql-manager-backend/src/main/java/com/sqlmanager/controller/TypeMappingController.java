package com.sqlmanager.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeRuleSnapshot;
import com.sqlmanager.entity.TypeMapping;
import com.sqlmanager.mapper.TypeMappingMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;

/**
 * 类型映射规则管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/type-mappings")
@Api(tags = "类型映射规则管理")
public class TypeMappingController {

    private static final int DEFAULT_CUSTOM_PRIORITY = 400;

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
        List<TypeMapping> filtered = new ArrayList<>();
        for (TypeRuleSnapshot rule : typeMappingEngine.getRuleSnapshot()) {
            if (!matchesDatabaseType(srcDbType, rule.getSrcDbType())
                    || !matchesDatabaseType(destDbType, rule.getDestDbType())) {
                continue;
            }
            filtered.add(toTypeMapping(rule));
        }

        long current = page != null && page > 0 ? page : 1L;
        long pageSize = size != null && size > 0 ? size : 20L;
        long offset = (current - 1L) * pageSize;
        int fromIndex = offset >= filtered.size() ? filtered.size() : (int) offset;
        long requestedEnd = offset + pageSize;
        int toIndex = requestedEnd >= filtered.size() ? filtered.size() : (int) requestedEnd;

        Page<TypeMapping> pageObj = new Page<>(current, pageSize);
        pageObj.setTotal(filtered.size());
        pageObj.setRecords(new ArrayList<>(filtered.subList(fromIndex, toIndex)));
        return Result.success(pageObj);
    }

    private boolean matchesDatabaseType(String requested, String actual) {
        return requested == null || requested.trim().isEmpty()
                || (actual != null && requested.trim().equalsIgnoreCase(actual));
    }

    private TypeMapping toTypeMapping(TypeRuleSnapshot rule) {
        TypeMapping mapping = new TypeMapping();
        mapping.setId(rule.getId());
        mapping.setSrcDbType(rule.getSrcDbType());
        mapping.setDestDbType(rule.getDestDbType());
        mapping.setSrcType(rule.getSrcType());
        mapping.setDestType(rule.getDestType());
        mapping.setPriority(rule.getPriority());
        mapping.setIsSystem(rule.isSystem() ? 1 : 0);
        return mapping;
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
            mapping.setPriority(DEFAULT_CUSTOM_PRIORITY);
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
