#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST_FILE="$SCRIPT_DIR/manifest.json"
SUMS_FILE="$SCRIPT_DIR/SHA256SUMS"
COMPOSE_RELEASE_FILE="$SCRIPT_DIR/compose.release.yaml"
ACTION=${1:-}

info() { printf '%s\n' "$*"; }
fail() { printf 'BLOCKED: %s\n' "$*" >&2; exit 1; }

require_file() {
    [ -f "$1" ] || fail "missing required file: $1"
}

manifest_value() {
    python3 - "$MANIFEST_FILE" "$1" <<'PY'
import json, sys
path = sys.argv[2].split('.')
value = json.load(open(sys.argv[1], encoding='utf-8'))
for item in path:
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
required = ['schemaVersion', 'releaseId', 'task', 'platform', 'target', 'change',
            'source', 'compatibility', 'images', 'artifacts', 'migrations', 'verification']
missing = [key for key in required if key not in m]
if missing:
    raise SystemExit('manifest missing keys: ' + ', '.join(missing))
if m.get('task') != '17':
    raise SystemExit('manifest.task must be 17')
if set(m.get('change', {}).get('affectedServices', [])) != {'backend', 'frontend'}:
    raise SystemExit('affectedServices must be exactly backend and frontend')
if m.get('change', {}).get('restartTradingCore') is not False:
    raise SystemExit('restartTradingCore must be false')
if not m.get('change', {}).get('tradingImpact'):
    raise SystemExit('tradingImpact explanation is required')
if not m.get('change', {}).get('rollbackStrategy'):
    raise SystemExit('rollbackStrategy is required')
for section in ('release', 'rollback'):
    image = (m.get('images') or {}).get(section)
    if not isinstance(image, dict):
        raise SystemExit(f'images.{section} is required')
print('candidate manifest structure verified')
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
            'migrationDdlRehearsal', 'dockerAvailable', 'isolatedDeploy', 'rollbackRehearsal'):
    value = verification.get(key)
    if isinstance(value, dict):
        if value.get('failed', 0) != 0 or value.get('errors', 0) != 0:
            raise SystemExit(f'verification.{key} contains failures')
        if value.get('passed', 0) <= 0:
            raise SystemExit(f'verification.{key} has no passing evidence')
    elif value is not True:
        raise SystemExit(f'verification.{key} must be true')
for section in ('release', 'rollback'):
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
    [ -f "$RELEASE_PREFLIGHT_EVIDENCE_FILE" ] || fail "preflight evidence file not found"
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
    [ -f "$RELEASE_BASE_COMPOSE_FILES" ] || fail "base compose file not found: $RELEASE_BASE_COMPOSE_FILES"
    if [ -n "${RELEASE_RUNTIME_BIN:-}" ]; then RUNTIME="$RELEASE_RUNTIME_BIN"; else RUNTIME=docker; fi
    "$RUNTIME" compose --project-name "$COMPOSE_PROJECT_NAME" --env-file "$RELEASE_ENV_FILE" \
        -f "$RELEASE_BASE_COMPOSE_FILES" -f "$COMPOSE_RELEASE_FILE" "$@"
}

check() {
    require_file "$MANIFEST_FILE"
    require_file "$SUMS_FILE"
    require_file "$COMPOSE_RELEASE_FILE"
    require_file "$SCRIPT_DIR/migrations/V12_17__quant_equity_snapshot.sql"
    check_candidate_fields
    check_sums
    python3 - "$MANIFEST_FILE" "$SCRIPT_DIR/migrations/V12_17__quant_equity_snapshot.sql" <<'PY'
import hashlib, json, pathlib, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
migration = pathlib.Path(sys.argv[2])
actual = hashlib.sha256(migration.read_bytes()).hexdigest()
declared = (m.get('migrations') or [{}])[0].get('sha256')
if actual != declared:
    raise SystemExit('migration checksum does not match manifest')
print('migration checksum verified')
PY
    check_preflight
    command -v docker >/dev/null 2>&1 || fail "docker is not available"
    docker info >/dev/null 2>&1 || fail "docker daemon is not available"
    docker_compose config --format json >/dev/null
    info "check: PASS"
}

plan() {
    check_candidate_fields
    info "plan:"
    info "  1. apply migrations/V12_17__quant_equity_snapshot.sql"
    info "  2. deploy backend and frontend images"
    info "  3. verify health and read-only endpoints with all equity switches off"
    info "  4. enable COINSCOPE_EQUITY_SAMPLING_ENABLED=true (demo only)"
    info "  5. verify one bucket; optionally enable COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED=true"
    info "  6. enable COINSCOPE_EQUITY_READ_ENABLED=true only after samples are verified"
    info "rollback: disable all equity switches, restore previous images, keep table and seven-day page"
}

apply() {
    check
    check_deployable_evidence
    docker_compose up -d --no-deps backend frontend
    info "apply: services started; run verify"
}

verify() {
    : "${BACKEND_PORT:?Set BACKEND_PORT}"
    base="http://127.0.0.1:${BACKEND_PORT}"
    curl -fsS --max-time 10 "$base/actuator/health" | grep -q '"status":"UP"' || fail "backend health is not UP"
    for path in /api/quant/live/equity-history /api/quant/real/equity-history; do
        status=$(curl -sS -o /tmp/v12-17-equity-verify.json -w '%{http_code}' --max-time 10 "$base$path")
        case "$status" in
            200|401|403) info "verify $path -> $status" ;;
            *) fail "unexpected status $status for $path" ;;
        esac
    done
    info "verify: PASS"
}

rollback() {
    check_candidate_fields
    : "${BACKEND_OLD_IMAGE:?Set BACKEND_OLD_IMAGE}"
    : "${FRONTEND_OLD_IMAGE:?Set FRONTEND_OLD_IMAGE}"
    info "rollback: setting all equity switches off; keeping quant_equity_snapshot"
    COINSCOPE_EQUITY_SAMPLING_ENABLED=false
    COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED=false
    COINSCOPE_EQUITY_READ_ENABLED=false
    export COINSCOPE_EQUITY_SAMPLING_ENABLED COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED COINSCOPE_EQUITY_READ_ENABLED
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE"
    FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE"
    export BACKEND_IMAGE FRONTEND_IMAGE
    docker_compose up -d --no-deps backend frontend
    info "rollback: old images started; database table retained"
}

case "$ACTION" in
    check) check ;;
    plan) plan ;;
    apply) apply ;;
    verify) verify ;;
    rollback) rollback ;;
    *) fail "usage: release.sh check|plan|apply|verify|rollback" ;;
esac
