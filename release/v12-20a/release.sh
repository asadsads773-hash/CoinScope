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

# Item 20A must never reuse the live project or the retired research project.
require_isolated_project() {
  require_var COMPOSE_PROJECT_NAME
  case "$COMPOSE_PROJECT_NAME" in
    real-time-quotes|coinscope-research|coinscope-v12)
      echo "refusing to use existing or retired project name: $COMPOSE_PROJECT_NAME" >&2
      exit 2 ;;
  esac
  case "$COMPOSE_PROJECT_NAME" in
    *isolated*|*rehearsal*|*test*) ;;
    *) echo "COMPOSE_PROJECT_NAME must look isolated (contain isolated/rehearsal/test)" >&2; exit 2 ;;
  esac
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
  local env_files=()
  if [ -n "${RESEARCH_V12_BASE_ENV_FILE:-}" ]; then
    [ -f "$RESEARCH_V12_BASE_ENV_FILE" ] || { echo "missing base env file: $RESEARCH_V12_BASE_ENV_FILE" >&2; exit 2; }
    env_files+=(--env-file "$RESEARCH_V12_BASE_ENV_FILE")
  fi
  env_files+=(--env-file "$CONFIG")
  docker compose -p "${COMPOSE_PROJECT_NAME:?}" "${base[@]}" -f "$ROOT/compose.release.yaml" \
    "${env_files[@]}" "$@"
}

compose_isolated() {
  mapfile -t base < <(base_compose)
  local env_files=()
  if [ -n "${RESEARCH_V12_BASE_ENV_FILE:-}" ]; then
    [ -f "$RESEARCH_V12_BASE_ENV_FILE" ] || { echo "missing base env file: $RESEARCH_V12_BASE_ENV_FILE" >&2; exit 2; }
    env_files+=(--env-file "$RESEARCH_V12_BASE_ENV_FILE")
  fi
  env_files+=(--env-file "$CONFIG")
  docker compose -p "${COMPOSE_PROJECT_NAME:?}" "${base[@]}" -f "$ROOT/compose.release.yaml" \
    -f "$ROOT/compose.isolated.yaml" "${env_files[@]}" "$@"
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

require_image() {
  require_var RESEARCH_V12_IMAGE
  require_var RESEARCH_V12_IMAGE_ID
  command -v docker >/dev/null 2>&1 || { echo "docker is unavailable" >&2; exit 2; }
  docker info >/dev/null 2>&1 || { echo "docker daemon is unavailable" >&2; exit 2; }
  docker image inspect "$RESEARCH_V12_IMAGE" >/dev/null 2>&1 || {
    echo "research image is not loaded: $RESEARCH_V12_IMAGE" >&2; exit 2; }
  actual="$(docker image inspect --format '{{.Id}}' "$RESEARCH_V12_IMAGE")"
  [ "$actual" = "$RESEARCH_V12_IMAGE_ID" ] || {
    echo "image id mismatch: loaded $actual, manifest $RESEARCH_V12_IMAGE_ID" >&2; exit 1; }
}

print_plan() {
  local identity_state="missing"
  if [ -n "${RESEARCH_V12_DIAGNOSTICS_TOKEN:-}" ]; then identity_state="configured"; fi
  cat <<EOF
release: ${RELEASE_ID:-unknown}
project: ${COMPOSE_PROJECT_NAME:-missing}
base compose: ${RELEASE_BASE_COMPOSE_FILES:-missing}
research image: ${RESEARCH_V12_IMAGE:-missing}
affected services: research-api only
host ports: none in compose.release.yaml; loopback ${RESEARCH_V12_TEST_PORT:-unset} only with compose.isolated.yaml
diagnostics default: ${RESEARCH_V12_DIAGNOSTICS_ENABLED:-false}
diagnostics identity: ${identity_state}
diagnostics max concurrency: ${RESEARCH_V12_DIAGNOSTICS_MAX_CONCURRENCY:-1}
request body max bytes: ${RESEARCH_REQUEST_MAX_BYTES:-524288}
credentials injected: none (isolated diagnostics token only when explicitly enabled)
migrations: none
touches quant:8091 or Java routes: no
rollback: docker compose ... stop research-api
EOF
}

verify_ready() {
  local base="http://127.0.0.1:${RESEARCH_V12_TEST_PORT:?}/health"
  curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" "$base/live" >/dev/null
  ready="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" "$base/ready")"
  printf '%s' "$ready" | grep -q '"status":"UP"' || { echo "research-api is not ready" >&2; exit 1; }
  printf '%s' "$ready" | grep -q '"ok":true' || { echo "dependency lock is not satisfied" >&2; exit 1; }
  echo "health/live and health/ready are UP"
}

verify_market_state() {
  require_var RESEARCH_V12_FIXTURE
  require_var RESEARCH_V12_DIAGNOSTICS_TOKEN
  [ -f "$RESEARCH_V12_FIXTURE" ] || { echo "fixture not found: $RESEARCH_V12_FIXTURE" >&2; exit 2; }
  payload="$(python3 -c 'import json,sys; print(json.dumps(json.load(open(sys.argv[1], encoding="utf-8"))["payload"]))' "$RESEARCH_V12_FIXTURE")"
  body="$(curl --fail --silent --show-error --max-time 120 \
    -H 'Content-Type: application/json' -d "$payload" \
    -H "X-Research-Diagnostics-Token: ${RESEARCH_V12_DIAGNOSTICS_TOKEN}" \
    "http://127.0.0.1:${RESEARCH_V12_TEST_PORT}/internal/v1/diagnostics/market-state")"
  printf '%s' "$body" | grep -q '"executionMode":"research"' || { echo "executionMode is not research" >&2; exit 1; }
  printf '%s' "$body" | grep -q '"inputDigest":"sha256:' || { echo "missing input digest" >&2; exit 1; }
  echo "frozen market-state computation returned research output with a digest"
}

verify_release_shape() {
  config_json="$(compose --profile research-v12 config --format json)"
  printf '%s' "$config_json" | python3 -c '
import json, os, sys
service = json.load(sys.stdin)["services"]["research-api"]
if service.get("ports"):
    raise SystemExit("release override must not publish host ports")
if set(service.get("networks") or {}) != {"research-v12-internal"}:
    raise SystemExit("release override must use only the dedicated internal network")
environment = service.get("environment", {})
if environment.get("RESEARCH_V12_DIAGNOSTICS_ENABLED") != "false":
    raise SystemExit("diagnostics must default to false in the release override")
if environment.get("RESEARCH_V12_DIAGNOSTICS_TOKEN"):
    raise SystemExit("release override must not inject a diagnostics token")
expected_cap = os.environ.get("RESEARCH_REQUEST_MAX_BYTES") or "524288"
if environment.get("RESEARCH_REQUEST_MAX_BYTES") != expected_cap:
    raise SystemExit("release request body cap does not match the configured value")
healthcheck = (service.get("healthcheck") or {}).get("test") or []
if isinstance(healthcheck, str):
    healthcheck = [healthcheck]
if not any("/health/ready" in str(part) for part in healthcheck):
    raise SystemExit("release healthcheck must use /health/ready")
print("release override: no host ports, internal network only, diagnostics closed")
'
}

verify_isolated_shape() {
  config_json="$(compose_isolated --profile research-v12 config --format json)"
  printf '%s' "$config_json" | python3 -c '
import json, sys
service = json.load(sys.stdin)["services"]["research-api"]
ports = service.get("ports") or []
if len(ports) != 1 or ports[0].get("host_ip") != "127.0.0.1":
    raise SystemExit("isolated override must publish exactly one loopback-only port")
environment = service.get("environment", {})
if environment.get("RESEARCH_V12_DIAGNOSTICS_ENABLED") != "true":
    raise SystemExit("isolated override must explicitly open diagnostics")
if not environment.get("RESEARCH_V12_DIAGNOSTICS_TOKEN"):
    raise SystemExit("isolated diagnostics require an explicit identity token")
print("isolated override: loopback-only port, explicit diagnostics token")
'
}

case "$COMMAND" in
  check)
    require_isolated_project
    checksums
    if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
      echo "docker daemon: reachable"
    else
      echo "BLOCKER: docker daemon is unavailable; candidate remains not deployable" >&2
      exit 1
    fi
    require_image
    compose config --quiet
    verify_release_shape
    print_plan
    ;;
  plan)
    require_isolated_project
    checksums
    verify_release_shape
    print_plan
    ;;
  apply)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "apply requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_isolated_project
    require_image
    compose_isolated config --quiet
    verify_isolated_shape
    compose_isolated --profile research-v12 up -d --no-deps --pull never research-api
    echo "isolated research-api applied; run verify before any conclusion"
    ;;
  verify)
    [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "verify requires ISOLATED_TEST_ONLY=1" >&2; exit 2; }
    require_isolated_project
    require_image
    compose_isolated --profile research-v12 ps research-api
    verify_isolated_shape
    verify_ready
    verify_release_shape
    verify_market_state
    echo "isolated verification passed; the release override itself publishes no port"
    ;;
  rollback)
    require_isolated_project
    compose_isolated --profile research-v12 stop research-api
    echo "research-api stopped; quant:8091 and Java routes were never modified; no volume or data to clean"
    ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
