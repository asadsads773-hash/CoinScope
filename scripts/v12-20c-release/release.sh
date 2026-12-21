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

require_images() {
  require_var BACKEND_IMAGE
  require_var FRONTEND_IMAGE
  command -v docker >/dev/null 2>&1 || { echo "docker is unavailable" >&2; exit 2; }
  docker info >/dev/null 2>&1 || { echo "docker daemon is unavailable" >&2; exit 2; }
  docker image inspect "$BACKEND_IMAGE" >/dev/null 2>&1 || { echo "backend image is not loaded: $BACKEND_IMAGE" >&2; exit 2; }
  docker image inspect "$FRONTEND_IMAGE" >/dev/null 2>&1 || { echo "frontend image is not loaded: $FRONTEND_IMAGE" >&2; exit 2; }
}

print_plan() {
  cat <<EOF
release: ${RELEASE_ID:-unknown}
project: ${COMPOSE_PROJECT_NAME:-missing}
base compose: ${RELEASE_BASE_COMPOSE_FILES:-missing}
backend image: ${BACKEND_IMAGE:-missing}
frontend image: ${FRONTEND_IMAGE:-missing}
research api url: ${RESEARCH_API_URL:-missing}
research jobs enabled: ${RESEARCH_JOBS_ENABLED:-false}
research schedule enabled: ${RESEARCH_SCHEDULE_ENABLED:-false}
affected services: backend, frontend
migrations in item 20C: none (research schema owned by item 20B)
prerequisites: item 20B research-api/research-worker reachable with matching service token
trading core: existing quant:8091 and /live/* stay unchanged; no extra start dependency
rollback: close RESEARCH_SCHEDULE_ENABLED and RESEARCH_JOBS_ENABLED first, restore previous images, keep research tables
EOF
}

case "$COMMAND" in
  check)
    require_var COMPOSE_PROJECT_NAME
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
    compose up -d --no-deps --pull never backend frontend
    echo "isolated backend/frontend applied with new entry points closed unless flags were enabled; run verify"
    ;;
  verify)
    require_images
    compose ps backend frontend
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${BACKEND_PORT:?}/actuator/health" >/dev/null
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${FRONTEND_PORT:?}/research?tab=jobs" >/dev/null
    if [ -z "${API_VERIFY_COOKIE_FILE:-}" ] || [ ! -f "$API_VERIFY_COOKIE_FILE" ]; then
      echo "BLOCKER: API_VERIFY_COOKIE_FILE is required to verify authenticated research jobs" >&2
      exit 2
    fi
    body="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      -b "$API_VERIFY_COOKIE_FILE" \
      "http://127.0.0.1:${FRONTEND_PORT}/api/quant/research/status")"
    printf '%s' "$body" | grep -q '"jobsEnabled"' || {
      echo "research status response mismatch" >&2; exit 1; }
    printf '%s' "$body" | grep -q '"schedule"' || {
      echo "research schedule status missing" >&2; exit 1; }
    echo "isolated HTTP verification passed; inspect queue/heartbeat fields and use a manual job before enabling schedule"
    ;;
  rollback)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "rollback requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_var BACKEND_OLD_IMAGE
    require_var FRONTEND_OLD_IMAGE
    docker image inspect "$BACKEND_OLD_IMAGE" >/dev/null 2>&1 || { echo "old backend image missing" >&2; exit 2; }
    docker image inspect "$FRONTEND_OLD_IMAGE" >/dev/null 2>&1 || { echo "old frontend image missing" >&2; exit 2; }
    BACKEND_IMAGE="$BACKEND_OLD_IMAGE" FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE" \
      RESEARCH_JOBS_ENABLED=false RESEARCH_SCHEDULE_ENABLED=false \
      compose up -d --no-deps --pull never backend frontend
    echo "previous backend/frontend images restored with new entry points closed; research data and in-flight jobs retained"
    ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
