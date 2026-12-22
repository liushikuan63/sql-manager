-- MySQL 8, empty installation after readiness and shutdown; execute via provision.sh seal.
-- Lock first, keep the definer for v8/v9 append-only triggers, revoke migration capabilities.
ALTER USER 'etl_mig'@'%' ACCOUNT LOCK;
REVOKE SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON `sql\_manager`.* FROM 'etl_mig'@'%';

-- Only the offline guard can record an independently reconciled clear. No runtime audit overwrite.
GRANT SELECT, UPDATE (state, cleared_at, cleared_by, clear_reason, clear_evidence) ON sql_manager.t_runtime_owner TO 'etl_guard'@'%';
GRANT INSERT ON sql_manager.t_runtime_owner_audit TO 'etl_guard'@'%';
GRANT SELECT, UPDATE (owner_token, state, claimed_at) ON sql_manager.t_runtime_owner TO 'etl_rt'@'%';
GRANT SELECT ON sql_manager.t_management_schema_version TO 'etl_rt'@'%';

GRANT SELECT ON sql_manager.t_data_source_credential_version TO 'etl_rt'@'%';
GRANT SELECT ON sql_manager.legacy_snapshot_hash_map TO 'etl_rt'@'%';
GRANT SELECT ON sql_manager.t_security_migration_state TO 'etl_rt'@'%';

GRANT SELECT, UPDATE ON sql_manager.t_migration_config TO 'etl_rt'@'%';
GRANT SELECT, UPDATE ON sql_manager.t_operation_event_head TO 'etl_rt'@'%';

GRANT SELECT, INSERT ON sql_manager.t_operation_log TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_operation_event TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_secret_version TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_secret_request TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_secret_binding TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_flow_version TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_flow_release TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_result TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_diagnostics TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_reject TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_rerun TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_evidence TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_permit TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_reconcile TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_schema_snapshot TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_schema_diff TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_lineage_edge TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_asset_version TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_consumer_revision TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_asset_ref TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_asset_share_event TO 'etl_rt'@'%';
-- Expiration of opted-in workbench history; audit tables remain append-only.
GRANT SELECT, INSERT, DELETE ON sql_manager.sql_query_history TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.etl_alert_delivery_log TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_run_log TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_etl_node_metric TO 'etl_rt'@'%';
GRANT SELECT, INSERT ON sql_manager.t_schema_baseline TO 'etl_rt'@'%';

GRANT SELECT, INSERT, UPDATE ON sql_manager.t_data_source TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_sys_user TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_secret TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_migration_project TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_migration_task TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_migration_task_phase TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_migration_creation TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_validation_repair TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_validation_report TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_project_member TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_project_member_request TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_flow TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_flow_project TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_run TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_step_run TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_request TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_schedule TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_schedule_slot TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_run_link TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_run_sink_result TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_notify_outbox TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_watermark TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_asset TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_consumer_head TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_asset_share_head TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_flow_lifecycle_head TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_replay_receipt TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE ON sql_manager.t_etl_reconcile_report TO 'etl_rt'@'%';

GRANT SELECT, INSERT, DELETE ON sql_manager.t_etl_schedule_dependency TO 'etl_rt'@'%';

GRANT SELECT, INSERT, UPDATE, DELETE ON sql_manager.t_migration_shard_ckpt TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON sql_manager.t_type_mapping TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON sql_manager.t_etl_target_lock TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON sql_manager.sql_saved_snippets TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON sql_manager.etl_alert_channel TO 'etl_rt'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON sql_manager.etl_alert_rule TO 'etl_rt'@'%';

-- Neither account may log in during a partial install.
ALTER USER 'etl_guard'@'%', 'etl_rt'@'%' ACCOUNT UNLOCK;
