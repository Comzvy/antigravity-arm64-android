"""
client.py - Lightweight IPC client sending command envelopes to the Android System Gateway.
"""
import json
import os
import urllib.request
import urllib.error
from typing import Dict, Any, Optional, List

GATEWAY_TOKEN_HEADER = "X-Agy-Gateway-Token"


def _candidate_log_dirs() -> List[str]:
    dirs: List[str] = []
    home = os.environ.get("HOME")
    if home:
        dirs.append(os.path.join(home, "logs"))

    try:
        from ..context import path_resolver
        app_root = path_resolver.load_paths().get("app_root")
        if app_root:
            dirs.append(os.path.join(app_root, "logs"))
    except Exception:
        pass

    dirs.extend([
        "/data/user/0/com.agy.dev/files/logs",
        "/data/user/0/com.agy/files/logs",
    ])
    return dirs


def resolve_gateway_url() -> str:
    if "AGY_GATEWAY_URL" in os.environ:
        return os.environ["AGY_GATEWAY_URL"]

    for log_dir in _candidate_log_dirs():
        pfile = os.path.join(log_dir, "gateway.port")
        if os.path.isfile(pfile):
            try:
                with open(pfile, "r", encoding="utf-8") as f:
                    p = f.read().strip()
                    if p.isdigit():
                        return f"http://127.0.0.1:{p}/gateway"
            except Exception:
                pass

    is_dev = (
        os.environ.get("DEV_MODE") == "1"
        or os.environ.get("AGY_APPLICATION_ID") == "com.agy.dev"
        or "com.agy.dev" in (os.environ.get("HOME") or "")
    )
    return "http://127.0.0.1:45161/gateway" if is_dev else "http://127.0.0.1:45160/gateway"


def resolve_gateway_token(preferred_dirs: Optional[List[str]] = None) -> Optional[str]:
    env_token = os.environ.get("AGY_GATEWAY_TOKEN")
    if env_token is not None:
        tok = env_token.strip()
        return tok or None

    dirs = list(preferred_dirs or []) + _candidate_log_dirs()
    seen = set()
    for log_dir in dirs:
        if not log_dir or log_dir in seen:
            continue
        seen.add(log_dir)
        tfile = os.path.join(log_dir, "gateway.token")
        if os.path.isfile(tfile):
            try:
                with open(tfile, "r", encoding="utf-8") as f:
                    tok = f.read().strip()
                    if tok:
                        return tok
            except Exception:
                pass
    return None


def build_gateway_headers(extra_headers: Optional[Dict[str, str]] = None,
                          gateway_token: Optional[str] = None,
                          preferred_dirs: Optional[List[str]] = None) -> Dict[str, str]:
    headers = dict(extra_headers or {})
    tok = gateway_token.strip() if isinstance(gateway_token, str) else resolve_gateway_token(preferred_dirs)
    if tok:
        headers[GATEWAY_TOKEN_HEADER] = tok
    return headers


DEFAULT_GATEWAY_URL = resolve_gateway_url()


def send_command(command: str, payload: Dict[str, Any] = None, gateway_url: str = None,
                 gateway_token: str = None) -> Dict[str, Any]:
    url = gateway_url or resolve_gateway_url()
    packet = {
        "command": command,
        "payload": payload or {}
    }
    data = json.dumps(packet).encode("utf-8")
    headers = build_gateway_headers({"Content-Type": "application/json"}, gateway_token=gateway_token)
    req = urllib.request.Request(url, data=data, headers=headers)

    try:
        with urllib.request.urlopen(req, timeout=1.0) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except (urllib.error.URLError, OSError) as e:
        if isinstance(e, urllib.error.HTTPError):
            try:
                e.close()
            except Exception:
                pass
        # If default url was used, try the alternate port (45160 <-> 45161)
        if gateway_url is None:
            alt_url = "http://127.0.0.1:45160/gateway" if ":45161/" in url else "http://127.0.0.1:45161/gateway"
            alt_dirs = (
                ["/data/user/0/com.agy.dev/files/logs"]
                if ":45161/" in alt_url
                else ["/data/user/0/com.agy/files/logs"]
            )
            try:
                alt_headers = build_gateway_headers(
                    {"Content-Type": "application/json"},
                    gateway_token=gateway_token,
                    preferred_dirs=alt_dirs,
                )
                alt_req = urllib.request.Request(alt_url, data=data, headers=alt_headers)
                with urllib.request.urlopen(alt_req, timeout=1.0) as resp:
                    return json.loads(resp.read().decode("utf-8"))
            except Exception as alt_err:
                if isinstance(alt_err, urllib.error.HTTPError):
                    try:
                        alt_err.close()
                    except Exception:
                        pass
        return {"ok": False, "fallback": True, "error": str(e), "packet": packet}
