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

require_secret_file() {
  require_var "$1"
  local path
  path="$(printenv "$1")"
  [ -r "$path" ] || { echo "secret file is not readable: $path" >&2; exit 2; }
}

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

require_isolated_apply() {
  [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || { echo "this candidate refuses non-isolated apply/verify" >&2; exit 2; }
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

require_secret_settings() {
  require_var RESEARCH_V12_IMAGE
  require_var RESEARCH_INTERNAL_TOKEN_FILE
  require_var RESEARCH_API_DB_PASSWORD_FILE
  require_var RESEARCH_WORKER_DB_PASSWORD_FILE
  require_var RESEARCH_MIGRATION_DB_PASSWORD_FILE
  require_var RESEARCH_MYSQL_ROOT_PASSWORD_FILE
}

require_secret_files() {
  require_secret_file RESEARCH_INTERNAL_TOKEN_FILE
  require_secret_file RESEARCH_API_DB_PASSWORD_FILE
  require_secret_file RESEARCH_WORKER_DB_PASSWORD_FILE
  require_secret_file RESEARCH_MIGRATION_DB_PASSWORD_FILE
  require_secret_file RESEARCH_MYSQL_ROOT_PASSWORD_FILE
}

require_image() {
  require_var RESEARCH_V12_IMAGE
  require_var RESEARCH_V12_IMAGE_ID
  command -v docker >/dev/null 2>&1 || { echo "docker is unavailable" >&2; exit 2; }
  docker info >/dev/null 2>&1 || { echo "docker daemon is unavailable" >&2; exit 2; }
  docker image inspect "$RESEARCH_V12_IMAGE" >/dev/null 2>&1 || {
    echo "research image is not loaded: $RESEARCH_V12_IMAGE" >&2; exit 2; }
  local actual
  actual="$(docker image inspect --format '{{.Id}}' "$RESEARCH_V12_IMAGE")"
  [ "$actual" = "$RESEARCH_V12_IMAGE_ID" ] || {
    echo "image id mismatch: loaded $actual, manifest $RESEARCH_V12_IMAGE_ID" >&2; exit 1; }
}

verify_release_shape() {
  local config_json
  config_json="$(compose --profile research-v12 config --format json)"
  printf '%s' "$config_json" | python3 -c '
import json, sys
services = json.load(sys.stdin)["services"]
required = ["research-api", "research-worker", "research-migrate"]
for name in required:
    service = services[name]
    if service.get("ports"):
        raise SystemExit(f"{name} must not publish host ports")
    if "research-v12-internal" not in (service.get("networks") or {}):
        raise SystemExit(f"{name} must join research-v12-internal")
    environment = service.get("environment") or {}
    if any(key.startswith("OKX_") for key in environment):
        raise SystemExit(f"{name} must not receive OKX credentials")
for name, service in services.items():
    if name.startswith("research-"):
        continue
    depends_on = service.get("depends_on") or {}
    dependencies = set(depends_on) if isinstance(depends_on, dict) else set(depends_on)
    if any(dependency.startswith("research-") for dependency in dependencies):
        raise SystemExit(f"{name} must not depend on research services at startup")
if services["research-api"]["environment"].get("RESEARCH_V12_DIAGNOSTICS_ENABLED") != "false":
    raise SystemExit("diagnostics must default to false in the release override")
if services["research-api"]["environment"].get("RESEARCH_INTAKE_ENABLED") not in {"true", "false"}:
    raise SystemExit("intake gate must be explicit")
if services["research-worker"]["environment"].get("RESEARCH_CLAIM_ENABLED") not in {"true", "false"}:
    raise SystemExit("claim gate must be explicit")
print("release override: no host ports, internal-only API network, diagnostics closed")
'
}

verify_isolated_shape() {
  local config_json
  config_json="$(compose_isolated --profile research-v12 --profile research-v12-isolated config --format json)"
  printf '%s' "$config_json" | python3 -c '
import json, os, sys
services = json.load(sys.stdin)["services"]
api = services["research-api"]
ports = api.get("ports") or []
if len(ports) != 1:
    raise SystemExit("isolated API must publish exactly one loopback port")
port = ports[0]
if port.get("host_ip") != "127.0.0.1" or int(port.get("target", 0)) != 8100:
    raise SystemExit("isolated API port must be 127.0.0.1:<test-port>:8100")
if str(port.get("published")) != os.environ["RESEARCH_V12_TEST_PORT"]:
    raise SystemExit("isolated API port differs from RESEARCH_V12_TEST_PORT")
for name in ["research-worker", "research-migrate", "research-mysql-isolated"]:
    if services[name].get("ports"):
        raise SystemExit(f"{name} must not publish a host port")
for name in ["research-api", "research-worker", "research-migrate"]:
    service = services[name]
    networks = service.get("networks") or {}
    if "research-v12-isolated-db" not in networks or "default" in networks:
        raise SystemExit(f"{name} must use isolated research database network only")
    if service.get("environment", {}).get("RESEARCH_DB_HOST") != "research-mysql-isolated":
        raise SystemExit(f"{name} must target research-mysql-isolated")
if api["environment"].get("RESEARCH_V12_DIAGNOSTICS_ENABLED") != "true":
    raise SystemExit("diagnostics may open only in the isolated override")
print("isolated stack: dedicated MySQL, loopback API only, no base-network access")
'
}

print_plan() {
  cat <<EOF
release: ${RELEASE_ID:-unknown}
project: ${COMPOSE_PROJECT_NAME:-missing}
base compose: ${RELEASE_BASE_COMPOSE_FILES:-missing}
research image: ${RESEARCH_V12_IMAGE:-missing}
affected services: research-migrate, research-api, research-worker
host ports: none in release override; loopback ${RESEARCH_V12_TEST_PORT:-unset} only in isolated override
diagnostics default: ${RESEARCH_V12_DIAGNOSTICS_ENABLED:-false}
intake gate: ${RESEARCH_INTAKE_ENABLED:-false}
claim gate: ${RESEARCH_CLAIM_ENABLED:-false}
credentials: dedicated research DB users and internal token from secret files only
migrations: 001 through 008, idempotent checksum ledger with exact version/permission readiness
rollback: close intake, gracefully stop worker, verify RUNNING/lease drain, retain tables and rows
EOF
}

wait_healthy() {
  local service="$1"
  local timeout="${2:-90}"
  local deadline=$((SECONDS + timeout))
  while [ "$SECONDS" -lt "$deadline" ]; do
    container="$(compose_isolated --profile research-v12 --profile research-v12-isolated ps -q "$service" || true)"
    if [ -n "$container" ]; then
      status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container" 2>/dev/null || true)"
      [ "$status" = "healthy" ] && return 0
    fi
    sleep 2
  done
  echo "service did not become healthy: $service" >&2
  return 1
}

verify_ready() {
  local base="http://127.0.0.1:${RESEARCH_V12_TEST_PORT:?}/health"
  local deadline=$((SECONDS + ${RESEARCH_V12_RELEASE_TIMEOUT_SECONDS:-120}))
  local ready=""
  while [ "$SECONDS" -lt "$deadline" ]; do
    if curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" "$base/live" >/dev/null 2>&1; then
      ready="$(curl --fail --silent --show-error --max-time "${RELEASE_HTTP_TIMEOUT_SECONDS:-10}" "$base/ready" 2>/dev/null || true)"
      if printf '%s' "$ready" | grep -q '"status":"UP"' \
        && printf '%s' "$ready" | grep -q '"ok":true' \
        && printf '%s' "$ready" | grep -q '"available":true'; then
        echo "health/live and health/ready are UP; dependency lock and research schema are ready"
        return 0
      fi
    fi
    sleep 2
  done
    echo "research-api did not become ready" >&2
  return 1
}

verify_job_path() {
  if [ "${RESEARCH_INTAKE_ENABLED:-false}" = "true" ] && [ "${RESEARCH_CLAIM_ENABLED:-false}" = "true" ]; then
    require_var RESEARCH_V12_FIXTURE
    [ -f "$RESEARCH_V12_FIXTURE" ] || { echo "fixture not found: $RESEARCH_V12_FIXTURE" >&2; exit 2; }
    python3 "$ROOT/verify_job.py" \
      --base-url "http://127.0.0.1:${RESEARCH_V12_TEST_PORT}" \
      --token-file "$RESEARCH_INTERNAL_TOKEN_FILE" \
      --fixture "$RESEARCH_V12_FIXTURE" \
      --key "${RESEARCH_V12_RELEASE_VERIFY_KEY:-v12-20b-isolated-verify}" \
      --timeout "${RESEARCH_V12_RELEASE_TIMEOUT_SECONDS:-120}"
  elif [ "${RESEARCH_V12_REQUIRE_JOB_PATH:-0}" = "1" ]; then
    echo "full job verification required, but intake/claim gates are not both true" >&2
    exit 1
  else
    echo "job path not executed because intake/claim gates are closed"
  fi
}

verify_tables_retained() {
  local result
  result="$(compose_isolated --profile research-v12 --profile research-v12-isolated \
    exec -T -e RESEARCH_DB_NAME="${RESEARCH_DB_NAME:-coinscope_research}" research-mysql-isolated \
    sh -c 'MYSQL_PWD="$(cat /run/secrets/research_mysql_root_password)" mysql -uroot \
      -D "$RESEARCH_DB_NAME" -N -e "
      SELECT COUNT(*) FROM information_schema.tables
      WHERE table_schema = DATABASE()
        AND table_name IN (\"schema_migrations\",\"research_inputs\",\"research_jobs\",\"research_events\",\"research_results\",\"research_checkpoints\",\"research_worker_lanes\",\"research_workers\");
      SELECT COUNT(*) FROM schema_migrations;
      SELECT COUNT(*) FROM research_jobs;
    "')"
  printf '%s\n' "$result"
  mapfile -t counts <<< "$result"
  [ "${counts[0]:-}" = "8" ] || { echo "research tables were not retained" >&2; exit 1; }
  [ "${counts[1]:-}" = "8" ] || { echo "migration ledger was not retained" >&2; exit 1; }
}

case "$COMMAND" in
  check)
    require_isolated_project
    checksums
    require_secret_settings
    require_secret_files
    if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
      echo "docker daemon: reachable"
    else
      echo "BLOCKER: docker daemon is unavailable; candidate remains not deployable" >&2
      exit 1
    fi
    require_image
    verify_release_shape
    verify_isolated_shape
    print_plan
    ;;
  plan)
    require_isolated_project
    checksums
    require_secret_settings
    verify_release_shape
    verify_isolated_shape
    print_plan
    ;;
  apply)
    require_isolated_apply
    require_isolated_project
    checksums
    require_secret_files
    require_image
    verify_release_shape
    verify_isolated_shape
    compose_isolated --profile research-v12 --profile research-v12-isolated \
      up -d --no-deps --pull never research-mysql-isolated
    wait_healthy research-mysql-isolated 120
    compose_isolated --profile research-v12 --profile research-v12-isolated \
      run --rm --no-deps -T research-migrate
    compose_isolated --profile research-v12 --profile research-v12-isolated \
      up -d --no-deps --pull never research-api research-worker
    wait_healthy research-api 90
    wait_healthy research-worker 60
    echo "isolated research stack applied; run verify before any conclusion"
    ;;
  verify)
    require_isolated_apply
    require_isolated_project
    checksums
    require_secret_files
    require_image
    verify_release_shape
    verify_isolated_shape
    wait_healthy research-api 90
    wait_healthy research-worker 60
    verify_ready
    verify_job_path
    echo "isolated verification passed"
    ;;
  rollback)
    require_isolated_project
    require_secret_files
    verify_isolated_shape
    export RESEARCH_INTAKE_ENABLED=false
    export RESEARCH_CLAIM_ENABLED=false
    echo "rollback 1/4: closing new intake on research-api; worker is left running"
    compose_isolated --profile research-v12 --profile research-v12-isolated \
      up -d --no-deps --pull never --force-recreate research-api
    wait_healthy research-api 90
    echo "rollback 2/4: graceful worker stop; an already claimed lease finishes or expires"
    compose_isolated --profile research-v12 --profile research-v12-isolated \
      stop -t "${RESEARCH_V12_RELEASE_TIMEOUT_SECONDS:-120}" research-worker
    echo "rollback 3/4: verify drain using RUNNING jobs, leases and lane state"
    set +e
    python3 "$ROOT/wait_idle.py" \
      --base-url "http://127.0.0.1:${RESEARCH_V12_TEST_PORT}" \
      --token-file "$RESEARCH_INTERNAL_TOKEN_FILE" \
      --timeout "${RESEARCH_V12_RELEASE_TIMEOUT_SECONDS:-120}" \
      --require-intake-closed
    drain_status=$?
    set -e
    case "$drain_status" in
      0) echo "drain verified: no RUNNING jobs and no active heavy lane" ;;
      2) echo "PENDING_RECOVERY: rollback paused with RUNNING jobs; a claim-enabled worker is required to resume" ;;
      *) echo "rollback drain verification failed; research tables are retained" >&2; exit 1 ;;
    esac
    echo "rollback 4/4: restore compatible API image if provided and verify retained tables"
    if [ -n "${RESEARCH_V12_OLD_IMAGE:-}" ]; then
      require_var RESEARCH_V12_OLD_IMAGE_ID
      docker image inspect "$RESEARCH_V12_OLD_IMAGE" >/dev/null 2>&1 || {
        echo "previous research image is not loaded: $RESEARCH_V12_OLD_IMAGE" >&2; exit 2; }
      old_id="$(docker image inspect --format '{{.Id}}' "$RESEARCH_V12_OLD_IMAGE")"
      [ "$old_id" = "$RESEARCH_V12_OLD_IMAGE_ID" ] || {
        echo "previous image id mismatch" >&2; exit 1; }
      export RESEARCH_V12_IMAGE="$RESEARCH_V12_OLD_IMAGE"
      compose_isolated --profile research-v12 --profile research-v12-isolated \
        up -d --no-deps --pull never --force-recreate research-api
      wait_healthy research-api 90
      echo "research-api restored to previous image; research-worker stopped"
    else
      echo "research-worker stopped; research-api remains closed for intake on the current image"
    fi
    verify_tables_retained
    if [ "$drain_status" -eq 2 ]; then
      echo "rollback retained migrations, jobs, events, checkpoints and results with explicit PENDING_RECOVERY; no volume was removed"
      exit 3
    fi
    echo "rollback retained migrations, jobs, events, checkpoints and results; no volume was removed"
    ;;
  *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
