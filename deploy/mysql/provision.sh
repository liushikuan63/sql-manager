#!/usr/bin/env bash
# Invoke inside the isolated installation MySQL container only. Never log SQL with credentials.
set +x
set -euo pipefail
usage() { echo 'Usage: bash /opt/deploy/provision.sh prepare|seal|--help' >&2; }
refuse() { echo "Provisioning refused: $1" >&2; exit 1; }
case "${1:-}" in
  --help) usage; exit 0 ;;
  prepare|seal) [[ $# == 1 ]] || { usage; exit 2; } ;;
  *) usage; exit 2 ;;
esac

# One restricted alphabet for SQL literals and option-file values. No credentials in argv.
credentials=("${MYSQL_ROOT_PASSWORD:-}" "${MIGRATION_DB_PASSWORD:-}" "${RUNTIME_DB_PASSWORD:-}" "${GUARD_DB_PASSWORD:-}")
for ((i=0; i<${#credentials[@]}; i++)); do
  [[ ${credentials[i]} =~ ^[0-9a-fA-F]{32,64}$ ]] || refuse 'expected independent 32-64 digit hex credentials'
  for ((j=0; j<i; j++)); do
    [[ ${credentials[i]} != "${credentials[j]}" ]] || refuse 'credentials must differ'
  done
done
umask 077
client=$(mktemp /dev/shm/df-client.XXXXXXXX)
trap 'rm -f -- "$client"' EXIT
printf '[client]\npassword=%s\n' "$MYSQL_ROOT_PASSWORD" > "$client"
run_sql() {
  mysql --defaults-extra-file="$client" --protocol=socket --user=root --database=sql_manager --batch --skip-column-names "$@"
}
check() { [[ $(run_sql --execute="$1") == 1 ]] || refuse "$2"; }
check "SELECT @@log_bin=0 AND @@require_secure_transport=1 AND @@partial_revokes=0 AND DATABASE()='sql_manager'" 'unexpected installation server settings'
check "SELECT COUNT(*)=0 FROM performance_schema.threads WHERE PROCESSLIST_USER IN ('etl_mig','etl_rt','etl_guard')" 'stop the application before provisioning'

if [[ $1 == prepare ]]; then
  check 'SELECT COUNT(*)=0 FROM information_schema.tables WHERE table_schema=DATABASE()' 'expected an empty database'
  check "SELECT COUNT(*)=0 FROM mysql.user WHERE User IN ('etl_mig','etl_rt','etl_guard')" 'installation accounts exist'
  # Escape the underscore in a database-level grant (MySQL wildcard with partial_revokes=OFF).
  if ! run_sql 2>/dev/null <<SQL
CREATE USER 'etl_mig'@'%' IDENTIFIED BY '${MIGRATION_DB_PASSWORD}' REQUIRE SSL;
CREATE USER 'etl_rt'@'%' IDENTIFIED BY '${RUNTIME_DB_PASSWORD}' REQUIRE SSL ACCOUNT LOCK;
CREATE USER 'etl_guard'@'%' IDENTIFIED BY '${GUARD_DB_PASSWORD}' REQUIRE SSL ACCOUNT LOCK;
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES, TRIGGER ON \`sql\\_manager\`.* TO 'etl_mig'@'%';
SQL
  then
    refuse 'account setup failed; inspect the isolated installation, do not replay on an existing database'
  fi
  echo 'INSTALL_ACCOUNTS_PREPARED'
  exit 0
fi

check "SELECT COUNT(*)=2 FROM mysql.user WHERE User IN ('etl_rt','etl_guard') AND Host='%' AND account_locked='Y'" 'expected locked runtime and maintenance accounts'
check "SELECT COUNT(*)=1 FROM t_management_schema_version WHERE scope='management' AND schema_version=13 AND minimum_runtime_version=7" 'unexpected schema marker'
check "SELECT COUNT(*)=1 FROM t_runtime_owner WHERE scope='management-runtime-v1' AND state='UNCLEAN'" 'owner not claimed by installer'
check "SELECT COUNT(*)=1 FROM t_sys_user WHERE role='ADMIN' AND status=1 AND deleted=0" 'expected one active initial administrator'
check "SELECT COUNT(*)=20 FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND definer='etl_mig@%'" 'missing append-only triggers'
# The locked migration principal remains the trigger definer. No automatic owner clearing.
run_sql < /opt/deploy/seal.sql
check "SELECT COUNT(*)=1 FROM mysql.user WHERE User='etl_mig' AND Host='%' AND account_locked='Y'" 'migration account not locked'
echo 'INSTALL_ACCOUNTS_SEALED'
