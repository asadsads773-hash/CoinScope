"""Provider settings and text-only calls shared by CoinScope AI features."""

from dataclasses import dataclass
import http.client
import ipaddress
import json
import math
import os
import re
import socket
from time import monotonic
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from uuid import uuid4

CONTRACT_VERSION = "v12.ai.complete.v2"
ACTIONS = ("TEST", "ANALYZE", "MONTHLY_REVIEW")


@dataclass(frozen=True)
class Provider:
    label: str
    base: str
    path: str


PROVIDERS = {
    "responses": Provider("OpenAI Responses", "https://api.openai.com/v1", "responses"),
    "chat": Provider("OpenAI 兼容 Chat Completions", "https://api.openai.com/v1", "chat/completions"),
    "anthropic": Provider("Anthropic Messages", "https://api.anthropic.com/v1", "messages"),
}
OFFICIAL_ORIGINS = {"https://api.openai.com", "https://api.anthropic.com"}
MAX_RESPONSE = 1_000_000
MAX_MODELS = 1000
MODEL_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:/@-]{0,159}")
MODEL_STUDIO_WORKSPACE = re.compile(r"ws[-_][a-z0-9-]+\.[a-z0-9-]+\.maas\.aliyuncs\.com")


class ProviderError(Exception):
    def __init__(self, message, code="PROVIDER_ERROR"):
        super().__init__(message)
        self.code = code


def private_origins():
    return {item.strip().rstrip("/").lower()
            for item in os.environ.get("COINSCOPE_LLM_PRIVATE_ORIGINS", "").split(",") if item.strip()}


def origin_for(url):
    return f"{url.scheme}://{url.netloc}"


def is_public(address):
    ip = ipaddress.ip_address(address)
    return ip.is_global and not ip.is_multicast


def normalize_base(value, provider):
    if not isinstance(value, str) or len(value) > 300 or any(not 33 <= ord(ch) <= 126 for ch in value):
        raise ValueError("请输入有效的 Base URL。")
    try:
        url = urlsplit(value or provider.base)
        port = url.port
    except ValueError:
        raise ValueError("请输入有效的 Base URL。") from None
    if (url.scheme not in {"http", "https"} or not url.hostname or url.username is not None
            or url.query or url.fragment or "\\" in url.netloc
            or not re.fullmatch(r"[\w.:\-\[\]]+", url.netloc, re.ASCII)
            or not re.fullmatch(r"(?:/[A-Za-z0-9._~-]+)*/?", url.path)
            or any(part in {".", ".."} for part in url.path.split("/"))
            or port == 0):
        raise ValueError("Base URL 应为接口根地址，不能包含凭据、查询参数或完整请求。")
    url = url._replace(netloc=url.netloc.lower(), path=url.path.rstrip("/"))
    if url.path.endswith("/" + provider.path):
        url = url._replace(path=url.path[:-(len(provider.path) + 1)])
    if origin_for(url) not in private_origins():
        try:
            address = ipaddress.ip_address(url.hostname)
        except ValueError:
            address = None
        if (url.scheme != "https" or (address is not None and not is_public(address))
                or url.hostname == "localhost" or url.hostname.endswith((".localhost", ".local"))):
            raise ValueError("公网接口须使用 HTTPS，私有地址须加入服务端允许列表。")
    return urlunsplit(url)


def public_state(state):
    return {
        "profiles": [
            {field: profile[field] for field in (
                "id", "name", "format", "baseUrl", "model", "maxTokensField", "revision",
                "inputUsdPerMillion", "outputUsdPerMillion") if field in profile}
            | {"hasKey": bool(profile["key"])} for profile in state.get("profiles", {}).values()
        ],
        "defaultProfileId": state.get("defaultProfileId"),
        "formats": [
            {"id": name, "label": provider.label, "defaultBaseUrl": provider.base}
            for name, provider in PROVIDERS.items()
        ],
    }


def stored_profile(state, profile_id):
    if not isinstance(profile_id, str) or profile_id not in state.get("profiles", {}):
        raise ValueError("这条 AI 连接不存在。")
    return state["profiles"][profile_id]


def validate_frozen_profile(state, fields):
    expected_keys = {
        "contractVersion", "serviceIdentity", "id", "action", "profileRevision", "model",
        "providerFormat", "configDigest", "instructions", "text", "maxTokens", "maxInputBytes",
        "timeoutSeconds", "requestId", "idempotencyKey",
    }
    if not isinstance(fields, dict) or set(fields) != expected_keys:
        raise ValueError("模型调用请求字段不符合统一契约。")
    if fields["contractVersion"] != CONTRACT_VERSION:
        raise ValueError("模型调用契约版本不匹配。")
    if fields["serviceIdentity"] != "coinscope-java-gateway":
        raise ValueError("模型调用服务身份无效。")
    if fields["action"] not in ACTIONS:
        raise ValueError("模型调用动作无效。")
    profile = stored_profile(state, fields["id"])
    for key, column in (("profileRevision", "revision"), ("model", "model"),
                        ("providerFormat", "format")):
        if fields[key] != profile.get(column):
            raise ValueError(f"模型调用的冻结{key}与当前连接不匹配。")
    instructions = fields["instructions"]
    text = fields["text"]
    max_tokens = fields["maxTokens"]
    max_input = fields["maxInputBytes"]
    timeout = fields["timeoutSeconds"]
    request_id = fields["requestId"]
    idempotency = fields["idempotencyKey"]
    config_fields = [CONTRACT_VERSION, fields["action"], fields["id"], fields["profileRevision"],
                     fields["model"], fields["providerFormat"], str(max_tokens), str(max_input),
                     str(timeout)]
    digest = digest_config("\n".join(config_fields))
    if (not isinstance(instructions, str) or len(instructions) > 4000
            or not isinstance(text, str)
            or len((instructions + text).encode("utf-8")) > max_input
            or type(max_tokens) is not int or not 1 <= max_tokens <= 2000
            or type(max_input) is not int or not 1024 <= max_input <= 48000
            or type(timeout) is not int or not 1 <= timeout <= 59
            or not isinstance(request_id, str) or not 1 <= len(request_id) <= 64
            or not isinstance(idempotency, str) or not 8 <= len(idempotency) <= 128
            or fields["configDigest"] != digest):
        raise ValueError("模型调用参数或配置摘要超出限制。")
    return profile


def digest_config(value):
    from hashlib import sha256
    return sha256(value.encode("utf-8")).hexdigest()


def resolve_connection(state, fields):
    profile_id = fields.get("id")
    previous = stored_profile(state, profile_id) if profile_id is not None else {}
    format_id = fields.get("format")
    if not isinstance(format_id, str) or format_id not in PROVIDERS:
        raise ValueError("请选择受支持的接口协议。")
    base_url = normalize_base(fields.get("baseUrl", ""), PROVIDERS[format_id])
    new_key = fields.get("apiKey", "")
    clear = fields.get("clearKey", False)
    if not isinstance(clear, bool) or not isinstance(new_key, str) or not re.fullmatch(r"[!-~]{0,512}", new_key) or clear and new_key:
        raise ValueError("请填写有效的 API 密钥。")
    if previous.get("key") and not (clear or new_key) and (
        base_url != previous["baseUrl"] or format_id != previous["format"]
    ):
        raise ValueError("更换地址或协议时，请重新填写 API 密钥。")
    key = "" if clear else new_key or previous.get("key", "")
    if not key and origin_for(urlsplit(base_url)) not in private_origins():
        raise ValueError("请填写 API 密钥。")
    return {"format": format_id, "baseUrl": base_url, "key": key}


def save_profile(state, fields):
    if not isinstance(fields, dict) or set(fields) - {
        "id", "name", "format", "baseUrl", "model", "apiKey", "clearKey", "maxTokensField",
        "inputUsdPerMillion", "outputUsdPerMillion", "revision",
    }:
        raise ValueError("连接设置格式无效。")
    name, model = fields.get("name"), fields.get("model")
    if not isinstance(name, str) or not 1 <= len(name.strip()) <= 60 or any(ord(c) < 32 for c in name):
        raise ValueError("连接名称应为 1 至 60 个字符。")
    if not isinstance(model, str) or not MODEL_ID.fullmatch(model):
        raise ValueError("请填写有效的模型 ID。")
    connection = resolve_connection(state, fields)
    tokens_field = fields.get("maxTokensField", "max_tokens") if connection["format"] == "chat" else "max_tokens"
    if tokens_field not in ("max_tokens", "max_completion_tokens"):
        raise ValueError("请选择受支持的输出上限字段。")
    profile_id = fields.get("id")
    if profile_id is None and len(state.get("profiles", {})) >= 25:
        raise ValueError("最多可保存 25 条 AI 连接。")
    profile_id = profile_id or uuid4().hex
    previous = state.get("profiles", {}).get(profile_id, {})
    state.setdefault("profiles", {})[profile_id] = {
        "id": profile_id, "name": name.strip(), **connection, "model": model,
        "maxTokensField": tokens_field,
        "inputUsdPerMillion": pricing(fields, "inputUsdPerMillion", previous),
        "outputUsdPerMillion": pricing(fields, "outputUsdPerMillion", previous),
        "revision": uuid4().hex,
    }
    return profile_id


def pricing(fields, field, previous):
    if field not in fields:
        return previous.get(field)
    value = fields.get(field)
    if value in (None, ""):
        return None
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value):
        raise ValueError("模型单价应为非负数字（USD / 百万 token）。")
    if value < 0 or value > 10000:
        raise ValueError("模型单价超出允许范围。")
    return value


def update_state(state, request):
    if not isinstance(request, dict):
        raise ValueError("设置格式无效。")
    action, profile_id = request.get("action"), request.get("id")
    if action == "save":
        return save_profile(state, request.get("profile"))
    elif action == "default":
        if profile_id is not None:
            stored_profile(state, profile_id)
        state["defaultProfileId"] = profile_id
    elif action == "delete":
        stored_profile(state, profile_id)
        if state.get("defaultProfileId") == profile_id:
            raise ValueError("请先切换默认连接，再删除这条连接。")
        del state["profiles"][profile_id]
    else:
        raise ValueError("设置操作无效。")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def send_direct(url, payload, headers, timeout):
    trusted = origin_for(url) in private_origins()
    port = url.port or (443 if url.scheme == "https" else 80)
    addresses = socket.getaddrinfo(url.hostname, port, type=socket.SOCK_STREAM)
    if not addresses or (not trusted and any(not is_public(entry[4][0]) for entry in addresses)):
        raise ProviderError("接口解析到了私有或保留地址。")
    cls = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
    deadline = monotonic() + timeout

    # Pin the socket to a checked address while retaining the host for TLS certificate verification.
    address = addresses[0][4][0]
    conn = cls(url.hostname, port, timeout=timeout)
    conn._create_connection = lambda _, limit, source: socket.create_connection((address, port), limit, source)
    try:
        target = url.path + ("?" + url.query if url.query else "")
        conn.request("GET" if payload is None else "POST", target, body=payload, headers=headers)
        with conn.getresponse() as response:
            status = response.status
            data = read_until_deadline(response, deadline) if 200 <= status < 300 else b""
        return status, data
    finally:
        conn.close()


def read_until_deadline(response, deadline):
    output = bytearray()
    while len(output) <= MAX_RESPONSE:
        remaining = deadline - monotonic()
        if remaining <= 0:
            raise TimeoutError("provider response deadline exceeded")
        stream = getattr(response, "fp", None)
        raw = getattr(stream, "raw", None)
        sock = getattr(raw, "_sock", None)
        if sock is not None:
            sock.settimeout(remaining)
        chunk = response.read(min(65536, MAX_RESPONSE + 1 - len(output)))
        if not chunk:
            break
        output.extend(chunk)
    return bytes(output)


def send(url, payload, headers, timeout):
    proxy = os.environ.get("BTC_REVIEW_AI_PROXY")
    if not proxy or origin_for(url) not in OFFICIAL_ORIGINS:
        return send_direct(url, payload, headers, timeout)
    opener = build_opener(ProxyHandler({"https": proxy}), NoRedirect())
    deadline = monotonic() + timeout
    try:
        with opener.open(Request(urlunsplit(url), data=payload, headers=headers), timeout=timeout) as response:
            return response.status, read_until_deadline(response, deadline)
    except HTTPError as error:
        with error:
            return error.code, b""


def extract_text(format_id, data):
    if format_id == "responses":
        return "\n".join(part["text"] for item in data["output"] if item.get("type") == "message"
                         for part in item.get("content", []) if part.get("type") == "output_text")
    if format_id == "anthropic":
        return "\n".join(part["text"] for part in data["content"] if part.get("type") == "text")
    return data["choices"][0]["message"]["content"]


def provider_headers(profile, url):
    key = profile["key"]
    if not key and origin_for(url) not in private_origins():
        raise ProviderError("这条连接需要 API 密钥。")
    headers = {"Content-Type": "application/json", "Accept": "application/json", "Accept-Encoding": "identity"}
    if profile["format"] == "anthropic":
        headers["anthropic-version"] = "2023-06-01"
        if key:
            headers["x-api-key"] = key
    elif key:
        headers["Authorization"] = "Bearer " + key
    return headers


def provider_json(url, payload, headers, timeout, listing=False):
    try:
        status, data = send(url, payload, headers, timeout)
    except (TimeoutError, socket.timeout):
        raise ProviderError("服务器连接 AI 供应商超时。", "PROVIDER_TIMEOUT") from None
    except URLError as error:
        if isinstance(error.reason, (TimeoutError, socket.timeout)):
            raise ProviderError("服务器连接 AI 供应商超时。", "PROVIDER_TIMEOUT") from None
        raise ProviderError("服务器连接 AI 供应商失败。", "PROVIDER_DISCONNECTED") from None
    except (OSError, http.client.HTTPException):
        raise ProviderError("服务器连接 AI 供应商失败。", "PROVIDER_DISCONNECTED") from None
    if status in (401, 403):
        raise ProviderError("供应商拒绝了认证，请检查 API 密钥和权限。", "PROVIDER_AUTH")
    if status == 429:
        raise ProviderError("供应商限制了请求，请检查额度或稍后重试。", "PROVIDER_QUOTA_EXHAUSTED")
    if listing and status in (404, 405, 501):
        raise ProviderError("当前接口不提供模型列表，请检查 Base URL 或手填模型 ID。", "MODEL_LIST_UNSUPPORTED")
    if not 200 <= status < 300:
        raise ProviderError(f"供应商返回 HTTP {status}，请检查 Base URL、协议和模型。", "PROVIDER_HTTP")
    if len(data) > MAX_RESPONSE:
        raise ProviderError("供应商响应超过大小限制。", "PROVIDER_RESPONSE_INVALID")
    try:
        return json.loads(data)
    except ValueError:
        raise ProviderError("供应商未返回有效 JSON。", "PROVIDER_RESPONSE_INVALID") from None


def model_ids(rows, field, key):
    if not isinstance(rows, list):
        raise ProviderError("供应商未返回可识别的模型列表，可手填模型 ID。")
    return {
        model for entry in rows if isinstance(entry, dict)
        if isinstance(model := entry.get(field), str) and MODEL_ID.fullmatch(model) and (not key or key not in model)
    }


def model_page(url, headers, query, deadline):
    remaining = deadline - monotonic()
    if remaining <= 0:
        raise ProviderError("供应商模型列表查询超时。")
    return provider_json(url._replace(query=urlencode(query)), None, headers, remaining, listing=True)


def model_studio_models(url, headers, key, deadline):
    url = url._replace(path="/api/v1/models")
    models = set()
    page_size = 50
    for page in range(1, 21):
        data = model_page(url, headers, {"page_no": page, "page_size": page_size}, deadline)
        output = data.get("output") if isinstance(data, dict) and data.get("success") is True else None
        if not isinstance(output, dict):
            raise ProviderError("百炼未返回模型目录，请检查工作空间和 API 密钥权限。")
        rows, total = output.get("models"), output.get("total")
        models.update(model_ids(rows, "model", key))
        result_page, result_size = output.get("page_no"), output.get("page_size")
        if (type(total) is not int or total < 0 or type(result_page) is not int or result_page != page
                or type(result_size) is not int or result_size <= 0):
            raise ProviderError("百炼返回了无效的模型分页。")
        more = result_page * result_size < total
        if not more or len(models) >= MAX_MODELS:
            return models, more
    return models, more


def fetch_models(connection, timeout=20):
    format_id = connection["format"]
    base = normalize_base(connection["baseUrl"], PROVIDERS[format_id])
    url = urlsplit(base + "/models")
    headers = provider_headers(connection, url)
    key = connection["key"]
    deadline = monotonic() + timeout
    if (format_id in {"responses", "chat"} and url.scheme == "https" and url.port in (None, 443)
            and url.path == "/compatible-mode/v1/models" and MODEL_STUDIO_WORKSPACE.fullmatch(url.hostname)):
        models, more = model_studio_models(url, headers, key, deadline)
        return model_list_result(models, more)

    models = set()
    seen = set()
    query = {"limit": 100} if format_id == "anthropic" else {}
    for _ in range(10):
        data = model_page(url, headers, query, deadline)
        rows = data.get("data") if isinstance(data, dict) else None
        models.update(model_ids(rows, "id", key))
        more = data.get("has_more") is True
        if not more or format_id != "anthropic" or len(models) >= MAX_MODELS:
            break
        cursor = data.get("last_id")
        if not isinstance(cursor, str) or not MODEL_ID.fullmatch(cursor) or cursor in seen:
            raise ProviderError("供应商返回了无效的模型分页。")
        seen.add(cursor)
        query["after_id"] = cursor
    return model_list_result(models, more)


def model_list_result(models, more):
    return {"models": sorted(models, key=lambda model: (model.casefold(), model))[:MAX_MODELS],
            "truncated": more or len(models) > MAX_MODELS}


def normalized_usage(format_id, data):
    usage = data.get("usage") if isinstance(data, dict) else None
    if not isinstance(usage, dict):
        return None
    if format_id == "chat":
        input_tokens, output_tokens = usage.get("prompt_tokens"), usage.get("completion_tokens")
    else:
        input_tokens, output_tokens = usage.get("input_tokens"), usage.get("output_tokens")
    total_tokens = usage.get("total_tokens")
    values = {}
    for name, value in (("inputTokens", input_tokens), ("outputTokens", output_tokens),
                        ("totalTokens", total_tokens)):
        if value is None:
            values[name] = None
        elif type(value) is int and value >= 0:
            values[name] = value
        else:
            return None
    if all(value is None for value in values.values()):
        return None
    if values["totalTokens"] is None and values["inputTokens"] is not None and values["outputTokens"] is not None:
        values["totalTokens"] = values["inputTokens"] + values["outputTokens"]
    if (values["totalTokens"] is not None and values["inputTokens"] is not None
            and values["outputTokens"] is not None
            and values["totalTokens"] != values["inputTokens"] + values["outputTokens"]):
        return None
    return values


def complete_with_usage(profile, instructions, text, max_tokens=1500, timeout=45, request_id=None):
    format_id = profile["format"]
    provider = PROVIDERS[format_id]
    base = normalize_base(profile["baseUrl"], provider)
    url = urlsplit(base + "/" + provider.path)
    key = profile["key"]
    headers = provider_headers(profile, url)
    if request_id:
        headers["Idempotency-Key"] = request_id
    messages = [{"role": "user", "content": text}]
    payload = {"model": profile["model"]}
    if format_id == "responses":
        payload.update(instructions=instructions, input=text, store=False, max_output_tokens=max_tokens)
    elif format_id == "anthropic":
        payload.update(system=instructions, messages=messages, max_tokens=max_tokens)
    else:
        payload.update(messages=[{"role": "system", "content": instructions}, *messages])
        payload[profile["maxTokensField"]] = max_tokens

    data = provider_json(url, json.dumps(payload, ensure_ascii=False).encode("utf-8"), headers, timeout)
    reported_model = data.get("model") if isinstance(data, dict) else None
    if (isinstance(reported_model, str) and reported_model.strip()
            and reported_model.strip() != profile["model"]):
        raise ProviderError("供应商返回的模型与冻结配置不一致。", "PROVIDER_MODEL_MISMATCH")
    try:
        answer = extract_text(format_id, data)
    except (AttributeError, KeyError, IndexError, TypeError):
        raise ProviderError("供应商返回的内容与配置的接口协议不匹配。", "PROVIDER_RESPONSE_INVALID") from None
    if not isinstance(answer, str) or not answer.strip():
        raise ProviderError("供应商未返回文本，请检查模型和输出上限。", "PROVIDER_RESPONSE_INVALID")
    provider_request_id = data.get("id") if isinstance(data, dict) else None
    if (not isinstance(provider_request_id, str) or not provider_request_id.strip()
            or len(provider_request_id) > 200 or (key and key in provider_request_id)):
        provider_request_id = None
    return {
        "model": profile["model"],
        "text": (answer.replace(key, "[密钥已隐藏]") if key else answer).strip()[:7000],
        "usage": normalized_usage(format_id, data),
        "usageStatus": usage_status(format_id, data),
        "providerRequestId": provider_request_id,
    }


def complete(profile, instructions, text, max_tokens=1500, timeout=45):
    return complete_with_usage(profile, instructions, text, max_tokens, timeout)["text"]


def usage_status(format_id, data):
    usage = data.get("usage") if isinstance(data, dict) else None
    if not isinstance(usage, dict):
        return "MISSING"
    return "VALID" if normalized_usage(format_id, data) is not None else "INVALID"
