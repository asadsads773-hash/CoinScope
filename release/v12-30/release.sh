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
  echo "usage: release.sh {check|plan|apply|verify|rollback} --config /path/to/release.env" >&2
  exit 2
fi

set -a
# shellcheck disable=SC1090
. "$CONFIG"
set +a

require_var() {
  local name="$1"
  local value
  value="$(printenv "$name" 2>/dev/null || true)"
  if [ -z "$value" ]; then echo "missing required setting: $name" >&2; exit 2; fi
}

base_main() {
  IFS=',' read -r -a files <<< "${RELEASE_BASE_COMPOSE_FILES:?}"
  for file in "${files[@]}"; do
    [ -f "$file" ] || { echo "missing base compose file: $file" >&2; exit 2; }
    printf '%s\n' "-f" "$file"
  done
}

base_monthly() {
  IFS=',' read -r -a files <<< "${RELEASE_MONTHLY_BASE_COMPOSE_FILES:?}"
  for file in "${files[@]}"; do
    [ -f "$file" ] || { echo "missing monthly base compose file: $file" >&2; exit 2; }
    printf '%s\n' "-f" "$file"
  done
}

compose_main() {
  mapfile -t base < <(base_main)
  docker compose -p "${COMPOSE_PROJECT_NAME:?}" "${base[@]}" -f "$ROOT/compose.release.yaml" \
    --env-file "$CONFIG" "$@"
}

compose_monthly() {
  mapfile -t base < <(base_monthly)
  docker compose -p "${MONTHLY_COMPOSE_PROJECT_NAME:?}" "${base[@]}" \
    -f "$ROOT/compose.monthly.release.yaml" --env-file "$CONFIG" "$@"
}

checksums() {
  if command -v sha256sum >/dev/null 2>&1; then
    (cd "$ROOT" && sha256sum -c SHA256SUMS)
  elif command -v shasum >/dev/null 2>&1; then
    (cd "$ROOT" && shasum -a 256 -c SHA256SUMS)
  else
    echo "sha256sum or shasum is required" >&2; exit 2
  fi
}

preflight() {
  require_var RELEASE_PREFLIGHT_EVIDENCE_FILE
  [ -f "$RELEASE_PREFLIGHT_EVIDENCE_FILE" ] || {
    echo "BLOCKER: preflight evidence file is unavailable: $RELEASE_PREFLIGHT_EVIDENCE_FILE" >&2; exit 1; }
  python3 - "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as stream:
    data = json.load(stream)
required_zero = ("activeDemoSessions", "activeRealSessions", "positions", "pendingOrders", "inFlightTasks")
if data.get("readOnly") is not True or data.get("readOnlySql") is not True or data.get("readOnlyRequests") is not True:
    raise SystemExit("preflight evidence must be read-only")
if any(data.get(key) != 0 for key in required_zero):
    raise SystemExit("active trading work requires an explicit impact assessment before apply")
PY
}

require_images() {
  require_var BACKEND_IMAGE
  require_var FRONTEND_IMAGE
  require_var MONTHLY_IMAGE
  command -v docker >/dev/null 2>&1 || { echo "docker is unavailable" >&2; exit 2; }
  docker info >/dev/null 2>&1 || { echo "docker daemon is unavailable" >&2; exit 2; }
  for image in "$BACKEND_IMAGE" "$FRONTEND_IMAGE" "$MONTHLY_IMAGE"; do
    docker image inspect "$image" >/dev/null 2>&1 || { echo "image is not loaded: $image" >&2; exit 2; }
  done
}

print_plan() {
  cat <<EOF
release: ${RELEASE_ID:-unknown}
main project: ${COMPOSE_PROJECT_NAME:-missing}
monthly project: ${MONTHLY_COMPOSE_PROJECT_NAME:-missing}
main services: backend, frontend
monthly service: review
images: backend=${BACKEND_IMAGE:-missing} frontend=${FRONTEND_IMAGE:-missing} monthly=${MONTHLY_IMAGE:-missing}
paid budget default: ${COINSCOPE_AI_MONTHLY_BUDGET_USD:-0} USD
daily budget default: ${COINSCOPE_AI_DAILY_BUDGET_USD:-0} USD (0 inherits monthly)
max call reservation: ${COINSCOPE_AI_MAX_CALL_COST_USD:-0.25} USD
caller call reservation: ${COINSCOPE_AI_MAX_CALLER_COST_USD:-0.25} USD
timeout: ${COINSCOPE_AI_TIMEOUT_MS:-12000} ms
restart recovery threshold: ${COINSCOPE_AI_RECOVERY_AFTER_MS:-300000} ms
gateway token configured: $([ -n "${COINSCOPE_AI_GATEWAY_TOKEN:-}" ] && echo yes || echo no)
migration: V12_30__quant_ai_gateway.sql (quant_ai_budget, quant_ai_call_audit)
schema confirmed: ${SCHEMA_MIGRATION_CONFIRMED:-NO}
real credentials/provider calls: never enabled by this script
rollback: stop monthly review, restore previous backend/frontend, retain audit and budget rows
EOF
}

case "$COMMAND" in
  check)
    require_var COMPOSE_PROJECT_NAME
    require_var MONTHLY_COMPOSE_PROJECT_NAME
    checksums
    if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
      echo "docker daemon: reachable"
    else
      echo "BLOCKER: docker daemon is unavailable; candidate remains not deployable" >&2
      exit 1
    fi
    require_images
    compose_main config --quiet
    compose_monthly config --quiet
    preflight
    print_plan
    ;;
  plan)
    checksums
    print_plan
    ;;
  apply)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "apply requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    [ "${SCHEMA_MIGRATION_CONFIRMED:-NO}" = "YES" ] || {
      echo "BLOCKER: set SCHEMA_MIGRATION_CONFIRMED=YES only after applying V12_30__quant_ai_gateway.sql" >&2
      exit 2
    }
    preflight
    require_images
    compose_main config --quiet
    compose_monthly config --quiet
    compose_main up -d --no-deps --pull never backend frontend
    compose_monthly up -d --no-deps --pull never review
    echo "isolated stack applied; run verify and retain its output"
    ;;
  verify)
    require_var AI_VERIFY_COOKIE_FILE
    [ -f "$AI_VERIFY_COOKIE_FILE" ] || { echo "missing authenticated cookie file" >&2; exit 2; }
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${BACKEND_PORT:?}/actuator/health" >/dev/null
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${FRONTEND_PORT:?}/system/llm" >/dev/null
    settings="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      -b "$AI_VERIFY_COOKIE_FILE" "http://127.0.0.1:${FRONTEND_PORT}/api/system/llm")"
    printf '%s' "$settings" | grep -q '"budget"' || {
      echo "AI settings response has no server-side budget state" >&2; exit 1; }
    requests="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      -b "$AI_VERIFY_COOKIE_FILE" "http://127.0.0.1:${FRONTEND_PORT}/api/system/llm/requests?limit=5")"
    printf '%s' "$requests" | grep -q '"requests"' || {
      echo "AI audit response is unavailable" >&2; exit 1; }
    compose_monthly exec -T review python -c \
      "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8093/health', timeout=2).read()"
    echo "isolated HTTP verification passed; execute provider tests only against a local stub"
    ;;
  rollback)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "rollback requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_var BACKEND_OLD_IMAGE
    require_var FRONTEND_OLD_IMAGE
    docker image inspect "$BACKEND_OLD_IMAGE" >/dev/null 2>&1 || { echo "old backend image missing" >&2; exit 2; }
    docker image inspect "$FRONTEND_OLD_IMAGE" >/dev/null 2>&1 || { echo "old frontend image missing" >&2; exit 2; }
    compose_monthly stop review
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE" FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE" \
      COINSCOPE_AI_MONTHLY_BUDGET_USD=0 COINSCOPE_AI_GATEWAY_TOKEN= \
      compose_main up -d --no-deps --pull never backend frontend
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${BACKEND_PORT:?}/actuator/health" >/dev/null
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${FRONTEND_PORT:?}/system/llm" >/dev/null
    echo "previous backend/frontend restored; monthly review stopped; audit and budget rows preserved"
    echo "restore a pre-budget monthly worker only after its provider credentials are confirmed disabled"
    ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
