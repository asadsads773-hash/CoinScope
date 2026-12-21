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
  docker compose -p "${COMPOSE_PROJECT_NAME:?}" "${base[@]}" \
    -f "$ROOT/compose.research.yaml" -f "$ROOT/compose.release.yaml" \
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

require_images() {
  require_var BACKEND_IMAGE
  require_var FRONTEND_IMAGE
  require_var RESEARCH_V12_IMAGE
  command -v docker >/dev/null 2>&1 || { echo "docker is unavailable" >&2; exit 2; }
  docker info >/dev/null 2>&1 || { echo "docker daemon is unavailable" >&2; exit 2; }
  for image in "$BACKEND_IMAGE" "$FRONTEND_IMAGE" "$RESEARCH_V12_IMAGE"; do
    docker image inspect "$image" >/dev/null 2>&1 || { echo "image is not loaded: $image" >&2; exit 2; }
  done
}

print_plan() {
  cat <<EOF
release: ${RELEASE_ID:-unknown}
project: ${COMPOSE_PROJECT_NAME:-missing}
base compose: ${RELEASE_BASE_COMPOSE_FILES:-missing}
backend image: ${BACKEND_IMAGE:-missing}
frontend image: ${FRONTEND_IMAGE:-missing}
research image: ${RESEARCH_V12_IMAGE:-missing}
research jobs enabled: ${RESEARCH_JOBS_ENABLED:-false}
research schedule enabled: ${RESEARCH_SCHEDULE_ENABLED:-false}
affected services: backend, frontend, research-api, research-worker
migrations in item 21: none (requires item 20B migrations 001-007)
prerequisite tables: research_inputs, research_jobs, research_events, research_results, research_checkpoints, research_worker_lanes, research_workers
restart trading core: backend restart required; preflight active sessions/orders before apply
per-item stop: per-market UI toggles persist in quant_research_market_state_setting; RESEARCH_SCHEDULE_ENABLED=false stops all market-state scheduling
rollback: disable intake/claim/schedule, restore previous backend/frontend/research images, keep research tables and volumes
EOF
}

case "$COMMAND" in
  check)
    require_var COMPOSE_PROJECT_NAME
    require_var RESEARCH_API_TOKEN
    require_var RESEARCH_INTERNAL_TOKEN
    checksums
    if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
      echo "docker daemon: reachable"
    else
      echo "BLOCKER: docker daemon is unavailable; candidate remains not deployable" >&2
      exit 1
    fi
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
    compose --profile research-v12 run --rm research-migrate
    compose --profile research-v12 up -d --no-deps --pull never research-api research-worker backend frontend
    echo "isolated backend/frontend/research services applied; run verify before any conclusion"
    ;;
  verify)
    require_images
    compose ps backend frontend research-api research-worker
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${BACKEND_PORT:?}/actuator/health" >/dev/null
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${FRONTEND_PORT:?}/quant-research?tab=market" >/dev/null
    compose --profile research-v12 exec -T research-api \
      python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8100/health/ready', timeout=3).read()"
    if [ -z "${API_VERIFY_COOKIE_FILE:-}" ] || [ ! -f "$API_VERIFY_COOKIE_FILE" ]; then
      echo "BLOCKER: API_VERIFY_COOKIE_FILE is required to verify authenticated market-state routes" >&2
      exit 2
    fi
    body="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      -b "$API_VERIFY_COOKIE_FILE" \
      "http://127.0.0.1:${FRONTEND_PORT}/api/quant/research/market-state/settings")"
    printf '%s' "$body" | grep -q '"taskType":"MARKET_STATE_4H"' || {
      echo "market-state settings response task type mismatch" >&2; exit 1; }
    for market in BTC-USDT-SWAP XAU-USDT-SWAP QQQ-USDT-SWAP SPY-USDT-SWAP; do
      printf '%s' "$body" | grep -q "\"instId\":\"$market\"" || {
        echo "market-state settings missing $market" >&2; exit 1; }
    done
    status="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      -b "$API_VERIFY_COOKIE_FILE" "http://127.0.0.1:${FRONTEND_PORT}/api/quant/research/status")"
    printf '%s' "$status" | grep -q '"markets"' || {
      echo "research status missing four-market schedule state" >&2; exit 1; }
    echo "isolated HTTP verification passed; inspect per-market flags and recorded jobs on the page"
    ;;
  rollback)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "rollback requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_var BACKEND_OLD_IMAGE
    require_var FRONTEND_OLD_IMAGE
    require_var RESEARCH_OLD_IMAGE
    for image in "$BACKEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE" "$RESEARCH_OLD_IMAGE"; do
      docker image inspect "$image" >/dev/null 2>&1 || { echo "old image missing: $image" >&2; exit 2; }
    done
    RESEARCH_JOBS_ENABLED=false RESEARCH_SCHEDULE_ENABLED=false \
      BACKEND_IMAGE="$BACKEND_OLD_IMAGE" FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE" \
      RESEARCH_V12_IMAGE="$RESEARCH_OLD_IMAGE" \
      compose --profile research-v12 up -d --no-deps --pull never backend frontend research-api research-worker
    echo "previous images restored with jobs/schedule disabled; research tables, checkpoints and volumes preserved; re-run verify"
    ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
