"""
enterprise_auth.py - Patches authclient.(*PersonalAuthValidator).Validate gate:
- v2.40.0-v2.41.1 (x3/w4): ldrb w4,[x3,#8]; tbz w4,#0,... -> mov w4,#1 ; strb w4,[x3,#8] (24 00 80 52 64 20 00 39)
- <=v2.39.0 (x0/w3): ldrb w3,[x0,#8]; tbz w3,#0,... -> mov w3,#1 ; strb w3,[x0,#8] (23 00 80 52 03 20 00 39)
"""
import re
from typing import Tuple, Dict, Any, List

# v2.40.0 (0x7bc8b6c), v2.41.1 (0x8183708): res in x3, gate flag in w4, stp x4, x5, [x3, #0x60]
_ARM64_TBZ_W4_BIT0 = rb"[\x04\x24\x44\x64\x84\xa4\xc4\xe4]..\x36"
_ARM64_TOKEN_SETUP_X3 = rb"(?:....){1,2}\x64\x14\x06\xa9"
SIG_MGR_RAW_V240 = re.compile(rb"(\x64\x20\x40\x39" + _ARM64_TBZ_W4_BIT0 + _ARM64_TOKEN_SETUP_X3 + rb")", re.S)
SIG_MGR_PATCHED_V240 = re.compile(rb"(\x24\x00\x80\x52\x64\x20\x00\x39" + _ARM64_TOKEN_SETUP_X3 + rb")", re.S)
REPL_MGR_V240 = b"\x24\x00\x80\x52\x64\x20\x00\x39"

# <=v2.39.0 (0x8752e1c): res in x0, gate flag in w3, stp x3, x4, [x0, #0x60]
_ARM64_TBZ_W3_BIT0 = rb"[\x03\x23\x43\x63\x83\xa3\xc3\xe3]..\x36"
_ARM64_TOKEN_SETUP = rb"(?:....){1,2}\x03\x10\x06\xa9"
SIG_MGR_RAW = re.compile(rb"(\x03\x20\x40\x39" + _ARM64_TBZ_W3_BIT0 + _ARM64_TOKEN_SETUP + rb")", re.S)
SIG_MGR_PATCHED = re.compile(rb"(\x23\x00\x80\x52\x03\x20\x00\x39" + _ARM64_TOKEN_SETUP + rb")", re.S)
REPL_MGR = b"\x23\x00\x80\x52\x03\x20\x00\x39"

PATTERNS = [
    ("v240_x3_w4", SIG_MGR_RAW_V240, SIG_MGR_PATCHED_V240, REPL_MGR_V240),
    ("v239_x0_w3", SIG_MGR_RAW, SIG_MGR_PATCHED, REPL_MGR),
]
EXPECTED_COUNT = 1

def scan(data: bytes) -> Tuple[List[Tuple[int, bytes]], List[int]]:
    raw: List[Tuple[int, bytes]] = []
    pat: List[int] = []
    seen_raw = set()
    seen_pat = set()
    for _, raw_re, pat_re, repl in PATTERNS:
        for m in raw_re.finditer(data):
            off = m.start(1)
            if off not in seen_raw:
                seen_raw.add(off)
                raw.append((off, repl))
        for m in pat_re.finditer(data):
            off = m.start(1)
            if off not in seen_pat:
                seen_pat.add(off)
                pat.append(off)
    return raw, pat

def apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False) -> Tuple[bool, Dict[str, Any]]:
    raw, pat = scan(data)
    total = len(raw) + len(pat)

    info = {
        "name": "enterprise_auth_gate",
        "expected": EXPECTED_COUNT,
        "raw_count": len(raw),
        "patched_count": len(pat),
        "raw_offsets": [hex(off) for off, _ in raw],
        "patched_offsets": [hex(x) for x in pat]
    }

    if total == 0:
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if total != EXPECTED_COUNT:
        info["status"] = f"unexpected_count_{total}"
        return False, info

    if verify:
        ok = (len(raw) == 0 and len(pat) == EXPECTED_COUNT)
        info["status"] = "verified" if ok else "unverified"
        return ok, info

    if len(raw) == 0:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for off, repl in raw:
            data[off:off + len(repl)] = repl
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    return True, info
