#!/usr/bin/env python3
"""
05_stage_assets.py - Stages runtime, web assets, and manifests into build/staging/assets.
"""
import sys
import os
import shutil
import subprocess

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
        print(f"[OK] Staged web assets.")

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
