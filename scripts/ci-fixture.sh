#!/usr/bin/env bash
# Sourced only by CI's disposable Linux jobs; there is no mode for an existing database.
set -euo pipefail
shopt -s inherit_errexit
umask 077
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_OS:-} == Linux ]]
ci_root=$(mktemp -d "$RUNNER_TEMP/ci.XXXXXXXX")
ci_containers=()
ci_children=()
cleanup() {
  local pid id
  for pid in "${ci_children[@]}"; do
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  done
  for id in "${ci_containers[@]}"; do
    docker rm -fv "$id" >/dev/null
  done
}
trap cleanup EXIT

# Only use the jar built in this run. upload-artifact keeps the common repo-relative root.
ci_jar() {
  local module=$1 manifest="artifacts/$1-manifest.json" file digest
  file=$(jq -er --arg sha "$GITHUB_SHA" --arg module "$module" \
    'select(.module==$module and .gitSha==$sha and (.files|length)==1) | .files[0].path' "$manifest")
  [[ $file == sql-manager-"$module"/target/sql-manager-"$module"-*.jar && -s $file && ! -L $file ]]
  digest=$(sha256sum "$file")
  [[ ${digest%% *} == "$(jq -er '.files[0].sha256' "$manifest")" ]]
  realpath "$file"
}

# The browser must use this commit's real build, not a dev server or a fallback index.
ci_dist() {
  local manifest=artifacts/frontend-manifest.json
  jq -er --arg sha "$GITHUB_SHA" '
    select(.module=="frontend" and .gitSha==$sha and .tests.vitest.numPassedTests>0
      and any(.files[]; .path=="sql-manager-frontend/dist/index.html")) |
    .files[] | "\(.sha256)  \(.path)"' "$manifest" | sha256sum --check --strict --quiet
}

# Each case gets a different, ephemeral cluster. No input URLs, mounted data or default host ports.
ci_pg() {
  local db=$1 id endpoint ready=0
  case $db in
    r9_fixture) pg_name=r9q- ;;
    df28_it) pg_name=df28- ;;
    ui_fixture) pg_name=ci-ui- ;;
    *) return 2 ;;
  esac
  pg_name+=$(openssl rand -hex 10)
  pg_password=$(openssl rand -hex 32)
  echo "::add-mask::$pg_password"
  id=$(POSTGRES_PASSWORD="$pg_password" docker run --rm -d --name "$pg_name" \
    --publish 127.0.0.1::5432 -e POSTGRES_PASSWORD -e POSTGRES_DB="$db" \
    postgres:16 -c shared_preload_libraries=pg_stat_statements)
  ci_containers+=("$id")
  docker image inspect --format 'PG16 fixture {{index .RepoDigests 0}}' "$(docker inspect --format '{{.Image}}' "$id")"
  endpoint=$(docker port "$id" 5432/tcp)
  [[ $endpoint =~ ^127\.0\.0\.1:([0-9]+)$ ]]
  pg_port=${BASH_REMATCH[1]}
  (( pg_port > 1024 && pg_port != 5432 && pg_port != 3306 ))
  for _ in {1..60}; do
    if docker exec "$id" pg_isready -q -h 127.0.0.1 -U postgres -d "$db"; then
      ready=1
      break
    fi
    sleep 1
  done
  (( ready ))
  # Fail if there is any pre-existing business state, another user session or a prepared transaction.
  local empty
  empty=$(docker exec "$id" psql -XAtq -v ON_ERROR_STOP=1 -U postgres -d "$db" -c "
    SELECT current_setting('server_version_num')::int / 10000 = 16
      AND NOT EXISTS (SELECT FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema'))
      AND NOT EXISTS (SELECT FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid())
      AND NOT EXISTS (SELECT FROM pg_prepared_xacts)")
  [[ $empty == t ]]
  # Only the R9 harness needs postgres itself (it creates a role and an extension).
  if [[ $db != r9_fixture ]]; then
    pg_password=$(openssl rand -hex 32)
    echo "::add-mask::$pg_password"
    docker exec -i "$id" psql -Xq -v ON_ERROR_STOP=1 -U postgres -d "$db" <<SQL
CREATE ROLE ci_owner LOGIN PASSWORD '$pg_password';
ALTER DATABASE $db OWNER TO ci_owner;
SQL
    if [[ $db == df28_it ]]; then
      docker exec "$id" psql -Xq -v ON_ERROR_STOP=1 -U postgres -d "$db" \
        -c 'GRANT EXECUTE ON FUNCTION pg_control_system() TO ci_owner'
    fi
    local rights
    rights=$(docker exec "$id" psql -XAtq -v ON_ERROR_STOP=1 -U ci_owner -d "$db" -c "
      SELECT NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole
        AND has_schema_privilege(current_user, 'public', 'CREATE')
        AND has_database_privilege(current_user, current_database(), 'CREATE')
        AND (current_database() <> 'df28_it' OR has_function_privilege('pg_control_system()', 'EXECUTE'))
      FROM pg_roles WHERE rolname=current_user")
    [[ $rights == t ]]
  fi
}
