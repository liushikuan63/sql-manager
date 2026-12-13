package com.sqlmanager.service;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.validation.ValidationQueryScope;
import com.sqlmanager.entity.MigrationTask;

/** Rejects invalid persisted scope without replacing a column or widening to a full table. */
public final class MigrationScopeValidator {
    private MigrationScopeValidator() { }

    public static String validate(MigrationTask task, TableMeta source, String dbType) {
        if (source == null || source.getColumns() == null || source.getColumns().isEmpty()) {
            throw new IllegalArgumentException("源表不存在或没有可读取的字段");
        }
        String field = trim(task.getTimeField());
        if (field != null) {
            boolean exists = source.getColumns().stream().map(ColumnMeta::getColumnName).anyMatch(field::equals);
            if (!field.matches("[A-Za-z0-9_$]+") || !exists) {
                throw new IllegalArgumentException("指定的时间字段不存在，请重新选择时间范围");
            }
        }
        return ValidationQueryScope.sourcePredicate(task, dbType);
    }

    public static String trim(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }
}
