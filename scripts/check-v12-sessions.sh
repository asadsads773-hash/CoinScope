#!/usr/bin/env bash
# Read-only counts for the two QuantLiveRepository environments.
set -euo pipefail
counts=$(docker exec -i coinscope-mysql-1 sh -ec 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --batch --skip-column-names --user="$MYSQL_USER" "$MYSQL_DATABASE"' <<'SQL'
START TRANSACTION READ ONLY;
SELECT CONCAT((SELECT COUNT(*) FROM quant_live_session WHERE active_key IS NOT NULL),',',
              (SELECT COUNT(*) FROM quant_real_session WHERE active_key IS NOT NULL));
ROLLBACK;
SQL
)
[[ "$counts" =~ ^[0-9]+,[0-9]+$ ]]
printf 'Active demo,real = %s\n' "$counts"
test "$counts" = 0,0
