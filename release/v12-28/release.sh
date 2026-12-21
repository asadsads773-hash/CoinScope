#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST_FILE="$SCRIPT_DIR/manifest.json"
SUMS_FILE="$SCRIPT_DIR/SHA256SUMS"
COMPOSE_RELEASE_FILE="$SCRIPT_DIR/compose.release.yaml"
MIGRATION="$SCRIPT_DIR/migrations/V12_28__quant_strategy_lifecycle.sql"
MIGRATION_EVIDENCE="$SCRIPT_DIR/migrations/V12_28B__strategy_lifecycle_evidence.sql"
ACTION=${1:-}

info() { printf '%s\n' "$*"; }
fail() { printf 'BLOCKED: %s\n' "$*" >&2; exit 1; }
require_file() { [ -f "$1" ] || fail "missing required file: $1"; }

manifest_value() {
    python3 - "$MANIFEST_FILE" "$1" <<'PY'
import json, sys
value = json.load(open(sys.argv[1], encoding='utf-8'))
for item in sys.argv[2].split('.'):
    if not isinstance(value, dict) or item not in value:
        raise SystemExit(2)
    value = value[item]
if isinstance(value, bool):
    print('true' if value else 'false')
elif value is None:
    print('null')
else:
    print(value)
PY
}

check_sums() {
    python3 - "$SCRIPT_DIR" "$SUMS_FILE" <<'PY'
import hashlib, pathlib, sys
root = pathlib.Path(sys.argv[1]).resolve()
sums = pathlib.Path(sys.argv[2])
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
    if hashlib.sha256(target.read_bytes()).hexdigest() != digest:
        raise SystemExit(f'checksum mismatch: {relative}')
    seen.add(relative)
print(f'checksums verified: {len(seen)} files')
PY
}

check_candidate_fields() {
    python3 - "$MANIFEST_FILE" "$MIGRATION" "$MIGRATION_EVIDENCE" <<'PY'
import hashlib, json, pathlib, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
required = ['schemaVersion', 'releaseId', 'task', 'platform', 'target', 'change',
            'source', 'compatibility', 'images', 'artifacts', 'migrations', 'verification']
missing = [key for key in required if key not in m]
if missing:
    raise SystemExit('manifest missing keys: ' + ', '.join(missing))
if m.get('task') != '28':
    raise SystemExit('manifest.task must be 28')
if set(m.get('change', {}).get('affectedServices', [])) != {'backend', 'frontend'}:
    raise SystemExit('affectedServices must be exactly backend and frontend')
if m.get('change', {}).get('restartTradingCore') is not True:
    raise SystemExit('item 28 changes the Java trading gate and must declare restartTradingCore=true')
for key in ('tradingImpact', 'rollbackStrategy'):
    if not isinstance(m.get('change', {}).get(key), str) or not m['change'][key].strip():
        raise SystemExit(f'change.{key} is required')
for section in ('release', 'rollback'):
    if not isinstance((m.get('images') or {}).get(section), dict):
        raise SystemExit(f'images.{section} is required')
migrations = m.get('migrations') or []
expected = [
    'migrations/V12_28__quant_strategy_lifecycle.sql',
    'migrations/V12_28B__strategy_lifecycle_evidence.sql',
]
if [item.get('path') for item in migrations] != expected:
    raise SystemExit('manifest migration paths mismatch')
for declared, raw in zip(migrations, sys.argv[2:]):
    migration = pathlib.Path(raw)
    if not migration.is_file():
        raise SystemExit(f"missing migration: {declared.get('path')}")
    if hashlib.sha256(migration.read_bytes()).hexdigest() != declared.get('sha256'):
        raise SystemExit(f"migration checksum does not match manifest: {declared.get('path')}")
print('candidate manifest structure and migrations verified')
PY
}

check_deployable_evidence() {
    python3 - "$MANIFEST_FILE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
if m.get('status') != 'DEPLOYABLE':
    raise SystemExit('manifest.status is not DEPLOYABLE')
v = m.get('verification') or {}
for key in ('backendTargetedTests', 'backendFullPackage', 'frontendTypecheck',
            'frontendUnitTests', 'frontendBuild', 'browserTests',
            'migrationDdlRehearsal', 'dockerAvailable', 'isolatedDeploy', 'rollbackRehearsal'):
    value = v.get(key)
    if isinstance(value, dict):
        if value.get('failed', 0) != 0 or value.get('errors', 0) != 0 or value.get('passed', 0) <= 0:
            raise SystemExit(f'verification.{key} has no clean passing evidence')
    elif value is not True:
        raise SystemExit(f'verification.{key} must be true')
if v.get('deployable') is not True:
    raise SystemExit('verification.deployable must be true')
for section in ('release', 'rollback'):
    image = (m.get('images') or {}).get(section) or {}
    if not str(image.get('imageId') or '').startswith('sha256:'):
        raise SystemExit(f'images.{section}.imageId is not a verified image ID')
    if image.get('digest') is None and image.get('archiveSha256') is None:
        raise SystemExit(f'images.{section} lacks digest or verified archive')
print('deployable evidence verified')
PY
}

check_preflight() {
    [ -n "${RELEASE_PREFLIGHT_EVIDENCE_FILE:-}" ] || fail "RELEASE_PREFLIGHT_EVIDENCE_FILE is required"
    [ -f "$RELEASE_PREFLIGHT_EVIDENCE_FILE" ] || fail "preflight evidence file not found"
    python3 - "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding='utf-8'))
if data.get('readOnly') is not True or data.get('readOnlySql') is not True or data.get('readOnlyRequests') is not True:
    raise SystemExit('preflight evidence must be read-only')
for key in ['activeSimulatedSessions', 'activeLiveSessions', 'positions', 'pendingOrders', 'inFlightTasks']:
    value = data.get(key)
    if not isinstance(value, int) or value < 0:
        raise SystemExit(f'preflight {key} must be a non-negative integer')
    if value != 0:
        raise SystemExit(f'preflight {key}={value}; resolve trading impact before restart')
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
    [ -f "$RELEASE_BASE_COMPOSE_FILES" ] || fail "base compose file not found: $RELEASE_BASE_COMPOSE_FILES"
    if [ -n "${RELEASE_RUNTIME_BIN:-}" ]; then RUNTIME="$RELEASE_RUNTIME_BIN"; else RUNTIME=docker; fi
    "$RUNTIME" compose --project-name "$COMPOSE_PROJECT_NAME" --env-file "$RELEASE_ENV_FILE" \
        -f "$RELEASE_BASE_COMPOSE_FILES" -f "$COMPOSE_RELEASE_FILE" "$@"
}

check() {
    require_file "$MANIFEST_FILE"
    require_file "$SUMS_FILE"
    require_file "$COMPOSE_RELEASE_FILE"
    require_file "$MIGRATION"
    check_candidate_fields
    check_sums
    check_preflight
    command -v docker >/dev/null 2>&1 || fail "docker is not available"
    docker info >/dev/null 2>&1 || fail "docker daemon is not available"
    docker_compose config --format json >/dev/null
    info "check: PASS"
}

plan() {
    require_file "$MANIFEST_FILE"
    check_candidate_fields
    info "plan:"
    info "  1. verify zero active trading sessions, positions, pending orders and in-flight tasks"
    info "  2. back up database and record previous backend/frontend image IDs"
    info "  3. apply migrations/V12_28__quant_strategy_lifecycle.sql and V12_28B__strategy_lifecycle_evidence.sql (additive control-plane tables only)"
    info "  4. deploy backend and frontend with COINSCOPE_STRATEGY_LIFECYCLE_ENABLED=false"
    info "  5. verify existing /api/quant/live, /api/quant/real, /live/*, health and unchanged page behavior"
    info "  6. run isolated lifecycle scenarios, then enable COINSCOPE_STRATEGY_LIFECYCLE_ENABLED=true"
    info "  7. verify guest=403, operator lifecycle workflow, pause blocks OPEN and reduce-only close still passes"
    info "rollback: disable lifecycle, restore previous images, retain tables/audit, verify existing routes"
}

apply() {
    check
    check_deployable_evidence
    docker_compose up -d --no-deps backend frontend
    info "apply: services started with lifecycle policy from RELEASE_ENV_FILE; run verify"
}

verify() {
    : "${BACKEND_PORT:?Set BACKEND_PORT}"
    base="http://127.0.0.1:${BACKEND_PORT}"
    curl -fsS --max-time 10 "$base/actuator/health" | grep -q '"status":"UP"' || fail "backend health is not UP"
    status=$(curl -sS -o /tmp/v12-28-lifecycle-verify.json -w '%{http_code}' --max-time 10 \
        "$base/api/quant/research/lifecycle")
    case "$status" in
        401|403) info "verify unauthenticated lifecycle route -> $status" ;;
        *) fail "lifecycle route must reject unauthenticated access, got $status" ;;
    esac
    info "verify: PASS (authenticated operator scenarios require a separate isolated test session)"
}

rollback() {
    : "${BACKEND_OLD_IMAGE:?Set BACKEND_OLD_IMAGE}"
    : "${FRONTEND_OLD_IMAGE:?Set FRONTEND_OLD_IMAGE}"
    COINSCOPE_STRATEGY_LIFECYCLE_ENABLED=false
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE"
    FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE"
    export COINSCOPE_STRATEGY_LIFECYCLE_ENABLED BACKEND_IMAGE FRONTEND_IMAGE
    docker_compose up -d --no-deps backend frontend
    info "rollback: lifecycle disabled and previous images requested; lifecycle tables and audit retained"
}

case "$ACTION" in
    check) check ;;
    plan) plan ;;
    apply) apply ;;
    verify) verify ;;
    rollback) rollback ;;
    *) fail "usage: release.sh check|plan|apply|verify|rollback" ;;
esac
