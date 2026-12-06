#!/usr/bin/env python3
"""
test_syscalls_fail_closed.py - Unit tests for fail-closed behavior in faccessat & fchmodat patchers.
"""
import os
import struct
import sys
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "syscalls"))

import elf_scanner
import pclntab_scanner
import faccessat
import fchmodat


def _build_go_elf(
    func_name: bytes,
    insns,
    include_text: bool = True,
    include_pcln: bool = True,
    crt_pad: int = 0xC0,
) -> bytearray:
    buf = bytearray(0x2400)
    buf[0:4] = elf_scanner.ELF_MAGIC
    buf[4] = 2  # ELFCLASS64
    buf[5] = 1  # ELFDATA2LSB
    buf[6] = 1  # EV_CURRENT
    struct.pack_into("<HH", buf, 16, 3, elf_scanner.EM_AARCH64)

    shstr = b"\x00.shstrtab\x00.rela.dyn\x00.lrodata\x00.text\x00.go.module\x00"
    shstr_off = 0x200
    rela_off = 0x300
    pcln_off = 0x500
    text_off = 0xA00
    mod_off = 0xE00

    text_va = 0x5000
    pcln_va = 0x2500
    mod_va = 0x9000

    buf[shstr_off:shstr_off + len(shstr)] = shstr

    entry_off = 0x20
    func_size = len(insns) * 4

    if include_pcln:
        funcname_rel = 72
        pcln_rel = 160
        struct.pack_into(
            "<IBBBBQQQQQQQQ",
            buf,
            pcln_off,
            0xFFFFFFF1, 0, 0, 4, 8,
            2, 1, 0, funcname_rel, 0, 0, 0, pcln_rel,
        )
        buf[pcln_off + funcname_rel:pcln_off + funcname_rel + len(func_name) + 1] = func_name + b"\x00"

        pt = pcln_off + pcln_rel
        struct.pack_into("<II", buf, pt, entry_off, 64)
        struct.pack_into("<II", buf, pt + 8, entry_off + func_size, 0)
        struct.pack_into("<Ii", buf, pt + 64, entry_off, 0)

        struct.pack_into("<QQq", buf, rela_off, mod_va, 1027, pcln_va)
        struct.pack_into("<QQq", buf, rela_off + 24, mod_va + 0xB0, 1027, text_va + crt_pad)

    code_off = text_off + crt_pad + entry_off
    for i, word in enumerate(insns):
        struct.pack_into("<I", buf, code_off + i * 4, word)

    shoff = 0x1000
    sections = [
        (0, 0, 0, 0, 0, 0),
        (shstr.index(b".shstrtab"), 3, 0, 0, shstr_off, len(shstr)),
        (shstr.index(b".rela.dyn"), 4, elf_scanner.SHF_ALLOC, 0x2300, rela_off, 48),
        (shstr.index(b".lrodata"), 1, elf_scanner.SHF_ALLOC, pcln_va, pcln_off, 0x300),
        (shstr.index(b".go.module"), 1, elf_scanner.SHF_ALLOC | 1, mod_va, mod_off, 0x200),
    ]
    if include_text:
        sections.append(
            (shstr.index(b".text"), 1, elf_scanner.SHF_ALLOC | 4, text_va, text_off, 0x300)
        )

    struct.pack_into("<Q", buf, 40, shoff)
    struct.pack_into("<HHH", buf, 58, 64, len(sections), 1)
    for idx, (nm, tp, fl, va, off, sz) in enumerate(sections):
        struct.pack_into("<IIQQQQ", buf, shoff + idx * 64, nm, tp, fl, va, off, sz)

    return buf


class _BaseSyscallPatchTests:
    MOD = None
    FUNC_NAME = b""
    OLD_IMM = 0
    NEW_IMM = 0

    def _insns_for(self, imm: int):
        word = struct.unpack("<I", pclntab_scanner.encode_movz_x0(imm))[0]
        return [0xD503201F, word, 0xD65F03C0]

    def test_01_clean_apply_verify_idempotent(self):
        buf = _build_go_elf(self.FUNC_NAME, self._insns_for(self.OLD_IMM))

        ok, info = self.MOD.apply(buf, verify=True)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "unverified")
        self.assertEqual(len(info["patched_sites"]), 1)

        ok, info = self.MOD.apply(buf, dry_run=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "dry_run")

        ok, info = self.MOD.apply(buf, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(len(info["patched_sites"]), 1)

        ok, info = self.MOD.apply(buf, verify=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "verified")
        self.assertEqual(len(info["already_sites"]), 1)
        self.assertEqual(len(info["patched_sites"]), 0)

        ok, info = self.MOD.apply(buf, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "already_patched")

    def test_02_missing_text_section_fails_closed(self):
        buf = _build_go_elf(self.FUNC_NAME, self._insns_for(self.OLD_IMM), include_text=False)

        for kwargs in (
            {"allow_missing": False},
            {"allow_missing": True},
            {"verify": True},
            {"dry_run": True},
        ):
            ok, info = self.MOD.apply(buf, **kwargs)
            self.assertFalse(ok, f"Expected fail-closed with {kwargs}, got {info}")
            self.assertNotEqual(info.get("status"), "already_patched")

    def test_03_missing_pclntab_fails_closed(self):
        buf = _build_go_elf(self.FUNC_NAME, self._insns_for(self.OLD_IMM), include_pcln=False)

        for kwargs in (
            {"allow_missing": False},
            {"allow_missing": True},
            {"verify": True},
            {"dry_run": True},
        ):
            ok, info = self.MOD.apply(buf, **kwargs)
            self.assertFalse(ok, f"Expected fail-closed with {kwargs}, got {info}")
            self.assertNotEqual(info.get("status"), "already_patched")

    def test_04_zero_matches_never_reports_already_patched(self):
        buf = _build_go_elf(b"other.UnrelatedFunc", self._insns_for(self.OLD_IMM))

        ok, info = self.MOD.apply(buf, allow_missing=False)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "missing_signature")

        ok, info = self.MOD.apply(buf, verify=True, allow_missing=True)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "unverified")

        ok, info = self.MOD.apply(buf, allow_missing=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "skipped_missing")
        self.assertNotEqual(info["status"], "already_patched")

    def test_05_verify_fails_when_unpatched_sites_remain(self):
        elf_patched = _build_go_elf(self.FUNC_NAME, self._insns_for(self.NEW_IMM))
        elf_unpatched = _build_go_elf(self.FUNC_NAME, self._insns_for(self.OLD_IMM))
        combined = bytearray(elf_patched + elf_unpatched)

        # Must fail verify when 1 site is patched and 1 site remains unpatched
        ok, info = self.MOD.apply(combined, verify=True)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "unverified")
        self.assertEqual(len(info["already_sites"]), 1)
        self.assertEqual(len(info["patched_sites"]), 1)

        # Applying patches the remaining site; verify must now succeed
        ok, info = self.MOD.apply(combined, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(len(info["patched_sites"]), 1)

        ok, info = self.MOD.apply(combined, verify=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "verified")
        self.assertEqual(len(info["already_sites"]), 2)
        self.assertEqual(len(info["patched_sites"]), 0)

    def test_06_embedded_non_go_elf_is_tolerated_when_primary_matches(self):
        primary_go = _build_go_elf(self.FUNC_NAME, self._insns_for(self.OLD_IMM))
        embedded_c = _build_go_elf(b"not_go", [0xD503201F], include_pcln=False)
        combined = bytearray(primary_go + embedded_c)

        ok, info = self.MOD.apply(combined, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(len(info["patched_sites"]), 1)

        ok, info = self.MOD.apply(combined, verify=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "verified")

    def test_07_non_elf_data_fails_closed(self):
        ok, info = self.MOD.apply(bytearray(b"not an elf binary"), allow_missing=True)
        self.assertFalse(ok)
        self.assertEqual(info.get("error"), "no_elf_found")


class TestFaccessatFailClosed(_BaseSyscallPatchTests, unittest.TestCase):
    MOD = faccessat
    FUNC_NAME = b"syscall.faccessat2"
    OLD_IMM = faccessat.FACCESSAT2_IMM
    NEW_IMM = faccessat.FACCESSAT_IMM


class TestFchmodatFailClosed(_BaseSyscallPatchTests, unittest.TestCase):
    MOD = fchmodat
    FUNC_NAME = b"syscall.fchmodat2"
    OLD_IMM = fchmodat.FCHMODAT2_IMM
    NEW_IMM = fchmodat.FCHMODAT_IMM


if __name__ == "__main__":
    unittest.main()
