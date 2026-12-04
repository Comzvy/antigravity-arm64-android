#!/usr/bin/env python3
"""
test_pidfd.py - Unit tests for internal/syscall/unix.PidFDOpen patch module.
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
import pidfd


def _build_pidfd_elf(
    insns=None,
    func_name: bytes = b"internal/syscall/unix.PidFDOpen",
    crt_pad: int = 0xC0,
) -> bytearray:
    buf = bytearray(0x2400)
    buf[0:4] = elf_scanner.ELF_MAGIC
    buf[4] = 2
    buf[5] = 1
    buf[6] = 1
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

    if insns is None:
        insns = [
            0xF9400B90,  # ldr x16, [x28, #16]
            0xD2803640,  # movz x0, #434
            0x97FEC71A,  # bl syscall.Syscall
            0xB4000142,  # cbz x2, +0x28
            0xD65F03C0,  # ret
        ]

    entry_off = 0x20
    func_size = len(insns) * 4

    pt = pcln_off + pcln_rel
    # functab[0]: target func -> func_record at pt + 64
    struct.pack_into("<II", buf, pt, entry_off, 64)
    # functab[1]: sentinel end
    struct.pack_into("<II", buf, pt + 8, entry_off + func_size, 0)
    # _func record at pt + 64
    struct.pack_into("<Ii", buf, pt + 64, entry_off, 0)

    # Relocations for PIE runtime.text = text_va + crt_pad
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
        (shstr.index(b".text"), 1, elf_scanner.SHF_ALLOC | 4, text_va, text_off, 0x300),
        (shstr.index(b".go.module"), 1, elf_scanner.SHF_ALLOC | 1, mod_va, mod_off, 0x200),
    ]
    struct.pack_into("<Q", buf, 40, shoff)
    struct.pack_into("<HHH", buf, 58, 64, len(sections), 1)
    for idx, (nm, tp, fl, va, off, sz) in enumerate(sections):
        struct.pack_into("<IIQQQQ", buf, shoff + idx * 64, nm, tp, fl, va, off, sz)

    return buf


class TestPidfdPatch(unittest.TestCase):
    def test_01_clean_apply_verify_idempotent(self):
        buf = _build_pidfd_elf()
        patch_site = 0xA00 + 0xC0 + 0x20 + 8  # insns[2]

        # Verify on clean must fail
        ok, info = pidfd.apply(buf, verify=True)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "unverified")

        # Dry run leaves binary intact
        ok, info = pidfd.apply(buf, dry_run=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "dry_run")
        self.assertEqual(struct.unpack_from("<I", buf, patch_site)[0], 0x97FEC71A)

        # Apply patches only word[i+1], keeping MOVZ X0, #434 and CBZ X2 intact
        ok, info = pidfd.apply(buf, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(struct.unpack_from("<I", buf, patch_site - 4)[0], 0xD2803640)
        self.assertEqual(struct.unpack_from("<I", buf, patch_site)[0], 0xD28004C2)
        self.assertEqual(struct.unpack_from("<I", buf, patch_site + 4)[0], 0xB4000142)

        # Verify succeeds
        ok, info = pidfd.apply(buf, verify=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "verified")

        # Re-apply is idempotent
        ok, info = pidfd.apply(buf, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "already_patched")

    def test_02_missing_fails_closed_unless_allowed(self):
        buf = _build_pidfd_elf(func_name=b"other.Func")
        ok, info = pidfd.apply(buf, allow_missing=False)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "missing_signature")

        ok, info = pidfd.apply(buf, allow_missing=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "skipped_missing")

        ok, info = pidfd.apply(buf, verify=True, allow_missing=True)
        self.assertFalse(ok)

    def test_03_ambiguous_fails_closed(self):
        insns = [
            0xD2803640, 0x94000010, 0xB4000042,
            0xD2803640, 0x94000020, 0xB4000042,
        ]
        buf = _build_pidfd_elf(insns=insns)
        ok, info = pidfd.apply(buf, allow_missing=True)
        self.assertFalse(ok)
        self.assertIn("unexpected_count_2", info["status"])


if __name__ == "__main__":
    unittest.main()
