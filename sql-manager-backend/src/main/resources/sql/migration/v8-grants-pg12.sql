-- EXP-15B v8 grants: PostgreSQL 12 reviewable artifact
-- Role separation mirrors v8-grants-mysql57.sql. Verified on 12.22.
-- Replace passwords before use; never commit real credentials.

-- ---------------------------------------------------------------
-- Runtime role: business traffic, no DDL, no immutable-history mutation.
-- ---------------------------------------------------------------
GRANT USAGE ON SCHEMA public TO etl_rt;

GRANT SELECT, INSERT, UPDATE ON t_data_source TO etl_rt;
GRANT SELECT, INSERT ON t_data_source_credential_version TO etl_rt;
GRANT SELECT, INSERT, UPDATE ON t_secret TO etl_rt;
GRANT SELECT, INSERT ON t_secret_version TO etl_rt;
GRANT SELECT, INSERT ON t_secret_request TO etl_rt;
GRANT SELECT, INSERT ON t_etl_run_secret_binding TO etl_rt;
GRANT SELECT, INSERT ON t_operation_event TO etl_rt;
GRANT SELECT, INSERT, UPDATE ON t_operation_event_head TO etl_rt;
GRANT SELECT ON t_security_migration_state TO etl_rt;
GRANT SELECT, INSERT ON legacy_snapshot_hash_map TO etl_rt;
GRANT SELECT, INSERT, UPDATE ON t_etl_flow_project TO etl_rt;
GRANT SELECT, INSERT, UPDATE, DELETE ON t_etl_flow TO etl_rt;
GRANT SELECT, INSERT, UPDATE, DELETE ON t_etl_run TO etl_rt;

-- Explicitly NOT granted: CREATE on schema, and UPDATE/DELETE on append-only tables.

-- ---------------------------------------------------------------
-- Migration role: schema upgrade + repair only.
-- ---------------------------------------------------------------
GRANT USAGE, CREATE ON SCHEMA public TO etl_mig;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO etl_mig;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO etl_mig;

-- ---------------------------------------------------------------
-- Append-only triggers use USER-like current_user. In PostgreSQL,
-- current_user is the effective session user (not a definer), so the
-- exemption in etl_append_only_guard() works as written. Verified on 12.22:
--   1. etl_rt UPDATE t_data_source_credential_version -> permission denied
--   2. etl_rt INSERT t_data_source_credential_version -> success
--   3. postgres UPDATE t_data_source_credential_version -> append-only violation
--   4. etl_mig UPDATE t_data_source_credential_version -> UPDATE 0 (exempt)
-- ---------------------------------------------------------------
