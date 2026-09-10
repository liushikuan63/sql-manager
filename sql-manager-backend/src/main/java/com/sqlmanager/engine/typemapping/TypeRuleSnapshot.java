package com.sqlmanager.engine.typemapping;

/**
 * Immutable external view of one rule in the effective runtime catalog.
 *
 * <p>The mapping engine keeps mutable {@link TypeRule} instances internally
 * while rebuilding a catalog. Exposing this value object prevents API callers
 * from mutating the active runtime snapshot.</p>
 */
public final class TypeRuleSnapshot {

    private final Long id;
    private final String srcDbType;
    private final String destDbType;
    private final String srcType;
    private final String destType;
    private final Integer priority;
    private final boolean system;

    public TypeRuleSnapshot(Long id, String srcDbType, String destDbType,
                            String srcType, String destType, Integer priority,
                            boolean system) {
        this.id = id;
        this.srcDbType = srcDbType;
        this.destDbType = destDbType;
        this.srcType = srcType;
        this.destType = destType;
        this.priority = priority;
        this.system = system;
    }

    static TypeRuleSnapshot copyOf(TypeRule rule) {
        return new TypeRuleSnapshot(
                rule.getId(),
                rule.getSrcDbType(),
                rule.getDestDbType(),
                rule.getSrcType(),
                rule.getDestType(),
                rule.getPriority(),
                Boolean.TRUE.equals(rule.getIsSystem()));
    }

    public Long getId() {
        return id;
    }

    public String getSrcDbType() {
        return srcDbType;
    }

    public String getDestDbType() {
        return destDbType;
    }

    public String getSrcType() {
        return srcType;
    }

    public String getDestType() {
        return destType;
    }

    public Integer getPriority() {
        return priority;
    }

    public boolean isSystem() {
        return system;
    }
}
