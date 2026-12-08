#!/usr/bin/env bash
# Antigravity Desktop Companion BYOK Proxy Launcher (Linux & macOS)
# Starts the loopback-only proxy on 127.0.0.1:<port>, verifies /health,
# and launches Antigravity Desktop with CLOUD_CODE_URL configured so
# Google OAuth (Remote Desktop Relay) + Android BYOK profiles work together.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORT="${AGY_BYOK_PROXY_PORT:-45169}"
CONFIG_PATH="${AGY_BYOK_CONFIG_PATH:-}"
APP_BIN="${ANTIGRAVITY_DESKTOP_BIN:-}"
PROXY_ONLY=0
EXTRA_APP_ARGS=()

usage() {
  cat <<EOF
Usage: bash start-desktop.sh [options] [-- <desktop-app-args>]

Options:
  --port <port>      Loopback proxy port (default: ${PORT})
  --config <path>    Path to imported BYOK config.json
  --app <binary>     Path to Antigravity Desktop binary / .app bundle
  --proxy-only       Start and keep only the proxy running in foreground
  -h, --help         Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --port)
      PORT="$2"
      shift 2
      ;;
    --config)
      CONFIG_PATH="$2"
      shift 2
      ;;
    --app)
      APP_BIN="$2"
      shift 2
      ;;
    --proxy-only)
      PROXY_ONLY=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      EXTRA_APP_ARGS=("$@")
      break
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

if ! command -v node >/dev/null 2>&1; then
  echo "Error: Node.js (>= 18) is required on PATH." >&2
  exit 1
fi

NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]')"
if [[ "${NODE_MAJOR}" -lt 18 ]]; then
  echo "Error: Node.js >= 18 is required (found $(node -v))." >&2
  exit 1
fi

HEALTH_URL="http://127.0.0.1:${PORT}/health"
CLOUD_CODE_URL="http://127.0.0.1:${PORT}/cloudcode"
export CLOUD_CODE_URL

check_health() {
  node -e '
    const http = require("node:http");
    const req = http.get(process.argv[1], { timeout: 1500 }, (res) => {
      let body = "";
      res.on("data", (c) => body += c);
      res.on("end", () => {
        try {
          const j = JSON.parse(body);
          process.exit(res.statusCode === 200 && j.ok === true && j.service === "agy-desktop-byok-proxy" ? 0 : 1);
        } catch {
          process.exit(1);
        }
      });
    });
    req.on("error", () => process.exit(1));
    req.on("timeout", () => { req.destroy(); process.exit(1); });
  ' "$HEALTH_URL"
}

PROXY_ARGS=("$SCRIPT_DIR/cli.mjs" "start" "--port" "$PORT")
if [[ -n "$CONFIG_PATH" ]]; then
  PROXY_ARGS+=("--config" "$CONFIG_PATH")
fi

if [[ "$PROXY_ONLY" -eq 1 ]]; then
  exec node "${PROXY_ARGS[@]}"
fi

PROXY_PID=""
LOG_FILE=""
cleanup() {
  if [[ -n "$PROXY_PID" ]] && kill -0 "$PROXY_PID" 2>/dev/null; then
    kill "$PROXY_PID" 2>/dev/null || true
    wait "$PROXY_PID" 2>/dev/null || true
  fi
  if [[ -n "$LOG_FILE" ]] && [[ -f "$LOG_FILE" ]]; then
    rm -f "$LOG_FILE"
  fi
}
trap cleanup EXIT INT TERM

if check_health; then
  echo "[agy-byok-proxy] Reusing already-running healthy proxy at ${HEALTH_URL}"
else
  LOG_FILE="$(mktemp "${TMPDIR:-/tmp}/agy-byok-proxy.XXXXXX.log")"
  node "${PROXY_ARGS[@]}" >"$LOG_FILE" 2>&1 &
  PROXY_PID=$!

  READY=0
  for _ in $(seq 1 40); do
    if ! kill -0 "$PROXY_PID" 2>/dev/null; then
      echo "Error: Proxy exited unexpectedly. Log output:" >&2
      cat "$LOG_FILE" >&2
      exit 1
    fi
    if check_health; then
      READY=1
      break
    fi
    sleep 0.15
  done

  if [[ "$READY" -ne 1 ]]; then
    echo "Error: Proxy failed health check at ${HEALTH_URL}. Log output:" >&2
    cat "$LOG_FILE" >&2
    exit 1
  fi
  echo "[agy-byok-proxy] Healthy at ${HEALTH_URL}"
fi

echo "[agy-byok-proxy] CLOUD_CODE_URL=${CLOUD_CODE_URL}"

detect_desktop_app() {
  if [[ -n "$APP_BIN" ]]; then
    echo "$APP_BIN"
    return 0
  fi
  if [[ "$(uname -s)" == "Darwin" ]]; then
    for cand in \
      "/Applications/Antigravity.app/Contents/MacOS/Antigravity" \
      "$HOME/Applications/Antigravity.app/Contents/MacOS/Antigravity"; do
      if [[ -x "$cand" ]]; then
        echo "$cand"
        return 0
      fi
    done
  else
    if command -v antigravity >/dev/null 2>&1; then
      command -v antigravity
      return 0
    fi
    for cand in \
      "/usr/bin/antigravity" \
      "/opt/Antigravity/antigravity" \
      "$HOME/.local/bin/antigravity"; do
      if [[ -x "$cand" ]]; then
        echo "$cand"
        return 0
      fi
    done
  fi
  return 1
}

if DETECTED="$(detect_desktop_app)"; then
  echo "[agy-byok-proxy] Launching Antigravity Desktop: ${DETECTED}"
  if [[ "${DETECTED}" == *.app ]] && [[ "$(uname -s)" == "Darwin" ]]; then
    CLOUD_CODE_URL="${CLOUD_CODE_URL}" open -W -a "${DETECTED}" --args ${EXTRA_APP_ARGS[@]+"${EXTRA_APP_ARGS[@]}"}
  else
    CLOUD_CODE_URL="${CLOUD_CODE_URL}" "${DETECTED}" ${EXTRA_APP_ARGS[@]+"${EXTRA_APP_ARGS[@]}"}
  fi
else
  echo ""
  echo "Antigravity Desktop binary was not auto-detected."
  echo "Launch Antigravity Desktop from another terminal with:"
  echo "  CLOUD_CODE_URL=\"${CLOUD_CODE_URL}\" antigravity"
  echo ""
  if [[ -n "$PROXY_PID" ]]; then
    echo "Proxy is running (PID ${PROXY_PID}). Press Ctrl+C to stop."
    wait "$PROXY_PID"
  fi
fi
