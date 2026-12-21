#!/usr/bin/env python3
"""
upstream_watch.py - Zero-dependency official Google Antigravity feed watcher,
embedded Web UI extractor, patched-core digest updater, and RELEASE_NOTES.md
changelog generator for antigravity-arm64-android.

Modes:
  watch                 : Polls official Google Antigravity Hub auto-updater
                          manifests (with fallback to antigravity.google/download)
                          and compares the latest build_id/version against the
                          currently pinned config.
  extract-web           : Locates and safely extracts the embedded Web UI ZIP
                          (containing main.js + compiled_tailwind.css) from an
                          upstream language_server binary into web/ without
                          overwriting repo-owned files.
  apply                 : Updates modules/core/spec/version.env,
                          modules/core/spec/checksums.json, and config/app.env.
  update-patched-sha    : Updates TARGET_SHA_FULL / TARGET_SHA_NO_BYPASS in
                          modules/runner/prepare_runtime.py and corresponding
                          constants in modules/patches/tests/test_full_pipeline.py.
  prepend-release-notes : Prepends a structured changelog section for the new
                          release version to RELEASE_NOTES.md (consumed by
                          .github/scripts/release_notes.sh for GitHub Releases).
"""

import argparse
import io
import json
import os
import posixpath
import re
import shutil
import struct
import subprocess
import sys
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

DEFAULT_UPDATER_BASE = "https://antigravity-hub-auto-updater-974169037036.us-central1.run.app/manifest"
DEFAULT_DOWNLOAD_PAGE = "https://antigravity.google/download"
DEFAULT_CHANGELOG_URL = "https://antigravity.google/docs/changelog/?tab=hub"
DEFAULT_BUCKET_BASE = "https://storage.googleapis.com/antigravity-public/antigravity-hub"

ALLOWED_HOSTS = {
    "antigravity-hub-auto-updater-974169037036.us-central1.run.app",
    "antigravity.google",
    "storage.googleapis.com",
}

# Repo-owned top-level paths inside web/ that upstream sync MUST NEVER overwrite or delete.
OWNED_WEB_TOP_LEVEL = {
    "index.html",
    "jetbox.css",
    "dark.png",
    "light.png",
    "src",
    "src.manifest",
    "generated",
    "README.md",
    "tests",
    "build.sh",
    "patch_main.py",
}

# Upstream-managed subdirectories under web/ whose stale files should be pruned on upgrade.
UPSTREAM_MANAGED_WEB_DIRS = {
    "i18n",
    "prism",
    "symbols-icons",
    "voices",
    "workers",
}

EOCD_SIG = b"PK\x05\x06"
LOCAL_SIG = b"PK\x03\x04"
EOCD_MIN_LEN = 22
MAX_EMBEDDED_ZIP_ENTRIES = 4096
MAX_EMBEDDED_ZIP_BYTES = 256 * 1024 * 1024  # 256 MiB

RE_HUB_BUILD_ID = re.compile(
    r"/antigravity-hub/([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?-[0-9]+)/"
)
RE_YAML_URL = re.compile(r"^\s*(?:-\s*)?url:\s*['\"]?(https?://[^\s'\"#]+)['\"]?\s*$", re.MULTILINE)
RE_SEMVER_CORE = re.compile(r"^([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?)-([0-9]+)$")
RE_SHA256 = re.compile(r"^[0-9a-f]{64}$")


def is_allowed_url(raw_url: str) -> bool:
    raw_url = (raw_url or "").strip()
    if not raw_url or any(c in raw_url for c in "\r\n\x00"):
        return False
    parsed = urllib.parse.urlparse(raw_url)
    if parsed.scheme.lower() != "https" or parsed.username or parsed.password:
        return False
    host = (parsed.hostname or "").lower()
    if host not in ALLOWED_HOSTS:
        return False
    if host == "storage.googleapis.com":
        if not parsed.path.startswith("/antigravity-public/antigravity-hub/"):
            return False
    return True


def fetch_text(url: str, max_bytes: int = 4 * 1024 * 1024) -> str:
    if not is_allowed_url(url):
        raise ValueError(f"Disallowed upstream URL: {url}")
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "antigravity-arm64-android-upstream-watch/1.0"},
        method="GET",
    )
    with urllib.request.urlopen(req, timeout=25) as resp:
        data = resp.read(max_bytes + 1)
        if len(data) > max_bytes:
            raise ValueError(f"Upstream response exceeded {max_bytes} bytes")
        return data.decode("utf-8", errors="replace")


def head_content_length(url: str) -> int:
    if not is_allowed_url(url):
        raise ValueError(f"Disallowed upstream URL: {url}")
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "antigravity-arm64-android-upstream-watch/1.0"},
        method="HEAD",
    )
    with urllib.request.urlopen(req, timeout=25) as resp:
        cl = resp.headers.get("Content-Length", "0")
        try:
            return int(cl)
        except ValueError:
            return 0


def parse_build_id(build_id: str):
    m = RE_SEMVER_CORE.match((build_id or "").strip())
    if not m:
        return None, None
    return m.group(1), int(m.group(2))


def parse_version_tuple(ver: str):
    clean = (ver or "").strip().lstrip("vV").split("+", 1)[0]
    core_part = clean.split("-", 1)[0]
    parts = core_part.split(".")
    nums = []
    for p in parts:
        digits = "".join(ch for ch in p if ch.isdigit())
        nums.append(int(digits) if digits else 0)
    while len(nums) < 3:
        nums.append(0)
    is_stable = "-" not in clean
    return tuple(nums[:3]), is_stable


def is_newer_build(cand_ver: str, cand_num: int, cur_ver: str, cur_num: int) -> bool:
    c_core, c_stable = parse_version_tuple(cand_ver)
    k_core, k_stable = parse_version_tuple(cur_ver)
    if c_core != k_core:
        return c_core > k_core
    if c_stable != k_stable:
        return c_stable
    return cand_num > cur_num


def read_current_pinned(root: Path):
    ver_env = root / "modules" / "core" / "spec" / "version.env"
    cur_ver = ""
    cur_build_id = ""
    cur_url = ""
    if ver_env.is_file():
        for line in ver_env.read_text(encoding="utf-8").splitlines():
            if line.startswith("CORE_VERSION="):
                cur_ver = line.split("=", 1)[1].strip()
            elif line.startswith("CORE_BUILD_ID="):
                cur_build_id = line.split("=", 1)[1].strip()
            elif line.startswith("LANGUAGE_SERVER_URL="):
                cur_url = line.split("=", 1)[1].strip()

    if not cur_build_id and cur_url:
        m_bid = RE_HUB_BUILD_ID.search(cur_url)
        if m_bid:
            cur_build_id = m_bid.group(1)

    if not cur_build_id:
        workflow = root / ".github" / "workflows" / "build-and-release.yml"
        if workflow.is_file():
            text = workflow.read_text(encoding="utf-8")
            m_url = re.search(
                r"LANGUAGE_SERVER_URL:\s*['\"]?(https://storage\.googleapis\.com/antigravity-public/antigravity-hub/[^'\"\s]+)['\"]?",
                text,
            )
            if m_url:
                cur_url = m_url.group(1)
                m_bid = RE_HUB_BUILD_ID.search(cur_url)
                if m_bid:
                    cur_build_id = m_bid.group(1)

    if not cur_ver and cur_build_id:
        parsed_ver, _ = parse_build_id(cur_build_id)
        if parsed_ver:
            cur_ver = parsed_ver
    return cur_ver, cur_build_id, cur_url


def discover_latest():
    errors = []
    candidates = [
        ("auto-updater:latest-x64-win.yml", f"{DEFAULT_UPDATER_BASE}/latest-x64-win.yml"),
        ("auto-updater:latest-x64-linux.yml", f"{DEFAULT_UPDATER_BASE}/latest-x64-linux.yml"),
    ]
    for source_name, url in candidates:
        try:
            body = fetch_text(url, max_bytes=2 * 1024 * 1024)
            for match_url in RE_YAML_URL.findall(body):
                m_bid = RE_HUB_BUILD_ID.search(match_url)
                if m_bid:
                    bid = m_bid.group(1)
                    ver, num = parse_build_id(bid)
                    if ver:
                        return {
                            "source": source_name,
                            "build_id": bid,
                            "core_version": ver,
                            "build_num": num,
                            "linux_arm64_url": f"{DEFAULT_BUCKET_BASE}/{bid}/unsigned/language_server-linux-arm64",
                        }
            errors.append(f"{source_name}: no build_id found in manifest")
        except Exception as exc:
            errors.append(f"{source_name}: {exc}")

    try:
        html = fetch_text(DEFAULT_DOWNLOAD_PAGE, max_bytes=4 * 1024 * 1024)
        matches = RE_HUB_BUILD_ID.findall(html)
        best = None
        for bid in sorted(set(matches)):
            ver, num = parse_build_id(bid)
            if not ver:
                continue
            if best is None or is_newer_build(ver, num, best["core_version"], best["build_num"]):
                best = {
                    "source": "download-page",
                    "build_id": bid,
                    "core_version": ver,
                    "build_num": num,
                    "linux_arm64_url": f"{DEFAULT_BUCKET_BASE}/{bid}/unsigned/language_server-linux-arm64",
                }
        if best:
            return best
        errors.append("download-page: no build_id found")
    except Exception as exc:
        errors.append(f"download-page: {exc}")

    raise RuntimeError("Failed to discover latest Google Antigravity release: " + "; ".join(errors))


def _locate_embedded_web_zip(fp, file_size: int):
    chunk_size = 4 * 1024 * 1024
    offset = 0
    while offset < file_size:
        fp.seek(offset)
        buf = fp.read(chunk_size)
        if not buf:
            break
        search_from = 0
        while True:
            idx = buf.find(EOCD_SIG, search_from)
            if idx == -1:
                break
            abs_eocd = offset + idx
            search_from = idx + 4
            if abs_eocd + EOCD_MIN_LEN > file_size:
                continue
            fp.seek(abs_eocd)
            eocd = fp.read(EOCD_MIN_LEN)
            if len(eocd) != EOCD_MIN_LEN:
                continue
            cd_size = struct.unpack_from("<I", eocd, 12)[0]
            cd_off = struct.unpack_from("<I", eocd, 16)[0]
            comment_len = struct.unpack_from("<H", eocd, 20)[0]
            cand_start = abs_eocd - cd_size - cd_off
            cand_size = cd_size + cd_off + EOCD_MIN_LEN + comment_len
            if cand_start < 0 or cand_size <= EOCD_MIN_LEN or cand_start + cand_size > file_size:
                continue
            fp.seek(cand_start)
            if fp.read(4) != LOCAL_SIG:
                continue
            if cand_size > MAX_EMBEDDED_ZIP_BYTES:
                continue
            try:
                fp.seek(cand_start)
                raw_zip = fp.read(cand_size)
                with zipfile.ZipFile(io.BytesIO(raw_zip), "r") as zf:
                    names = {
                        posixpath.normpath("/" + n.replace("\\", "/")).lstrip("/")
                        for n in zf.namelist()
                    }
                    if "main.js" in names and "compiled_tailwind.css" in names:
                        return cand_start, cand_size
            except zipfile.BadZipFile:
                continue
        if offset + len(buf) >= file_size:
            break
        offset += len(buf) - EOCD_MIN_LEN
    raise RuntimeError("No embedded Antigravity web ZIP (main.js + compiled_tailwind.css) found in binary")


def cmd_extract_web(args) -> int:
    bin_path = Path(args.binary).resolve()
    dest_dir = Path(args.dest).resolve()
    if not bin_path.is_file():
        print(f"ERROR: binary not found: {bin_path}", file=sys.stderr)
        return 1

    file_size = bin_path.stat().st_size
    with bin_path.open("rb") as fp:
        zip_start, zip_size = _locate_embedded_web_zip(fp, file_size)
        fp.seek(zip_start)
        raw_zip = fp.read(zip_size)

    extracted_files = 0
    total_bytes = 0
    top_levels_seen = set()
    written_rel_paths = set()

    with zipfile.ZipFile(io.BytesIO(raw_zip), "r") as zf:
        infos = zf.infolist()
        if len(infos) > MAX_EMBEDDED_ZIP_ENTRIES:
            raise RuntimeError(f"Embedded web ZIP has too many entries ({len(infos)})")

        for info in infos:
            if info.is_dir():
                continue
            raw_name = info.filename.replace("\\", "/")
            clean_rel = posixpath.normpath("/" + raw_name).lstrip("/")
            if not clean_rel or clean_rel.startswith("..") or "/../" in f"/{clean_rel}/":
                continue
            top = clean_rel.split("/", 1)[0]
            if top in OWNED_WEB_TOP_LEVEL:
                continue

            out_path = (dest_dir / clean_rel).resolve()
            if dest_dir not in out_path.parents and out_path != dest_dir:
                raise RuntimeError(f"Blocked zip-slip entry: {clean_rel}")

            out_path.parent.mkdir(parents=True, exist_ok=True)
            with zf.open(info, "r") as src, out_path.open("wb") as dst:
                while True:
                    chunk = src.read(64 * 1024)
                    if not chunk:
                        break
                    total_bytes += len(chunk)
                    if total_bytes > MAX_EMBEDDED_ZIP_BYTES:
                        raise RuntimeError("Embedded web ZIP exceeded max extracted byte limit")
                    dst.write(chunk)

            extracted_files += 1
            top_levels_seen.add(top)
            written_rel_paths.add(clean_rel)

    # Prune stale files in upstream-managed subdirectories
    pruned_files = 0
    for managed in UPSTREAM_MANAGED_WEB_DIRS:
        managed_dir = dest_dir / managed
        if not managed_dir.is_dir():
            continue
        for existing in list(managed_dir.rglob("*")):
            if not existing.is_file():
                continue
            rel = existing.relative_to(dest_dir).as_posix()
            if rel not in written_rel_paths:
                existing.unlink()
                pruned_files += 1

    summary = {
        "ok": True,
        "zip_offset": zip_start,
        "zip_size": zip_size,
        "files_extracted": extracted_files,
        "files_pruned": pruned_files,
        "total_bytes": total_bytes,
        "top_levels": sorted(top_levels_seen),
    }
    print(json.dumps(summary, indent=2))
    return 0


def cmd_watch(args) -> int:
    root = Path(args.root).resolve()
    cur_ver, cur_bid, cur_url = read_current_pinned(root)
    _, cur_num = parse_build_id(cur_bid) if cur_bid else (None, 0)
    cur_num = cur_num or 0

    if args.build_id:
        cand_ver, cand_num = parse_build_id(args.build_id)
        if not cand_ver:
            print(f"ERROR: invalid --build-id: {args.build_id}", file=sys.stderr)
            return 1
        latest = {
            "source": "manual:build_id",
            "build_id": args.build_id.strip(),
            "core_version": cand_ver,
            "build_num": cand_num,
            "linux_arm64_url": f"{DEFAULT_BUCKET_BASE}/{args.build_id.strip()}/unsigned/language_server-linux-arm64",
        }
        update_available = latest["build_id"] != cur_bid
        reason = "manual-build-id" if update_available else "manual-same-build-id"
    else:
        latest = discover_latest()
        if latest["build_id"] == cur_bid:
            update_available = False
            reason = "up-to-date"
        elif is_newer_build(latest["core_version"], latest["build_num"], cur_ver, cur_num):
            update_available = True
            reason = "newer-upstream-build"
        else:
            update_available = False
            reason = "older-or-same-version"

    arm64_size = 0
    if not args.skip_head:
        arm64_size = head_content_length(latest["linux_arm64_url"])

    result = {
        "ok": True,
        "update_available": update_available,
        "reason": reason,
        "current_version": cur_ver,
        "current_build_id": cur_bid,
        "current_url": cur_url,
        "latest": {
            **latest,
            "linux_arm64_size": arm64_size,
        },
    }
    text = json.dumps(result, indent=2)
    if args.json_out:
        Path(args.json_out).write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0


def cmd_apply(args) -> int:
    root = Path(args.root).resolve()
    if not is_allowed_url(args.url):
        print(f"ERROR: disallowed URL: {args.url}", file=sys.stderr)
        return 1
    if not RE_SHA256.match(args.bin_sha256) or not RE_SHA256.match(args.tar_sha256):
        print("ERROR: invalid SHA-256 hex digest", file=sys.stderr)
        return 1
    if args.bin_size <= 0:
        print("ERROR: invalid binary size", file=sys.stderr)
        return 1
    cand_ver, _ = parse_build_id(args.build_id)
    if not cand_ver:
        print(f"ERROR: invalid build_id: {args.build_id}", file=sys.stderr)
        return 1

    # 1. Update modules/core/spec/version.env (outside .github/workflows/ so GITHUB_TOKEN can push)
    ver_env_path = root / "modules" / "core" / "spec" / "version.env"
    ver_lines = ver_env_path.read_text(encoding="utf-8").splitlines()
    out_ver = []
    seen_bid = False
    seen_url = False
    for line in ver_lines:
        if line.startswith("CORE_VERSION="):
            out_ver.append(f"CORE_VERSION={cand_ver}")
        elif line.startswith("CORE_BUILD_ID="):
            out_ver.append(f"CORE_BUILD_ID={args.build_id}")
            seen_bid = True
        elif line.startswith("LANGUAGE_SERVER_URL="):
            out_ver.append(f"LANGUAGE_SERVER_URL={args.url}")
            seen_url = True
        else:
            out_ver.append(line)
    if not seen_bid:
        out_ver.append(f"CORE_BUILD_ID={args.build_id}")
    if not seen_url:
        out_ver.append(f"LANGUAGE_SERVER_URL={args.url}")
    ver_env_path.write_text("\n".join(out_ver) + "\n", encoding="utf-8")

    # 2. Update modules/core/spec/checksums.json
    ck_path = root / "modules" / "core" / "spec" / "checksums.json"
    ck_data = {
        "archive": {
            "filename": "language_server.tar.gz",
            "sha256": args.tar_sha256,
        },
        "binary": {
            "filename": "language_server",
            "sha256": args.bin_sha256,
            "size": int(args.bin_size),
        },
    }
    ck_path.write_text(json.dumps(ck_data, indent=2) + "\n", encoding="utf-8")

    # 3. Update config/app.env (CORE_VERSION, APP_VERSION_NAME, bump APP_VERSION_CODE)
    app_env_path = root / "config" / "app.env"
    app_lines = app_env_path.read_text(encoding="utf-8").splitlines()
    old_app_ver = ""
    old_code = 0
    for line in app_lines:
        if line.startswith("APP_VERSION_NAME="):
            old_app_ver = line.split("=", 1)[1].strip()
        elif line.startswith("APP_VERSION_CODE="):
            try:
                old_code = int(line.split("=", 1)[1].strip())
            except ValueError:
                old_code = 0

    new_app_ver = cand_ver
    if new_app_ver == old_app_ver:
        core, _ = parse_version_tuple(old_app_ver)
        new_app_ver = f"{core[0]}.{core[1]}.{core[2] + 1}"
    new_code = old_code + 1

    out_app = []
    for line in app_lines:
        if line.startswith("APP_VERSION_NAME="):
            out_app.append(f"APP_VERSION_NAME={new_app_ver}")
        elif line.startswith("APP_VERSION_CODE="):
            out_app.append(f"APP_VERSION_CODE={new_code}")
        elif line.startswith("CORE_VERSION="):
            out_app.append(f"CORE_VERSION={cand_ver}")
        else:
            out_app.append(line)
    app_env_path.write_text("\n".join(out_app) + "\n", encoding="utf-8")

    print(json.dumps({
        "ok": True,
        "core_version": cand_ver,
        "app_version_name": new_app_ver,
        "app_version_code": new_code,
        "build_id": args.build_id,
    }, indent=2))
    return 0


def _replace_sha_const(path: Path, const_name: str, new_sha: str) -> None:
    text = path.read_text(encoding="utf-8")
    updated, count = re.subn(
        rf'({re.escape(const_name)}\s*=\s*")[0-9a-f]{{64}}(")',
        rf'\g<1>{new_sha}\g<2>',
        text,
        count=1,
    )
    if count != 1:
        raise RuntimeError(f"Could not find {const_name} in {path}")
    path.write_text(updated, encoding="utf-8")


def cmd_update_patched_sha(args) -> int:
    root = Path(args.root).resolve()
    if args.full_sha and not RE_SHA256.match(args.full_sha):
        print("ERROR: invalid --full-sha", file=sys.stderr)
        return 1
    if args.no_bypass_sha and not RE_SHA256.match(args.no_bypass_sha):
        print("ERROR: invalid --no-bypass-sha", file=sys.stderr)
        return 1

    prep_path = root / "modules" / "runner" / "prepare_runtime.py"
    test_path = root / "modules" / "patches" / "tests" / "test_full_pipeline.py"

    if args.full_sha:
        _replace_sha_const(prep_path, "TARGET_SHA_FULL", args.full_sha)
        _replace_sha_const(test_path, "EXPECTED_FINAL_SHA", args.full_sha)
    if args.no_bypass_sha:
        _replace_sha_const(prep_path, "TARGET_SHA_NO_BYPASS", args.no_bypass_sha)
        _replace_sha_const(test_path, "EXPECTED_NO_GATES_SHA", args.no_bypass_sha)

    print(json.dumps({
        "ok": True,
        "full_sha": args.full_sha,
        "no_bypass_sha": args.no_bypass_sha,
    }, indent=2))
    return 0


def _collect_git_changes(root: Path, prev_ver: str) -> list:
    cmd = ["git", "-C", str(root), "log", "--no-merges", "--pretty=format:- %s (`%h`)", "-n", "12"]
    if prev_ver:
        tag_check = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--verify", f"refs/tags/v{prev_ver}"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if tag_check.returncode == 0:
            cmd = ["git", "-C", str(root), "log", "--no-merges", "--pretty=format:- %s (`%h`)", f"v{prev_ver}..HEAD", "-n", "20"]
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0 or not proc.stdout.strip():
        return []
    return [line.strip() for line in proc.stdout.splitlines() if line.strip()]


def _strip_html(raw: str) -> str:
    import html as html_mod
    cleaned = re.sub(r"<[^>]+>", " ", raw)
    cleaned = html_mod.unescape(cleaned)
    return re.sub(r"\s+", " ", cleaned).strip()


def _fetch_official_changelog_summary(core_version: str):
    """Best-effort fetch of the official Google Antigravity Hub changelog for core_version."""
    ver = (core_version or "").strip().lstrip("vV")
    if not ver:
        return "", []
    try:
        page = fetch_text(DEFAULT_CHANGELOG_URL, max_bytes=4 * 1024 * 1024)
    except Exception:
        return "", []

    # Locate the Hub release block for this exact version.
    marker = re.search(
        rf'data-product="hub"[^>]*data-version="{re.escape(ver)}"|data-version="{re.escape(ver)}"[^>]*data-product="hub"',
        page,
    )
    if not marker:
        return "", []

    # Grab summary paragraph shortly before the version's <div class="rn-categories"> block.
    pre_window = page[max(0, marker.start() - 2500):marker.start()]
    summary = ""
    p_matches = re.findall(r"<p[^>]*>(.*?)</p>", pre_window, flags=re.DOTALL | re.IGNORECASE)
    for raw_p in reversed(p_matches):
        txt = _strip_html(raw_p)
        if len(txt) >= 24:
            summary = txt
            break

    # Grab concise headline bullets inside the matching version block (before next data-version).
    post_start = marker.start()
    next_ver = re.search(r'data-version="(?!' + re.escape(ver) + r'")[0-9]+\.[0-9]+', page[post_start + 10:])
    post_end = post_start + 10 + next_ver.start() if next_ver else min(len(page), post_start + 8000)
    block = page[post_start:post_end]

    bullets = []
    seen = set()
    for m_title in re.findall(r'data-item-title="([^"]+)"', block):
        t = _strip_html(m_title)
        if t and t not in seen:
            seen.add(t)
            bullets.append(t)
    for m_li in re.findall(r"<li[^>]*>(.*?)</li>", block, flags=re.DOTALL | re.IGNORECASE):
        t = _strip_html(m_li)
        if 12 <= len(t) <= 220 and t not in seen:
            seen.add(t)
            bullets.append(t)
        if len(bullets) >= 10:
            break

    return summary, bullets[:10]


def cmd_prepend_release_notes(args) -> int:
    root = Path(args.root).resolve()
    notes_path = root / "RELEASE_NOTES.md"
    ver = args.version.strip().lstrip("vV")
    heading = f"## v{ver}"
    existing = notes_path.read_text(encoding="utf-8") if notes_path.is_file() else "# Release Notes — Antigravity for Android (ARM64)\n\n"
    if re.search(rf"(?m)^## v{re.escape(ver)}\s*$", existing):
        print(json.dumps({"ok": True, "skipped": True, "reason": "section-exists", "version": ver}))
        return 0

    official_summary, official_bullets = _fetch_official_changelog_summary(args.core_version)

    lines = [
        heading,
        "",
        (
            f"App release `v{ver}` (`versionCode {args.version_code}`, upstream Google Antigravity "
            f"`v{args.core_version}` / `{args.build_id}`). Upgrades seamlessly in place over `v2.38.3+`."
        ),
        "",
        f"### Official Google Antigravity v{args.core_version} Highlights",
        f"Source: [Official Google Antigravity Changelog]({DEFAULT_CHANGELOG_URL})",
    ]
    if official_summary:
        lines.append(f"> {official_summary}")
    if official_bullets:
        for b in official_bullets:
            lines.append(f"- {b}")
    lines.extend([
        "",
        "### Android Build & Sync Details",
        f"- **Upstream Core Sync (`v{args.core_version}`):** Bundled Linux ARM64 `language_server` updated to `{args.build_id}` with Android compatibility ELF patches verified.",
    ])
    if args.web_files > 0:
        mb = args.web_bytes / (1024 * 1024)
        lines.append(
            f"- **Embedded Web UI Sync:** Extracted and updated **{args.web_files}** upstream frontend assets ({mb:.1f} MiB) directly from `language_server` (`main.js`, `compiled_tailwind.css`, `i18n/`, `prism/`, `symbols-icons/`, `voices/`, `workers/`) while preserving all Android patches."
        )
    if args.no_bypass_sha:
        lines.append(f"- **Patched Core Integrity:** Verified standard no-bypass SHA-256 `{args.no_bypass_sha[:16]}…` (pristine binary & archive checksums updated in `modules/core/spec/checksums.json`).")
    if args.full_sha:
        lines.append(f"- **Automated Verification:** Full ELF patch pipeline (`full` + `skip_gates`), `web/build.sh`, and `web/tests/selftest.sh` passed before release.")

    git_changes = _collect_git_changes(root, args.prev_version)
    if git_changes:
        lines.append("- **Additional Repository Changes:**")
        for item in git_changes:
            lines.append(f"  {item}")

    lines.extend([
        "",
        "---",
        "",
    ])
    section = "\n".join(lines)

    # Insert right before the first existing `## v` heading so the header stays at the top.
    m = re.search(r"(?m)^## v", existing)
    if m:
        new_text = existing[:m.start()] + section + existing[m.start():]
    else:
        new_text = existing.rstrip() + "\n\n" + section
    notes_path.write_text(new_text, encoding="utf-8")
    print(json.dumps({"ok": True, "skipped": False, "version": ver, "notes_path": str(notes_path)}))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Official Google Antigravity upstream watcher & syncer")
    parser.add_argument("--root", default=".", help="Repository root directory")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_watch = sub.add_parser("watch", help="Check official Google Antigravity feed")
    p_watch.add_argument("--build-id", default="", help="Optional explicit build_id")
    p_watch.add_argument("--skip-head", action="store_true", help="Skip HTTP HEAD check")
    p_watch.add_argument("--json-out", default="", help="Write JSON output to file")

    p_ext = sub.add_parser("extract-web", help="Extract embedded Web UI ZIP from language_server")
    p_ext.add_argument("--binary", required=True, help="Path to language_server binary")
    p_ext.add_argument("--dest", default="web", help="Destination web/ directory")

    p_apply = sub.add_parser("apply", help="Apply new upstream version & checksums")
    p_apply.add_argument("--build-id", required=True)
    p_apply.add_argument("--url", required=True)
    p_apply.add_argument("--bin-sha256", required=True)
    p_apply.add_argument("--tar-sha256", required=True)
    p_apply.add_argument("--bin-size", type=int, required=True)

    p_sha = sub.add_parser("update-patched-sha", help="Update patched core SHA-256 digests")
    p_sha.add_argument("--full-sha", default="")
    p_sha.add_argument("--no-bypass-sha", default="")

    p_notes = sub.add_parser("prepend-release-notes", help="Prepend release changelog entry to RELEASE_NOTES.md")
    p_notes.add_argument("--version", required=True)
    p_notes.add_argument("--version-code", required=True)
    p_notes.add_argument("--core-version", required=True)
    p_notes.add_argument("--build-id", required=True)
    p_notes.add_argument("--prev-version", default="")
    p_notes.add_argument("--web-files", type=int, default=0)
    p_notes.add_argument("--web-bytes", type=int, default=0)
    p_notes.add_argument("--no-bypass-sha", default="")
    p_notes.add_argument("--full-sha", default="")

    args = parser.parse_args()
    if args.cmd == "watch":
        return cmd_watch(args)
    if args.cmd == "extract-web":
        return cmd_extract_web(args)
    if args.cmd == "apply":
        return cmd_apply(args)
    if args.cmd == "update-patched-sha":
        return cmd_update_patched_sha(args)
    if args.cmd == "prepend-release-notes":
        return cmd_prepend_release_notes(args)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
