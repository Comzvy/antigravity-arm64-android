"""
pidfd.py - Prevents Android 10 (API 29) seccomp SIGSYS on SYS_pidfd_open (434):
Replaces `BL ...` after `MOVZ X0, #434` inside `internal/syscall/unix.PidFDOpen`
with `MOVZ X2, #38` (ENOSYS) so Go gracefully handles pidfd_open as unsupported.
"""
import os
import struct
import sys
from typing import Tuple, Dict, Any, List

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))

import elf_scanner
import pclntab_scanner

FUNC_NAME = "internal/syscall/unix.PidFDOpen"
PIDFD_OPEN_IMM = 434
ENOSYS_IMM = 38

MOVZ_X0_434 = 0xD2803640
MOVZ_X2_ENOSYS = 0xD28004C2
BL_MASK = 0xFC000000
BL_VAL = 0x94000000
CBZ_X2_MASK = 0xFF00001F
CBZ_X2_VAL = 0xB4000002


def scan_in_body(body: bytes, start_off: int = 0) -> Tuple[List[int], List[int]]:
    """Scan function instructions for clean and already-patched PidFDOpen syscall sites."""
    clean_offs: List[int] = []
    already_offs: List[int] = []
    nwords = len(body) // 4
    if nwords < 3:
        return clean_offs, already_offs

    words = struct.unpack_from(f"<{nwords}I", body, 0)
    for i in range(nwords - 2):
        w0, w1, w2 = words[i], words[i + 1], words[i + 2]
        if w0 == MOVZ_X0_434 and (w2 & CBZ_X2_MASK) == CBZ_X2_VAL:
            site_off = start_off + (i + 1) * 4
            if (w1 & BL_MASK) == BL_VAL:
                clean_offs.append(site_off)
            elif w1 == MOVZ_X2_ENOSYS:
                already_offs.append(site_off)
    return clean_offs, already_offs


def apply(
    data: bytearray,
    verify: bool = False,
    dry_run: bool = False,
    allow_missing: bool = False,
) -> Tuple[bool, Dict[str, Any]]:
    bases = elf_scanner.find_elf_headers(data)
    if not bases:
        return False, {"name": "pidfd", "error": "no_elf_found"}

    patched_sites: List[int] = []
    already_sites: List[int] = []
    ok = True

    for idx, base in enumerate(bases):
        region_end = bases[idx + 1] if idx + 1 < len(bases) else len(data)
        limit = min(region_end, len(data))
        text = elf_scanner.get_text_section(data, base)
        if text is None:
            continue
        text_off, _ = text
        pcln = pclntab_scanner.find_pclntab(data, base, region_end)
        if pcln is None:
            continue

        found = pclntab_scanner.find_function(data, pcln, FUNC_NAME)
        if found is None:
            continue

        entry_off, size = found
        if size <= 0:
            ok = False
            continue

        text_start = pclntab_scanner.resolve_text_start(data, base, region_end, pcln, text_off)
        start = text_start + entry_off
        end = start + size
        if end > limit:
            ok = False
            continue

        clean_offs, already_offs = scan_in_body(bytes(data[start:end]), start)
        if len(clean_offs) + len(already_offs) > 1:
            ok = False
        patched_sites.extend(clean_offs)
        already_sites.extend(already_offs)

    total = len(patched_sites) + len(already_sites)
    info: Dict[str, Any] = {
        "name": "pidfd",
        "patched_sites": [hex(x) for x in patched_sites],
        "already_sites": [hex(x) for x in already_sites],
    }

    if not ok or total > 1:
        info["status"] = f"unexpected_count_{total}" if total > 1 else "invalid_function_bounds"
        return False, info

    if total == 0:
        if verify:
            info["status"] = "unverified"
            return False, info
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if verify:
        v_ok = len(patched_sites) == 0 and len(already_sites) == 1
        info["status"] = "verified" if v_ok else "unverified"
        return v_ok, info

    if len(patched_sites) == 0:
        info["status"] = "already_patched"
        return True, info

    if dry_run:
        info["status"] = "dry_run"
        return True, info

    repl = pclntab_scanner.encode_movz(2, ENOSYS_IMM)
    for file_off in patched_sites:
        data[file_off:file_off + 4] = repl
    info["status"] = "patched"
    return True, info
