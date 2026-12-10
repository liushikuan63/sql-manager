package com.sqlmanager.etl.connector.jdbc;

/**
 * A bounded stateful operator (SORT / DEDUP / GROUP BY) exceeded its declared row, buffer or
 * group budget. Raised while reading, i.e. strictly before the commit boundary, so the target
 * transaction was never acknowledged as committed. Carries no row, field or configuration text.
 */
public final class StateLimitExceeded extends Exception {
    public StateLimitExceeded() { super("STATE_LIMIT_EXCEEDED"); }
}
