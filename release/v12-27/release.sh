#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST_FILE="$SCRIPT_DIR/manifest.json"
COMPOSE_RELEASE_FILE="$SCRIPT_DIR/compose.release.yaml"
ACTION=${1:-}

info() { printf '%s\n' "$*"; }
fail() { printf 'BLOCKED: %s\n' "$*" >&2; exit 1; }

require_file() {
    [ -f "$1" ] || fail "missing required file: $1"
}

check_manifest() {
    python3 - "$MANIFEST_FILE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
required = ['schemaVersion', 'releaseId', 'task', 'status', 'platform', 'target', 'change',
            'compatibility', 'images', 'verification']
missing = [key for key in required if key not in m]
if missing:
    raise SystemExit('manifest missing keys: ' + ', '.join(missing))
if m.get('task') != '27':
    raise SystemExit('manifest.task must be 27')
change = m.get('change') or {}
if set(change.get('affectedServices') or []) != {'backend', 'frontend'}:
    raise SystemExit('affectedServices must be exactly backend and frontend')
if change.get('restartTradingCore') is not False:
    raise SystemExit('restartTradingCore must be false')
if not change.get('tradingImpact') or not change.get('rollbackStrategy'):
    raise SystemExit('tradingImpact and rollbackStrategy are required')
compat = m.get('compatibility') or {}
if compat.get('taskType') != 'STRATEGY_COMPETITION':
    raise SystemExit('compatibility.taskType must be STRATEGY_COMPETITION')
flags = compat.get('featureFlags') or {}
if flags.get('COINSCOPE_STRATEGY_COMPETITION_ENABLED') is not False:
    raise SystemExit('strategy competition switch must default to false')
for section in ('backend', 'backendRollback', 'frontend', 'frontendRollback'):
    if not isinstance((m.get('images') or {}).get(section), dict):
        raise SystemExit(f'images.{section} is required')
print('manifest structure verified')
PY
}

check_deployable() {
    python3 - "$MANIFEST_FILE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
if m.get('status') != 'DEPLOYABLE':
    raise SystemExit('manifest.status is not DEPLOYABLE; candidate package cannot be applied')
v = m.get('verification') or {}
if v.get('deployable') is not True:
    raise SystemExit('verification.deployable is not true')
for key in ('browserTests', 'migrationDdlRehearsal', 'dockerAvailable', 'isolatedDeploy',
            'rollbackRehearsal', 'reUpgradeRehearsal'):
    if v.get(key) is not True:
        raise SystemExit(f'verification.{key} must be true')
for section in ('backend', 'backendRollback', 'frontend', 'frontendRollback'):
    image = (m.get('images') or {}).get(section) or {}
    if not isinstance(image.get('imageId'), str) or not image.get('imageId', '').startswith('sha256:'):
        raise SystemExit(f'images.{section}.imageId is not a real image ID')
print('deployable evidence verified')
PY
}

check_preflight() {
    [ -n "${RELEASE_PREFLIGHT_EVIDENCE_FILE:-}" ] || fail "RELEASE_PREFLIGHT_EVIDENCE_FILE is required"
    require_file "$RELEASE_PREFLIGHT_EVIDENCE_FILE"
    python3 - "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding='utf-8'))
if not (d.get('readOnly') is True and d.get('readOnlySql') is True and d.get('readOnlyRequests') is True):
    raise SystemExit('preflight evidence must be read-only')
for key in ('activeSimulatedSessions', 'activeLiveSessions', 'positions', 'pendingOrders', 'inFlightTasks'):
    value = d.get(key)
    if not isinstance(value, int) or value < 0:
        raise SystemExit(f'preflight {key} must be a non-negative integer')
    if value != 0:
        raise SystemExit(f'preflight {key}={value}; resolve impact before release')
print('read-only trading-impact preflight passed')
PY
}

docker_compose() {
    require_file "$COMPOSE_RELEASE_FILE"
    [ -n "${RELEASE_BASE_COMPOSE_FILES:-}" ] || fail "RELEASE_BASE_COMPOSE_FILES is required"
    [ -n "${RELEASE_ENV_FILE:-}" ] || fail "RELEASE_ENV_FILE is required"
    case "$RELEASE_BASE_COMPOSE_FILES" in
        *" "*) fail "RELEASE_BASE_COMPOSE_FILES must name exactly one base compose file" ;;
    esac
    command -v docker >/dev/null 2>&1 || fail "docker is not available"
    docker info >/dev/null 2>&1 || fail "docker daemon is not available"
    docker compose --project-name "$COMPOSE_PROJECT_NAME" --env-file "$RELEASE_ENV_FILE" \
        -f "$RELEASE_BASE_COMPOSE_FILES" -f "$COMPOSE_RELEASE_FILE" "$@"
}

check() {
    require_file "$MANIFEST_FILE"
    check_manifest
    check_preflight
    docker_compose config --format json >/dev/null
    info "check: PASS"
}

plan() {
    check_manifest
    info "plan:"
    info "  1. verify read-only preflight has zero active sessions, positions, orders and in-flight tasks"
    info "  2. verify prerequisite V12_23__quant_research_job.sql exists and no research job rows are modified"
    info "  3. deploy backend and frontend with COINSCOPE_STRATEGY_COMPETITION_ENABLED=false"
    info "  4. verify existing quant:8091, /live/* and quant research pages remain healthy"
    info "  5. set COINSCOPE_STRATEGY_COMPETITION_ENABLED=true, then enable STRATEGY_COMPETITION type"
    info "  6. submit one >=2-candidate competition, verify jobId/inputDigest/version/result or failure"
    info "  7. reopen by jobId and disable/enable STRATEGY_COMPETITION independently"
    info "rollback: disable the global flag and task type, restore previous images, keep all research job rows"
}

apply() {
    check
    check_deployable
    case "${MIGRATION_ALREADY_APPLIED:-NO}" in
        YES) info "migration: operator confirmed V12_23 prerequisite already applied" ;;
        *) fail "apply requires MIGRATION_ALREADY_APPLIED=YES; this package adds no migration" ;;
    esac
    docker_compose up -d --no-deps backend frontend
    info "apply: services started with strategy competition disabled; run verify"
}

verify() {
    : "${BACKEND_PORT:?Set BACKEND_PORT}"
    : "${FRONTEND_PORT:?Set FRONTEND_PORT}"
    [ -f "$MANIFEST_FILE" ] || fail "manifest.json is required"
    curl -fsS "http://127.0.0.1:${BACKEND_PORT}/actuator/health" >/dev/null || fail "backend health failed"
    curl -fsS "http://127.0.0.1:${FRONTEND_PORT}/quant-research?tab=candidates" >/dev/null || fail "frontend route failed"
    if [ -n "${API_VERIFY_COOKIE_FILE:-}" ]; then
        [ -f "$API_VERIFY_COOKIE_FILE" ] || fail "API_VERIFY_COOKIE_FILE does not exist"
        curl -fsS -b "$API_VERIFY_COOKIE_FILE" \
            "http://127.0.0.1:${BACKEND_PORT}/api/quant/research/competitions/types" \
            | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["types"][0]["taskType"]=="STRATEGY_COMPETITION"'
    else
        info "authenticated competition API not checked: API_VERIFY_COOKIE_FILE is empty"
    fi
    info "verify: health and static entry passed"
}

rollback() {
    : "${BACKEND_OLD_IMAGE:?Set BACKEND_OLD_IMAGE}"
    : "${FRONTEND_OLD_IMAGE:?Set FRONTEND_OLD_IMAGE}"
    : "${COMPOSE_PROJECT_NAME:?Set COMPOSE_PROJECT_NAME}"
    require_file "$COMPOSE_RELEASE_FILE"
    [ -n "${RELEASE_BASE_COMPOSE_FILES:-}" ] || fail "RELEASE_BASE_COMPOSE_FILES is required"
    [ -n "${RELEASE_ENV_FILE:-}" ] || fail "RELEASE_ENV_FILE is required"
    command -v docker >/dev/null 2>&1 || fail "docker is not available"
    docker info >/dev/null 2>&1 || fail "docker daemon is not available"
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE" FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE" \
        docker compose --project-name "$COMPOSE_PROJECT_NAME" --env-file "$RELEASE_ENV_FILE" \
        -f "$RELEASE_BASE_COMPOSE_FILES" -f "$COMPOSE_RELEASE_FILE" up -d --no-deps backend frontend
    info "rollback requested with previous image references; verify old health before re-enabling"
}

case "$ACTION" in
    check) check ;;
    plan) plan ;;
    apply) apply ;;
    verify) verify ;;
    rollback) rollback ;;
    *) fail "usage: release.sh check|plan|apply|verify|rollback" ;;
esac
