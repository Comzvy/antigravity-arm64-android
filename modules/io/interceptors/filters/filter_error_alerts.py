#!/usr/bin/env python3
"""
filter_error_alerts.py - Detects fatal errors, crash panics, or critical warnings.
"""
import json
import sys
from typing import Optional, Dict, Any

_BENIGN_BOOT_SUBSTRINGS = (
    "[lse_compat] init:",
    "[lse_compat] success:",
    "[lse_compat] skip:",
    "installing kernel sigill handler",
    "installing sigill handler",
    "sigill handler active",
)

def filter_line(line: str) -> Optional[Dict[str, Any]]:
    if not line:
        return None

    line_lower = line.lower()
    if any(marker in line_lower for marker in _BENIGN_BOOT_SUBSTRINGS):
        return None

    if "panic:" in line_lower or "fatal error:" in line_lower or "sigsegv" in line_lower or "sigill" in line_lower:
        return {
            "event": "system.error",
            "source": "language_server:stderr",
            "data": {"message": line.strip(), "severity": "fatal"}
        }

    return None

def format_alert_json(line: str) -> Optional[str]:
    alert = filter_line(line)
    if alert is None:
        return None
    return json.dumps(alert, ensure_ascii=False)

def main() -> None:
    for line in sys.stdin:
        encoded = format_alert_json(line)
        if encoded is not None:
            print(encoded, flush=True)

if __name__ == "__main__":
    main()
