#!/usr/bin/env bash
set -euo pipefail

if [ $# -lt 1 ] || [ -z "$1" ]; then
  echo "Usage: $0 <version-without-v> [dist_dir]" >&2
  exit 1
fi

V="${1#v}"
DIST_DIR="${2:-}"
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
APK="antigravity-v${V}-arm64.apk"

SHA=""
if [ -n "$DIST_DIR" ] && [ -f "$DIST_DIR/SHA256SUMS.txt" ]; then
  SHA="$(awk 'NR==1 {print $1; exit}' "$DIST_DIR/SHA256SUMS.txt")"
fi

SIZE_MB=""
if [ -n "$DIST_DIR" ] && [ -f "$DIST_DIR/$APK" ]; then
  SIZE_BYTES="$(wc -c < "$DIST_DIR/$APK" | tr -d '[:space:]')"
  SIZE_MB="$(awk -v b="$SIZE_BYTES" 'BEGIN {printf "%.1f", b / 1048576}')"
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

APK_DESC="Production APK (\`com.agy\`, port \`45157\`, Android 7.0+ ARM64)"
if [ -n "$SIZE_MB" ]; then
  APK_DESC="${APK_DESC} — ${SIZE_MB} MB"
fi

cat <<EOF
> Native Android ARM64 port of **Antigravity v${V}**. Runs directly on Android Bionic, with no PRoot or chroot.

### Download

| File | Description |
| :--- | :--- |
| **\`${APK}\`** | ${APK_DESC} |
| **\`SHA256SUMS.txt\`** | SHA-256 checksum for package verification |

### Requirements

| Requirement | Details |
| :--- | :--- |
| **OS** | Android 7.0+ (API 24) |
| **Architecture** | ARM64 / ARMv8.0-A+ (LSE emulated via \`liblse_compat.so\`) |
| **Upgrade** | Installs over earlier \`v2.x\` releases and keeps local data (same keystore) |

## What's New in v${V}

${NOTES}

### Install

1. Download \`${APK}\` (and \`SHA256SUMS.txt\` to verify).
2. Allow installing apps from unknown sources if prompted.
3. Grant **All Files Access** on first launch (**Microphone** optional for voice mode, **Shizuku** optional for elevated ADB).
4. In the built-in terminal, install CLI tools:
   \`\`\`bash
   pkg update && pkg install git python nodejs bash
   \`\`\`

### Verify

\`\`\`bash
sha256sum -c SHA256SUMS.txt
\`\`\`
EOF

if [ -n "$SHA" ]; then
  echo ""
  echo "SHA-256: \`${SHA}\`"
fi

echo ""
if [ -n "$PREV" ]; then
  echo "**Full Changelog**: https://github.com/Comzvy/antigravity-arm64-android/compare/${PREV}...v${V} · [RELEASE_NOTES.md](https://github.com/Comzvy/antigravity-arm64-android/blob/main/RELEASE_NOTES.md)"
else
  echo "**Full Changelog**: [RELEASE_NOTES.md](https://github.com/Comzvy/antigravity-arm64-android/blob/main/RELEASE_NOTES.md)"
fi
