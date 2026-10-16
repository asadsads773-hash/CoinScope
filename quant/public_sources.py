"""Bounded, read-only public statistics collection for the research service."""
from datetime import datetime, timezone
from concurrent.futures import ThreadPoolExecutor, TimeoutError as FutureTimeout
import time
from threading import BoundedSemaphore

import requests


SOURCE_URLS = {
    "coinalyze-liquidations": "https://coinalyze.net/category-all/liquidations/",
    "askthetape-elr": "https://askthetape.com/m/estimated-leverage-ratio/",
}
MAX_BODY_BYTES = 1_048_576
DEADLINE_SECONDS = 12
COLLECTION_SLOTS = BoundedSemaphore(2)
COLLECTION_EXECUTOR = ThreadPoolExecutor(max_workers=2, thread_name_prefix="public-market-source")


class PublicSourceError(Exception):
    """A public source failure; callers only receive a sanitized message."""


def collect_public_source(source_name):
    # Neither a caller-supplied URL nor a redirect can expand the source whitelist.
    if source_name not in SOURCE_URLS:
        raise KeyError(source_name)
    url = SOURCE_URLS[source_name]
    if not COLLECTION_SLOTS.acquire(blocking=False):
        raise PublicSourceError()
    try:
        pending = COLLECTION_EXECUTOR.submit(_read_in_slot, source_name, url)
    except RuntimeError as error:
        COLLECTION_SLOTS.release()
        raise PublicSourceError() from error
    try:
        return pending.result(timeout=DEADLINE_SECONDS)
    except FutureTimeout as error:
        # A blocked socket cannot keep the HTTP caller past the deadline. Keep the
        # slot occupied until its bounded read ends, and discard any late result.
        if pending.cancel():
            COLLECTION_SLOTS.release()
        raise PublicSourceError() from error


def _read_in_slot(source_name, url):
    try:
        return _read_public_source(source_name, url)
    finally:
        COLLECTION_SLOTS.release()


def _read_public_source(source_name, url):
    deadline = time.monotonic() + DEADLINE_SECONDS
    try:
        # Use the normal requests client with its standard TLS validation and headers.
        with requests.get(url, timeout=(5, 12), stream=True, allow_redirects=False) as response:
            if response.status_code != 200 or time.monotonic() >= deadline:
                raise PublicSourceError()
            if response.headers.get("Content-Type", "").split(";", 1)[0].strip().lower() != "text/html":
                raise PublicSourceError()
            declared_length = response.headers.get("Content-Length")
            if declared_length is not None and (not declared_length.isdigit() or int(declared_length) > MAX_BODY_BYTES):
                raise PublicSourceError()
            body = bytearray()
            for chunk in response.iter_content(chunk_size=8192):
                if time.monotonic() >= deadline or len(body) + len(chunk) > MAX_BODY_BYTES:
                    raise PublicSourceError()
                body.extend(chunk)
            if not body or time.monotonic() >= deadline:
                raise PublicSourceError()
            html = body.decode("utf-8", errors="strict")
        # No cache: this timestamp is always an actual completed upstream read.
        return {"source": source_name, "sourceUrl": url, "html": html,
                "observedAt": datetime.now(timezone.utc).isoformat()}
    except (requests.RequestException, UnicodeError, ValueError) as error:
        raise PublicSourceError() from error
