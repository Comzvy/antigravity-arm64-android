#!/usr/bin/env python3
"""
test_pclntab_scanner.py - Unit tests for AArch64 MOVZ encoding, pclntab lookup, and PIE text resolution.
"""
import unittest
import os
import sys
import struct

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))

import elf_scanner
import pclntab_scanner

class TestPclntabScanner(unittest.TestCase):
    def _build_pie_elf(
        self,
        base: int = 0,
        text_start_hdr: int = 0,
        include_rela: bool = True,
        crt_pad: int = 0xC0,
    ) -> bytearray:
        buf = bytearray(base + 0x2000)
        # ELF64 AArch64 ET_DYN (3)
        buf[base:base + 4] = elf_scanner.ELF_MAGIC
        buf[base + 4] = 2
        buf[base + 5] = 1
        buf[base + 6] = 1
        struct.pack_into("<HH", buf, base + 16, 3, elf_scanner.EM_AARCH64)

        shstr = b"\x00.shstrtab\x00.rela.dyn\x00.lrodata\x00.text\x00.go.module\x00"
        shstr_off = 0x200
        rela_off = 0x300
        pcln_off = 0x500
        text_off = 0x800
        mod_off = 0xC00

        text_va = 0x5000
        pcln_va = 0x2500
        mod_va = 0x9000

        buf[base + shstr_off:base + shstr_off + len(shstr)] = shstr

        # pcHeader (Go 1.20 magic 0xfffffff1) inside .lrodata
        struct.pack_into(
            "<IBBBBQQQQQQQQ",
            buf,
            base + pcln_off,
            0xFFFFFFF1, 0, 0, 4, 8,
            1, 1, text_start_hdr, 72, 0, 0, 0, 128,
        )
        buf[base + pcln_off + 72:base + pcln_off + 80] = b"main.go\x00"

        # .rela.dyn entries (24B each: r_offset, r_info, r_addend)
        rela_count = 0
        if include_rela:
            # Noise R_AARCH64_RELATIVE outside moduledata
            struct.pack_into("<QQq", buf, base + rela_off + rela_count * 24, 0x8000, 1027, text_va + 0x10)
            rela_count += 1
            # Non-relative relocation pointing to pcln_va (must be ignored)
            struct.pack_into("<QQq", buf, base + rela_off + rela_count * 24, 0x8100, 257, pcln_va)
            rela_count += 1
            # firstmoduledata.pcHeader -> pcln_va
            struct.pack_into("<QQq", buf, base + rela_off + rela_count * 24, mod_va, 1027, pcln_va)
            rela_count += 1
            # Higher address candidate inside moduledata + 0x100
            struct.pack_into("<QQq", buf, base + rela_off + rela_count * 24, mod_va + 0xA8, 1027, text_va + crt_pad + 0x20)
            rela_count += 1
            # Minimum runtime.text inside moduledata + 0x100
            struct.pack_into("<QQq", buf, base + rela_off + rela_count * 24, mod_va + 0xB0, 1027, text_va + crt_pad)
            rela_count += 1

        # Section headers at base + 0x1000
        shoff = 0x1000
        sections = [
            (0, 0, 0, 0, 0, 0),
            (shstr.index(b".shstrtab"), 3, 0, 0, shstr_off, len(shstr)),
            (shstr.index(b".lrodata"), 1, elf_scanner.SHF_ALLOC, pcln_va, pcln_off, 0x200),
            (shstr.index(b".text"), 1, elf_scanner.SHF_ALLOC | 4, text_va, text_off, 0x300),
            (shstr.index(b".go.module"), 1, elf_scanner.SHF_ALLOC | 1, mod_va, mod_off, 0x200),
        ]
        if include_rela:
            sections.append(
                (shstr.index(b".rela.dyn"), 4, elf_scanner.SHF_ALLOC, 0x2300, rela_off, rela_count * 24)
            )

        struct.pack_into("<Q", buf, base + 40, shoff)
        struct.pack_into("<HHH", buf, base + 58, 64, len(sections), 1)
        for idx, (nm, tp, fl, va, off, sz) in enumerate(sections):
            struct.pack_into("<IIQQQQ", buf, base + shoff + idx * 64, nm, tp, fl, va, off, sz)

        return buf

    def test_01_encode_movz_x0(self):
        # 439 (0x1b7): MOVZ X0, #439 -> 0xd28036e0 (LE: e0 36 80 d2)
        enc_439 = pclntab_scanner.encode_movz_x0(439)
        self.assertEqual(enc_439, bytes.fromhex("e03680d2"))

        # 48 (0x30): MOVZ X0, #48 -> 0xd2800600 (LE: 00 06 80 d2)
        enc_48 = pclntab_scanner.encode_movz_x0(48)
        self.assertEqual(enc_48, bytes.fromhex("000680d2"))

        # 452 (0x1c4): MOVZ X0, #452 -> 0xd2803880 (LE: 80 38 80 d2)
        enc_452 = pclntab_scanner.encode_movz_x0(452)
        self.assertEqual(enc_452, bytes.fromhex("803880d2"))

        # 53 (0x35): MOVZ X0, #53 -> 0xd28006a0 (LE: a0 06 80 d2)
        enc_53 = pclntab_scanner.encode_movz_x0(53)
        self.assertEqual(enc_53, bytes.fromhex("a00680d2"))

    def test_02_find_function_direct_and_cache(self):
        import struct
        data = bytearray(1024)
        # funcnametab at 200
        data[200:213] = b"runtime.main\x00"
        data[213:232] = b"syscall.faccessat2\x00"

        # pt at 400 with 3 entries
        struct.pack_into("<II", data, 400, 0x1000, 100)
        struct.pack_into("<II", data, 408, 0x2000, 120)
        struct.pack_into("<II", data, 416, 0x2500, 0)

        # _func records at 500 and 520
        struct.pack_into("<Ii", data, 500, 0x1000, 0)
        struct.pack_into("<Ii", data, 520, 0x2000, 13)

        pcln = {"pcln_base": 0, "funcname_off": 200, "pcln_off": 400, "nfunc": 3}
        found = pclntab_scanner.find_function(data, pcln, "syscall.faccessat2")
        self.assertEqual(found, (0x2000, 0x500))

        # Check cache
        self.assertIn("_cache", pcln)
        self.assertEqual(pcln["_cache"]["syscall.faccessat2"], (0x2000, 0x500))

        # Non-existent function
        not_found = pclntab_scanner.find_function(data, pcln, "non.existent.func")
        self.assertIsNone(not_found)
        self.assertIsNone(pcln["_cache"]["non.existent.func"])

    def test_03_encode_movz_generic(self):
        self.assertEqual(pclntab_scanner.encode_movz(0, 434), bytes.fromhex("403680d2"))
        self.assertEqual(pclntab_scanner.encode_movz(2, 38), bytes.fromhex("c20480d2"))
        with self.assertRaises(ValueError):
            pclntab_scanner.encode_movz(32, 1)
        with self.assertRaises(ValueError):
            pclntab_scanner.encode_movz(0, 0x10000)

    def test_04_resolve_text_start_header(self):
        buf = self._build_pie_elf(text_start_hdr=0x50C0, include_rela=False)
        pcln = pclntab_scanner.find_pclntab(buf, 0, len(buf))
        self.assertIsNotNone(pcln)
        text_off, _ = elf_scanner.get_text_section(buf, 0)
        resolved = pclntab_scanner.resolve_text_start(buf, 0, len(buf), pcln, text_off)
        self.assertEqual(resolved, text_off + 0xC0)

    def test_05_resolve_text_start_rela_dyn_and_embedded_base(self):
        for base in (0, 0x400):
            buf = self._build_pie_elf(base=base, text_start_hdr=0, include_rela=True, crt_pad=0xC0)
            pcln = pclntab_scanner.find_pclntab(buf, base, len(buf))
            self.assertIsNotNone(pcln)
            text_off, _ = elf_scanner.get_text_section(buf, base)
            resolved = pclntab_scanner.resolve_text_start(buf, base, len(buf), pcln, text_off)
            self.assertEqual(resolved, text_off + 0xC0)

    def test_06_resolve_text_start_fallback_without_rela(self):
        buf = self._build_pie_elf(text_start_hdr=0, include_rela=False)
        pcln = pclntab_scanner.find_pclntab(buf, 0, len(buf))
        self.assertIsNotNone(pcln)
        text_off, _ = elf_scanner.get_text_section(buf, 0)
        resolved = pclntab_scanner.resolve_text_start(buf, 0, len(buf), pcln, text_off)
        self.assertEqual(resolved, text_off)

if __name__ == "__main__":
    unittest.main()
