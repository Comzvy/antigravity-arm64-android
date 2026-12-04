#!/usr/bin/env python3
"""
test_plugin_cli.py - Unit tests for plugin_cli patch module (os.executable & ignoreCommandProxy).
"""
import os
import struct
import sys
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "pty_shell"))

import elf_scanner
import plugin_cli


def _encode_adrp_add(pc_vaddr: int, target_vaddr: int, reg: int = 0) -> tuple:
    target_page = target_vaddr & ~0xFFF
    pc_page = pc_vaddr & ~0xFFF
    delta_pages = (target_page - pc_page) >> 12
    imm21 = delta_pages & 0x1FFFFF
    immlo = imm21 & 0x3
    immhi = (imm21 >> 2) & 0x7FFFF
    w_adrp = 0x90000000 | (immlo << 29) | (immhi << 5) | (reg & 0x1F)
    imm12 = target_vaddr & 0xFFF
    w_add = 0x91000000 | (imm12 << 10) | ((reg & 0x1F) << 5) | (reg & 0x1F)
    return w_adrp, w_add


def _build_plugin_cli_elf(
    include_exec: bool = True,
    include_proxy: bool = True,
    proxy_w0: int = plugin_cli.PROXY_CLEAN_INSN,
    text_before_rodata: bool = False,
) -> dict:
    buf = bytearray(0x6000)
    buf[0:4] = elf_scanner.ELF_MAGIC
    buf[4] = 2
    buf[5] = 1
    buf[6] = 1
    struct.pack_into("<HH", buf, 16, 3, elf_scanner.EM_AARCH64)

    shstr = b"\x00.shstrtab\x00.rela.dyn\x00.lrodata\x00.rodata\x00.text\x00.go.module\x00"
    shstr_off = 0x200
    rela_off = 0x300
    pcln_off = 0x500
    rodata_off = 0x1000
    text_off = 0x2000
    mod_off = 0x3000

    if text_before_rodata:
        text_va = 0x4000
        rodata_va = 0x8000
    else:
        # Negative ADRP offset case (mirrors v2.38.0 where .rodata < .text)
        rodata_va = 0x4000
        text_va = 0x8000
    pcln_va = 0x2500
    mod_va = 0xA000
    crt_pad = 0xC0

    buf[shstr_off:shstr_off + len(shstr)] = shstr

    decoy_off = rodata_off + 0x20
    target_off = rodata_off + 0x120
    buf[decoy_off:decoy_off + 14] = b"/proc/self/exe"
    buf[target_off:target_off + 14] = b"/proc/self/exe"
    target_va = rodata_va + (target_off - rodata_off)

    exec_entry = 0x20
    exec_size = 24
    proxy_entry = 0x80
    proxy_size = 16

    # Function code in .text
    exec_start = text_off + crt_pad + exec_entry
    exec_pc_va = text_va + crt_pad + exec_entry + 4
    w_adrp, w_add = _encode_adrp_add(exec_pc_va, target_va, reg=0)
    struct.pack_into("<IIII", buf, exec_start, 0xF9400B90, w_adrp, w_add, 0xD65F03C0)

    proxy_start = text_off + crt_pad + proxy_entry
    struct.pack_into("<II", buf, proxy_start, proxy_w0, 0xD65F03C0)

    # pclntab
    exec_name = plugin_cli.EXEC_FUNC.encode() if include_exec else b"other.exec"
    proxy_name = plugin_cli.PROXY_FUNC.encode() if include_proxy else b"other.proxy"
    funcnames = exec_name + b"\x00" + proxy_name + b"\x00"
    funcname_rel = 72
    pcln_rel = 256
    struct.pack_into(
        "<IBBBBQQQQQQQQ",
        buf,
        pcln_off,
        0xFFFFFFF1, 0, 0, 4, 8,
        3, 1, 0, funcname_rel, 0, 0, 0, pcln_rel,
    )
    buf[pcln_off + funcname_rel:pcln_off + funcname_rel + len(funcnames)] = funcnames

    pt = pcln_off + pcln_rel
    struct.pack_into("<II", buf, pt, exec_entry, 64)
    struct.pack_into("<II", buf, pt + 8, proxy_entry, 80)
    struct.pack_into("<II", buf, pt + 16, proxy_entry + proxy_size, 0)
    struct.pack_into("<Ii", buf, pt + 64, exec_entry, 0)
    struct.pack_into("<Ii", buf, pt + 80, proxy_entry, len(exec_name) + 1)

    struct.pack_into("<QQq", buf, rela_off, mod_va, 1027, pcln_va)
    struct.pack_into("<QQq", buf, rela_off + 24, mod_va + 0xB0, 1027, text_va + crt_pad)

    shoff = 0x4000
    sections = [
        (0, 0, 0, 0, 0, 0),
        (shstr.index(b".shstrtab"), 3, 0, 0, shstr_off, len(shstr)),
        (shstr.index(b".rela.dyn"), 4, elf_scanner.SHF_ALLOC, 0x2300, rela_off, 48),
        (shstr.index(b".lrodata"), 1, elf_scanner.SHF_ALLOC, pcln_va, pcln_off, 0x400),
        (shstr.index(b".rodata"), 1, elf_scanner.SHF_ALLOC, rodata_va, rodata_off, 0x400),
        (shstr.index(b".text"), 1, elf_scanner.SHF_ALLOC | 4, text_va, text_off, 0x400),
        (shstr.index(b".go.module"), 1, elf_scanner.SHF_ALLOC | 1, mod_va, mod_off, 0x200),
    ]
    struct.pack_into("<Q", buf, 40, shoff)
    struct.pack_into("<HHH", buf, 58, 64, len(sections), 1)
    for idx, (nm, tp, fl, va, off, sz) in enumerate(sections):
        struct.pack_into("<IIQQQQ", buf, shoff + idx * 64, nm, tp, fl, va, off, sz)

    return {
        "buf": buf,
        "decoy_off": decoy_off,
        "target_off": target_off,
        "proxy_off": proxy_start,
    }


class TestPluginCliPatch(unittest.TestCase):
    def test_01_clean_apply_verify_idempotent_negative_adrp(self):
        fx = _build_plugin_cli_elf(text_before_rodata=False)
        buf = fx["buf"]

        ok, info = plugin_cli.apply(buf, verify=True)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "unverified")

        ok, info = plugin_cli.apply(buf, dry_run=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "dry_run")
        self.assertEqual(bytes(buf[fx["target_off"]:fx["target_off"] + 14]), b"/proc/self/exe")
        self.assertEqual(struct.unpack_from("<I", buf, fx["proxy_off"])[0], plugin_cli.PROXY_CLEAN_INSN)

        ok, info = plugin_cli.apply(buf, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(bytes(buf[fx["target_off"]:fx["target_off"] + 14]), b"runtime/agy-ex")
        # Decoy string outside os.executable reference must remain untouched
        self.assertEqual(bytes(buf[fx["decoy_off"]:fx["decoy_off"] + 14]), b"/proc/self/exe")
        self.assertEqual(struct.unpack_from("<I", buf, fx["proxy_off"])[0], plugin_cli.PROXY_RET_INSN)

        ok, info = plugin_cli.apply(buf, verify=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "verified")

        ok, info = plugin_cli.apply(buf, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "already_patched")

    def test_02_positive_adrp_and_partial_patch(self):
        fx = _build_plugin_cli_elf(text_before_rodata=True)
        buf = fx["buf"]
        # Pre-patch only Sub-patch A
        buf[fx["target_off"]:fx["target_off"] + 14] = b"runtime/agy-ex"

        ok, info = plugin_cli.apply(buf, verify=True)
        self.assertFalse(ok)

        ok, info = plugin_cli.apply(buf, dry_run=False)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(struct.unpack_from("<I", buf, fx["proxy_off"])[0], plugin_cli.PROXY_RET_INSN)

        ok, info = plugin_cli.apply(buf, verify=True)
        self.assertTrue(ok)
        self.assertEqual(info["status"], "verified")

    def test_03_missing_subpatch_fails_closed(self):
        for kwargs in (
            {"include_exec": False, "include_proxy": True},
            {"include_exec": True, "include_proxy": False},
            {"include_exec": True, "include_proxy": True, "proxy_w0": 0xD503201F},
        ):
            fx = _build_plugin_cli_elf(**kwargs)
            buf = fx["buf"]
            ok, info = plugin_cli.apply(buf, allow_missing=False)
            self.assertFalse(ok, msg=f"Expected fail-closed for {kwargs}")
            self.assertEqual(info["status"], "missing_signature")

            ok, info = plugin_cli.apply(buf, allow_missing=True)
            self.assertTrue(ok)
            self.assertEqual(info["status"], "skipped_missing")


if __name__ == "__main__":
    unittest.main()
