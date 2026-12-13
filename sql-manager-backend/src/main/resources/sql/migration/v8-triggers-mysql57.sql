-- EXP-15B v8 append-only triggers, MySQL 5.7 dialect.
--
-- DELIMITER is a mysql-CLI directive, not SQL: it cannot run through a JDBC script runner.
-- The application migrator therefore reads this file, splits on the DELIMITER marker, and
-- executes each CREATE TRIGGER statement individually. This file is also directly runnable
-- by the mysql CLI for manual repair.
--
-- Exemption rule uses USER() (the real client), not CURRENT_USER() (the DEFINER).
-- Verified on MySQL 5.7.44: CURRENT_USER() inside a trigger returns root@localhost.


DELIMITER $$

CREATE TRIGGER `trg_ds_cred_ver_no_update` BEFORE UPDATE ON `t_data_source_credential_version`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_data_source_credential_version';
    END IF;
END$$
CREATE TRIGGER `trg_ds_cred_ver_no_delete` BEFORE DELETE ON `t_data_source_credential_version`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_data_source_credential_version';
    END IF;
END$$

CREATE TRIGGER `trg_secret_ver_no_update` BEFORE UPDATE ON `t_secret_version`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_secret_version';
    END IF;
END$$
CREATE TRIGGER `trg_secret_ver_no_delete` BEFORE DELETE ON `t_secret_version`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_secret_version';
    END IF;
END$$

CREATE TRIGGER `trg_run_binding_no_update` BEFORE UPDATE ON `t_etl_run_secret_binding`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_run_secret_binding';
    END IF;
END$$
CREATE TRIGGER `trg_run_binding_no_delete` BEFORE DELETE ON `t_etl_run_secret_binding`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_etl_run_secret_binding';
    END IF;
END$$

CREATE TRIGGER `trg_op_event_no_update` BEFORE UPDATE ON `t_operation_event`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_operation_event';
    END IF;
END$$
CREATE TRIGGER `trg_op_event_no_delete` BEFORE DELETE ON `t_operation_event`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_operation_event';
    END IF;
END$$

CREATE TRIGGER `trg_snapshot_map_no_update` BEFORE UPDATE ON `legacy_snapshot_hash_map`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: legacy_snapshot_hash_map';
    END IF;
END$$
CREATE TRIGGER `trg_snapshot_map_no_delete` BEFORE DELETE ON `legacy_snapshot_hash_map`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: legacy_snapshot_hash_map';
    END IF;
END$$

CREATE TRIGGER `trg_secret_req_no_update` BEFORE UPDATE ON `t_secret_request`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_secret_request';
    END IF;
END$$
CREATE TRIGGER `trg_secret_req_no_delete` BEFORE DELETE ON `t_secret_request`
FOR EACH ROW BEGIN
    IF SUBSTRING_INDEX(USER(),'@',1) <> 'etl_mig' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'append-only: t_secret_request';
    END IF;
END$$

DELIMITER ;
