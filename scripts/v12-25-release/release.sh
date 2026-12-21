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

base_compose() {
  IFS=',' read -r -a files <<< "${RELEASE_BASE_COMPOSE_FILES:?}"
  for file in "${files[@]}"; do
    if [ ! -f "$file" ]; then echo "missing base compose file: $file" >&2; exit 2; fi
    printf '%s\n' "-f" "$file"
  done
}

compose() {
  mapfile -t base < <(base_compose)
  docker compose -p "${COMPOSE_PROJECT_NAME:?}" "${base[@]}" -f "$ROOT/compose.release.yaml" \
    --env-file "$CONFIG" "$@"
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

require_docker() {
  command -v docker >/dev/null 2>&1 || { echo "docker is unavailable" >&2; exit 2; }
  docker info >/dev/null 2>&1 || { echo "docker daemon is unavailable" >&2; exit 1; }
}

require_images() {
  require_var QUANT_IMAGE
  require_var BACKEND_IMAGE
  require_var FRONTEND_IMAGE
  require_docker
  docker image inspect "$QUANT_IMAGE" >/dev/null 2>&1 || { echo "quant image is not loaded: $QUANT_IMAGE" >&2; exit 2; }
  docker image inspect "$BACKEND_IMAGE" >/dev/null 2>&1 || { echo "backend image is not loaded: $BACKEND_IMAGE" >&2; exit 2; }
  docker image inspect "$FRONTEND_IMAGE" >/dev/null 2>&1 || { echo "frontend image is not loaded: $FRONTEND_IMAGE" >&2; exit 2; }
}

print_plan() {
  cat <<EOF
release: ${RELEASE_ID:-unknown}
project: ${COMPOSE_PROJECT_NAME:-missing}
base compose: ${RELEASE_BASE_COMPOSE_FILES:-missing}
quant image: ${QUANT_IMAGE:-missing}
backend image: ${BACKEND_IMAGE:-missing}
frontend image: ${FRONTEND_IMAGE:-missing}
feature flag default: ${FUSION_EXPERIMENT_ENABLED:-false}
affected services: quant, backend, frontend
new migration owned by item 25: none
required prerequisite tables: quant_research_job, quant_research_job_event, quant_research_type_setting (20C schema)
worker: none; fusion executes synchronously in the authenticated Java request and never starts fusion_worker.py
restart impact: quant restart can interrupt existing /live/* sessions; isolated rehearsal only until separately authorized
rollback: disable fusion flag, restore previous quant/backend/frontend images, keep task tables and rows
EOF
}

health() {
  curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" "$1" >/dev/null
}

case "$COMMAND" in
  check)
    require_var COMPOSE_PROJECT_NAME
    checksums
    require_docker
    require_images
    compose config --quiet
    print_plan
    ;;
  plan)
    checksums
    print_plan
    ;;
  apply)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "apply requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_images
    compose config --quiet
    compose up -d --no-deps --pull never quant backend frontend
    echo "isolated quant/backend/frontend applied; run verify before any conclusion"
    ;;
  verify)
    require_images
    compose ps quant backend frontend
    health "http://127.0.0.1:${QUANT_PORT:?}/health"
    health "http://127.0.0.1:${BACKEND_PORT:?}/actuator/health"
    health "http://127.0.0.1:${FRONTEND_PORT:?}/quant-research?tab=fusion"
    if [ -z "${API_VERIFY_COOKIE_FILE:-}" ] || [ ! -f "$API_VERIFY_COOKIE_FILE" ]; then
      echo "BLOCKER: API_VERIFY_COOKIE_FILE is required for authenticated fusion verification" >&2
      exit 2
    fi
    settings="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      -b "$API_VERIFY_COOKIE_FILE" \
      "http://127.0.0.1:${FRONTEND_PORT}/api/quant/research/fusion/settings")"
    printf '%s' "$settings" | grep -q '"enabled":true' || {
      echo "fusion feature is not enabled in the isolated test stack" >&2; exit 1; }
    if [ "${FUSION_VERIFY_SUBMIT:-0}" = "1" ]; then
      session_json="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
        -b "$API_VERIFY_COOKIE_FILE" \
        "http://127.0.0.1:${FRONTEND_PORT}/api/auth/session")"
      command -v python3 >/dev/null 2>&1 || { echo "python3 is required for the CSRF check" >&2; exit 2; }
      csrf="$(printf '%s' "$session_json" | python3 -c \
        'import json,sys; print(json.load(sys.stdin).get("csrfToken", ""))')"
      [ -n "$csrf" ] || { echo "could not obtain CSRF token from isolated session" >&2; exit 2; }
      curl --fail --silent --show-error --max-time 180 \
        -b "$API_VERIFY_COOKIE_FILE" -H "X-CSRF-TOKEN: $csrf" \
        -H "Idempotency-Key: ${FUSION_VERIFY_IDEMPOTENCY_KEY:?}" \
        -H "Content-Type: application/json" \
        -d '{"instIds":["BTC-USDT-SWAP","ETH-USDT-SWAP"],"bar":"4H","bars":300,"horizon":6}' \
        "http://127.0.0.1:${FRONTEND_PORT}/api/quant/research/fusion/experiments" | \
        grep -q '"status":"SUCCEEDED"' || {
          echo "isolated fusion submission did not complete successfully" >&2; exit 1; }
    fi
    echo "isolated HTTP checks passed; run desktop/mobile browser checks and live-session regression separately"
    ;;
  rollback)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "rollback requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_var QUANT_OLD_IMAGE
    require_var BACKEND_OLD_IMAGE
    require_var FRONTEND_OLD_IMAGE
    require_docker
    docker image inspect "$QUANT_OLD_IMAGE" >/dev/null 2>&1 || { echo "old quant image missing" >&2; exit 2; }
    docker image inspect "$BACKEND_OLD_IMAGE" >/dev/null 2>&1 || { echo "old backend image missing" >&2; exit 2; }
    docker image inspect "$FRONTEND_OLD_IMAGE" >/dev/null 2>&1 || { echo "old frontend image missing" >&2; exit 2; }
    QUANT_IMAGE="$QUANT_OLD_IMAGE" BACKEND_IMAGE="$BACKEND_OLD_IMAGE" FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE" \
      FUSION_EXPERIMENT_ENABLED=false \
      compose up -d --no-deps --pull never quant backend frontend
    echo "previous quant/backend/frontend images restored; task rows and settings preserved; run original checks"
    ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
