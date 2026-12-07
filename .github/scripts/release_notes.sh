#!/usr/bin/env bash
set -euo pipefail

if [ $# -lt 1 ] || [ -z "$1" ]; then
  echo "Usage: $0 <version-without-v> [dist_dir] [apk_size_bytes] [sha256]" >&2
  exit 1
fi

V="${1#v}"
DIST_DIR="${2:-}"
SIZE_BYTES="${3:-}"
ARG_SHA="${4:-}"
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CORE_VER="$(grep '^CORE_VERSION=' "$REPO_ROOT/config/app.env" 2>/dev/null | cut -d= -f2 || true)"
CORE_VER="${CORE_VER:-$V}"
REPO_URL="https://github.com/Comzvy/antigravity-arm64-android"
APK="antigravity-v${V}-arm64.apk"

SHA=""
if [ -n "$DIST_DIR" ] && [ -f "$DIST_DIR/SHA256SUMS.txt" ]; then
  SHA="$(awk -v f="$APK" '$2 == f {print $1; exit}' "$DIST_DIR/SHA256SUMS.txt")"
fi
if [ -z "$SHA" ] && [ -n "$ARG_SHA" ]; then
  SHA="$ARG_SHA"
fi

if ! [[ "$SIZE_BYTES" =~ ^[0-9]+$ ]] || [ "$SIZE_BYTES" -le 0 ]; then
  SIZE_BYTES=""
  if [ -n "$DIST_DIR" ] && [ -f "$DIST_DIR/$APK" ]; then
    SIZE_BYTES="$(wc -c < "$DIST_DIR/$APK" | tr -d '[:space:]')"
  fi
fi

SIZE_LABEL="—"
if [ -n "$SIZE_BYTES" ] && [ "$SIZE_BYTES" -gt 0 ]; then
  SIZE_LABEL="$(awk -v b="$SIZE_BYTES" 'BEGIN {printf "%.1f MB", b / 1048576}')"
fi

PREV="$(GIT_CONFIG_NOSYSTEM=1 git -c safe.directory="$REPO_ROOT" -C "$REPO_ROOT" tag --sort=v:refname | awk -v cur="v$V" '$0 == cur {print prev; exit} {prev = $0}')"

NOTES="$(awk -v ver="$V" '
  $0 == "## v" ver { in_sec=1; next }
  in_sec && (/^## / || /^---$/) { exit }
  in_sec { lines[++n] = $0 }
  END {
    start = 1
    while (start <= n && lines[start] ~ /^[[:space:]]*$/) start++
    end = n
    while (end >= start && lines[end] ~ /^[[:space:]]*$/) end--
    for (i = start; i <= end; i++) print lines[i]
  }
' "$REPO_ROOT/RELEASE_NOTES.md")"

if [ -z "$NOTES" ]; then
  NOTES="See [RELEASE_NOTES.md](${REPO_URL}/blob/main/RELEASE_NOTES.md)."
fi

cat <<EOF
> Native Android ARM64 port of **Antigravity v${V}** (upstream \`language_server\` **v${CORE_VER}**). Runs the Linux AArch64 core directly on Android Bionic — no PRoot, chroot, or root required.

[README & Architecture](${REPO_URL}#how-it-works) · [Usage Guide](${REPO_URL}#usage-guide) · [Full Release Notes](${REPO_URL}/blob/main/RELEASE_NOTES.md) · [License & Notices](${REPO_URL}#license-and-notices)

## Download & Verification

| File | Size | Description |
| :--- | :--- | :--- |
| **\`${APK}\`** | ${SIZE_LABEL} | Signed production APK (\`com.agy\`, port \`45157\`, Android 7.0+ ARM64) |
| **\`SHA256SUMS.txt\`** | — | SHA-256 checksum manifest for package verification |

\`\`\`bash
# 1. Verify SHA-256 checksum
sha256sum -c SHA256SUMS.txt

# 2. Verify GitHub SLSA build provenance attestation
gh attestation verify ${APK} --repo Comzvy/antigravity-arm64-android

# 3. Verify APK v2/v3 signing certificate (expected SHA-256: bf132f22...137ea004)
apksigner verify --verbose --print-certs ${APK}
\`\`\`
EOF

if [ -n "$SHA" ]; then
  cat <<EOF

**APK SHA-256:** \`${SHA}\`
EOF
fi

cat <<EOF

> [!IMPORTANT]
> **Production Signing (\`v2.38.3+\`):** Signed with the dedicated RSA-4096 production release keystore (\`SHA-256: BF:13:2F:22:4D:F8:4F:3A:F6:DA:BB:CA:E5:FF:A8:73:0E:AC:FE:55:37:95:4F:41:F6:FC:A1:41:13:7E:A0:04\`). Releases \`v2.38.3+\` upgrade seamlessly in place; upgrading from \`<= v2.38.2\` requires a one-time clean install (\`agy-upgrade backup\` -> uninstall old app -> install new APK -> \`agy-upgrade restore\`).

## What's New in v${V}

${NOTES}

## Core Mechanisms

| Mechanism | How It Works |
| :--- | :--- |
| **Native Core & ARMv8.0-A Emulation** | Runs the ELF-patched Linux ARM64 \`language_server\` via a bundled \`ld-linux-aarch64.so.1\` glibc sandbox, while \`liblse_compat.so\` traps \`SIGILL\` to emulate ARMv8.1+ atomics/SIMD on older ARMv8.0-A SoCs. |
| **Loopback Isolation & Security** | Binds strictly to \`127.0.0.1\`, guards \`window.Android\` with constant-time token checks, verifies runtime manifests with SHA-256, and redacts diagnostic logs. |
| **On-Device BYOK Gateway (No Google Login Needed)** | Boots \`language_server\` in local Gateway mode without a Google token and translates OpenAI, Anthropic \`/v1/messages\`, and Gemini \`/v1beta\` traffic locally; API keys stay in device \`SharedPreferences\`. Google sign-in is optional and only needed for Google-account models or Hybrid mode. |
| **Bionic Terminal & Optional Shizuku** | Provides a self-contained \`\$PREFIX\` PTY \`bash\` shell with Termux-compatible \`pkg\` and optional \`uid=2000\` ADB execution via Shizuku \`rish\`. |

See the [Architecture & Feature Mechanisms](${REPO_URL}#how-it-works) section in \`README.md\` for full technical details.

## Requirements & Quick Usage Guide

| Requirement | Details |
| :--- | :--- |
| **OS** | Android 7.0+ (API 24) |
| **Architecture** | ARM64 (\`aarch64\` / ARMv8.0-A+ with \`liblse_compat.so\`) |
| **Permissions** | **All Files Access** (for \`/storage/emulated/0\` projects); **Microphone** & **Camera** optional |
| **Optional** | [Shizuku](https://shizuku.rikka.app/) for elevated ADB shell (\`rish\`) |

1. **Install & verify:** Download \`${APK}\` (and \`SHA256SUMS.txt\`), verify the checksum and signing certificate, and install (in-place over \`v2.38.3+\`, or clean install once if upgrading from \`<= v2.38.2\`).
2. **Grant permissions:** Allow **All Files Access** on first launch (**Microphone** optional for Voice Mode; **Camera** optional for Remote QR pairing).
3. **Bootstrap CLI tools:** Open the built-in terminal and run:
   \`\`\`bash
   pkg update && pkg install git python nodejs bash
   \`\`\`
   *(Note: Android mounts \`/storage/emulated/0/\` with \`noexec\`, so run scripts there with \`bash script.sh\` or \`python script.py\`.)*
4. **Configure AI / Remote / Extensions:** No Google login required — add a BYOK key in **Settings ➔ Account ➔ AI Models & API Keys** (or tap **Without Account** on the welcome screen). Sign in with Google only if you want Google-account models or **Hybrid** mode. Pair a computer in **Settings ➔ Remote**, or install extensions in **Settings ➔ Skills & Plugins**.
5. **Control lifecycle:** Long-press a project folder for **Project Settings**, or tap **Stop** on the persistent Android notification to shut down the core server, gateway, and background daemon cleanly.

Full workflows are documented in the [Usage Guide](${REPO_URL}#usage-guide).

## License & Legal Notice

- **Original Port & Tooling:** Licensed under the [Apache License 2.0](${REPO_URL}/blob/main/LICENSE) — see [NOTICE](${REPO_URL}/blob/main/NOTICE) for full scope and attributions.
- **Upstream Antigravity Core & Web Assets:** The bundled Linux ARM64 \`language_server\` binary and Google's upstream web workbench assets are proprietary software provided by Google LLC and are **not** covered by Apache-2.0.
- **Bundled Open-Source Runtime:** Ships \`glibc\` (LGPL-2.1+), \`libgcc_s.so.1\` (GPL-3.0 w/ GCC Runtime Exception), Termux bootstrap / \`libtermux-exec\` (GPL/Apache-2.0/MIT/BSD), Shizuku \`rish\` (Apache-2.0), and Mozilla/Debian CA roots (MPL-2.0).
- **Disclaimer:** Independent, unofficial community port — not affiliated with or endorsed by Google LLC.

---
EOF

if [ -n "$PREV" ]; then
  echo "**Full Changelog**: ${REPO_URL}/compare/${PREV}...v${V} · [RELEASE_NOTES.md](${REPO_URL}/blob/main/RELEASE_NOTES.md)"
else
  echo "**Full Changelog**: [RELEASE_NOTES.md](${REPO_URL}/blob/main/RELEASE_NOTES.md)"
fi
