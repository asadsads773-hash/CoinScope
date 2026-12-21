#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST="$SCRIPT_DIR/manifest.json"
SUMS="$SCRIPT_DIR/SHA256SUMS"
MIGRATION="$SCRIPT_DIR/migrations/V12_31__ai_autonomous_research.sql"
ACTION=${1:-}

info() { printf '%s\n' "$*"; }
fail() { printf 'BLOCKED: %s\n' "$*" >&2; exit 1; }
need_file() { [ -f "$1" ] || fail "missing required file: $1"; }

check_sums() {
    python3 - "$SCRIPT_DIR" "$SUMS" <<'PY'
import hashlib, pathlib, sys
root = pathlib.Path(sys.argv[1]).resolve()
sums = pathlib.Path(sys.argv[2])
if not sums.is_file():
    raise SystemExit("missing SHA256SUMS")
count = 0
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
    count += 1
print(f"checksums verified: {count} files")
PY
}

check_manifest() {
    python3 - "$MANIFEST" "$MIGRATION" <<'PY'
import hashlib, json, pathlib, sys
manifest = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
required = ["schemaVersion", "releaseId", "task", "platform", "target", "change", "source",
            "compatibility", "images", "artifacts", "migrations", "verification"]
missing = [key for key in required if key not in manifest]
if missing:
    raise SystemExit("manifest missing keys: " + ", ".join(missing))
if manifest.get("task") != "31":
    raise SystemExit("manifest.task must be 31")
services = set((manifest.get("change") or {}).get("affectedServices") or [])
if services != {"backend", "frontend", "research-validator",
                "research-migrate", "research-api", "research-worker"}:
    raise SystemExit("affectedServices must include backend, frontend and the research runtime sidecars")
if (manifest.get("change") or {}).get("restartTradingCore") is not False:
    raise SystemExit("restartTradingCore must remain false")
if not (manifest.get("change") or {}).get("tradingImpact"):
    raise SystemExit("tradingImpact explanation is required")
if not (manifest.get("change") or {}).get("rollbackStrategy"):
    raise SystemExit("rollbackStrategy is required")
migration = pathlib.Path(sys.argv[2])
actual = hashlib.sha256(migration.read_bytes()).hexdigest()
declared = ((manifest.get("migrations") or [{}])[0]).get("sha256")
if actual != declared:
    raise SystemExit("migration checksum does not match manifest")
print("manifest structure and migration checksum verified")
PY
}

check_deployable() {
    python3 - "$MANIFEST" <<'PY'
import json, pathlib, sys
m = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
if m.get("status") != "DEPLOYABLE":
    raise SystemExit("manifest.status is not DEPLOYABLE; this package is only a local candidate")
v = m.get("verification") or {}
if v.get("dockerAvailable") is not True or v.get("isolatedDeploy") is not True or v.get("rollbackRehearsal") is not True:
    raise SystemExit("isolated deploy and rollback evidence is required")
for name in ("backend", "frontend", "research-validator", "research-runtime"):
    image = ((m.get("images") or {}).get(name) or {})
    image_id = image.get("imageId")
    if not isinstance(image_id, str) or not image_id.startswith("sha256:"):
        raise SystemExit(f"images.{name}.imageId is not a real image ID")
    if image.get("digest") is None and image.get("archiveSha256") is None:
        raise SystemExit(f"images.{name} lacks digest and verified archive")
print("deployable image and isolated rehearsal evidence verified")
PY
}

check_preflight() {
    [ -n "${RELEASE_PREFLIGHT_EVIDENCE_FILE:-}" ] || fail "RELEASE_PREFLIGHT_EVIDENCE_FILE is required"
    need_file "$RELEASE_PREFLIGHT_EVIDENCE_FILE"
    python3 - "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import json, pathlib, sys
data = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
for key in ("readOnly", "readOnlySql", "readOnlyRequests"):
    if data.get(key) is not True:
        raise SystemExit(f"preflight {key} must be true")
for key in ("activeSimulatedSessions", "activeLiveSessions", "positions", "pendingOrders", "inFlightResearchTasks"):
    value = data.get(key)
    if not isinstance(value, int) or value < 0:
        raise SystemExit(f"preflight {key} must be a non-negative integer")
    if value != 0:
        raise SystemExit(f"preflight {key}={value}; assess impact before release")
print("read-only trading/research preflight passed")
PY
}

compose() {
    : "${RELEASE_BASE_COMPOSE_FILES:?set RELEASE_BASE_COMPOSE_FILES to one audited base compose file}"
    : "${RELEASE_ENV_FILE:?set RELEASE_ENV_FILE to a protected config file}"
    : "${COMPOSE_PROJECT_NAME:?set COMPOSE_PROJECT_NAME to an isolated project}"
    case "$RELEASE_BASE_COMPOSE_FILES" in
        *" "*) fail "RELEASE_BASE_COMPOSE_FILES must name exactly one base compose file" ;;
    esac
    need_file "$RELEASE_BASE_COMPOSE_FILES"
    need_file "$RELEASE_ENV_FILE"
    if [ -n "${RELEASE_RUNTIME_BIN:-}" ]; then runtime="$RELEASE_RUNTIME_BIN"; else runtime=docker; fi
    "$runtime" compose --project-name "$COMPOSE_PROJECT_NAME" --env-file "$RELEASE_ENV_FILE" \
        -f "$RELEASE_BASE_COMPOSE_FILES" -f "$SCRIPT_DIR/compose.release.yaml" "$@"
}

check() {
    need_file "$MANIFEST"
    need_file "$SUMS"
    need_file "$SCRIPT_DIR/compose.release.yaml"
    need_file "$MIGRATION"
    check_manifest
    check_sums
    command -v docker >/dev/null 2>&1 || fail "docker is not available"
    docker info >/dev/null 2>&1 || fail "docker daemon is not available"
    compose config --format json >/dev/null
    info "check: PASS"
}

plan() {
    check_manifest
    info "plan (candidate; apply is blocked until DEPLOYABLE evidence exists):"
    info "  1. read-only preflight active strategy sessions, orders, positions and research tasks"
    info "  2. apply Java migration plus the isolated 20B research migration"
    info "  3. deploy backend, frontend, research-runtime and research-validator images"
    info "  4. verify backend health, research API/worker readiness, 401 on operator-only API, and all AI switches remain false"
    info "  5. enable 30 AI budget/profile first, then configure validator/context/jobs tokens"
    info "  6. enable research enabled but keep schedule-enabled false; run one manual round in isolated data"
    info "  7. enable schedule only after one browser-offline round and rollback rehearsal pass"
    info "rollback: disable enabled/schedule-enabled, restore old backend/frontend/validator images, retain all four tables"
}

apply() {
    check
    check_deployable
    check_preflight
    [ "${RELEASE_MIGRATION_CONFIRMED:-false}" = "true" ] || fail "RELEASE_MIGRATION_CONFIRMED=true is required after migration"
    compose up -d --no-deps research-migrate
    compose wait research-migrate
    compose up -d --no-deps backend frontend research-validator research-api research-worker
    info "apply: isolated services started; run verify before enabling paid calls or scheduling"
}

verify() {
    : "${BACKEND_PORT:?set BACKEND_PORT}"
    : "${FRONTEND_PORT:?set FRONTEND_PORT}"
    base="http://127.0.0.1:${BACKEND_PORT}"
    curl -fsS --max-time 10 "$base/actuator/health" | grep -q '"status":"UP"' || fail "backend health is not UP"
    code=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 10 \
        "$base/api/quant/autonomous-research/status")
    [ "$code" = "401" ] || fail "operator-only research API must return 401 without a session, got $code"
    curl -fsS --max-time 10 "http://127.0.0.1:${FRONTEND_PORT}/" >/dev/null || fail "frontend is not reachable"
    compose exec -T research-api python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8100/health/ready', timeout=3).read()" >/dev/null \
        || fail "research API readiness is not UP"
    compose exec -T research-worker python -m research_v12.worker health \
        || fail "research worker heartbeat is not healthy"
    info "verify: PASS (no provider call, no trading request)"
}

rollback() {
    check_manifest
    : "${BACKEND_OLD_IMAGE:?set BACKEND_OLD_IMAGE}"
    : "${FRONTEND_OLD_IMAGE:?set FRONTEND_OLD_IMAGE}"
    : "${AI_RESEARCH_VALIDATOR_OLD_IMAGE:?set AI_RESEARCH_VALIDATOR_OLD_IMAGE}"
    : "${AI_RESEARCH_RUNTIME_OLD_IMAGE:?set AI_RESEARCH_RUNTIME_OLD_IMAGE}"
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE"
    FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE"
    AI_RESEARCH_VALIDATOR_IMAGE="$AI_RESEARCH_VALIDATOR_OLD_IMAGE"
    AI_RESEARCH_RUNTIME_IMAGE="$AI_RESEARCH_RUNTIME_OLD_IMAGE"
    COINSCOPE_AI_RESEARCH_ENABLED=false
    COINSCOPE_AI_RESEARCH_SCHEDULE_ENABLED=false
    export BACKEND_IMAGE FRONTEND_IMAGE AI_RESEARCH_VALIDATOR_IMAGE AI_RESEARCH_RUNTIME_IMAGE
    export COINSCOPE_AI_RESEARCH_ENABLED COINSCOPE_AI_RESEARCH_SCHEDULE_ENABLED
    compose up -d --no-deps backend frontend research-validator research-api research-worker
    info "rollback: AI switches disabled, old images started; research and audit tables retained"
}

case "$ACTION" in
    check) check ;;
    plan) plan ;;
    apply) apply ;;
    verify) verify ;;
    rollback) rollback ;;
    *) fail "usage: release.sh check|plan|apply|verify|rollback" ;;
esac
