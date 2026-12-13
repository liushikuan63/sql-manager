-- EXP-15B v8 grants: MySQL 5.7 reviewable artifact
-- Purpose: separate the runtime account (business, no DDL, no immutable-history mutation)
-- from the migration account (schema upgrade only). Verify with the negative/positive
-- probes in docs/EXP-15B-V8-VERIFICATION.md before enabling v8.
--
-- Replace the two passwords before use; never commit real credentials.

-- ---------------------------------------------------------------
-- Runtime account: business reads/writes only.
-- ---------------------------------------------------------------
-- Data sources: business may read and append/update the mutable row + pointer.
GRANT SELECT, INSERT, UPDATE ON `t_data_source` TO 'etl_rt'@'%';
-- Immutable credential versions: append + read only.
GRANT SELECT, INSERT ON `t_data_source_credential_version` TO 'etl_rt'@'%';
-- Secrets: mutable head may be CAS-updated; versions are append-only.
GRANT SELECT, INSERT, UPDATE ON `t_secret` TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON `t_secret_version` TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON `t_secret_request` TO 'etl_rt'@'%';
-- Run bindings are append-only.
GRANT SELECT, INSERT ON `t_etl_run_secret_binding` TO 'etl_rt'@'%';
-- Audit chain: events append-only, head CAS-updated.
GRANT SELECT, INSERT ON `t_operation_event` TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON `t_operation_event_head` TO 'etl_rt'@'%';
-- Migration state is read-only for the runtime.
GRANT SELECT ON `t_security_migration_state` TO 'etl_rt'@'%';
-- Snapshot trust map is insert+read only.
GRANT SELECT, INSERT ON `legacy_snapshot_hash_map` TO 'etl_rt'@'%';
-- Flow/project ownership: read + CAS update.
GRANT SELECT, INSERT, UPDATE ON `t_etl_flow_project` TO 'etl_rt'@'%';
-- Business tables the runtime already owns (illustrative; extend to the real set).
GRANT SELECT, INSERT, UPDATE, DELETE ON `t_etl_flow` TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `t_etl_run` TO 'etl_rt'@'%';
-- Explicitly NOT granted to runtime: CREATE/ALTER/DROP/INDEX, and
-- UPDATE/DELETE on every append-only table above.

-- ---------------------------------------------------------------
-- Migration account: schema upgrade + repair only, never business traffic.
-- ---------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
    ON `t_data_source_credential_version` TO 'etl_mig'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
    ON `t_secret`, `t_secret_version`, `t_secret_request` TO 'etl_mig'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
    ON `t_etl_run_secret_binding`, `t_operation_event`, `t_operation_event_head` TO 'etl_mig'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
    ON `t_security_migration_state`, `legacy_snapshot_hash_map`, `t_etl_flow_project` TO 'etl_mig'@'%';
-- Pointer column is on the legacy table.
GRANT SELECT, UPDATE ON `t_data_source` TO 'etl_mig'@'%';
-- Migration must be able to install/repair schema objects.
GRANT CREATE, ALTER, INDEX, REFERENCES, DROP, TRIGGER ON `etl_v8`.* TO 'etl_mig'@'%';

FLUSH PRIVILEGES;

-- ---------------------------------------------------------------
-- Negative/positive verification (expected results recorded in
-- docs/EXP-15B-V8-VERIFICATION.md; all four were executed on 5.7.44):
--   1. etl_rt UPDATE t_data_source_credential_version  -> ERROR 1142 (denied)
--   2. etl_rt DELETE t_data_source_credential_version  -> ERROR 1142 (denied)
--   3. etl_rt INSERT t_data_source_credential_version  -> success
--   4. root   UPDATE t_data_source_credential_version  -> ERROR 1644 (trigger)
--   5. etl_mig UPDATE t_data_source_credential_version -> success (exempt)
-- ---------------------------------------------------------------
