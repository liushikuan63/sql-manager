-- Management Schema v11 (PostgreSQL 12+): P6 Alert Center tables
CREATE TABLE IF NOT EXISTS etl_alert_channel (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    channel_type VARCHAR(32) NOT NULL,
    config_json TEXT NOT NULL,
    secret_ref VARCHAR(128),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_by VARCHAR(64),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS etl_alert_rule (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    scope_type VARCHAR(32) NOT NULL,
    scope_id VARCHAR(64),
    event_type VARCHAR(32) NOT NULL,
    channel_ids_json TEXT NOT NULL,
    cooldown_seconds INT NOT NULL DEFAULT 600,
    threshold_json TEXT,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS etl_alert_delivery_log (
    id VARCHAR(64) PRIMARY KEY,
    rule_id VARCHAR(64),
    channel_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64),
    event_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    http_status INT,
    error_message TEXT,
    delivered_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_alert_delivery_time ON etl_alert_delivery_log (delivered_at);
CREATE INDEX IF NOT EXISTS idx_alert_delivery_rule ON etl_alert_delivery_log (rule_id, delivered_at);
