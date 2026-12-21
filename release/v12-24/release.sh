#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST_FILE="$SCRIPT_DIR/manifest.json"
SUMS_FILE="$SCRIPT_DIR/SHA256SUMS"
COMPOSE_RELEASE_FILE="$SCRIPT_DIR/compose.release.yaml"
MIGRATION_FILE="$SCRIPT_DIR/migrations/V12_24__quant_factor_task.sql"
ACTION=${1:-}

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
    raise SystemExit("missing SHA256SUMS")
seen = set()
for line in sums.read_text(encoding="utf-8").splitlines():
    if not line.strip():
        continue
    digest, relative = line.split("  ", 1)
    target = (root / relative).resolve()
    if root not in target.parents and target != root:
        raise SystemExit(f"path escapes package: {relative}")
    if not target.is_file():
        raise SystemExit(f"missing checksum target: {relative}")
    if hashlib.sha256(target.read_bytes()).hexdigest() != digest:
        raise SystemExit(f"checksum mismatch: {relative}")
    seen.add(relative)
print(f"checksums verified: {len(seen)} files")
PY
}

check_candidate_fields() {
    python3 - "$MANIFEST_FILE" "$MIGRATION_FILE" <<'PY'
import hashlib, json, pathlib, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
required = ["schemaVersion", "releaseId", "task", "platform", "target", "change",
            "source", "compatibility", "images", "artifacts", "migrations", "verification"]
missing = [key for key in required if key not in m]
if missing:
    raise SystemExit("manifest missing keys: " + ", ".join(missing))
if m.get("task") != "24":
    raise SystemExit("manifest.task must be 24")
if set(m.get("change", {}).get("affectedServices", [])) != {"quant", "backend", "frontend"}:
    raise SystemExit("affectedServices must be exactly quant, backend and frontend")
if not isinstance(m.get("change", {}).get("restartTradingCore"), bool):
    raise SystemExit("restartTradingCore must explicitly record the restart impact")
if not m.get("change", {}).get("tradingImpact"):
    raise SystemExit("tradingImpact explanation is required")
if not m.get("change", {}).get("rollbackStrategy"):
    raise SystemExit("rollbackStrategy is required")
if m.get("status") not in {"CANDIDATE_NOT_DEPLOYABLE", "ISOLATED_VERIFIED_CANDIDATE", "DEPLOYABLE"}:
    raise SystemExit("manifest.status is not a recognised release state")
migration = pathlib.Path(sys.argv[2])
declared = (m.get("migrations") or [{}])[0].get("sha256")
actual = hashlib.sha256(migration.read_bytes()).hexdigest()
if not isinstance(declared, str) or actual != declared:
    raise SystemExit("migration checksum does not match manifest")
print("candidate manifest and migration checksum verified")
PY
}

check_deployable_evidence() {
    python3 - "$MANIFEST_FILE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
if m.get("status") not in {"DEPLOYABLE", "ISOLATED_VERIFIED_CANDIDATE"}:
    raise SystemExit("manifest.status is not a verified release candidate")
v = m.get("verification") or {}
for key in ("backendTargetedTests", "pythonTests", "frontendTypecheck", "frontendUnitTests",
            "frontendBuild", "migrationRehearsal", "dockerAvailable", "isolatedDeploy",
            "scheduledRun", "workerRecovery", "rollbackRehearsal", "deployable"):
    if v.get(key) is not True:
        raise SystemExit(f"verification.{key} must be true")
images = m.get("images") or {}
for group in ("release", "rollback"):
    for service in ("quant", "backend", "frontend"):
        image = (images.get(group) or {}).get(service) or {}
        if not str(image.get("imageId", "")).startswith("sha256:"):
            raise SystemExit(f"images.{group}.{service}.imageId is required")
        if image.get("digest") is None and image.get("archiveSha256") is None:
            raise SystemExit(f"images.{group}.{service} lacks digest and verified archive")
print("deployable evidence verified")
PY
}

check_preflight() {
    [ -n "${RELEASE_PREFLIGHT_EVIDENCE_FILE:-}" ] || fail "RELEASE_PREFLIGHT_EVIDENCE_FILE is required"
    [ -f "$RELEASE_PREFLIGHT_EVIDENCE_FILE" ] || fail "preflight evidence file not found"
    python3 - "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
if data.get("readOnly") is not True or data.get("readOnlySql") is not True or data.get("readOnlyRequests") is not True:
    raise SystemExit("preflight evidence must be read-only")
for key in ("activeSimulatedSessions", "activeLiveSessions", "positions", "pendingOrders", "inFlightTasks"):
    value = data.get(key)
    if not isinstance(value, int) or value < 0:
        raise SystemExit(f"preflight {key} must be a non-negative integer")
    if value != 0:
        raise SystemExit(f"preflight {key}={value}; resolve impact before release")
print("read-only trading-impact preflight passed")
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
    require_file "$MIGRATION_FILE"
    check_candidate_fields
    check_sums
    check_preflight
    command -v docker >/dev/null 2>&1 || fail "docker is not available"
    docker info >/dev/null 2>&1 || fail "docker daemon is not available"
    docker_compose config --format json >/dev/null
    info "check: PASS"
}

plan() {
    check_candidate_fields
    info "plan:"
    info "  1. apply migrations/V12_24__quant_factor_task.sql"
    info "  2. deploy immutable quant, backend and frontend images with worker/schedule disabled"
    info "  3. verify legacy factor scan, quant health and trading protection routes"
    info "  4. enable worker only and run one operator task"
    info "  5. rehearse lease recovery and duplicate evaluation reuse"
    info "  6. enable schedule and verify one real closed-bar SYSTEM/SCHEDULE task"
    info "  7. verify browser reopen, failed/eliminated trials and rollback/retry"
    info "rollback: disable worker and schedule, restore old images, keep quant_factor_* tables"
}

apply() {
    check
    check_deployable_evidence
    docker_compose up -d --wait --no-deps quant
    docker_compose up -d --wait --no-deps backend
    docker_compose up -d --wait --no-deps frontend
    info "apply: services started; run verify"
}

verify() {
    : "${QUANT_PORT:?Set QUANT_PORT}"
    : "${BACKEND_PORT:?Set BACKEND_PORT}"
    : "${FRONTEND_PORT:?Set FRONTEND_PORT}"
    curl -fsS --max-time 10 "http://127.0.0.1:${QUANT_PORT}/health" | grep -q '"status": "UP"\|"status":"UP"' \
        || fail "quant health is not UP"
    curl -fsS --max-time 10 "http://127.0.0.1:${BACKEND_PORT}/actuator/health" | grep -q '"status":"UP"' \
        || fail "backend health is not UP"
    curl -fsS --max-time 10 "http://127.0.0.1:${FRONTEND_PORT}/" >/dev/null \
        || fail "frontend is not serving"
    status=$(curl -sS -o /tmp/v12-24-factor-auth.json -w '%{http_code}' --max-time 10 \
        "http://127.0.0.1:${BACKEND_PORT}/api/quant/research/factor-scan/jobs")
    [ "$status" = "401" ] || fail "factor task endpoint must require a session, got $status"
    info "verify: PASS (read-only unauthenticated checks)"
}

rollback() {
    check_candidate_fields
    : "${QUANT_OLD_IMAGE:?Set QUANT_OLD_IMAGE}"
    : "${BACKEND_OLD_IMAGE:?Set BACKEND_OLD_IMAGE}"
    : "${FRONTEND_OLD_IMAGE:?Set FRONTEND_OLD_IMAGE}"
    COINSCOPE_FACTOR_TASKS_ENABLED=false
    COINSCOPE_FACTOR_TASKS_SCHEDULE_ENABLED=false
    export COINSCOPE_FACTOR_TASKS_ENABLED COINSCOPE_FACTOR_TASKS_SCHEDULE_ENABLED
    QUANT_IMAGE="$QUANT_OLD_IMAGE"
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE"
    FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE"
    export QUANT_IMAGE BACKEND_IMAGE FRONTEND_IMAGE
    docker_compose up -d --wait --no-deps backend
    docker_compose up -d --wait --no-deps frontend
    docker_compose up -d --wait --no-deps quant
    info "rollback: old images started with factor worker and schedule disabled; tables retained"
}

case "$ACTION" in
    check) check ;;
    plan) plan ;;
    apply) apply ;;
    verify) verify ;;
    rollback) rollback ;;
    *) fail "usage: release.sh check|plan|apply|verify|rollback" ;;
esac
