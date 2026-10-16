"""Identifier policy; Java verifies real OKX data and execution metadata separately."""
import re

_SPOT = re.compile(r"[A-Z0-9]{1,20}-USDT\Z")
_SWAP = re.compile(r"[A-Z0-9]{1,20}-USDT-SWAP\Z")
_REMOVED = {"SOL", "XRP"}


def valid_spot(value):
    return isinstance(value, str) and bool(_SPOT.fullmatch(value)) and value.split("-")[0] not in _REMOVED


def valid_swap(value):
    return isinstance(value, str) and bool(_SWAP.fullmatch(value)) and value.split("-")[0] not in _REMOVED
