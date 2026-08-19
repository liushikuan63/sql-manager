package com.sqlmanager.engine.typemapping;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 类型映射匹配结果
 * 
 * 包含映射后的目标类型信息，以及匹配过程的元数据（用于调试和日志）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TypeMatchResult {

    /** 映射后的目标类型表达式（如 "VARCHAR(255)"） */
    private String destType;

    /** 命中的规则 ID（null 表示使用了默认兜底映射） */
    private Long matchedRuleId;

    /** 命中的规则源类型表达式（如 "VARCHAR2(n)"） */
    private String matchedSrcPattern;

    /** 匹配优先级（300=语义/200=精确/100=兜底） */
    private Integer matchPriority;

    /**
     * 是否需要参数转换
     * true 表示目标类型的参数需要从源类型透传（如 VARCHAR2(n) → VARCHAR(n)，n 需替换为实际值）
     */
    private boolean paramTransfer;

    /** 映射是否成功 */
    private boolean success;

    /** 失败时的原因描述 */
    private String failReason;

    /**
     * 创建成功结果
     */
    public static TypeMatchResult success(TypeRule rule, String destType, boolean paramTransfer) {
        return TypeMatchResult.builder()
                .destType(destType)
                .matchedRuleId(rule.getId())
                .matchedSrcPattern(rule.getSrcType())
                .matchPriority(rule.getPriority())
                .paramTransfer(paramTransfer)
                .success(true)
                .build();
    }

    /**
     * 创建失败结果
     */
    public static TypeMatchResult fail(String reason) {
        return TypeMatchResult.builder()
                .success(false)
                .failReason(reason)
                .build();
    }
}
