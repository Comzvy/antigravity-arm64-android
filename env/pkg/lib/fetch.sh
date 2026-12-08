#!/data/data/com.agy/files/usr/bin/bash
# fetch.sh -- download with sha256 verification and cache.
# Requires curl, sha256sum, log, die.

# human_size BYTES
human_size() {
    local bytes="$1"
    if [ -z "$bytes" ] || [ "$bytes" -le 0 ] 2>/dev/null; then
        echo ""
    elif [ "$bytes" -ge 1048576 ]; then
        awk -v b="$bytes" 'BEGIN { printf "%.1f MB", b / 1048576 }'
    elif [ "$bytes" -ge 1024 ]; then
        awk -v b="$bytes" 'BEGIN { printf "%d kB", (b + 1023) / 1024 }'
    else
        printf '%d B' "$bytes"
    fi
}

# release_sha256 RELEASE_FILE REL_PATH -> lowercase 64-hex sha256 or empty
release_sha256() {
    local rel_file="$1" rel_path="$2"
    [ -f "$rel_file" ] || return 1
    awk -v target="$rel_path" '
        { sub(/\r$/, "") }
        /^SHA256:[ \t]*$/ { in_sha = 1; next }
        /^[^ \t]/ { in_sha = 0 }
        in_sha && NF >= 3 && $3 == target {
            if (length($1) == 64 && $1 ~ /^[0-9a-fA-F]+$/) {
                print tolower($1)
                exit
            }
        }
    ' "$rel_file"
}

# fetch URL SHA256 OUT [SIZE] [GET_INDEX]
fetch() {
    local url="$1" sha="$2" out="$3" size="${4:-}" idx="${5:-1}" have sz_str=""
    if [ -z "$sha" ] || ! [[ "$sha" =~ ^[0-9a-fA-F]{64}$ ]]; then
        warn "refusing download without valid sha256 ($(basename "$out")): '${sha:-<empty>}'"
        return 1
    fi
    sha="$(printf '%s' "$sha" | tr 'A-F' 'a-f')"
    if [ -f "$out" ]; then
        have="$(sha256sum "$out" | cut -d' ' -f1)"
        if [ "$have" = "$sha" ]; then
            return 0
        fi
    fi
    mkdir -p "$(dirname "$out")"
    if [ -n "$size" ]; then
        sz_str=" [$(human_size "$size")]"
    fi
    printf 'Get:%s %s%s\n' "$idx" "$url" "$sz_str"
    curl -# -fL --retry 3 --connect-timeout 20 --cacert "$PKG_CERT" -o "$out.part" -- "$url" \
        || { rm -f "$out.part"; warn "download failed: $url"; return 1; }
    have="$(sha256sum "$out.part" | cut -d' ' -f1)"
    if [ "$have" != "$sha" ]; then
        rm -f "$out.part"
        warn "sha256 mismatch $(basename "$out"): got $have want $sha"
        return 1
    fi
    mv "$out.part" "$out"
}
