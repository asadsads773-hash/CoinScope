#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST="$SCRIPT_DIR/manifest.json"
SUMS="$SCRIPT_DIR/SHA256SUMS"
COMPOSE="$SCRIPT_DIR/compose.release.yaml"
MIGRATION="$SCRIPT_DIR/migrations/V12_23__quant_research_job.sql"
ACTION=${1:-}
shift || true
CONFIG=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --config) CONFIG="${2:-}"; shift 2 ;;
    *) printf 'unknown argument: %s\n' "$1" >&2; exit 2 ;;
  esac
done
[ -n "$CONFIG" ] || { printf 'usage: release.sh check|plan|apply|verify|rollback --config /path/to/release.env\n' >&2; exit 2; }
[ -f "$CONFIG" ] || { printf 'BLOCKED: config not found: %s\n' "$CONFIG" >&2; exit 1; }
set -a
# shellcheck disable=SC1090
. "$CONFIG"
set +a

fail() { printf 'BLOCKED: %s\n' "$*" >&2; exit 1; }
info() { printf '%s\n' "$*"; }
require_file() { [ -f "$1" ] || fail "missing required file: $1"; }

check_package() {
  require_file "$MANIFEST"
  require_file "$SUMS"
  require_file "$COMPOSE"
  require_file "$MIGRATION"
  python3 - "$SCRIPT_DIR" "$SUMS" <<'PY'
import hashlib, pathlib, sys
root = pathlib.Path(sys.argv[1]).resolve()
sums = pathlib.Path(sys.argv[2])
seen = set()
for line in sums.read_text(encoding='utf-8').splitlines():
    if not line.strip(): continue
    digest, relative = line.split('  ', 1)
    target = (root / relative).resolve()
    if root not in target.parents and target != root:
        raise SystemExit('checksum path escapes package: ' + relative)
    if not target.is_file():
        raise SystemExit('missing checksum target: ' + relative)
    actual = hashlib.sha256(target.read_bytes()).hexdigest()
    if actual != digest:
        raise SystemExit('checksum mismatch: ' + relative)
    seen.add(relative)
print('checksums verified:', len(seen))
PY
  python3 - "$MANIFEST" "$MIGRATION" <<'PY'
import hashlib, json, pathlib, sys
m = json.load(open(sys.argv[1], encoding='utf-8'))
if m.get('task') != '23': raise SystemExit('manifest.task must be 23')
if m.get('status') != 'CANDIDATE_NOT_DEPLOYABLE':
    raise SystemExit('this candidate is not marked CANDIDATE_NOT_DEPLOYABLE')
migration = pathlib.Path(sys.argv[2])
declared = (m.get('migrations') or [{}])[0].get('sha256')
if declared and hashlib.sha256(migration.read_bytes()).hexdigest() != declared:
    raise SystemExit('migration checksum mismatch')
flags = (m.get('compatibility') or {}).get('featureFlags') or {}
for key in ('RESEARCH_JOBS_ENABLED', 'RESEARCH_SCHEDULE_ENABLED', 'RESEARCH_BACKTEST_ENABLED'):
    if flags.get(key) is not False: raise SystemExit(key + ' must default false')
print('manifest structure verified; task=23')
PY
}

check_isolated() {
  [ "${ISOLATED_TEST_ONLY:-}" = "1" ] || fail "ISOLATED_TEST_ONLY must be 1"
  case "${COMPOSE_PROJECT_NAME:-}" in
    *isolated*|*rehearsal*|*test*) : ;;
    *) fail "COMPOSE_PROJECT_NAME must contain isolated/rehearsal/test" ;;
  esac
  : "${RELEASE_BASE_COMPOSE_FILES:?Set RELEASE_BASE_COMPOSE_FILES}"
  : "${RELEASE_ENV_FILE:?Set RELEASE_ENV_FILE}"
  require_file "$RELEASE_BASE_COMPOSE_FILES"
  require_file "$RELEASE_ENV_FILE"
}

docker_compose() {
  RUNTIME=${RELEASE_RUNTIME_BIN:-docker}
  "$RUNTIME" compose --project-name "$COMPOSE_PROJECT_NAME" --env-file "$RELEASE_ENV_FILE" \
    -f "$RELEASE_BASE_COMPOSE_FILES" -f "$COMPOSE" "$@"
}

require_docker() {
  command -v "${RELEASE_RUNTIME_BIN:-docker}" >/dev/null 2>&1 || fail "Docker runtime is not available"
  "${RELEASE_RUNTIME_BIN:-docker}" info >/dev/null 2>&1 || fail "Docker daemon is not available"
  docker_compose config --quiet || fail "Compose configuration is invalid"
}

case "$ACTION" in
  check)
    check_package
    check_isolated
    require_docker
    info "PASS: candidate package and isolated configuration are structurally valid."
    ;;
  plan)
    check_package
    check_isolated
    info "PLAN (read-only):"
    info "  1. Verify image references and previous image IDs outside this package."
    info "  2. Run the V12_23 migration once in the isolated database."
    info "  3. Apply compose.release.yaml with flags false."
    info "  4. Run verify; do not enable RESEARCH_JOBS_ENABLED until operator acceptance."
    ;;
  apply)
    check_package
    check_isolated
    [ "${MIGRATION_ALREADY_APPLIED:-NO}" = "YES" ] || fail "set MIGRATION_ALREADY_APPLIED=YES only after a verified isolated migration"
    require_docker
    docker_compose up -d --no-deps research-quant backend frontend
    info "APPLIED candidate services with research entry flags still false."
    ;;
  verify)
    check_package
    check_isolated
    require_docker
    docker_compose ps backend frontend
    info "VERIFY requires the deployment operator to record health, auth and backtest evidence in manifest.json."
    ;;
  rollback)
    check_package
    check_isolated
    flag_args="RESEARCH_JOBS_ENABLED=false RESEARCH_SCHEDULE_ENABLED=false RESEARCH_BACKTEST_ENABLED=false"
    info "ROLLBACK plan: stop new research entry, wait for active jobs, restore previous backend/frontend images, preserve quant_research_job tables and volumes."
    info "Set BACKEND_IMAGE/BACKEND_OLD_IMAGE, FRONTEND_IMAGE/FRONTEND_OLD_IMAGE and QUANT_RESEARCH_IMAGE/QUANT_RESEARCH_OLD_IMAGE from the approved release record; no volume deletion is permitted."
    info "Flags to restore: $flag_args"
    ;;
  *)
    fail "action must be check, plan, apply, verify or rollback"
    ;;
esac
