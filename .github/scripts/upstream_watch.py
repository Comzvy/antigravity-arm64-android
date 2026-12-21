#!/usr/bin/env python3
"""
upstream_watch.py - Zero-dependency official Google Antigravity feed watcher
and repo metadata updater for antigravity-arm64-android.

Modes:
  watch : Polls official Google Antigravity Hub auto-updater manifests (with
          fallback to https://antigravity.google/download) and compares the
          latest build_id/version against the currently pinned config.
  apply : Updates LANGUAGE_SERVER_URL in build-and-release.yml,
          CORE_VERSION in modules/core/spec/version.env,
          checksums in modules/core/spec/checksums.json,
          and APP_VERSION_NAME/APP_VERSION_CODE/CORE_VERSION in config/app.env.
"""

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

DEFAULT_UPDATER_BASE = "https://antigravity-hub-auto-updater-974169037036.us-central1.run.app/manifest"
DEFAULT_DOWNLOAD_PAGE = "https://antigravity.google/download"
DEFAULT_BUCKET_BASE = "https://storage.googleapis.com/antigravity-public/antigravity-hub"

ALLOWED_HOSTS = {
    "antigravity-hub-auto-updater-974169037036.us-central1.run.app",
    "antigravity.google",
    "storage.googleapis.com",
}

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

    # 1. Update modules/core/spec/version.env (kept outside .github/workflows/ so GITHUB_TOKEN can push)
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

    # 4. Update config/app.env (CORE_VERSION, APP_VERSION_NAME, bump APP_VERSION_CODE)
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
        # Same core version but newer build_id -> bump patch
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


def main() -> int:
    parser = argparse.ArgumentParser(description="Official Google Antigravity upstream watcher")
    parser.add_argument("--root", default=".", help="Repository root directory")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_watch = sub.add_parser("watch", help="Check official Google Antigravity feed")
    p_watch.add_argument("--build-id", default="", help="Optional explicit build_id")
    p_watch.add_argument("--skip-head", action="store_true", help="Skip HTTP HEAD check")
    p_watch.add_argument("--json-out", default="", help="Write JSON output to file")

    p_apply = sub.add_parser("apply", help="Apply new upstream version & checksums")
    p_apply.add_argument("--build-id", required=True)
    p_apply.add_argument("--url", required=True)
    p_apply.add_argument("--bin-sha256", required=True)
    p_apply.add_argument("--tar-sha256", required=True)
    p_apply.add_argument("--bin-size", type=int, required=True)

    args = parser.parse_args()
    if args.cmd == "watch":
        return cmd_watch(args)
    if args.cmd == "apply":
        return cmd_apply(args)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
