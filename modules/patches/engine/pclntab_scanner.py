"""
pclntab_scanner.py - Resolves Go runtime functions via pclntab and encodes AArch64 MOVZ instructions.
"""
import struct
from typing import Optional, Tuple, Dict, Any, Union

try:
    import elf_scanner
except ImportError:
    from . import elf_scanner

PCLN_MAGICS = (b"\xf1\xff\xff\xff", b"\xf2\xff\xff\xff", b"\xf0\xff\xff\xff")
R_AARCH64_RELATIVE = 1027

def encode_movz(reg: int, imm: int) -> bytes:
    """Encode AArch64 MOVZ X<reg>, #imm."""
    if not (0 <= reg <= 31):
        raise ValueError(f"Invalid AArch64 register index: {reg}")
    if not (0 <= imm <= 0xFFFF):
        raise ValueError(f"Immediate out of 16-bit range: {imm}")
    return struct.pack("<I", 0xD2800000 | (imm << 5) | reg)

def encode_movz_x0(imm: int) -> bytes:
    """Encode AArch64 MOVZ X0, #imm"""
    return encode_movz(0, imm)

def find_pclntab(data: Union[bytes, bytearray, memoryview], base: int, region_end: int) -> Optional[Dict[str, Any]]:
    for magic in PCLN_MAGICS:
        pos = base
        while True:
            pos = data.find(magic, pos, region_end)
            if pos < 0:
                break
            if pos + 72 <= len(data):
                try:
                    f = struct.unpack_from("<IBBBBQQQQQQQQ", data, pos)
                except struct.error:
                    f = None
                if f is not None:
                    min_lc, ptr_size, nfunc = f[3], f[4], f[5]
                    funcname_off, pcln_off = f[8], f[12]
                    ft = pos + funcname_off
                    pt = pos + pcln_off
                    if (
                        min_lc == 4
                        and ptr_size == 8
                        and 1 <= nfunc <= 1000000
                        and base <= ft < region_end
                        and base <= pt < region_end
                        and pt + nfunc * 8 <= len(data)
                    ):
                        return {
                            "pcln_base": pos,
                            "funcname_off": funcname_off,
                            "pcln_off": pcln_off,
                            "nfunc": nfunc
                        }
            pos += 4
    return None

def find_function(data: Union[bytes, bytearray, memoryview], pcln: Dict[str, Any], func_name: str) -> Optional[Tuple[int, int]]:
    cache = pcln.setdefault("_cache", {})
    if func_name in cache:
        return cache[func_name]

    ft = pcln["pcln_base"] + pcln["funcname_off"]
    pt = pcln["pcln_base"] + pcln["pcln_off"]
    nfunc = pcln["nfunc"]

    target_bytes = func_name.encode("utf-8") + b"\x00"
    name_offsets = set()
    pos = ft
    limit = pt if pt > ft else len(data)

    while True:
        pos = data.find(target_bytes, pos, limit)
        if pos == -1:
            break
        if pos == ft or data[pos - 1] == 0:
            name_offsets.add(pos - ft)
        pos += 1

    if not name_offsets:
        cache[func_name] = None
        return None

    for i in range(nfunc):
        entry_off, func_off = struct.unpack_from("<II", data, pt + i * 8)
        try:
            _entry, name_off = struct.unpack_from("<Ii", data, pt + func_off)
        except struct.error:
            continue
        if name_off in name_offsets:
            if i + 1 < nfunc:
                next_entry = struct.unpack_from("<II", data, pt + (i + 1) * 8)[0]
                size = next_entry - entry_off
            else:
                size = 0
            res = (entry_off, size)
            cache[func_name] = res
            return res

    cache[func_name] = None
    return None

def resolve_text_start(
    data: Union[bytes, bytearray, memoryview],
    base: int,
    region_end: int,
    pcln: Dict[str, Any],
    text_off: int
) -> int:
    """Resolve the Go runtime.text file offset for PIE binaries via pcHeader.textStart or .rela.dyn."""
    cache = pcln.setdefault("_text_start_cache", {})
    cache_key = (base, text_off)
    if cache_key in cache:
        return cache[cache_key]

    def _finish(val: int) -> int:
        cache[cache_key] = val
        return val

    pcln_base = pcln["pcln_base"]
    limit = min(region_end, len(data))
    if pcln_base + 32 > limit:
        return _finish(text_off)

    sections = elf_scanner.get_sections(data, base)
    text_sec = elf_scanner.find_section(sections, b".text")
    if text_sec is None:
        return _finish(text_off)

    text_sh_addr = text_sec["addr"]
    text_sh_size = text_sec["size"]
    text_start = struct.unpack_from("<Q", data, pcln_base + 24)[0]
    if text_start != 0 and text_sh_addr <= text_start < text_sh_addr + text_sh_size:
        return _finish(text_off + (text_start - text_sh_addr))

    rela_sec = elf_scanner.find_section(sections, b".rela.dyn")
    if rela_sec is None:
        return _finish(text_off)

    pcln_vaddr = elf_scanner.offset_to_vaddr(sections, base, pcln_base)
    if pcln_vaddr is None:
        return _finish(text_off)

    rela_start = base + rela_sec["offset"]
    rela_end = min(limit, rela_start + rela_sec["size"])
    if rela_start < base or rela_end <= rela_start:
        return _finish(text_off)

    usable_len = ((rela_end - rela_start) // 24) * 24
    if usable_len == 0:
        return _finish(text_off)

    moduledata_vaddrs = set()
    text_relas = []
    rela_view = memoryview(data)[rela_start:rela_start + usable_len]
    for r_offset, r_info, r_addend in struct.iter_unpack("<QQq", rela_view):
        if (r_info & 0xFFFFFFFF) != R_AARCH64_RELATIVE:
            continue
        if r_addend == pcln_vaddr:
            moduledata_vaddrs.add(r_offset)
        if text_sh_addr <= r_addend <= text_sh_addr + 0x1000:
            text_relas.append((r_offset, r_addend))

    if not moduledata_vaddrs:
        return _finish(text_off)

    cands = [
        r_addend
        for r_offset, r_addend in text_relas
        if any(mv <= r_offset <= mv + 0x100 for mv in moduledata_vaddrs)
    ]
    if not cands:
        return _finish(text_off)

    return _finish(text_off + (min(cands) - text_sh_addr))
