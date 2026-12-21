#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST_FILE="$SCRIPT_DIR/manifest.json"
SUMS_FILE="$SCRIPT_DIR/SHA256SUMS"
COMPOSE_RELEASE_FILE="$SCRIPT_DIR/compose.release.yaml"
MIGRATION_FILE="$SCRIPT_DIR/migrations/V12_22__price_behavior_research.sql"
ACTION=${1:-}
shift || true
CONFIG=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        --config) CONFIG="${2:-}"; shift 2 ;;
        *) printf 'unknown argument: %s\n' "$1" >&2; exit 2 ;;
    esac
done
[ -n "$CONFIG" ] || { printf 'usage: release.sh check|plan|apply|verify|rollback --config /path/to/release.env\n' >&2; exit 2; }
[ -f "$CONFIG" ] || { printf 'BLOCKED: config file not found: %s\n' "$CONFIG" >&2; exit 1; }
set -a
# shellcheck disable=SC1090
. "$CONFIG"
set +a

info() { printf '%s\n' "$*"; }
fail() { printf 'BLOCKED: %s\n' "$*" >&2; exit 1; }

require_file() {
    [ -f "$1" ] || fail "missing required file: $1"
}

check_sums() {
    python3 - "$SCRIPT_DIR" "$SUMS_FILE" <<'PY'
import hashlib, pathlib, sys
root = pathlib.Path(sys.argv[1]).resolve()
sums = pathlib.Path(sys.argv[2])
if not sums.is_file():
    raise SystemExit('missing SHA256SUMS')
seen = set()
for line in sums.read_text(encoding='utf-8').splitlines():
    if not line.strip():
        continue
    digest, relative = line.split('  ', 1)
    target = (root / relative).resolve()
    if root not in target.parents and target != root:
        raise SystemExit(f'path escapes package: {relative}')
    if not target.is_file():
        raise SystemExit(f'missing checksum target: {relative}')
    actual = hashlib.sha256(target.read_bytes()).hexdigest()
    if actual != digest:
        raise SystemExit(f'checksum mismatch: {relative}')
    seen.add(relative)
print(f'checksums verified: {len(seen)} files')
PY
}

check_candidate_fields() {
    python3 - "$MANIFEST_FILE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
required = ['schemaVersion', 'releaseId', 'task', 'status', 'platform', 'target', 'change',
            'source', 'compatibility', 'images', 'artifacts', 'migrations', 'verification']
missing = [key for key in required if key not in m]
if missing:
    raise SystemExit('manifest missing keys: ' + ', '.join(missing))
if m.get('task') != '22':
    raise SystemExit('manifest.task must be 22')
change = m.get('change') or {}
if set(change.get('affectedServices', [])) != {'backend', 'frontend'}:
    raise SystemExit('affectedServices must be exactly backend and frontend')
if change.get('restartTradingCore') is not False:
    raise SystemExit('restartTradingCore must be false')
if not change.get('tradingImpact'):
    raise SystemExit('tradingImpact explanation is required')
if not change.get('rollbackStrategy'):
    raise SystemExit('rollbackStrategy is required')
compat = m.get('compatibility') or {}
if compat.get('taskType') != 'PRICE_BEHAVIOR':
    raise SystemExit('compatibility.taskType must be PRICE_BEHAVIOR')
flags = compat.get('featureFlags') or {}
for flag in ('COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED', 'COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED',
             'COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED'):
    if flags.get(flag) is not False:
        raise SystemExit(f'{flag} must default to false')
for section in ('backend', 'backendRollback', 'frontend', 'frontendRollback'):
    image = (m.get('images') or {}).get(section)
    if not isinstance(image, dict):
        raise SystemExit(f'images.{section} is required')
if not any(item.get('file') == 'migrations/V12_22__price_behavior_research.sql'
           for item in (m.get('migrations') or [])):
    raise SystemExit('manifest must declare V12_22__price_behavior_research.sql')
print('candidate manifest structure verified')
PY
}

check_migration_checksum() {
    python3 - "$MANIFEST_FILE" "$MIGRATION_FILE" <<'PY'
import hashlib, json, pathlib, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
migration = pathlib.Path(sys.argv[2])
actual = hashlib.sha256(migration.read_bytes()).hexdigest()
declared = (m.get('migrations') or [{}])[0].get('sha256')
if not declared:
    raise SystemExit('manifest migration sha256 is required')
if actual != declared:
    raise SystemExit('migration checksum does not match manifest')
print('migration checksum verified')
PY
}

check_deployable_evidence() {
    python3 - "$MANIFEST_FILE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
if m.get('status') != 'DEPLOYABLE':
    raise SystemExit('manifest.status is not DEPLOYABLE')
verification = m.get('verification') or {}
for key in ('backendTargetedTests', 'backendFullPackage', 'frontendTypecheck',
            'frontendUnitTests', 'frontendBuild', 'browserTests',
            'migrationDdlRehearsal', 'dockerAvailable', 'isolatedDeploy', 'rollbackRehearsal',
            'reUpgradeRehearsal'):
    value = verification.get(key)
    if isinstance(value, dict):
        if value.get('failed', 0) != 0 or value.get('errors', 0) != 0:
            raise SystemExit(f'verification.{key} contains failures')
        if value.get('passed', 0) <= 0:
            raise SystemExit(f'verification.{key} has no passing evidence')
    elif value is not True:
        raise SystemExit(f'verification.{key} must be true')
if verification.get('deployable') is not True:
    raise SystemExit('verification.deployable must be true')
for section in ('backend', 'backendRollback', 'frontend', 'frontendRollback'):
    image = (m.get('images') or {}).get(section) or {}
    image_id = image.get('imageId')
    if not isinstance(image_id, str) or not image_id.startswith('sha256:'):
        raise SystemExit(f'images.{section}.imageId is not a real image ID')
    if image.get('digest') is None and image.get('archiveSha256') is None:
        raise SystemExit(f'images.{section} lacks digest and verified archive')
print('deployable evidence verified')
PY
}

check_preflight() {
    [ -n "${RELEASE_PREFLIGHT_EVIDENCE_FILE:-}" ] || fail "RELEASE_PREFLIGHT_EVIDENCE_FILE is required"
    require_file "$RELEASE_PREFLIGHT_EVIDENCE_FILE"
    python3 - "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding='utf-8'))
if data.get('readOnly') is not True or data.get('readOnlySql') is not True or data.get('readOnlyRequests') is not True:
    raise SystemExit('preflight evidence must be read-only')
keys = ['activeSimulatedSessions', 'activeLiveSessions', 'positions', 'pendingOrders', 'inFlightTasks']
for key in keys:
    value = data.get(key)
    if not isinstance(value, int) or value < 0:
        raise SystemExit(f'preflight {key} must be a non-negative integer')
    if value != 0:
        raise SystemExit(f'preflight {key}={value}; resolve impact before release')
print('read-only trading-impact preflight passed')
PY
}

docker_compose() {
    : "${RELEASE_BASE_COMPOSE_FILES:?Set RELEASE_BASE_COMPOSE_FILES}"
    : "${COMPOSE_PROJECT_NAME:?Set COMPOSE_PROJECT_NAME}"
    : "${RELEASE_ENV_FILE:?Set RELEASE_ENV_FILE}"
    case "$RELEASE_BASE_COMPOSE_FILES" in
        *" "*) fail "RELEASE_BASE_COMPOSE_FILES must name exactly one base compose file" ;;
    esac
    require_file "$RELEASE_BASE_COMPOSE_FILES"
    require_file "$RELEASE_ENV_FILE"
    if [ -n "${RELEASE_RUNTIME_BIN:-}" ]; then RUNTIME="$RELEASE_RUNTIME_BIN"; else RUNTIME=docker; fi
    "$RUNTIME" compose --project-name "$COMPOSE_PROJECT_NAME" --env-file "$RELEASE_ENV_FILE" \
        -f "$RELEASE_BASE_COMPOSE_FILES" -f "$COMPOSE_RELEASE_FILE" "$@"
}

require_docker() {
    command -v docker >/dev/null 2>&1 || fail "docker is not available"
    docker info >/dev/null 2>&1 || fail "docker daemon is not available"
}

check() {
    require_file "$MANIFEST_FILE"
    require_file "$SUMS_FILE"
    require_file "$COMPOSE_RELEASE_FILE"
    require_file "$MIGRATION_FILE"
    check_candidate_fields
    check_migration_checksum
    check_sums
    check_preflight
    require_docker
    docker_compose config --format json >/dev/null
    info "check: PASS"
}

plan() {
    check_candidate_fields
    check_migration_checksum
    info "plan:"
    info "  1. verify read-only preflight: 0 active sessions/positions/orders/in-flight tasks"
    info "  2. apply migrations/V12_22__price_behavior_research.sql (idempotent CREATE TABLE IF NOT EXISTS)"
    info "  3. deploy backend and frontend with READ/RUN/SCHEDULE flags false"
    info "  4. verify health, original /quant-research price tab and /api/crypto/opportunities"
    info "  5. enable COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED and verify disabled/empty state"
    info "  6. enable RUN and PRICE_BEHAVIOR type; submit one task and reopen it by task id"
    info "  7. disable the type independently, verify new submissions are rejected and results remain readable"
    info "  8. enable SCHEDULE only after manual and disable checks; record a real close-period run"
    info "rollback: disable all new flags and the PRICE_BEHAVIOR type, restore previous images, keep all six new tables and rows"
}

apply() {
    check
    check_deployable_evidence
    case "${MIGRATION_ALREADY_APPLIED:-NO}" in
        YES) info "migration: operator confirmed already applied" ;;
        *)
            [ -n "${MIGRATION_APPLY_COMMAND:-}" ] || fail "apply requires MIGRATION_ALREADY_APPLIED=YES or MIGRATION_APPLY_COMMAND"
            sh -c "$MIGRATION_APPLY_COMMAND" || fail "migration command failed"
            info "migration: command completed; verify tables before continuing"
            ;;
    esac
    docker_compose up -d --no-deps backend frontend
    info "apply: services started with PRICE_BEHAVIOR flags off; run verify"
}

verify() {
    : "${BACKEND_PORT:?Set BACKEND_PORT}"
    : "${FRONTEND_PORT:?Set FRONTEND_PORT}"
    if [ -z "${API_VERIFY_COOKIE_FILE:-}" ] || [ ! -f "$API_VERIFY_COOKIE_FILE" ]; then
        fail "API_VERIFY_COOKIE_FILE is required to verify the authenticated price behavior API"
    fi
    backend="http://127.0.0.1:${BACKEND_PORT}"
    frontend="http://127.0.0.1:${FRONTEND_PORT}"
    curl -fsS --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" "$backend/actuator/health" \
        | grep -q '"status":"UP"' || fail "backend health is not UP"
    curl -fsS --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" "$frontend/quant-research?tab=price" >/dev/null \
        || fail "frontend price tab is unavailable"
    status=$(curl -sS -o /tmp/v12-22-opportunities.json -w '%{http_code}' --max-time 10 \
        -b "$API_VERIFY_COOKIE_FILE" "$frontend/api/crypto/opportunities")
    case "$status" in
        200) ;;
        401|403) fail "API verification cookie is not an authorized research account" ;;
        *) fail "unexpected /api/crypto/opportunities status $status" ;;
    esac
    body=$(curl -fsS --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
        -b "$API_VERIFY_COOKIE_FILE" "$frontend/api/quant/research/price-behavior/status")
    printf '%s' "$body" | grep -q '"taskType":"PRICE_BEHAVIOR"' \
        || fail "price behavior status did not report taskType=PRICE_BEHAVIOR"
    printf '%s' "$body" | grep -q '"enabled"' || fail "price behavior status lacks enabled flag"
    summary=$(curl -fsS --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
        -b "$API_VERIFY_COOKIE_FILE" "$frontend/api/quant/research/price-behavior/summary")
    printf '%s' "$summary" | grep -q '"scope":"PRICE_BEHAVIOR"' \
        || fail "price behavior summary response scope mismatch"
    info "verify: PASS (health, original routes, authenticated status and summary)"
    info "manual: confirm rollback toggles, drill-down from summary to observation/input window, pending/gap separation"
}

rollback() {
    check_candidate_fields
    : "${BACKEND_OLD_IMAGE:?Set BACKEND_OLD_IMAGE}"
    : "${FRONTEND_OLD_IMAGE:?Set FRONTEND_OLD_IMAGE}"
    if [ "${TASK_TYPE_DISABLED:-NO}" != "YES" ]; then
        [ -n "${DISABLE_TASK_TYPE_COMMAND:-}" ] || fail "rollback requires TASK_TYPE_DISABLED=YES or DISABLE_TASK_TYPE_COMMAND"
        sh -c "$DISABLE_TASK_TYPE_COMMAND" || fail "disable task type command failed"
    fi
    info "rollback: setting all price behavior flags off; keeping all six new tables"
    COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED=false
    COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED=false
    COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED=false
    export COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED \
        COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE"
    FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE"
    export BACKEND_IMAGE FRONTEND_IMAGE
    require_docker
    docker_compose up -d --no-deps backend frontend
    info "rollback: old images started; tables and records retained; re-run verify and re-upgrade rehearsal"
}

case "$ACTION" in
    check) check ;;
    plan) plan ;;
    apply) apply ;;
    verify) verify ;;
    rollback) rollback ;;
    *) fail "usage: release.sh check|plan|apply|verify|rollback" ;;
esac
