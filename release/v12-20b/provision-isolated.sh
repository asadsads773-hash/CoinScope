#!/usr/bin/env bash
set -euo pipefail

read_secret() {
  local path="$1"
  local value
  value="$(cat "$path")"
  if [[ ! "$value" =~ ^[A-Za-z0-9_-]{16,128}$ ]]; then
    echo "isolated secret at $path must be 16-128 URL-safe characters" >&2
    exit 1
  fi
  printf '%s' "$value"
}

require_identifier() {
  local name="$1"
  local value="$2"
  if [[ ! "$value" =~ ^[A-Za-z0-9_]{1,32}$ ]]; then
    echo "invalid isolated identifier for $name" >&2
    exit 1
  fi
}

database="${RESEARCH_DB_NAME:-coinscope_research}"
migration_user="${RESEARCH_MIGRATION_DB_USER:-research_migration}"
api_user="${RESEARCH_API_DB_USER:-research_api}"
worker_user="${RESEARCH_WORKER_DB_USER:-research_worker}"
require_identifier RESEARCH_DB_NAME "$database"
require_identifier RESEARCH_MIGRATION_DB_USER "$migration_user"
require_identifier RESEARCH_API_DB_USER "$api_user"
require_identifier RESEARCH_WORKER_DB_USER "$worker_user"

root_password="$(read_secret /run/secrets/research_mysql_root_password)"
migration_password="$(read_secret /run/secrets/research_migration_db_password)"
api_password="$(read_secret /run/secrets/research_api_db_password)"
worker_password="$(read_secret /run/secrets/research_worker_db_password)"

mysql --protocol=socket -uroot -p"$root_password" <<SQL
CREATE DATABASE IF NOT EXISTS \`$database\` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
CREATE USER IF NOT EXISTS '$migration_user'@'%' IDENTIFIED BY '$migration_password';
ALTER USER '$migration_user'@'%' IDENTIFIED BY '$migration_password';
CREATE USER IF NOT EXISTS '$api_user'@'%' IDENTIFIED BY '$api_password';
ALTER USER '$api_user'@'%' IDENTIFIED BY '$api_password';
CREATE USER IF NOT EXISTS '$worker_user'@'%' IDENTIFIED BY '$worker_password';
ALTER USER '$worker_user'@'%' IDENTIFIED BY '$worker_password';
GRANT ALL PRIVILEGES ON \`$database\`.* TO '$migration_user'@'%';
GRANT SELECT, INSERT ON \`$database\`.research_inputs TO '$api_user'@'%';
GRANT SELECT, INSERT, UPDATE ON \`$database\`.research_jobs TO '$api_user'@'%';
GRANT SELECT, INSERT ON \`$database\`.research_events TO '$api_user'@'%';
GRANT SELECT, INSERT ON \`$database\`.research_results TO '$api_user'@'%';
GRANT SELECT, UPDATE ON \`$database\`.research_worker_lanes TO '$api_user'@'%';
GRANT SELECT ON \`$database\`.research_workers TO '$api_user'@'%';
GRANT SELECT ON \`$database\`.schema_migrations TO '$api_user'@'%';
GRANT SELECT ON \`$database\`.research_inputs TO '$worker_user'@'%';
GRANT SELECT, UPDATE ON \`$database\`.research_jobs TO '$worker_user'@'%';
GRANT SELECT, INSERT ON \`$database\`.research_events TO '$worker_user'@'%';
GRANT SELECT, INSERT ON \`$database\`.research_results TO '$worker_user'@'%';
GRANT SELECT, INSERT ON \`$database\`.research_checkpoints TO '$worker_user'@'%';
GRANT SELECT, UPDATE ON \`$database\`.research_worker_lanes TO '$worker_user'@'%';
GRANT SELECT, INSERT, UPDATE ON \`$database\`.research_workers TO '$worker_user'@'%';
GRANT SELECT ON \`$database\`.schema_migrations TO '$worker_user'@'%';
FLUSH PRIVILEGES;
SQL
