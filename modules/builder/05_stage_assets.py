#!/usr/bin/env python3
"""
05_stage_assets.py - Stages runtime, web assets, and manifests into build/staging/assets.
"""
import sys
import os
import shutil
import struct
import subprocess
import hashlib

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
MODULES_DIR = os.path.join(PROJECT_ROOT, "modules")
if MODULES_DIR not in sys.path:
    sys.path.insert(0, MODULES_DIR)

from runner import prepare_runtime

# Never copy build/VCS noise into the APK's assets tree. Applied recursively by
# shutil.copytree (so nested __pycache__ directories are filtered too, not just
# the top level).
ASSET_IGNORE_PATTERNS = ("__pycache__", "*.pyc", "*.pyo", ".DS_Store")
# Top-level asset directory names owned by stage_assets() (runtime/, web/, env/).
# An app/src/main/assets directory with one of these names would silently
# replace the staged runtime/web/env trees via shutil.rmtree(dst_item).
RESERVED_ASSET_DIRS = frozenset({"runtime", "web", "env"})

# 16 KiB page size required for every shipped glibc ELF (Android 15+ pages).
GLIBC_ELF_ALIGNMENT = 0x10000


def sha256_file(path):
    hasher = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(1024 * 1024):
            hasher.update(chunk)
    return hasher.hexdigest()


def _rel_files(root):
    """Map relative posix path -> absolute path for every file under root."""
    found = {}
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            absolute = os.path.join(dirpath, name)
            rel = os.path.relpath(absolute, root).replace(os.sep, "/")
            found[rel] = absolute
    return found


def verify_web_generated_parity(web_src, web_dst):
    """Fail closed unless staging's web/generated is byte-identical to the source.

    V8: a stale build/staging/assets/web/generated silently ships an old bundle set
    (the released APK regressed ~12 h of web work because 7 of 18 bundles were
    older than web/generated). Comparing sha256 per file turns that into a build
    error instead of a silent copy of whatever happened to be staged.
    """
    src_gen = os.path.join(web_src, "generated")
    dst_gen = os.path.join(web_dst, "generated")
    if not os.path.isdir(src_gen):
        raise RuntimeError(f"Missing web bundle source directory: {src_gen}")
    if not os.path.isdir(dst_gen):
        raise RuntimeError(f"Missing staged web bundle directory: {dst_gen}")

    src_files = _rel_files(src_gen)
    dst_files = _rel_files(dst_gen)
    if not src_files:
        raise RuntimeError(f"No web bundles found in {src_gen}; refusing to stage an empty bundle set")

    problems = []
    for rel in sorted(set(src_files) - set(dst_files)):
        problems.append(f"missing from staging: generated/{rel}")
    for rel in sorted(set(dst_files) - set(src_files)):
        problems.append(f"stale in staging (absent from source): generated/{rel}")
    for rel in sorted(set(src_files) & set(dst_files)):
        src_sha = sha256_file(src_files[rel])
        dst_sha = sha256_file(dst_files[rel])
        if src_sha != dst_sha:
            problems.append(
                f"sha256 mismatch: generated/{rel} "
                f"(source {src_sha[:12]}/{os.path.getsize(src_files[rel])} B, "
                f"staged {dst_sha[:12]}/{os.path.getsize(dst_files[rel])} B)"
            )
    if problems:
        detail = "\n  ".join(problems)
        raise RuntimeError(
            "Staged web bundles differ from web/generated (a stale staging tree would "
            f"regress the shipped APK):\n  {detail}"
        )
    return len(src_files)


def _elf_pt_load_alignments(path):
    """Return the p_align of every PT_LOAD in an ELF64 little-endian file."""
    with open(path, "rb") as f:
        ident = f.read(64)
        if len(ident) < 64 or ident[:4] != b"\x7fELF":
            raise ValueError(f"not an ELF file: {path}")
        if ident[4] != 2 or ident[5] != 1:
            raise ValueError(f"unsupported ELF class/endianness (need ELF64 LE): {path}")
        phoff = struct.unpack_from("<Q", ident, 32)[0]
        phentsize = struct.unpack_from("<H", ident, 54)[0]
        phnum = struct.unpack_from("<H", ident, 56)[0]
        if phoff == 0 or phnum == 0 or phentsize < 56:
            raise ValueError(f"no usable program header table: {path}")
        f.seek(phoff)
        table = f.read(phentsize * phnum)
    if len(table) < phentsize * phnum:
        raise ValueError(f"truncated program header table: {path}")
    aligns = []
    for index in range(phnum):
        offset = index * phentsize
        p_type = struct.unpack_from("<I", table, offset)[0]
        if p_type == 1:  # PT_LOAD
            aligns.append(struct.unpack_from("<Q", table, offset + 48)[0])
    return aligns


def verify_staged_elf_alignment(runtime_dir, required_alignment=GLIBC_ELF_ALIGNMENT):
    """Fail closed unless every staged ELF has 16 KiB-aligned PT_LOAD segments.

    Covers every ELF actually shipped from runtime/ (the glibc loader and libs,
    libloader.so and the patched language_server core), not just the Rust binaries
    checked by 00_build_rust.sh.
    """
    if not os.path.isdir(runtime_dir):
        raise RuntimeError(f"Missing staged runtime directory: {runtime_dir}")
    checked = 0
    problems = []
    for rel, absolute in sorted(_rel_files(runtime_dir).items()):
        try:
            with open(absolute, "rb") as f:
                if f.read(4) != b"\x7fELF":
                    continue
        except OSError as exc:
            problems.append(f"{rel}: unreadable ({exc})")
            continue
        try:
            aligns = _elf_pt_load_alignments(absolute)
        except ValueError as exc:
            problems.append(f"{rel}: {exc}")
            continue
        if not aligns:
            problems.append(f"{rel}: no PT_LOAD segment")
            continue
        bad = [a for a in aligns if a == 0 or a % required_alignment != 0]
        if bad:
            problems.append(
                f"{rel}: PT_LOAD alignment {', '.join(hex(a) for a in bad)} is not a "
                f"multiple of {hex(required_alignment)} (16 KiB pages)"
            )
        checked += 1
    if problems:
        detail = "\n  ".join(problems)
        raise RuntimeError(f"Staged runtime ELF alignment check failed:\n  {detail}")
    if checked == 0:
        raise RuntimeError(f"No ELF files found under {runtime_dir}; refusing to stage an empty runtime")
    print(f"[OK] Verified 16 KiB PT_LOAD alignment on {checked} staged runtime ELF(s).")
    return checked



def stage_assets(staging_dir, no_bypass=False):
    no_bypass = no_bypass or (os.environ.get("NO_BYPASS") == "1") or (os.environ.get("SKIP_GATES") == "1")
    assets_dir = os.path.join(staging_dir, "assets")
    runtime_dst = os.path.join(assets_dir, "runtime")
    web_dst = os.path.join(assets_dir, "web")
    os.makedirs(assets_dir, exist_ok=True)

    print(f"[*] Staging fully patched runtime assets (no_bypass={no_bypass}) -> {runtime_dst}...")
    ok = prepare_runtime.prepare(dest_runtime_dir=runtime_dst, no_bypass=no_bypass)
    if not ok:
        raise RuntimeError("Failed to prepare and stage runtime assets!")

    web_src = os.path.join(PROJECT_ROOT, "web")
    if os.path.isdir(web_src):
        web_build_script = os.path.join(web_src, "build.sh")
        if os.path.isfile(web_build_script):
            print(f"[*] Building web bundles via {web_build_script}...")
            subprocess.check_call(["bash", web_build_script], cwd=PROJECT_ROOT)

        print(f"[*] Staging web assets from {web_src} -> {web_dst}...")
        if os.path.exists(web_dst):
            shutil.rmtree(web_dst)
        def web_ignore(directory, files):
            ignored = set()
            if "__pycache__" in files:
                ignored.add("__pycache__")
            for name in files:
                if name.endswith((".pyc", ".pyo")):
                    ignored.add(name)
            rel_dir = os.path.relpath(directory, web_src)
            if rel_dir == ".":
                for name in ("main.js", "src", "tests", "build.sh", "patch_main.py", "src.manifest", "__pycache__", "README.md"):
                    if name in files:
                        ignored.add(name)
            return ignored

        shutil.copytree(web_src, web_dst, ignore=web_ignore)
        staged_bundles = verify_web_generated_parity(web_src, web_dst)
        print(f"[OK] Staged web assets ({staged_bundles} generated bundle(s), sha256-verified against web/generated).")

    env_src = os.path.join(PROJECT_ROOT, "env", "dist", "env")
    env_dst = os.path.join(assets_dir, "env")
    print(f"[*] Staging env assets from {env_src} -> {env_dst}...")
    manifest_file = os.path.join(env_src, "manifest.json")
    if not os.path.isfile(manifest_file):
        print(f"[*] env manifest missing, building env assets...")
        subprocess.check_call(["bash", os.path.join(PROJECT_ROOT, "env", "build.sh"), "assets"])
    if os.path.exists(env_dst):
        shutil.rmtree(env_dst)
    shutil.copytree(env_src, env_dst)
    print(f"[OK] Staged env assets.")

    stage_app_assets(assets_dir)

    verify_staged_elf_alignment(runtime_dst)

    print(f"[OK] Staged all assets into {assets_dir}")
    return assets_dir


def stage_app_assets(assets_dir, app_assets_src=None):
    """Copy app/src/main/assets/* into the staging assets dir.

    Reserved top-level names (runtime/, web/, env/) are rejected instead of
    being rmtree'd over the trees staged by stage_assets(): a stray directory
    of that name in app assets would otherwise silently delete the patched
    runtime or the web bundle from the APK.
    """
    src = app_assets_src or os.path.join(PROJECT_ROOT, "app", "src", "main", "assets")
    if not os.path.isdir(src):
        return 0
    print(f"[*] Staging app assets from {src} -> {assets_dir}...")

    ignored = shutil.ignore_patterns(*ASSET_IGNORE_PATTERNS)
    entries = sorted(os.listdir(src))
    ignored_top = set(ignored(src, entries))
    for entry in entries:
        if entry in RESERVED_ASSET_DIRS:
            raise ValueError(
                f"Reserved asset name '{entry}' found in {src}: it would collide with "
                f"the '{entry}' tree staged by stage_assets(). Rename it (e.g. '{entry}-extra')."
            )

    os.makedirs(assets_dir, exist_ok=True)
    staged_count = 0
    for entry in entries:
        if entry in ignored_top:
            continue
        src_item = os.path.join(src, entry)
        dst_item = os.path.join(assets_dir, entry)
        if os.path.isdir(src_item):
            if os.path.exists(dst_item):
                shutil.rmtree(dst_item)
            shutil.copytree(src_item, dst_item, ignore=ignored)
            for _r, _d, files in os.walk(dst_item):
                staged_count += len(files)
        elif os.path.isfile(src_item):
            shutil.copy2(src_item, dst_item)
            staged_count += 1
    print(f"[OK] Staged {staged_count} app asset file(s).")
    return staged_count


def main():
    staging_dir = os.path.join(PROJECT_ROOT, "build", "staging")
    no_bypass = (os.environ.get("NO_BYPASS") == "1") or (os.environ.get("SKIP_GATES") == "1")
    for arg in sys.argv[1:]:
        if arg in ("--no-bypass", "--nobypass", "--skip-gates", "--no-gates", "--standard"):
            no_bypass = True
        elif arg in ("--bypass", "--region-bypass", "--with-bypass"):
            no_bypass = False
        elif not arg.startswith("-"):
            staging_dir = arg
    stage_assets(staging_dir, no_bypass=no_bypass)


if __name__ == "__main__":
    main()
