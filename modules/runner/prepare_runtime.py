#!/usr/bin/env python3
"""
prepare_runtime.py - Assembles a fully patched, verified runtime in destination path.
"""
import sys
import os
import json
import hashlib
import shutil
import tempfile

RUNNER_DIR = os.path.dirname(os.path.abspath(__file__))
MODULES_DIR = os.path.dirname(RUNNER_DIR)
sys.path.insert(0, os.path.join(MODULES_DIR, "core", "unpack"))
sys.path.insert(0, os.path.join(MODULES_DIR, "core", "bundle"))
sys.path.insert(0, os.path.join(MODULES_DIR, "core", "manifest"))
sys.path.insert(0, os.path.join(MODULES_DIR, "patches"))

import extractor
import assemble
import manifest_verifier
import pipeline

TARGET_SHA_FULL = "4551567bae925080c7f452750ff34a2cb92ecdf2a9670fdcc0af486052ad7d61"
TARGET_SHA_NO_BYPASS = "dab03274053868ee7c2fcb4fdd86fdf023fb0e7d649887fa6f550c952043ac14"
DEFAULT_DEST = "/data/user/0/com.agy/files/standalone_runtime"


def sha256_file(path: str) -> str:
    hasher = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(1024 * 1024):
            hasher.update(chunk)
    return hasher.hexdigest().lower()


def verify_pristine_binary(staged_bin: str, checksums_path: str) -> str:
    if not os.path.isfile(checksums_path):
        raise FileNotFoundError(f"Pristine checksum spec not found: {checksums_path}")
    with open(checksums_path, "r", encoding="utf-8") as f:
        spec = json.load(f)
    binary_spec = spec.get("binary") if isinstance(spec, dict) else None
    if not isinstance(binary_spec, dict) or not binary_spec.get("sha256"):
        raise ValueError(f"Invalid checksum spec (missing binary.sha256): {checksums_path}")

    expected_size = binary_spec.get("size")
    actual_size = os.path.getsize(staged_bin)
    if expected_size is not None and actual_size != int(expected_size):
        raise RuntimeError(
            f"Pristine core size mismatch: expected {int(expected_size):,} bytes, got {actual_size:,} bytes"
        )

    expected_sha = str(binary_spec["sha256"]).lower()
    actual_sha = sha256_file(staged_bin)
    if actual_sha != expected_sha:
        raise RuntimeError(
            f"Pristine core SHA-256 mismatch: expected {expected_sha}, got {actual_sha}"
        )
    return actual_sha


def atomic_cache_write(src_path: str, dst_path: str) -> None:
    dst_dir = os.path.dirname(os.path.abspath(dst_path))
    os.makedirs(dst_dir, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=".cache_tmp_", dir=dst_dir)
    try:
        with os.fdopen(fd, "wb") as dst_f, open(src_path, "rb") as src_f:
            shutil.copyfileobj(src_f, dst_f, length=1024 * 1024)
            dst_f.flush()
            os.fsync(dst_f.fileno())
        os.replace(tmp_path, dst_path)
    except Exception:
        try:
            if os.path.exists(tmp_path):
                os.unlink(tmp_path)
        except OSError:
            pass
        raise


def prepare(dest_runtime_dir: str = DEFAULT_DEST, no_bypass: bool = False, core_dir: str = None) -> bool:
    no_bypass = no_bypass or (os.environ.get("NO_BYPASS") == "1") or (os.environ.get("SKIP_GATES") == "1")

    print("=" * 60)
    print(f"  PREPARING NEW MODULAR RUNTIME {'[NO BYPASS]' if no_bypass else '[WITH BYPASS]'}")
    print("=" * 60)

    dest_runtime_dir = os.path.abspath(dest_runtime_dir)
    core_dir = os.path.abspath(core_dir) if core_dir else os.path.join(MODULES_DIR, "core")
    archive_path = os.path.join(core_dir, "pristine", "language_server.tar.gz")
    checksums_path = os.path.join(core_dir, "spec", "checksums.json")

    tmp_dir = tempfile.mkdtemp(prefix="agy_staging_")
    app_base = "/data/user/0/com.agy.dev" if os.path.exists("/data/user/0/com.agy.dev") and os.access("/data/user/0/com.agy.dev", os.W_OK) else "/data/user/0/com.agy"
    cache_dir = os.environ.get("AGY_CACHE_DIR", os.path.join(app_base, "cache") if os.access(app_base, os.W_OK) else os.path.join(tempfile.gettempdir(), "agy_cache"))
    os.makedirs(cache_dir, exist_ok=True)
    target_sha = TARGET_SHA_NO_BYPASS if no_bypass else TARGET_SHA_FULL
    cache_tag = f"language_server_patched_{'nobypass_' if no_bypass else ''}{target_sha[:8]}"
    cached_patched = os.path.join(cache_dir, cache_tag)

    try:
        staged_bin = os.path.join(tmp_dir, "language_server")
        cache_valid = False
        if os.path.isfile(cached_patched):
            cached_sha = sha256_file(cached_patched)
            if target_sha and cached_sha == target_sha.lower():
                cache_valid = True
                print(f"\n[1-2/4] Reusing cached patched core (SHA-256 verified: {target_sha[:8]}...)...")
                shutil.copyfile(cached_patched, staged_bin)
            else:
                print(f"\n[!] Cached core SHA mismatch ({cached_sha[:8]} != {target_sha[:8]}); re-patching...")

        if not cache_valid:
            # 1. Extract and verify pristine core against checksums.json
            print("\n[1/4] Extracting and verifying pristine core archive...")
            extractor.extract_core(archive_path, staged_bin)
            pristine_sha = verify_pristine_binary(staged_bin, checksums_path)
            print(f"  [OK] Extracted & verified pristine SHA-256: {pristine_sha[:12]}... ({os.path.getsize(staged_bin):,} bytes)")

            # 2. Apply patch modules (fail-closed: allow_missing=False)
            print(f"\n[2/4] Applying modules/patches pipeline (skip_gates={no_bypass})...")
            ok_patch = pipeline.run_pipeline(staged_bin, dry_run=False, verify=False, allow_missing=False, skip_gates=no_bypass)
            if not ok_patch:
                raise RuntimeError("Patch pipeline failed!")

            patched_sha = sha256_file(staged_bin)
            if target_sha and patched_sha != target_sha.lower():
                raise RuntimeError(
                    f"Patched core SHA-256 mismatch: expected {target_sha}, got {patched_sha}"
                )
            print(f"  [OK] Patches applied and target SHA-256 verified ({patched_sha[:12]}...).")
            try:
                atomic_cache_write(staged_bin, cached_patched)
            except Exception as e:
                print(f"  [WARN] Could not populate patched core cache ({cached_patched}): {e}", file=sys.stderr)

        # 3. Assemble full runtime assets into destination
        print(f"\n[3/4] Assembling runtime assets -> {dest_runtime_dir}...")
        if os.path.exists(dest_runtime_dir):
            shutil.rmtree(dest_runtime_dir)
        
        manifest = assemble.assemble_runtime(staged_bin, core_dir, dest_runtime_dir)
        print(f"  [OK] Runtime assembled with {len(manifest['files'])} files.")

        # 4. Verify cryptographic manifest
        print("\n[4/4] Verifying destination integrity...")
        manifest_path = os.path.join(dest_runtime_dir, "manifest.json")
        ok_verify = manifest_verifier.verify_manifest(manifest_path, dest_runtime_dir)
        if not ok_verify:
            raise RuntimeError("Manifest verification failed on assembled runtime!")
        print("  [OK] Cryptographic manifest verified 100% byte-for-byte.")

        print("\n" + "=" * 60)
        print(f"  RUNTIME PREPARED AND READY FOR EXECUTION! {'[NO BYPASS]' if no_bypass else ''}")
        print("=" * 60 + "\n")
        return True

    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)

def main():
    dest = DEFAULT_DEST
    no_bypass = (os.environ.get("NO_BYPASS") == "1") or (os.environ.get("SKIP_GATES") == "1")
    for arg in sys.argv[1:]:
        if arg in ("--no-bypass", "--nobypass", "--skip-gates", "--no-gates"):
            no_bypass = True
        elif not arg.startswith("-"):
            dest = arg
    ok = prepare(dest, no_bypass=no_bypass)
    sys.exit(0 if ok else 1)

if __name__ == "__main__":
    main()
