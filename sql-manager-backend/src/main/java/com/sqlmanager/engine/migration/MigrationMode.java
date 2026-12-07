package com.sqlmanager.engine.migration;

/** Central validation for the persisted migration-mode contract. */
public final class MigrationMode {

    public static final int STRUCTURE_ONLY = 1;
    public static final int DATA_ONLY = 2;
    public static final int STRUCTURE_AND_DATA = 3;

    private MigrationMode() {
    }

    /** Null is the legacy default (structure and data); every explicit value is strict. */
    public static int requireValid(Integer value) {
        int normalized = value == null ? STRUCTURE_AND_DATA : value;
        if (normalized != STRUCTURE_ONLY
                && normalized != DATA_ONLY
                && normalized != STRUCTURE_AND_DATA) {
            throw new IllegalArgumentException("迁移模式必须为 1（仅结构）、2（仅数据）或 3（结构和数据），实际值="
                    + normalized);
        }
        return normalized;
    }

    public static boolean migratesData(Integer value) {
        int mode = requireValid(value);
        return mode == DATA_ONLY || mode == STRUCTURE_AND_DATA;
    }

    public static boolean migratesStructure(Integer value) {
        int mode = requireValid(value);
        return mode == STRUCTURE_ONLY || mode == STRUCTURE_AND_DATA;
    }
}
