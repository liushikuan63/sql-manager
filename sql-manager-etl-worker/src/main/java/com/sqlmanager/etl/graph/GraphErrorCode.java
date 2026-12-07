package com.sqlmanager.etl.graph;

/** Stable machine-readable topology rejection codes; messages are diagnostic only. */
public enum GraphErrorCode {
    INVALID_GRAPH,
    INVALID_CAPABILITIES,
    NODE_LIMIT_EXCEEDED,
    EDGE_LIMIT_EXCEEDED,
    INVALID_NODE,
    INVALID_EDGE,
    INVALID_ID,
    DUPLICATE_NODE_ID,
    DUPLICATE_EDGE_ID,
    UNSUPPORTED_NODE,
    UNKNOWN_NODE,
    UNKNOWN_PORT,
    DUPLICATE_EDGE,
    SELF_LOOP,
    MISSING_SOURCE,
    MISSING_SINK,
    CYCLE,
    INVALID_INPUT_COUNT,
    MISSING_OUTPUT,
    UNREACHABLE_NODE,
    NO_PATH_TO_SINK
}
