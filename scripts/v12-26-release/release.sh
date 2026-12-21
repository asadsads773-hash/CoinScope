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
  local name="$1" value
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
  require_var QUANT_IMAGE
  require_var BACKEND_IMAGE
  require_var FRONTEND_IMAGE
  command -v docker >/dev/null 2>&1 || { echo "docker is unavailable" >&2; exit 2; }
  docker info >/dev/null 2>&1 || { echo "docker daemon is unavailable" >&2; exit 2; }
  for name in QUANT_IMAGE BACKEND_IMAGE FRONTEND_IMAGE; do
    local image="${!name}"
    docker image inspect "$image" >/dev/null 2>&1 || {
      echo "$name image is not loaded: $image" >&2; exit 2; }
  done
}

print_plan() {
  cat <<EOF
release: ${RELEASE_ID:-unknown}
project: ${COMPOSE_PROJECT_NAME:-missing}
base compose: ${RELEASE_BASE_COMPOSE_FILES:-missing}
quant image: ${QUANT_IMAGE:-missing}
backend image: ${BACKEND_IMAGE:-missing}
frontend image: ${FRONTEND_IMAGE:-missing}
item-26 flag default: ${OOS_ENABLED:-false}
affected services: quant, backend, frontend
migrations: backend/src/main/resources/db/migration/V12_26__quant_out_of_sample.sql
restart trading core: backend/quant restart required; preflight active sessions and orders
holdout policy: explicit first view, global claim ledger, repeats use cache only
rollback: disable item-26 flag, restore previous images, retain task/version/view tables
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
    compose up -d --no-deps --pull never quant
    compose up -d --no-deps --pull never backend
    compose up -d --no-deps --pull never frontend
    echo "isolated item-26 services applied; run verify before any conclusion"
    ;;
  verify)
    require_images
    compose ps quant backend frontend
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${QUANT_PORT:?}/health" >/dev/null
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${BACKEND_PORT:?}/actuator/health" >/dev/null
    curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      "http://127.0.0.1:${FRONTEND_PORT:?}/quant-research?tab=validation" >/dev/null
    if [ -z "${API_VERIFY_COOKIE_FILE:-}" ] || [ ! -f "$API_VERIFY_COOKIE_FILE" ]; then
      echo "BLOCKER: API_VERIFY_COOKIE_FILE is required to verify authenticated item-26 APIs" >&2
      exit 2
    fi
    body="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" \
      -b "$API_VERIFY_COOKIE_FILE" \
      "http://127.0.0.1:${FRONTEND_PORT}/api/quant/out-of-sample/tasks")"
    printf '%s' "$body" | grep -q '"tasks"' || {
      echo "item-26 task list response mismatch" >&2; exit 1; }
    if [ "${OOS_ENABLED:-false}" = "false" ]; then
      printf '%s' "$body" | grep -q '"enabled":false' || {
        echo "item-26 must start disabled" >&2; exit 1; }
    fi
    echo "isolated HTTP verification passed; complete browser, persistence and rollback evidence"
    ;;
  rollback)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "rollback requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_var QUANT_OLD_IMAGE
    require_var BACKEND_OLD_IMAGE
    require_var FRONTEND_OLD_IMAGE
    for image in "$QUANT_OLD_IMAGE" "$BACKEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE"; do
      docker image inspect "$image" >/dev/null 2>&1 || { echo "old image missing: $image" >&2; exit 2; }
    done
    QUANT_IMAGE="$QUANT_OLD_IMAGE" BACKEND_IMAGE="$BACKEND_OLD_IMAGE" \
      FRONTEND_IMAGE="$FRONTEND_OLD_IMAGE" OOS_ENABLED=false COINSCOPE_OOS_ENABLED=false \
      compose up -d --no-deps --pull never quant backend frontend
    echo "previous images restored, item-26 disabled, task/version/view tables preserved; re-run verify"
    ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
