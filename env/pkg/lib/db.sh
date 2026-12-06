#!/data/data/com.agy/files/usr/bin/bash
# db.sh -- installed-package database. One .meta + one .files per package.

db_meta()  { printf '%s/%s.meta'  "$PKG_DB" "$1"; }
db_files() { printf '%s/%s.files' "$PKG_DB" "$1"; }

db_exists() { [ -f "$(db_meta "$1")" ]; }

db_get() {
    local f; f="$(db_meta "$1")"
    [ -f "$f" ] || return 1
    sed -n "s/^$2=//p" "$f" | head -n 1
}

# db_put NAME VERSION ARCH [ESSENTIAL] [DEPENDS] [PRE_DEPENDS] [PROVIDES] < files-list
db_put() {
    ensure_dirs
    local name="$1" ver="$2" arch="$3"
    local ess="${4:-}" deps="${5:-}" pdeps="${6:-}" prov="${7:-}" m f
    m="$(db_meta "$name")"; f="$(db_files "$name")"
    {
        printf 'name=%s\n' "$name"
        printf 'version=%s\n' "$ver"
        printf 'arch=%s\n' "$arch"
        [ -n "$ess" ]   && printf 'essential=%s\n' "$ess"
        [ -n "$deps" ]  && printf 'depends=%s\n' "$deps"
        [ -n "$pdeps" ] && printf 'pre_depends=%s\n' "$pdeps"
        [ -n "$prov" ]  && printf 'provides=%s\n' "$prov"
    } > "$m.tmp"
    cat > "$f.tmp"
    mv "$m.tmp" "$m"; mv "$f.tmp" "$f"
}

db_remove() { rm -f "$(db_meta "$1")" "$(db_files "$1")"; }

db_list() {
    local f base ver line
    for f in "$PKG_DB"/*.meta; do
        [ -e "$f" ] || continue
        base="${f##*/}"
        base="${base%.meta}"
        ver=""
        while IFS= read -r line || [ -n "$line" ]; do
            case "$line" in
                version=*) ver="${line#version=}"; break ;;
            esac
        done < "$f"
        printf '%s %s\n' "$base" "$ver"
    done
}

db_owner() {
    [ "$#" -ge 1 ] || return 1
    grep -rlF -- "$1" "$PKG_DB"/*.files 2>/dev/null | while read -r f; do basename "$f" .files; done
}

db_sync_dpkg() {
    local status="${PREFIX}/var/lib/dpkg/status"
    [ -f "$status" ] || return 0
    ensure_dirs
    local pkg="" ver="" arch="" ess="" deps="" pdeps="" prov="" inst=0 line last=""
    while IFS= read -r line || [ -n "$line" ]; do
        line="${line%$'\r'}"
        case "$line" in
            Package:*)      pkg="${line#Package:}"; pkg="$(printf '%s' "$pkg" | tr -d ' \t')"; last="Package" ;;
            Version:*)      ver="${line#Version:}"; ver="$(printf '%s' "$ver" | tr -d ' \t')"; last="Version" ;;
            Architecture:*) arch="${line#Architecture:}"; arch="$(printf '%s' "$arch" | tr -d ' \t')"; last="Architecture" ;;
            Essential:*)    ess="${line#Essential:}"; ess="$(printf '%s' "$ess" | tr -d ' \t')"; last="Essential" ;;
            Depends:*)      deps="${line#Depends:}"; deps="${deps# }"; last="Depends" ;;
            Pre-Depends:*)  pdeps="${line#Pre-Depends:}"; pdeps="${pdeps# }"; last="Pre-Depends" ;;
            Provides:*)     prov="${line#Provides:}"; prov="${prov# }"; last="Provides" ;;
            Status:*" installed") inst=1; last="Status" ;;
            " "*|$'\t'*)
                case "$last" in
                    Depends)     deps="$deps ${line# }" ;;
                    Pre-Depends) pdeps="$pdeps ${line# }" ;;
                    Provides)    prov="$prov ${line# }" ;;
                esac
                ;;
            "")
                if [ "$inst" -eq 1 ] && [ -n "$pkg" ] && [ -n "$ver" ] && ! db_exists "$pkg"; then
                    db_put "$pkg" "$ver" "${arch:-aarch64}" "$ess" "$deps" "$pdeps" "$prov" </dev/null
                fi
                pkg=""; ver=""; arch=""; ess=""; deps=""; pdeps=""; prov=""; inst=0; last=""
                ;;
            *) last="" ;;
        esac
    done < "$status"
    if [ "$inst" -eq 1 ] && [ -n "$pkg" ] && [ -n "$ver" ] && ! db_exists "$pkg"; then
        db_put "$pkg" "$ver" "${arch:-aarch64}" "$ess" "$deps" "$pdeps" "$prov" </dev/null
    fi
}
