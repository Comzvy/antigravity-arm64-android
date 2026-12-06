#!/usr/bin/env python3
"""
test_prepare_runtime.py - Unit tests for fail-closed pristine verification,
allow_missing=False, target SHA verification, and atomic cache writes in prepare_runtime.
"""
import hashlib
import json
import os
import shutil
import sys
import tempfile
import unittest
from unittest import mock

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
MODULES_ROOT = os.path.dirname(PATCHES_ROOT)
sys.path.insert(0, os.path.join(MODULES_ROOT, "runner"))

import prepare_runtime


class TestPrepareRuntime(unittest.TestCase):
    def setUp(self):
        self.tmp_dir = tempfile.mkdtemp(prefix="test_prepare_rt_")
        self.core_dir = os.path.join(self.tmp_dir, "core")
        os.makedirs(os.path.join(self.core_dir, "spec"), exist_ok=True)
        os.makedirs(os.path.join(self.core_dir, "pristine"), exist_ok=True)
        self.cache_dir = os.path.join(self.tmp_dir, "cache")
        self.dest_dir = os.path.join(self.tmp_dir, "dest")
        self.pristine_bytes = b"\x7fELFpristine-language-server-payload"
        self.patched_bytes = b"\x7fELFpatched-language-server-payload!"
        self.pristine_sha = hashlib.sha256(self.pristine_bytes).hexdigest()
        self.patched_sha = hashlib.sha256(self.patched_bytes).hexdigest()

        self.checksums_path = os.path.join(self.core_dir, "spec", "checksums.json")
        with open(self.checksums_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "archive": {"filename": "language_server.tar.gz", "sha256": "0" * 64},
                    "binary": {
                        "filename": "language_server",
                        "sha256": self.pristine_sha,
                        "size": len(self.pristine_bytes),
                    },
                },
                f,
            )

    def tearDown(self):
        shutil.rmtree(self.tmp_dir, ignore_errors=True)

    def test_01_verify_pristine_binary_valid_and_invalid(self):
        bin_path = os.path.join(self.tmp_dir, "language_server")
        with open(bin_path, "wb") as f:
            f.write(self.pristine_bytes)

        self.assertEqual(
            prepare_runtime.verify_pristine_binary(bin_path, self.checksums_path),
            self.pristine_sha,
        )

        # Same length, 1 byte corrupted -> SHA mismatch
        bad_sha_path = os.path.join(self.tmp_dir, "bad_sha")
        with open(bad_sha_path, "wb") as f:
            f.write(b"X" + self.pristine_bytes[1:])
        with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
            prepare_runtime.verify_pristine_binary(bad_sha_path, self.checksums_path)

        # Wrong length -> size mismatch
        bad_size_path = os.path.join(self.tmp_dir, "bad_size")
        with open(bad_size_path, "wb") as f:
            f.write(self.pristine_bytes + b"extra")
        with self.assertRaisesRegex(RuntimeError, "size mismatch"):
            prepare_runtime.verify_pristine_binary(bad_size_path, self.checksums_path)

        # Missing checksums.json -> FileNotFoundError
        with self.assertRaises(FileNotFoundError):
            prepare_runtime.verify_pristine_binary(bin_path, os.path.join(self.tmp_dir, "missing.json"))

    def test_02_atomic_cache_write_and_cleanup_on_failure(self):
        src = os.path.join(self.tmp_dir, "src.bin")
        dst = os.path.join(self.cache_dir, "cached.bin")
        with open(src, "wb") as f:
            f.write(b"v1-data")

        prepare_runtime.atomic_cache_write(src, dst)
        with open(dst, "rb") as f:
            self.assertEqual(f.read(), b"v1-data")
        # No leftover temporary files
        self.assertEqual(os.listdir(self.cache_dir), ["cached.bin"])

        # Overwrite failure leaves existing destination intact and cleans temp file
        src2 = os.path.join(self.tmp_dir, "src2.bin")
        with open(src2, "wb") as f:
            f.write(b"v2-new-data")
        with mock.patch("os.replace", side_effect=OSError("simulated crash")):
            with self.assertRaises(OSError):
                prepare_runtime.atomic_cache_write(src2, dst)

        with open(dst, "rb") as f:
            self.assertEqual(f.read(), b"v1-data")
        self.assertEqual(os.listdir(self.cache_dir), ["cached.bin"])

    def test_03_prepare_uses_allow_missing_false_verifies_shas_and_caches_atomically(self):
        seen_allow_missing = []

        def fake_extract(_archive, dest):
            with open(dest, "wb") as f:
                f.write(self.pristine_bytes)
            return True

        def fake_run_pipeline(staged, dry_run=False, verify=False, allow_missing=True, skip_gates=False):
            seen_allow_missing.append(allow_missing)
            with open(staged, "wb") as f:
                f.write(self.patched_bytes)
            return True

        def fake_assemble(_staged, _core, dest):
            os.makedirs(dest, exist_ok=True)
            with open(os.path.join(dest, "manifest.json"), "w", encoding="utf-8") as f:
                json.dump({"files": {}}, f)
            return {"files": {"bin/liblanguage_server.so": self.patched_sha}}

        with mock.patch.dict(os.environ, {"AGY_CACHE_DIR": self.cache_dir}), \
             mock.patch.object(prepare_runtime, "TARGET_SHA_FULL", self.patched_sha), \
             mock.patch.object(prepare_runtime.extractor, "extract_core", side_effect=fake_extract) as m_ext, \
             mock.patch.object(prepare_runtime.pipeline, "run_pipeline", side_effect=fake_run_pipeline) as m_pipe, \
             mock.patch.object(prepare_runtime.assemble, "assemble_runtime", side_effect=fake_assemble), \
             mock.patch.object(prepare_runtime.manifest_verifier, "verify_manifest", return_value=True), \
             mock.patch.object(prepare_runtime, "atomic_cache_write", wraps=prepare_runtime.atomic_cache_write) as m_cache:
            ok = prepare_runtime.prepare(dest_runtime_dir=self.dest_dir, no_bypass=False, core_dir=self.core_dir)
            self.assertTrue(ok)
            self.assertEqual(seen_allow_missing, [False])
            self.assertEqual(m_ext.call_count, 1)
            self.assertEqual(m_pipe.call_count, 1)
            self.assertEqual(m_cache.call_count, 1)

            # Second run should reuse verified cache without re-extracting or re-patching
            ok2 = prepare_runtime.prepare(dest_runtime_dir=self.dest_dir, no_bypass=False, core_dir=self.core_dir)
            self.assertTrue(ok2)
            self.assertEqual(m_ext.call_count, 1)
            self.assertEqual(m_pipe.call_count, 1)

    def test_04_prepare_fails_closed_on_pristine_or_target_sha_mismatch(self):
        # 1) Pristine SHA mismatch aborts before pipeline.run_pipeline
        def bad_extract(_archive, dest):
            with open(dest, "wb") as f:
                f.write(b"corrupted" + self.pristine_bytes[9:])
            return True

        with mock.patch.dict(os.environ, {"AGY_CACHE_DIR": self.cache_dir}), \
             mock.patch.object(prepare_runtime, "TARGET_SHA_FULL", self.patched_sha), \
             mock.patch.object(prepare_runtime.extractor, "extract_core", side_effect=bad_extract), \
             mock.patch.object(prepare_runtime.pipeline, "run_pipeline") as m_pipe:
            with self.assertRaisesRegex(RuntimeError, "Pristine core SHA-256 mismatch"):
                prepare_runtime.prepare(dest_runtime_dir=self.dest_dir, no_bypass=False, core_dir=self.core_dir)
            m_pipe.assert_not_called()

        # 2) Patched output SHA mismatch aborts before caching or assembling
        def good_extract(_archive, dest):
            with open(dest, "wb") as f:
                f.write(self.pristine_bytes)
            return True

        def wrong_patch(staged, **_kwargs):
            with open(staged, "wb") as f:
                f.write(b"unexpected-patched-output")
            return True

        with mock.patch.dict(os.environ, {"AGY_CACHE_DIR": self.cache_dir}), \
             mock.patch.object(prepare_runtime, "TARGET_SHA_FULL", self.patched_sha), \
             mock.patch.object(prepare_runtime.extractor, "extract_core", side_effect=good_extract), \
             mock.patch.object(prepare_runtime.pipeline, "run_pipeline", side_effect=wrong_patch), \
             mock.patch.object(prepare_runtime.assemble, "assemble_runtime") as m_asm:
            with self.assertRaisesRegex(RuntimeError, "Patched core SHA-256 mismatch"):
                prepare_runtime.prepare(dest_runtime_dir=self.dest_dir, no_bypass=False, core_dir=self.core_dir)
            m_asm.assert_not_called()
            self.assertEqual(os.listdir(self.cache_dir), [])


if __name__ == "__main__":
    unittest.main()
