#!/usr/bin/env python3
"""Generate a private mihomo config without fetching or displaying a subscription."""

import argparse
import json
import os
from pathlib import Path
import secrets
import stat
import sys
import tempfile
from urllib.parse import urlsplit


REPOSITORY_ROOT = Path(__file__).resolve().parents[1]
MAX_SUBSCRIPTION_BYTES = 16384
HEALTH_CHECK_URL = "https://openapi.okx.com/api/v5/public/time"


class SetupError(Exception):
    """An error whose message is safe to display."""


def read_subscription(source):
    try:
        with source.open("rb") as handle:
            raw = handle.read(MAX_SUBSCRIPTION_BYTES + 1)
        if len(raw) > MAX_SUBSCRIPTION_BYTES:
            raise SetupError("subscription file is too large")
        url = raw.decode("utf-8").strip()
        if not url or any(ord(char) <= 32 or ord(char) == 127 for char in url):
            raise SetupError("subscription must be one HTTPS URL without whitespace")
        parsed = urlsplit(url)
        if (
            parsed.scheme.lower() != "https"
            or not parsed.hostname
            or parsed.username is not None
            or parsed.password is not None
            or parsed.fragment
        ):
            raise SetupError("subscription must be HTTPS without userinfo or a fragment")
        # Accessing port validates numeric syntax and its range; never show the URL.
        if parsed.port is not None and not 1 <= parsed.port <= 65535:
            raise SetupError("subscription URL has an invalid port")
        return url
    except SetupError:
        raise
    except (OSError, UnicodeError, ValueError):
        raise SetupError("cannot read a valid HTTPS subscription from the input file") from None


def prepare_output_directory(requested):
    try:
        output = requested.expanduser().resolve()
        if output == REPOSITORY_ROOT or REPOSITORY_ROOT in output.parents:
            raise SetupError("output directory must be outside this repository")
        if output.exists():
            if not output.is_dir():
                raise SetupError("output path must be a directory")
            if os.name == "posix":
                details = output.stat()
                if details.st_uid != os.geteuid() or stat.S_IMODE(details.st_mode) != 0o700:
                    raise SetupError("existing output directory must be owned by this user with mode 0700")
        else:
            output.mkdir(mode=0o700, parents=True)
        return output
    except SetupError:
        raise
    except OSError:
        raise SetupError("cannot prepare the private output directory") from None


def write_private_file(target, content):
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", newline="\n", dir=target.parent,
            prefix=".market-proxy-", delete=False,
        ) as handle:
            temporary = Path(handle.name)
            os.chmod(temporary, 0o600)
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, target)
        temporary = None
    except OSError:
        raise SetupError("cannot write a private configuration file") from None
    finally:
        if temporary is not None:
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass


def make_config(subscription):
    return {
        "mixed-port": 7890,
        "allow-lan": True,
        "bind-address": "*",
        "mode": "rule",
        "log-level": "silent",
        "ipv6": False,
        "find-process-mode": "off",
        "external-controller": "127.0.0.1:9090",
        "secret": secrets.token_urlsafe(32),
        "proxy-providers": {
            "subscription": {
                "type": "http",
                "url": subscription,
                "proxy": "DIRECT",
                "path": "./proxy_providers/subscription.yaml",
                "interval": 3600,
                "size-limit": 5242880,
                "header": {"User-Agent": ["clash.meta"]},
                "health-check": {
                    "enable": True,
                    "url": HEALTH_CHECK_URL,
                    "interval": 300,
                    "timeout": 5000,
                    "lazy": False,
                    "expected-status": 200,
                },
            }
        },
        "proxy-groups": [{
            "name": "MARKET",
            "type": "fallback",
            "use": ["subscription"],
            "url": HEALTH_CHECK_URL,
            "interval": 300,
            "timeout": 5000,
            "lazy": False,
            "expected-status": 200,
        }],
        "rules": ["DOMAIN-SUFFIX,okx.com,MARKET", "MATCH,REJECT"],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--subscription-file", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument(
        "--copy-subscription", action="store_true",
        help="also retain a private subscription.url copy in the output directory",
    )
    args = parser.parse_args()
    previous_umask = os.umask(0o077)
    try:
        subscription = read_subscription(args.subscription_file)
        output = prepare_output_directory(args.output_dir)
        config_path = output / "config.yaml"
        config = json.dumps(make_config(subscription), ensure_ascii=True, indent=2) + "\n"
        write_private_file(config_path, config)
        if args.copy_subscription:
            write_private_file(output / "subscription.url", subscription + "\n")
        print(f"Private configuration written to {config_path}")
        return 0
    except SetupError as error:
        print(f"Setup failed: {error}", file=sys.stderr)
        return 1
    finally:
        os.umask(previous_umask)


if __name__ == "__main__":
    sys.exit(main())
