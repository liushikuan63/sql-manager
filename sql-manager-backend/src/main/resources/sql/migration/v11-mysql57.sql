-- Management Schema v11 (MySQL 5.7+): P6 Alert Center tables
CREATE TABLE IF NOT EXISTS etl_alert_channel (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    channel_type VARCHAR(32) NOT NULL,
    config_json LONGTEXT NOT NULL,
    secret_ref VARCHAR(128),
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    created_by VARCHAR(64),
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS etl_alert_rule (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    scope_type VARCHAR(32) NOT NULL,
    scope_id VARCHAR(64),
    event_type VARCHAR(32) NOT NULL,
    channel_ids_json TEXT NOT NULL,
    cooldown_seconds INT NOT NULL DEFAULT 600,
    threshold_json TEXT,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS etl_alert_delivery_log (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    rule_id VARCHAR(64),
    channel_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64),
    event_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    http_status INT,
    error_message TEXT,
    delivered_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_alert_delivery_time (delivered_at),
    INDEX idx_alert_delivery_rule (rule_id, delivered_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
