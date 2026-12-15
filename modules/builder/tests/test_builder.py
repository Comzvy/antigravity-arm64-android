#!/usr/bin/env python3
"""
test_builder.py - Unit tests for modules/builder components.
"""
import unittest
import tempfile
import zipfile
import zlib
import struct
import re
import glob
import shutil
import sys
import os

if shutil.which("javac") is None or shutil.which("java") is None:
    _jvm_candidates = []
    if os.environ.get("JAVA_HOME"):
        _jvm_candidates.append(os.path.join(os.environ["JAVA_HOME"], "bin"))
    for _base in (os.environ.get("PREFIX"), os.path.join(os.environ.get("HOME", ""), "usr")):
        if _base:
            _jvm_candidates.extend(sorted(glob.glob(os.path.join(_base, "lib", "jvm", "*", "bin"))))
    for _jvm_bin in _jvm_candidates:
        if os.path.isfile(os.path.join(_jvm_bin, "javac")) and os.path.isfile(os.path.join(_jvm_bin, "java")):
            os.environ["PATH"] = _jvm_bin + os.pathsep + os.environ.get("PATH", "")
            os.environ.setdefault("JAVA_HOME", os.path.dirname(_jvm_bin))
            break

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
BUILDER_DIR = os.path.dirname(TESTS_DIR)
sys.path.insert(0, BUILDER_DIR)

import align


class TestBuilder(unittest.TestCase):

    def setUp(self):
        self.tmp_dir = tempfile.mkdtemp(prefix="test_builder_")

    def tearDown(self):
        shutil.rmtree(self.tmp_dir, ignore_errors=True)

    def test_python_zipalign(self):
        raw_zip = os.path.join(self.tmp_dir, "raw.zip")
        aligned_zip = os.path.join(self.tmp_dir, "aligned.zip")

        # Create an unaligned zip with uncompressed entries of odd lengths
        with zipfile.ZipFile(raw_zip, "w") as z:
            z.writestr("test1.txt", "123", compress_type=zipfile.ZIP_STORED)
            z.writestr("test2.bin", "1234567", compress_type=zipfile.ZIP_STORED)
            z.writestr("compressed.dat", "Hello world compressed content", compress_type=zipfile.ZIP_DEFLATED)

        # Run pure Python 4-byte aligner
        ok = align.align_with_python(raw_zip, aligned_zip, alignment=4)
        self.assertTrue(ok)
        self.assertTrue(os.path.isfile(aligned_zip))

        # Inspect offsets in aligned zip
        with open(aligned_zip, "rb") as f:
            data = f.read()

        with zipfile.ZipFile(aligned_zip, "r") as z:
            self.assertIsNone(z.testzip(), "CRC-32 verification failed on aligned ZIP!")
            self.assertEqual(z.read("test1.txt"), b"123")
            self.assertEqual(z.read("test2.bin"), b"1234567")
            self.assertEqual(z.read("compressed.dat"), b"Hello world compressed content")
            for info in z.infolist():
                if info.compress_type == 0:
                    # In a local header: fixed 30 bytes + len(name) + len(extra)
                    # We verify data start offset is a multiple of 4
                    header_offset = info.header_offset
                    data_offset = header_offset + 30 + len(info.filename.encode("utf-8")) + len(info.extra)
                    self.assertEqual(data_offset % 4, 0, f"Entry {info.filename} at offset {data_offset} not 4-byte aligned!")

    def test_python_zipalign_data_descriptor(self):
        """Ensure bit-3 Data Descriptor entries (LFH csize=0) align without payload corruption."""
        raw_zip = os.path.join(self.tmp_dir, "dd_raw.zip")
        aligned_zip = os.path.join(self.tmp_dir, "dd_aligned.zip")

        stored_payload = b"stored-dd-payload-123"
        deflated_raw = b"deflated data descriptor payload " * 10
        comp = zlib.compressobj(zlib.Z_DEFAULT_COMPRESSION, zlib.DEFLATED, -zlib.MAX_WBITS)
        deflated_payload = comp.compress(deflated_raw) + comp.flush()

        entries = [
            (b"stored.bin", zipfile.ZIP_STORED, stored_payload, stored_payload),
            (b"deflated.txt", zipfile.ZIP_DEFLATED, deflated_raw, deflated_payload),
        ]

        cd_records = []
        with open(raw_zip, "wb") as f:
            for name, method, raw_bytes, comp_bytes in entries:
                offset = f.tell()
                crc = zlib.crc32(raw_bytes) & 0xFFFFFFFF
                # Local File Header with bit 3 (0x0008) set and crc/csize/usize zeroed
                f.write(struct.pack(
                    "<IHHHHHIIIHH",
                    0x04034b50, 20, 0x0008, method, 0, 0,
                    0, 0, 0, len(name), 0
                ))
                f.write(name)
                f.write(comp_bytes)
                # Trailing Data Descriptor (PK\x07\x08 + crc + csize + usize)
                f.write(struct.pack("<IIII", 0x08074b50, crc, len(comp_bytes), len(raw_bytes)))
                cd_records.append((name, method, crc, len(comp_bytes), len(raw_bytes), offset))

            cd_start = f.tell()
            for name, method, crc, csize, usize, offset in cd_records:
                f.write(struct.pack(
                    "<IHHHHHHIIIHHHHHII",
                    0x02014b50, 20, 20, 0x0008, method, 0, 0,
                    crc, csize, usize, len(name), 0, 0, 0, 0, 0, offset
                ))
                f.write(name)
            cd_size = f.tell() - cd_start
            f.write(struct.pack(
                "<IHHHHIIH",
                0x06054b50, 0, 0, len(cd_records), len(cd_records), cd_size, cd_start, 0
            ))

        # Sanity-check input ZIP has LFH csize == 0 and valid ZipFile structure
        with zipfile.ZipFile(raw_zip, "r") as zin, open(raw_zip, "rb") as fin:
            self.assertIsNone(zin.testzip())
            for info in zin.infolist():
                fin.seek(info.header_offset)
                _, _, flag, _, _, _, _, lfh_csize, _, _, _ = struct.unpack("<IHHHHHIIIHH", fin.read(30))
                self.assertEqual(flag & 0x0008, 0x0008)
                self.assertEqual(lfh_csize, 0)

        self.assertTrue(align.align_with_python(raw_zip, aligned_zip, alignment=4))

        with zipfile.ZipFile(aligned_zip, "r") as zout, open(aligned_zip, "rb") as fout:
            self.assertIsNone(zout.testzip(), "Aligned data-descriptor ZIP failed CRC check")
            self.assertEqual(zout.read("stored.bin"), stored_payload)
            self.assertEqual(zout.read("deflated.txt"), deflated_raw)
            for info in zout.infolist():
                self.assertEqual(info.flag_bits & 0x0008, 0, f"Bit-3 flag still set on {info.filename}")
                fout.seek(info.header_offset)
                _, _, lfh_flag, _, _, _, lfh_crc, lfh_csize, lfh_usize, nlen, elen = struct.unpack(
                    "<IHHHHHIIIHH", fout.read(30)
                )
                self.assertEqual(lfh_flag & 0x0008, 0)
                self.assertEqual(lfh_crc, info.CRC)
                self.assertEqual(lfh_csize, info.compress_size)
                self.assertEqual(lfh_usize, info.file_size)
                if info.compress_type == zipfile.ZIP_STORED:
                    data_offset = info.header_offset + 30 + nlen + elen
                    self.assertEqual(data_offset % 4, 0)

    def test_01_gen_config_build_dir(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        build_dir = os.path.join(self.tmp_dir, "build")
        cmd = [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir]
        res = subprocess.run(cmd, capture_output=True, text=True, cwd=project_root)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "res", "values", "gen.xml")))
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "gen", "com", "agy", "BuildConfig.java")))
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "AndroidManifest.xml")))

    def test_02_r_java_overlay_and_dedup(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        tools_dir = os.path.join(project_root, "tools")
        android_jar = os.path.join(tools_dir, "android.jar")
        res_dir = os.path.join(project_root, "app", "src", "main", "res")

        # Test release mode (com.agy) -> single call
        build_dir = os.path.join(self.tmp_dir, "build_rel")
        cmd_cfg = [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir]
        subprocess.run(cmd_cfg, check=True, cwd=project_root)
        gen_dir = os.path.join(build_dir, "gen")
        manifest = os.path.join(build_dir, "AndroidManifest.xml")
        overlay_res = os.path.join(build_dir, "res")

        cmd_r = ["bash", os.path.join(BUILDER_DIR, "02_r_java.sh"), gen_dir, manifest, res_dir, android_jar, overlay_res]
        res = subprocess.run(cmd_r, capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertNotIn("Generating fallback com.agy.R", res.stdout)
        self.assertTrue(os.path.isfile(os.path.join(gen_dir, "com", "agy", "R.java")))

        # Test dev mode (com.agy.dev) -> generates both com.agy.dev.R and fallback com.agy.R
        build_dir_dev = os.path.join(self.tmp_dir, "build_dev")
        subprocess.run(cmd_cfg[:2] + [build_dir_dev], check=True, cwd=project_root, env={**os.environ, "DEV_MODE": "1"})
        gen_dir_dev = os.path.join(build_dir_dev, "gen")
        manifest_dev = os.path.join(build_dir_dev, "AndroidManifest.xml")
        overlay_res_dev = os.path.join(build_dir_dev, "res")

        cmd_r_dev = ["bash", os.path.join(BUILDER_DIR, "02_r_java.sh"), gen_dir_dev, manifest_dev, res_dir, android_jar, overlay_res_dev]
        res_dev = subprocess.run(cmd_r_dev, capture_output=True, text=True)
        self.assertEqual(res_dev.returncode, 0, res_dev.stderr)
        self.assertIn("Generating fallback com.agy.R", res_dev.stdout)
        self.assertTrue(os.path.isfile(os.path.join(gen_dir_dev, "com", "agy", "R.java")))
        self.assertTrue(os.path.isfile(os.path.join(gen_dir_dev, "com", "agy", "dev", "R.java")))

    def test_03_and_04_compile_and_dex_argfile(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        tools_dir = os.path.join(project_root, "tools")
        android_jar = os.path.join(tools_dir, "android.jar")
        r8_jar = os.path.join(tools_dir, "r8.jar")

        build_dir = os.path.join(self.tmp_dir, "build_pipeline")
        subprocess.run([sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir], check=True, cwd=project_root)
        gen_dir = os.path.join(build_dir, "gen")
        manifest = os.path.join(build_dir, "AndroidManifest.xml")
        res_dir = os.path.join(project_root, "app", "src", "main", "res")
        overlay_res = os.path.join(build_dir, "res")
        subprocess.run(["bash", os.path.join(BUILDER_DIR, "02_r_java.sh"), gen_dir, manifest, res_dir, android_jar, overlay_res], check=True)

        obj_dir = os.path.join(build_dir, "obj")
        src_dir = os.path.join(project_root, "app", "src", "main", "java")
        cmd_comp = ["bash", os.path.join(BUILDER_DIR, "03_compile_java.sh"), obj_dir, gen_dir, src_dir, android_jar]
        res_comp = subprocess.run(cmd_comp, capture_output=True, text=True, env={**os.environ, "BUILD_DIR": build_dir})
        self.assertEqual(res_comp.returncode, 0, res_comp.stderr)
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "java_sources.txt")))

        dex_dir = os.path.join(build_dir, "dex")
        cmd_dex = ["bash", os.path.join(BUILDER_DIR, "04_dex.sh"), dex_dir, obj_dir, r8_jar, android_jar, "24"]
        res_dex = subprocess.run(cmd_dex, capture_output=True, text=True, env={**os.environ, "BUILD_DIR": build_dir})
        self.assertEqual(res_dex.returncode, 0, res_dex.stderr)
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "class_files.txt")))
        self.assertTrue(os.path.isfile(os.path.join(dex_dir, "classes.dex")))

    def test_04_dex_paths_with_spaces(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        tools_dir = os.path.join(project_root, "tools")
        android_jar = os.path.join(tools_dir, "android.jar")
        r8_jar = os.path.join(tools_dir, "r8.jar")

        space_build = os.path.join(self.tmp_dir, "build with spaces")
        src_dir = os.path.join(space_build, "src")
        obj_dir = os.path.join(space_build, "obj")
        dex_dir = os.path.join(space_build, "dex")
        os.makedirs(src_dir, exist_ok=True)
        os.makedirs(obj_dir, exist_ok=True)
        java_file = os.path.join(src_dir, "SpaceSample.java")
        with open(java_file, "w", encoding="utf-8") as f:
            f.write("public class SpaceSample { public static class Inner {} }\n")

        subprocess.run(["javac", "-source", "1.8", "-target", "1.8", "-d", obj_dir, java_file], check=True)
        res = subprocess.run(
            ["bash", os.path.join(BUILDER_DIR, "04_dex.sh"), dex_dir, obj_dir, r8_jar, android_jar, "24"],
            capture_output=True,
            text=True,
            env={**os.environ, "BUILD_DIR": space_build},
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertTrue(os.path.isfile(os.path.join(dex_dir, "classes.dex")))

    def test_06_package_custom_build_dir_includes_jnilibs(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        jnilib = os.path.join(project_root, "app", "src", "main", "jniLibs", "arm64-v8a", "libagy_native.so")
        if not os.path.isfile(jnilib):
            self.skipTest("libagy_native.so not built yet")

        custom_build = os.path.join(self.tmp_dir, "custom_out")
        subprocess.run([sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), custom_build], check=True, cwd=project_root)

        dex_dir = os.path.join(custom_build, "dex")
        stage_assets = os.path.join(custom_build, "staging", "assets")
        os.makedirs(dex_dir, exist_ok=True)
        os.makedirs(stage_assets, exist_ok=True)
        dummy_dex = os.path.join(dex_dir, "classes.dex")
        with open(dummy_dex, "wb") as f:
            f.write(b"dex\n035\x00")
        unaligned_apk = os.path.join(custom_build, "unaligned.apk")

        clean_env = {k: v for k, v in os.environ.items() if k not in ("PROJECT_ROOT", "APP_DIR", "BUILD_DIR")}
        res = subprocess.run(
            [
                "bash",
                os.path.join(BUILDER_DIR, "06_package.sh"),
                unaligned_apk,
                os.path.join(custom_build, "AndroidManifest.xml"),
                os.path.join(project_root, "app", "src", "main", "res"),
                os.path.join(project_root, "tools", "android.jar"),
                stage_assets,
                dummy_dex,
                os.path.join(custom_build, "res"),
            ],
            capture_output=True,
            text=True,
            env=clean_env,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        with zipfile.ZipFile(unaligned_apk, "r") as z:
            self.assertIn("lib/arm64-v8a/libagy_native.so", z.namelist())

    def test_08_sign_v2_v3_only_no_v1_entries(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        keystore = os.path.join(project_root, "tools", "debug.keystore")
        android_jar = os.path.join(project_root, "tools", "android.jar")
        if not (shutil.which("apksigner") and shutil.which("aapt") and os.path.isfile(keystore) and os.path.isfile(android_jar)):
            self.skipTest("apksigner, aapt, tools/debug.keystore, or tools/android.jar not available")

        manifest = os.path.join(self.tmp_dir, "AndroidManifest.xml")
        with open(manifest, "w", encoding="utf-8") as f:
            f.write(
                '<?xml version="1.0" encoding="utf-8"?>\n'
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.agy.sigtest">\n'
                '    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="28" />\n'
                '    <application android:label="SigTest" />\n'
                '</manifest>\n'
            )

        raw_apk = os.path.join(self.tmp_dir, "raw.apk")
        aligned_apk = os.path.join(self.tmp_dir, "aligned.apk")
        signed_apk = os.path.join(self.tmp_dir, "signed.apk")

        res_pkg = subprocess.run(
            ["aapt", "package", "-f", "-M", manifest, "-I", android_jar, "-F", raw_apk],
            capture_output=True,
            text=True,
        )
        self.assertEqual(res_pkg.returncode, 0, res_pkg.stderr)
        self.assertTrue(align.align_with_python(raw_apk, aligned_apk, alignment=4))

        res_sign = subprocess.run(
            ["bash", os.path.join(BUILDER_DIR, "08_sign.sh"), aligned_apk, signed_apk, keystore],
            capture_output=True,
            text=True,
        )
        self.assertEqual(res_sign.returncode, 0, res_sign.stderr)
        self.assertTrue(os.path.isfile(signed_apk))

        res_verify = subprocess.run(
            ["apksigner", "verify", "--verbose", signed_apk],
            capture_output=True,
            text=True,
        )
        self.assertEqual(res_verify.returncode, 0, res_verify.stderr)
        self.assertIn("Verified using v1 scheme (JAR signing): false", res_verify.stdout)
        self.assertIn("Verified using v2 scheme (APK Signature Scheme v2): true", res_verify.stdout)
        self.assertIn("Verified using v3 scheme (APK Signature Scheme v3): true", res_verify.stdout)

        with zipfile.ZipFile(signed_apk, "r") as z:
            v1_entries = [
                n for n in z.namelist()
                if n == "META-INF/MANIFEST.MF" or n.startswith("META-INF/ANDROIDD.")
            ]
            self.assertEqual(v1_entries, [], f"Unexpected v1 JAR signature entries: {v1_entries}")

        # Verify AGY_REQUIRE_RELEASE_KEYSTORE=1 fails closed on debug.keystore
        res_fail = subprocess.run(
            ["bash", os.path.join(BUILDER_DIR, "08_sign.sh"), aligned_apk, os.path.join(self.tmp_dir, "blocked.apk"), keystore],
            capture_output=True,
            text=True,
            env={**os.environ, "AGY_REQUIRE_RELEASE_KEYSTORE": "1"},
        )
        self.assertNotEqual(res_fail.returncode, 0, "Expected AGY_REQUIRE_RELEASE_KEYSTORE=1 to reject debug.keystore")
        self.assertIn("forbids signing with debug.keystore", res_fail.stderr)

    def test_05_stage_app_assets(self):
        import importlib.util

        stage_path = os.path.join(BUILDER_DIR, "05_stage_assets.py")
        spec = importlib.util.spec_from_file_location("stage_assets_mod", stage_path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)

        # Missing source directory returns 0 without error
        missing_dst = os.path.join(self.tmp_dir, "missing_dst")
        self.assertEqual(mod.stage_app_assets(missing_dst, os.path.join(self.tmp_dir, "does_not_exist")), 0)

        # Create synthetic app assets tree with nested __pycache__, *.pyc, *.pyo, .DS_Store
        src = os.path.join(self.tmp_dir, "app_assets")
        dst = os.path.join(self.tmp_dir, "staging_assets")
        os.makedirs(os.path.join(src, "remote", "__pycache__"), exist_ok=True)
        os.makedirs(os.path.join(src, "__pycache__"), exist_ok=True)
        with open(os.path.join(src, "remote", "byok-proxy.mjs"), "w", encoding="utf-8") as f:
            f.write("export const ok = true;\n")
        with open(os.path.join(src, "remote", "junk.pyc"), "wb") as f:
            f.write(b"\x00pyc")
        with open(os.path.join(src, "remote", "junk.pyo"), "wb") as f:
            f.write(b"\x00pyo")
        with open(os.path.join(src, "remote", ".DS_Store"), "wb") as f:
            f.write(b"ds")
        with open(os.path.join(src, "remote", "__pycache__", "nested.pyc"), "wb") as f:
            f.write(b"\x00nested")
        with open(os.path.join(src, "__pycache__", "top.pyc"), "wb") as f:
            f.write(b"\x00top")
        with open(os.path.join(src, ".DS_Store"), "wb") as f:
            f.write(b"ds")
        with open(os.path.join(src, "top.txt"), "w", encoding="utf-8") as f:
            f.write("hello\n")

        # Pre-seed an existing stale file in dst/remote to ensure clean replacement
        os.makedirs(os.path.join(dst, "remote"), exist_ok=True)
        with open(os.path.join(dst, "remote", "stale.txt"), "w", encoding="utf-8") as f:
            f.write("stale\n")

        count = mod.stage_app_assets(dst, src)
        self.assertEqual(count, 2)
        self.assertTrue(os.path.isfile(os.path.join(dst, "remote", "byok-proxy.mjs")))
        self.assertTrue(os.path.isfile(os.path.join(dst, "top.txt")))
        self.assertFalse(os.path.exists(os.path.join(dst, "remote", "stale.txt")))
        self.assertFalse(os.path.exists(os.path.join(dst, "remote", "__pycache__")))
        self.assertFalse(os.path.exists(os.path.join(dst, "remote", "junk.pyc")))
        self.assertFalse(os.path.exists(os.path.join(dst, "remote", "junk.pyo")))
        self.assertFalse(os.path.exists(os.path.join(dst, "remote", ".DS_Store")))
        self.assertFalse(os.path.exists(os.path.join(dst, "__pycache__")))
        self.assertFalse(os.path.exists(os.path.join(dst, ".DS_Store")))

        # Reserved top-level names (directory or file) must be rejected without touching existing staged trees
        for reserved in ("runtime", "web", "env"):
            r_src = os.path.join(self.tmp_dir, f"bad_src_{reserved}")
            r_dst = os.path.join(self.tmp_dir, f"bad_dst_{reserved}")
            os.makedirs(os.path.join(r_src, reserved), exist_ok=True)
            os.makedirs(os.path.join(r_dst, reserved), exist_ok=True)
            sentinel = os.path.join(r_dst, reserved, "keep.txt")
            with open(sentinel, "w", encoding="utf-8") as f:
                f.write("precious\n")
            with self.assertRaises(ValueError):
                mod.stage_app_assets(r_dst, r_src)
            self.assertTrue(os.path.isfile(sentinel), f"Reserved dir '{reserved}' was unexpectedly modified")

        # Also verify staging the real repo app/src/main/assets ships remote/byok-proxy.mjs cleanly
        real_dst = os.path.join(self.tmp_dir, "real_app_assets")
        real_count = mod.stage_app_assets(real_dst)
        self.assertGreaterEqual(real_count, 1)
        self.assertTrue(os.path.isfile(os.path.join(real_dst, "remote", "byok-proxy.mjs")))
        for root_dir, dirnames, filenames in os.walk(real_dst):
            self.assertNotIn("__pycache__", dirnames)
            for fname in filenames:
                self.assertFalse(fname.endswith((".pyc", ".pyo")), f"Unexpected bytecode file: {fname}")

    # ------------------------------------------------------------------
    # V22: .so entries must be aligned to 16 KiB (Android 15+ pages), and
    # alignment must be PROVEN on the output or fail closed.
    # ------------------------------------------------------------------
    def test_python_zipalign_so_uses_16k_pages(self):
        self.assertEqual(align.SO_ALIGNMENT, 16384, "Android 15+ requires 16 KiB .so pages")

        raw_zip = os.path.join(self.tmp_dir, "raw16k.apk")
        aligned_zip = os.path.join(self.tmp_dir, "aligned16k.apk")
        with zipfile.ZipFile(raw_zip, "w") as z:
            z.writestr("lib/arm64-v8a/libagy_native.so", b"\x7fELF" + b"A" * 100001, compress_type=zipfile.ZIP_STORED)
            z.writestr("lib/arm64-v8a/libother.so", b"\x7fELF" + b"B" * 3333, compress_type=zipfile.ZIP_STORED)
            z.writestr("assets/plain.txt", b"hello" * 7, compress_type=zipfile.ZIP_STORED)

        self.assertTrue(align.align_with_python(raw_zip, aligned_zip, alignment=4))
        ok, problems = align.verify_alignment(aligned_zip, alignment=4)
        self.assertTrue(ok, problems)

        with zipfile.ZipFile(aligned_zip, "r") as z:
            self.assertIsNone(z.testzip())
            for info in z.infolist():
                if not info.filename.endswith(".so"):
                    continue
                data_offset = info.header_offset + 30 + len(info.filename.encode("utf-8")) + len(info.extra)
                self.assertEqual(
                    data_offset % 16384, 0,
                    f"{info.filename} at offset {data_offset} is not 16 KiB aligned",
                )

    def test_verify_alignment_fails_closed_on_misaligned_apk(self):
        raw_zip = os.path.join(self.tmp_dir, "misaligned.apk")
        with zipfile.ZipFile(raw_zip, "w") as z:
            z.writestr("lib/arm64-v8a/libagy_native.so", b"\x7fELF" + b"A" * 5000, compress_type=zipfile.ZIP_STORED)
        ok, problems = align.verify_alignment(raw_zip, alignment=4)
        self.assertFalse(ok, "unaligned .so must not pass the alignment proof")
        self.assertTrue(any("not aligned to 16384" in p for p in problems), problems)

    def test_verify_alignment_rejects_corrupt_archive(self):
        bogus = os.path.join(self.tmp_dir, "not-a-zip.apk")
        with open(bogus, "wb") as f:
            f.write(b"this is not a zip file")
        ok, problems = align.verify_alignment(bogus, alignment=4)
        self.assertFalse(ok)
        self.assertTrue(problems)

    # ------------------------------------------------------------------
    # V8: staging must be byte-identical to web/generated, or fail closed.
    # ------------------------------------------------------------------
    def _load_stage_module(self):
        import importlib.util
        stage_path = os.path.join(BUILDER_DIR, "05_stage_assets.py")
        spec = importlib.util.spec_from_file_location("stage_assets_v8", stage_path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod

    def test_web_generated_parity_gate(self):
        mod = self._load_stage_module()
        web_src = os.path.join(self.tmp_dir, "web_src")
        web_dst = os.path.join(self.tmp_dir, "web_dst")
        os.makedirs(os.path.join(web_src, "generated", "patches"))
        os.makedirs(os.path.join(web_dst, "generated", "patches"))
        for root, payload in (
            (web_src, b"main bundle v2"),
            (web_dst, b"main bundle v2"),
        ):
            with open(os.path.join(root, "generated", "main.js"), "wb") as f:
                f.write(payload)
            with open(os.path.join(root, "generated", "patches", "catalogue.js"), "wb") as f:
                f.write(b"catalogue v2")

        # Identical trees pass and report the bundle count.
        self.assertEqual(mod.verify_web_generated_parity(web_src, web_dst), 2)

        # A stale bundle (older, shorter payload) must be rejected.
        with open(os.path.join(web_dst, "generated", "patches", "catalogue.js"), "wb") as f:
            f.write(b"catalogue v1")
        with self.assertRaises(RuntimeError) as ctx:
            mod.verify_web_generated_parity(web_src, web_dst)
        self.assertIn("sha256 mismatch", str(ctx.exception))
        self.assertIn("patches/catalogue.js", str(ctx.exception))

        # Restore parity, then check missing / extra files are both caught.
        with open(os.path.join(web_dst, "generated", "patches", "catalogue.js"), "wb") as f:
            f.write(b"catalogue v2")
        self.assertEqual(mod.verify_web_generated_parity(web_src, web_dst), 2)

        os.unlink(os.path.join(web_dst, "generated", "patches", "catalogue.js"))
        with self.assertRaises(RuntimeError) as ctx:
            mod.verify_web_generated_parity(web_src, web_dst)
        self.assertIn("missing from staging", str(ctx.exception))

        with open(os.path.join(web_dst, "generated", "patches", "catalogue.js"), "wb") as f:
            f.write(b"catalogue v2")
        with open(os.path.join(web_dst, "generated", "orphan.js"), "wb") as f:
            f.write(b"no longer built")
        with self.assertRaises(RuntimeError) as ctx:
            mod.verify_web_generated_parity(web_src, web_dst)
        self.assertIn("stale in staging", str(ctx.exception))

    def test_staged_elf_alignment_gate(self):
        mod = self._load_stage_module()
        runtime = os.path.join(self.tmp_dir, "runtime")
        os.makedirs(os.path.join(runtime, "lib"))
        # A non-ELF file must be ignored, not fail.
        with open(os.path.join(runtime, "lib", "notes.txt"), "w", encoding="utf-8") as f:
            f.write("not an elf\n")

        # No ELF at all -> fail closed (an empty/omitted runtime must not pass).
        with self.assertRaises(RuntimeError):
            mod.verify_staged_elf_alignment(runtime)

        # Minimal synthetic ELF64 LE with one PT_LOAD at the requested p_align.
        def write_elf(path, p_align):
            e_ident = bytearray(64)
            e_ident[0:4] = b"\x7fELF"
            e_ident[4] = 2      # ELFCLASS64
            e_ident[5] = 1      # ELFDATA2LSB
            e_ident[6] = 1      # EV_CURRENT
            struct.pack_into("<Q", e_ident, 32, 64)   # e_phoff
            struct.pack_into("<H", e_ident, 54, 56)   # e_phentsize
            struct.pack_into("<H", e_ident, 56, 1)    # e_phnum
            phdr = bytearray(56)
            struct.pack_into("<I", phdr, 0, 1)        # PT_LOAD
            struct.pack_into("<Q", phdr, 48, p_align)  # p_align
            with open(path, "wb") as f:
                f.write(bytes(e_ident) + bytes(phdr))

        elf_path = os.path.join(runtime, "lib", "libc.so.6")
        write_elf(elf_path, 0x10000)
        self.assertEqual(mod.verify_staged_elf_alignment(runtime), 1)

        # 4 KiB alignment (the Android 15+ page-size bug) must be rejected.
        write_elf(elf_path, 0x1000)
        with self.assertRaises(RuntimeError) as ctx:
            mod.verify_staged_elf_alignment(runtime)
        self.assertIn("16 KiB", str(ctx.exception))

        # A truncated ELF must fail closed rather than be skipped.
        with open(elf_path, "wb") as f:
            f.write(b"\x7fELF" + b"\x00" * 8)
        with self.assertRaises(RuntimeError):
            mod.verify_staged_elf_alignment(runtime)

    # ------------------------------------------------------------------
    # V24: the manifest version is always rewritten from config/app.env, and
    # the rewrite fails closed if the template loses either attribute.
    # ------------------------------------------------------------------
    def test_manifest_version_rewritten_from_config(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        build_dir = os.path.join(self.tmp_dir, "build_version")
        res = subprocess.run(
            [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir],
            capture_output=True, text=True, cwd=project_root,
        )
        self.assertEqual(res.returncode, 0, res.stderr)

        env = {}
        with open(os.path.join(project_root, "config", "app.env"), "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line and not line.startswith("#") and "=" in line:
                    k, v = line.split("=", 1)
                    env[k.strip()] = v.strip()
        expected_code = env["APP_VERSION_CODE"]
        expected_name = env["APP_VERSION_NAME"]

        with open(os.path.join(build_dir, "AndroidManifest.xml"), "r", encoding="utf-8") as f:
            manifest = f.read()
        self.assertIn(f'android:versionCode="{expected_code}"', manifest)
        self.assertIn(f'android:versionName="{expected_name}"', manifest)
        # The source template's placeholders must never survive into the build copy.
        self.assertNotIn('android:versionCode="17"', manifest)
        self.assertNotIn('android:versionName="2.4.1"', manifest)

        # Fail closed: a template with the version attributes stripped must abort.
        src_manifest = os.path.join(project_root, "app", "src", "main", "AndroidManifest.xml")
        with open(src_manifest, "r", encoding="utf-8") as f:
            original = f.read()
        stripped = re.sub(r'\s*android:versionCode="[^"]*"', "", original)
        stripped = re.sub(r'\s*android:versionName="[^"]*"', "", stripped)
        try:
            with open(src_manifest, "w", encoding="utf-8") as f:
                f.write(stripped)
            bad = subprocess.run(
                [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"),
                 os.path.join(self.tmp_dir, "build_bad_version")],
                capture_output=True, text=True, cwd=project_root,
            )
            self.assertNotEqual(bad.returncode, 0, "manifest without version attributes must be rejected")
            self.assertIn("expected exactly one android:versionName", bad.stderr)
        finally:
            with open(src_manifest, "w", encoding="utf-8") as f:
                f.write(original)

    def test_manifest_template_documents_the_rewrite(self):
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        with open(os.path.join(project_root, "app", "src", "main", "AndroidManifest.xml"), "r", encoding="utf-8") as f:
            head = f.read(2000)
        self.assertIn("SOURCE TEMPLATE", head)
        self.assertIn("01_gen_config.py", head)
        self.assertIn("config/app.env", head)

    def test_build_apk_rejects_unknown_or_incomplete_flags(self):
        import subprocess
        build_apk = os.path.join(BUILDER_DIR, "build_apk.sh")

        res_help = subprocess.run(["bash", build_apk, "--help"], capture_output=True, text=True)
        self.assertEqual(res_help.returncode, 0, res_help.stderr)
        self.assertIn("Usage:", res_help.stdout)

        for bad_args in (["--bogus-flag"], ["--out"], ["--prefix"]):
            res = subprocess.run(["bash", build_apk] + bad_args, capture_output=True, text=True)
            self.assertNotEqual(res.returncode, 0, f"Expected failure for {bad_args}")
            self.assertIn("[ERROR]", res.stderr)


if __name__ == "__main__":
    unittest.main()
