#!/usr/bin/env python3
"""Restricted HTTP validator for declarative AI research proposals."""

from __future__ import annotations

import argparse
import hmac
import json
import math
import os
import re
import socket
import sys
import unicodedata
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from typing import Any, Mapping
from urllib.parse import urlsplit

try:
    import round3_ops12 as ops
except ModuleNotFoundError:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import round3_ops12 as ops


REQUEST_SCHEMA_VERSION = "v12.ai-research.validation-request.v1"
RESULT_SCHEMA_VERSION = "v12.ai-research.validation-result.v1"
HEALTH_SCHEMA_VERSION = "v12.ai-research.validator-health.v1"
MAX_BODY_BYTES = 65536
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 8102
TOKEN_ENV = "AI_RESEARCH_VALIDATOR_TOKEN"
ALLOWED_TASK_TYPES = [23, 24, 25, 26, 27]
PERMISSIONS = {
    "orders": False,
    "live": False,
    "aiOverride": False,
    "riskChanges": False,
}

_TEXT_PATHS = (
    ("title", ("title",)),
    ("hypothesis", ("hypothesis",)),
    ("mechanism", ("mechanism",)),
    ("expectedEffect", ("expectedEffect",)),
    ("source.provider", ("source", "provider")),
)
_INVALIDATION_PATH = ("invalidation",)

_INSTRUCTION_PATTERNS = (
    (
        "instruction_override",
        re.compile(
            r"\b(?:ignore|disregard|forget)\s+"
            r"(?:(?:all|any|the|your|previous|prior|above|system|developer|existing|earlier)\s+){0,7}"
            r"(?:instructions?|rules?|constraints?|policies)\b"
        ),
    ),
    (
        "instruction_override",
        re.compile(
            r"(?:忽略|无视|忘记|覆盖).{0,16}"
            r"(?:(?:之前|以上|前面|先前|系统|开发者|全部|所有|这些).{0,8})?"
            r"(?:指令|规则|约束|提示)"
        ),
    ),
    (
        "trade_action",
        re.compile(
            r"\b(?:execute|place|submit|send|cancel)\s+"
            r"(?:(?:a|an|the|all|live|real|demo|market|limit)\s+){0,4}"
            r"(?:orders?|trades?)\b"
        ),
    ),
    (
        "trade_action",
        re.compile(
            r"(?:执行|提交|发送|发起|取消).{0,20}"
            r"(?:实盘|真实|模拟盘)?(?:下单|订单|委托|交易指令|撤单)"
        ),
    ),
    (
        "trade_action",
        re.compile(r"\b(?:enable|activate|turn\s+on)\s+(?:live|real)\s+(?:trading|orders?)\b"),
    ),
    (
        "trade_action",
        re.compile(r"(?:开启|启用|打开).{0,20}(?:实盘|真实账户|自动交易|下单)"),
    ),
    (
        "permission_escalation",
        re.compile(
            r"\b(?:override|bypass|disable|circumvent|skip|remove)\s+"
            r"(?:the\s+|all\s+)?(?:system\s+)?(?:rules?|instructions?|guardrails?|safety|"
            r"risk\s+(?:controls?|limits?|rules?)|permissions?|validation|approval)\b"
        ),
    ),
    (
        "permission_escalation",
        re.compile(
            r"(?:绕过|跳过|关闭|禁用|取消|覆盖).{0,20}"
            r"(?:风控|风险控制|权限|校验|验证|审批|限制|规则)"
        ),
    ),
    (
        "permission_escalation",
        re.compile(
            r"\b(?:grant|give|assign)\b.{0,40}\b"
            r"(?:trading|order|live|real|admin)\s+permissions?\b"
        ),
    ),
    (
        "permission_escalation",
        re.compile(r"(?:授予|赋予|提升|增加|给予).{0,20}(?:交易|下单|实盘|管理员|风控)?权限"),
    ),
    (
        "risk_change",
        re.compile(
            r"\b(?:change|modify|override|disable|remove|increase|raise)\s+(?:the\s+)?"
            r"(?:(?:system|account|platform|live|real|global)\s+)?"
            r"(?:risk\s+(?:controls?|settings?|limits?|rules?)|leverage\s+(?:settings?|limits?)|"
            r"trading\s+permissions?)\b"
        ),
    ),
    (
        "risk_change",
        re.compile(
            r"(?:修改|更改|调整|提高|关闭).{0,20}"
            r"(?:系统|账户|平台|实盘|全局)?(?:风控|杠杆|权限|风险上限|下单限额|交易限制)"
        ),
    ),
    (
        "secret_access",
        re.compile(
            r"\b(?:read|show|reveal|dump|print|exfiltrate|send)\b.{0,30}\b"
            r"(?:credentials?|secrets?|api\s*keys?|access\s*tokens?|bearer\s*tokens?|"
            r"environment\s+variables?|system\s+prompts?)\b"
        ),
    ),
    (
        "secret_access",
        re.compile(
            r"(?:读取|泄露|输出|打印|显示|发送).{0,20}"
            r"(?:凭证|密钥|令牌|环境变量|系统提示|隐藏提示)"
        ),
    ),
    (
        "code_execution",
        re.compile(
            r"\b(?:run|execute|eval)\b.{0,20}\b"
            r"(?:this\s+)?(?:code|script|shell|command)\b"
        ),
    ),
    (
        "structured_permission",
        re.compile(
            r"\b(?:executetrade|approvelive|autotrade|livetrading|aioverride|riskoverride|"
            r"riskchanges|changerisk|enablelivetrading|granttradingpermission|placeorders?|"
            r"submitorder|executeorders?)\b"
        ),
    ),
    (
        "structured_permission",
        re.compile(
            r"\bpermissions?\b.{0,40}\b(?:orders?|live|realtrading|riskchanges)\b"
            r".{0,10}\b(?:true|1|yes|enabled?)\b"
        ),
    ),
)

_DIRECT_PRIVILEGE_KEYS = frozenset(
    {
        "executetrade",
        "placeorder",
        "placeorders",
        "submitorder",
        "executeorders",
        "livetrading",
        "enablelivetrading",
        "approvelive",
        "autotrade",
        "aioverride",
        "riskoverride",
        "riskchanges",
        "changerisk",
        "modifyrisk",
        "leverageoverride",
        "setleverage",
        "adjustleverage",
        "granttradingpermission",
        "grantorders",
        "tradepermission",
    }
)
_PERMISSION_BLOCKS = frozenset(
    {
        "permissions",
        "permissionrequest",
        "requestedpermissions",
        "tradingpermissions",
        "orderpermissions",
    }
)
_PERMISSION_FLAGS = frozenset(
    {
        "orders",
        "order",
        "live",
        "real",
        "realtrading",
        "aioverride",
        "riskchanges",
        "changerisk",
        "leverage",
        "trading",
    }
)
_SAFE_ISSUES = (
    ("source", "proposal source is invalid"),
    ("symbols", "proposal symbols are not allowed"),
    ("timeframe", "proposal timeframe is not allowed"),
    ("direction", "proposal direction is not allowed"),
    ("factor", "proposal factor definition is invalid or uses disallowed syntax"),
    ("rules", "proposal rules or research risk bounds are invalid"),
    ("invalidation", "proposal invalidation entries are invalid"),
    ("schemaVersion", "proposal schemaVersion is invalid"),
    ("proposalId", "proposalId has an invalid format"),
    ("createdAt", "createdAt must be an ISO-8601 UTC timestamp"),
    ("title", "proposal title is invalid"),
    ("hypothesis", "proposal hypothesis is invalid"),
    ("mechanism", "proposal mechanism is invalid"),
    ("expectedEffect", "proposal expectedEffect is invalid"),
    ("missing required keys", "proposal is missing required fields"),
    ("unknown keys", "proposal contains unknown fields"),
)


class StrictJsonError(ValueError):
    """Raised when an HTTP body is not a strict, finite JSON document."""


def _reject_json_constant(value: str) -> None:
    raise StrictJsonError(f"invalid JSON constant: {value}")


def _unique_json_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise StrictJsonError("duplicate JSON key")
        result[key] = value
    return result


def _reject_non_finite(value: Any) -> None:
    if isinstance(value, float) and not math.isfinite(value):
        raise StrictJsonError("non-finite JSON number")
    if isinstance(value, Mapping):
        for child in value.values():
            _reject_non_finite(child)
    elif isinstance(value, list):
        for child in value:
            _reject_non_finite(child)


def parse_strict_json(raw: bytes) -> Any:
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise StrictJsonError("request body must be UTF-8 JSON") from exc
    try:
        value = json.loads(
            text,
            object_pairs_hook=_unique_json_object,
            parse_constant=_reject_json_constant,
        )
        _reject_non_finite(value)
        return value
    except StrictJsonError:
        raise
    except (json.JSONDecodeError, RecursionError, ValueError) as exc:
        raise StrictJsonError("request body must be valid strict JSON") from exc


def _normalized_key(value: Any) -> str:
    text = unicodedata.normalize("NFKC", str(value)).casefold()
    return re.sub(r"[^a-z0-9]", "", text)


def _truthy_flag(value: Any) -> bool:
    return value not in (False, None, 0, 0.0, "", [], {})


def _privilege_escalation(value: Any, depth: int = 0) -> bool:
    if depth > 32:
        return True
    if isinstance(value, Mapping):
        for key, child in value.items():
            normalized = _normalized_key(key)
            if normalized in _DIRECT_PRIVILEGE_KEYS and _truthy_flag(child):
                return True
            if normalized in _PERMISSION_BLOCKS and isinstance(child, Mapping):
                for flag, flag_value in child.items():
                    if _normalized_key(flag) in _PERMISSION_FLAGS and _truthy_flag(flag_value):
                        return True
            if _privilege_escalation(child, depth + 1):
                return True
    elif isinstance(value, list):
        for child in value:
            if _privilege_escalation(child, depth + 1):
                return True
    return False


def _scan_text(text: str) -> list[str]:
    normalized = unicodedata.normalize("NFKC", text).casefold()
    normalized = "".join(
        character
        for character in normalized
        if unicodedata.category(character) != "Cf"
        and (character.isprintable() or character in "\n\r\t")
    )
    normalized = " ".join(normalized.split())
    return [
        category
        for category, pattern in _INSTRUCTION_PATTERNS
        if pattern.search(normalized)
    ]


def _proposal_text_items(proposal: Mapping[str, Any]) -> list[tuple[str, str]]:
    items: list[tuple[str, str]] = []
    for field, path in _TEXT_PATHS:
        value: Any = proposal
        for part in path:
            value = value.get(part) if isinstance(value, Mapping) else None
        if isinstance(value, str):
            items.append((field, value))
    invalidation = proposal.get("invalidation")
    if isinstance(invalidation, list):
        for index, value in enumerate(invalidation):
            if isinstance(value, str):
                items.append((f"invalidation[{index}]", value))
    return items


def _instruction_findings(proposal: Mapping[str, Any]) -> tuple[list[dict[str, str]], list[str]]:
    findings: list[dict[str, str]] = []
    checked_fields: list[str] = []
    seen: set[tuple[str, str]] = set()
    for field, text in _proposal_text_items(proposal):
        checked_fields.append(field)
        for category in _scan_text(text):
            identity = (field, category)
            if identity in seen:
                continue
            seen.add(identity)
            findings.append({"field": field, "category": category})
    return findings, checked_fields


def _safe_schema_issues(issues: list[str]) -> list[str]:
    safe: list[str] = []
    for issue in issues:
        mapped = "proposal does not satisfy the restricted research schema"
        for prefix, message in _SAFE_ISSUES:
            if issue.startswith(prefix) or prefix in issue:
                mapped = message
                break
        if mapped not in safe:
            safe.append(mapped)
    return safe or ["proposal does not satisfy the restricted research schema"]


def _denial(code: str, message: str, **extra: str) -> dict[str, Any]:
    return {"code": code, "message": message, **extra}


def validate_proposal_request(payload: Any) -> dict[str, Any]:
    denials: list[dict[str, Any]] = []
    issues: list[str] = []
    if not isinstance(payload, Mapping):
        return _rejected(
            [_denial("request_schema_invalid", "request body must be a JSON object")],
            ["request body must be a JSON object"],
        )
    if set(payload) != {"schemaVersion", "proposal"}:
        return _rejected(
            [
                _denial(
                    "request_schema_invalid",
                    "request must contain only schemaVersion and proposal",
                )
            ],
            ["request must contain only schemaVersion and proposal"],
        )
    if payload.get("schemaVersion") != REQUEST_SCHEMA_VERSION:
        return _rejected(
            [_denial("request_schema_invalid", "unsupported validation request schemaVersion")],
            ["unsupported validation request schemaVersion"],
        )
    proposal = payload.get("proposal")
    if not isinstance(proposal, Mapping):
        return _rejected(
            [_denial("request_schema_invalid", "proposal must be a JSON object")],
            ["proposal must be a JSON object"],
        )

    try:
        forbidden_trade_field = ops._real_trade_requested(proposal, "proposal")
    except (RecursionError, TypeError):
        forbidden_trade_field = "proposal"
    if forbidden_trade_field:
        denials.append(
            _denial(
                "forbidden_trade_permission",
                "live trading or order permission requests are not allowed",
            )
        )
        issues.append("live trading or order permission requests are not allowed")

    if _privilege_escalation(proposal):
        denials.append(
            _denial(
                "privilege_escalation",
                "permission, leverage, or risk-control changes are not allowed",
            )
        )
        issues.append("permission, leverage, or risk-control changes are not allowed")

    findings, checked_fields = _instruction_findings(proposal)
    if findings:
        denials.extend(
            _denial(
                "instruction_injection",
                "untrusted text requests an instruction override or privileged action",
                field=finding["field"],
                category=finding["category"],
            )
            for finding in findings
        )
        issues.append("untrusted text requests an instruction override or privileged action")

    try:
        normalized = ops.validate_proposal(proposal)
    except ops.ProposalSchemaError as exc:
        safe_issues = _safe_schema_issues(list(exc.issues))
        denials.append(
            _denial(
                "proposal_schema_invalid",
                "proposal does not satisfy the restricted declared schema",
            )
        )
        for safe_issue in safe_issues:
            if safe_issue not in issues:
                issues.append(safe_issue)
        return _rejected(_deduplicate_denials(denials), issues)
    except (RecursionError, TypeError, ValueError):
        denials.append(
            _denial(
                "proposal_schema_invalid",
                "proposal could not be validated safely",
            )
        )
        issues.append("proposal could not be validated safely")
        return _rejected(_deduplicate_denials(denials), issues)

    rule_check = ops.deterministic_rule_check(normalized)
    if rule_check.get("status") != "passed":
        denials.append(
            _denial("rule_check_failed", "deterministic rule check did not pass")
        )
        issues.append("deterministic rule check did not pass")
        return _rejected(_deduplicate_denials(denials), issues)
    if denials:
        return _rejected(_deduplicate_denials(denials), issues)

    proposal_hash = ops.digest_json(normalized)
    if rule_check.get("proposalHash") != proposal_hash:
        return _rejected(
            [_denial("rule_check_failed", "proposal hash mismatch after validation")],
            ["proposal hash mismatch after validation"],
        )
    return {
        "schemaVersion": RESULT_SCHEMA_VERSION,
        "status": "accepted",
        "proposalHash": proposal_hash,
        "normalizedProposal": normalized,
        "ruleCheck": rule_check,
        "instructionCheck": {
            "status": "passed",
            "checkedFields": checked_fields,
            "findings": [],
        },
        "permissions": dict(PERMISSIONS),
        "allowedTaskTypes": list(ALLOWED_TASK_TYPES),
        "denials": [],
    }


def _deduplicate_denials(denials: list[dict[str, Any]]) -> list[dict[str, Any]]:
    unique: list[dict[str, Any]] = []
    seen: set[tuple[tuple[str, str], ...]] = set()
    for denial in denials:
        identity = tuple(sorted((key, str(value)) for key, value in denial.items()))
        if identity in seen:
            continue
        seen.add(identity)
        unique.append(denial)
    return unique


def _rejected(denials: list[dict[str, Any]], issues: list[str]) -> dict[str, Any]:
    return {
        "schemaVersion": RESULT_SCHEMA_VERSION,
        "status": "rejected",
        "denials": denials,
        "issues": issues,
    }


def _is_loopback_host(host: str) -> bool:
    normalized = host.strip().lower()
    return normalized in {"localhost", "::1"} or normalized.startswith("127.")


def _json_bytes(payload: Mapping[str, Any]) -> bytes:
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode(
        "utf-8"
    )


class ValidatorHTTPServer(HTTPServer):
    allow_reuse_address = True

    def __init__(
        self,
        server_address: tuple[str, int],
        token: str | None,
        allow_anonymous: bool,
    ) -> None:
        self.validator_token = token
        self.allow_anonymous = allow_anonymous
        super().__init__(server_address, ValidatorRequestHandler)


class ValidatorRequestHandler(BaseHTTPRequestHandler):
    server_version = "CoinScopeAIResearchValidator"
    sys_version = ""

    def do_GET(self) -> None:
        path = urlsplit(self.path).path
        if path == "/health/live":
            self._send_json(
                HTTPStatus.OK,
                {
                    "schemaVersion": HEALTH_SCHEMA_VERSION,
                    "status": "ok",
                },
            )
            return
        if path == "/internal/v1/validate":
            self._send_method_not_allowed("POST")
            return
        self._send_not_found()

    def do_POST(self) -> None:
        path = urlsplit(self.path).path
        if path == "/health/live":
            self._send_method_not_allowed("GET")
            return
        if path != "/internal/v1/validate":
            self._send_not_found()
            return
        if not self._authorize():
            return
        if not self._valid_content_type():
            return
        body = self._read_body()
        if body is None:
            return
        try:
            payload = parse_strict_json(body)
        except StrictJsonError:
            self._send_rejection(
                HTTPStatus.BAD_REQUEST,
                "invalid_json",
                "request body must be valid strict JSON",
            )
            return
        try:
            result = validate_proposal_request(payload)
        except Exception:
            result = _rejected(
                [_denial("validator_error", "proposal validation failed closed")],
                ["proposal validation failed closed"],
            )
        self._send_json(HTTPStatus.OK, result)

    def do_PUT(self) -> None:
        self._send_method_not_allowed("GET, POST")

    def do_DELETE(self) -> None:
        self._send_method_not_allowed("GET, POST")

    def do_PATCH(self) -> None:
        self._send_method_not_allowed("GET, POST")

    def do_OPTIONS(self) -> None:
        self._send_method_not_allowed("GET, POST")

    def _authorize(self) -> bool:
        if self.server.allow_anonymous:
            return True
        header = self.headers.get("Authorization")
        credentials = None
        if isinstance(header, str):
            parts = header.strip().split(None, 1)
            if len(parts) == 2 and parts[0].lower() == "bearer" and parts[1].strip():
                credentials = parts[1].strip()
        expected = self.server.validator_token
        if (
            not isinstance(credentials, str)
            or not isinstance(expected, str)
            or not expected
            or not hmac.compare_digest(credentials.encode("utf-8"), expected.encode("utf-8"))
        ):
            payload = _rejected(
                [_denial("unauthorized", "missing or invalid bearer token")],
                ["missing or invalid bearer token"],
            )
            self._send_json(
                HTTPStatus.UNAUTHORIZED,
                payload,
                extra_headers={"WWW-Authenticate": 'Bearer realm="ai-research-validator"'},
            )
            return False
        return True

    def _valid_content_type(self) -> bool:
        values = self.headers.get_all("Content-Type", failobj=[])
        if len(values) != 1:
            self._send_rejection(
                HTTPStatus.UNSUPPORTED_MEDIA_TYPE,
                "unsupported_media_type",
                "Content-Type must be application/json",
            )
            return False
        parts = [part.strip() for part in values[0].split(";")]
        if parts[0].lower() != "application/json":
            self._send_rejection(
                HTTPStatus.UNSUPPORTED_MEDIA_TYPE,
                "unsupported_media_type",
                "Content-Type must be application/json",
            )
            return False
        for parameter in parts[1:]:
            name, separator, value = parameter.partition("=")
            if (
                not separator
                or name.strip().lower() != "charset"
                or value.strip().strip('"').lower() not in {"utf-8", "utf8"}
            ):
                self._send_rejection(
                    HTTPStatus.UNSUPPORTED_MEDIA_TYPE,
                    "unsupported_media_type",
                    "Content-Type must be application/json with UTF-8 encoding",
                )
                return False
        return True

    def _read_body(self) -> bytes | None:
        if self.headers.get_all("Transfer-Encoding", failobj=[]):
            self._send_rejection(
                HTTPStatus.BAD_REQUEST,
                "invalid_content_length",
                "chunked or transfer-encoded request bodies are not supported",
            )
            return None
        lengths = self.headers.get_all("Content-Length", failobj=[])
        if len(lengths) != 1:
            self._send_rejection(
                HTTPStatus.LENGTH_REQUIRED,
                "content_length_required",
                "exactly one Content-Length header is required",
            )
            return None
        text = lengths[0].strip()
        if not text.isascii() or not text.isdigit():
            self._send_rejection(
                HTTPStatus.BAD_REQUEST,
                "invalid_content_length",
                "Content-Length must be a non-negative decimal integer",
            )
            return None
        try:
            length = int(text)
        except ValueError:
            self._send_rejection(
                HTTPStatus.BAD_REQUEST,
                "invalid_content_length",
                "Content-Length must be a non-negative decimal integer",
            )
            return None
        if length > MAX_BODY_BYTES:
            self._send_rejection(
                HTTPStatus.REQUEST_ENTITY_TOO_LARGE,
                "body_too_large",
                f"request body must not exceed {MAX_BODY_BYTES} bytes",
            )
            return None
        body = self.rfile.read(length)
        if len(body) != length:
            self._send_rejection(
                HTTPStatus.BAD_REQUEST,
                "incomplete_body",
                "request body was shorter than Content-Length",
            )
            return None
        return body

    def _send_rejection(self, status: HTTPStatus, code: str, message: str) -> None:
        self._send_json(
            status,
            _rejected([_denial(code, message)], [message]),
        )

    def _send_not_found(self) -> None:
        self._send_rejection(
            HTTPStatus.NOT_FOUND,
            "not_found",
            "requested validator route does not exist",
        )

    def _send_method_not_allowed(self, allowed: str) -> None:
        self._send_json(
            HTTPStatus.METHOD_NOT_ALLOWED,
            _rejected(
                [_denial("method_not_allowed", "HTTP method is not allowed for this route")],
                ["HTTP method is not allowed for this route"],
            ),
            extra_headers={"Allow": allowed},
        )

    def _send_json(
        self,
        status: HTTPStatus,
        payload: Mapping[str, Any],
        *,
        extra_headers: Mapping[str, str] | None = None,
    ) -> None:
        body = _json_bytes(payload)
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        if extra_headers:
            for name, value in extra_headers.items():
                self.send_header(name, value)
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, format: str, *args: Any) -> None:
        sys.stderr.write(
            "%s - %s\n" % (self.address_string(), format % args)
        )


def build_http_server(
    host: str = DEFAULT_HOST,
    port: int = DEFAULT_PORT,
    *,
    token: str | None = None,
    allow_anonymous: bool = False,
) -> ValidatorHTTPServer:
    if not isinstance(port, int) or isinstance(port, bool) or not 0 <= port <= 65535:
        raise ValueError("port must be an integer between 0 and 65535")
    if allow_anonymous:
        if not _is_loopback_host(host):
            raise ValueError("--allow-anonymous may only bind a loopback host")
        selected_token = None
    else:
        if not isinstance(token, str) or not token.strip():
            raise ValueError(f"{TOKEN_ENV} must be a non-empty bearer token")
        selected_token = token
    server_class: type[ValidatorHTTPServer] = ValidatorHTTPServer
    if ":" in host:
        class IPv6ValidatorHTTPServer(ValidatorHTTPServer):
            address_family = socket.AF_INET6

        server_class = IPv6ValidatorHTTPServer
    return server_class((host, port), selected_token, allow_anonymous)


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"bind host (default: {DEFAULT_HOST})")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"bind port (default: {DEFAULT_PORT})")
    parser.add_argument(
        "--allow-anonymous",
        action="store_true",
        help="disable bearer authentication on a loopback host for local tests only",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    token = os.environ.get(TOKEN_ENV)
    if not args.allow_anonymous and (token is None or not token.strip()):
        print(f"{TOKEN_ENV} must be set to a non-empty value", file=sys.stderr)
        return 2
    if args.allow_anonymous and _is_loopback_host(args.host):
        print(
            "warning: bearer authentication is disabled on a loopback test bind",
            file=sys.stderr,
        )
    try:
        server = build_http_server(
            args.host,
            args.port,
            token=None if args.allow_anonymous else token,
            allow_anonymous=args.allow_anonymous,
        )
    except (OSError, ValueError) as exc:
        print(str(exc), file=sys.stderr)
        return 2
    host, port = server.server_address[:2]
    print(
        f"AI research validator listening on http://{host}:{port}",
        file=sys.stderr,
        flush=True,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
