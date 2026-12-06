"""
faccessat.py - Retargets Android-seccomp-trapped syscall.faccessat2:
MOVZ X0, #439 (0xd28036e0) -> MOVZ X0, #48 (0xd2800600).
"""
import sys
import os
from typing import Tuple, Dict, Any

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))

import elf_scanner
import pclntab_scanner

FACCESSAT2_IMM = 439
FACCESSAT_IMM = 48
FUNC_NAME = "syscall.faccessat2"

def patch_in_body(body: bytes) -> Tuple[str, int, int, int]:
    old_enc = pclntab_scanner.encode_movz_x0(FACCESSAT2_IMM)
    new_enc = pclntab_scanner.encode_movz_x0(FACCESSAT_IMM)
    c_old = body.count(old_enc)
    c_new = body.count(new_enc)

    if c_old == 1 and c_new == 0:
        return "patch", body.find(old_enc), c_old, c_new
    if c_old == 0 and c_new >= 1:
        return "already", body.find(new_enc), c_old, c_new
    return "ambiguous", -1, c_old, c_new

def apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False) -> Tuple[bool, Dict[str, Any]]:
    bases = elf_scanner.find_elf_headers(data)
    if not bases:
        return False, {"name": "faccessat", "error": "no_elf_found", "status": "unverified" if verify else "no_elf_found"}

    info: Dict[str, Any] = {"name": "faccessat", "patched_sites": [], "already_sites": []}
    patch_offsets = []
    ok = True
    go_elf_count = 0

    for idx, base in enumerate(bases):
        region_end = bases[idx + 1] if idx + 1 < len(bases) else len(data)
        text = elf_scanner.get_text_section(data, base)
        if text is None:
            if base == 0:
                ok = False
                info["error"] = "missing_text_section"
            continue
        text_off, _ = text
        pcln = pclntab_scanner.find_pclntab(data, base, region_end)
        if pcln is None:
            if base == 0:
                ok = False
                info["error"] = "missing_pclntab"
            continue

        go_elf_count += 1
        found = pclntab_scanner.find_function(data, pcln, FUNC_NAME)
        if found is None:
            if base == 0 and not allow_missing:
                ok = False
                info["error"] = "missing_signature"
            continue

        entry_off, size = found
        if size <= 0:
            ok = False
            info["error"] = "invalid_function_size"
            continue

        text_start = pclntab_scanner.resolve_text_start(data, base, region_end, pcln, text_off)
        start = text_start + entry_off
        end = start + size
        if end > region_end or end > len(data):
            ok = False
            info["error"] = "invalid_function_bounds"
            continue
        body = bytes(data[start:end])
        status, rel_off, c_old, c_new = patch_in_body(body)

        if status == "patch":
            file_off = start + rel_off
            patch_offsets.append(file_off)
            info["patched_sites"].append(hex(file_off))
        elif status == "already":
            info["already_sites"].append(hex(start + rel_off))
        else:
            ok = False
            info["error"] = f"ambiguous_site_old{c_old}_new{c_new}"

    if go_elf_count == 0:
        ok = False
        info.setdefault("error", "missing_text_or_pclntab")

    total = len(info["patched_sites"]) + len(info["already_sites"])

    if not ok:
        info["status"] = "unverified" if verify else info.get("error", "failed")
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
        v_ok = (len(info["patched_sites"]) == 0) and (len(info["already_sites"]) >= 1)
        info["status"] = "verified" if v_ok else "unverified"
        return v_ok, info

    if dry_run:
        info["status"] = "dry_run" if len(patch_offsets) > 0 else "already_patched"
        return True, info

    if len(patch_offsets) > 0:
        new_enc = pclntab_scanner.encode_movz_x0(FACCESSAT_IMM)
        for file_off in patch_offsets:
            data[file_off:file_off + 4] = new_enc
        info["status"] = "patched"
    else:
        info["status"] = "already_patched"
    return True, info
