#!/usr/bin/env bash
set -euo pipefail

ROOT="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
COMMAND="${1:-}"
shift || true
CONFIG=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --config) CONFIG="${2:-}"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [ -z "$COMMAND" ] || [ -z "$CONFIG" ] || [ ! -f "$CONFIG" ]; then
  echo "usage: release.sh {check|plan|apply|verify|rollback} --config /protected/release.env" >&2
  exit 2
fi

set -a
# shellcheck disable=SC1090
. "$CONFIG"
set +a

fail() { echo "BLOCKED: $*" >&2; exit 1; }
require_var() {
  local name="$1" value
  value="$(printenv "$name" 2>/dev/null || true)"
  [ -n "$value" ] || fail "missing required setting: $name"
}

check_sums() {
  python3 - "$ROOT" <<'PY'
import hashlib, pathlib, sys
root = pathlib.Path(sys.argv[1]).resolve()
sums = root / "SHA256SUMS"
if not sums.is_file(): raise SystemExit("missing SHA256SUMS")
seen = set()
for line in sums.read_text(encoding="utf-8").splitlines():
    if not line.strip(): continue
    digest, relative = line.split("  ", 1)
    target = (root / relative).resolve()
    if root not in target.parents and target != root:
        raise SystemExit(f"path escapes package: {relative}")
    if not target.is_file(): raise SystemExit(f"missing checksum target: {relative}")
    if hashlib.sha256(target.read_bytes()).hexdigest() != digest:
        raise SystemExit(f"checksum mismatch: {relative}")
    seen.add(relative)
print(f"checksums verified: {len(seen)} files")
PY
}

check_manifest() {
  python3 - "$ROOT/manifest.json" "$ROOT/migrations/V12_29__quant_forward_validation.sql" <<'PY'
import hashlib, json, pathlib, sys
m = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
if m.get("task") != "29": raise SystemExit("manifest.task must be 29")
if set((m.get("change") or {}).get("affectedServices") or []) != {"backend", "frontend"}:
    raise SystemExit("affectedServices must be exactly backend and frontend")
if (m.get("change") or {}).get("realTradingEnabled") is not False:
    raise SystemExit("item 29 may not enable real trading")
if set((m.get("compatibility") or {}).get("forwardEndpoints") or []) != {
    "/api/quant/live/forward-observations",
    "/api/quant/live/forward-observations/*",
    "/api/quant/live/forward-observations/*/sample",
}: raise SystemExit("forward endpoint contract mismatch")
migration = pathlib.Path(sys.argv[2])
declared = (((m.get("change") or {}).get("migrations") or [{}])[0]).get("sha256")
if not declared or hashlib.sha256(migration.read_bytes()).hexdigest() != declared:
    raise SystemExit("migration checksum mismatch")
flags = (m.get("compatibility") or {}).get("featureFlags") or {}
for key in ("COINSCOPE_FORWARD_VALIDATION_READ_ENABLED",
            "COINSCOPE_FORWARD_VALIDATION_FREEZE_ENABLED",
            "COINSCOPE_FORWARD_VALIDATION_SAMPLING_ENABLED"):
    if flags.get(key) is not False:
        raise SystemExit(f"{key} must default false")
print("manifest contract verified")
PY
}

check_preflight() {
  require_var RELEASE_PREFLIGHT_EVIDENCE_FILE
  [ -f "$RELEASE_PREFLIGHT_EVIDENCE_FILE" ] || fail "preflight evidence file not found"
  python3 - "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
if d.get("readOnly") is not True or d.get("readOnlySql") is not True or d.get("readOnlyRequests") is not True:
    raise SystemExit("preflight evidence must prove read-only checks")
for key in ("activeSimulatedSessions", "activeLiveSessions", "positions", "pendingOrders", "inFlightTasks"):
    value = d.get(key)
    if not isinstance(value, int) or value < 0:
        raise SystemExit(f"preflight {key} must be a known non-negative integer")
    if value != 0:
        raise SystemExit(f"preflight {key}={value}; assess and isolate trading impact before release")
print("read-only trading-impact preflight passed")
PY
}

base_compose() {
  IFS=',' read -r -a files <<< "${RELEASE_BASE_COMPOSE_FILES:?}"
  for file in "${files[@]}"; do
    [ -f "$file" ] || fail "missing base compose file: $file"
    printf '%s\n' "-f" "$file"
  done
}

compose() {
  mapfile -t base < <(base_compose)
  docker compose -p "${COMPOSE_PROJECT_NAME:?}" "${base[@]}" -f "$ROOT/compose.release.yaml" \
    --env-file "$CONFIG" "$@"
}

require_images() {
  require_var BACKEND_IMAGE
  require_var FRONTEND_IMAGE
  command -v docker >/dev/null 2>&1 || fail "docker is unavailable"
  docker info >/dev/null 2>&1 || fail "docker daemon is unavailable"
  for image in "$BACKEND_IMAGE" "$FRONTEND_IMAGE"; do
    docker image inspect "$image" >/dev/null 2>&1 || fail "image is not loaded: $image"
    arch="$(docker image inspect -f '{{.Architecture}}' "$image")"
    [ "$arch" = "amd64" ] || fail "image architecture is $arch, expected amd64: $image"
  done
}

require_locked_flags() {
  [ "${FORWARD_VALIDATION_READ_ENABLED:-false}" = "false" ] || fail "read flag must remain false during release"
  [ "${FORWARD_VALIDATION_FREEZE_ENABLED:-false}" = "false" ] || fail "freeze flag must remain false during release"
  [ "${FORWARD_VALIDATION_SAMPLING_ENABLED:-false}" = "false" ] || fail "sampling flag must remain false during release"
  [ "${COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED:-false}" = "false" ] || fail "real equity sampling must remain false"
  [ "${COINSCOPE_INCOME_CALENDAR_REAL_SYNC_ENABLED:-false}" = "false" ] || fail "real income sync must remain false"
}

print_plan() {
  cat <<EOF
release: ${RELEASE_ID:-unknown}
project: ${COMPOSE_PROJECT_NAME:-missing}
base compose: ${RELEASE_BASE_COMPOSE_FILES:-missing}
backend image: ${BACKEND_IMAGE:-missing}
frontend image: ${FRONTEND_IMAGE:-missing}
flags at release: read=false freeze=false sampling=false
affected services: backend, frontend
migration: V12_29__quant_forward_validation.sql
prerequisites: demo income bills/watermarks; verified strategy version/instance/account identity; no real records accepted
restart: backend restart required; active demo/real sessions, positions, orders and tasks require zero or explicit isolated resolution
post-apply authorization: freeze/read/sample are separate operator steps; no strategy is started
rollback: lock all flags, restore previous backend/frontend images, retain forward observations, samples and versions
EOF
}

check() {
  check_sums
  check_manifest
  require_locked_flags
  require_images
  compose config --quiet
  check_preflight
  print_plan
  echo "check: PASS"
}

apply() {
  [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || fail "apply requires ISOLATED_TEST_ONLY=1"
  check
  python3 - "$ROOT/manifest.json" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
v = m.get("verification") or {}
if m.get("status") != "ISOLATED_VERIFIED_CANDIDATE" or v.get("deployable") is not True:
    raise SystemExit("manifest is not an isolated-verified deployable candidate")
if v.get("isolatedDeploy") is not True or v.get("rollback") is not True:
    raise SystemExit("isolated deploy and rollback evidence are required")
PY
  compose up -d --no-deps --pull never backend frontend
  echo "apply: isolated backend/frontend started; run verify, then rollback rehearsal"
}

verify() {
  require_images
  compose ps backend frontend
  curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
    "http://127.0.0.1:${BACKEND_PORT:?}/actuator/health" | grep -q '"status":"UP"'
  curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
    "http://127.0.0.1:${FRONTEND_PORT:?}/quant-research?tab=forward" >/dev/null
  [ -n "${API_VERIFY_COOKIE_FILE:-}" ] && [ -f "$API_VERIFY_COOKIE_FILE" ] \
    || fail "API_VERIFY_COOKIE_FILE is required to verify authenticated forward validation"
  body="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
    -b "$API_VERIFY_COOKIE_FILE" \
    "http://127.0.0.1:${FRONTEND_PORT}/api/quant/live/forward-observations")"
  python3 - "$body" <<'PY'
import json, sys
d = json.loads(sys.argv[1])
if d.get("environment") != "DEMO" or d.get("scope") != "FORWARD_PROFIT_VALIDATION":
    raise SystemExit("forward validation scope mismatch")
if d.get("enabled") is not False or d.get("readEnabled") is not False:
    raise SystemExit("read flag is not locked false after release")
if d.get("freezeEnabled") is not False or d.get("samplingEnabled") is not False:
    raise SystemExit("write/sampling flags are not locked false after release")
if d.get("observations") != [] or d.get("eligibleSessions") != []:
    raise SystemExit("release must not create observations automatically")
print("locked disabled contract verified")
PY
  echo "verify: PASS; enable freeze/read/sample only through separate authorization"
}

rollback() {
  [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || fail "rollback requires ISOLATED_TEST_ONLY=1"
  require_var BACKEND_OLD_IMAGE
  require_var FRONTEND_OLD_IMAGE
  docker image inspect "$BACKEND_OLD_IMAGE" >/dev/null 2>&1 || fail "old backend image missing"
  docker image inspect "$FRONTEND_OLD_IMAGE" >/dev/null 2>&1 || fail "old frontend image missing"
  BACKEND_IMAGE="$BACKEND_OLD_IMAGE" FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE" \
    FORWARD_VALIDATION_READ_ENABLED=false FORWARD_VALIDATION_FREEZE_ENABLED=false \
    FORWARD_VALIDATION_SAMPLING_ENABLED=false \
    compose up -d --no-deps --pull never backend frontend
  echo "previous images restored; forward observations, samples, versions and volumes preserved"
}

case "$COMMAND" in
  check) check ;;
  plan) check_manifest; require_locked_flags; print_plan ;;
  apply) apply ;;
  verify) verify ;;
  rollback) rollback ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
