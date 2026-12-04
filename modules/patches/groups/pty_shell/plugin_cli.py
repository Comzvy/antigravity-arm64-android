"""
plugin_cli.py - Fixes plugin CLI execution and proxy propagation on Android:
1. Sub-patch A (`os.executable`): rewrites the `/proc/self/exe` string literal
   referenced via ADRP+ADD in `os.executable` to `runtime/agy-ex` (14 bytes) so
   self-exec spawns `agy-core` rather than `libloader.so`.
2. Sub-patch B (`plugincli.ignoreCommandProxy`): patches the prologue of
   `google3/third_party/jetski/language_server/plugincli/plugincli.ignoreCommandProxy`
   (`0xf9400b90`) to `RET` (`0xd65f03c0`) so loopback proxy env vars are kept.
"""
import os
import struct
import sys
from typing import Tuple, Dict, Any, List, Optional

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))

import elf_scanner
import pclntab_scanner

EXEC_FUNC = "os.executable"
EXEC_TARGET = b"/proc/self/exe"
EXEC_REPL = b"runtime/agy-ex"

PROXY_FUNC = "google3/third_party/jetski/language_server/plugincli/plugincli.ignoreCommandProxy"
PROXY_CLEAN_INSN = 0xF9400B90
PROXY_RET_INSN = 0xD65F03C0

ADRP_MASK = 0x9F000000
ADRP_VAL = 0x90000000
ADD_IMM_MASK = 0xFFC00000
ADD_IMM_VAL = 0x91000000


def _decode_adrp_add(pc_vaddr: int, w_adrp: int, w_add: int) -> Optional[int]:
    """Decode an AArch64 ADRP + unshifted ADD immediate pair into a target vaddr."""
    if (w_adrp & ADRP_MASK) != ADRP_VAL or (w_add & ADD_IMM_MASK) != ADD_IMM_VAL:
        return None
    rd_adrp = w_adrp & 0x1F
    rn_add = (w_add >> 5) & 0x1F
    if rd_adrp == 31 or rd_adrp != rn_add:
        return None

    immlo = (w_adrp >> 29) & 0x3
    immhi = (w_adrp >> 5) & 0x7FFFF
    imm21 = (immhi << 2) | immlo
    if imm21 & (1 << 20):
        imm21 -= 1 << 21

    page = (pc_vaddr & ~0xFFF) + (imm21 << 12)
    imm12 = (w_add >> 10) & 0xFFF
    return page + imm12


def apply(
    data: bytearray,
    verify: bool = False,
    dry_run: bool = False,
    allow_missing: bool = False,
) -> Tuple[bool, Dict[str, Any]]:
    assert len(EXEC_TARGET) == len(EXEC_REPL) == 14

    bases = elf_scanner.find_elf_headers(data)
    if not bases:
        return False, {"name": "plugin_cli", "error": "no_elf_found"}

    exec_clean: List[int] = []
    exec_patched: List[int] = []
    proxy_clean: List[int] = []
    proxy_patched: List[int] = []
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

        text_start = pclntab_scanner.resolve_text_start(data, base, region_end, pcln, text_off)
        sections = elf_scanner.get_sections(data, base)
        text_sec = elf_scanner.find_section(sections, b".text")

        found_exec = pclntab_scanner.find_function(data, pcln, EXEC_FUNC)
        if found_exec is not None and text_sec is not None:
            entry_off, size = found_exec
            if size < 8 or text_start + entry_off + size > limit:
                ok = False
            else:
                start = text_start + entry_off
                text_sh_addr = text_sec["addr"]
                nwords = size // 4
                words = struct.unpack_from(f"<{nwords}I", data, start)
                for i in range(nwords - 1):
                    pc_file = start + i * 4
                    pc_vaddr = text_sh_addr + (pc_file - text_off)
                    target_va = _decode_adrp_add(pc_vaddr, words[i], words[i + 1])
                    if target_va is None:
                        continue
                    target_off = elf_scanner.vaddr_to_offset(sections, base, target_va)
                    if target_off is None or target_off < base or target_off + len(EXEC_TARGET) > limit:
                        continue
                    chunk = bytes(data[target_off:target_off + len(EXEC_TARGET)])
                    if chunk == EXEC_TARGET and target_off not in exec_clean:
                        exec_clean.append(target_off)
                    elif chunk == EXEC_REPL and target_off not in exec_patched:
                        exec_patched.append(target_off)

        found_proxy = pclntab_scanner.find_function(data, pcln, PROXY_FUNC)
        if found_proxy is not None:
            entry_off, size = found_proxy
            if size < 4 or text_start + entry_off + 4 > limit:
                ok = False
            else:
                fn_off = text_start + entry_off
                w0 = struct.unpack_from("<I", data, fn_off)[0]
                if w0 == PROXY_CLEAN_INSN:
                    proxy_clean.append(fn_off)
                elif w0 == PROXY_RET_INSN:
                    proxy_patched.append(fn_off)

    exec_total = len(exec_clean) + len(exec_patched)
    proxy_total = len(proxy_clean) + len(proxy_patched)

    info: Dict[str, Any] = {
        "name": "plugin_cli",
        "exec_clean": [hex(x) for x in exec_clean],
        "exec_patched": [hex(x) for x in exec_patched],
        "proxy_clean": [hex(x) for x in proxy_clean],
        "proxy_patched": [hex(x) for x in proxy_patched],
    }

    if exec_total > 1 or proxy_total > 1:
        info["status"] = f"unexpected_count_exec_{exec_total}_proxy_{proxy_total}"
        return False, info

    if not ok:
        info["status"] = "invalid_function_bounds"
        return False, info

    if exec_total == 0 or proxy_total == 0:
        if verify:
            info["status"] = "unverified"
            return False, info
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if verify:
        v_ok = (
            len(exec_clean) == 0
            and len(exec_patched) == 1
            and len(proxy_clean) == 0
            and len(proxy_patched) == 1
        )
        info["status"] = "verified" if v_ok else "unverified"
        return v_ok, info

    if len(exec_clean) == 0 and len(proxy_clean) == 0:
        info["status"] = "already_patched"
        return True, info

    if dry_run:
        info["status"] = "dry_run"
        return True, info

    for off in exec_clean:
        data[off:off + len(EXEC_REPL)] = EXEC_REPL
    ret_bytes = struct.pack("<I", PROXY_RET_INSN)
    for off in proxy_clean:
        data[off:off + 4] = ret_bytes

    info["status"] = "patched"
    return True, info
