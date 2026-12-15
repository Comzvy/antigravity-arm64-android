"""
nosandbox.py - Disables desktop Linux exebox/sbox terminal sandboxing on Android.

Android's kernel/SELinux prohibits desktop user-namespace/seccomp_unotify sandboxes,
and launching sbox via selfexec fails with `libloader.so: invalid argument` when
language_server is booted through the glibc dynamic loader with --preload.

This patch:
1. Forces `b.cfg.NoSandbox = true` (1) inside `exebox.newBox` and branches directly
   to `exebox.(*Box).init` (in-process `urpc.Local` execution, skipping `initSbox`).
2. Forces `RunCommandHandler.isSandboxEnabled` to return `false` (0).
"""
from typing import Tuple, Dict, Any, List, Union

# 1. exebox.newBox:
#    str x1, [sp, #128]; mov x1, #1; strb w1, [sp, #39];
#    [ldr x0, [x0]; bl validateConfigFiles] / [bl validateHostLoopbackPorts]; cbnz x0, ...; ldr x0, [sp, #88]
# -> str x1, [sp, #128]; mov x1, #1; strb w1, [sp, #39];
#    ldr x2, [x0]; strb w1, [x2]; b <bl exebox.(*Box).init>
# v2.40.0-v2.41.1 (v2.40.0: 0x6b50244..0x6b50260 -> b +0x8c to 0x6b502e4; v2.41.1: 0x70af414..0x70af430 -> b +0x8c to 0x70af4b4: bl exebox.(*Box).init)
EXEBOX_CLEAN_V240 = bytes.fromhex("e14300f9e10340b2e19f0039000040f9e3030094a01300b5e02f40f9")
EXEBOX_PATCHED_V240 = bytes.fromhex("e14300f9e10340b2e19f0039020040f94100003923000014e02f40f9")
# v2.38.0-v2.39.0 (v2.38.0: 0x69134d4..0x69134ec -> b +0x70; v2.39.0: 0x6a9ac34..0x6a9ac4c -> b +0x70 to 0x6a9acb8)
EXEBOX_CLEAN_V238 = bytes.fromhex("e14300f9e10340b2e19f0039ac030094e00e00b5e02f40f9")
EXEBOX_PATCHED_V238 = bytes.fromhex("e14300f9e10340b2e19f0039020040f9410000391c000014")
# v2.34.0 (0x646c5c4..0x646c5dc -> b +0x70 to 0x646c648)
EXEBOX_CLEAN_V234 = bytes.fromhex("e14300f9e10340b2e19f003904040094e00e00b5e02f40f9")
EXEBOX_PATCHED_V234 = bytes.fromhex("e14300f9e10340b2e19f0039020040f9410000391c000014")
# v2.33.0 (0x6139114..0x613912c -> b +0x44 to 0x613916c)
EXEBOX_CLEAN_V233 = bytes.fromhex("e14300f9e10340b2e19f00396c030094800900b5e02f40f9")
EXEBOX_PATCHED_V233 = bytes.fromhex("e14300f9e10340b2e19f0039020040f94100003911000014")

# 2. RunCommandHandler.isSandboxEnabled epilogue:
#    force return value x0 = xzr (false)
# v2.34.0-v2.41.1 (v2.34.0: 0x81d8fd8..0x81d8ff0; v2.40.0: 0x91a6b98..0x91a6bb0; v2.41.1: 0x99e2588..0x99e25a0, leaf epilogue mov x0, x2; ret -> mov x0, xzr; ret)
SANDBOX_ENABLED_CLEAN_V234 = bytes.fromhex("034840396300003641000037e2031faae00302aac0035fd6")
SANDBOX_ENABLED_PATCHED_V234 = bytes.fromhex("034840396300003641000037e2031faae0031faac0035fd6")
# v2.33.0 (0x8009e30..0x8009e50, framed epilogue mov x0, x1 -> mov x0, xzr)
SANDBOX_ENABLED_CLEAN_V233 = bytes.fromhex(
    "034840396300003642000037e1031faae00301aafd835ff8fe0744f8c0035fd6"
)
SANDBOX_ENABLED_PATCHED_V233 = bytes.fromhex(
    "034840396300003642000037e1031faae0031faafd835ff8fe0744f8c0035fd6"
)

PATTERNS = [
    ("exebox_newbox_v240", EXEBOX_CLEAN_V240, EXEBOX_PATCHED_V240),
    ("exebox_newbox_v238", EXEBOX_CLEAN_V238, EXEBOX_PATCHED_V238),
    ("exebox_newbox_v234", EXEBOX_CLEAN_V234, EXEBOX_PATCHED_V234),
    ("exebox_newbox_v233", EXEBOX_CLEAN_V233, EXEBOX_PATCHED_V233),
    ("is_sandbox_enabled_v234", SANDBOX_ENABLED_CLEAN_V234, SANDBOX_ENABLED_PATCHED_V234),
    ("is_sandbox_enabled_v233", SANDBOX_ENABLED_CLEAN_V233, SANDBOX_ENABLED_PATCHED_V233),
]

EXPECTED_COUNT = 2


def _find_all(data: Union[bytes, bytearray, memoryview], needle: bytes) -> List[int]:
    out = []
    pos = 0
    while True:
        pos = data.find(needle, pos)
        if pos < 0:
            break
        out.append(pos)
        pos += len(needle)
    return out


def scan(data: Union[bytes, bytearray, memoryview]) -> Tuple[List[Tuple[str, int, bytes]], List[Tuple[str, int]]]:
    clean_hits = []
    repl_hits = []
    seen_clean = set()
    seen_repl = set()
    for label, clean_sig, repl_sig in PATTERNS:
        for pos in _find_all(data, clean_sig):
            if pos not in seen_clean:
                seen_clean.add(pos)
                clean_hits.append((label, pos, repl_sig))
        for pos in _find_all(data, repl_sig):
            if pos not in seen_repl:
                seen_repl.add(pos)
                repl_hits.append((label, pos))
    return clean_hits, repl_hits


def apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False) -> Tuple[bool, Dict[str, Any]]:
    clean_hits, repl_hits = scan(data)
    total = len(clean_hits) + len(repl_hits)

    info = {
        "name": "nosandbox",
        "expected": EXPECTED_COUNT,
        "clean_count": len(clean_hits),
        "replacement_count": len(repl_hits),
        "clean_offsets": [hex(pos) for _, pos, _ in clean_hits],
        "replacement_offsets": [hex(pos) for _, pos in repl_hits],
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
        ok = (len(clean_hits) == 0 and len(repl_hits) == EXPECTED_COUNT)
        info["status"] = "verified" if ok else "unverified"
        return ok, info

    if len(clean_hits) == 0:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for _, pos, repl_sig in clean_hits:
            data[pos:pos + len(repl_sig)] = repl_sig
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    return True, info
