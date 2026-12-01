#!/usr/bin/env bash
set -euo pipefail

if [ $# -lt 1 ] || [ -z "$1" ]; then
  echo "Usage: $0 <version-without-v> [dist_dir] [apk_size_bytes]" >&2
  exit 1
fi

V="${1#v}"
DIST_DIR="${2:-}"
SIZE_BYTES="${3:-}"
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
APK="antigravity-v${V}-arm64.apk"

SHA=""
if [ -n "$DIST_DIR" ] && [ -f "$DIST_DIR/SHA256SUMS.txt" ]; then
  SHA="$(awk 'NR==1 {print $1; exit}' "$DIST_DIR/SHA256SUMS.txt")"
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

PREV="$(git -C "$REPO_ROOT" tag --sort=v:refname | awk -v cur="v$V" '$0 == cur {print prev; exit} {prev = $0}')"

NOTES="$(awk -v ver="$V" '
  $0 == "## v" ver { in_sec=1; next }
  in_sec && (/^## v/ || /^---$/) { exit }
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
  NOTES="See [RELEASE_NOTES.md](https://github.com/Comzvy/antigravity-arm64-android/blob/main/RELEASE_NOTES.md)."
fi

cat <<EOF
> Native Android ARM64 port of **Antigravity v${V}**. Runs directly on Android Bionic — no PRoot, chroot, or root.

## Download

| File | Size | Description |
| :--- | :--- | :--- |
| **\`${APK}\`** | ${SIZE_LABEL} | Production APK (\`com.agy\`, port \`45157\`, Android 7.0+ ARM64) |
| **\`SHA256SUMS.txt\`** | — | SHA-256 checksum for package verification |

> [!NOTE]
> **Seamless upgrades:** Signed with the repository keystore — installs directly over earlier \`v2.x\` builds without losing local data.

## What's New in v${V}

${NOTES}

## Requirements

| Requirement | Details |
| :--- | :--- |
| **OS** | Android 7.0+ (API 24) |
| **Architecture** | ARM64 / ARMv8.0-A+ (\`liblse_compat.so\` emulates LSE/SIMD) |
| **Optional** | [Shizuku](https://shizuku.rikka.app/) for elevated ADB shell (\`rish\`) |

## Install & Verify

1. Download \`${APK}\` (and \`SHA256SUMS.txt\` to verify).
2. Allow installing apps from unknown sources if prompted.
3. Grant **All Files Access** on first launch (**Microphone** optional for voice mode, **Shizuku** optional for elevated ADB).
4. In the built-in terminal, install CLI tools:
   \`\`\`bash
   pkg update && pkg install git python nodejs bash
   \`\`\`

\`\`\`bash
sha256sum -c SHA256SUMS.txt
\`\`\`
EOF

if [ -n "$SHA" ]; then
  echo ""
  echo "SHA-256: \`${SHA}\`"
fi

echo ""
echo "---"
echo ""
if [ -n "$PREV" ]; then
  echo "**Full Changelog**: https://github.com/Comzvy/antigravity-arm64-android/compare/${PREV}...v${V} · [RELEASE_NOTES.md](https://github.com/Comzvy/antigravity-arm64-android/blob/main/RELEASE_NOTES.md)"
else
  echo "**Full Changelog**: [RELEASE_NOTES.md](https://github.com/Comzvy/antigravity-arm64-android/blob/main/RELEASE_NOTES.md)"
fi
