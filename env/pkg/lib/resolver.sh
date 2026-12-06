#!/data/data/com.agy/files/usr/bin/bash
# resolver.sh -- strict dependency closure and install-order resolution.
# Requires index_lookup, index_provider, db_exists and deb_vercmp.

# ver_satisfies VER OP WANT
ver_satisfies() {
    local c; c="$(deb_vercmp "$1" "$3")"
    case "$2" in
        ">=")     [ "$c" != "-1" ] ;;
        "<=")     [ "$c" != "1" ] ;;
        "="|"==") [ "$c" = "0" ] ;;
        ">>"|">") [ "$c" = "1" ] ;;
        "<<"|"<") [ "$c" = "-1" ] ;;
        *)        return 0 ;;
    esac
}

valid_package_name() {
    [[ "$1" =~ ^[A-Za-z0-9][A-Za-z0-9+._-]*$ ]]
}

# choose_dep TERM -> package line (no repository prefix) or empty
choose_dep() {
    local term="$1" out="" alt nm con op ver line tab=$'\t'
    while IFS= read -r alt; do
        alt="$(printf '%s' "$alt" | sed 's/^ *//; s/ *$//')"
        [ -n "$alt" ] || continue
        nm="$(printf '%s' "$alt" | sed 's/(.*//; s/\[.*//; s/:.*//; s/[[:space:]]*$//')"
        con="$(printf '%s' "$alt" | sed -n 's/.*(\([^)]*\)).*/\1/p')"
        op="$(printf '%s' "$con" | awk '{print $1}')"
        ver="$(printf '%s' "$con" | awk '{print $2}')"
        [ -n "$nm" ] || continue
        line="$(index_lookup "$nm")"; line="${line#*"$tab"}"
        if [ -z "$line" ]; then
            line="$(index_provider "$nm")"; line="${line#*"$tab"}"
        fi
        [ -n "$line" ] || continue
        if [ -n "$ver" ]; then
            ver_satisfies "$(printf '%s' "$line" | cut -f2)" "$op" "$ver" || continue
        fi
        out="$line"; break
    done <<EOF
$(printf '%s' "$term" | tr '|' '\n')
EOF
    [ -n "$out" ] && printf '%s\n' "$out"
}

# resolve [--upgrade] NAME... -> complete install order, dependencies first.
# Fails closed for invalid names, unresolved dependencies, and cycles; no
# partial order leaks. With --upgrade, already-installed targets are re-visited
# so newly introduced dependencies are resolved before upgrading them.
resolve() {
    local upgrade_mode=0
    if [ "${1:-}" = "--upgrade" ]; then
        upgrade_mode=1
        shift
    fi
    local work="$PKG_ROOT/tmp/resolve.$$" name entry line provider rootname failed=0 tab=$'\t'
    rm -rf "$work"; mkdir -p "$work"
    if [ "$upgrade_mode" -eq 1 ]; then
        mkdir -p "$work/upgrade"
        for name in "$@"; do
            valid_package_name "$name" && : > "$work/upgrade/$name"
        done
    fi
    for name in "$@"; do
        if ! valid_package_name "$name"; then
            warn "invalid package name: $name"
            failed=1; break
        fi
        if [ "$upgrade_mode" -eq 0 ] && db_exists "$name"; then
            continue
        fi
        entry="$(index_lookup "$name")"
        if [ -z "$entry" ]; then
            provider="$(index_provider "$name")"
            if [ -z "$provider" ]; then
                warn "unknown package or provider: $name"
                failed=1; break
            fi
            line="${provider#*"$tab"}"; rootname="$(printf '%s' "$line" | cut -f1)"
            [ "$upgrade_mode" -eq 1 ] && : > "$work/upgrade/$rootname"
        else
            line="${entry#*"$tab"}"; rootname="$(printf '%s' "$line" | cut -f1)"
        fi
        if ! r_visit "$rootname" "$work"; then
            failed=1; break
        fi
    done
    if [ "$failed" -eq 0 ] && [ -f "$work/order" ]; then
        cat "$work/order"
    fi
    rm -rf "$work"
    [ "$failed" -eq 0 ]
}

r_visit() {
    local name="$1" work="$2" line deps term cand cname tab=$'\t'
    valid_package_name "$name" || { warn "invalid package name in index: $name"; return 1; }
    [ -f "$work/done/$name" ] && return 0
    if [ ! -f "$work/upgrade/$name" ] && db_exists "$name"; then
        return 0
    fi
    [ -f "$work/doing/$name" ] && { warn "dependency cycle at: $name"; return 1; }
    line="$(index_lookup "$name")"; line="${line#*"$tab"}"
    [ -n "$line" ] || { warn "unknown package in dependency closure: $name"; return 1; }
    mkdir -p "$work/done" "$work/doing"
    : > "$work/doing/$name"
    deps="$(printf '%s' "$line" | cut -f5),$(printf '%s' "$line" | cut -f6)"
    while IFS= read -r term; do
        term="$(printf '%s' "$term" | sed 's/^ *//; s/ *$//')"
        [ -n "$term" ] || continue
        cand="$(choose_dep "$term")"
        if [ -z "$cand" ]; then
            warn "cannot resolve dependency: $term (for $name)"
            rm -f "$work/doing/$name"
            return 1
        fi
        cname="$(printf '%s' "$cand" | cut -f1)"
        if ! r_visit "$cname" "$work"; then
            rm -f "$work/doing/$name"
            return 1
        fi
    done <<EOF
$(printf '%s' "$deps" | tr ',' '\n')
EOF
    rm -f "$work/doing/$name"
    : > "$work/done/$name"
    printf '%s\n' "$name" >> "$work/order"
}
