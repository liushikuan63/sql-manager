CREATE TABLE IF NOT EXISTS t_etl_replay_receipt (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    parent_run_id VARCHAR(128) NOT NULL,
    actor_id BIGINT NOT NULL,
    idempotency_key_hash VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    replay_id VARCHAR(128) NOT NULL,
    state VARCHAR(32) NOT NULL,
    response_json LONGTEXT NOT NULL,
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id, parent_run_id, idempotency_key_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
