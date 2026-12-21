#!/bin/sh
set -eu
umask 077
LC_ALL=C
export LC_ALL
case "$(uname -s 2>/dev/null || true)" in
    MINGW*|MSYS*|CYGWIN*)
        if [ -z "${MSYS2_ENV_CONV_EXCL:-}" ]; then
            MSYS2_ENV_CONV_EXCL=FRONTEND_WS_URL
            export MSYS2_ENV_CONV_EXCL
        fi
        ;;
esac

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
MANIFEST_FILE="$SCRIPT_DIR/manifest.json"
SUMS_FILE="$SCRIPT_DIR/SHA256SUMS"
COMPOSE_RELEASE_FILE="$SCRIPT_DIR/compose.release.yaml"

ACTION=
CONFIG_PATH=
DRY_RUN=0

RELEASE_ID=
RELEASE_RUNTIME=
RELEASE_RUNTIME_BIN=
COMPOSE_PROJECT_NAME=
RELEASE_BASE_COMPOSE_FILES=
RELEASE_ENV_FILE=
RELEASE_STATE_DIR=
RELEASE_PREFLIGHT_EVIDENCE_FILE=
FRONTEND_PORT=
FRONTEND_PLATFORM=
FRONTEND_IMAGE=
FRONTEND_OLD_IMAGE=
FRONTEND_IMAGE_ID=
FRONTEND_IMAGE_DIGEST=
FRONTEND_OLD_IMAGE_ID=
FRONTEND_OLD_IMAGE_DIGEST=
FRONTEND_API_TARGET=
FRONTEND_RESEARCH_API_TARGET=
FRONTEND_WS_URL=/okx-ws/ws/v5/public
FRONTEND_WS_TARGET=
FRONTEND_OKX_WS_HTTP_PROXY=
FRONTEND_READY_ATTEMPTS=12
FRONTEND_READY_DELAY_SECONDS=5
RELEASE_HTTP_TIMEOUT_SECONDS=10
RELEASE_MAX_EVIDENCE_AGE_SECONDS=900
API_VERIFY_COOKIE_FILE=

RUNTIME_CMD=
WORK_DIR=
LOCK_DIR=
LOCK_HELD=0
CURRENT_FRONTEND_ID=
HTTP_STATUS=

info() {
    printf '%s\n' "$*"
}

die() {
    printf 'ERROR: %s\n' "$*" >&2
    exit 2
}

block() {
    printf 'BLOCKER: %s\n' "$*" >&2
    exit 1
}

usage() {
    cat <<'EOF'
Usage:
  release.sh check    --config PATH [--dry-run]
  release.sh plan     --config PATH [--dry-run]
  release.sh apply    --config PATH [--dry-run]
  release.sh verify   --config PATH [--dry-run]
  release.sh rollback --config PATH [--dry-run]

The script uses only the explicit project name, port, base Compose files,
environment file, protected evidence path and state directory in PATH.
--dry-run performs package/config checks and prints actions without invoking
the container runtime or changing state.
EOF
}

cleanup() {
    cleanup_status=$?
    trap - 0 1 2 15
    if [ "$LOCK_HELD" = 1 ] && [ -n "$LOCK_DIR" ]; then
        rm -f "$LOCK_DIR/owner" 2>/dev/null || true
        rmdir "$LOCK_DIR" 2>/dev/null || true
    fi
    if [ -n "$WORK_DIR" ]; then
        case "$WORK_DIR" in
            "${TMPDIR:-/tmp}"/coinscope-release.*)
                rm -rf "$WORK_DIR" 2>/dev/null || true
                ;;
        esac
    fi
    exit "$cleanup_status"
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        check|plan|apply|verify|rollback)
            [ -z "$ACTION" ] || die "only one action may be specified"
            ACTION=$1
            shift
            ;;
        --config)
            [ "$#" -ge 2 ] || die "--config requires a path"
            [ -z "$CONFIG_PATH" ] || die "--config may be supplied only once"
            CONFIG_PATH=$2
            shift 2
            ;;
        --config=*)
            [ -z "$CONFIG_PATH" ] || die "--config may be supplied only once"
            CONFIG_PATH=${1#--config=}
            shift
            ;;
        --dry-run)
            DRY_RUN=1
            shift
            ;;
        --help|-h)
            usage
            exit 0
            ;;
        *)
            die "unknown argument: $1"
            ;;
    esac
done

[ -n "$ACTION" ] || {
    usage >&2
    exit 2
}
[ -n "$CONFIG_PATH" ] || block "an explicit --config PATH is required"

WORK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/coinscope-release.XXXXXX")
trap cleanup 0
trap 'exit 130' 1 2 15

load_config() {
    [ -f "$CONFIG_PATH" ] || block "config file does not exist: $CONFIG_PATH"
    seen_keys=
    cr=$(printf '\r')
    while IFS= read -r raw_line || [ -n "$raw_line" ]; do
        line=${raw_line%"$cr"}
        case "$line" in
            ''|'#'*) continue ;;
        esac
        case "$line" in
            *=*) ;;
            *) block "config line must be KEY=value: unsupported syntax" ;;
        esac
        key=${line%%=*}
        value=${line#*=}
        case "$key" in
            ''|*[!A-Za-z0-9_]*|[0-9]*)
                block "invalid config key: $key"
                ;;
        esac
        case "$value" in
            \"*\")
                value=${value#\"}
                value=${value%\"}
                ;;
            \'*\')
                value=${value#\'}
                value=${value%\'}
                ;;
        esac
        case " $seen_keys " in
            *" $key "*) block "duplicate config key: $key" ;;
        esac
        seen_keys="$seen_keys $key"
        case "$key" in
            RELEASE_ID) RELEASE_ID=$value ;;
            RELEASE_RUNTIME) RELEASE_RUNTIME=$value ;;
            RELEASE_RUNTIME_BIN) RELEASE_RUNTIME_BIN=$value ;;
            COMPOSE_PROJECT_NAME) COMPOSE_PROJECT_NAME=$value ;;
            RELEASE_BASE_COMPOSE_FILES) RELEASE_BASE_COMPOSE_FILES=$value ;;
            RELEASE_ENV_FILE) RELEASE_ENV_FILE=$value ;;
            RELEASE_STATE_DIR) RELEASE_STATE_DIR=$value ;;
            RELEASE_PREFLIGHT_EVIDENCE_FILE) RELEASE_PREFLIGHT_EVIDENCE_FILE=$value ;;
            FRONTEND_PORT) FRONTEND_PORT=$value ;;
            FRONTEND_PLATFORM) FRONTEND_PLATFORM=$value ;;
            FRONTEND_IMAGE) FRONTEND_IMAGE=$value ;;
            FRONTEND_OLD_IMAGE) FRONTEND_OLD_IMAGE=$value ;;
            FRONTEND_IMAGE_ID) FRONTEND_IMAGE_ID=$value ;;
            FRONTEND_IMAGE_DIGEST) FRONTEND_IMAGE_DIGEST=$value ;;
            FRONTEND_OLD_IMAGE_ID) FRONTEND_OLD_IMAGE_ID=$value ;;
            FRONTEND_OLD_IMAGE_DIGEST) FRONTEND_OLD_IMAGE_DIGEST=$value ;;
            FRONTEND_API_TARGET) FRONTEND_API_TARGET=$value ;;
            FRONTEND_RESEARCH_API_TARGET) FRONTEND_RESEARCH_API_TARGET=$value ;;
            FRONTEND_WS_URL) FRONTEND_WS_URL=$value ;;
            FRONTEND_WS_TARGET) FRONTEND_WS_TARGET=$value ;;
            FRONTEND_OKX_WS_HTTP_PROXY) FRONTEND_OKX_WS_HTTP_PROXY=$value ;;
            FRONTEND_READY_ATTEMPTS) FRONTEND_READY_ATTEMPTS=$value ;;
            FRONTEND_READY_DELAY_SECONDS) FRONTEND_READY_DELAY_SECONDS=$value ;;
            RELEASE_HTTP_TIMEOUT_SECONDS) RELEASE_HTTP_TIMEOUT_SECONDS=$value ;;
            RELEASE_MAX_EVIDENCE_AGE_SECONDS) RELEASE_MAX_EVIDENCE_AGE_SECONDS=$value ;;
            API_VERIFY_COOKIE_FILE) API_VERIFY_COOKIE_FILE=$value ;;
            *)
                block "unsupported config key: $key"
                ;;
        esac
    done < "$CONFIG_PATH"
}

export RELEASE_ID RELEASE_RUNTIME RELEASE_RUNTIME_BIN COMPOSE_PROJECT_NAME
export RELEASE_BASE_COMPOSE_FILES RELEASE_ENV_FILE RELEASE_STATE_DIR
export RELEASE_PREFLIGHT_EVIDENCE_FILE FRONTEND_PORT FRONTEND_PLATFORM
export FRONTEND_IMAGE FRONTEND_OLD_IMAGE FRONTEND_IMAGE_ID FRONTEND_IMAGE_DIGEST
export FRONTEND_OLD_IMAGE_ID FRONTEND_OLD_IMAGE_DIGEST
export FRONTEND_API_TARGET FRONTEND_RESEARCH_API_TARGET
export FRONTEND_WS_URL FRONTEND_WS_TARGET FRONTEND_OKX_WS_HTTP_PROXY
export FRONTEND_READY_ATTEMPTS FRONTEND_READY_DELAY_SECONDS
export RELEASE_HTTP_TIMEOUT_SECONDS RELEASE_MAX_EVIDENCE_AGE_SECONDS
export API_VERIFY_COOKIE_FILE DRY_RUN

load_config

validate_static_package() {
    python3 - \
        "$SCRIPT_DIR" \
        "$MANIFEST_FILE" \
        "$SUMS_FILE" \
        "$COMPOSE_RELEASE_FILE" \
        "$WORK_DIR/compose_file_value" \
        "$WORK_DIR/release-facts.env" <<'PY'
import datetime
import hashlib
import json
import os
import re
import shlex
import sys
from pathlib import Path, PurePosixPath

root = Path(sys.argv[1]).resolve()
manifest_path = Path(sys.argv[2])
sums_path = Path(sys.argv[3])
compose_path = Path(sys.argv[4])
compose_value_path = Path(sys.argv[5])
facts_path = Path(sys.argv[6])
dry_run = os.environ.get("DRY_RUN") == "1"

REQUIRED_ENDPOINTS = [
    "/api/quant/live/income",
    "/api/quant/live/strategy-income",
    "/api/quant/live/trade-costs",
    "/api/quant/real/income",
    "/api/quant/real/strategy-income",
    "/api/quant/real/trade-costs",
]
REQUIRED_INCOME_FIELDS = {
    "currency", "scope", "environment", "from", "asOf", "asOfMillis", "complete",
    "grossRealizedPnl", "tradingFees", "fundingPnl", "netRealizedPnl", "transfers",
    "transfers.currency", "transfers.transferIn", "transfers.transferOut",
    "transfers.netExternalFlow", "transfers.billCount", "transfers.transferInCount",
    "transfers.transferOutCount",
    "calendar", "reconciliation", "reconciliation.complete",
    "calendar[].date", "calendar[].partial", "calendar[].netRealizedPnl",
    "calendar[].markets[].instId", "calendar[].markets[].billCount",
    "calendar[].markets[].grossRealizedPnl", "calendar[].markets[].tradingFees",
    "calendar[].markets[].fundingPnl", "calendar[].markets[].netRealizedPnl",
    "reconciliation.incomeScanComplete", "reconciliation.transferScanComplete",
    "reconciliation.balanceComplete", "reconciliation.balanceReconciled",
    "reconciliation.computedNetRealizedPnl", "reconciliation.reportedNetRealizedPnl",
    "reconciliation.difference", "reconciliation.netExternalFlow",
    "reconciliation.reportedBalanceChange", "reconciliation.unexplainedBalanceChange",
    "reconciliation.billSetDigest", "reconciliation.tradeBillCount",
    "reconciliation.fundingBillCount", "reconciliation.transferInCount",
    "reconciliation.transferOutCount", "reconciliation.unclassifiedBillCount",
    "reconciliation.uniqueBillCount", "reconciliation.duplicateIgnoredCount",
    "reconciliation.rowBalanceDifferenceCount",
}
REQUIRED_STRATEGY_FIELDS = {
    "currency", "from", "asOf", "complete", "unattributedFundingPnl", "strategies",
    "unattributedNetRealizedPnl", "environment", "scope",
    "strategies[].sessionId", "strategies[].instId", "strategies[].templateId",
    "strategies[].strategyName", "strategies[].bar", "strategies[].tradeBillCount",
    "strategies[].grossRealizedPnl", "strategies[].tradingFees",
    "strategies[].reconciled", "strategies[].fundingPnl",
    "strategies[].netRealizedPnl",
}
REQUIRED_TRADE_COST_FIELDS = {
    "environment", "currency", "scope", "from", "asOf", "asOfMillis", "complete",
    "costTreatment", "fundingTreatment", "fillScanComplete",
    "fillDuplicateIgnoredCount", "estimatePolicy", "estimatePolicy.source",
    "estimatePolicy.maxQuoteAgeMillis", "estimatePolicy.immediatePolicies",
    "estimatePolicy.passiveOrdersEstimated", "estimatePolicy.positiveSign",
    "billSetDigest", "fillSetDigest", "tradeBillCount", "fillCount", "itemCount",
    "matchedFillCount", "estimatedCount", "truncated", "items",
    "items[].billId", "items[].billTs", "items[].instId", "items[].orderId",
    "items[].clientOrderId", "items[].exchangeTradeId", "items[].fillId",
    "items[].positionEffect", "items[].side", "items[].actual",
    "items[].execution", "items[].reference", "items[].estimated",
    "items[].estimateUnavailableReason", "items[].reconciliation",
    "items[].actual.realizedPnl", "items[].actual.feeSigned",
    "items[].actual.balanceChange", "items[].actual.netAfterFee",
    "items[].execution.price", "items[].execution.contracts",
    "items[].execution.contractValue", "items[].execution.baseQuantity",
    "items[].execution.notionalUsdt", "items[].execution.source",
    "items[].reference.source", "items[].reference.usedForExecutionEstimate",
    "items[].reference.reason", "items[].reference.quoteAt",
    "items[].reference.quoteAtMillis", "items[].reference.quoteLagMillis",
    "items[].reference.bid", "items[].reference.ask", "items[].reference.mid",
    "items[].reference.nearTouch", "items[].reference.quotedSpreadPrice",
    "items[].reference.quotedSpreadBps", "items[].estimated.benchmark",
    "items[].estimated.costSign", "items[].estimated.includedInActualNet",
    "items[].estimated.halfSpreadBps", "items[].estimated.halfSpreadUsdt",
    "items[].estimated.slippageBps", "items[].estimated.slippageUsdt",
    "items[].estimated.totalDeviationBps", "items[].estimated.totalDeviationUsdt",
    "items[].reconciliation.fillMatched", "items[].reconciliation.billIdMatched",
    "items[].reconciliation.feeMatched", "items[].reconciliation.realizedPnlMatched",
    "items[].reconciliation.priceQuantityMatched",
    "items[].reconciliation.reconciled",
}
SECRET_KEY_PARTS = (
    "password", "passphrase", "secret", "authorization", "cookie", "api_key",
    "apikey", "access_token", "refresh_token",
)

def fail(message):
    print("BLOCKER: " + message, file=sys.stderr)
    sys.exit(1)

def cfg(name, required=True):
    value = os.environ.get(name, "")
    if required and value == "":
        fail("config variable is required: " + name)
    if "\n" in value or "\r" in value or "\x00" in value:
        fail("config variable contains a control character: " + name)
    return value

def cfg_int(name, minimum, maximum):
    raw = cfg(name)
    if re.fullmatch(r"[0-9]+", raw) is None:
        fail("config variable must be an integer: " + name)
    value = int(raw)
    if value < minimum or value > maximum:
        fail("config variable must be between " + str(minimum) + " and " + str(maximum) + ": " + name)
    return value

def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()

def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()

def valid_sha(value, prefixed=False):
    if not isinstance(value, str):
        return False
    pattern = r"sha256:[0-9a-f]{64}" if prefixed else r"[0-9a-f]{64}"
    return re.fullmatch(pattern, value) is not None

def is_absolute(value):
    return isinstance(value, str) and value != "" and Path(value).is_absolute()

def split_compose_list(raw):
    if "|" in raw:
        return raw.split("|")
    if ";" in raw:
        return raw.split(";")
    if re.match(r"^[A-Za-z]:[\\/]", raw):
        return re.split(r":(?=[A-Za-z]:[\\/])", raw)
    return raw.split(":")

def safe_package_path(relative, description):
    if not isinstance(relative, str) or relative == "":
        fail(description + " must be a non-empty relative path")
    if "\x00" in relative or "\n" in relative or "\r" in relative or "\\" in relative:
        fail(description + " contains an unsafe character")
    pure = PurePosixPath(relative)
    if pure.is_absolute() or any(part in ("", ".", "..") for part in pure.parts):
        fail(description + " must stay inside the release directory")
    full = root.joinpath(*pure.parts)
    try:
        full.resolve().relative_to(root)
    except ValueError:
        fail(description + " resolves outside the release directory")
    if full.is_symlink() or not full.is_file():
        fail(description + " is missing or is not a regular file: " + relative)
    return pure.as_posix(), full

def check_no_secret_keys(value, location):
    if isinstance(value, dict):
        for key, child in value.items():
            lowered = str(key).lower()
            if any(part in lowered for part in SECRET_KEY_PARTS):
                fail(location + " contains a credential-like key: " + str(key))
            check_no_secret_keys(child, location + "." + str(key))
    elif isinstance(value, list):
        for index, child in enumerate(value):
            check_no_secret_keys(child, location + "[" + str(index) + "]")

def dotted_has(obj, path):
    current = obj
    for part in path.split("."):
        if not isinstance(current, dict) or part not in current:
            return False
        current = current[part]
    return True

def require_field_set(actual, minimum, label):
    if not isinstance(actual, list) or not all(isinstance(item, str) for item in actual):
        fail(label + " must be a list of field names")
    missing = sorted(minimum - set(actual))
    if missing:
        fail(label + " is missing required fields: " + ", ".join(missing))

def validate_contract_evidence(evidence, manifest, project=None, fresh=False):
    check_no_secret_keys(evidence, "evidence")
    if fresh:
        if evidence.get("schemaVersion") != 1:
            fail("preflight evidence schemaVersion must be 1")
        if evidence.get("method") != "READ_ONLY":
            fail("preflight evidence method must be READ_ONLY")
        if project is not None and evidence.get("composeProject") != project:
            fail("preflight evidence composeProject does not match COMPOSE_PROJECT_NAME")
        if evidence.get("readOnlySql") is not True:
            fail("preflight evidence must declare readOnlySql=true")
        checked = evidence.get("checkedAt")
        if not isinstance(checked, str):
            fail("preflight evidence checkedAt is missing")
        try:
            stamp = datetime.datetime.fromisoformat(checked.replace("Z", "+00:00"))
        except ValueError:
            fail("preflight evidence checkedAt is not ISO-8601")
        if stamp.tzinfo is None:
            fail("preflight evidence checkedAt must include a timezone")
        now = datetime.datetime.now(datetime.timezone.utc)
        age = (now - stamp.astimezone(datetime.timezone.utc)).total_seconds()
        if age < -60:
            fail("preflight evidence checkedAt is in the future")
        if age > cfg_int("RELEASE_MAX_EVIDENCE_AGE_SECONDS", 60, 86400):
            fail("preflight evidence is stale; run a new read-only preflight")
        impact = evidence.get("tradingImpact")
        if not isinstance(impact, dict):
            fail("preflight evidence tradingImpact is missing")
        for key in (
            "activeDemoSessions", "activeRealSessions", "pendingDemoOrders",
            "pendingRealOrders", "openDemoPositions", "openRealPositions",
            "inFlightTasks",
        ):
            value = impact.get(key)
            if type(value) is not int or value != 0:
                fail("preflight evidence tradingImpact." + key + " must be integer 0")
        if impact.get("restartTradingCore") is not False:
            fail("preflight evidence tradingImpact.restartTradingCore must be false")
        if impact.get("affectedServices") != ["frontend"]:
            fail("preflight evidence affectedServices must be exactly ['frontend']")
        if impact.get("conclusion") != "FRONTEND_ONLY_NO_ACTIVE_TRADING_IMPACT":
            fail("preflight evidence tradingImpact.conclusion is not the required read-only conclusion")
    else:
        if evidence.get("method") not in ("READ_ONLY", "ISOLATED_READ_ONLY"):
            fail("packaged Java compatibility evidence method must be READ_ONLY or ISOLATED_READ_ONLY")
    contract = evidence.get("javaContract")
    if not isinstance(contract, dict) or contract.get("readOnlyRequests") is not True:
        fail("Java compatibility evidence must declare javaContract.readOnlyRequests=true")
    target_url = contract.get("targetUrl")
    if not isinstance(target_url, str) or not re.match(r"^https?://[^\s]+$", target_url):
        fail("Java compatibility evidence javaContract.targetUrl is invalid")
    if fresh and target_url != cfg("FRONTEND_API_TARGET"):
        fail("preflight evidence javaContract.targetUrl must equal FRONTEND_API_TARGET")
    endpoints = contract.get("endpoints")
    if not isinstance(endpoints, dict) or set(endpoints) != set(REQUIRED_ENDPOINTS):
        fail("Java compatibility evidence must contain exactly the six required endpoints")
    compat = manifest["compatibility"]
    for path in REQUIRED_ENDPOINTS:
        item = endpoints.get(path)
        if not isinstance(item, dict) or item.get("method") != "GET":
            fail("Java compatibility endpoint must be a read-only GET: " + path)
        if item.get("httpStatus") != 200:
            fail("Java compatibility endpoint did not record HTTP 200: " + path)
        fields = item.get("observedFields")
        if path.endswith("/income"):
            require_field_set(fields, set(compat["incomeFields"]), path + ".observedFields")
        elif path.endswith("/strategy-income"):
            require_field_set(fields, set(compat["strategyIncomeFields"]), path + ".observedFields")
        else:
            require_field_set(fields, set(compat["tradeCostFields"]), path + ".observedFields")

release_id = cfg("RELEASE_ID")
if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", release_id):
    fail("RELEASE_ID contains unsupported characters")
runtime = cfg("RELEASE_RUNTIME")
if runtime not in ("docker", "podman", "nerdctl"):
    fail("RELEASE_RUNTIME must be docker, podman or nerdctl")
runtime_bin = cfg("RELEASE_RUNTIME_BIN", required=False)
if runtime_bin:
    runtime_bin_absolute = is_absolute(runtime_bin) or (os.name == "nt" and runtime_bin.startswith("/"))
    if not runtime_bin_absolute or re.search(r"\s", runtime_bin):
        fail("RELEASE_RUNTIME_BIN must be an absolute path without whitespace")
project = cfg("COMPOSE_PROJECT_NAME")
if not re.fullmatch(r"[a-z0-9][a-z0-9_-]*", project):
    fail("COMPOSE_PROJECT_NAME must use lowercase letters, digits, underscore or hyphen")
base_raw = cfg("RELEASE_BASE_COMPOSE_FILES")
base_paths = split_compose_list(base_raw)
if not base_paths or any(not is_absolute(item) for item in base_paths):
    fail("RELEASE_BASE_COMPOSE_FILES must list explicit absolute paths")
for base in base_paths:
    if not Path(base).is_file():
        fail("base Compose file does not exist: " + base)
    try:
        Path(base).resolve().relative_to(root)
    except ValueError:
        pass
    else:
        fail("base Compose files must live outside the release directory: " + base)
env_file = cfg("RELEASE_ENV_FILE")
if not is_absolute(env_file) or not Path(env_file).is_file():
    fail("RELEASE_ENV_FILE must be an existing explicit absolute file")
try:
    Path(env_file).resolve().relative_to(root)
except ValueError:
    pass
else:
    fail("RELEASE_ENV_FILE must live outside the release directory")
state_dir = cfg("RELEASE_STATE_DIR")
if not is_absolute(state_dir):
    fail("RELEASE_STATE_DIR must be an explicit absolute path")
try:
    Path(state_dir).resolve().relative_to(root)
except ValueError:
    pass
else:
    fail("RELEASE_STATE_DIR must live outside the release directory")
preflight = cfg("RELEASE_PREFLIGHT_EVIDENCE_FILE", required=False)
if preflight:
    if not is_absolute(preflight):
        fail("RELEASE_PREFLIGHT_EVIDENCE_FILE must be an absolute path when set")
    try:
        Path(preflight).resolve().relative_to(root)
    except ValueError:
        pass
    else:
        fail("RELEASE_PREFLIGHT_EVIDENCE_FILE must live outside the release directory")
cookie_file = cfg("API_VERIFY_COOKIE_FILE", required=False)
if cookie_file:
    if not is_absolute(cookie_file) or not Path(cookie_file).is_file():
        fail("API_VERIFY_COOKIE_FILE must be an existing explicit absolute file when set")
    try:
        Path(cookie_file).resolve().relative_to(root)
    except ValueError:
        pass
    else:
        fail("API_VERIFY_COOKIE_FILE must live outside the release directory")
port_text = cfg("FRONTEND_PORT")
if not re.fullmatch(r"[0-9]+", port_text):
    fail("FRONTEND_PORT must be an integer")
port = int(port_text)
if not 1 <= port <= 65535:
    fail("FRONTEND_PORT must be between 1 and 65535")
cfg_int("FRONTEND_READY_ATTEMPTS", 1, 60)
cfg_int("FRONTEND_READY_DELAY_SECONDS", 0, 60)
cfg_int("RELEASE_HTTP_TIMEOUT_SECONDS", 1, 120)
cfg_int("RELEASE_MAX_EVIDENCE_AGE_SECONDS", 60, 86400)
platform = cfg("FRONTEND_PLATFORM")
if not re.fullmatch(r"linux/[a-z0-9_]+(?:/[a-z0-9_]+)?", platform):
    fail("FRONTEND_PLATFORM must be an explicit linux/<arch>[/<variant>] platform")
for name in (
    "FRONTEND_IMAGE_ID", "FRONTEND_OLD_IMAGE_ID",
):
    if not valid_sha(cfg(name), prefixed=True):
        fail(name + " must be sha256:<64 lowercase hex>")
for name in ("FRONTEND_IMAGE_DIGEST", "FRONTEND_OLD_IMAGE_DIGEST"):
    value = cfg(name, required=False)
    if value and not valid_sha(value, prefixed=True):
        fail(name + " must be empty or sha256:<64 lowercase hex>")
image_ref = cfg("FRONTEND_IMAGE")
old_ref = cfg("FRONTEND_OLD_IMAGE")
for label, value in (("FRONTEND_IMAGE", image_ref), ("FRONTEND_OLD_IMAGE", old_ref)):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/:@-]*", value):
        fail(label + " is not a valid immutable image reference")
if image_ref == old_ref or cfg("FRONTEND_IMAGE_ID") == cfg("FRONTEND_OLD_IMAGE_ID"):
    fail("release and rollback frontend images must be distinct")
for name in ("FRONTEND_API_TARGET", "FRONTEND_RESEARCH_API_TARGET"):
    if not re.match(r"^https?://[^\s]+$", cfg(name)):
        fail(name + " must be an http(s) URL")
if not cfg("FRONTEND_WS_URL").startswith("/okx-ws/ws/v5/"):
    fail("FRONTEND_WS_URL must stay under /okx-ws/ws/v5/")
ws_target = cfg("FRONTEND_WS_TARGET")
if not (
    re.match(r"^wss://[^\s]+$", ws_target)
    or re.match(r"^ws://(localhost|127\.0\.0\.1|\[::1\])(?::[0-9]+)?(?:/.*)?$", ws_target)
):
    fail("FRONTEND_WS_TARGET must use wss:// or an explicit loopback ws:// test target")
ws_proxy = cfg("FRONTEND_OKX_WS_HTTP_PROXY", required=False)
if ws_proxy and not re.match(r"^https?://[^\s]+$", ws_proxy):
    fail("FRONTEND_OKX_WS_HTTP_PROXY must be empty or an http(s) URL")

compose_files = [str(Path(item).resolve()) for item in base_paths]
compose_files.append(str(compose_path.resolve()))
compose_value_path.write_text(os.pathsep.join(compose_files), encoding="utf-8")

if not manifest_path.is_file() or manifest_path.is_symlink():
    fail("manifest.json is missing from the release directory")
if not sums_path.is_file() or sums_path.is_symlink():
    fail("SHA256SUMS is missing from the release directory")
if manifest_path.resolve().parent != root or sums_path.resolve().parent != root:
    fail("manifest.json and SHA256SUMS must be release-directory files")
try:
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
except (OSError, ValueError) as exc:
    fail("manifest.json is not valid UTF-8 JSON: " + str(exc))
if not isinstance(manifest, dict):
    fail("manifest.json must be a JSON object")
check_no_secret_keys(manifest, "manifest")
for required_key in (
    "schemaVersion", "releaseId", "task", "createdAt", "platform", "target",
    "source", "change", "compatibility", "images", "artifacts", "migrations",
    "previousRelease", "verification",
):
    if required_key not in manifest:
        fail("manifest.json is missing key: " + required_key)
verification = manifest.get("verification")
if not isinstance(verification, dict):
    fail("manifest.verification must be an object")
for verification_key in (
    "typecheck", "unitTests", "browserTests", "build", "dockerAvailable",
    "isolatedDeploy", "rollback",
):
    if verification.get(verification_key) is not True:
        fail("manifest.verification." + verification_key + " must be true before release")
if manifest.get("schemaVersion") != 1:
    fail("manifest.schemaVersion must be 1")
if manifest.get("releaseId") != release_id:
    fail("manifest.releaseId does not match RELEASE_ID")
if manifest.get("task") not in ("16A", "16B"):
    fail("manifest.task must be 16A or 16B")
if not isinstance(manifest.get("releaseId"), str) or not manifest["releaseId"].startswith(
    "v12-" + manifest["task"].lower() + "-frontend-"
):
    fail("manifest.releaseId does not match manifest.task")
if manifest.get("platform") != platform:
    fail("manifest.platform does not match FRONTEND_PLATFORM")
try:
    created = datetime.datetime.fromisoformat(str(manifest.get("createdAt")).replace("Z", "+00:00"))
    if created.tzinfo is None:
        raise ValueError("timezone required")
except ValueError:
    fail("manifest.createdAt must be a real ISO-8601 timestamp with timezone")
target = manifest.get("target")
if not isinstance(target, dict):
    fail("manifest.target must be an object")
if target.get("composeProject") != project:
    fail("manifest.target.composeProject does not match COMPOSE_PROJECT_NAME")
if target.get("frontendService") != "frontend":
    fail("manifest.target.frontendService must be frontend")
if target.get("frontendPort") != port:
    fail("manifest.target.frontendPort does not match FRONTEND_PORT")
if target.get("loopbackOnly") is not True:
    fail("manifest.target.loopbackOnly must be true")

change = manifest.get("change")
if not isinstance(change, dict):
    fail("manifest.change must be an object")
if change.get("affectedServices") != ["frontend"]:
    fail("manifest.change.affectedServices must be exactly ['frontend']")
if change.get("migrations") != [] or manifest.get("migrations") != []:
    fail("frontend-only release must not declare migrations")
if change.get("restartTradingCore") is not False:
    fail("manifest.change.restartTradingCore must be false")
if not isinstance(change.get("tradingImpact"), str) or not change["tradingImpact"].strip():
    fail("manifest.change.tradingImpact must explain the read-only trading impact boundary")
if not isinstance(change.get("rollbackStrategy"), str) or "income" not in change["rollbackStrategy"].lower():
    fail("manifest.change.rollbackStrategy must describe the old-image income-page rollback")

source = manifest.get("source")
if not isinstance(source, dict):
    fail("manifest.source must be an object")
if source.get("gitDirty") not in (True, False):
    fail("manifest.source.gitDirty must be boolean")
if source.get("gitHead") is not None and not isinstance(source.get("gitHead"), str):
    fail("manifest.source.gitHead must be a string or null")
if not valid_sha(source.get("buildInputDigest")):
    fail("manifest.source.buildInputDigest must be a real 64-hex SHA-256")
build_inputs = source.get("buildInputs")
if not isinstance(build_inputs, dict) or not build_inputs:
    fail("manifest.source.buildInputs must map real packaged build inputs to SHA-256")
build_paths = {}
for relative, expected in build_inputs.items():
    normalized, full = safe_package_path(relative, "source.buildInputs path")
    if normalized in build_paths:
        fail("duplicate source.buildInputs path: " + normalized)
    if not valid_sha(expected):
        fail("source.buildInputs has a missing or invalid SHA-256: " + normalized)
    if sha256_file(full) != expected:
        fail("source.buildInputs SHA-256 mismatch: " + normalized)
    build_paths[normalized] = full
canonical_inputs = "".join(
    item + "\t" + build_inputs[item] + "\n"
    for item in sorted(build_inputs, key=lambda value: safe_package_path(value, "source.buildInputs path")[0])
)
if sha256_bytes(canonical_inputs.encode("utf-8")) != source["buildInputDigest"]:
    fail("source.buildInputDigest does not match canonical sorted buildInputs")

artifacts = manifest.get("artifacts")
if not isinstance(artifacts, dict):
    fail("manifest.artifacts must be an object")
artifact_map = artifacts.get("files")
if not isinstance(artifact_map, dict) or not artifact_map:
    fail("manifest.artifacts.files must map real package artifacts to SHA-256")
artifact_paths = {}
for relative, expected in artifact_map.items():
    normalized, full = safe_package_path(relative, "artifacts.files path")
    if normalized in artifact_paths:
        fail("duplicate artifacts.files path: " + normalized)
    if not valid_sha(expected):
        fail("artifacts.files has a missing or invalid SHA-256: " + normalized)
    if sha256_file(full) != expected:
        fail("artifacts.files SHA-256 mismatch: " + normalized)
    artifact_paths[normalized] = full

build_context_value = artifacts.get("buildContext")
if not isinstance(build_context_value, str) or build_context_value == "":
    fail("manifest.artifacts.buildContext must name the packaged build context")
build_context_pure = PurePosixPath(build_context_value)
if build_context_pure.is_absolute() or any(part in ("", ".", "..") for part in build_context_pure.parts):
    fail("manifest.artifacts.buildContext must remain inside the release directory")
build_context_dir = root.joinpath(*build_context_pure.parts)
try:
    build_context_dir.resolve().relative_to(root)
except ValueError:
    fail("manifest.artifacts.buildContext resolves outside the release directory")
if build_context_dir.is_symlink() or not build_context_dir.is_dir():
    fail("manifest.artifacts.buildContext must be a packaged directory")
actual_build_inputs = {}
for context_path in build_context_dir.rglob("*"):
    if context_path.is_symlink():
        fail("build context must not contain symlinks: " + context_path.relative_to(root).as_posix())
    if context_path.is_file():
        normalized = context_path.relative_to(root).as_posix()
        actual_build_inputs[normalized] = context_path
for required_context_name in ("Dockerfile", "package-lock.json", "tsconfig.json"):
    if not (build_context_dir / required_context_name).is_file():
        fail("build context is missing required file: " + required_context_name)
missing_build_inputs = sorted(set(actual_build_inputs) - set(build_paths))
extra_build_inputs = sorted(set(build_paths) - set(actual_build_inputs))
if missing_build_inputs:
    fail("source.buildInputs omits packaged build-context files: " + ", ".join(missing_build_inputs))
if extra_build_inputs:
    fail("source.buildInputs lists files outside the packaged build context: " + ", ".join(extra_build_inputs))

images = manifest.get("images")
if not isinstance(images, dict) or set(images) != {"release", "rollback"}:
    fail("manifest.images must contain exactly release and rollback")

def validate_image_section(name, section, expected_ref, expected_id, expected_digest):
    if not isinstance(section, dict):
        fail("manifest.images." + name + " must be an object")
    if section.get("service") != "frontend":
        fail("manifest.images." + name + ".service must be frontend")
    if section.get("reference") != expected_ref:
        fail("manifest.images." + name + ".reference does not match config")
    if section.get("imageId") != expected_id or not valid_sha(section.get("imageId"), prefixed=True):
        fail("manifest.images." + name + ".imageId must match the real sha256 image ID")
    digest = section.get("digest")
    if digest is not None and not valid_sha(digest, prefixed=True):
        fail("manifest.images." + name + ".digest must be null or sha256:<64 hex>")
    normalized_expected_digest = expected_digest or None
    if digest != normalized_expected_digest:
        fail("manifest.images." + name + ".digest does not match config")
    if section.get("platform") != platform:
        fail("manifest.images." + name + ".platform does not match FRONTEND_PLATFORM")
    command = section.get("serverCommand")
    if command != ["node", "server.mjs"]:
        fail("manifest.images." + name + ".serverCommand must preserve ['node', 'server.mjs']")
    archive = section.get("archive")
    archive_sha = section.get("archiveSha256")
    archive_abs = ""
    if archive is not None:
        normalized, full = safe_package_path(archive, "manifest.images." + name + ".archive")
        if not valid_sha(archive_sha):
            fail("manifest.images." + name + ".archiveSha256 must be a real 64-hex SHA-256")
        if sha256_file(full) != archive_sha:
            fail("manifest.images." + name + ".archiveSha256 mismatch")
        if normalized not in artifact_paths:
            fail("manifest.images." + name + ".archive must also be listed in artifacts.files")
        archive_abs = str(full)
    elif archive_sha is not None:
        fail("manifest.images." + name + ".archiveSha256 must be null when archive is null")
    if digest is None and archive is None:
        fail("manifest.images." + name + " needs a registry digest or verified offline archive")
    return section, archive_abs

release_image, new_archive_abs = validate_image_section(
    "release", images.get("release"), image_ref, cfg("FRONTEND_IMAGE_ID"),
    cfg("FRONTEND_IMAGE_DIGEST", required=False),
)
rollback_image, old_archive_abs = validate_image_section(
    "rollback", images.get("rollback"), old_ref, cfg("FRONTEND_OLD_IMAGE_ID"),
    cfg("FRONTEND_OLD_IMAGE_DIGEST", required=False),
)
server_file_rel, server_file_full = safe_package_path(
    release_image.get("serverMjsFile"), "images.release.serverMjsFile"
)
if server_file_rel not in artifact_paths:
    fail("images.release.serverMjsFile must be listed in artifacts.files")
if not valid_sha(release_image.get("serverMjsSha256")) or sha256_file(server_file_full) != release_image["serverMjsSha256"]:
    fail("images.release.serverMjsSha256 does not match the packaged server.mjs")
rollback_server_sha = rollback_image.get("serverMjsSha256")
if rollback_server_sha is not None and not valid_sha(rollback_server_sha):
    fail("images.rollback.serverMjsSha256 must be null or a real 64-hex SHA-256")
entry = release_image.get("entrypoint")
if not isinstance(entry, dict):
    fail("images.release.entrypoint must be an object")
index_rel, index_full = safe_package_path(entry.get("indexFile"), "images.release.entrypoint.indexFile")
asset_rel, asset_full = safe_package_path(entry.get("assetFile"), "images.release.entrypoint.assetFile")
asset_url = entry.get("assetUrl")
if not isinstance(asset_url, str) or not re.fullmatch(r"/assets/[A-Za-z0-9._-]+\.js", asset_url):
    fail("images.release.entrypoint.assetUrl must be a built /assets/*.js URL")
for required_rel in (index_rel, asset_rel):
    if required_rel not in artifact_paths:
        fail("manifest entrypoint file must also appear in artifacts.files: " + required_rel)
if not valid_sha(entry.get("indexSha256")) or sha256_file(index_full) != entry["indexSha256"]:
    fail("images.release.entrypoint.indexSha256 does not match the packaged index.html")
if not valid_sha(entry.get("assetSha256")) or sha256_file(asset_full) != entry["assetSha256"]:
    fail("images.release.entrypoint.assetSha256 does not match the packaged entry asset")
index_text = index_full.read_text(encoding="utf-8", errors="strict")
if asset_url not in index_text:
    fail("packaged index.html does not reference images.release.entrypoint.assetUrl")
rollback_entry = rollback_image.get("entrypoint")
if rollback_entry is None:
    rollback_entry = {}
if not isinstance(rollback_entry, dict):
    fail("images.rollback.entrypoint must be an object or null")
old_entry_present = [rollback_entry.get(key) for key in ("assetFile", "assetUrl", "assetSha256")]
old_asset_file = ""
old_asset_url = ""
old_asset_sha = ""
if any(value is not None for value in old_entry_present):
    if not all(value is not None for value in old_entry_present):
        fail("images.rollback.entrypoint must set assetFile, assetUrl and assetSha256 together")
    old_rel, old_full = safe_package_path(rollback_entry.get("assetFile"), "images.rollback.entrypoint.assetFile")
    if old_rel not in artifact_paths:
        fail("rollback entrypoint assetFile must appear in artifacts.files: " + old_rel)
    if not valid_sha(rollback_entry.get("assetSha256")) or sha256_file(old_full) != rollback_entry["assetSha256"]:
        fail("images.rollback.entrypoint.assetSha256 mismatch")
    if not isinstance(rollback_entry.get("assetUrl"), str) or not re.fullmatch(r"/assets/[A-Za-z0-9._-]+\.js", rollback_entry["assetUrl"]):
        fail("images.rollback.entrypoint.assetUrl is invalid")
    old_asset_file = str(old_full)
    old_asset_url = rollback_entry["assetUrl"]
    old_asset_sha = rollback_entry["assetSha256"]

compat = manifest.get("compatibility")
if not isinstance(compat, dict):
    fail("manifest.compatibility must be an object")
if not isinstance(compat.get("targetBackendRelease"), str) or not compat["targetBackendRelease"].strip():
    fail("manifest.compatibility.targetBackendRelease must record the real target Java release")
if compat.get("javaEndpoints") != REQUIRED_ENDPOINTS:
    fail("manifest.compatibility.javaEndpoints must list the six live/real income and trade-costs GET endpoints")
require_field_set(compat.get("incomeFields"), REQUIRED_INCOME_FIELDS, "compatibility.incomeFields")
require_field_set(compat.get("strategyIncomeFields"), REQUIRED_STRATEGY_FIELDS, "compatibility.strategyIncomeFields")
require_field_set(compat.get("tradeCostFields"), REQUIRED_TRADE_COST_FIELDS, "compatibility.tradeCostFields")
evidence_rel, evidence_full = safe_package_path(compat.get("evidence"), "compatibility.evidence")
if evidence_rel not in artifact_paths:
    fail("compatibility.evidence must be listed in artifacts.files")
try:
    compatibility_evidence = json.loads(evidence_full.read_text(encoding="utf-8"))
except (OSError, ValueError) as exc:
    fail("compatibility evidence is not valid JSON: " + str(exc))
validate_contract_evidence(compatibility_evidence, manifest)

previous = manifest.get("previousRelease")
if not isinstance(previous, dict):
    fail("manifest.previousRelease must be an object")
if previous.get("manifestSha256") is not None and not valid_sha(previous.get("manifestSha256")):
    fail("manifest.previousRelease.manifestSha256 must be null or a real 64-hex SHA-256")

sums = sums_path.read_text(encoding="utf-8").splitlines()
listed = {}
for number, raw_line in enumerate(sums, 1):
    line = raw_line.rstrip("\r")
    if not line:
        continue
    match = re.fullmatch(r"([0-9a-f]{64}) [ *](.+)", line)
    if not match:
        fail("SHA256SUMS line " + str(number) + " has invalid syntax")
    expected, relative = match.groups()
    if relative.startswith("./"):
        relative = relative[2:]
    normalized, full = safe_package_path(relative, "SHA256SUMS path")
    if normalized in listed:
        fail("SHA256SUMS contains duplicate path: " + normalized)
    if normalized == "SHA256SUMS":
        fail("SHA256SUMS must not list itself")
    if sha256_file(full) != expected:
        fail("SHA256SUMS digest mismatch: " + normalized)
    listed[normalized] = full
for required_name in ("manifest.json", "release.sh", "compose.release.yaml", "config.example.env", "RUNBOOK.md"):
    if required_name not in listed:
        fail("SHA256SUMS must cover required file: " + required_name)
actual_files = set()
for path in root.rglob("*"):
    if path.is_symlink():
        fail("release directory must not contain symlinks: " + path.relative_to(root).as_posix())
    if path.is_file():
        relative = path.relative_to(root).as_posix()
        if relative != "SHA256SUMS":
            actual_files.add(relative)
missing_from_sums = sorted(actual_files - set(listed))
if missing_from_sums:
    fail("SHA256SUMS does not cover every package file: " + ", ".join(missing_from_sums))
extra_in_sums = sorted(set(listed) - actual_files)
if extra_in_sums:
    fail("SHA256SUMS lists files not present in the package: " + ", ".join(extra_in_sums))
for category, mapping in (("artifacts.files", artifact_paths), ("source.buildInputs", build_paths)):
    missing = sorted(set(mapping) - set(listed))
    if missing:
        fail(category + " paths must also appear in SHA256SUMS: " + ", ".join(missing))

compose_lines = compose_path.read_text(encoding="utf-8").splitlines()
in_services = False
service_names = []
frontend_keys = set()
current_service = None
raw_compose = "\n".join(line.rstrip("\r") for line in compose_lines)
for number, line in enumerate(compose_lines, 1):
    line = line.rstrip("\r")
    stripped = line.strip()
    if not stripped or stripped.startswith("#"):
        continue
    if "\t" in line:
        fail("compose.release.yaml must not contain tabs")
    indent = len(line) - len(line.lstrip(" "))
    if indent == 0:
        if stripped != "services:" or in_services:
            fail("compose.release.yaml may declare only the services top-level key")
        in_services = True
        continue
    if not in_services:
        fail("compose.release.yaml content appears outside services")
    if indent == 2 and stripped.endswith(":"):
        current_service = stripped[:-1].strip()
        service_names.append(current_service)
        continue
    if current_service == "frontend" and indent == 4:
        match = re.match(r"^([A-Za-z_][A-Za-z0-9_-]*):", stripped)
        if not match:
            fail("compose.release.yaml has an invalid frontend key on line " + str(number))
        frontend_keys.add(match.group(1))
if service_names != ["frontend"]:
    fail("compose.release.yaml must declare exactly the frontend service")
allowed_frontend_keys = {"image", "pull_policy", "restart", "environment", "ports", "healthcheck"}
unexpected = sorted(frontend_keys - allowed_frontend_keys)
if unexpected:
    fail("compose.release.yaml has disallowed frontend keys: " + ", ".join(unexpected))
if not {"image", "pull_policy", "restart", "environment", "ports"}.issubset(frontend_keys):
    fail("compose.release.yaml is missing required frontend overrides")
if not re.search(r'^\s{4}image:\s+["\']?\$\{FRONTEND_IMAGE:\?[^}]+\}["\']?\s*$', raw_compose, re.MULTILINE):
    fail("compose.release.yaml must require FRONTEND_IMAGE with :?")
if not re.search(r"^\s{4}pull_policy:\s+never\s*$", raw_compose, re.MULTILINE):
    fail("compose.release.yaml must set pull_policy: never")
if not re.search(r"^\s{4}ports:\s*!override\s*$", raw_compose, re.MULTILINE):
    fail("compose.release.yaml must use ports: !override so the base frontend 5173 binding cannot remain")
for variable in (
    "FRONTEND_API_TARGET", "FRONTEND_RESEARCH_API_TARGET", "FRONTEND_WS_URL",
    "FRONTEND_WS_TARGET", "FRONTEND_PORT",
):
    if "${" + variable + ":?" not in raw_compose:
        fail("compose.release.yaml must require " + variable)
if "${FRONTEND_OKX_WS_HTTP_PROXY:-}" not in raw_compose:
    fail("compose.release.yaml must preserve optional FRONTEND_OKX_WS_HTTP_PROXY")
if "127.0.0.1:${FRONTEND_PORT" not in raw_compose or ":5173" not in raw_compose:
    fail("compose.release.yaml must bind the explicit frontend port to loopback target 5173")
if "server.mjs" in raw_compose or re.search(r"^\s{4}(command|entrypoint):", raw_compose, re.MULTILINE):
    fail("compose.release.yaml must preserve the image's server.mjs command without overriding it")

def quote(value):
    return shlex.quote("" if value is None else str(value))

facts = {
    "MANIFEST_SHA256": sha256_file(manifest_path),
    "NEW_ARCHIVE_ABS": new_archive_abs,
    "OLD_ARCHIVE_ABS": old_archive_abs,
    "NEW_SERVER_SHA": release_image["serverMjsSha256"],
    "OLD_SERVER_SHA": rollback_server_sha or "",
    "NEW_INDEX_ABS": str(index_full),
    "NEW_INDEX_SHA": entry["indexSha256"],
    "NEW_ASSET_ABS": str(asset_full),
    "NEW_ASSET_URL": asset_url,
    "NEW_ASSET_SHA": entry["assetSha256"],
    "OLD_ASSET_ABS": old_asset_file,
    "OLD_ASSET_URL": old_asset_url,
    "OLD_ASSET_SHA": old_asset_sha,
    "COMPAT_EVIDENCE_ABS": str(evidence_full),
}
with facts_path.open("w", encoding="utf-8") as stream:
    for key in sorted(facts):
        stream.write(key + "=" + quote(facts[key]) + "\n")

print("OK static package, manifest, SHA256SUMS, config and compose override checks passed")
PY
    [ -f "$WORK_DIR/release-facts.env" ] || block "static validation did not produce release facts"
    # This file is generated only by the validator above from validated package values.
    . "$WORK_DIR/release-facts.env"
    COMPOSE_FILE=$(cat "$WORK_DIR/compose_file_value")
    export COMPOSE_FILE
}

load_release_facts() {
    if [ -f "$WORK_DIR/release-facts.env" ]; then
        . "$WORK_DIR/release-facts.env"
        COMPOSE_FILE=$(cat "$WORK_DIR/compose_file_value")
        export COMPOSE_FILE
    fi
}

validate_static_package
load_release_facts

validate_preflight_evidence() {
    [ -n "$RELEASE_PREFLIGHT_EVIDENCE_FILE" ] || block "RELEASE_PREFLIGHT_EVIDENCE_FILE must be set"
    [ -f "$RELEASE_PREFLIGHT_EVIDENCE_FILE" ] || block "preflight evidence file does not exist: $RELEASE_PREFLIGHT_EVIDENCE_FILE"
    python3 - "$MANIFEST_FILE" "$RELEASE_PREFLIGHT_EVIDENCE_FILE" <<'PY'
import datetime
import json
import os
import sys
from pathlib import Path

manifest = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
evidence_path = Path(sys.argv[2])
try:
    evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
except (OSError, ValueError) as exc:
    print("BLOCKER: preflight evidence is not valid JSON: " + str(exc), file=sys.stderr)
    sys.exit(1)

def fail(message):
    print("BLOCKER: " + message, file=sys.stderr)
    sys.exit(1)

if not isinstance(evidence, dict):
    fail("preflight evidence must be a JSON object")
if evidence.get("schemaVersion") != 1:
    fail("preflight evidence schemaVersion must be 1")
if evidence.get("method") != "READ_ONLY":
    fail("preflight evidence method must be READ_ONLY")
if evidence.get("composeProject") != os.environ.get("COMPOSE_PROJECT_NAME"):
    fail("preflight evidence composeProject does not match COMPOSE_PROJECT_NAME")
if evidence.get("readOnlySql") is not True:
    fail("preflight evidence must declare readOnlySql=true")
checked = evidence.get("checkedAt")
if not isinstance(checked, str):
    fail("preflight evidence checkedAt is required")
try:
    stamp = datetime.datetime.fromisoformat(checked.replace("Z", "+00:00"))
except ValueError:
    fail("preflight evidence checkedAt must be ISO-8601")
if stamp.tzinfo is None:
    fail("preflight evidence checkedAt must include UTC offset or Z")
age = (datetime.datetime.now(datetime.timezone.utc) - stamp.astimezone(datetime.timezone.utc)).total_seconds()
if age < -60:
    fail("preflight evidence checkedAt is in the future")
if age > int(os.environ["RELEASE_MAX_EVIDENCE_AGE_SECONDS"]):
    fail("preflight evidence is stale; refresh the read-only preflight")
impact = evidence.get("tradingImpact")
if not isinstance(impact, dict):
    fail("preflight evidence tradingImpact is required")
for key in (
    "activeDemoSessions", "activeRealSessions", "pendingDemoOrders",
    "pendingRealOrders", "openDemoPositions", "openRealPositions", "inFlightTasks",
):
    if type(impact.get(key)) is not int or impact.get(key) != 0:
        fail("preflight evidence tradingImpact." + key + " must be integer 0")
if impact.get("restartTradingCore") is not False:
    fail("preflight evidence tradingImpact.restartTradingCore must be false")
if impact.get("affectedServices") != ["frontend"]:
    fail("preflight evidence tradingImpact.affectedServices must be exactly ['frontend']")
if impact.get("conclusion") != "FRONTEND_ONLY_NO_ACTIVE_TRADING_IMPACT":
    fail("preflight evidence tradingImpact.conclusion must be FRONTEND_ONLY_NO_ACTIVE_TRADING_IMPACT")

def scan(value, location):
    forbidden = ("password", "passphrase", "secret", "authorization", "cookie", "api_key", "apikey", "access_token", "refresh_token")
    if isinstance(value, dict):
        for key, child in value.items():
            if any(part in str(key).lower() for part in forbidden):
                fail("preflight evidence contains credential-like key: " + location + "." + str(key))
            scan(child, location + "." + str(key))
    elif isinstance(value, list):
        for index, child in enumerate(value):
            scan(child, location + "[" + str(index) + "]")
scan(evidence, "evidence")

contract = evidence.get("javaContract")
if not isinstance(contract, dict):
    fail("preflight evidence javaContract is required")
if contract.get("readOnlyRequests") is not True:
    fail("preflight evidence javaContract.readOnlyRequests must be true")
if contract.get("targetUrl") != os.environ["FRONTEND_API_TARGET"]:
    fail("preflight evidence javaContract.targetUrl must equal FRONTEND_API_TARGET")
expected = manifest["compatibility"]["javaEndpoints"]
endpoints = contract.get("endpoints")
if not isinstance(endpoints, dict) or set(endpoints) != set(expected):
    fail("preflight evidence must cover exactly the six required Java endpoints")
compat = manifest["compatibility"]
for endpoint in expected:
    item = endpoints[endpoint]
    if not isinstance(item, dict) or item.get("method") != "GET":
        fail("preflight endpoint must be GET: " + endpoint)
    if item.get("httpStatus") != 200:
        fail("preflight endpoint must have observed HTTP 200: " + endpoint)
    observed = item.get("observedFields")
    if not isinstance(observed, list) or not all(isinstance(field, str) for field in observed):
        fail("preflight endpoint observedFields must be a list: " + endpoint)
    if endpoint.endswith("/income"):
        required = set(compat["incomeFields"])
    elif endpoint.endswith("/strategy-income"):
        required = set(compat["strategyIncomeFields"])
    else:
        required = set(compat["tradeCostFields"])
    missing = sorted(required - set(observed))
    if missing:
        fail("preflight endpoint " + endpoint + " lacks observed fields: " + ", ".join(missing))

print(
    "OK preflight evidence: READ_ONLY SQL/HTTP, zero active demo/real sessions, "
    "positions, pending orders and in-flight tasks; six Java contracts observed"
)
PY
}

resolve_runtime() {
    [ "$DRY_RUN" = 0 ] || return 0
    if [ -n "$RELEASE_RUNTIME_BIN" ]; then
        RUNTIME_CMD=$RELEASE_RUNTIME_BIN
    else
        RUNTIME_CMD=$(command -v "$RELEASE_RUNTIME" 2>/dev/null || true)
    fi
    [ -n "$RUNTIME_CMD" ] || block "container runtime '$RELEASE_RUNTIME' was not found in PATH"
    [ -x "$RUNTIME_CMD" ] || block "container runtime is not executable: $RUNTIME_CMD"
    if ! "$RUNTIME_CMD" info >"$WORK_DIR/runtime-info.out" 2>"$WORK_DIR/runtime-info.err"; then
        reason=$(sed -n '1p' "$WORK_DIR/runtime-info.err" 2>/dev/null || true)
        block "container runtime daemon is unavailable (${RELEASE_RUNTIME}): ${reason:-connect/daemon failure}"
    fi
    if ! "$RUNTIME_CMD" compose version >"$WORK_DIR/compose-version.out" 2>"$WORK_DIR/compose-version.err"; then
        reason=$(sed -n '1p' "$WORK_DIR/compose-version.err" 2>/dev/null || true)
        block "container Compose is unavailable: ${reason:-'compose version' failed}"
    fi
}

compose_exec() {
    if [ -n "${COMPOSE_IMAGE_OVERRIDE:-}" ]; then
        FRONTEND_IMAGE="$COMPOSE_IMAGE_OVERRIDE" "$RUNTIME_CMD" compose \
            --project-name "$COMPOSE_PROJECT_NAME" \
            --env-file "$RELEASE_ENV_FILE" "$@"
    else
        "$RUNTIME_CMD" compose \
            --project-name "$COMPOSE_PROJECT_NAME" \
            --env-file "$RELEASE_ENV_FILE" "$@"
    fi
}

validate_effective_compose() {
    expected_image=$1
    label=$2
    json_file="$WORK_DIR/compose-$label.json"
    err_file="$WORK_DIR/compose-$label.err"
    COMPOSE_IMAGE_OVERRIDE=$expected_image
    config_status=0
    compose_exec config --format json frontend >"$json_file" 2>"$err_file" || config_status=$?
    unset COMPOSE_IMAGE_OVERRIDE
    if [ "$config_status" -ne 0 ]; then
        reason=$(sed -n '1p' "$err_file" 2>/dev/null || true)
        block "effective Compose configuration failed for $label: ${reason:-compose config failed}"
    fi
    python3 - "$json_file" "$expected_image" <<'PY'
import json
import os
import sys
from pathlib import Path

data = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
expected_image = sys.argv[2]

def fail(message):
    print("BLOCKER: " + message, file=sys.stderr)
    sys.exit(1)

services = data.get("services") if isinstance(data, dict) else None
if not isinstance(services, dict) or "frontend" not in services:
    fail("effective Compose configuration has no frontend service")
service = services["frontend"]
if not isinstance(service, dict):
    fail("effective frontend service is not an object")
if service.get("image") != expected_image:
    fail("effective frontend image does not equal the requested image: " + expected_image)
if service.get("pull_policy") != "never":
    fail("effective frontend pull_policy must be never")
if service.get("restart") != "unless-stopped":
    fail("effective frontend restart policy must be unless-stopped")

ports = service.get("ports") or []
if not isinstance(ports, list) or len(ports) != 1:
    fail("effective frontend must expose exactly one explicit loopback port")
port = ports[0]
if not isinstance(port, dict):
    fail("effective frontend port definition is invalid")
published = port.get("published")
if str(published) != os.environ["FRONTEND_PORT"]:
    fail("effective frontend published port does not match FRONTEND_PORT")
if port.get("target") != 5173:
    fail("effective frontend container port must be 5173")
if port.get("host_ip") not in ("127.0.0.1", "::1"):
    fail("effective frontend port must bind only to loopback")
if port.get("protocol", "tcp") != "tcp":
    fail("effective frontend port must use TCP")

environment = service.get("environment") or {}
if isinstance(environment, list):
    converted = {}
    for entry in environment:
        if not isinstance(entry, str) or "=" not in entry:
            fail("effective frontend environment entry is invalid")
        key, value = entry.split("=", 1)
        converted[key] = value
    environment = converted
if not isinstance(environment, dict):
    fail("effective frontend environment is invalid")
expected_env = {
    "PORT": "5173",
    "NODE_ENV": "production",
    "VITE_API_PROXY_TARGET": os.environ["FRONTEND_API_TARGET"],
    "VITE_RESEARCH_API_PROXY_TARGET": os.environ["FRONTEND_RESEARCH_API_TARGET"],
    "VITE_DOCKER_WATCH_POLLING": "true",
    "VITE_OKX_WS_URL": os.environ["FRONTEND_WS_URL"],
    "VITE_OKX_WS_PROXY_TARGET": os.environ["FRONTEND_WS_TARGET"],
    "OKX_WS_HTTP_PROXY": os.environ.get("FRONTEND_OKX_WS_HTTP_PROXY", ""),
}
for key, expected in expected_env.items():
    actual = environment.get(key)
    if actual is None:
        actual = ""
    if str(actual) != expected:
        fail("effective frontend environment mismatch for " + key)
command = service.get("command")
if command not in (None, "", []):
    flattened = command if isinstance(command, list) else str(command).split()
    if not any(str(part).endswith("server.mjs") for part in flattened):
        fail("effective frontend command does not preserve server.mjs")
entrypoint = service.get("entrypoint")
if entrypoint not in (None, "", []):
    fail("effective frontend must not override the image entrypoint")
print("OK effective Compose: frontend only target, loopback port " + os.environ["FRONTEND_PORT"] + "->5173, image/env preserved")
PY
}

verify_archive_metadata() {
    archive=$1
    reference=$2
    expected_id=$3
    expected_platform=$4
    python3 - "$archive" "$reference" "$expected_id" "$expected_platform" <<'PY'
import hashlib
import json
import sys
import tarfile
from pathlib import Path, PurePosixPath

archive = Path(sys.argv[1])
reference = sys.argv[2]
expected_id = sys.argv[3]
expected_platform = sys.argv[4]

def fail(message):
    print("BLOCKER: " + message, file=sys.stderr)
    sys.exit(1)

def read_member(handle, name):
    pure = PurePosixPath(name)
    if pure.is_absolute() or any(part in ("", ".", "..") for part in pure.parts):
        fail("offline archive contains unsafe member path: " + name)
    try:
        member = handle.getmember(pure.as_posix())
    except KeyError:
        fail("offline archive is missing member: " + name)
    if not member.isfile() or member.size > 16 * 1024 * 1024:
        fail("offline archive member is invalid or too large: " + name)
    source = handle.extractfile(member)
    if source is None:
        fail("offline archive member cannot be read: " + name)
    return source.read()

def normalise_ref(value):
    if value.startswith("docker.io/library/"):
        return value[len("docker.io/library/"):]
    if value.startswith("docker.io/"):
        return value[len("docker.io/"):]
    if value.startswith("localhost/"):
        return value[len("localhost/"):]
    return value

def platform_matches(config):
    os_name = config.get("os") or config.get("Os")
    arch = config.get("architecture") or config.get("Architecture")
    variant = config.get("variant") or config.get("Variant") or ""
    actual = str(os_name) + "/" + str(arch) + (("/" + str(variant)) if variant else "")
    if actual == expected_platform:
        return True
    return expected_platform.count("/") == 1 and actual.startswith(expected_platform + "/")

try:
    with tarfile.open(archive, "r:*") as handle:
        manifest = json.loads(read_member(handle, "manifest.json").decode("utf-8"))
        if not isinstance(manifest, list) or not manifest:
            fail("offline archive manifest.json is empty or invalid")
        selected = None
        for entry in manifest:
            tags = entry.get("RepoTags") or []
            if reference in tags or normalise_ref(reference) in [normalise_ref(tag) for tag in tags if isinstance(tag, str)]:
                selected = entry
                break
        if selected is None and ("@" in reference) and len(manifest) == 1:
            selected = manifest[0]
        if selected is None:
            fail("offline archive does not contain the declared image reference: " + reference)
        config_name = selected.get("Config")
        if not isinstance(config_name, str):
            fail("offline archive manifest entry has no Config member")
        config_bytes = read_member(handle, config_name)
        actual_id = "sha256:" + hashlib.sha256(config_bytes).hexdigest()
        if actual_id != expected_id:
            fail("offline archive image ID mismatch: expected " + expected_id + ", got " + actual_id)
        config = json.loads(config_bytes.decode("utf-8"))
        if not isinstance(config, dict) or not platform_matches(config):
            fail("offline archive image platform does not match " + expected_platform)
except (OSError, tarfile.TarError, ValueError, UnicodeError) as exc:
    fail("offline archive is not a readable Docker-format tar archive: " + str(exc))
print("OK offline archive metadata: " + reference + " " + expected_id + " " + expected_platform)
PY
}

verify_runtime_image_json() {
    json_file=$1
    reference=$2
    expected_id=$3
    expected_digest=$4
    expected_platform=$5
    archive_proven=$6
    python3 - "$json_file" "$reference" "$expected_id" "$expected_digest" "$expected_platform" "$archive_proven" <<'PY'
import json
import sys
from pathlib import Path

data = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
reference = sys.argv[2]
expected_id = sys.argv[3]
expected_digest = sys.argv[4]
expected_platform = sys.argv[5]
archive_proven = sys.argv[6] == "1"

def fail(message):
    print("BLOCKER: " + message, file=sys.stderr)
    sys.exit(1)

if not isinstance(data, list) or len(data) != 1 or not isinstance(data[0], dict):
    fail("container runtime returned an invalid image inspect result for " + reference)
image = data[0]
if image.get("Id") != expected_id:
    fail("runtime image ID mismatch for " + reference + ": expected " + expected_id + ", got " + str(image.get("Id")))

def normalise_ref(value):
    if value.startswith("docker.io/library/"):
        return value[len("docker.io/library/"):]
    if value.startswith("docker.io/"):
        return value[len("docker.io/"):]
    if value.startswith("localhost/"):
        return value[len("localhost/"):]
    return value

if "@" not in reference:
    tags = image.get("RepoTags") or []
    if not any(isinstance(tag, str) and normalise_ref(tag) == normalise_ref(reference) for tag in tags):
        fail("runtime image is not tagged as the declared reference: " + reference)
os_name = image.get("Os")
arch = image.get("Architecture")
variant = image.get("Variant") or ""
actual_platform = str(os_name) + "/" + str(arch) + (("/" + str(variant)) if variant else "")
platform_ok = actual_platform == expected_platform or (
    expected_platform.count("/") == 1 and actual_platform.startswith(expected_platform + "/")
)
if not platform_ok:
    fail("runtime image platform mismatch: expected " + expected_platform + ", got " + actual_platform)
if expected_digest:
    digests = image.get("RepoDigests") or []
    matching = [
        value for value in digests
        if isinstance(value, str) and value.rsplit("@", 1)[-1] == expected_digest
    ]
    if not matching:
        if not digests and archive_proven:
            print("OK runtime image digest absent but verified offline archive proves identity")
        else:
            fail("runtime image RepoDigests does not contain declared digest " + expected_digest)
print("OK runtime image: " + reference + " " + expected_id + " " + expected_platform)
PY
}

ensure_image_ready() {
    reference=$1
    expected_id=$2
    expected_digest=$3
    expected_platform=$4
    archive=$5
    label=$6
    mode=$7
    inspect_json="$WORK_DIR/image-$label.json"
    archive_proven=0
    if "$RUNTIME_CMD" image inspect "$reference" >"$inspect_json" 2>"$WORK_DIR/image-$label.err"; then
        if [ -n "$archive" ]; then
            verify_archive_metadata "$archive" "$reference" "$expected_id" "$expected_platform"
            archive_proven=1
        fi
        verify_runtime_image_json "$inspect_json" "$reference" "$expected_id" "$expected_digest" "$expected_platform" "$archive_proven"
        return 0
    fi
    [ -n "$archive" ] || block "frontend image is not loaded and no verified offline archive is declared: $reference"
    verify_archive_metadata "$archive" "$reference" "$expected_id" "$expected_platform"
    archive_proven=1
    if [ "$mode" = no-load ]; then
        info "OK image absent locally; verified offline archive can be loaded by apply: $reference"
        return 0
    fi
    if ! "$RUNTIME_CMD" load -i "$archive" >"$WORK_DIR/image-$label-load.out" 2>"$WORK_DIR/image-$label-load.err"; then
        reason=$(sed -n '1p' "$WORK_DIR/image-$label-load.err" 2>/dev/null || true)
        block "failed to load verified offline image archive for $reference: ${reason:-load failed}"
    fi
    if ! "$RUNTIME_CMD" image inspect "$reference" >"$inspect_json" 2>"$WORK_DIR/image-$label.err"; then
        block "offline archive loaded, but image reference is still absent: $reference"
    fi
    verify_runtime_image_json "$inspect_json" "$reference" "$expected_id" "$expected_digest" "$expected_platform" "$archive_proven"
    info "Loaded verified offline archive for $label: $reference"
}

read_frontend_container() {
    ids_file="$WORK_DIR/frontend.ids"
    if ! compose_exec ps -q frontend >"$ids_file" 2>"$WORK_DIR/frontend.ids.err"; then
        reason=$(sed -n '1p' "$WORK_DIR/frontend.ids.err" 2>/dev/null || true)
        block "cannot list the frontend container for project $COMPOSE_PROJECT_NAME: ${reason:-compose ps failed}"
    fi
    count=$(awk 'NF { count++ } END { print count + 0 }' "$ids_file")
    if [ "$count" -gt 1 ]; then
        block "project $COMPOSE_PROJECT_NAME has more than one frontend container; refusing ambiguous state"
    fi
    if [ "$count" -eq 0 ]; then
        CURRENT_FRONTEND_ID=
    else
        CURRENT_FRONTEND_ID=$(awk 'NF { print; exit }' "$ids_file")
    fi
}

verify_container_json() {
    json_file=$1
    expected_ref=$2
    expected_id=$3
    require_healthy=$4
    python3 - "$json_file" "$expected_ref" "$expected_id" "$COMPOSE_PROJECT_NAME" "$require_healthy" <<'PY'
import json
import sys
from pathlib import Path

data = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
expected_ref = sys.argv[2]
expected_id = sys.argv[3]
project = sys.argv[4]
require_healthy = sys.argv[5] == "1"

def fail(message):
    print("BLOCKER: " + message, file=sys.stderr)
    sys.exit(1)

if not isinstance(data, list) or len(data) != 1 or not isinstance(data[0], dict):
    fail("container runtime returned an invalid container inspect result")
container = data[0]
if container.get("Image") != expected_id:
    fail("running frontend image ID differs from the expected image: " + expected_id)
def normalise_ref(value):
    if value.startswith("docker.io/library/"):
        return value[len("docker.io/library/"):]
    if value.startswith("docker.io/"):
        return value[len("docker.io/"):]
    if value.startswith("localhost/"):
        return value[len("localhost/"):]
    return value
config = container.get("Config") or {}
if normalise_ref(str(config.get("Image", ""))) != normalise_ref(expected_ref):
    fail("running frontend image reference differs from " + expected_ref)
labels = config.get("Labels") or {}
actual_project = labels.get("com.docker.compose.project") or labels.get("io.podman.compose.project")
actual_service = labels.get("com.docker.compose.service") or labels.get("io.podman.compose.service")
if actual_project != project or actual_service != "frontend":
    fail("container does not belong to explicit project frontend service")
state = container.get("State") or {}
if state.get("Running") is not True or state.get("Status") != "running":
    fail("frontend container is not running")
health = state.get("Health")
if require_healthy and isinstance(health, dict) and health.get("Status") != "healthy":
    fail("frontend healthcheck is not healthy: " + str(health.get("Status")))
command = config.get("Cmd")
entrypoint = config.get("Entrypoint")
parts = []
for value in (entrypoint, command):
    if isinstance(value, list):
        parts.extend(str(part) for part in value)
    elif isinstance(value, str) and value:
        parts.extend(value.split())
if not any(part.endswith("server.mjs") for part in parts):
    fail("frontend command does not preserve server.mjs")
print("OK frontend container: running, server.mjs command, project/service labels verified")
PY
}

container_identity_matches() {
    json_file=$1
    expected_ref=$2
    expected_id=$3
    python3 - "$json_file" "$expected_ref" "$expected_id" "$COMPOSE_PROJECT_NAME" <<'PY'
import json
import sys
from pathlib import Path

data = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
expected_ref = sys.argv[2]
expected_id = sys.argv[3]
project = sys.argv[4]
if not isinstance(data, list) or len(data) != 1 or not isinstance(data[0], dict):
    raise SystemExit(1)
container = data[0]
config = container.get("Config") or {}
labels = config.get("Labels") or {}
actual_project = labels.get("com.docker.compose.project") or labels.get("io.podman.compose.project")
actual_service = labels.get("com.docker.compose.service") or labels.get("io.podman.compose.service")
if actual_project != project or actual_service != "frontend":
    raise SystemExit(1)
if container.get("Image") != expected_id:
    raise SystemExit(1)

def normalise_ref(value):
    if value.startswith("docker.io/library/"):
        return value[len("docker.io/library/"):]
    if value.startswith("docker.io/"):
        return value[len("docker.io/"):]
    if value.startswith("localhost/"):
        return value[len("localhost/"):]
    return value

if normalise_ref(str(config.get("Image", ""))) != normalise_ref(expected_ref):
    raise SystemExit(1)
PY
}

inspect_and_verify_container() {
    container_id=$1
    expected_ref=$2
    expected_id=$3
    require_healthy=$4
    inspect_json="$WORK_DIR/container.json"
    if ! "$RUNTIME_CMD" inspect "$container_id" >"$inspect_json" 2>"$WORK_DIR/container.err"; then
        reason=$(sed -n '1p' "$WORK_DIR/container.err" 2>/dev/null || true)
        block "cannot inspect frontend container $container_id: ${reason:-inspect failed}"
    fi
    verify_container_json "$inspect_json" "$expected_ref" "$expected_id" "$require_healthy"
}

snapshot_non_frontend() {
    output=$1
    ids_file="$WORK_DIR/snapshot-$2.ids"
    if ! compose_exec ps -a -q >"$ids_file" 2>"$WORK_DIR/snapshot-$2.err"; then
        reason=$(sed -n '1p' "$WORK_DIR/snapshot-$2.err" 2>/dev/null || true)
        block "cannot snapshot project containers: ${reason:-compose ps failed}"
    fi
    : > "$output"
    while IFS= read -r container_id; do
        [ -n "$container_id" ] || continue
        one_json="$WORK_DIR/snapshot-$2.json"
        if ! "$RUNTIME_CMD" inspect "$container_id" >"$one_json" 2>"$WORK_DIR/snapshot-$2-inspect.err"; then
            block "container changed or disappeared while taking isolation snapshot: $container_id"
        fi
        python3 - "$one_json" "$COMPOSE_PROJECT_NAME" >>"$output" <<'PY'
import json
import sys
from pathlib import Path

data = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
expected_project = sys.argv[2]
if not isinstance(data, list) or len(data) != 1 or not isinstance(data[0], dict):
    print("BLOCKER: invalid container inspect during isolation snapshot", file=sys.stderr)
    sys.exit(1)
container = data[0]
labels = (container.get("Config") or {}).get("Labels") or {}
project = labels.get("com.docker.compose.project") or labels.get("io.podman.compose.project")
service = labels.get("com.docker.compose.service") or labels.get("io.podman.compose.service")
if project != expected_project or not service:
    print("BLOCKER: snapshot container lacks the explicit project/service labels", file=sys.stderr)
    sys.exit(1)
if service == "frontend":
    raise SystemExit(0)
state = container.get("State") or {}
values = [
    service,
    str(container.get("Id", "")),
    str(container.get("Image", "")),
    str((container.get("Config") or {}).get("Image", "")),
    str(state.get("StartedAt", "")),
    str(container.get("RestartCount", state.get("RestartCount", ""))),
]
print("\t".join(values))
PY
    done < "$ids_file"
    sort "$output" -o "$output"
}

assert_snapshot_unchanged() {
    before=$1
    after=$2
    if ! cmp -s "$before" "$after"; then
        info "Before:"
        cat "$before" >&2 || true
        info "After:"
        cat "$after" >&2 || true
        block "an unrelated project container changed during frontend operation; stop and investigate"
    fi
}

http_get() {
    url=$1
    output=$2
    cookie=${3:-}
    if [ -n "$cookie" ]; then
        if code=$(curl --noproxy '*' --proto '=http' --connect-timeout 3 \
            --max-time "$RELEASE_HTTP_TIMEOUT_SECONDS" --silent --show-error \
            --max-redirs 0 -b "$cookie" -o "$output" -w '%{http_code}' "$url"); then
            HTTP_STATUS=$code
            return 0
        fi
        HTTP_STATUS=${code:-000}
        return 1
    fi
    if code=$(curl --noproxy '*' --proto '=http' --connect-timeout 3 \
        --max-time "$RELEASE_HTTP_TIMEOUT_SECONDS" --silent --show-error \
        --max-redirs 0 -o "$output" -w '%{http_code}' "$url"); then
        HTTP_STATUS=$code
        return 0
    fi
    HTTP_STATUS=${code:-000}
    return 1
}

http_get_200() {
    url=$1
    output=$2
    label=$3
    if ! http_get "$url" "$output"; then
        block "$label request failed for $url (HTTP $HTTP_STATUS)"
    fi
    [ "$HTTP_STATUS" = 200 ] || block "$label returned HTTP $HTTP_STATUS instead of 200: $url"
}

wait_frontend_ready() {
    expected_ref=$1
    expected_id=$2
    ready_path=$3
    attempt=1
    max_attempts=$FRONTEND_READY_ATTEMPTS
    while [ "$attempt" -le "$max_attempts" ]; do
        probe_ok=0
        if compose_exec ps -q frontend >"$WORK_DIR/wait.ids" 2>/dev/null; then
            wait_count=$(awk 'NF { count++ } END { print count + 0 }' "$WORK_DIR/wait.ids")
            if [ "$wait_count" -eq 1 ]; then
                wait_id=$(awk 'NF { print; exit }' "$WORK_DIR/wait.ids")
                if "$RUNTIME_CMD" inspect "$wait_id" >"$WORK_DIR/wait.json" 2>/dev/null; then
                    if verify_container_json "$WORK_DIR/wait.json" "$expected_ref" "$expected_id" 1 >/dev/null 2>&1; then
                        if http_get "http://127.0.0.1:$FRONTEND_PORT$ready_path" "$WORK_DIR/wait.body" && [ "$HTTP_STATUS" = 200 ]; then
                            probe_ok=1
                        fi
                    fi
                fi
            fi
        fi
        [ "$probe_ok" = 1 ] && return 0
        if [ "$attempt" -lt "$max_attempts" ]; then
            sleep "$FRONTEND_READY_DELAY_SECONDS"
        fi
        attempt=$((attempt + 1))
    done
    block "frontend did not become healthy on loopback port $FRONTEND_PORT after $max_attempts attempts"
}

verify_new_asset_in_html() {
    html_file=$1
    python3 - "$html_file" "X$NEW_ASSET_URL" <<'PY'
import sys
from pathlib import Path
html = Path(sys.argv[1]).read_text(encoding="utf-8")
expected = sys.argv[2][1:]
if expected not in html:
    print("BLOCKER: served index.html does not reference expected entry asset " + expected, file=sys.stderr)
    sys.exit(1)
PY
}

file_sha256() {
    python3 - "$1" <<'PY'
import hashlib
import sys
from pathlib import Path
digest = hashlib.sha256()
with Path(sys.argv[1]).open("rb") as stream:
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(block)
print(digest.hexdigest())
PY
}

verify_server_mjs_hash() {
    container_id=$1
    expected_sha=$2
    [ -n "$expected_sha" ] || return 0
    if ! "$RUNTIME_CMD" exec "$container_id" node -e \
        "const c=require('node:crypto'),f=require('node:fs');process.stdout.write(c.createHash('sha256').update(f.readFileSync('/app/server.mjs')).digest('hex'))" \
        >"$WORK_DIR/server-hash.out" 2>"$WORK_DIR/server-hash.err"; then
        reason=$(sed -n '1p' "$WORK_DIR/server-hash.err" 2>/dev/null || true)
        block "could not verify /app/server.mjs inside frontend container: ${reason:-node exec failed}"
    fi
    actual=$(tr -d '\r\n' < "$WORK_DIR/server-hash.out")
    [ "$actual" = "$expected_sha" ] || block "/app/server.mjs SHA-256 mismatch: expected $expected_sha, got $actual"
    info "OK /app/server.mjs SHA-256 matches the release manifest"
}

validate_cookie_file_permissions() {
    [ -n "$API_VERIFY_COOKIE_FILE" ] || return 0
    python3 - "$API_VERIFY_COOKIE_FILE" <<'PY'
import os
import stat
import sys
from pathlib import Path
path = Path(sys.argv[1])
if not path.is_file() or path.stat().st_size == 0:
    print("BLOCKER: API verification cookie file must be a non-empty regular file", file=sys.stderr)
    sys.exit(1)
mode = stat.S_IMODE(path.stat().st_mode)
if mode & 0o077:
    print("BLOCKER: API verification cookie file must not be accessible by group or others (use chmod 600)", file=sys.stderr)
    sys.exit(1)
PY
}

validate_api_response() {
    response_file=$1
    endpoint=$2
    python3 - "$response_file" "X$endpoint" "$MANIFEST_FILE" <<'PY'
import json
import sys
from pathlib import Path

response = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
endpoint = sys.argv[2][1:]
manifest = json.loads(Path(sys.argv[3]).read_text(encoding="utf-8"))
compat = manifest["compatibility"]

def fail(message):
    print("BLOCKER: " + message, file=sys.stderr)
    sys.exit(1)

if not isinstance(response, dict):
    fail("API response is not a JSON object: " + endpoint)
environment = "REAL" if "/quant/real/" in endpoint else "DEMO"
if response.get("environment") != environment:
    fail("API environment mismatch for " + endpoint)
if response.get("complete") is not True:
    fail("API response is incomplete; cannot verify release data contract: " + endpoint)

def has_field(obj, spec):
    if "[]" in spec:
        base, rest = spec.split("[]", 1)
        if base not in obj or not isinstance(obj[base], list):
            return False
        if not rest:
            return True
        if not rest.startswith("."):
            return False
        child = rest[1:]
        return all(has_field(item, child) for item in obj[base])
    current = obj
    for part in spec.split("."):
        if not isinstance(current, dict) or part not in current:
            return False
        current = current[part]
    return True

if endpoint.endswith("/income"):
    required = compat["incomeFields"]
    if response.get("scope") != "ACCOUNT_LINEAR_SWAP_7D":
        fail("income scope mismatch for " + endpoint)
elif endpoint.endswith("/strategy-income"):
    required = compat["strategyIncomeFields"]
    if response.get("scope") != environment + "_STRATEGIES_7D":
        fail("strategy-income scope mismatch for " + endpoint)
else:
    required = compat["tradeCostFields"]
    if response.get("scope") != "TRADE_COST_7D":
        fail("trade-costs scope mismatch for " + endpoint)
missing = [field for field in required if not has_field(response, field)]
if missing:
    fail("API response for " + endpoint + " is missing fields: " + ", ".join(missing))
print("OK authenticated GET contract: " + endpoint)
PY
}

verify_api_proxy() {
    validate_cookie_file_permissions
    for endpoint in \
        /api/quant/live/income \
        /api/quant/live/strategy-income \
        /api/quant/live/trade-costs \
        /api/quant/real/income \
        /api/quant/real/strategy-income \
        /api/quant/real/trade-costs; do
        response="$WORK_DIR/api-response.json"
        if [ -n "$API_VERIFY_COOKIE_FILE" ]; then
            if ! http_get "http://127.0.0.1:$FRONTEND_PORT$endpoint" "$response" "$API_VERIFY_COOKIE_FILE"; then
                block "authenticated read-only GET failed for $endpoint (HTTP $HTTP_STATUS)"
            fi
            [ "$HTTP_STATUS" = 200 ] || block "authenticated GET $endpoint returned HTTP $HTTP_STATUS"
            validate_api_response "$response" "$endpoint"
        else
            if ! http_get "http://127.0.0.1:$FRONTEND_PORT$endpoint" "$response"; then
                block "unauthenticated route probe failed for $endpoint (HTTP $HTTP_STATUS)"
            fi
            case "$HTTP_STATUS" in
                401|403) ;;
                *) block "unauthenticated GET $endpoint returned HTTP $HTTP_STATUS; expected 401 or 403" ;;
            esac
        fi
    done
    if [ -n "$API_VERIFY_COOKIE_FILE" ]; then
        info "OK all six authenticated read-only GET contracts through the frontend proxy"
    else
        info "OK all six unauthenticated proxy routes returned 401/403; deep Java contract relies on fresh preflight evidence"
    fi
}

verify_new_frontend() {
    snapshot_file=$1
    read_frontend_container
    [ -n "$CURRENT_FRONTEND_ID" ] || block "no frontend container is running for project $COMPOSE_PROJECT_NAME"
    wait_frontend_ready "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" /
    read_frontend_container
    inspect_and_verify_container "$CURRENT_FRONTEND_ID" "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" 1
    verify_server_mjs_hash "$CURRENT_FRONTEND_ID" "$NEW_SERVER_SHA"
    current_snapshot="$WORK_DIR/non-frontend.current"
    snapshot_non_frontend "$current_snapshot" verify
    assert_snapshot_unchanged "$snapshot_file" "$current_snapshot"
    for path_and_label in "/:root" "/income:income" "/income?env=demo:income-demo" "/income?env=real:income-real"; do
        path=${path_and_label%%:*}
        label=${path_and_label#*:}
        http_get_200 "http://127.0.0.1:$FRONTEND_PORT$path" "$WORK_DIR/$label.html" "$label"
        verify_new_asset_in_html "$WORK_DIR/$label.html"
        actual_index_sha=$(file_sha256 "$WORK_DIR/$label.html")
        [ "$actual_index_sha" = "$NEW_INDEX_SHA" ] || block "served $path index.html SHA-256 differs from release manifest"
    done
    http_get_200 "http://127.0.0.1:$FRONTEND_PORT$NEW_ASSET_URL" "$WORK_DIR/new-asset.js" "entry-asset"
    actual_asset_sha=$(file_sha256 "$WORK_DIR/new-asset.js")
    [ "$actual_asset_sha" = "$NEW_ASSET_SHA" ] || block "served entry asset SHA-256 differs from release manifest"
    verify_api_proxy
    info "OK new frontend: image, server.mjs, entry assets, income pages and read-only API proxy verified; unrelated containers unchanged"
}

extract_old_asset_url() {
    python3 - "$1" <<'PY'
import re
import sys
from pathlib import Path
html = Path(sys.argv[1]).read_text(encoding="utf-8")
matches = re.findall(r"""(?:src|href)=["'](/assets/[A-Za-z0-9._-]+\.js)["']""", html)
if not matches:
    print("BLOCKER: old income page HTML does not reference an /assets/*.js entry", file=sys.stderr)
    sys.exit(1)
print(matches[0])
PY
}

verify_rollback_income_page() {
    snapshot_file=$1
    read_frontend_container
    [ -n "$CURRENT_FRONTEND_ID" ] || block "no rolled-back frontend container is running"
    wait_frontend_ready "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" /income
    read_frontend_container
    inspect_and_verify_container "$CURRENT_FRONTEND_ID" "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" 1
    verify_server_mjs_hash "$CURRENT_FRONTEND_ID" "$OLD_SERVER_SHA"
    for path_and_label in "/income:income" "/income?env=demo:income-demo" "/income?env=real:income-real"; do
        path=${path_and_label%%:*}
        label=${path_and_label#*:}
        http_get_200 "http://127.0.0.1:$FRONTEND_PORT$path" "$WORK_DIR/rollback-$label.html" "$label"
    done
    asset_url=$OLD_ASSET_URL
    if [ -n "$asset_url" ]; then
        python3 - "$WORK_DIR/rollback-income.html" "X$asset_url" <<'PY'
import sys
from pathlib import Path
if sys.argv[2][1:] not in Path(sys.argv[1]).read_text(encoding="utf-8"):
    print("BLOCKER: rollback income page does not reference declared old entry asset", file=sys.stderr)
    sys.exit(1)
PY
    else
        asset_url=$(extract_old_asset_url "$WORK_DIR/rollback-income.html")
    fi
    http_get_200 "http://127.0.0.1:$FRONTEND_PORT$asset_url" "$WORK_DIR/rollback-asset.js" "rollback-entry-asset"
    if [ -n "$OLD_ASSET_SHA" ]; then
        actual_old_asset_sha=$(file_sha256 "$WORK_DIR/rollback-asset.js")
        [ "$actual_old_asset_sha" = "$OLD_ASSET_SHA" ] || block "rollback entry asset SHA-256 differs from manifest"
    fi
    current_snapshot="$WORK_DIR/non-frontend.rollback-verify"
    snapshot_non_frontend "$current_snapshot" rollback-verify
    assert_snapshot_unchanged "$snapshot_file" "$current_snapshot"
    info "OK rollback income page: old image, server.mjs command, /income entry asset and unrelated containers verified"
}

acquire_lock() {
    mkdir -p "$RELEASE_STATE_DIR" || block "cannot create explicit state directory: $RELEASE_STATE_DIR"
    LOCK_DIR="$RELEASE_STATE_DIR/.release.lock"
    if ! mkdir "$LOCK_DIR" 2>/dev/null; then
        owner=$(cat "$LOCK_DIR/owner" 2>/dev/null || true)
        block "release lock is already held at $LOCK_DIR ($owner); verify no process is active before manual removal"
    fi
    LOCK_HELD=1
    printf 'pid=%s\nstartedAt=%s\n' "$$" "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" > "$LOCK_DIR/owner"
}

write_apply_state() {
    snapshot_file=$1
    python3 - \
        "$RELEASE_STATE_DIR/last-apply.json" \
        "$RELEASE_ID" "$COMPOSE_PROJECT_NAME" "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" \
        "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" "$MANIFEST_SHA256" \
        "$(file_sha256 "$snapshot_file")" "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" <<'PY'
import json
import os
import sys
from pathlib import Path

output = Path(sys.argv[1])
payload = {
    "schemaVersion": 1,
    "releaseId": sys.argv[2],
    "composeProject": sys.argv[3],
    "frontendService": "frontend",
    "releaseReference": sys.argv[4],
    "releaseImageId": sys.argv[5],
    "rollbackReference": sys.argv[6],
    "rollbackImageId": sys.argv[7],
    "manifestSha256": sys.argv[8],
    "nonFrontendSnapshotSha256": sys.argv[9],
    "appliedAt": sys.argv[10],
}
temporary = output.with_name(output.name + ".tmp")
temporary.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", encoding="utf-8")
os.replace(temporary, output)
PY
}

write_rollback_state() {
    snapshot_file=$1
    python3 - \
        "$RELEASE_STATE_DIR/last-rollback.json" \
        "$RELEASE_ID" "$COMPOSE_PROJECT_NAME" "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" \
        "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" "$MANIFEST_SHA256" \
        "$(file_sha256 "$snapshot_file")" "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" <<'PY'
import json
import os
import sys
from pathlib import Path

output = Path(sys.argv[1])
payload = {
    "schemaVersion": 1,
    "releaseId": sys.argv[2],
    "composeProject": sys.argv[3],
    "frontendService": "frontend",
    "activeReference": sys.argv[4],
    "activeImageId": sys.argv[5],
    "rolledBackFromReference": sys.argv[6],
    "rolledBackFromImageId": sys.argv[7],
    "manifestSha256": sys.argv[8],
    "nonFrontendSnapshotSha256": sys.argv[9],
    "rolledBackAt": sys.argv[10],
}
temporary = output.with_name(output.name + ".tmp")
temporary.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", encoding="utf-8")
os.replace(temporary, output)
PY
}

verify_last_apply_state() {
    [ -f "$RELEASE_STATE_DIR/last-apply.json" ] || block "no applied-state record exists; run apply before verify"
    [ -f "$RELEASE_STATE_DIR/non-frontend.applied" ] || block "applied isolation snapshot is missing"
    python3 - "$RELEASE_STATE_DIR/last-apply.json" "$RELEASE_STATE_DIR/non-frontend.applied" "$MANIFEST_SHA256" <<'PY'
import hashlib
import json
import os
import sys
from pathlib import Path
state = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
snapshot = Path(sys.argv[2])
actual_snapshot = hashlib.sha256(snapshot.read_bytes()).hexdigest()
expected = {
    "schemaVersion": 1,
    "releaseId": os.environ["RELEASE_ID"],
    "composeProject": os.environ["COMPOSE_PROJECT_NAME"],
    "frontendService": "frontend",
    "releaseReference": os.environ["FRONTEND_IMAGE"],
    "releaseImageId": os.environ["FRONTEND_IMAGE_ID"],
    "rollbackReference": os.environ["FRONTEND_OLD_IMAGE"],
    "rollbackImageId": os.environ["FRONTEND_OLD_IMAGE_ID"],
    "manifestSha256": sys.argv[3],
}
for key, value in expected.items():
    if state.get(key) != value:
        print("BLOCKER: applied-state record does not match current release/config: " + key, file=sys.stderr)
        sys.exit(1)
if state.get("nonFrontendSnapshotSha256") != actual_snapshot:
    print("BLOCKER: applied isolation snapshot digest does not match last-apply.json", file=sys.stderr)
    sys.exit(1)
PY
}

check_baseline_running() {
    read_frontend_container
    [ -n "$CURRENT_FRONTEND_ID" ] || block "baseline frontend is not running in project $COMPOSE_PROJECT_NAME; establish and verify the old baseline first"
    inspect_and_verify_container "$CURRENT_FRONTEND_ID" "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" 1
}

check_baseline_or_release_running() {
    read_frontend_container
    [ -n "$CURRENT_FRONTEND_ID" ] || block "frontend is not running in project $COMPOSE_PROJECT_NAME; establish and verify the old baseline first"
    container_json="$WORK_DIR/current-apply.json"
    "$RUNTIME_CMD" inspect "$CURRENT_FRONTEND_ID" >"$container_json" 2>"$WORK_DIR/current-apply.err" \
        || block "cannot inspect current frontend container"
    if verify_container_json "$container_json" "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" 1 >/dev/null 2>&1; then
        return 0
    fi
    if verify_container_json "$container_json" "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" 1 >/dev/null 2>&1; then
        return 0
    fi
    block "current frontend is neither the declared old image nor the declared new image"
}

print_plan() {
    info "RELEASE PLAN (read-only, explicit target)"
    info "  releaseId: $RELEASE_ID"
    info "  project: $COMPOSE_PROJECT_NAME"
    info "  affectedServices: frontend ONLY"
    info "  frontendPort: 127.0.0.1:$FRONTEND_PORT -> 5173"
    info "  runtime: $RELEASE_RUNTIME"
    info "  baseComposeFiles: $RELEASE_BASE_COMPOSE_FILES"
    info "  releaseOverride: $COMPOSE_RELEASE_FILE"
    info "  envFile: $RELEASE_ENV_FILE"
    info "  migrations: none"
    info "  tradingCoreRestart: NO (backend, quant, MySQL, ClickHouse and volumes remain untouched)"
    info "  readyFrontend: $FRONTEND_OLD_IMAGE -> $FRONTEND_IMAGE"
    info "  rollback: $FRONTEND_IMAGE -> $FRONTEND_OLD_IMAGE, income page only"
    info "  isolationSnapshot: all non-frontend containers in project $COMPOSE_PROJECT_NAME must keep identical ID/image/StartedAt/restart count"
    info "  applyCommand: compose --project-name $COMPOSE_PROJECT_NAME up -d --no-deps --no-build --pull never --force-recreate frontend"
    info "  rollbackCommand: $0 rollback --config $CONFIG_PATH"
}

print_dry_run_plan() {
    info "DRY-RUN: container runtime, image load, Compose up, state writes and locks are intentionally not executed"
    print_plan
    case "$ACTION" in
        apply)
            info "  dryRunWouldCheck: preflight evidence, both images/archives, current old baseline, effective Compose"
            info "  dryRunWouldRun: isolated lock, non-frontend snapshot, frontend-only switch, readiness and read-only verification"
            ;;
        verify)
            info "  dryRunWouldCheck: applied-state record, new image, server.mjs hash, /, /income entry asset, six read-only API routes, isolation snapshot"
            ;;
        rollback)
            info "  dryRunWouldCheck: old image/archive, frontend-only old-image switch if needed, /income page/entry asset only, isolation snapshot"
            ;;
        check)
            info "  dryRunWouldCheck: manifest/SHA256SUMS/config/static Compose/preflight evidence; runtime checks skipped"
            ;;
    esac
}

run_preflight_stack() {
    preflight_mode=${1:-baseline}
    validate_preflight_evidence
    if [ "$DRY_RUN" = 1 ]; then
        return 0
    fi
    resolve_runtime
    ensure_image_ready "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" "$FRONTEND_IMAGE_DIGEST" \
        "$FRONTEND_PLATFORM" "$NEW_ARCHIVE_ABS" release no-load
    ensure_image_ready "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" "$FRONTEND_OLD_IMAGE_DIGEST" \
        "$FRONTEND_PLATFORM" "$OLD_ARCHIVE_ABS" rollback no-load
    validate_effective_compose "$FRONTEND_IMAGE" release
    validate_effective_compose "$FRONTEND_OLD_IMAGE" rollback
    if [ "$preflight_mode" = apply ]; then
        check_baseline_or_release_running
    else
        check_baseline_running
    fi
}

run_apply() {
    if [ "$DRY_RUN" = 1 ]; then
        run_preflight_stack
        print_dry_run_plan
        return 0
    fi
    acquire_lock
    run_preflight_stack apply
    print_plan
    ensure_image_ready "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" "$FRONTEND_IMAGE_DIGEST" \
        "$FRONTEND_PLATFORM" "$NEW_ARCHIVE_ABS" release allow-load
    ensure_image_ready "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" "$FRONTEND_OLD_IMAGE_DIGEST" \
        "$FRONTEND_PLATFORM" "$OLD_ARCHIVE_ABS" rollback allow-load

    read_frontend_container
    current_kind=old
    if [ -n "$CURRENT_FRONTEND_ID" ]; then
        container_json="$WORK_DIR/apply-current.json"
        "$RUNTIME_CMD" inspect "$CURRENT_FRONTEND_ID" >"$container_json" 2>"$WORK_DIR/apply-current.err" \
            || block "cannot inspect current frontend before apply"
        if verify_container_json "$container_json" "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" 1 >/dev/null 2>&1; then
            current_kind=new
        elif verify_container_json "$container_json" "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" 1 >/dev/null 2>&1; then
            current_kind=old
        else
            block "current frontend is neither the declared old image nor the declared new image"
        fi
    else
        block "baseline frontend is not running; this is an incremental frontend-only release and needs a rollback baseline"
    fi

    before_snapshot="$WORK_DIR/non-frontend.before"
    snapshot_non_frontend "$before_snapshot" before
    if [ "$current_kind" = new ]; then
        info "New frontend image is already active; skipping recreation and re-verifying idempotently"
    else
        if [ -f "$RELEASE_STATE_DIR/last-apply.json" ]; then
            mv "$RELEASE_STATE_DIR/last-apply.json" "$RELEASE_STATE_DIR/last-apply.before-current.json"
        fi
        if [ -f "$RELEASE_STATE_DIR/non-frontend.applied" ]; then
            mv "$RELEASE_STATE_DIR/non-frontend.applied" "$RELEASE_STATE_DIR/non-frontend.before-current"
        fi
        if ! compose_exec up -d --no-deps --no-build --pull never --force-recreate frontend \
            >"$WORK_DIR/compose-up.out" 2>"$WORK_DIR/compose-up.err"; then
            reason=$(sed -n '1p' "$WORK_DIR/compose-up.err" 2>/dev/null || true)
            block "frontend-only Compose update failed (${reason:-compose up failed}); trading core was not restarted; run rollback after diagnosis"
        fi
        wait_frontend_ready "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" /
    fi
    after_snapshot="$WORK_DIR/non-frontend.after"
    snapshot_non_frontend "$after_snapshot" after
    assert_snapshot_unchanged "$before_snapshot" "$after_snapshot"
    verify_new_frontend "$before_snapshot"
    cp "$before_snapshot" "$RELEASE_STATE_DIR/non-frontend.applied"
    write_apply_state "$before_snapshot"
    info "APPLY VERIFIED: frontend $FRONTEND_IMAGE is active; no other project container changed"
}

run_verify() {
    if [ "$DRY_RUN" = 1 ]; then
        print_dry_run_plan
        return 0
    fi
    resolve_runtime
    ensure_image_ready "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID" "$FRONTEND_IMAGE_DIGEST" \
        "$FRONTEND_PLATFORM" "$NEW_ARCHIVE_ABS" release no-load
    validate_effective_compose "$FRONTEND_IMAGE" release
    verify_last_apply_state
    verify_new_frontend "$RELEASE_STATE_DIR/non-frontend.applied"
    info "VERIFY PASSED: release $RELEASE_ID is active and verified"
}

run_rollback() {
    if [ "$DRY_RUN" = 1 ]; then
        print_dry_run_plan
        return 0
    fi
    acquire_lock
    resolve_runtime
    ensure_image_ready "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" "$FRONTEND_OLD_IMAGE_DIGEST" \
        "$FRONTEND_PLATFORM" "$OLD_ARCHIVE_ABS" rollback no-load
    validate_effective_compose "$FRONTEND_OLD_IMAGE" rollback
    ensure_image_ready "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" "$FRONTEND_OLD_IMAGE_DIGEST" \
        "$FRONTEND_PLATFORM" "$OLD_ARCHIVE_ABS" rollback allow-load

    read_frontend_container
    rollback_needed=1
    if [ -n "$CURRENT_FRONTEND_ID" ]; then
        container_json="$WORK_DIR/rollback-current.json"
        "$RUNTIME_CMD" inspect "$CURRENT_FRONTEND_ID" >"$container_json" 2>"$WORK_DIR/rollback-current.err" \
            || block "cannot inspect current frontend before rollback"
        if container_identity_matches "$container_json" "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID"; then
            if verify_container_json "$container_json" "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" 1 >/dev/null 2>&1; then
                rollback_needed=0
                info "Old frontend image is already active and healthy; skipping recreation and re-testing the income page"
            else
                rollback_needed=1
                info "Old frontend image is stopped or unhealthy; recreating only frontend before income-page re-test"
            fi
        elif container_identity_matches "$container_json" "$FRONTEND_IMAGE" "$FRONTEND_IMAGE_ID"; then
            rollback_needed=1
        else
            block "current frontend is neither the declared release image nor the declared rollback image"
        fi
    fi
    before_snapshot="$WORK_DIR/non-frontend.rollback-before"
    snapshot_non_frontend "$before_snapshot" rollback-before
    if [ "$rollback_needed" = 1 ]; then
        COMPOSE_IMAGE_OVERRIDE=$FRONTEND_OLD_IMAGE
        rollback_up_status=0
        compose_exec up -d --no-deps --no-build --pull never --force-recreate frontend \
            >"$WORK_DIR/rollback-up.out" 2>"$WORK_DIR/rollback-up.err" || rollback_up_status=$?
        unset COMPOSE_IMAGE_OVERRIDE
        if [ "$rollback_up_status" -ne 0 ]; then
            reason=$(sed -n '1p' "$WORK_DIR/rollback-up.err" 2>/dev/null || true)
            block "old frontend image switch failed (${reason:-compose up failed}); no other service was requested to restart"
        fi
        wait_frontend_ready "$FRONTEND_OLD_IMAGE" "$FRONTEND_OLD_IMAGE_ID" /income
    fi
    after_snapshot="$WORK_DIR/non-frontend.rollback-after"
    snapshot_non_frontend "$after_snapshot" rollback-after
    assert_snapshot_unchanged "$before_snapshot" "$after_snapshot"
    verify_rollback_income_page "$before_snapshot"
    cp "$before_snapshot" "$RELEASE_STATE_DIR/non-frontend.rollback"
    write_rollback_state "$before_snapshot"
    info "ROLLBACK PASSED: old frontend $FRONTEND_OLD_IMAGE active; only the income page and isolation were re-tested"
}

case "$ACTION" in
    check)
        if [ "$DRY_RUN" = 1 ]; then
            validate_preflight_evidence
            print_dry_run_plan
            info "OK dry-run static check passed; runtime container checks were skipped by explicit --dry-run"
            exit 0
        fi
        run_preflight_stack
        info "CHECK PASSED: release package, evidence, runtime images, effective Compose and old baseline are ready"
        ;;
    plan)
        if [ "$DRY_RUN" = 1 ]; then
            validate_preflight_evidence
            print_dry_run_plan
            info "OK dry-run plan generated; no runtime or state mutation occurred"
            exit 0
        fi
        run_preflight_stack
        print_plan
        info "PLAN READY: no migration and no trading-core restart are included"
        ;;
    apply)
        run_apply
        ;;
    verify)
        run_verify
        ;;
    rollback)
        run_rollback
        ;;
esac
