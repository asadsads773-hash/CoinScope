"""Offline V12 round-four execution ledger and Q45 profit/cost audit.

The module is intentionally self-contained and never contacts an exchange,
database, model provider, remote service, or production API. Exchange state is
accepted only as validated, caller-injected snapshots or local JSON fixtures.
All persisted state is canonical JSON protected by a SHA-256 envelope digest.
Schema v2 is required, and legacy v1 envelopes are rejected explicitly for
offline migration or archival.
"""

from __future__ import annotations

import copy
from contextlib import contextmanager, nullcontext
import datetime as dt
import hashlib
import json
import math
import os
from pathlib import Path
import re
from tempfile import NamedTemporaryFile
import threading
import time
from typing import Any, Mapping


UTC = dt.timezone.utc
LEDGER_SCHEMA_VERSION = "v12.round4.execution-ledger.v2"
LEGACY_LEDGER_SCHEMA_VERSIONS = ("v12.round4.execution-ledger.v1",)
Q45_FIXTURE_SCHEMA_VERSION = "v12.round4.q45-fixture.v1"
Q45_AUDIT_SCHEMA_VERSION = "v12.round4.q45-audit.v1"
SUPPORTED_MODES = ("offline_export", "deterministic_simulator")
POSITION_MODES = ("hedge", "net")
TOLERANCE = 1e-8
DEFAULT_MAX_SNAPSHOT_AGE_MS = 60_000
FILE_LOCK_TIMEOUT_SECONDS = 10.0
ACTIVE_ORDER_STATUSES = frozenset(
    {
        "PENDING_SUBMIT",
        "ACK_UNKNOWN",
        "OPEN",
        "PARTIALLY_FILLED",
        "CANCEL_PENDING",
    }
)
TERMINAL_ORDER_STATUSES = frozenset({"FILLED", "CANCELED", "REJECTED", "ABSENT"})
REQUIRED_SNAPSHOT_COMPONENTS = ("balance", "positions", "leverage", "orders")
ORDER_STATUS_TRANSITIONS = {
    "PENDING_SUBMIT": frozenset(
        {"ACK_UNKNOWN", "OPEN", "PARTIALLY_FILLED", "CANCELED", "REJECTED"}
    ),
    "ACK_UNKNOWN": frozenset(
        {"OPEN", "PARTIALLY_FILLED", "CANCELED", "REJECTED"}
    ),
    "OPEN": frozenset(
        {"PARTIALLY_FILLED", "CANCEL_PENDING", "FILLED", "CANCELED", "REJECTED"}
    ),
    "PARTIALLY_FILLED": frozenset({"CANCEL_PENDING", "FILLED", "CANCELED"}),
    "CANCEL_PENDING": frozenset({"FILLED", "CANCELED"}),
    "FILLED": frozenset(),
    "CANCELED": frozenset(),
    "REJECTED": frozenset(),
    "ABSENT": frozenset(),
}
IDENTIFIER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:@-]{0,159}$")
EXTERNAL_OWNER_NAMES = frozenset({"external", "external_unowned", "unowned", "manual"})


__all__ = [
    "ACTIVE_ORDER_STATUSES",
    "DuplicateOrderError",
    "ExecutionLedger",
    "IdempotencyConflict",
    "LEDGER_SCHEMA_VERSION",
    "LedgerConflict",
    "LedgerError",
    "LegacyLedgerSchemaError",
    "LedgerValidationError",
    "LEGACY_LEDGER_SCHEMA_VERSIONS",
    "POSITION_MODES",
    "Q45AuditError",
    "Q45_FIXTURE_SCHEMA_VERSION",
    "Q45_AUDIT_SCHEMA_VERSION",
    "RiskBlocked",
    "SUPPORTED_MODES",
    "TERMINAL_ORDER_STATUSES",
    "DEFAULT_MAX_SNAPSHOT_AGE_MS",
    "audit_q45",
    "canonical_bytes",
    "digest_bytes",
    "digest_json",
    "iso_utc",
    "load_q45_fixture",
    "parse_utc",
    "simulate_q45_fixture",
]


class LedgerError(ValueError):
    """Base error for deterministic offline execution-ledger operations."""


class LedgerValidationError(LedgerError):
    """Raised when a command or injected snapshot has invalid structure."""


class LegacyLedgerSchemaError(LedgerValidationError):
    """Raised when a persisted legacy schema requires explicit migration or archive."""


class IdempotencyConflict(LedgerError):
    """Raised when one command or fill identity is reused with new content."""


class DuplicateOrderError(LedgerError):
    """Raised when two distinct orders claim the same exchange identity."""


class LedgerConflict(LedgerError):
    """Raised when a lifecycle transition contradicts durable state."""


class RiskBlocked(LedgerError):
    """Raised when fail-closed execution checks reject new risk."""


class Q45AuditError(ValueError):
    """Raised when an offline Q45 fixture is structurally invalid."""


def canonical_bytes(data: Any) -> bytes:
    """Serialize finite JSON data with stable key ordering and whitespace."""

    try:
        raw = json.dumps(
            data,
            sort_keys=True,
            ensure_ascii=False,
            allow_nan=False,
            separators=(",", ":"),
        )
    except (TypeError, ValueError, OverflowError) as exc:
        raise LedgerValidationError("data must be finite JSON") from exc
    return raw.encode("utf-8")


def digest_bytes(raw: bytes) -> str:
    if not isinstance(raw, bytes):
        raise LedgerValidationError("digest_bytes requires bytes")
    return hashlib.sha256(raw).hexdigest()


def digest_json(data: Any) -> str:
    return digest_bytes(canonical_bytes(data))


def _json_copy(data: Any, label: str = "value") -> Any:
    try:
        return json.loads(canonical_bytes(data).decode("utf-8"))
    except LedgerValidationError as exc:
        raise LedgerValidationError(f"{label} must be finite JSON") from exc


def parse_utc(value: Any, field: str = "time") -> dt.datetime:
    """Parse an ISO-8601 value or epoch milliseconds into an aware UTC value."""

    if isinstance(value, dt.datetime):
        moment = value
    elif isinstance(value, bool):
        raise LedgerValidationError(f"{field} cannot be a boolean")
    elif isinstance(value, (int, float)):
        numeric = float(value)
        if not math.isfinite(numeric):
            raise LedgerValidationError(f"{field} must be finite")
        try:
            moment = dt.datetime.fromtimestamp(numeric / 1000.0, tz=UTC)
        except (OverflowError, OSError, ValueError) as exc:
            raise LedgerValidationError(
                f"{field} is outside the supported millisecond range"
            ) from exc
    elif isinstance(value, str):
        text = value.strip()
        if not text:
            raise LedgerValidationError(f"{field} is empty")
        if text.endswith(("Z", "z")):
            text = text[:-1] + "+00:00"
        try:
            moment = dt.datetime.fromisoformat(text)
        except ValueError as exc:
            raise LedgerValidationError(
                f"{field} must be ISO-8601 or epoch milliseconds"
            ) from exc
    else:
        raise LedgerValidationError(
            f"{field} must be ISO-8601, datetime, or epoch milliseconds"
        )
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=UTC)
    return moment.astimezone(UTC)


def iso_utc(value: Any) -> str:
    moment = parse_utc(value)
    timespec = "microseconds" if moment.microsecond else "seconds"
    return moment.isoformat(timespec=timespec).replace("+00:00", "Z")


def _finite_number(
    value: Any,
    label: str,
    *,
    positive: bool = False,
    nonnegative: bool = False,
) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise LedgerValidationError(f"{label} must be a number")
    numeric = float(value)
    if not math.isfinite(numeric):
        raise LedgerValidationError(f"{label} must be finite")
    if positive and numeric <= 0:
        raise LedgerValidationError(f"{label} must be greater than zero")
    if nonnegative and numeric < 0:
        raise LedgerValidationError(f"{label} cannot be negative")
    return numeric


def _identifier(value: Any, label: str) -> str:
    if not isinstance(value, str) or not IDENTIFIER.fullmatch(value):
        raise LedgerValidationError(f"{label} has an invalid format")
    return value


def _nonempty_text(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise LedgerValidationError(f"{label} must be non-empty text")
    return value.strip()


def _position_mode(value: Any) -> str:
    if value not in POSITION_MODES:
        raise LedgerValidationError("position_mode must be 'hedge' or 'net'")
    return str(value)


def _direction(side: Any) -> int:
    if side == "long":
        return 1
    if side == "short":
        return -1
    raise LedgerValidationError("side must be 'long' or 'short'")


def _side_text(side: Any) -> str:
    _direction(side)
    return str(side)


def _effect_text(effect: Any) -> str:
    aliases = {"open": "open", "opening": "open", "close": "close", "closing": "close"}
    if not isinstance(effect, str) or effect.lower() not in aliases:
        raise LedgerValidationError("position effect must be 'open' or 'close'")
    return aliases[effect.lower()]


def _close(first: float, second: float, tolerance: float = TOLERANCE) -> bool:
    return abs(first - second) <= tolerance


def _rounded(value: float) -> float:
    cleaned = round(float(value), 12)
    return 0.0 if cleaned == 0 else cleaned


def _owner_type(strategy_id: str, ownership: str | None = None) -> str:
    lowered = strategy_id.lower()
    if ownership is not None:
        normalized = str(ownership).lower()
        if normalized in {"strategy", "external", "unowned"}:
            return "strategy" if normalized == "strategy" else "external"
        raise LedgerValidationError("ownership must be 'strategy', 'external', or 'unowned'")
    if lowered in EXTERNAL_OWNER_NAMES or lowered.startswith(("external_", "external:")):
        return "external"
    return "strategy"


def _position_key(symbol: str, side: str, strategy_id: str, owner_type: str) -> str:
    return json.dumps(
        [symbol, side, owner_type, strategy_id],
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _atomic_write_json(path: Path, data: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    raw = (
        json.dumps(
            data,
            ensure_ascii=False,
            sort_keys=True,
            allow_nan=False,
            indent=2,
        ).encode("utf-8")
        + b"\n"
    )
    with NamedTemporaryFile(dir=path.parent, delete=False) as temporary:
        temporary.write(raw)
        temporary.flush()
        os.fsync(temporary.fileno())
    try:
        os.replace(temporary.name, path)
    finally:
        Path(temporary.name).unlink(missing_ok=True)


@contextmanager
def _execution_file_lock(lock_path: Path):
    """Hold an OS-level exclusive lock for one ledger transaction."""

    lock_path.parent.mkdir(parents=True, exist_ok=True)
    handle = open(lock_path, "a+b")
    deadline = time.monotonic() + FILE_LOCK_TIMEOUT_SECONDS
    if os.name == "nt":
        import msvcrt

        handle.seek(0, os.SEEK_END)
        if handle.tell() == 0:
            handle.write(b"\0")
            handle.flush()
        while True:
            try:
                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
                break
            except OSError as exc:
                if time.monotonic() >= deadline:
                    handle.close()
                    raise LedgerConflict("timed out waiting for ledger file lock") from exc
                time.sleep(0.01)
        try:
            yield
        finally:
            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
            handle.close()
        return

    import fcntl

    while True:
        try:
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            break
        except BlockingIOError as exc:
            if time.monotonic() >= deadline:
                handle.close()
                raise LedgerConflict("timed out waiting for ledger file lock") from exc
            time.sleep(0.01)
    try:
        yield
    finally:
        fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        handle.close()


class ExecutionLedger:
    """Durable, deterministic, inject-only execution lifecycle for one account.

    An order reserves margin immediately under the command identity. Ambiguous
    acknowledgements retain that reservation until a definitive fill or lookup.
    Positions are partitioned by product, side, owner type, and strategy, which
    permits simultaneous long and short ownership in hedge mode while enforcing
    opposite-side blocking and reduce-only limits in net mode.

    Snapshot ``availableBalance`` is the injected free balance before local
    working-order reservations. The ledger subtracts its own active reservations
    and never fetches balances, positions, leverage, or orders from a service.
    Fills and the Q45 audit both use moving weighted-average position cost.
    New orders and fills cannot be timestamped before the account's durable
    latest activity timestamp.
    """

    def __init__(
        self,
        *,
        account_id: str | None = None,
        position_mode: str | None = None,
        state: Mapping[str, Any] | None = None,
        state_path: str | Path | None = None,
        max_snapshot_age_ms: int | None = DEFAULT_MAX_SNAPSHOT_AGE_MS,
    ):
        if state is not None and state_path is not None:
            raise LedgerValidationError("pass either state or state_path")
        selected_max_age = (
            DEFAULT_MAX_SNAPSHOT_AGE_MS
            if max_snapshot_age_ms is None
            else max_snapshot_age_ms
        )
        if (
            isinstance(selected_max_age, bool)
            or not isinstance(selected_max_age, int)
            or selected_max_age < 0
        ):
            raise LedgerValidationError("max_snapshot_age_ms must be a nonnegative integer")
        self._lock = threading.RLock()
        self.state_path = Path(state_path) if state_path is not None else None
        self.max_snapshot_age_ms = selected_max_age
        self._known_file_digest: str | None = None

        if state is not None:
            loaded = self._load_envelope(state)
        elif self.state_path is not None and self.state_path.exists():
            file_data = self._read_state_file(self.state_path)
            loaded = self._load_envelope(file_data)
            self._known_file_digest = str(file_data["stateDigest"])
        else:
            if account_id is None or position_mode is None:
                raise LedgerValidationError(
                    "new ledgers require account_id and position_mode"
                )
            loaded = {
                "schemaVersion": LEDGER_SCHEMA_VERSION,
                "accountId": _identifier(account_id, "account_id"),
                "positionMode": _position_mode(position_mode),
                "sequence": 0,
                "eventHead": "",
                "commands": {},
                "orders": {},
                "fills": {},
                "externalFills": {},
                "positions": {},
                "snapshots": {},
                "latestSnapshotDigest": None,
                "knownLeverages": {},
                "positionRevision": 0,
                "latchedRiskBlockers": [],
                "reconciliation": None,
                "riskBlockers": ["missing_exchange_snapshot"],
                "events": [],
            }

        if account_id is not None and account_id != loaded["accountId"]:
            raise LedgerValidationError("account_id does not match persisted state")
        if position_mode is not None and position_mode != loaded["positionMode"]:
            raise LedgerValidationError("position_mode does not match persisted state")
        self.account_id = loaded["accountId"]
        self.position_mode = loaded["positionMode"]
        self._state = loaded

    @staticmethod
    def _load_envelope(envelope: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(envelope, Mapping):
            raise LedgerValidationError("ledger state must be an object")
        schema_version = envelope.get("schemaVersion")
        if schema_version in LEGACY_LEDGER_SCHEMA_VERSIONS:
            raise LegacyLedgerSchemaError(
                f"legacy ledger schema {schema_version} is rejected; "
                "migrate or archive the old file explicitly before loading"
            )
        if schema_version != LEDGER_SCHEMA_VERSION:
            raise LedgerValidationError("unsupported execution-ledger schema")
        state = envelope.get("state")
        expected_digest = envelope.get("stateDigest")
        if not isinstance(state, Mapping) or not isinstance(expected_digest, str):
            raise LedgerValidationError("ledger envelope is incomplete")
        copied = _json_copy(dict(state), "ledger state")
        if digest_json(copied) != expected_digest:
            raise LedgerValidationError("ledger state digest does not match envelope")
        required = {
            "schemaVersion",
            "accountId",
            "positionMode",
            "sequence",
            "eventHead",
            "commands",
            "orders",
            "fills",
            "externalFills",
            "positions",
            "snapshots",
            "latestSnapshotDigest",
            "knownLeverages",
            "positionRevision",
            "latchedRiskBlockers",
            "reconciliation",
            "riskBlockers",
            "events",
        }
        if set(copied) != required or copied.get("schemaVersion") != LEDGER_SCHEMA_VERSION:
            raise LedgerValidationError("persisted ledger state has an invalid structure")
        _identifier(copied["accountId"], "account_id")
        _position_mode(copied["positionMode"])
        for key in (
            "commands",
            "orders",
            "fills",
            "externalFills",
            "positions",
            "snapshots",
            "knownLeverages",
        ):
            if not isinstance(copied[key], dict):
                raise LedgerValidationError(f"persisted {key} must be an object")
        for key in ("events", "riskBlockers", "latchedRiskBlockers"):
            if not isinstance(copied[key], list):
                raise LedgerValidationError(f"persisted {key} must be an array")
        for integer_key in ("sequence", "positionRevision"):
            if (
                isinstance(copied[integer_key], bool)
                or not isinstance(copied[integer_key], int)
                or copied[integer_key] < 0
            ):
                raise LedgerValidationError(
                    f"persisted {integer_key} is invalid"
                )
        if any(not isinstance(item, str) for item in copied["latchedRiskBlockers"]):
            raise LedgerValidationError(
                "persisted latchedRiskBlockers entries must be text"
            )
        return copied

    @staticmethod
    def _read_state_file(path: Path) -> dict[str, Any]:
        try:
            file_data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            raise LedgerValidationError(f"cannot read ledger state: {exc}") from exc
        if not isinstance(file_data, dict):
            raise LedgerValidationError("ledger state file must contain an object")
        return file_data

    @property
    def revision(self) -> int:
        with self._lock:
            return int(self._state["sequence"])

    @property
    def position_revision(self) -> int:
        with self._lock:
            return int(self._state["positionRevision"])

    def state_digest(self) -> str:
        with self._lock:
            return digest_json(self._state)

    def export_state(self) -> dict[str, Any]:
        """Return a detached, hash-protected state envelope."""

        with self._lock:
            state = _json_copy(self._state, "ledger state")
            return {
                "schemaVersion": LEDGER_SCHEMA_VERSION,
                "stateDigest": digest_json(state),
                "state": state,
            }

    def _persist(self) -> None:
        if self.state_path is None:
            return
        envelope = self.export_state()
        _atomic_write_json(self.state_path, envelope)
        self._known_file_digest = str(envelope["stateDigest"])

    def _guard_persisted_transaction(self) -> None:
        if self.state_path is None:
            return
        current_digest = digest_json(self._state)
        if (
            self._known_file_digest is not None
            and current_digest != self._known_file_digest
        ):
            raise LedgerConflict(
                "in-memory ledger state does not match its committed digest"
            )
        if self.state_path.exists():
            file_data = self._read_state_file(self.state_path)
            file_state = self._load_envelope(file_data)
            file_digest = str(file_data["stateDigest"])
            if self._known_file_digest is None:
                raise LedgerConflict(
                    "persisted ledger was created in another transaction"
                )
            if file_digest != self._known_file_digest:
                raise LedgerConflict(
                    "persisted ledger changed after this instance loaded it"
                )
            if digest_json(file_state) != current_digest:
                raise LedgerConflict(
                    "persisted ledger differs from this instance state"
                )
        elif self._known_file_digest is not None:
            raise LedgerConflict("persisted ledger file disappeared")

    @contextmanager
    def _mutation(self):
        self._lock.acquire()
        previous = copy.deepcopy(self._state)
        lock_path = (
            None
            if self.state_path is None
            else self.state_path.with_name(self.state_path.name + ".lock")
        )
        file_lock = (
            nullcontext()
            if lock_path is None
            else _execution_file_lock(lock_path)
        )
        try:
            with file_lock:
                self._guard_persisted_transaction()
                yield self
                self._persist()
        except BaseException:
            self._state = previous
            raise
        finally:
            self._lock.release()

    def _append_event(self, event_type: str, at: str, details: Mapping[str, Any]) -> None:
        sequence = self._state["sequence"] + 1
        body = {
            "sequence": sequence,
            "type": event_type,
            "at": at,
            "details": _json_copy(dict(details), "event details"),
        }
        previous = self._state["eventHead"]
        body["previousDigest"] = previous
        body["digest"] = digest_json({"previous": previous, "event": body})
        self._state["sequence"] = sequence
        self._state["eventHead"] = body["digest"]
        self._state["events"].append(body)

    def _order_by_command(self, command_id: str) -> dict[str, Any]:
        key = _identifier(command_id, "command_id")
        command = self._state["commands"].get(key)
        if command is None:
            raise LedgerValidationError(f"unknown command_id: {key}")
        order = self._state["orders"].get(command["orderId"])
        if order is None:
            raise LedgerConflict("command points to a missing order")
        return order

    def _active_reserved_margin(self) -> float:
        return math.fsum(
            float(order.get("reservedMargin") or 0.0)
            for order in self._state["orders"].values()
            if order["status"] in ACTIVE_ORDER_STATUSES
        )

    def _active_exposure(self, symbol: str | None = None, side: str | None = None) -> float:
        values: list[float] = []
        for position in self._state["positions"].values():
            if symbol is not None and position["symbol"] != symbol:
                continue
            if side is not None and position["side"] != side:
                continue
            quantity = float(position.get("quantity") or 0.0)
            if quantity > TOLERANCE:
                values.append(quantity)
        return math.fsum(values)

    def _active_opening_exposure(
        self,
        symbol: str,
        side: str,
        *,
        exclude_order_id: str | None = None,
    ) -> float:
        values: list[float] = []
        for order in self._state["orders"].values():
            if order["orderId"] == exclude_order_id:
                continue
            if order["status"] not in ACTIVE_ORDER_STATUSES:
                continue
            if order["reduceOnly"]:
                continue
            if order["symbol"] != symbol or order["side"] != side:
                continue
            remaining = float(order["quantity"]) - float(order["filledQuantity"])
            if remaining > TOLERANCE:
                values.append(remaining)
        return math.fsum(values)

    def _risk_blockers_unlocked(self) -> list[str]:
        blockers = set(str(item) for item in self._state["riskBlockers"])
        blockers.update(str(item) for item in self._state["latchedRiskBlockers"])
        latest_digest = self._state["latestSnapshotDigest"]
        if latest_digest is None:
            blockers.add("missing_exchange_snapshot")
        else:
            report = self._state["snapshots"].get(latest_digest) or {}
            reconciled_revision = report.get("reconciledPositionRevision")
            current_revision = int(self._state["positionRevision"])
            if reconciled_revision != current_revision:
                blockers.add(
                    f"position_reconciliation_stale:"
                    f"{reconciled_revision}!={current_revision}"
                )
        return sorted(blockers)

    def _latch_blocker_unlocked(self, blocker: str) -> None:
        latched = set(self._state["latchedRiskBlockers"])
        latched.add(blocker)
        self._state["latchedRiskBlockers"] = sorted(latched)

    def risk_blockers(self) -> list[str]:
        """Return all current reasons new risk is disabled."""

        with self._lock:
            return self._risk_blockers_unlocked()

    def new_risk_allowed(self) -> bool:
        return not self.risk_blockers()

    def available_margin(self) -> float | None:
        """Return injected available balance minus local working reservations."""

        with self._lock:
            latest_digest = self._state["latestSnapshotDigest"]
            if latest_digest is None:
                return None
            snapshot = self._state["snapshots"].get(latest_digest)
            if not snapshot:
                return None
            balance = snapshot.get("balance") or {}
            available = balance.get("availableBalance")
            if available is None:
                return None
            return _rounded(float(available) - self._active_reserved_margin())

    def get_order(self, *, command_id: str | None = None, order_id: str | None = None) -> dict[str, Any]:
        if (command_id is None) == (order_id is None):
            raise LedgerValidationError("pass exactly one of command_id or order_id")
        with self._lock:
            if command_id is not None:
                order = self._order_by_command(command_id)
            else:
                key = _identifier(order_id, "order_id")
                order = self._state["orders"].get(key)
                if order is None:
                    raise LedgerValidationError(f"unknown order_id: {key}")
            return copy.deepcopy(order)

    def get_fill(self, fill_id: str) -> dict[str, Any]:
        key = _identifier(fill_id, "fill_id")
        with self._lock:
            fill = self._state["fills"].get(key) or self._state["externalFills"].get(key)
            if fill is None:
                raise LedgerValidationError(f"unknown fill_id: {key}")
            return copy.deepcopy(fill)

    def positions(self) -> list[dict[str, Any]]:
        with self._lock:
            return [
                copy.deepcopy(item)
                for item in sorted(
                    self._state["positions"].values(),
                    key=lambda item: (
                        item["symbol"],
                        item["side"],
                        item["ownerType"],
                        item["strategyId"],
                    ),
                )
                if float(item.get("quantity") or 0.0) > TOLERANCE
            ]

    def reservations(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = []
            for order in sorted(self._state["orders"].values(), key=lambda item: item["createdAt"]):
                if order["status"] not in ACTIVE_ORDER_STATUSES:
                    continue
                rows.append(
                    {
                        "orderId": order["orderId"],
                        "commandId": order["commandId"],
                        "strategyId": order["strategyId"],
                        "symbol": order["symbol"],
                        "side": order["side"],
                        "status": order["status"],
                        "remainingQuantity": _rounded(
                            order["quantity"] - order["filledQuantity"]
                        ),
                        "reservedMargin": _rounded(order["reservedMargin"]),
                        "reservedQuantity": _rounded(order["reservedQuantity"]),
                    }
                )
            return rows

    def _duplicate_exchange_id(self, exchange_order_id: str, *, allowed_order_id: str) -> None:
        for other in self._state["orders"].values():
            if (
                other["orderId"] != allowed_order_id
                and other.get("exchangeOrderId") == exchange_order_id
            ):
                raise DuplicateOrderError(
                    f"exchange_order_id {exchange_order_id!r} is already owned"
                )

    def _command_fill_summary(self, order: dict[str, Any]) -> tuple[float, str | None]:
        recorded_rows = [
            fill
            for fill in self._state["fills"].values()
            if fill.get("orderId") == order["orderId"]
        ]
        recorded_ids = {fill["fillId"] for fill in recorded_rows}
        declared_ids = set(order.get("fillIds", []))
        if recorded_ids != declared_ids or len(order.get("fillIds", [])) != len(declared_ids):
            return 0.0, "order fill ids do not match recorded fills"
        return math.fsum(float(fill["quantity"]) for fill in recorded_rows), None

    def _order_progress_blockers(
        self,
        order: dict[str, Any],
        *,
        exchange_filled: float,
        target_status: str,
    ) -> list[str]:
        blockers: list[str] = []
        recorded_quantity, fill_error = self._command_fill_summary(order)
        if fill_error is not None:
            blockers.append(f"fill_ledger_inconsistent:{order['commandId']}")
        local_filled = float(order["filledQuantity"])
        if not _close(recorded_quantity, local_filled):
            blockers.append(f"fill_ledger_inconsistent:{order['commandId']}")
        if exchange_filled > local_filled + TOLERANCE:
            blockers.append(f"missing_fill_details:{order['commandId']}")
        if local_filled > exchange_filled + TOLERANCE:
            blockers.append(f"exchange_fill_shortage:{order['commandId']}")
        if target_status == "FILLED":
            if (
                not _close(exchange_filled, order["quantity"])
                or not _close(local_filled, order["quantity"])
                or len(order.get("fillIds", [])) == 0
            ):
                blockers.append(f"filled_status_requires_complete_fills:{order['commandId']}")
        elif target_status == "PARTIALLY_FILLED":
            if (
                exchange_filled <= TOLERANCE
                or exchange_filled >= float(order["quantity"]) - TOLERANCE
                or not _close(exchange_filled, local_filled)
                or len(order.get("fillIds", [])) == 0
            ):
                blockers.append(
                    f"partial_status_requires_fill_details:{order['commandId']}"
                )
        elif target_status == "OPEN" and exchange_filled > TOLERANCE:
            blockers.append(f"open_status_with_fills:{order['commandId']}")
        elif target_status == "CANCELED":
            if (
                _close(exchange_filled, order["quantity"])
                or _close(local_filled, order["quantity"])
            ):
                blockers.append(f"canceled_status_with_complete_fills:{order['commandId']}")
        elif target_status == "REJECTED":
            if exchange_filled > TOLERANCE or local_filled > TOLERANCE:
                blockers.append(f"rejected_status_with_fills:{order['commandId']}")
        return blockers

    def _transition_order_from_exchange(
        self,
        order: dict[str, Any],
        *,
        target_status: str,
        exchange_filled: float,
        observed_iso: str,
        source: str,
    ) -> tuple[list[str], str, bool]:
        blockers = self._order_progress_blockers(
            order,
            exchange_filled=exchange_filled,
            target_status=target_status,
        )
        if blockers:
            return blockers, "rejected_transition", False
        local_status = order["status"]
        if local_status in TERMINAL_ORDER_STATUSES:
            if target_status != local_status:
                return (
                    [
                        f"terminal_status_conflict:{order['commandId']}:"
                        f"{local_status}->{target_status}"
                    ],
                    "terminal_conflict",
                    False,
                )
            return [], "terminal_matched", False
        if local_status == target_status:
            if target_status == "CANCEL_PENDING" and order.get("cancelRequestedAt") is None:
                order["cancelRequestedAt"] = observed_iso
                order["updatedAt"] = observed_iso
                return [], "matched", True
            return [], "matched", False
        if local_status == "CANCEL_PENDING" and target_status in {
            "OPEN",
            "PARTIALLY_FILLED",
        }:
            return (
                [f"cancel_pending_unconfirmed:{order['commandId']}"],
                "cancel_pending_unconfirmed",
                False,
            )
        allowed = ORDER_STATUS_TRANSITIONS.get(local_status, frozenset())
        if target_status not in allowed:
            return (
                [
                    f"non_monotonic_order_status:{order['commandId']}:"
                    f"{local_status}->{target_status}"
                ],
                "non_monotonic",
                False,
            )
        was_unacknowledged = local_status in {"PENDING_SUBMIT", "ACK_UNKNOWN"}
        order["status"] = target_status
        order["updatedAt"] = observed_iso
        if was_unacknowledged and target_status not in {"ACK_UNKNOWN"}:
            order["acknowledgedAt"] = order.get("acknowledgedAt") or observed_iso
            order["ackSource"] = source
        if target_status == "CANCEL_PENDING":
            order["cancelRequestedAt"] = order.get("cancelRequestedAt") or observed_iso
        if target_status in {"FILLED", "CANCELED", "REJECTED"}:
            order["reservedMargin"] = 0.0
            order["reservedQuantity"] = 0.0
            if target_status == "CANCELED":
                order["canceledAt"] = observed_iso
                order["cancelResult"] = {
                    "status": "canceled",
                    "canceledQuantity": _rounded(
                        float(order["quantity"]) - float(order["filledQuantity"])
                    ),
                    "at": observed_iso,
                    "reason": "exchange_snapshot",
                }
            elif target_status == "REJECTED":
                order["rejectionReason"] = "exchange_snapshot"
        return [], "transitioned", True

    def _command_digest(
        self,
        *,
        strategy_id: str,
        symbol: str,
        side: str,
        quantity: float,
        order_type: str,
        limit_price: float | None,
        reference_price: float | None,
        client_order_id: str,
        reduce_only: bool,
    ) -> str:
        return digest_json(
            {
                "accountId": self.account_id,
                "positionMode": self.position_mode,
                "strategyId": strategy_id,
                "symbol": symbol,
                "side": side,
                "quantity": _rounded(quantity),
                "orderType": order_type,
                "limitPrice": None if limit_price is None else _rounded(limit_price),
                "referencePrice": None if reference_price is None else _rounded(reference_price),
                "clientOrderId": client_order_id,
                "reduceOnly": reduce_only,
            }
        )

    def submit_order(
        self,
        command_id: str,
        *,
        strategy_id: str,
        symbol: str,
        side: str,
        quantity: Any,
        at: Any,
        order_type: str = "limit",
        limit_price: Any = None,
        reference_price: Any = None,
        client_order_id: str | None = None,
        reduce_only: bool = False,
        metadata: Mapping[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Create one idempotent order and reserve its risk before transport."""

        key = _identifier(command_id, "command_id")
        strategy = _identifier(strategy_id, "strategy_id")
        product = _identifier(symbol, "symbol")
        position_side = _side_text(side)
        amount = _finite_number(quantity, "quantity", positive=True)
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        if not isinstance(reduce_only, bool):
            raise LedgerValidationError("reduce_only must be a boolean")
        normalized_type = str(order_type).lower()
        if normalized_type not in {"limit", "market"}:
            raise LedgerValidationError("order_type must be 'limit' or 'market'")
        normalized_limit = (
            None
            if limit_price is None
            else _finite_number(limit_price, "limit_price", positive=True)
        )
        normalized_reference = (
            None
            if reference_price is None
            else _finite_number(reference_price, "reference_price", positive=True)
        )
        if normalized_type == "limit" and normalized_limit is None:
            raise LedgerValidationError("limit orders require limit_price")
        if normalized_type == "market" and normalized_reference is None:
            raise LedgerValidationError("market orders require reference_price")
        chosen_client_id = (
            _identifier(client_order_id, "client_order_id")
            if client_order_id is not None
            else "r4-" + digest_json([self.account_id, key])[:32]
        )
        command_digest = self._command_digest(
            strategy_id=strategy,
            symbol=product,
            side=position_side,
            quantity=amount,
            order_type=normalized_type,
            limit_price=normalized_limit,
            reference_price=normalized_reference,
            client_order_id=chosen_client_id,
            reduce_only=reduce_only,
        )
        command_details = (
            {}
            if metadata is None
            else _json_copy(dict(metadata), "metadata")
        )

        with self._mutation():
            existing = self._state["commands"].get(key)
            if existing is not None:
                if existing["commandDigest"] != command_digest:
                    raise IdempotencyConflict(
                        f"command_id {key!r} was reused with different order content"
                    )
                result = copy.deepcopy(self._state["orders"][existing["orderId"]])
                result["idempotentReplay"] = True
                return result

            self._require_not_backdated(moment, "order submission")
            for other in self._state["orders"].values():
                if other["clientOrderId"] == chosen_client_id:
                    raise DuplicateOrderError(
                        f"client_order_id {chosen_client_id!r} is already owned"
                    )

            blockers = set(self._risk_blockers_unlocked())
            latest_digest = self._state["latestSnapshotDigest"]
            snapshot: dict[str, Any] | None = None
            if latest_digest is not None:
                snapshot = self._state["snapshots"].get(latest_digest)
            leverage: float | None = None

            available_position = 0.0
            if reduce_only:
                position_key = _position_key(product, position_side, strategy, "strategy")
                position = self._state["positions"].get(position_key)
                if position is not None:
                    reserved_for_owner = math.fsum(
                        float(other["reservedQuantity"])
                        for other in self._state["orders"].values()
                        if other["status"] in ACTIVE_ORDER_STATUSES
                        and other["reduceOnly"]
                        and other["strategyId"] == strategy
                        and other["symbol"] == product
                        and other["side"] == position_side
                    )
                    available_position = float(position["quantity"]) - reserved_for_owner
                if amount > available_position + TOLERANCE:
                    raise RiskBlocked(
                        f"reduce_only quantity {amount:.12g} exceeds owned position "
                        f"{max(available_position, 0.0):.12g}"
                    )
            else:
                if blockers:
                    raise RiskBlocked(
                        "new risk is blocked: " + ", ".join(sorted(blockers))
                    )
                if snapshot is None:
                    raise RiskBlocked("new risk requires an injected exchange snapshot")
                source_time = parse_utc(snapshot["sourceTimestamp"], "snapshot sourceTimestamp")
                if source_time > moment:
                    raise RiskBlocked("exchange snapshot is newer than the order timestamp")
                age_ms = (moment - source_time).total_seconds() * 1000.0
                if age_ms > self.max_snapshot_age_ms:
                    raise RiskBlocked("exchange snapshot is stale")
                leverage = snapshot["leverages"].get(product)
                if leverage is None:
                    raise RiskBlocked(
                        f"injected leverage snapshot has no entry for {product}"
                    )
                if self.position_mode == "net":
                    opposite_side = "short" if position_side == "long" else "long"
                    opposite_position = self._active_exposure(product, opposite_side)
                    opposite_pending = self._active_opening_exposure(
                        product,
                        opposite_side,
                    )
                    if opposite_position > TOLERANCE or opposite_pending > TOLERANCE:
                        raise RiskBlocked(
                            f"net mode blocks {position_side} new risk while {opposite_side} "
                            "exposure or working risk exists"
                        )

            pricing_price = normalized_limit if normalized_type == "limit" else normalized_reference
            if pricing_price is None:
                raise LedgerValidationError("order pricing is incomplete")
            required_margin = 0.0 if reduce_only else amount * pricing_price / float(leverage)
            if not reduce_only:
                balance = snapshot["balance"]
                available_balance = float(balance["availableBalance"])
                free_margin = available_balance - self._active_reserved_margin()
                if required_margin > free_margin + TOLERANCE:
                    raise RiskBlocked(
                        f"required margin {required_margin:.12g} exceeds free balance "
                        f"{max(free_margin, 0.0):.12g}"
                    )

            order_id = "order-" + digest_json(
                {"accountId": self.account_id, "clientOrderId": chosen_client_id}
            )[:24]
            order = {
                "orderId": order_id,
                "commandId": key,
                "commandDigest": command_digest,
                "clientOrderId": chosen_client_id,
                "accountId": self.account_id,
                "positionMode": self.position_mode,
                "strategyId": strategy,
                "ownerType": "strategy",
                "positionKey": _position_key(product, position_side, strategy, "strategy"),
                "symbol": product,
                "side": position_side,
                "quantity": _rounded(amount),
                "filledQuantity": 0.0,
                "orderType": normalized_type,
                "limitPrice": None if normalized_limit is None else _rounded(normalized_limit),
                "referencePrice": (
                    None if normalized_reference is None else _rounded(normalized_reference)
                ),
                "reduceOnly": reduce_only,
                "leverage": None if leverage is None else _rounded(float(leverage)),
                "requiredMargin": _rounded(required_margin),
                "reservedMargin": _rounded(required_margin),
                "reservedQuantity": _rounded(amount if reduce_only else 0.0),
                "status": "PENDING_SUBMIT",
                "createdAt": moment_iso,
                "updatedAt": moment_iso,
                "exchangeOrderId": None,
                "acknowledgedAt": None,
                "averageFillPrice": None,
                "openingFees": 0.0,
                "closingFees": 0.0,
                "fillIds": [],
                "cancelRequestedAt": None,
                "canceledAt": None,
                "rejectionReason": None,
                "metadata": command_details,
            }
            self._state["orders"][order_id] = order
            self._state["commands"][key] = {
                "commandId": key,
                "commandDigest": command_digest,
                "orderId": order_id,
                "submittedAt": moment_iso,
            }
            self._append_event(
                "order_submitted",
                moment_iso,
                {
                    "commandId": key,
                    "orderId": order_id,
                    "symbol": product,
                    "side": position_side,
                    "quantity": _rounded(amount),
                    "reduceOnly": reduce_only,
                    "reservedMargin": _rounded(required_margin),
                    "reservedQuantity": _rounded(amount if reduce_only else 0.0),
                },
            )
            result = copy.deepcopy(order)
            result["idempotentReplay"] = False
            return result

    def record_ack(
        self,
        command_id: str,
        *,
        ack_status: str,
        at: Any,
        exchange_order_id: str | None = None,
        message: str | None = None,
    ) -> dict[str, Any]:
        """Record an accepted, rejected, or ambiguous transport acknowledgement."""

        key = _identifier(command_id, "command_id")
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        normalized_status = str(ack_status).lower()
        if normalized_status == "unknown":
            normalized_status = "ambiguous"
        if normalized_status not in {"accepted", "rejected", "ambiguous"}:
            raise LedgerValidationError(
                "ack_status must be 'accepted', 'rejected', or 'ambiguous'"
            )
        exchange_key = (
            None
            if exchange_order_id is None
            else _identifier(exchange_order_id, "exchange_order_id")
        )
        note = None if message is None else _nonempty_text(message, "message")[:500]

        with self._mutation():
            order = self._order_by_command(key)
            if moment < parse_utc(order["createdAt"], "createdAt"):
                raise LedgerValidationError("ack timestamp predates order creation")
            if normalized_status == "accepted" and exchange_key is None:
                raise LedgerValidationError("accepted acknowledgements require exchange_order_id")
            if normalized_status == "accepted":
                self._duplicate_exchange_id(exchange_key, allowed_order_id=order["orderId"])
                if order["status"] == "REJECTED":
                    if order.get("exchangeOrderId") == exchange_key:
                        result = copy.deepcopy(order)
                        result["idempotentReplay"] = True
                        return result
                    raise LedgerConflict("rejected order received a contradictory acceptance")
                if order["status"] == "ABSENT":
                    if order.get("exchangeOrderId") == exchange_key:
                        result = copy.deepcopy(order)
                        result["idempotentReplay"] = True
                        return result
                    raise LedgerConflict("definitively absent order received an acceptance")
                prior_ack = order.get("acknowledgement") or {}
                if (
                    order.get("exchangeOrderId") is not None
                    and order["exchangeOrderId"] != exchange_key
                ):
                    raise LedgerConflict("order is already bound to another exchange_order_id")
                if (
                    prior_ack.get("status") == "accepted"
                    and prior_ack.get("exchangeOrderId") == exchange_key
                ):
                    result = copy.deepcopy(order)
                    result["idempotentReplay"] = True
                    return result
                if order.get("exchangeOrderId") is None:
                    order["exchangeOrderId"] = exchange_key
                order["acknowledgedAt"] = moment_iso
                order["acknowledgement"] = {
                    "status": "accepted",
                    "at": moment_iso,
                    "exchangeOrderId": exchange_key,
                    "message": note,
                }
                if order["status"] in {"PENDING_SUBMIT", "ACK_UNKNOWN"}:
                    order["status"] = "OPEN"
                order["updatedAt"] = moment_iso
                self._append_event(
                    "ack_accepted",
                    moment_iso,
                    {"commandId": key, "exchangeOrderId": exchange_key},
                )
                result = copy.deepcopy(order)
                result["idempotentReplay"] = False
                return result
            if normalized_status == "rejected":
                if order["filledQuantity"] > TOLERANCE:
                    raise LedgerConflict("partially or fully filled order cannot be rejected")
                if order["status"] in {"REJECTED", "CANCELED", "ABSENT"}:
                    if order["status"] == "REJECTED":
                        result = copy.deepcopy(order)
                        result["idempotentReplay"] = True
                        return result
                    raise LedgerConflict("terminal order received a rejection")
                if "REJECTED" not in ORDER_STATUS_TRANSITIONS.get(
                    order["status"], frozenset()
                ):
                    raise LedgerConflict(
                        f"{order['status']} order cannot transition to REJECTED"
                    )
                if exchange_key is not None:
                    self._duplicate_exchange_id(exchange_key, allowed_order_id=order["orderId"])
                    order["exchangeOrderId"] = exchange_key
                order["status"] = "REJECTED"
                order["rejectionReason"] = note
                order["reservedMargin"] = 0.0
                order["reservedQuantity"] = 0.0
                order["acknowledgedAt"] = moment_iso
                order["updatedAt"] = moment_iso
                order["acknowledgement"] = {
                    "status": "rejected",
                    "at": moment_iso,
                    "exchangeOrderId": exchange_key,
                    "message": note,
                }
                self._append_event(
                    "ack_rejected",
                    moment_iso,
                    {
                        "commandId": key,
                        "exchangeOrderId": exchange_key,
                        "message": note,
                    },
                )
                result = copy.deepcopy(order)
                result["idempotentReplay"] = False
                return result

            prior_ack = order.get("acknowledgement") or {}
            if prior_ack.get("status") == "ambiguous" and prior_ack.get("message") == note:
                result = copy.deepcopy(order)
                result["idempotentReplay"] = True
                return result
            if order["status"] not in {"PENDING_SUBMIT", "ACK_UNKNOWN"}:
                raise LedgerConflict(
                    f"cannot mark {order['status']} order acknowledgement ambiguous"
                )
            order["status"] = "ACK_UNKNOWN"
            order["updatedAt"] = moment_iso
            order["acknowledgement"] = {
                "status": "ambiguous",
                "at": moment_iso,
                "candidateExchangeOrderId": exchange_key,
                "message": note,
            }
            order["lookupAttempts"] = list(order.get("lookupAttempts", []))
            self._append_event(
                "ack_ambiguous",
                moment_iso,
                {
                    "commandId": key,
                    "candidateExchangeOrderId": exchange_key,
                    "message": note,
                    "reservationRetained": True,
                },
            )
            result = copy.deepcopy(order)
            result["idempotentReplay"] = False
            return result

    def resolve_lookup(
        self,
        command_id: str,
        *,
        lookup_status: str,
        at: Any,
        exchange_order_id: str | None = None,
        exchange_status: str | None = None,
        definitive: bool = True,
        message: str | None = None,
    ) -> dict[str, Any]:
        """Resolve an ambiguous acknowledgement from an offline lookup result."""

        key = _identifier(command_id, "command_id")
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        normalized = str(lookup_status).lower()
        if normalized in {"ambiguous", "unknown", "timeout", "indeterminate"}:
            normalized = "indeterminate"
        if normalized not in {"found", "not_found", "indeterminate"}:
            raise LedgerValidationError(
                "lookup_status must be 'found', 'not_found', or 'indeterminate'"
            )
        if not isinstance(definitive, bool):
            raise LedgerValidationError("definitive must be a boolean")
        exchange_key = (
            None
            if exchange_order_id is None
            else _identifier(exchange_order_id, "exchange_order_id")
        )
        note = None if message is None else _nonempty_text(message, "message")[:500]

        with self._mutation():
            order = self._order_by_command(key)
            if moment < parse_utc(order["createdAt"], "createdAt"):
                raise LedgerValidationError("lookup timestamp predates order creation")
            order["lookupAttempts"] = list(order.get("lookupAttempts", []))
            if normalized == "indeterminate":
                if order["status"] in TERMINAL_ORDER_STATUSES:
                    raise LedgerConflict("terminal order cannot receive another lookup")
                attempt = {
                    "status": "indeterminate",
                    "at": moment_iso,
                    "message": note,
                }
                order["lookupAttempts"].append(attempt)
                order["updatedAt"] = moment_iso
                self._append_event(
                    "lookup_indeterminate",
                    moment_iso,
                    {"commandId": key, "message": note, "reservationRetained": True},
                )
                result = copy.deepcopy(order)
                result["idempotentReplay"] = False
                return result
            if normalized == "not_found" and not definitive:
                if order["status"] in TERMINAL_ORDER_STATUSES:
                    raise LedgerConflict("terminal order cannot receive another lookup")
                attempt = {
                    "status": "not_found_inconclusive",
                    "at": moment_iso,
                    "message": note,
                }
                order["lookupAttempts"].append(attempt)
                order["updatedAt"] = moment_iso
                self._append_event(
                    "lookup_inconclusive",
                    moment_iso,
                    {"commandId": key, "message": note, "reservationRetained": True},
                )
                result = copy.deepcopy(order)
                result["idempotentReplay"] = False
                return result
            if normalized == "not_found":
                if order["status"] not in {"PENDING_SUBMIT", "ACK_UNKNOWN"}:
                    raise LedgerConflict(
                        "acknowledged order cannot be resolved as absent"
                    )
                recorded_quantity, fill_error = self._command_fill_summary(order)
                if (
                    order["filledQuantity"] > TOLERANCE
                    or recorded_quantity > TOLERANCE
                    or fill_error is not None
                ):
                    raise LedgerConflict(
                        "filled or inconsistent order cannot be resolved as absent"
                    )
                order["status"] = "ABSENT"
                order["absenceConfirmedAt"] = moment_iso
                order["reservedMargin"] = 0.0
                order["reservedQuantity"] = 0.0
                order["updatedAt"] = moment_iso
                order["lookupAttempts"].append(
                    {"status": "not_found", "definitive": True, "at": moment_iso}
                )
                self._append_event(
                    "lookup_not_found",
                    moment_iso,
                    {"commandId": key, "reservationReleased": True},
                )
                result = copy.deepcopy(order)
                result["idempotentReplay"] = False
                return result

            if exchange_key is None:
                raise LedgerValidationError("found lookups require exchange_order_id")
            normalized_exchange_status = str(exchange_status or "open").lower()
            status_map = {
                "open": "open",
                "live": "open",
                "new": "open",
                "partially_filled": "partially_filled",
                "cancel_pending": "cancel_pending",
                "filled": "filled",
                "canceled": "canceled",
                "cancelled": "canceled",
                "rejected": "rejected",
            }
            mapped = status_map.get(normalized_exchange_status)
            if mapped is None:
                raise LedgerValidationError("unsupported exchange_status in lookup result")
            target_status = {
                "open": "OPEN",
                "partially_filled": "PARTIALLY_FILLED",
                "cancel_pending": "CANCEL_PENDING",
                "filled": "FILLED",
                "canceled": "CANCELED",
                "rejected": "REJECTED",
            }[mapped]
            self._bind_exchange_order_id(order, exchange_key)
            transition_blockers, resolution, changed = (
                self._transition_order_from_exchange(
                    order,
                    target_status=target_status,
                    exchange_filled=float(order["filledQuantity"]),
                    observed_iso=moment_iso,
                    source="offline_lookup",
                )
            )
            if transition_blockers:
                raise LedgerConflict(
                    "lookup transition rejected: "
                    + ", ".join(sorted(transition_blockers))
                )
            if target_status == "REJECTED":
                order["rejectionReason"] = note or "offline_lookup"
            order["lookupAttempts"].append(
                {
                    "status": "found",
                    "exchangeStatus": mapped,
                    "exchangeOrderId": exchange_key,
                    "at": moment_iso,
                    "resolution": resolution,
                    "changed": changed,
                }
            )
            self._append_event(
                "lookup_found",
                moment_iso,
                {
                    "commandId": key,
                    "exchangeOrderId": exchange_key,
                    "exchangeStatus": mapped,
                    "orderStatus": order["status"],
                    "resolution": resolution,
                },
            )
            result = copy.deepcopy(order)
            result["idempotentReplay"] = False
            return result

    resolve_ambiguous_ack = resolve_lookup

    def _bind_exchange_order_id(self, order: dict[str, Any], exchange_order_id: str) -> None:
        self._duplicate_exchange_id(exchange_order_id, allowed_order_id=order["orderId"])
        current = order.get("exchangeOrderId")
        if current is not None and current != exchange_order_id:
            raise LedgerConflict("order is already bound to another exchange_order_id")
        order["exchangeOrderId"] = exchange_order_id

    def record_fill(
        self,
        command_id: str,
        *,
        fill_id: str,
        quantity: Any,
        price: Any,
        at: Any,
        fee: Any = 0.0,
        fee_kind: str | None = None,
        reference_price: Any = None,
        exchange_order_id: str | None = None,
        exchange_fill_id: str | None = None,
    ) -> dict[str, Any]:
        """Apply a local or partial fill once, preserving position ownership."""

        key = _identifier(command_id, "command_id")
        fill_key = _identifier(fill_id, "fill_id")
        amount = _finite_number(quantity, "quantity", positive=True)
        fill_price = _finite_number(price, "price", positive=True)
        fee_amount = _finite_number(fee, "fee")
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        reference = (
            None
            if reference_price is None
            else _finite_number(reference_price, "reference_price", positive=True)
        )
        exchange_key = (
            None
            if exchange_order_id is None
            else _identifier(exchange_order_id, "exchange_order_id")
        )
        exchange_fill_key = (
            None
            if exchange_fill_id is None
            else _identifier(exchange_fill_id, "exchange_fill_id")
        )

        with self._mutation():
            order = self._order_by_command(key)
            derived_fee_kind = "closing" if order["reduceOnly"] else "opening"
            if fee_kind is not None:
                normalized_fee_kind = _effect_text(fee_kind)
                expected_effect = "close" if order["reduceOnly"] else "open"
                if normalized_fee_kind != expected_effect:
                    raise LedgerValidationError(
                        "fee_kind conflicts with the order's opening or closing effect"
                    )
            fill_digest = digest_json(
                {
                    "commandId": key,
                    "quantity": _rounded(amount),
                    "price": _rounded(fill_price),
                    "fee": _rounded(fee_amount),
                    "feeKind": derived_fee_kind,
                    "referencePrice": None if reference is None else _rounded(reference),
                    "exchangeOrderId": exchange_key,
                    "exchangeFillId": exchange_fill_key,
                    "at": moment_iso,
                }
            )
            existing_fill = self._state["fills"].get(fill_key)
            if existing_fill is not None:
                if existing_fill["fillDigest"] != fill_digest:
                    raise IdempotencyConflict(
                        f"fill_id {fill_key!r} was reused with different fill content"
                    )
                result = copy.deepcopy(order)
                result["idempotentReplay"] = True
                return result
            self._require_not_backdated(moment, "fill")
            if fill_key in self._state["externalFills"]:
                raise IdempotencyConflict(f"fill_id {fill_key!r} belongs to an external fill")
            if exchange_fill_key is not None:
                for other_fill in self._state["fills"].values():
                    if other_fill.get("exchangeFillId") == exchange_fill_key:
                        raise IdempotencyConflict(
                            f"exchange_fill_id {exchange_fill_key!r} is already recorded"
                        )
                for other_fill in self._state["externalFills"].values():
                    if other_fill.get("exchangeFillId") == exchange_fill_key:
                        raise IdempotencyConflict(
                            f"exchange_fill_id {exchange_fill_key!r} belongs to an external fill"
                        )
            if order["status"] not in {
                "PENDING_SUBMIT",
                "ACK_UNKNOWN",
                "OPEN",
                "PARTIALLY_FILLED",
                "CANCEL_PENDING",
            }:
                raise LedgerConflict(f"cannot fill order in status {order['status']}")
            remaining = float(order["quantity"]) - float(order["filledQuantity"])
            if amount > remaining + TOLERANCE:
                raise LedgerConflict(
                    f"fill quantity {amount:.12g} exceeds remaining {remaining:.12g}"
                )
            if moment < parse_utc(order["createdAt"], "createdAt"):
                raise LedgerValidationError("fill timestamp predates order creation")
            if exchange_key is not None:
                self._bind_exchange_order_id(order, exchange_key)
            was_cancel_pending = order["status"] == "CANCEL_PENDING"
            if order["status"] in {"PENDING_SUBMIT", "ACK_UNKNOWN"}:
                order["acknowledgedAt"] = moment_iso
                order["ackSource"] = "fill_evidence"

            direction = _direction(order["side"])
            position_key = order["positionKey"]
            position = self._state["positions"].get(position_key)
            realized_gross = None
            net_conflict_blocker: str | None = None
            if order["reduceOnly"]:
                if position is None or float(position["quantity"]) + TOLERANCE < amount:
                    raise LedgerConflict("closing fill exceeds owned strategy position")
                average_entry = float(position["avgEntryPrice"])
                realized_gross = direction * (fill_price - average_entry) * amount
                new_quantity = float(position["quantity"]) - amount
                if new_quantity <= TOLERANCE:
                    del self._state["positions"][position_key]
                else:
                    position["quantity"] = _rounded(new_quantity)
                    position["updatedAt"] = moment_iso
            else:
                if self.position_mode == "net":
                    opposite_side = "short" if order["side"] == "long" else "long"
                    opposite_exposure = self._active_exposure(
                        order["symbol"],
                        opposite_side,
                    )
                    opposite_pending = self._active_opening_exposure(
                        order["symbol"],
                        opposite_side,
                        exclude_order_id=order["orderId"],
                    )
                    if (
                        opposite_exposure > TOLERANCE
                        or opposite_pending > TOLERANCE
                    ):
                        net_conflict_blocker = (
                            f"net_mode_opposite_opening_fill:{order['commandId']}:"
                            f"{order['side']}"
                        )
                if position is None:
                    position = {
                        "positionKey": position_key,
                        "symbol": order["symbol"],
                        "side": order["side"],
                        "ownerType": "strategy",
                        "strategyId": order["strategyId"],
                        "quantity": 0.0,
                        "avgEntryPrice": fill_price,
                        "markPrice": None,
                        "source": "local_fill",
                        "updatedAt": moment_iso,
                    }
                    self._state["positions"][position_key] = position
                previous_quantity = float(position["quantity"])
                new_quantity = previous_quantity + amount
                previous_average = float(position.get("avgEntryPrice") or fill_price)
                weighted_average = (
                    previous_quantity * previous_average + amount * fill_price
                ) / new_quantity
                position["quantity"] = _rounded(new_quantity)
                position["avgEntryPrice"] = _rounded(weighted_average)
                position["updatedAt"] = moment_iso
            self._state["positionRevision"] += 1
            if net_conflict_blocker is not None:
                self._latch_blocker_unlocked(net_conflict_blocker)

            released_margin = (
                float(order["reservedMargin"])
                if _close(remaining, amount)
                else float(order["reservedMargin"]) * amount / remaining
            )
            if released_margin > float(order["reservedMargin"]):
                released_margin = float(order["reservedMargin"])
            order["reservedMargin"] = _rounded(
                max(0.0, float(order["reservedMargin"]) - released_margin)
            )
            if order["reduceOnly"]:
                order["reservedQuantity"] = _rounded(
                    max(0.0, float(order["reservedQuantity"]) - amount)
                )

            previous_notional = float(order["filledQuantity"]) * (
                float(order["averageFillPrice"] or 0.0)
            )
            order["filledQuantity"] = _rounded(float(order["filledQuantity"]) + amount)
            total_notional = previous_notional + amount * fill_price
            order["averageFillPrice"] = _rounded(total_notional / order["filledQuantity"])
            if order["reduceOnly"]:
                order["closingFees"] = _rounded(float(order["closingFees"]) + fee_amount)
            else:
                order["openingFees"] = _rounded(float(order["openingFees"]) + fee_amount)
            order["fillIds"].append(fill_key)
            if _close(order["filledQuantity"], order["quantity"]):
                order["status"] = "FILLED"
            elif was_cancel_pending:
                order["status"] = "CANCEL_PENDING"
            else:
                order["status"] = "PARTIALLY_FILLED"
            if order["status"] == "FILLED":
                order["reservedMargin"] = 0.0
                order["reservedQuantity"] = 0.0
            order["updatedAt"] = moment_iso

            slippage_cost = None
            if reference is not None:
                if order["reduceOnly"]:
                    slippage_cost = direction * (reference - fill_price) * amount
                else:
                    slippage_cost = direction * (fill_price - reference) * amount

            fill = {
                "fillId": fill_key,
                "fillDigest": fill_digest,
                "commandId": key,
                "orderId": order["orderId"],
                "clientOrderId": order["clientOrderId"],
                "exchangeOrderId": order.get("exchangeOrderId"),
                "exchangeFillId": exchange_fill_key,
                "accountId": self.account_id,
                "positionMode": self.position_mode,
                "strategyId": order["strategyId"],
                "ownerType": "strategy",
                "symbol": order["symbol"],
                "side": order["side"],
                "positionEffect": "close" if order["reduceOnly"] else "open",
                "quantity": _rounded(amount),
                "price": _rounded(fill_price),
                "referencePrice": None if reference is None else _rounded(reference),
                "notional": _rounded(amount * fill_price),
                "fee": _rounded(fee_amount),
                "feeKind": derived_fee_kind,
                "realizedPnlGross": None if realized_gross is None else _rounded(realized_gross),
                "slippageCost": None if slippage_cost is None else _rounded(slippage_cost),
                "at": moment_iso,
            }
            self._state["fills"][fill_key] = fill
            self._append_event(
                "fill_recorded",
                moment_iso,
                {
                    "commandId": key,
                    "orderId": order["orderId"],
                    "fillId": fill_key,
                    "quantity": _rounded(amount),
                    "price": _rounded(fill_price),
                    "fee": _rounded(fee_amount),
                    "feeKind": derived_fee_kind,
                    "status": order["status"],
                    "positionRevision": self._state["positionRevision"],
                    "latchedBlocker": net_conflict_blocker,
                },
            )
            result = copy.deepcopy(order)
            result["idempotentReplay"] = False
            return result

    def request_cancel(
        self,
        command_id: str,
        *,
        at: Any,
        reason: str | None = None,
    ) -> dict[str, Any]:
        """Mark an acknowledged working order as cancel-pending."""

        key = _identifier(command_id, "command_id")
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        note = None if reason is None else _nonempty_text(reason, "reason")[:500]

        with self._mutation():
            order = self._order_by_command(key)
            if order["status"] == "CANCEL_PENDING":
                result = copy.deepcopy(order)
                result["idempotentReplay"] = True
                return result
            if order["status"] not in {"OPEN", "PARTIALLY_FILLED"}:
                raise LedgerConflict(
                    f"cannot request cancel for order in status {order['status']}"
                )
            if moment < parse_utc(order["updatedAt"], "updatedAt"):
                raise LedgerValidationError("cancel timestamp predates order state")
            order["status"] = "CANCEL_PENDING"
            order["cancelRequestedAt"] = moment_iso
            order["cancelReason"] = note
            order["updatedAt"] = moment_iso
            self._append_event(
                "cancel_requested",
                moment_iso,
                {
                    "commandId": key,
                    "orderId": order["orderId"],
                    "reason": note,
                    "reservationRetained": True,
                },
            )
            result = copy.deepcopy(order)
            result["idempotentReplay"] = False
            return result

    def record_cancel(
        self,
        command_id: str,
        *,
        cancel_status: str,
        canceled_quantity: Any,
        at: Any,
        reason: str | None = None,
    ) -> dict[str, Any]:
        """Finalize or reject a pending cancel and release remaining reservations.

        An ambiguous cancel acknowledgement must report zero canceled quantity and
        retains all remaining reservations until a definitive result arrives.
        """

        key = _identifier(command_id, "command_id")
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        normalized = str(cancel_status).lower()
        if normalized in {"cancelled", "success", "ok"}:
            normalized = "canceled"
        if normalized not in {"canceled", "rejected", "ambiguous"}:
            raise LedgerValidationError(
                "cancel_status must be 'canceled', 'rejected', or 'ambiguous'"
            )
        canceled_amount = _finite_number(
            canceled_quantity,
            "canceled_quantity",
            nonnegative=True,
        )
        note = None if reason is None else _nonempty_text(reason, "reason")[:500]

        with self._mutation():
            order = self._order_by_command(key)
            if moment < parse_utc(order["updatedAt"], "updatedAt"):
                raise LedgerValidationError("cancel result timestamp predates request")
            if order["status"] in TERMINAL_ORDER_STATUSES:
                prior = order.get("cancelResult") or {}
                if prior.get("status") == normalized and _close(
                    float(prior.get("canceledQuantity", 0.0)),
                    canceled_amount,
                ):
                    result = copy.deepcopy(order)
                    result["idempotentReplay"] = True
                    return result
                raise LedgerConflict("terminal order cannot receive another cancel result")
            if order["status"] != "CANCEL_PENDING":
                raise LedgerConflict("cancel must be requested before recording its result")
            remaining = float(order["quantity"]) - float(order["filledQuantity"])
            if normalized == "canceled":
                if not _close(canceled_amount, remaining):
                    raise LedgerValidationError(
                        "canceled_quantity must equal the unfilled remaining quantity"
                    )
                order["status"] = "CANCELED"
                order["canceledAt"] = moment_iso
                order["reservedMargin"] = 0.0
                order["reservedQuantity"] = 0.0
                order["cancelResult"] = {
                    "status": "canceled",
                    "canceledQuantity": _rounded(canceled_amount),
                    "at": moment_iso,
                    "reason": note,
                }
            elif normalized == "rejected":
                if canceled_amount != 0.0:
                    raise LedgerValidationError(
                        "rejected cancellation cannot report canceled quantity"
                    )
                order["status"] = (
                    "PARTIALLY_FILLED" if order["filledQuantity"] > TOLERANCE else "OPEN"
                )
                order["cancelResult"] = {
                    "status": "rejected",
                    "canceledQuantity": 0.0,
                    "at": moment_iso,
                    "reason": note,
                }
            else:
                if canceled_amount != 0.0:
                    raise LedgerValidationError(
                        "ambiguous cancellation must report canceled_quantity zero"
                    )
                order["cancelResult"] = {
                    "status": "ambiguous",
                    "canceledQuantity": 0.0,
                    "at": moment_iso,
                    "reason": note,
                }
            order["updatedAt"] = moment_iso
            self._append_event(
                "cancel_result",
                moment_iso,
                {
                    "commandId": key,
                    "status": normalized,
                    "canceledQuantity": _rounded(canceled_amount),
                    "orderStatus": order["status"],
                    "reservationReleased": normalized == "canceled",
                },
            )
            result = copy.deepcopy(order)
            result["idempotentReplay"] = False
            return result

    def record_external_fill(
        self,
        *,
        fill_id: str,
        symbol: str,
        side: str,
        quantity: Any,
        price: Any,
        at: Any,
        strategy_id: str = "external_unowned",
        ownership: str = "external",
        position_effect: str = "open",
        fee: Any = 0.0,
        reference_price: Any = None,
        exchange_order_id: str | None = None,
        exchange_fill_id: str | None = None,
    ) -> dict[str, Any]:
        """Record an external/manual fill under isolated, non-strategy ownership."""

        fill_key = _identifier(fill_id, "fill_id")
        owner_id = _identifier(strategy_id, "strategy_id")
        owner_type = _owner_type(owner_id, ownership)
        if owner_type != "external":
            raise LedgerValidationError(
                "external fills require external or unowned ownership"
            )
        product = _identifier(symbol, "symbol")
        position_side = _side_text(side)
        amount = _finite_number(quantity, "quantity", positive=True)
        fill_price = _finite_number(price, "price", positive=True)
        fee_amount = _finite_number(fee, "fee")
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        effect = _effect_text(position_effect)
        reference = (
            None
            if reference_price is None
            else _finite_number(reference_price, "reference_price", positive=True)
        )
        exchange_key = (
            None
            if exchange_order_id is None
            else _identifier(exchange_order_id, "exchange_order_id")
        )
        exchange_fill_key = (
            None
            if exchange_fill_id is None
            else _identifier(exchange_fill_id, "exchange_fill_id")
        )
        fill_digest = digest_json(
            {
                "symbol": product,
                "side": position_side,
                "strategyId": owner_id,
                "ownership": owner_type,
                "positionEffect": effect,
                "quantity": _rounded(amount),
                "price": _rounded(fill_price),
                "fee": _rounded(fee_amount),
                "referencePrice": None if reference is None else _rounded(reference),
                "exchangeOrderId": exchange_key,
                "exchangeFillId": exchange_fill_key,
                "at": moment_iso,
            }
        )

        blocked_reason: str | None = None
        result: dict[str, Any] | None = None
        with self._mutation():
            existing = self._state["externalFills"].get(fill_key)
            if existing is not None:
                if existing["fillDigest"] != fill_digest:
                    raise IdempotencyConflict(
                        f"fill_id {fill_key!r} was reused with different external fill content"
                    )
                result = copy.deepcopy(existing)
                result["idempotentReplay"] = True
                return result
            self._require_not_backdated(moment, "external fill")
            if fill_key in self._state["fills"]:
                raise IdempotencyConflict(f"fill_id {fill_key!r} belongs to a local order")
            if exchange_fill_key is not None:
                for other_fill in list(self._state["fills"].values()) + list(
                    self._state["externalFills"].values()
                ):
                    if other_fill.get("exchangeFillId") == exchange_fill_key:
                        raise IdempotencyConflict(
                            f"exchange_fill_id {exchange_fill_key!r} is already recorded"
                        )
            if exchange_key is not None:
                for local_order in self._state["orders"].values():
                    if local_order.get("exchangeOrderId") == exchange_key:
                        raise LedgerConflict(
                            "exchange_order_id belongs to a local order; use record_fill"
                        )
            direction = _direction(position_side)
            key = _position_key(product, position_side, owner_id, owner_type)
            position = self._state["positions"].get(key)
            realized_gross = None
            if effect == "open" and self.position_mode == "net":
                opposite_side = "short" if position_side == "long" else "long"
                opposite_exposure = self._active_exposure(product, opposite_side)
                opposite_pending = self._active_opening_exposure(
                    product,
                    opposite_side,
                )
                if (
                    opposite_exposure > TOLERANCE
                    or opposite_pending > TOLERANCE
                ):
                    blocked_reason = (
                        f"net_mode_external_fill_conflict:{fill_key}:{position_side}"
                    )
                    self._latch_blocker_unlocked(blocked_reason)
                    self._append_event(
                        "external_fill_blocked",
                        moment_iso,
                        {
                            "fillId": fill_key,
                            "symbol": product,
                            "side": position_side,
                            "blocker": blocked_reason,
                        },
                    )
            if blocked_reason is None:
                if effect == "close":
                    if position is None or float(position["quantity"]) + TOLERANCE < amount:
                        raise LedgerConflict(
                            "external closing fill exceeds owned position"
                        )
                    average_entry = float(position["avgEntryPrice"])
                    realized_gross = direction * (fill_price - average_entry) * amount
                    remaining_quantity = float(position["quantity"]) - amount
                    if remaining_quantity <= TOLERANCE:
                        del self._state["positions"][key]
                    else:
                        position["quantity"] = _rounded(remaining_quantity)
                        position["updatedAt"] = moment_iso
                else:
                    if position is None:
                        position = {
                            "positionKey": key,
                            "symbol": product,
                            "side": position_side,
                            "ownerType": owner_type,
                            "strategyId": owner_id,
                            "quantity": 0.0,
                            "avgEntryPrice": fill_price,
                            "markPrice": None,
                            "source": "external_fill",
                            "updatedAt": moment_iso,
                        }
                        self._state["positions"][key] = position
                    prior_quantity = float(position["quantity"])
                    new_quantity = prior_quantity + amount
                    prior_average = float(position.get("avgEntryPrice") or fill_price)
                    weighted_average = (
                        prior_quantity * prior_average + amount * fill_price
                    ) / new_quantity
                    position["quantity"] = _rounded(new_quantity)
                    position["avgEntryPrice"] = _rounded(weighted_average)
                    position["updatedAt"] = moment_iso
                self._state["positionRevision"] += 1

                slippage_cost = None
                if reference is not None:
                    if effect == "close":
                        slippage_cost = direction * (reference - fill_price) * amount
                    else:
                        slippage_cost = direction * (fill_price - reference) * amount
                fill = {
                    "fillId": fill_key,
                    "fillDigest": fill_digest,
                    "accountId": self.account_id,
                    "positionMode": self.position_mode,
                    "strategyId": owner_id,
                    "ownerType": owner_type,
                    "symbol": product,
                    "side": position_side,
                    "positionEffect": effect,
                    "quantity": _rounded(amount),
                    "price": _rounded(fill_price),
                    "referencePrice": None if reference is None else _rounded(reference),
                    "notional": _rounded(amount * fill_price),
                    "fee": _rounded(fee_amount),
                    "feeKind": "closing" if effect == "close" else "opening",
                    "realizedPnlGross": (
                        None if realized_gross is None else _rounded(realized_gross)
                    ),
                    "slippageCost": (
                        None if slippage_cost is None else _rounded(slippage_cost)
                    ),
                    "exchangeOrderId": exchange_key,
                    "exchangeFillId": exchange_fill_key,
                    "at": moment_iso,
                }
                self._state["externalFills"][fill_key] = fill
                self._append_event(
                    "external_fill_recorded",
                    moment_iso,
                    {
                        "fillId": fill_key,
                        "symbol": product,
                        "side": position_side,
                        "strategyId": owner_id,
                        "ownerType": owner_type,
                        "quantity": _rounded(amount),
                        "price": _rounded(fill_price),
                        "positionRevision": self._state["positionRevision"],
                    },
                )
                result = copy.deepcopy(fill)
                result["idempotentReplay"] = False
        if blocked_reason is not None:
            raise RiskBlocked(blocked_reason)
        if result is None:
            raise LedgerConflict("external fill transaction produced no result")
        return result

    def _latest_activity_time(self) -> dt.datetime | None:
        times: list[dt.datetime] = []
        for event in self._state["events"]:
            event_time = event.get("at")
            if isinstance(event_time, str) and event_time:
                times.append(parse_utc(event_time, "event at"))
        for order in self._state["orders"].values():
            times.append(parse_utc(order["createdAt"], "createdAt"))
            if order.get("updatedAt"):
                times.append(parse_utc(order["updatedAt"], "updatedAt"))
        for fill in list(self._state["fills"].values()) + list(
            self._state["externalFills"].values()
        ):
            times.append(parse_utc(fill["at"], "fill timestamp"))
        return max(times) if times else None

    def _require_not_backdated(self, moment: dt.datetime, label: str) -> None:
        latest = self._latest_activity_time()
        if latest is not None and moment < latest:
            raise LedgerValidationError(
                f"{label} timestamp {iso_utc(moment)} predates account-wide "
                f"latest activity {iso_utc(latest)}"
            )

    def ingest_exchange_snapshot(
        self,
        snapshot: Mapping[str, Any],
        *,
        source_timestamp: Any | None = None,
        observed_at: Any | None = None,
        raw_bytes: bytes | None = None,
    ) -> dict[str, Any]:
        """Validate and reconcile one revision-bound local exchange snapshot.

        ``ledgerRevision`` must equal the current ledger revision. The snapshot
        age is bounded by ``max_snapshot_age_ms`` and position-changing local
        events require a newer reconciliation before new risk is enabled.
        """

        if not isinstance(snapshot, Mapping):
            raise LedgerValidationError("snapshot must be an object")
        copied = _json_copy(dict(snapshot), "snapshot")
        if copied.get("accountId") != self.account_id:
            raise LedgerValidationError("snapshot accountId does not match ledger account")
        if _position_mode(copied.get("positionMode")) != self.position_mode:
            raise LedgerValidationError("snapshot positionMode does not match ledger")
        payload_revision = copied.get("ledgerRevision")
        if (
            payload_revision is None
            or isinstance(payload_revision, bool)
            or not isinstance(payload_revision, int)
            or payload_revision < 0
        ):
            raise LedgerValidationError(
                "snapshot requires a nonnegative integer ledgerRevision"
            )
        payload_event_head = copied.get("ledgerEventHead")
        if payload_event_head is not None and not isinstance(payload_event_head, str):
            raise LedgerValidationError("snapshot ledgerEventHead must be text")
        payload_time = copied.get("sourceTimestamp")
        if source_timestamp is not None and payload_time is not None:
            if parse_utc(source_timestamp, "source_timestamp") != parse_utc(
                payload_time, "snapshot sourceTimestamp"
            ):
                raise LedgerValidationError("snapshot source timestamps disagree")
        selected_source_time = source_timestamp if source_timestamp is not None else payload_time
        if selected_source_time is None:
            raise LedgerValidationError("snapshot requires a source timestamp")
        source_moment = parse_utc(selected_source_time, "source_timestamp")
        source_iso = iso_utc(source_moment)
        observed_moment = (
            source_moment
            if observed_at is None
            else parse_utc(observed_at, "observed_at")
        )
        if observed_moment < source_moment:
            raise LedgerValidationError("observed_at predates source_timestamp")
        observed_iso = iso_utc(observed_moment)
        binding_payload = dict(copied)
        binding_payload["effectiveSourceTimestamp"] = source_iso
        binding_payload["effectiveObservedAt"] = observed_iso
        payload_digest = digest_json(binding_payload)
        raw_digest = digest_bytes(raw_bytes) if raw_bytes is not None else payload_digest

        complete_input = copied.get("complete", {})
        if not isinstance(complete_input, Mapping):
            raise LedgerValidationError("snapshot complete must be an object")
        complete = {}
        for component in ("balance", "positions", "leverage", "orders"):
            value = complete_input.get(component, False)
            if not isinstance(value, bool):
                raise LedgerValidationError(
                    f"snapshot complete.{component} must be a boolean"
                )
            complete[component] = value

        raw_balance = copied.get("balance")
        if raw_balance is not None and not isinstance(raw_balance, Mapping):
            raise LedgerValidationError("snapshot balance must be an object")
        balance: dict[str, Any] | None = None
        if raw_balance is not None:
            required_balance = (
                "currency",
                "totalEquity",
                "availableBalance",
                "marginUsed",
            )
            if complete["balance"] and any(raw_balance.get(key) is None for key in required_balance):
                raise LedgerValidationError("complete balance snapshot is missing fields")
            balance = {}
            currency = raw_balance.get("currency")
            if currency is not None:
                balance["currency"] = _identifier(currency, "balance.currency")
            else:
                balance["currency"] = None
            for key in ("totalEquity", "availableBalance", "marginUsed"):
                value = raw_balance.get(key)
                balance[key] = (
                    None
                    if value is None
                    else _rounded(_finite_number(value, f"balance.{key}"))
                )
        elif complete["balance"]:
            raise LedgerValidationError("complete balance snapshot is missing")

        raw_leverages = copied.get("leverages")
        if raw_leverages is not None and not isinstance(raw_leverages, Mapping):
            raise LedgerValidationError("snapshot leverages must be an object")
        leverages: dict[str, float] = {}
        if raw_leverages is not None:
            for symbol_key, value in raw_leverages.items():
                product = _identifier(symbol_key, "leverage symbol")
                leverages[product] = _rounded(
                    _finite_number(value, f"leverage.{product}", positive=True)
                )
        elif complete["leverage"]:
            raise LedgerValidationError("complete leverage snapshot is missing")

        raw_positions = copied.get("positions")
        if complete["positions"] and raw_positions is None:
            raise LedgerValidationError("complete position snapshot is missing")
        if raw_positions is not None and not isinstance(raw_positions, list):
            raise LedgerValidationError("snapshot positions must be an array")
        snapshot_positions = []
        seen_position_keys: set[str] = set()
        for index, item in enumerate(raw_positions or []):
            if not isinstance(item, Mapping):
                raise LedgerValidationError(f"snapshot position {index} must be an object")
            product = _identifier(item.get("symbol"), "position.symbol")
            position_side = _side_text(item.get("side"))
            position_quantity = _finite_number(
                item.get("quantity"),
                "position.quantity",
                positive=True,
            )
            average_entry = _finite_number(
                item.get("avgEntryPrice"),
                "position.avgEntryPrice",
                positive=True,
            )
            mark_price = _finite_number(
                item.get("markPrice"),
                "position.markPrice",
                positive=True,
            )
            strategy_value = item.get("strategyId")
            owner_value = item.get("owner")
            ownership_value = item.get("ownership")
            if strategy_value is not None:
                owner_id = _identifier(strategy_value, "position.strategyId")
                owner_type = _owner_type(owner_id, ownership_value)
            elif owner_value is not None:
                owner_text = _nonempty_text(owner_value, "position.owner")
                if owner_text.startswith("strategy:"):
                    owner_id = owner_text.split(":", 1)[1]
                    owner_type = "strategy"
                else:
                    owner_id = owner_text
                    owner_type = _owner_type(owner_text, ownership_value)
            else:
                owner_id = None
                owner_type = None
            explicit_key = (
                _position_key(product, position_side, owner_id, owner_type)
                if owner_id is not None and owner_type is not None
                else None
            )
            if explicit_key is not None and explicit_key in seen_position_keys:
                raise LedgerValidationError("snapshot contains a duplicate owned position")
            if explicit_key is not None:
                seen_position_keys.add(explicit_key)
            margin_value = item.get("marginUsed")
            snapshot_positions.append(
                {
                    "symbol": product,
                    "side": position_side,
                    "quantity": _rounded(position_quantity),
                    "avgEntryPrice": _rounded(average_entry),
                    "markPrice": _rounded(mark_price),
                    "strategyId": owner_id,
                    "ownerType": owner_type,
                    "explicitOwner": explicit_key is not None,
                    "marginUsed": (
                        None
                        if margin_value is None
                        else _rounded(_finite_number(margin_value, "position.marginUsed"))
                    ),
                }
            )

        raw_orders = copied.get("orders", [])
        if raw_orders is None:
            raw_orders = []
        if not isinstance(raw_orders, list):
            raise LedgerValidationError("snapshot orders must be an array")
        snapshot_orders = []
        seen_snapshot_orders: set[tuple[str, str]] = set()
        for index, item in enumerate(raw_orders):
            if not isinstance(item, Mapping):
                raise LedgerValidationError(f"snapshot order {index} must be an object")
            client_value = item.get("clientOrderId", item.get("clientOrderID"))
            command_value = item.get("commandId")
            exchange_value = item.get("exchangeOrderId", item.get("orderId"))
            client_key = (
                None
                if client_value is None
                else _identifier(client_value, "order.clientOrderId")
            )
            command_key = (
                None
                if command_value is None
                else _identifier(command_value, "order.commandId")
            )
            exchange_key = (
                None
                if exchange_value is None
                else _identifier(exchange_value, "order.exchangeOrderId")
            )
            if client_key is None and command_key is None and exchange_key is None:
                raise LedgerValidationError("snapshot order requires an identity")
            for identity_kind, identity_value in (
                ("exchange", exchange_key),
                ("client", client_key),
                ("command", command_key),
            ):
                if identity_value is None:
                    continue
                identity = (identity_kind, identity_value)
                if identity in seen_snapshot_orders:
                    raise LedgerValidationError(
                        f"snapshot contains duplicate order identity: {identity_value}"
                    )
                seen_snapshot_orders.add(identity)
            order_status = str(item.get("status", "")).lower()
            filled_quantity = item.get("filledQuantity", item.get("filledQty", 0.0))
            order_symbol_value = item.get("symbol")
            order_symbol = (
                None
                if order_symbol_value is None
                else _identifier(order_symbol_value, "order.symbol")
            )
            snapshot_orders.append(
                {
                    "clientOrderId": client_key,
                    "commandId": command_key,
                    "exchangeOrderId": exchange_key,
                    "symbol": order_symbol,
                    "status": order_status,
                    "filledQuantity": _rounded(
                        _finite_number(
                            filled_quantity,
                            "order.filledQuantity",
                            nonnegative=True,
                        )
                    ),
                }
            )

        with self._mutation():
            bound_ledger_revision = int(self._state["sequence"])
            bound_event_head = str(self._state["eventHead"])
            existing_report = self._state["snapshots"].get(payload_digest)
            if (
                existing_report is not None
                and bound_ledger_revision == existing_report.get("ledgerRevision")
                and bound_event_head
                == existing_report.get("ledgerEventHeadAfterReconciliation")
                and payload_revision == existing_report.get("boundLedgerRevision")
            ):
                result = copy.deepcopy(existing_report)
                result["idempotentReplay"] = True
                return result
            if payload_revision != bound_ledger_revision:
                raise LedgerValidationError(
                    f"snapshot ledgerRevision {payload_revision} does not match "
                    f"current ledger revision {bound_ledger_revision}"
                )
            if (
                payload_event_head is not None
                and payload_event_head != bound_event_head
            ):
                raise LedgerValidationError("snapshot ledgerEventHead is stale")
            latest_digest = self._state["latestSnapshotDigest"]
            if latest_digest is not None:
                prior_report = self._state["snapshots"][latest_digest]
                prior_source = parse_utc(prior_report["sourceTimestamp"], "prior sourceTimestamp")
                if source_moment < prior_source:
                    raise LedgerValidationError("snapshot source timestamp is stale")
                if source_moment == prior_source and payload_digest != latest_digest:
                    raise LedgerValidationError(
                        "distinct snapshots cannot share one source timestamp"
                    )
            latest_activity = self._latest_activity_time()
            if latest_activity is not None and source_moment < latest_activity:
                raise LedgerValidationError(
                    "snapshot source timestamp predates local ledger activity"
                )

            blockers: set[str] = set()
            for component in REQUIRED_SNAPSHOT_COMPONENTS:
                if not complete[component]:
                    blockers.add(f"snapshot_incomplete:{component}")
            snapshot_age_ms = (
                observed_moment - source_moment
            ).total_seconds() * 1000.0
            if snapshot_age_ms > self.max_snapshot_age_ms:
                blockers.add(
                    f"snapshot_source_stale_ms:{_rounded(snapshot_age_ms)}"
                )
            if balance is not None:
                if any(
                    balance.get(key) is not None and float(balance[key]) < 0
                    for key in ("availableBalance", "marginUsed")
                ):
                    blockers.add("snapshot_negative_available_or_margin")
                if balance.get("totalEquity") is not None and float(
                    balance["totalEquity"]
                ) < 0:
                    blockers.add("snapshot_negative_total_equity")

            leverage_changes = []
            exposed_products = {
                position["symbol"]
                for position in self._state["positions"].values()
                if float(position.get("quantity") or 0.0) > TOLERANCE
            }
            exposed_products.update(
                order["symbol"]
                for order in self._state["orders"].values()
                if order["status"] in ACTIVE_ORDER_STATUSES
            )
            exposed_products.update(
                position["symbol"] for position in snapshot_positions
            )
            terminal_exchange_statuses = {
                "filled",
                "canceled",
                "cancelled",
                "rejected",
            }
            unscoped_snapshot_order_active = False
            for item in snapshot_orders:
                has_fills = float(item["filledQuantity"]) > TOLERANCE
                if item["status"] in terminal_exchange_statuses and not has_fills:
                    continue
                if item["symbol"] is None:
                    unscoped_snapshot_order_active = True
                else:
                    exposed_products.add(item["symbol"])
            exposure_snapshot_complete = complete["positions"] and complete["orders"]
            leverage_manual_review_required = False
            prior_leverages = self._state.get("knownLeverages", {})
            if complete["leverage"]:
                updated_leverages = dict(prior_leverages)
                for product, leverage in leverages.items():
                    prior = prior_leverages.get(product)
                    if prior is not None and not _close(float(prior), leverage):
                        leverage_changes.append(
                            {"symbol": product, "from": prior, "to": leverage}
                        )
                        if (
                            product in exposed_products
                            or unscoped_snapshot_order_active
                            or not exposure_snapshot_complete
                        ):
                            blocker = f"leverage_changed_with_exposure:{product}"
                            blockers.add(blocker)
                            self._latch_blocker_unlocked(blocker)
                            leverage_manual_review_required = True
                            continue
                    updated_leverages[product] = leverage
                self._state["knownLeverages"] = updated_leverages

            position_differences = []
            imported_external = []
            explicit_exchange_positions = [
                item for item in snapshot_positions if item["explicitOwner"]
            ]
            explicit_pairs = {
                (item["symbol"], item["side"]) for item in explicit_exchange_positions
            }
            mixed_position_snapshot = any(
                (item["symbol"], item["side"]) in explicit_pairs
                for item in snapshot_positions
                if not item["explicitOwner"]
            )
            if mixed_position_snapshot:
                blockers.add("mixed_owned_and_aggregate_position_snapshot")
            reconcile_positions = complete["positions"] and not mixed_position_snapshot
            aggregate_exchange_positions: dict[tuple[str, str], dict[str, Any]] = {}
            for item in snapshot_positions:
                if item["explicitOwner"]:
                    continue
                aggregate_key = (item["symbol"], item["side"])
                if aggregate_key in aggregate_exchange_positions:
                    blockers.add(
                        f"duplicate_aggregate_position:{item['symbol']}:{item['side']}"
                    )
                    continue
                aggregate_exchange_positions[aggregate_key] = item

            explicit_to_reconcile = (
                explicit_exchange_positions if reconcile_positions else []
            )
            for item in explicit_to_reconcile:
                key = _position_key(
                    item["symbol"],
                    item["side"],
                    item["strategyId"],
                    item["ownerType"],
                )
                local_position = self._state["positions"].get(key)
                local_quantity = (
                    0.0 if local_position is None else float(local_position["quantity"])
                )
                difference = item["quantity"] - local_quantity
                position_differences.append(
                    {
                        "symbol": item["symbol"],
                        "side": item["side"],
                        "strategyId": item["strategyId"],
                        "ownerType": item["ownerType"],
                        "localQuantity": _rounded(local_quantity),
                        "exchangeQuantity": item["quantity"],
                        "difference": _rounded(difference),
                        "resolution": "matched",
                    }
                )
                if abs(difference) <= TOLERANCE:
                    if local_position is not None:
                        local_position["markPrice"] = item["markPrice"]
                        local_position.setdefault("marginUsed", item["marginUsed"])
                    continue
                if difference < 0:
                    position_differences[-1]["resolution"] = "unexplained_shortage"
                    blockers.add(
                        f"position_shortage:{item['symbol']}:{item['side']}:{item['strategyId']}"
                    )
                elif item["ownerType"] == "external":
                    position_differences[-1]["resolution"] = "imported_external_surplus"
                    new_position = {
                        "positionKey": key,
                        "symbol": item["symbol"],
                        "side": item["side"],
                        "ownerType": "external",
                        "strategyId": item["strategyId"],
                        "quantity": _rounded(item["quantity"]),
                        "avgEntryPrice": item["avgEntryPrice"],
                        "markPrice": item["markPrice"],
                        "marginUsed": item["marginUsed"],
                        "source": "exchange_snapshot",
                        "updatedAt": source_iso,
                    }
                    self._state["positions"][key] = new_position
                    imported_external.append(copy.deepcopy(new_position))
                else:
                    position_differences[-1]["resolution"] = "unexplained_strategy_surplus"
                    blockers.add(
                        f"strategy_position_surplus:{item['symbol']}:{item['side']}:{item['strategyId']}"
                    )

            aggregates_to_reconcile = (
                aggregate_exchange_positions if reconcile_positions else {}
            )
            for aggregate_key, item in aggregates_to_reconcile.items():
                local_rows = [
                    position
                    for position in self._state["positions"].values()
                    if position["symbol"] == item["symbol"]
                    and position["side"] == item["side"]
                ]
                local_quantity = math.fsum(
                    float(position["quantity"]) for position in local_rows
                )
                difference = item["quantity"] - local_quantity
                resolution = "matched"
                if abs(difference) <= TOLERANCE:
                    for position in local_rows:
                        position["markPrice"] = item["markPrice"]
                        position.setdefault("marginUsed", item["marginUsed"])
                elif difference > 0:
                    resolution = "imported_external_unowned_surplus"
                    local_notional = math.fsum(
                        float(position["quantity"])
                        * float(position["avgEntryPrice"])
                        for position in local_rows
                    )
                    derived_average = (
                        (item["quantity"] * item["avgEntryPrice"] - local_notional)
                        / difference
                    )
                    if derived_average <= 0:
                        derived_average = item["avgEntryPrice"]
                    owner_id = "external_unowned"
                    new_key = _position_key(
                        item["symbol"], item["side"], owner_id, "external"
                    )
                    new_position = {
                        "positionKey": new_key,
                        "symbol": item["symbol"],
                        "side": item["side"],
                        "ownerType": "external",
                        "strategyId": owner_id,
                        "quantity": _rounded(difference),
                        "avgEntryPrice": _rounded(derived_average),
                        "markPrice": item["markPrice"],
                        "marginUsed": item["marginUsed"] if not local_rows else None,
                        "source": "exchange_snapshot",
                        "updatedAt": source_iso,
                    }
                    self._state["positions"][new_key] = new_position
                    imported_external.append(copy.deepcopy(new_position))
                else:
                    resolution = "unexplained_shortage"
                    blockers.add(
                        f"position_shortage:{item['symbol']}:{item['side']}:aggregate"
                    )
                position_differences.append(
                    {
                        "symbol": item["symbol"],
                        "side": item["side"],
                        "strategyId": None,
                        "ownerType": None,
                        "localQuantity": _rounded(local_quantity),
                        "exchangeQuantity": item["quantity"],
                        "difference": _rounded(difference),
                        "resolution": resolution,
                    }
                )

            covered_explicit_keys = {
                _position_key(
                    item["symbol"],
                    item["side"],
                    item["strategyId"],
                    item["ownerType"],
                )
                for item in explicit_exchange_positions
            }
            local_positions_to_cover = (
                list(self._state["positions"].items()) if reconcile_positions else []
            )
            for position_key, local_position in local_positions_to_cover:
                if position_key in covered_explicit_keys:
                    continue
                pair = (local_position["symbol"], local_position["side"])
                if pair in aggregate_exchange_positions:
                    continue
                local_quantity = float(local_position["quantity"])
                blockers.add(
                    f"position_shortage:{pair[0]}:{pair[1]}:{local_position['strategyId']}"
                )
                position_differences.append(
                    {
                        "symbol": pair[0],
                        "side": pair[1],
                        "strategyId": local_position["strategyId"],
                        "ownerType": local_position["ownerType"],
                        "localQuantity": _rounded(local_quantity),
                        "exchangeQuantity": 0.0,
                        "difference": _rounded(-local_quantity),
                        "resolution": "unexplained_shortage",
                    }
                )

            if self.position_mode == "net":
                net_long = self._active_exposure(None, "long")
                net_short = self._active_exposure(None, "short")
                if net_long > TOLERANCE and net_short > TOLERANCE:
                    blocker = "net_mode_snapshot_contains_two_sides"
                    blockers.add(blocker)
                    self._latch_blocker_unlocked(blocker)
            if imported_external:
                self._state["positionRevision"] += 1

            order_differences = []
            active_exchange_statuses = {
                "pending_submit",
                "ack_unknown",
                "open",
                "live",
                "new",
                "partially_filled",
                "cancel_pending",
            }
            exchange_status_map = {
                "open": "OPEN",
                "live": "OPEN",
                "new": "OPEN",
                "partially_filled": "PARTIALLY_FILLED",
                "cancel_pending": "CANCEL_PENDING",
                "filled": "FILLED",
                "canceled": "CANCELED",
                "cancelled": "CANCELED",
                "rejected": "REJECTED",
                "pending_submit": "PENDING_SUBMIT",
                "ack_unknown": "ACK_UNKNOWN",
            }
            exchange_bindings: dict[str, str] = {}
            for local_order in self._state["orders"].values():
                if local_order.get("exchangeOrderId"):
                    exchange_bindings[local_order["exchangeOrderId"]] = local_order["orderId"]
            matched_local_order_ids: set[str] = set()
            orders_to_reconcile = snapshot_orders if complete["orders"] else []
            for item in orders_to_reconcile:
                candidate_ids: set[str] = set()
                if item["commandId"] is not None:
                    command = self._state["commands"].get(item["commandId"])
                    if command is not None:
                        candidate_ids.add(command["orderId"])
                if item["clientOrderId"] is not None:
                    for local_order in self._state["orders"].values():
                        if local_order["clientOrderId"] == item["clientOrderId"]:
                            candidate_ids.add(local_order["orderId"])
                if item["exchangeOrderId"] is not None:
                    bound_order = exchange_bindings.get(item["exchangeOrderId"])
                    if bound_order is not None:
                        candidate_ids.add(bound_order)
                if len(candidate_ids) > 1:
                    blockers.add("ambiguous_snapshot_order_match")
                    order_differences.append(
                        {
                            "exchangeOrderId": item["exchangeOrderId"],
                            "resolution": "ambiguous",
                        }
                    )
                    continue
                if not candidate_ids:
                    if item["status"] in active_exchange_statuses or item[
                        "status"
                    ] not in exchange_status_map:
                        order_identity = (
                            item["exchangeOrderId"] or item["clientOrderId"]
                        )
                        blocker = f"untracked_exchange_order:{order_identity}"
                        blockers.add(blocker)
                        self._latch_blocker_unlocked(blocker)
                        order_differences.append(
                            {
                                "exchangeOrderId": item["exchangeOrderId"],
                                "clientOrderId": item["clientOrderId"],
                                "resolution": "untracked_working_order",
                            }
                        )
                    continue
                local_order = self._state["orders"][next(iter(candidate_ids))]
                matched_local_order_ids.add(local_order["orderId"])
                if item["exchangeOrderId"] is not None:
                    owner_order = exchange_bindings.get(item["exchangeOrderId"])
                    if owner_order is not None and owner_order != local_order["orderId"]:
                        blockers.add("duplicate_exchange_order_identity")
                        self._latch_blocker_unlocked(
                            "duplicate_exchange_order_identity"
                        )
                        order_differences.append(
                            {
                                "exchangeOrderId": item["exchangeOrderId"],
                                "resolution": "duplicate_identity",
                            }
                        )
                        continue
                    if local_order.get("exchangeOrderId") not in {
                        None,
                        item["exchangeOrderId"],
                    }:
                        blockers.add("conflicting_local_exchange_identity")
                        continue
                    if local_order.get("exchangeOrderId") is None:
                        local_order["exchangeOrderId"] = item["exchangeOrderId"]
                        exchange_bindings[item["exchangeOrderId"]] = local_order["orderId"]
                mapped_status = exchange_status_map.get(item["status"])
                if mapped_status is None:
                    blockers.add(f"unknown_exchange_order_status:{item['status']}")
                    order_differences.append(
                        {
                            "commandId": local_order["commandId"],
                            "resolution": "unknown_status",
                            "exchangeStatus": item["status"],
                        }
                    )
                    continue
                transition_blockers, resolution, changed = (
                    self._transition_order_from_exchange(
                        local_order,
                        target_status=mapped_status,
                        exchange_filled=float(item["filledQuantity"]),
                        observed_iso=observed_iso,
                        source="snapshot_reconciliation",
                    )
                )
                for blocker in transition_blockers:
                    blockers.add(blocker)
                order_differences.append(
                    {
                        "commandId": local_order["commandId"],
                        "exchangeOrderId": local_order.get("exchangeOrderId"),
                        "resolution": resolution,
                        "exchangeStatus": mapped_status,
                        "localStatus": local_order["status"],
                        "changed": changed,
                        "transitionBlockers": sorted(transition_blockers),
                    }
                )
            if complete["orders"]:
                for local_order in self._state["orders"].values():
                    if local_order["status"] not in ACTIVE_ORDER_STATUSES:
                        continue
                    if local_order["status"] == "PENDING_SUBMIT":
                        continue
                    if local_order["orderId"] not in matched_local_order_ids:
                        blockers.add(
                            f"active_order_missing_from_complete_snapshot:"
                            f"{local_order['commandId']}"
                        )
            if self.position_mode == "net":
                for local_order in self._state["orders"].values():
                    if local_order["status"] not in ACTIVE_ORDER_STATUSES:
                        continue
                    if local_order["reduceOnly"]:
                        continue
                    opposite_side = (
                        "short" if local_order["side"] == "long" else "long"
                    )
                    if (
                        self._active_exposure(local_order["symbol"], opposite_side)
                        > TOLERANCE
                    ):
                        blocker = (
                            f"net_mode_opposite_exposure_and_order:"
                            f"{local_order['commandId']}:{local_order['side']}"
                        )
                        blockers.add(blocker)
                        self._latch_blocker_unlocked(blocker)

            reconciled_position_revision = (
                int(self._state["positionRevision"]) if reconcile_positions else None
            )
            report = {
                "snapshotDigest": payload_digest,
                "rawDigest": raw_digest,
                "sourceTimestamp": source_iso,
                "observedAt": observed_iso,
                "snapshotAgeMs": _rounded(snapshot_age_ms),
                "boundLedgerRevision": bound_ledger_revision,
                "ledgerRevision": bound_ledger_revision + 1,
                "ledgerEventHeadAtCapture": bound_event_head,
                "ledgerEventHeadAfterReconciliation": None,
                "latestActivityAt": (
                    None if latest_activity is None else iso_utc(latest_activity)
                ),
                "reconciledPositionRevision": reconciled_position_revision,
                "complete": complete,
                "balance": copy.deepcopy(balance),
                "leverages": copy.deepcopy(leverages),
                "leverageChanges": leverage_changes,
                "leverageManualReviewRequired": leverage_manual_review_required,
                "positionDifferences": position_differences,
                "importedExternalPositions": imported_external,
                "orderDifferences": order_differences,
                "blockers": sorted(blockers),
                "manualBlockers": sorted(self._state["latchedRiskBlockers"]),
                "reconciled": not blockers and not self._state["latchedRiskBlockers"],
                "idempotentReplay": False,
            }
            self._append_event(
                "exchange_snapshot_ingested",
                observed_iso,
                {
                    "snapshotDigest": payload_digest,
                    "rawDigest": raw_digest,
                    "sourceTimestamp": source_iso,
                    "complete": complete,
                    "blockers": sorted(blockers),
                    "manualBlockers": sorted(self._state["latchedRiskBlockers"]),
                    "boundLedgerRevision": bound_ledger_revision,
                    "ledgerRevision": self._state["sequence"],
                    "positionRevision": reconciled_position_revision,
                    "importedExternalCount": len(imported_external),
                },
            )
            report["ledgerEventHeadAfterReconciliation"] = self._state["eventHead"]
            self._state["snapshots"][payload_digest] = report
            self._state["latestSnapshotDigest"] = payload_digest
            self._state["reconciliation"] = report
            self._state["riskBlockers"] = sorted(blockers)
            return copy.deepcopy(report)

    reconcile_exchange_snapshot = ingest_exchange_snapshot

    def clear_manual_risk_blocker(
        self,
        blocker: str,
        *,
        at: Any,
        note: str,
    ) -> dict[str, Any]:
        """Clear one latched anomaly after an explicit manual review."""

        blocker_text = _nonempty_text(blocker, "blocker")
        review_note = _nonempty_text(note, "note")
        if len(review_note) > 500:
            raise LedgerValidationError("note cannot exceed 500 characters")
        moment = parse_utc(at, "at")
        moment_iso = iso_utc(moment)
        with self._mutation():
            if blocker_text not in self._state["latchedRiskBlockers"]:
                raise LedgerValidationError(
                    f"manual blocker is not latched: {blocker_text}"
                )
            self._state["latchedRiskBlockers"] = [
                item
                for item in self._state["latchedRiskBlockers"]
                if item != blocker_text
            ]
            self._state["riskBlockers"] = [
                item for item in self._state["riskBlockers"] if item != blocker_text
            ]
            if blocker_text.startswith("leverage_changed_with_exposure:"):
                product = blocker_text.split(":", 1)[1]
                latest_digest = self._state["latestSnapshotDigest"]
                if latest_digest is not None:
                    report = self._state["snapshots"].get(latest_digest) or {}
                    latest_leverage = (report.get("leverages") or {}).get(product)
                    if latest_leverage is not None:
                        self._state["knownLeverages"][product] = _rounded(
                            float(latest_leverage)
                        )
            self._append_event(
                "manual_risk_blocker_cleared",
                moment_iso,
                {"blocker": blocker_text, "note": review_note},
            )
            return {
                "blocker": blocker_text,
                "cleared": True,
                "note": review_note,
                "at": moment_iso,
                "riskBlockers": self._risk_blockers_unlocked(),
            }

    release_manual_risk_blocker = clear_manual_risk_blocker

    def summary(self) -> dict[str, Any]:
        """Return a detached operational view of durable ownership and risk gates."""

        with self._lock:
            latest_digest = self._state["latestSnapshotDigest"]
            latest_snapshot = (
                None
                if latest_digest is None
                else copy.deepcopy(self._state["snapshots"][latest_digest])
            )
            return {
                "accountId": self.account_id,
                "positionMode": self.position_mode,
                "revision": self.revision,
                "positionRevision": self.position_revision,
                "stateDigest": self.state_digest(),
                "latchedRiskBlockers": copy.deepcopy(
                    self._state["latchedRiskBlockers"]
                ),
                "newRiskAllowed": self.new_risk_allowed(),
                "riskBlockers": self.risk_blockers(),
                "availableMargin": self.available_margin(),
                "latestSnapshot": latest_snapshot,
                "orders": copy.deepcopy(list(self._state["orders"].values())),
                "positions": self.positions(),
                "reservations": self.reservations(),
                "fillCount": len(self._state["fills"]) + len(self._state["externalFills"]),
                "eventCount": len(self._state["events"]),
            }


Q45_SOURCE_NAMES = (
    "equity",
    "bills",
    "positions",
    "funding",
    "fills",
    "symbols",
)
Q45_TRADING_BILL_CATEGORIES = (
    "trade_pnl",
    "opening_fee",
    "closing_fee",
    "funding",
)


def _q45_identifier(value: Any, label: str) -> str:
    if not isinstance(value, str) or not IDENTIFIER.fullmatch(value):
        raise Q45AuditError(f"{label} has an invalid format")
    return value


def _q45_text(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise Q45AuditError(f"{label} must be non-empty text")
    return value.strip()


def _q45_number(
    value: Any,
    label: str,
    *,
    positive: bool = False,
    nonnegative: bool = False,
) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise Q45AuditError(f"{label} must be a number")
    numeric = float(value)
    if not math.isfinite(numeric):
        raise Q45AuditError(f"{label} must be finite")
    if positive and numeric <= 0:
        raise Q45AuditError(f"{label} must be greater than zero")
    if nonnegative and numeric < 0:
        raise Q45AuditError(f"{label} cannot be negative")
    return numeric


def _q45_timestamp(value: Any, label: str) -> dt.datetime:
    try:
        return parse_utc(value, label)
    except LedgerValidationError as exc:
        raise Q45AuditError(str(exc)) from exc


def _q45_side(value: Any, label: str = "side") -> str:
    if value not in {"long", "short"}:
        raise Q45AuditError(f"{label} must be 'long' or 'short'")
    return str(value)


def _q45_effect(value: Any, label: str = "positionEffect") -> str:
    try:
        return _effect_text(value)
    except LedgerValidationError as exc:
        raise Q45AuditError(f"{label} must be 'open' or 'close'") from exc


def _q45_owner(
    item: Mapping[str, Any],
    *,
    default_unowned: bool,
    label: str,
) -> tuple[str | None, str | None]:
    strategy_value = item.get("strategyId")
    ownership_value = item.get("ownership")
    owner_value = item.get("owner")
    if strategy_value is not None:
        strategy_id = _q45_identifier(strategy_value, f"{label}.strategyId")
        try:
            owner_type = _owner_type(strategy_id, ownership_value)
        except LedgerValidationError as exc:
            raise Q45AuditError(str(exc)) from exc
        return strategy_id, owner_type
    if owner_value is not None:
        owner_text = _q45_text(owner_value, f"{label}.owner")
        if owner_text.startswith("strategy:"):
            strategy_id = _q45_identifier(owner_text.split(":", 1)[1], f"{label}.owner")
            owner_type = "strategy"
        else:
            strategy_id = _q45_identifier(owner_text, f"{label}.owner")
            try:
                owner_type = _owner_type(strategy_id, ownership_value)
            except LedgerValidationError as exc:
                raise Q45AuditError(str(exc)) from exc
        return strategy_id, owner_type
    if ownership_value is not None:
        normalized = str(ownership_value).lower()
        if normalized not in {"strategy", "external", "unowned"}:
            raise Q45AuditError(f"{label}.ownership is invalid")
        raise Q45AuditError(
            f"{label}.ownership requires strategyId or owner attribution"
        )
    if default_unowned:
        return "external_unowned", "external"
    return None, None


def _validate_q45_record_account(
    item: Mapping[str, Any],
    label: str,
    account_id: str | None,
) -> None:
    if account_id is None:
        return
    for field_name in ("accountId", "account"):
        value = item.get(field_name)
        if value is None:
            continue
        normalized = _q45_identifier(value, f"{label}.{field_name}")
        if normalized != account_id:
            raise Q45AuditError(
                f"{label}.{field_name} does not match fixture account"
            )


def _normalize_q45_symbols(raw: Any) -> dict[str, dict[str, Any]]:
    if not isinstance(raw, Mapping):
        raise Q45AuditError("symbols must be an object")
    normalized: dict[str, dict[str, Any]] = {}
    for symbol_key, metadata in raw.items():
        symbol = _q45_identifier(symbol_key, "symbols key")
        if not isinstance(metadata, Mapping):
            raise Q45AuditError(f"symbols.{symbol} must be an object")
        multiplier = _q45_number(
            metadata.get("contractMultiplier"),
            f"symbols.{symbol}.contractMultiplier",
            positive=True,
        )
        currency = _q45_identifier(metadata.get("currency"), f"symbols.{symbol}.currency")
        normalized[symbol] = {
            "contractMultiplier": multiplier,
            "currency": currency,
        }
    return normalized


def _normalize_q45_equity(
    raw: Any,
    account_id: str | None = None,
) -> dict[str, Any]:
    if not isinstance(raw, Mapping):
        raise Q45AuditError("equity must be an object")
    _validate_q45_record_account(raw, "equity", account_id)
    required = (
        "startingEquity",
        "endingEquity",
        "netDeposits",
        "otherNetCashFlows",
        "marginUsed",
        "availableBalance",
        "totalEquity",
    )
    missing = [key for key in required if raw.get(key) is None]
    if missing:
        raise Q45AuditError("equity is missing fields: " + ", ".join(missing))
    normalized = {
        "startingEquity": _q45_number(raw["startingEquity"], "equity.startingEquity"),
        "endingEquity": _q45_number(raw["endingEquity"], "equity.endingEquity"),
        "netDeposits": _q45_number(raw["netDeposits"], "equity.netDeposits"),
        "otherNetCashFlows": _q45_number(
            raw["otherNetCashFlows"], "equity.otherNetCashFlows"
        ),
        "marginUsed": _q45_number(
            raw["marginUsed"], "equity.marginUsed", nonnegative=True
        ),
        "availableBalance": _q45_number(
            raw["availableBalance"], "equity.availableBalance", nonnegative=True
        ),
        "totalEquity": _q45_number(raw["totalEquity"], "equity.totalEquity"),
        "currency": _q45_identifier(raw.get("currency"), "equity.currency"),
    }
    if not _close(normalized["totalEquity"], normalized["endingEquity"]):
        raise Q45AuditError("equity.totalEquity must equal equity.endingEquity")
    return normalized


def _normalize_q45_fills(
    raw: Any,
    symbols: Mapping[str, Any] | None,
    window_start: dt.datetime,
    window_end: dt.datetime,
    account_id: str | None = None,
) -> list[dict[str, Any]]:
    if not isinstance(raw, list):
        raise Q45AuditError("fills must be an array")
    normalized: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    seen_exchange_ids: set[str] = set()
    for index, item in enumerate(raw):
        label = f"fills[{index}]"
        if not isinstance(item, Mapping):
            raise Q45AuditError(f"{label} must be an object")
        _validate_q45_record_account(item, label, account_id)
        fill_id = _q45_identifier(item.get("fillId"), f"{label}.fillId")
        if fill_id in seen_ids:
            raise Q45AuditError(f"duplicate fillId: {fill_id}")
        seen_ids.add(fill_id)
        order_id = _q45_identifier(item.get("orderId"), f"{label}.orderId")
        filled_moment = _q45_timestamp(item.get("filledAt"), f"{label}.filledAt")
        if not window_start <= filled_moment <= window_end:
            raise Q45AuditError(f"{label}.filledAt is outside the audit window")
        symbol = _q45_identifier(item.get("symbol"), f"{label}.symbol")
        if symbols is not None and symbol not in symbols:
            raise Q45AuditError(f"{label}.symbol is absent from symbols metadata")
        side = _q45_side(item.get("side"), f"{label}.side")
        effect = _q45_effect(item.get("positionEffect"), f"{label}.positionEffect")
        quantity = _q45_number(item.get("quantity"), f"{label}.quantity", positive=True)
        price = _q45_number(item.get("price"), f"{label}.price", positive=True)
        reference_price = _q45_number(
            item.get("referencePrice"),
            f"{label}.referencePrice",
            positive=True,
        )
        if "openingFee" in item or "closingFee" in item:
            if "openingFee" not in item or "closingFee" not in item:
                raise Q45AuditError(
                    f"{label} must provide both openingFee and closingFee when split"
                )
            opening_fee = _q45_number(item["openingFee"], f"{label}.openingFee")
            closing_fee = _q45_number(item["closingFee"], f"{label}.closingFee")
        else:
            if "fee" not in item:
                raise Q45AuditError(f"{label} requires fee or explicit openingFee/closingFee")
            fee = _q45_number(item["fee"], f"{label}.fee")
            if "feeKind" in item or "feeType" in item:
                fee_type = _q45_effect(
                    item.get("feeKind", item.get("feeType")),
                    f"{label}.feeKind",
                )
                if fee_type != effect:
                    raise Q45AuditError(f"{label}.feeKind conflicts with positionEffect")
            opening_fee = fee if effect == "open" else 0.0
            closing_fee = fee if effect == "close" else 0.0
        if effect == "open" and closing_fee != 0:
            raise Q45AuditError(
                f"{label}.closingFee must be zero for an opening fill"
            )
        if effect == "close" and opening_fee != 0:
            raise Q45AuditError(
                f"{label}.openingFee must be zero for a closing fill"
            )
        strategy_id, owner_type = _q45_owner(
            item,
            default_unowned=False,
            label=label,
        )
        if strategy_id is None or owner_type is None:
            raise Q45AuditError(f"{label} requires strategy attribution")
        exchange_trade_id = item.get("exchangeTradeId")
        normalized_exchange_trade_id = (
            None
            if exchange_trade_id is None
            else _q45_identifier(exchange_trade_id, f"{label}.exchangeTradeId")
        )
        if (
            normalized_exchange_trade_id is not None
            and normalized_exchange_trade_id in seen_exchange_ids
        ):
            raise Q45AuditError(
                f"duplicate exchangeTradeId: {normalized_exchange_trade_id}"
            )
        if normalized_exchange_trade_id is not None:
            seen_exchange_ids.add(normalized_exchange_trade_id)
        sequence_value = item.get("sequence", 0)
        if (
            isinstance(sequence_value, bool)
            or not isinstance(sequence_value, int)
            or sequence_value < 0
        ):
            raise Q45AuditError(f"{label}.sequence must be a nonnegative integer")
        normalized.append(
            {
                "fillId": fill_id,
                "orderId": order_id,
                "exchangeTradeId": normalized_exchange_trade_id,
                "filledAt": iso_utc(filled_moment),
                "filledAtDt": filled_moment,
                "sequence": sequence_value,
                "symbol": symbol,
                "side": side,
                "positionEffect": effect,
                "quantity": quantity,
                "price": price,
                "referencePrice": reference_price,
                "openingFee": opening_fee,
                "closingFee": closing_fee,
                "strategyId": strategy_id,
                "ownerType": owner_type,
            }
        )
    normalized.sort(key=lambda item: (item["filledAtDt"], item["sequence"], item["fillId"]))
    return normalized


def _normalize_q45_positions(
    raw: Any,
    symbols: Mapping[str, Any] | None,
    account_id: str | None = None,
) -> dict[str, Any]:
    if not isinstance(raw, Mapping):
        raise Q45AuditError("positions must be an object")
    if "startingPositions" not in raw or "endingPositions" not in raw:
        raise Q45AuditError(
            "positions requires explicit startingPositions and endingPositions"
        )
    starting_raw = raw["startingPositions"]
    ending_raw = raw["endingPositions"]
    if not isinstance(starting_raw, list) or not isinstance(ending_raw, list):
        raise Q45AuditError("startingPositions and endingPositions must be arrays")

    def parse_rows(rows: list[Any], label_prefix: str, allow_aggregate: bool) -> list[dict[str, Any]]:
        parsed: list[dict[str, Any]] = []
        seen_keys: set[Any] = set()
        seen_position_ids: set[str] = set()
        for index, item in enumerate(rows):
            label = f"{label_prefix}[{index}]"
            if not isinstance(item, Mapping):
                raise Q45AuditError(f"{label} must be an object")
            _validate_q45_record_account(item, label, account_id)
            symbol = _q45_identifier(item.get("symbol"), f"{label}.symbol")
            if symbols is not None and symbol not in symbols:
                raise Q45AuditError(f"{label}.symbol is absent from symbols metadata")
            side = _q45_side(item.get("side"), f"{label}.side")
            quantity = _q45_number(
                item.get("quantity"), f"{label}.quantity", positive=True
            )
            average_entry = _q45_number(
                item.get("avgEntryPrice"),
                f"{label}.avgEntryPrice",
                positive=True,
            )
            mark_price = _q45_number(
                item.get("markPrice"),
                f"{label}.markPrice",
                positive=True,
            )
            strategy_id, owner_type = _q45_owner(
                item,
                default_unowned=not allow_aggregate,
                label=label,
            )
            if (strategy_id is None) != (owner_type is None):
                raise Q45AuditError(f"{label} has incomplete ownership")
            key = (
                (symbol, side, owner_type, strategy_id)
                if strategy_id is not None
                else (symbol, side, None, None)
            )
            if key in seen_keys:
                raise Q45AuditError(f"duplicate position key in {label_prefix}")
            seen_keys.add(key)
            position_id = item.get("positionId")
            normalized_position_id = (
                None
                if position_id is None
                else _q45_identifier(position_id, f"{label}.positionId")
            )
            if normalized_position_id is not None:
                if normalized_position_id in seen_position_ids:
                    raise Q45AuditError(
                        f"duplicate positionId in {label_prefix}: {normalized_position_id}"
                    )
                seen_position_ids.add(normalized_position_id)
            margin_value = item.get("marginUsed")
            parsed.append(
                {
                    "positionId": normalized_position_id,
                    "symbol": symbol,
                    "side": side,
                    "quantity": quantity,
                    "avgEntryPrice": average_entry,
                    "markPrice": mark_price,
                    "strategyId": strategy_id,
                    "ownerType": owner_type,
                    "marginUsed": (
                        None
                        if margin_value is None
                        else _q45_number(
                            margin_value,
                            f"{label}.marginUsed",
                            nonnegative=True,
                        )
                    ),
                }
            )
        return parsed

    return {
        "startingPositions": parse_rows(starting_raw, "startingPositions", False),
        "endingPositions": parse_rows(ending_raw, "endingPositions", True),
    }


def _normalize_q45_funding(
    raw: Any,
    symbols: Mapping[str, Any] | None,
    window_start: dt.datetime,
    window_end: dt.datetime,
    account_id: str | None = None,
) -> list[dict[str, Any]]:
    if not isinstance(raw, list):
        raise Q45AuditError("funding must be an array")
    normalized: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for index, item in enumerate(raw):
        label = f"funding[{index}]"
        if not isinstance(item, Mapping):
            raise Q45AuditError(f"{label} must be an object")
        _validate_q45_record_account(item, label, account_id)
        funding_id = _q45_identifier(item.get("fundingId"), f"{label}.fundingId")
        if funding_id in seen_ids:
            raise Q45AuditError(f"duplicate fundingId: {funding_id}")
        seen_ids.add(funding_id)
        settled_at = _q45_timestamp(item.get("settledAt"), f"{label}.settledAt")
        if not window_start <= settled_at <= window_end:
            raise Q45AuditError(f"{label}.settledAt is outside the audit window")
        symbol = _q45_identifier(item.get("symbol"), f"{label}.symbol")
        if symbols is not None and symbol not in symbols:
            raise Q45AuditError(f"{label}.symbol is absent from symbols metadata")
        side = _q45_side(item.get("side"), f"{label}.side")
        amount = _q45_number(item.get("amount"), f"{label}.amount")
        settled = item.get("settled")
        if not isinstance(settled, bool):
            raise Q45AuditError(f"{label}.settled must be a boolean")
        strategy_id, owner_type = _q45_owner(
            item,
            default_unowned=False,
            label=label,
        )
        if strategy_id is None or owner_type is None:
            raise Q45AuditError(f"{label} requires strategy attribution")
        normalized.append(
            {
                "fundingId": funding_id,
                "settledAt": iso_utc(settled_at),
                "settledAtDt": settled_at,
                "symbol": symbol,
                "side": side,
                "amount": amount,
                "settled": settled,
                "strategyId": strategy_id,
                "ownerType": owner_type,
            }
        )
    normalized.sort(key=lambda item: (item["settledAtDt"], item["fundingId"]))
    return normalized


def _normalize_q45_bills(
    raw: Any,
    symbols: Mapping[str, Any] | None,
    window_start: dt.datetime,
    window_end: dt.datetime,
    account_id: str | None = None,
) -> list[dict[str, Any]]:
    if not isinstance(raw, list):
        raise Q45AuditError("bills must be an array")
    category_aliases = {
        "trade_pnl": "trade_pnl",
        "realized_pnl": "trade_pnl",
        "trading_pnl": "trade_pnl",
        "opening_fee": "opening_fee",
        "closing_fee": "closing_fee",
        "funding": "funding",
        "deposit": "deposit",
        "withdrawal": "withdrawal",
        "other": "other",
        "other_cash_flow": "other",
    }
    normalized: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for index, item in enumerate(raw):
        label = f"bills[{index}]"
        if not isinstance(item, Mapping):
            raise Q45AuditError(f"{label} must be an object")
        _validate_q45_record_account(item, label, account_id)
        bill_id = _q45_identifier(item.get("billId"), f"{label}.billId")
        if bill_id in seen_ids:
            raise Q45AuditError(f"duplicate billId: {bill_id}")
        seen_ids.add(bill_id)
        occurred_at = _q45_timestamp(item.get("occurredAt"), f"{label}.occurredAt")
        if not window_start <= occurred_at <= window_end:
            raise Q45AuditError(f"{label}.occurredAt is outside the audit window")
        raw_category = item.get("category")
        if not isinstance(raw_category, str):
            raise Q45AuditError(f"{label}.category must be text")
        category_key = raw_category.lower()
        if category_key == "fee":
            fee_kind = item.get("feeKind", item.get("feeType"))
            if fee_kind is None:
                raise Q45AuditError(
                    f"{label} category 'fee' requires feeKind opening or closing"
                )
            mapped_fee = _q45_effect(fee_kind, f"{label}.feeKind")
            category = "opening_fee" if mapped_fee == "open" else "closing_fee"
        else:
            category = category_aliases.get(category_key)
            if category is None:
                raise Q45AuditError(f"{label}.category is unsupported")
        if category in {"opening_fee", "closing_fee"}:
            expected_effect = "open" if category == "opening_fee" else "close"
            for field_name in ("positionEffect", "effect", "feeKind", "feeType"):
                value = item.get(field_name)
                if value is None:
                    continue
                actual_effect = _q45_effect(value, f"{label}.{field_name}")
                if actual_effect != expected_effect:
                    raise Q45AuditError(
                        f"{label}.{field_name} conflicts with {category}"
                    )
        amount = _q45_number(item.get("amount"), f"{label}.amount")
        trading_category = category in Q45_TRADING_BILL_CATEGORIES
        normalized_row: dict[str, Any] = {
            "billId": bill_id,
            "occurredAt": iso_utc(occurred_at),
            "category": category,
            "amount": amount,
            "flowClass": (
                "net_deposit"
                if category in {"deposit", "withdrawal"}
                else "other"
                if category == "other"
                else "trading"
            ),
        }
        if trading_category:
            symbol = _q45_identifier(item.get("symbol"), f"{label}.symbol")
            if symbols is not None and symbol not in symbols:
                raise Q45AuditError(f"{label}.symbol is absent from symbols metadata")
            side = _q45_side(item.get("side"), f"{label}.side")
            strategy_id, owner_type = _q45_owner(
                item,
                default_unowned=False,
                label=label,
            )
            if strategy_id is None or owner_type is None:
                raise Q45AuditError(f"{label} requires strategy attribution")
            normalized_row.update(
                {
                    "symbol": symbol,
                    "side": side,
                    "strategyId": strategy_id,
                    "ownerType": owner_type,
                }
            )
        normalized.append(normalized_row)
    normalized.sort(key=lambda item: (item["occurredAt"], item["billId"]))
    return normalized


def _inspect_q45_sources(
    fixture: Mapping[str, Any],
    window_end: dt.datetime,
) -> tuple[dict[str, bool], dict[str, dict[str, Any]], list[str]]:
    blockers: list[str] = []
    completeness = fixture.get("completeness")
    if not isinstance(completeness, Mapping):
        completeness = {}
        blockers.append("missing_or_invalid_completeness_metadata")
    sources = fixture.get("sources")
    if not isinstance(sources, Mapping):
        sources = {}
        blockers.append("missing_or_invalid_sources_metadata")
    trusted: dict[str, bool] = {}
    provenance: dict[str, dict[str, Any]] = {}
    for source_name in Q45_SOURCE_NAMES:
        present = source_name in fixture and fixture.get(source_name) is not None
        flag_value = completeness.get(source_name, False)
        complete_flag = flag_value is True
        if flag_value is not False and not isinstance(flag_value, bool):
            blockers.append(f"invalid_complete_flag:{source_name}")
            complete_flag = False
        if not present:
            blockers.append(f"missing_source:{source_name}")
        if not complete_flag:
            blockers.append(f"incomplete_source:{source_name}")
        source_metadata = sources.get(source_name)
        if not isinstance(source_metadata, Mapping):
            blockers.append(f"missing_source_metadata:{source_name}")
            source_metadata = {}
        source_time_value = source_metadata.get("sourceTimestamp")
        source_time = None
        if source_time_value is None:
            blockers.append(f"missing_source_timestamp:{source_name}")
        else:
            try:
                source_time = _q45_timestamp(
                    source_time_value,
                    f"sources.{source_name}.sourceTimestamp",
                )
            except Q45AuditError:
                blockers.append(f"invalid_source_timestamp:{source_name}")
        timestamp_valid = source_time is not None and source_time >= window_end
        if source_time is not None and source_time < window_end:
            blockers.append(f"source_timestamp_before_window_end:{source_name}")
        computed_digest = None
        declared_digest = source_metadata.get("digest")
        digest_valid = False
        if present:
            try:
                computed_digest = digest_json(fixture[source_name])
            except LedgerValidationError:
                blockers.append(f"non_json_source:{source_name}")
        if declared_digest is None:
            blockers.append(f"missing_source_digest:{source_name}")
        elif (
            not isinstance(declared_digest, str)
            or not re.fullmatch(r"[0-9a-f]{64}", declared_digest)
        ):
            blockers.append(f"invalid_source_digest:{source_name}")
        elif computed_digest is not None and declared_digest != computed_digest:
            blockers.append(f"source_digest_mismatch:{source_name}")
        elif computed_digest is not None:
            digest_valid = True
        trusted[source_name] = (
            present
            and complete_flag
            and timestamp_valid
            and digest_valid
            and isinstance(source_metadata, Mapping)
            and source_metadata.get("sourceTimestamp") is not None
        )
        provenance[source_name] = {
            "present": present,
            "complete": complete_flag,
            "sourceTimestamp": (
                None if source_time is None else iso_utc(source_time)
            ),
            "declaredDigest": declared_digest,
            "computedDigest": computed_digest,
            "digestVerified": digest_valid,
        }
    return trusted, provenance, blockers


def _new_owner_account(
    symbol: str,
    side: str,
    owner_type: str,
    strategy_id: str,
) -> dict[str, Any]:
    return {
        "symbol": symbol,
        "side": side,
        "ownerType": owner_type,
        "strategyId": strategy_id,
        "realizedPnlValues": [],
        "startingUnrealizedPnlValues": [],
        "endingUnrealizedPnlValues": [],
        "openingFeesValues": [],
        "closingFeesValues": [],
        "fundingValues": [],
        "openingSlippageValues": [],
        "closingSlippageValues": [],
        "referenceRealizedValues": [],
        "referenceUnrealizedValues": [],
        "endingMarginValues": [],
        "endingMarginMissing": False,
        "markPrices": set(),
        "openQuantity": 0.0,
        "weightedEntryNotional": 0.0,
    }


def _owner_account_key(
    symbol: str,
    side: str,
    owner_type: str,
    strategy_id: str,
) -> tuple[str, str, str, str]:
    return symbol, side, owner_type, strategy_id


def _sum_values(values: list[float]) -> float:
    return math.fsum(float(value) for value in values)


def _compute_q45_trade_accounting(
    fills: list[dict[str, Any]],
    positions: dict[str, Any],
    symbols: dict[str, dict[str, Any]],
    funding: list[dict[str, Any]] | None,
) -> tuple[
    dict[tuple[str, str, str, str], dict[str, Any]],
    dict[tuple[str, str], dict[str, Any]],
]:
    accounts: dict[tuple[str, str, str, str], dict[str, Any]] = {}
    position_states: dict[tuple[str, str, str, str], dict[str, float]] = {}
    pair_marks: dict[tuple[str, str], float] = {}

    def ensure_account(
        symbol: str,
        side: str,
        owner_type: str,
        strategy_id: str,
    ) -> dict[str, Any]:
        key = _owner_account_key(symbol, side, owner_type, strategy_id)
        if key not in accounts:
            accounts[key] = _new_owner_account(symbol, side, owner_type, strategy_id)
        return accounts[key]

    for position in positions["startingPositions"]:
        strategy_id = position["strategyId"]
        owner_type = position["ownerType"]
        symbol = position["symbol"]
        side = position["side"]
        multiplier = symbols[symbol]["contractMultiplier"]
        direction = _direction(side)
        account = ensure_account(symbol, side, owner_type, strategy_id)
        starting_unrealized = (
            direction
            * (position["markPrice"] - position["avgEntryPrice"])
            * position["quantity"]
            * multiplier
        )
        account["startingUnrealizedPnlValues"].append(starting_unrealized)
        key = _owner_account_key(symbol, side, owner_type, strategy_id)
        position_states[key] = {
            "quantity": float(position["quantity"]),
            "actualAverage": float(position["avgEntryPrice"]),
            "referenceAverage": float(position["markPrice"]),
        }

    timeline: list[tuple[Any, ...]] = []
    if funding is not None:
        for entry in funding:
            timeline.append(
                (
                    entry["settledAtDt"],
                    0,
                    0,
                    entry["fundingId"],
                    "funding",
                    entry,
                )
            )
    for fill in fills:
        timeline.append(
            (
                fill["filledAtDt"],
                1,
                fill["sequence"],
                fill["fillId"],
                "fill",
                fill,
            )
        )
    timeline.sort(
        key=lambda item: (item[0], item[1], item[2], item[3])
    )

    for event_time, _priority, _sequence, _event_id, event_kind, event in timeline:
        if event_kind == "funding":
            key = _owner_account_key(
                event["symbol"],
                event["side"],
                event["ownerType"],
                event["strategyId"],
            )
            state = position_states.get(key)
            if state is None or float(state["quantity"]) <= TOLERANCE:
                raise Q45AuditError(
                    f"funding {event['fundingId']} has no owned "
                    f"{event['symbol']} {event['side']} position at "
                    f"{event['settledAt']}"
                )
            if event["settled"]:
                ensure_account(
                    event["symbol"],
                    event["side"],
                    event["ownerType"],
                    event["strategyId"],
                )["fundingValues"].append(event["amount"])
            continue

        fill = event
        symbol = fill["symbol"]
        side = fill["side"]
        strategy_id = fill["strategyId"]
        owner_type = fill["ownerType"]
        multiplier = symbols[symbol]["contractMultiplier"]
        direction = _direction(side)
        account = ensure_account(symbol, side, owner_type, strategy_id)
        key = _owner_account_key(symbol, side, owner_type, strategy_id)
        state = position_states.setdefault(
            key,
            {"quantity": 0.0, "actualAverage": 0.0, "referenceAverage": 0.0},
        )
        quantity = fill["quantity"]
        if fill["positionEffect"] == "open":
            opening_slippage = (
                direction
                * (fill["price"] - fill["referencePrice"])
                * quantity
                * multiplier
            )
            account["openingSlippageValues"].append(opening_slippage)
            account["openingFeesValues"].append(fill["openingFee"])
            previous_quantity = float(state["quantity"])
            new_quantity = previous_quantity + quantity
            if previous_quantity <= TOLERANCE:
                state["actualAverage"] = float(fill["price"])
                state["referenceAverage"] = float(fill["referencePrice"])
            else:
                state["actualAverage"] = (
                    previous_quantity * float(state["actualAverage"])
                    + quantity * float(fill["price"])
                ) / new_quantity
                state["referenceAverage"] = (
                    previous_quantity * float(state["referenceAverage"])
                    + quantity * float(fill["referencePrice"])
                ) / new_quantity
            state["quantity"] = new_quantity
            continue

        if (
            state is None
            or float(state["quantity"]) + TOLERANCE < quantity
        ):
            raise Q45AuditError(
                f"closing fill {fill['fillId']} exceeds available weighted-average position"
            )
        realized_actual = (
            direction
            * (fill["price"] - float(state["actualAverage"]))
            * quantity
            * multiplier
        )
        realized_reference = (
            direction
            * (fill["referencePrice"] - float(state["referenceAverage"]))
            * quantity
            * multiplier
        )
        closing_slippage = (
            direction
            * (fill["referencePrice"] - fill["price"])
            * quantity
            * multiplier
        )
        account["realizedPnlValues"].append(realized_actual)
        account["referenceRealizedValues"].append(realized_reference)
        account["closingSlippageValues"].append(closing_slippage)
        remaining_quantity = float(state["quantity"]) - quantity
        if remaining_quantity <= TOLERANCE:
            state["quantity"] = 0.0
            state["actualAverage"] = 0.0
            state["referenceAverage"] = 0.0
        else:
            state["quantity"] = remaining_quantity
        account["closingFeesValues"].append(fill["closingFee"])

    ending_explicit: dict[tuple[str, str, str, str], dict[str, Any]] = {}
    ending_aggregate: dict[tuple[str, str], dict[str, Any]] = {}
    for position in positions["endingPositions"]:
        symbol = position["symbol"]
        side = position["side"]
        strategy_id = position["strategyId"]
        owner_type = position["ownerType"]
        if strategy_id is None:
            pair = (symbol, side)
            if pair in ending_aggregate:
                raise Q45AuditError("duplicate aggregate ending position")
            ending_aggregate[pair] = position
        else:
            key = _owner_account_key(symbol, side, owner_type, strategy_id)
            ending_explicit[key] = position
    aggregate_margin_overrides = {
        pair: position["marginUsed"]
        for pair, position in ending_aggregate.items()
    }

    mixed_pairs = {
        (key[0], key[1]) for key in ending_explicit if (key[0], key[1]) in ending_aggregate
    }
    if mixed_pairs:
        symbol, side = sorted(mixed_pairs)[0]
        raise Q45AuditError(
            f"ending position snapshot mixes owned and aggregate rows for {symbol} {side}"
        )

    def apply_open_position(
        owner_key: tuple[str, str, str, str],
        state: Mapping[str, float],
        snapshot_position: Mapping[str, Any],
        *,
        explicit_owner: bool,
    ) -> None:
        symbol, side, owner_type, strategy_id = owner_key
        remaining_quantity = float(state["quantity"])
        if remaining_quantity <= TOLERANCE:
            raise Q45AuditError(
                f"ending position has quantity not explained by fills for {symbol} {side}"
            )
        if explicit_owner and not _close(
            remaining_quantity, snapshot_position["quantity"]
        ):
            raise Q45AuditError(
                f"ending position quantity mismatch for {symbol} {side} {strategy_id}"
            )
        actual_average = float(state["actualAverage"])
        reference_average = float(state["referenceAverage"])
        if explicit_owner and not _close(
            actual_average, snapshot_position["avgEntryPrice"]
        ):
            raise Q45AuditError(
                f"ending average entry mismatch for {symbol} {side} {strategy_id}"
            )
        account = ensure_account(symbol, side, owner_type, strategy_id)
        mark_price = snapshot_position["markPrice"]
        pair = (symbol, side)
        if pair in pair_marks and not _close(pair_marks[pair], mark_price):
            raise Q45AuditError(f"conflicting mark prices for {symbol} {side}")
        pair_marks[pair] = mark_price
        account["markPrices"].add(mark_price)
        if explicit_owner:
            margin_value = snapshot_position["marginUsed"]
            if margin_value is None:
                account["endingMarginMissing"] = True
            else:
                account["endingMarginValues"].append(margin_value)
        else:
            account["endingMarginMissing"] = True
        multiplier = symbols[symbol]["contractMultiplier"]
        direction = _direction(side)
        account["openQuantity"] = remaining_quantity
        account["weightedEntryNotional"] = remaining_quantity * actual_average
        ending_unrealized = (
            direction
            * (mark_price - actual_average)
            * remaining_quantity
            * multiplier
        )
        ending_reference_unrealized = (
            direction
            * (mark_price - reference_average)
            * remaining_quantity
            * multiplier
        )
        account["endingUnrealizedPnlValues"].append(ending_unrealized)
        account["referenceUnrealizedValues"].append(ending_reference_unrealized)

    matched_owners: set[tuple[str, str, str, str]] = set()
    for owner_key, snapshot_position in ending_explicit.items():
        state = position_states.get(
            owner_key,
            {"quantity": 0.0, "actualAverage": 0.0, "referenceAverage": 0.0},
        )
        apply_open_position(
            owner_key,
            state,
            snapshot_position,
            explicit_owner=True,
        )
        matched_owners.add(owner_key)

    for pair, aggregate_position in ending_aggregate.items():
        owner_states = [
            (owner_key, state)
            for owner_key, state in position_states.items()
            if (owner_key[0], owner_key[1]) == pair
            and float(state["quantity"]) > TOLERANCE
        ]
        total_quantity = _sum_values(
            [float(state["quantity"]) for _owner_key, state in owner_states]
        )
        if total_quantity <= TOLERANCE or not _close(
            total_quantity, aggregate_position["quantity"]
        ):
            raise Q45AuditError(
                f"aggregate ending position quantity mismatch for {pair[0]} {pair[1]}"
            )
        weighted_average = _sum_values(
            [
                float(state["quantity"]) * float(state["actualAverage"])
                for _owner_key, state in owner_states
            ]
        ) / total_quantity
        if not _close(weighted_average, aggregate_position["avgEntryPrice"]):
            raise Q45AuditError(
                f"aggregate ending average entry mismatch for {pair[0]} {pair[1]}"
            )
        for owner_key, state in owner_states:
            apply_open_position(
                owner_key,
                state,
                aggregate_position,
                explicit_owner=False,
            )
            matched_owners.add(owner_key)

    for owner_key, state in position_states.items():
        remaining_quantity = float(state["quantity"])
        if remaining_quantity > TOLERANCE and owner_key not in matched_owners:
            symbol, side, _owner_type, strategy_id = owner_key
            raise Q45AuditError(
                f"ending position snapshot is missing {symbol} {side} {strategy_id}"
            )

    for pair, mark_price in pair_marks.items():
        symbol, side = pair
        for key, account in accounts.items():
            if (key[0], key[1]) == pair and account["markPrices"]:
                if any(not _close(value, mark_price) for value in account["markPrices"]):
                    raise Q45AuditError(f"conflicting marks for {symbol} {side}")

    owner_rows: dict[tuple[str, str, str, str], dict[str, Any]] = {}
    pair_rows: dict[tuple[str, str], dict[str, Any]] = {}
    for key, account in accounts.items():
        symbol, side, owner_type, strategy_id = key
        realized = _sum_values(account["realizedPnlValues"])
        starting_unrealized = _sum_values(account["startingUnrealizedPnlValues"])
        ending_unrealized = _sum_values(account["endingUnrealizedPnlValues"])
        opening_fees = _sum_values(account["openingFeesValues"])
        closing_fees = _sum_values(account["closingFeesValues"])
        funding_value = (
            None if funding is None else _sum_values(account["fundingValues"])
        )
        opening_slippage = _sum_values(account["openingSlippageValues"])
        closing_slippage = _sum_values(account["closingSlippageValues"])
        total_slippage = opening_slippage + closing_slippage
        actual_gross = realized + ending_unrealized - starting_unrealized
        reference_realized = _sum_values(account["referenceRealizedValues"])
        reference_unrealized = _sum_values(account["referenceUnrealizedValues"])
        reference_gross = reference_realized + reference_unrealized
        actual_net = (
            None
            if funding_value is None
            else actual_gross + funding_value - opening_fees - closing_fees
        )
        reference_net_before_slippage = (
            None
            if funding_value is None
            else reference_gross + funding_value - opening_fees - closing_fees
        )
        reference_net_after_slippage = (
            None
            if reference_net_before_slippage is None
            else reference_net_before_slippage - total_slippage
        )
        invariant = (
            None
            if actual_net is None or reference_net_after_slippage is None
            else _close(actual_net, reference_net_after_slippage)
        )
        average_entry = (
            None
            if account["openQuantity"] <= TOLERANCE
            else _rounded(
                account["weightedEntryNotional"] / account["openQuantity"]
            )
        )
        mark_price = (
            None if not account["markPrices"] else _rounded(next(iter(account["markPrices"])))
        )
        ending_margin = (
            None
            if account["endingMarginMissing"]
            else _rounded(
                _sum_values(
                    [
                        value
                        for value in account["endingMarginValues"]
                        if value is not None
                    ]
                )
            )
        )
        owner_rows[key] = {
            "symbol": symbol,
            "side": side,
            "costBasisMethod": "moving_weighted_average",
            "ownerType": owner_type,
            "strategyId": strategy_id,
            "realizedPnl": _rounded(realized),
            "unrealizedPnl": _rounded(ending_unrealized),
            "startingUnrealizedPnl": _rounded(starting_unrealized),
            "openingFees": _rounded(opening_fees),
            "closingFees": _rounded(closing_fees),
            "settledFunding": None if funding_value is None else _rounded(funding_value),
            "slippage": {
                "cost": _rounded(total_slippage),
                "openingCost": _rounded(opening_slippage),
                "closingCost": _rounded(closing_slippage),
                "referenceGrossPnl": _rounded(reference_gross),
                "referenceNetBeforeSlippage": (
                    None
                    if reference_net_before_slippage is None
                    else _rounded(reference_net_before_slippage)
                ),
                "referenceNetAfterSlippageOnce": (
                    None
                    if reference_net_after_slippage is None
                    else _rounded(reference_net_after_slippage)
                ),
                "actualNet": None if actual_net is None else _rounded(actual_net),
                "actualNetDeductsReferenceSlippageAgain": False,
                "doubleDeductionInvariant": invariant,
            },
            "periodGrossPnl": _rounded(actual_gross),
            "actualNet": None if actual_net is None else _rounded(actual_net),
            "openQuantity": _rounded(account["openQuantity"]),
            "averageEntryPrice": average_entry,
            "markPrice": mark_price,
            "marginUsed": ending_margin,
        }

    pair_keys = {(key[0], key[1]) for key in accounts}
    for pair in pair_keys:
        owners = [row for key, row in owner_rows.items() if (key[0], key[1]) == pair]
        symbol, side = pair
        realized = math.fsum(row["realizedPnl"] for row in owners)
        unrealized = math.fsum(row["unrealizedPnl"] for row in owners)
        starting_unrealized = math.fsum(
            row["startingUnrealizedPnl"] for row in owners
        )
        opening_fees = math.fsum(row["openingFees"] for row in owners)
        closing_fees = math.fsum(row["closingFees"] for row in owners)
        funding_values = [row["settledFunding"] for row in owners]
        funding_available = all(value is not None for value in funding_values)
        funding_value = (
            math.fsum(float(value) for value in funding_values)
            if funding_available
            else None
        )
        opening_slippage = math.fsum(
            row["slippage"]["openingCost"] for row in owners
        )
        closing_slippage = math.fsum(
            row["slippage"]["closingCost"] for row in owners
        )
        total_slippage = opening_slippage + closing_slippage
        reference_gross = math.fsum(
            row["slippage"]["referenceGrossPnl"] for row in owners
        )
        actual_gross = realized + unrealized - starting_unrealized
        actual_net = (
            None
            if funding_value is None
            else actual_gross + funding_value - opening_fees - closing_fees
        )
        reference_before = (
            None
            if funding_value is None
            else reference_gross + funding_value - opening_fees - closing_fees
        )
        reference_after = (
            None if reference_before is None else reference_before - total_slippage
        )
        invariant = (
            None
            if actual_net is None or reference_after is None
            else _close(actual_net, reference_after)
        )
        open_quantity = math.fsum(row["openQuantity"] for row in owners)
        weighted_entry = math.fsum(
            row["openQuantity"] * float(row["averageEntryPrice"] or 0.0)
            for row in owners
            if row["openQuantity"] > TOLERANCE and row["averageEntryPrice"] is not None
        )
        margin_values = [row["marginUsed"] for row in owners]
        margin_available = all(value is not None for value in margin_values)
        if pair in aggregate_margin_overrides:
            pair_margin = aggregate_margin_overrides[pair]
        elif margin_available:
            pair_margin = math.fsum(float(value) for value in margin_values)
        else:
            pair_margin = None
        pair_rows[pair] = {
            "symbol": symbol,
            "side": side,
            "costBasisMethod": "moving_weighted_average",
            "realizedPnl": _rounded(realized),
            "unrealizedPnl": _rounded(unrealized),
            "startingUnrealizedPnl": _rounded(starting_unrealized),
            "openingFees": _rounded(opening_fees),
            "closingFees": _rounded(closing_fees),
            "settledFunding": None if funding_value is None else _rounded(funding_value),
            "slippage": {
                "cost": _rounded(total_slippage),
                "openingCost": _rounded(opening_slippage),
                "closingCost": _rounded(closing_slippage),
                "referenceGrossPnl": _rounded(reference_gross),
                "referenceNetBeforeSlippage": (
                    None if reference_before is None else _rounded(reference_before)
                ),
                "referenceNetAfterSlippageOnce": (
                    None if reference_after is None else _rounded(reference_after)
                ),
                "actualNet": None if actual_net is None else _rounded(actual_net),
                "actualNetDeductsReferenceSlippageAgain": False,
                "doubleDeductionInvariant": invariant,
            },
            "periodGrossPnl": _rounded(actual_gross),
            "actualNet": None if actual_net is None else _rounded(actual_net),
            "openQuantity": _rounded(open_quantity),
            "averageEntryPrice": (
                None
                if open_quantity <= TOLERANCE
                else _rounded(weighted_entry / open_quantity)
            ),
            "markPrice": _rounded(pair_marks[pair]) if pair in pair_marks else None,
            "marginUsed": None if pair_margin is None else _rounded(pair_margin),
        }

    return owner_rows, pair_rows


def _optional_sum(values: list[float | None]) -> float | None:
    if any(value is None for value in values):
        return None
    return _rounded(math.fsum(float(value) for value in values if value is not None))


def _null_q45_pair_row(
    symbol: str,
    side: str,
    *,
    available_balance: float | None,
    total_equity: float | None,
    multiplier: float | None,
) -> dict[str, Any]:
    return {
        "symbol": symbol,
        "side": side,
        "costBasisMethod": "moving_weighted_average",
        "realizedPnl": None,
        "unrealizedPnl": None,
        "startingUnrealizedPnl": None,
        "openingFees": None,
        "closingFees": None,
        "settledFunding": None,
        "slippage": None,
        "periodGrossPnl": None,
        "actualNet": None,
        "openQuantity": None,
        "averageEntryPrice": None,
        "markPrice": None,
        "marginUsed": None,
        "availableBalance": available_balance,
        "totalEquity": total_equity,
        "contractMultiplier": multiplier,
    }


def _aggregate_q45_strategies(
    owner_rows: Mapping[tuple[str, str, str, str], dict[str, Any]],
) -> dict[str, dict[str, Any]]:
    grouped: dict[str, list[dict[str, Any]]] = {}
    owner_types: dict[str, str] = {}
    for owner_key, row in owner_rows.items():
        strategy_id = row["strategyId"]
        owner_type = row["ownerType"]
        existing_type = owner_types.get(strategy_id)
        if existing_type is not None and existing_type != owner_type:
            raise Q45AuditError(
                f"strategyId {strategy_id!r} appears under conflicting ownership types"
            )
        owner_types[strategy_id] = owner_type
        grouped.setdefault(strategy_id, []).append(row)

    strategies: dict[str, dict[str, Any]] = {}
    for strategy_id in sorted(grouped):
        rows = grouped[strategy_id]
        opening_costs = [row["slippage"]["openingCost"] for row in rows]
        closing_costs = [row["slippage"]["closingCost"] for row in rows]
        total_costs = [row["slippage"]["cost"] for row in rows]
        reference_gross = [
            row["slippage"]["referenceGrossPnl"] for row in rows
        ]
        reference_before = [
            row["slippage"]["referenceNetBeforeSlippage"] for row in rows
        ]
        reference_after = [
            row["slippage"]["referenceNetAfterSlippageOnce"] for row in rows
        ]
        invariants = [
            row["slippage"]["doubleDeductionInvariant"] for row in rows
        ]
        invariant_available = all(value is not None for value in invariants)
        combined_invariant = (
            all(bool(value) for value in invariants)
            if invariant_available
            else None
        )
        by_product_side = {
            f"{row['symbol']}:{row['side']}": copy.deepcopy(row)
            for row in rows
        }
        strategies[strategy_id] = {
            "strategyId": strategy_id,
            "ownerType": owner_types[strategy_id],
            "costBasisMethod": "moving_weighted_average",
            "realizedPnl": _rounded(math.fsum(row["realizedPnl"] for row in rows)),
            "unrealizedPnl": _rounded(math.fsum(row["unrealizedPnl"] for row in rows)),
            "startingUnrealizedPnl": _rounded(
                math.fsum(row["startingUnrealizedPnl"] for row in rows)
            ),
            "openingFees": _rounded(math.fsum(row["openingFees"] for row in rows)),
            "closingFees": _rounded(math.fsum(row["closingFees"] for row in rows)),
            "settledFunding": _optional_sum([row["settledFunding"] for row in rows]),
            "slippage": {
                "cost": _rounded(math.fsum(total_costs)),
                "openingCost": _rounded(math.fsum(opening_costs)),
                "closingCost": _rounded(math.fsum(closing_costs)),
                "referenceGrossPnl": _rounded(math.fsum(reference_gross)),
                "referenceNetBeforeSlippage": _optional_sum(reference_before),
                "referenceNetAfterSlippageOnce": _optional_sum(reference_after),
                "actualNet": _optional_sum([row["actualNet"] for row in rows]),
                "actualNetDeductsReferenceSlippageAgain": False,
                "doubleDeductionInvariant": combined_invariant,
            },
            "periodGrossPnl": _optional_sum([row["periodGrossPnl"] for row in rows]),
            "actualNet": _optional_sum([row["actualNet"] for row in rows]),
            "marginUsed": _optional_sum([row["marginUsed"] for row in rows]),
            "byProductSide": by_product_side,
        }
    return strategies


def _compare_q45_bills(
    bills: list[dict[str, Any]],
    owner_rows: Mapping[tuple[str, str, str, str], dict[str, Any]],
    equity: dict[str, Any] | None,
    *,
    funding_available: bool,
    trading_available: bool,
) -> dict[str, Any]:
    totals = {
        category: _rounded(
            math.fsum(
                float(bill["amount"]) for bill in bills if bill["category"] == category
            )
        )
        for category in Q45_TRADING_BILL_CATEGORIES
    }
    bill_net_deposits = _rounded(
        math.fsum(
            float(bill["amount"])
            for bill in bills
            if bill["flowClass"] == "net_deposit"
        )
    )
    bill_other = _rounded(
        math.fsum(
            float(bill["amount"]) for bill in bills if bill["flowClass"] == "other"
        )
    )
    trading_cash = _rounded(
        math.fsum(
            float(bill["amount"])
            for bill in bills
            if bill["flowClass"] == "trading"
        )
    )

    actual_groups: dict[tuple[Any, ...], float] = {}
    for bill in bills:
        if bill["flowClass"] != "trading":
            continue
        group_key = (
            bill["category"],
            bill["symbol"],
            bill["side"],
            bill["ownerType"],
            bill["strategyId"],
        )
        actual_groups[group_key] = actual_groups.get(group_key, 0.0) + float(
            bill["amount"]
        )

    component_mismatches: list[dict[str, Any]] = []
    component_comparison_available = trading_available and funding_available
    if component_comparison_available:
        expected_groups: dict[tuple[Any, ...], float] = {}
        for owner_key, row in owner_rows.items():
            symbol, side, owner_type, strategy_id = owner_key
            expected_values = {
                "trade_pnl": float(row["realizedPnl"]),
                "opening_fee": -float(row["openingFees"]),
                "closing_fee": -float(row["closingFees"]),
                "funding": float(row["settledFunding"]),
            }
            for category, expected in expected_values.items():
                group_key = (
                    category,
                    symbol,
                    side,
                    owner_type,
                    strategy_id,
                )
                expected_groups[group_key] = expected_groups.get(group_key, 0.0) + expected
        for group_key in sorted(set(expected_groups) | set(actual_groups)):
            expected = expected_groups.get(group_key, 0.0)
            actual = actual_groups.get(group_key, 0.0)
            if not _close(expected, actual):
                category, symbol, side, owner_type, strategy_id = group_key
                component_mismatches.append(
                    {
                        "category": category,
                        "symbol": symbol,
                        "side": side,
                        "ownerType": owner_type,
                        "strategyId": strategy_id,
                        "expectedBillAmount": _rounded(expected),
                        "actualBillAmount": _rounded(actual),
                        "difference": _rounded(actual - expected),
                    }
                )

    flow_mismatches: list[dict[str, Any]] = []
    if equity is not None:
        if not _close(equity["netDeposits"], bill_net_deposits):
            flow_mismatches.append(
                {
                    "field": "netDeposits",
                    "equityValue": _rounded(equity["netDeposits"]),
                    "billValue": bill_net_deposits,
                    "difference": _rounded(equity["netDeposits"] - bill_net_deposits),
                }
            )
        if not _close(equity["otherNetCashFlows"], bill_other):
            flow_mismatches.append(
                {
                    "field": "otherNetCashFlows",
                    "equityValue": _rounded(equity["otherNetCashFlows"]),
                    "billValue": bill_other,
                    "difference": _rounded(
                        equity["otherNetCashFlows"] - bill_other
                    ),
                }
            )
    balanced = (
        not component_mismatches and not flow_mismatches
        if component_comparison_available and equity is not None
        else None
    )
    return {
        "available": True,
        "totals": totals,
        "tradingCashNet": trading_cash,
        "netDeposits": bill_net_deposits,
        "otherNetCashFlows": bill_other,
        "componentComparisonAvailable": component_comparison_available,
        "componentMismatches": component_mismatches,
        "flowMismatches": flow_mismatches,
        "balanced": balanced,
    }


def load_q45_fixture(path: str | Path) -> dict[str, Any]:
    """Read one local JSON Q45 fixture and attach its raw-file SHA-256."""

    path_text = str(path)
    if "://" in path_text:
        raise Q45AuditError("Q45 fixtures support local paths only")
    fixture_path = Path(path)
    try:
        raw = fixture_path.read_bytes()
        fixture = json.loads(raw.decode("utf-8"))
    except (OSError, UnicodeDecodeError, ValueError) as exc:
        raise Q45AuditError(f"cannot read local Q45 fixture: {exc}") from exc
    if not isinstance(fixture, dict):
        raise Q45AuditError("Q45 fixture root must be a JSON object")
    try:
        _json_copy(fixture, "Q45 fixture")
    except LedgerValidationError as exc:
        raise Q45AuditError(str(exc)) from exc
    fixture["fileSha256"] = digest_bytes(raw)
    return fixture


def audit_q45(fixture: Mapping[str, Any] | str | Path) -> dict[str, Any]:
    """Audit an offline Q45 export and return a fail-closed risk decision.

    Prices and cash flows come only from the supplied offline fixture. Actual
    net profit is computed from actual fill prices. Reference-price slippage is
    reported through an independent identity and is never subtracted a second
    time from actual net profit.

    Fixture fees are signed costs, so positive values are charges and negative
    values are rebates. Funding and bill amounts are signed equity changes, with
    positive receipts and negative payments. Every source requires an explicit
    completeness flag, metadata timestamp, and matching 64-character payload
    digest. Records carrying ``accountId`` or ``account`` must match the fixture
    account.
    Each fill's ``side`` names the owned position side and ``positionEffect``
    distinguishes opening from closing quantity. Realized and unrealized PnL use
    moving weighted-average cost. Funding is replayed at ``settledAt`` against
    the exact owner and side, with funding applied before fills that share the
    same timestamp.
    """

    if isinstance(fixture, (str, Path)):
        fixture_object = load_q45_fixture(fixture)
    elif isinstance(fixture, Mapping):
        try:
            fixture_object = _json_copy(dict(fixture), "Q45 fixture")
        except LedgerValidationError as exc:
            raise Q45AuditError(str(exc)) from exc
    else:
        raise Q45AuditError("fixture must be a mapping or local JSON path")
    if fixture_object.get("schemaVersion") != Q45_FIXTURE_SCHEMA_VERSION:
        raise Q45AuditError("unsupported Q45 fixture schema")
    mode = fixture_object.get("mode")
    if mode not in SUPPORTED_MODES:
        raise Q45AuditError(
            "Q45 mode must be 'offline_export' or 'deterministic_simulator'"
        )
    account_id = _q45_identifier(fixture_object.get("accountId"), "accountId")
    window = fixture_object.get("window")
    if not isinstance(window, Mapping):
        raise Q45AuditError("window must be an object")
    window_start = _q45_timestamp(window.get("start"), "window.start")
    window_end = _q45_timestamp(window.get("end"), "window.end")
    if window_end <= window_start:
        raise Q45AuditError("window.end must be after window.start")

    trusted, provenance, blockers = _inspect_q45_sources(
        fixture_object,
        window_end,
    )
    normalized: dict[str, Any] = {}

    if trusted.get("symbols"):
        try:
            normalized["symbols"] = _normalize_q45_symbols(
                fixture_object["symbols"]
            )
        except Q45AuditError as exc:
            trusted["symbols"] = False
            blockers.append(f"invalid_source:symbols:{exc}")
    symbols: dict[str, dict[str, Any]] | None = normalized.get("symbols")

    if trusted.get("equity"):
        try:
            normalized["equity"] = _normalize_q45_equity(
                fixture_object["equity"],
                account_id,
            )
        except Q45AuditError as exc:
            trusted["equity"] = False
            blockers.append(f"invalid_source:equity:{exc}")

    if trusted.get("fills"):
        try:
            normalized["fills"] = _normalize_q45_fills(
                fixture_object["fills"],
                symbols,
                window_start,
                window_end,
                account_id,
            )
        except Q45AuditError as exc:
            trusted["fills"] = False
            blockers.append(f"invalid_source:fills:{exc}")

    if trusted.get("positions"):
        try:
            normalized["positions"] = _normalize_q45_positions(
                fixture_object["positions"],
                symbols,
                account_id,
            )
        except Q45AuditError as exc:
            trusted["positions"] = False
            blockers.append(f"invalid_source:positions:{exc}")

    if trusted.get("funding"):
        try:
            normalized["funding"] = _normalize_q45_funding(
                fixture_object["funding"],
                symbols,
                window_start,
                window_end,
                account_id,
            )
        except Q45AuditError as exc:
            trusted["funding"] = False
            blockers.append(f"invalid_source:funding:{exc}")

    if trusted.get("bills"):
        try:
            normalized["bills"] = _normalize_q45_bills(
                fixture_object["bills"],
                symbols,
                window_start,
                window_end,
                account_id,
            )
        except Q45AuditError as exc:
            trusted["bills"] = False
            blockers.append(f"invalid_source:bills:{exc}")

    equity = normalized.get("equity") if trusted.get("equity") else None
    fills = normalized.get("fills", []) if trusted.get("fills") else None
    positions = (
        normalized.get("positions") if trusted.get("positions") else None
    )
    funding = normalized.get("funding", []) if trusted.get("funding") else None
    bills = normalized.get("bills", []) if trusted.get("bills") else None

    account_trading_net = None
    if equity is not None:
        account_trading_net = _rounded(
            equity["endingEquity"]
            - equity["startingEquity"]
            - equity["netDeposits"]
            - equity["otherNetCashFlows"]
        )
    account_summary = {
        "startingEquity": None if equity is None else _rounded(equity["startingEquity"]),
        "endingEquity": None if equity is None else _rounded(equity["endingEquity"]),
        "netDeposits": None if equity is None else _rounded(equity["netDeposits"]),
        "otherNetCashFlows": (
            None if equity is None else _rounded(equity["otherNetCashFlows"])
        ),
        "tradingNet": account_trading_net,
        "marginUsed": None if equity is None else _rounded(equity["marginUsed"]),
        "availableBalance": (
            None if equity is None else _rounded(equity["availableBalance"])
        ),
        "totalEquity": None if equity is None else _rounded(equity["totalEquity"]),
        "currency": None if equity is None else equity["currency"],
        "equityFormula": "endingEquity - startingEquity - netDeposits - otherNetCashFlows",
    }

    owner_rows: dict[tuple[str, str, str, str], dict[str, Any]] = {}
    pair_rows: dict[tuple[str, str], dict[str, Any]] = {}
    trade_accounting_complete = False
    if fills is not None and positions is not None and symbols is not None:
        try:
            owner_rows, pair_rows = _compute_q45_trade_accounting(
                fills,
                positions,
                symbols,
                funding,
            )
            trade_accounting_complete = True
        except Q45AuditError as exc:
            blockers.append(f"trade_accounting_error:{exc}")

    discovered_pairs: set[tuple[str, str]] = set(pair_rows)
    if fills is not None:
        discovered_pairs.update((fill["symbol"], fill["side"]) for fill in fills)
    if funding is not None:
        discovered_pairs.update(
            (entry["symbol"], entry["side"]) for entry in funding
        )
    if positions is not None:
        discovered_pairs.update(
            (position["symbol"], position["side"])
            for position in positions["startingPositions"]
            + positions["endingPositions"]
        )
    for pair in discovered_pairs:
        if pair not in pair_rows:
            multiplier = (
                None
                if symbols is None or pair[0] not in symbols
                else _rounded(symbols[pair[0]]["contractMultiplier"])
            )
            pair_rows[pair] = _null_q45_pair_row(
                pair[0],
                pair[1],
                available_balance=account_summary["availableBalance"],
                total_equity=account_summary["totalEquity"],
                multiplier=multiplier,
            )

    for row in pair_rows.values():
        row["availableBalance"] = account_summary["availableBalance"]
        row["totalEquity"] = account_summary["totalEquity"]
        row["contractMultiplier"] = (
            None
            if symbols is None or row["symbol"] not in symbols
            else _rounded(symbols[row["symbol"]]["contractMultiplier"])
        )

    metrics: dict[str, dict[str, Any]] = {}
    products: dict[str, dict[str, dict[str, Any]]] = {}
    for pair in sorted(pair_rows):
        row = copy.deepcopy(pair_rows[pair])
        metrics[f"{pair[0]}:{pair[1]}"] = row
        products.setdefault(pair[0], {})[pair[1]] = copy.deepcopy(row)

    try:
        strategies = _aggregate_q45_strategies(owner_rows)
    except Q45AuditError as exc:
        blockers.append(f"strategy_attribution_error:{exc}")
        strategies = {}
    if not trade_accounting_complete:
        discovered_owners: dict[str, dict[str, Any]] = {}
        if fills is not None:
            for fill in fills:
                discovered_owners[fill["strategyId"]] = {
                    "ownerType": fill["ownerType"],
                }
        if funding is not None:
            for entry in funding:
                discovered_owners[entry["strategyId"]] = {
                    "ownerType": entry["ownerType"],
                }
        for strategy_id, metadata in discovered_owners.items():
            if strategy_id in strategies:
                continue
            strategies[strategy_id] = {
                "strategyId": strategy_id,
                "ownerType": metadata["ownerType"],
                "costBasisMethod": "moving_weighted_average",
                "realizedPnl": None,
                "unrealizedPnl": None,
                "startingUnrealizedPnl": None,
                "openingFees": None,
                "closingFees": None,
                "settledFunding": None,
                "slippage": None,
                "periodGrossPnl": None,
                "actualNet": None,
                "marginUsed": None,
                "byProductSide": {},
            }

    bill_comparison: dict[str, Any] | None = None
    if bills is not None:
        bill_comparison = _compare_q45_bills(
            bills,
            owner_rows if trade_accounting_complete else {},
            equity,
            funding_available=funding is not None,
            trading_available=trade_accounting_complete,
        )
        if bill_comparison["componentMismatches"]:
            blockers.append("bill_component_mismatch")
        if bill_comparison["flowMismatches"]:
            blockers.append("bill_cash_flow_mismatch")

    attribution = {
        "accountTradingNet": account_trading_net,
        "strategyAttributedNet": None,
        "externalAttributedNet": None,
        "totalAttributedNet": None,
        "unexplainedDifference": None,
        "attributionResidual": None,
        "billCashTradingNet": (
            None if bill_comparison is None else bill_comparison["tradingCashNet"]
        ),
        "billExplainedTradingNet": None,
        "startingUnrealizedPnl": None,
        "endingUnrealizedPnl": None,
        "billVsAttributionDifference": None,
    }
    all_metrics_available = trade_accounting_complete and funding is not None
    if all_metrics_available:
        owner_values = list(owner_rows.values())
        strategy_attributed = _rounded(
            math.fsum(
                float(row["actualNet"])
                for row in owner_values
                if row["ownerType"] != "external"
            )
        )
        external_attributed = _rounded(
            math.fsum(
                float(row["actualNet"])
                for row in owner_values
                if row["ownerType"] == "external"
            )
        )
        total_attributed = _rounded(strategy_attributed + external_attributed)
        starting_unrealized = _rounded(
            math.fsum(row["startingUnrealizedPnl"] for row in owner_values)
        )
        ending_unrealized = _rounded(
            math.fsum(row["unrealizedPnl"] for row in owner_values)
        )
        attribution["strategyAttributedNet"] = strategy_attributed
        attribution["externalAttributedNet"] = external_attributed
        attribution["totalAttributedNet"] = total_attributed
        attribution["startingUnrealizedPnl"] = starting_unrealized
        attribution["endingUnrealizedPnl"] = ending_unrealized
        if account_trading_net is not None:
            attribution["attributionResidual"] = _rounded(
                account_trading_net - total_attributed
            )
            if not _close(account_trading_net, total_attributed):
                blockers.append("unexplained_attribution_difference")
        if bill_comparison is not None:
            bill_explained = _rounded(
                bill_comparison["tradingCashNet"]
                + ending_unrealized
                - starting_unrealized
            )
            attribution["billExplainedTradingNet"] = bill_explained
            attribution["billVsAttributionDifference"] = _rounded(
                bill_explained - total_attributed
            )
            if account_trading_net is not None:
                unexplained = _rounded(account_trading_net - bill_explained)
                attribution["unexplainedDifference"] = unexplained
                if not _close(account_trading_net, bill_explained):
                    blockers.append("unexplained_equity_bill_difference")

    aggregate_slippage: dict[str, Any] | None = None
    if trade_accounting_complete:
        numeric_pair_rows = list(pair_rows.values())
        opening_cost = _rounded(
            math.fsum(row["slippage"]["openingCost"] for row in numeric_pair_rows)
        )
        closing_cost = _rounded(
            math.fsum(row["slippage"]["closingCost"] for row in numeric_pair_rows)
        )
        total_cost = _rounded(opening_cost + closing_cost)
        reference_gross = _rounded(
            math.fsum(row["slippage"]["referenceGrossPnl"] for row in numeric_pair_rows)
        )
        invariants = [
            row["slippage"]["doubleDeductionInvariant"] for row in numeric_pair_rows
        ]
        if not numeric_pair_rows:
            slippage_invariant = True
        elif all(value is None for value in invariants):
            slippage_invariant = None
        else:
            slippage_invariant = all(
                value is True for value in invariants if value is not None
            )
        if funding is not None:
            fees = math.fsum(
                row["openingFees"] + row["closingFees"] for row in numeric_pair_rows
            )
            funding_total = math.fsum(
                float(row["settledFunding"]) for row in numeric_pair_rows
            )
            reference_before = _rounded(
                reference_gross + funding_total - fees
            )
            reference_after = _rounded(reference_before - total_cost)
            actual_net = attribution["totalAttributedNet"]
        else:
            reference_before = None
            reference_after = None
            actual_net = None
            slippage_invariant = None
        aggregate_slippage = {
            "cost": total_cost,
            "openingCost": opening_cost,
            "closingCost": closing_cost,
            "referenceGrossPnl": reference_gross,
            "referenceNetBeforeSlippage": reference_before,
            "referenceNetAfterSlippageOnce": reference_after,
            "actualNet": actual_net,
            "actualNetDeductsReferenceSlippageAgain": False,
            "doubleDeductionInvariant": slippage_invariant,
        }
        if slippage_invariant is False:
            blockers.append("slippage_double_deduction_invariant_failed")

    unsettled_funding = None
    if funding is not None:
        unsettled_entries = [entry for entry in funding if not entry["settled"]]
        unsettled_funding = {
            "count": len(unsettled_entries),
            "amount": _rounded(
                math.fsum(entry["amount"] for entry in unsettled_entries)
            ),
        }

    if bills is None:
        bills_summary = {
            "available": False,
            "totals": None,
            "tradingCashNet": None,
            "netDeposits": None,
            "otherNetCashFlows": None,
            "componentMismatches": None,
            "flowMismatches": None,
            "balanced": None,
        }
    else:
        if bill_comparison is None:
            raise Q45AuditError("bill reconciliation state is unavailable")
        bills_summary = copy.deepcopy(bill_comparison)

    equity_identity_holds = (
        None
        if equity is None
        else _close(
            equity["startingEquity"]
            + equity["netDeposits"]
            + equity["otherNetCashFlows"]
            + float(account_trading_net),
            equity["endingEquity"],
        )
    )
    attribution_balanced = (
        None
        if attribution["attributionResidual"] is None
        else _close(float(attribution["attributionResidual"]), 0.0)
    )
    bill_equity_balanced = (
        None
        if attribution["unexplainedDifference"] is None
        else _close(float(attribution["unexplainedDifference"]), 0.0)
    )
    invariants = {
        "equityIdentityHolds": equity_identity_holds,
        "slippageDoubleDeductionInvariant": (
            None
            if aggregate_slippage is None
            else aggregate_slippage["doubleDeductionInvariant"]
        ),
        "actualNetDeductsReferenceSlippageAgain": False,
        "accountAttributionBalanced": attribution_balanced,
        "equityBillReconciliationBalanced": bill_equity_balanced,
        "billsBalanced": (
            None if bill_comparison is None else bill_comparison["balanced"]
        ),
    }
    for invariant_name in (
        "equityIdentityHolds",
        "slippageDoubleDeductionInvariant",
        "accountAttributionBalanced",
        "equityBillReconciliationBalanced",
        "billsBalanced",
    ):
        if invariants[invariant_name] is False:
            blockers.append(f"invariant_failed:{invariant_name}")

    unique_blockers = sorted(set(blockers))
    data_complete = all(trusted.values()) and trade_accounting_complete
    risk_allowed = (
        data_complete
        and bill_comparison is not None
        and bill_comparison["balanced"] is True
        and attribution_balanced is True
        and bill_equity_balanced is True
        and invariants["slippageDoubleDeductionInvariant"] is True
        and not unique_blockers
    )
    status = "PASSED" if risk_allowed else "BLOCKED"
    fixture_digest = digest_json(fixture_object)
    return {
        "schemaVersion": Q45_AUDIT_SCHEMA_VERSION,
        "auditId": f"q45-{fixture_digest[:24]}",
        "status": status,
        "complete": data_complete,
        "dataComplete": data_complete,
        "riskAllowed": risk_allowed,
        "riskBlockers": unique_blockers,
        "mode": mode,
        "costBasisMethod": "moving_weighted_average",
        "accountId": account_id,
        "window": {
            "start": iso_utc(window_start),
            "end": iso_utc(window_end),
        },
        "account": account_summary,
        "metrics": metrics,
        "products": products,
        "strategies": strategies,
        "attribution": attribution,
        "slippage": aggregate_slippage,
        "unsettledFunding": unsettled_funding,
        "bills": bills_summary,
        "invariants": invariants,
        "blockers": unique_blockers,
        "provenance": {
            "fixtureDigest": fixture_digest,
            "fileSha256": fixture_object.get("fileSha256"),
            "mode": mode,
            "sources": provenance,
            "completeness": {
                source_name: trusted.get(source_name, False)
                for source_name in Q45_SOURCE_NAMES
            },
        },
    }


def simulate_q45_fixture(
    *,
    starting_equity: Any = 1000.0,
    net_deposits: Any = 50.0,
    other_net_cash_flows: Any = -2.0,
    window_start: Any = "2026-12-17T00:00:00Z",
    window_end: Any = "2026-12-17T01:00:00Z",
    account_id: str = "offline-q45-sim",
) -> dict[str, Any]:
    """Build a deterministic two-sided offline Q45 fixture.

    The fixture includes profitable and losing long/short attribution, explicit
    opening/closing fees, settled and unsettled funding, price improvement and
    adverse execution against references, and one isolated external position.
    """

    start_moment = _q45_timestamp(window_start, "window_start")
    end_moment = _q45_timestamp(window_end, "window_end")
    if end_moment <= start_moment:
        raise Q45AuditError("window_end must be after window_start")
    start_capital = _q45_number(starting_equity, "starting_equity")
    deposits = _q45_number(net_deposits, "net_deposits")
    other_flows = _q45_number(other_net_cash_flows, "other_net_cash_flows")
    normalized_account_id = _q45_identifier(account_id, "account_id")
    duration = end_moment - start_moment

    def at_fraction(fraction: float) -> str:
        return iso_utc(start_moment + duration * fraction)

    fill_times = {
        "long_open_one": at_fraction(0.15),
        "long_open_two": at_fraction(0.48),
        "short_open": at_fraction(0.25),
        "long_close": at_fraction(0.35),
        "short_close": at_fraction(0.60),
        "external_open": at_fraction(0.55),
    }
    funding_times = {
        "long": at_fraction(0.75),
        "short": at_fraction(0.50),
        "external_unsettled": at_fraction(0.75),
    }
    bill_times = {
        "long_close": at_fraction(0.36),
        "short_close": at_fraction(0.61),
        "long_open": at_fraction(0.16),
        "short_open": at_fraction(0.26),
        "external_open": at_fraction(0.56),
        "funding_long": at_fraction(0.76),
        "funding_short": at_fraction(0.51),
        "deposit": at_fraction(0.70),
        "other": at_fraction(0.71),
    }

    symbols = {
        "BTC": {"contractMultiplier": 1.0, "currency": "USDT"},
        "ETH": {"contractMultiplier": 1.0, "currency": "USDT"},
    }
    fills = [
        {
            "fillId": "sim-fill-long-open-1",
            "orderId": "sim-order-long-1",
            "exchangeTradeId": "sim-trade-1",
            "filledAt": fill_times["long_open_one"],
            "sequence": 1,
            "symbol": "BTC",
            "side": "long",
            "positionEffect": "open",
            "quantity": 2.0,
            "price": 101.0,
            "referencePrice": 100.0,
            "openingFee": 0.2,
            "closingFee": 0.0,
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "fillId": "sim-fill-short-open",
            "orderId": "sim-order-short-1",
            "exchangeTradeId": "sim-trade-2",
            "filledAt": fill_times["short_open"],
            "sequence": 2,
            "symbol": "BTC",
            "side": "short",
            "positionEffect": "open",
            "quantity": 1.0,
            "price": 110.0,
            "referencePrice": 109.0,
            "openingFee": 0.15,
            "closingFee": 0.0,
            "strategyId": "btc-short",
            "ownership": "strategy",
        },
        {
            "fillId": "sim-fill-long-close",
            "orderId": "sim-order-long-close",
            "exchangeTradeId": "sim-trade-3",
            "filledAt": fill_times["long_close"],
            "sequence": 3,
            "symbol": "BTC",
            "side": "long",
            "positionEffect": "close",
            "quantity": 1.0,
            "price": 112.0,
            "referencePrice": 111.0,
            "openingFee": 0.0,
            "closingFee": 0.1,
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "fillId": "sim-fill-long-open-2",
            "orderId": "sim-order-long-2",
            "exchangeTradeId": "sim-trade-4",
            "filledAt": fill_times["long_open_two"],
            "sequence": 4,
            "symbol": "BTC",
            "side": "long",
            "positionEffect": "open",
            "quantity": 1.0,
            "price": 105.0,
            "referencePrice": 104.0,
            "openingFee": 0.1,
            "closingFee": 0.0,
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "fillId": "sim-fill-short-close",
            "orderId": "sim-order-short-close",
            "exchangeTradeId": "sim-trade-5",
            "filledAt": fill_times["short_close"],
            "sequence": 5,
            "symbol": "BTC",
            "side": "short",
            "positionEffect": "close",
            "quantity": 1.0,
            "price": 108.0,
            "referencePrice": 107.0,
            "openingFee": 0.0,
            "closingFee": 0.15,
            "strategyId": "btc-short",
            "ownership": "strategy",
        },
        {
            "fillId": "sim-fill-external-open",
            "orderId": "sim-order-external",
            "exchangeTradeId": "sim-trade-6",
            "filledAt": fill_times["external_open"],
            "sequence": 6,
            "symbol": "ETH",
            "side": "long",
            "positionEffect": "open",
            "quantity": 1.0,
            "price": 201.0,
            "referencePrice": 200.0,
            "openingFee": 0.2,
            "closingFee": 0.0,
            "strategyId": "external_unowned",
            "ownership": "external",
        },
    ]
    positions = {
        "startingPositions": [],
        "endingPositions": [
            {
                "positionId": "sim-position-btc-long",
                "symbol": "BTC",
                "side": "long",
                "quantity": 2.0,
                "avgEntryPrice": 103.0,
                "markPrice": 115.0,
                "marginUsed": 30.0,
                "strategyId": "btc-long",
                "ownership": "strategy",
            },
            {
                "positionId": "sim-position-eth-external",
                "symbol": "ETH",
                "side": "long",
                "quantity": 1.0,
                "avgEntryPrice": 201.0,
                "markPrice": 205.0,
                "marginUsed": 10.0,
                "strategyId": "external_unowned",
                "ownership": "external",
            },
        ],
    }
    funding = [
        {
            "fundingId": "sim-funding-long",
            "settledAt": funding_times["long"],
            "symbol": "BTC",
            "side": "long",
            "amount": 0.5,
            "settled": True,
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "fundingId": "sim-funding-short",
            "settledAt": funding_times["short"],
            "symbol": "BTC",
            "side": "short",
            "amount": -0.4,
            "settled": True,
            "strategyId": "btc-short",
            "ownership": "strategy",
        },
        {
            "fundingId": "sim-funding-external-unsettled",
            "settledAt": funding_times["external_unsettled"],
            "symbol": "ETH",
            "side": "long",
            "amount": -0.25,
            "settled": False,
            "strategyId": "external_unowned",
            "ownership": "external",
        },
    ]
    bills = [
        {
            "billId": "sim-bill-trade-long",
            "occurredAt": bill_times["long_close"],
            "category": "trade_pnl",
            "amount": 11.0,
            "symbol": "BTC",
            "side": "long",
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-trade-short",
            "occurredAt": bill_times["short_close"],
            "category": "trade_pnl",
            "amount": 2.0,
            "symbol": "BTC",
            "side": "short",
            "strategyId": "btc-short",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-open-fee-long-1",
            "occurredAt": bill_times["long_open"],
            "category": "opening_fee",
            "amount": -0.2,
            "symbol": "BTC",
            "side": "long",
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-open-fee-long-2",
            "occurredAt": bill_times["long_open"],
            "category": "opening_fee",
            "amount": -0.1,
            "symbol": "BTC",
            "side": "long",
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-open-fee-short",
            "occurredAt": bill_times["short_open"],
            "category": "opening_fee",
            "amount": -0.15,
            "symbol": "BTC",
            "side": "short",
            "strategyId": "btc-short",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-open-fee-external",
            "occurredAt": bill_times["external_open"],
            "category": "opening_fee",
            "amount": -0.2,
            "symbol": "ETH",
            "side": "long",
            "strategyId": "external_unowned",
            "ownership": "external",
        },
        {
            "billId": "sim-bill-close-fee-long",
            "occurredAt": bill_times["long_close"],
            "category": "closing_fee",
            "amount": -0.1,
            "symbol": "BTC",
            "side": "long",
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-close-fee-short",
            "occurredAt": bill_times["short_close"],
            "category": "closing_fee",
            "amount": -0.15,
            "symbol": "BTC",
            "side": "short",
            "strategyId": "btc-short",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-funding-long",
            "occurredAt": bill_times["funding_long"],
            "category": "funding",
            "amount": 0.5,
            "symbol": "BTC",
            "side": "long",
            "strategyId": "btc-long",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-funding-short",
            "occurredAt": bill_times["funding_short"],
            "category": "funding",
            "amount": -0.4,
            "symbol": "BTC",
            "side": "short",
            "strategyId": "btc-short",
            "ownership": "strategy",
        },
        {
            "billId": "sim-bill-deposit",
            "occurredAt": bill_times["deposit"],
            "category": "deposit",
            "amount": deposits,
        },
        {
            "billId": "sim-bill-other",
            "occurredAt": bill_times["other"],
            "category": "other",
            "amount": other_flows,
        },
    ]
    trading_net = 40.2
    ending_equity = start_capital + deposits + other_flows + trading_net
    account_margin = 40.0
    available_balance = ending_equity - account_margin
    if available_balance < 0:
        raise Q45AuditError("simulated ending equity cannot cover account margin")
    equity = {
        "accountId": normalized_account_id,
        "startingEquity": start_capital,
        "endingEquity": ending_equity,
        "netDeposits": deposits,
        "otherNetCashFlows": other_flows,
        "marginUsed": account_margin,
        "availableBalance": available_balance,
        "totalEquity": ending_equity,
        "currency": "USDT",
    }
    for row in fills + funding + bills:
        row["accountId"] = normalized_account_id
    for row in positions["startingPositions"] + positions["endingPositions"]:
        row["accountId"] = normalized_account_id
    end_iso = iso_utc(end_moment)
    payloads = {
        "equity": equity,
        "bills": bills,
        "positions": positions,
        "funding": funding,
        "fills": fills,
        "symbols": symbols,
    }
    sources = {
        source_name: {
            "sourceTimestamp": end_iso,
            "digest": digest_json(payload),
        }
        for source_name, payload in payloads.items()
    }
    return {
        "schemaVersion": Q45_FIXTURE_SCHEMA_VERSION,
        "mode": "deterministic_simulator",
        "accountId": normalized_account_id,
        "window": {
            "start": iso_utc(start_moment),
            "end": end_iso,
        },
        "sources": sources,
        "completeness": {
            source_name: True for source_name in Q45_SOURCE_NAMES
        },
        "equity": equity,
        "bills": bills,
        "positions": positions,
        "funding": funding,
        "fills": fills,
        "symbols": symbols,
    }



