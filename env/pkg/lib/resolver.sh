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

# choose_dep TERM [WORK_DIR] -> package line (no repository prefix) or empty
choose_dep() {
    local term="$1" work="${2:-}" out="" alt nm con op ver line inst_ver repo_ver tab=$'\t'
    # Pass 1: prefer an alternative that is already installed and satisfies TERM.
    while IFS= read -r alt; do
        alt="$(printf '%s' "$alt" | sed 's/^ *//; s/ *$//')"
        [ -n "$alt" ] || continue
        nm="$(printf '%s' "$alt" | sed 's/(.*//; s/\[.*//; s/:.*//; s/[[:space:]]*$//')"
        con="$(printf '%s' "$alt" | sed -n 's/.*(\([^)]*\)).*/\1/p')"
        op="$(printf '%s' "$con" | awk '{print $1}')"
        ver="$(printf '%s' "$con" | awk '{print $2}')"
        [ -n "$nm" ] || continue
        if ! db_exists "$nm"; then
            continue
        fi
        if [ -n "$work" ] && [ -f "$work/upgrade/$nm" ]; then
            continue
        fi
        inst_ver="$(db_get "$nm" version)"
        if [ -n "$ver" ]; then
            ver_satisfies "$inst_ver" "$op" "$ver" || continue
        fi
        line="$(index_lookup "$nm")"; line="${line#*"$tab"}"
        if [ -n "$line" ]; then
            if [ -n "$ver" ]; then
                repo_ver="$(printf '%s' "$line" | cut -f2)"
                if ! ver_satisfies "$repo_ver" "$op" "$ver"; then
                    if [ -n "$work" ]; then
                        mkdir -p "$work/keep"
                        : > "$work/keep/$nm"
                    fi
                fi
            fi
            out="$line"; break
        else
            if [ -n "$work" ]; then
                mkdir -p "$work/keep"
                : > "$work/keep/$nm"
            fi
            out="${nm}${tab}${inst_ver}"; break
        fi
    done <<EOF
$(printf '%s' "$term" | tr '|' '\n')
EOF
    # Pass 2: resolve from repository index (or virtual providers).
    if [ -z "$out" ]; then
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
    fi
    [ -n "$out" ] && printf '%s\n' "$out"
}

# r_expand_lockstep_rdeps WORK -> keep installed packages with strict `(= old_ver)`
# dependencies on an upgraded package in lockstep when a newer version exists in index.
r_expand_lockstep_rdeps() {
    local work="$1" pass=0 added mf rpkg rdeps term depname locked_ver dentry dline new_dep_ver rentry rline r_repo_ver r_cur_ver tab=$'\t'
    [ -f "$work/order" ] || return 0
    while [ "$pass" -lt 16 ]; do
        pass=$((pass + 1))
        added=0
        for mf in "$PKG_DB"/*.meta; do
            [ -f "$mf" ] || continue
            rpkg="$(basename "$mf" .meta)"
            [ -f "$work/done/$rpkg" ] && continue
            [ -f "$work/keep/$rpkg" ] && continue
            rdeps="$(db_get "$rpkg" depends),$(db_get "$rpkg" pre_depends)"
            case "$rdeps" in
                *"(= "*) ;;
                *) continue ;;
            esac
            while IFS= read -r term; do
                term="$(printf '%s' "$term" | sed 's/^ *//; s/ *$//')"
                [ -n "$term" ] || continue
                case "$term" in
                    *"|"*) continue ;;
                    *"(= "*) ;;
                    *) continue ;;
                esac
                depname="$(printf '%s' "$term" | sed 's/(.*//; s/\[.*//; s/:.*//; s/[[:space:]]*$//')"
                locked_ver="$(printf '%s' "$term" | sed -n 's/.*(=[[:space:]]*\([^)[:space:]]*\)[[:space:]]*).*/\1/p')"
                [ -n "$depname" ] && [ -n "$locked_ver" ] || continue
                grep -qxF "$depname" "$work/order" 2>/dev/null || continue
                dentry="$(index_lookup "$depname")"; dline="${dentry#*"$tab"}"
                new_dep_ver="$(printf '%s' "$dline" | cut -f2)"
                [ -n "$new_dep_ver" ] && [ "$new_dep_ver" != "$locked_ver" ] || continue
                rentry="$(index_lookup "$rpkg")"; rline="${rentry#*"$tab"}"
                [ -n "$rline" ] || continue
                r_repo_ver="$(printf '%s' "$rline" | cut -f2)"
                r_cur_ver="$(db_get "$rpkg" version)"
                [ -n "$r_repo_ver" ] || continue
                if [ -n "$r_cur_ver" ] && ! deb_gt "$r_repo_ver" "$r_cur_ver"; then
                    continue
                fi
                mkdir -p "$work/upgrade"
                : > "$work/upgrade/$rpkg"
                if ! r_visit "$rpkg" "$work" 0; then
                    return 1
                fi
                added=1
                break
            done <<EOF
$(printf '%s' "$rdeps" | tr ',' '\n')
EOF
        done
        [ "$added" -eq 0 ] && break
    done
    return 0
}

# resolve [--upgrade] NAME... -> complete install order, dependencies first.
# Fails closed for invalid names, unresolved dependencies, and cycles; no
# partial order leaks. Outdated installed dependencies in the closure are
# upgraded to match the repository snapshot, and strict `(= ver)` reverse-deps
# are upgraded in lockstep. With --upgrade, already-installed targets are
# unconditionally re-visited so newly introduced dependencies are resolved.
resolve() {
    local upgrade_mode=0
    if [ "${1:-}" = "--upgrade" ]; then
        upgrade_mode=1
        shift
    fi
    local work="$PKG_ROOT/tmp/resolve.$$" name entry line provider rootname repo_ver cur_ver failed=0 tab=$'\t'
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
        entry="$(index_lookup "$name")"
        if [ -z "$entry" ]; then
            provider="$(index_provider "$name")"
            if [ -z "$provider" ]; then
                if [ "$upgrade_mode" -eq 0 ] && db_exists "$name"; then
                    continue
                fi
                warn "unknown package or provider: $name"
                failed=1; break
            fi
            line="${provider#*"$tab"}"; rootname="$(printf '%s' "$line" | cut -f1)"
            [ "$upgrade_mode" -eq 1 ] && : > "$work/upgrade/$rootname"
        else
            line="${entry#*"$tab"}"; rootname="$(printf '%s' "$line" | cut -f1)"
        fi
        if [ "$upgrade_mode" -eq 0 ] && db_exists "$rootname"; then
            repo_ver="$(printf '%s' "$line" | cut -f2)"
            cur_ver="$(db_get "$rootname" version)"
            if [ -n "$repo_ver" ] && { [ -z "$cur_ver" ] || deb_gt "$repo_ver" "$cur_ver"; }; then
                mkdir -p "$work/upgrade"
                : > "$work/upgrade/$rootname"
                if ! r_visit "$rootname" "$work" 0; then
                    failed=1; break
                fi
            else
                if ! r_visit "$rootname" "$work" 1; then
                    failed=1; break
                fi
            fi
        else
            if ! r_visit "$rootname" "$work" 0; then
                failed=1; break
            fi
        fi
    done
    if [ "$failed" -eq 0 ] && [ -f "$work/order" ]; then
        if ! r_expand_lockstep_rdeps "$work"; then
            failed=1
        fi
    fi
    if [ "$failed" -eq 0 ] && [ -f "$work/order" ]; then
        cat "$work/order"
    fi
    rm -rf "$work"
    [ "$failed" -eq 0 ]
}

r_visit() {
    local name="$1" work="$2" deps_only="${3:-0}" line repo_ver cur_ver deps term cand cname tab=$'\t'
    valid_package_name "$name" || { warn "invalid package name in index: $name"; return 1; }
    [ -f "$work/done/$name" ] && return 0
    [ -f "$work/keep/$name" ] && return 0
    [ -f "$work/doing/$name" ] && { warn "dependency cycle at: $name"; return 1; }
    line="$(index_lookup "$name")"; line="${line#*"$tab"}"
    if [ -z "$line" ]; then
        if [ "$deps_only" -eq 0 ] && [ ! -f "$work/upgrade/$name" ] && db_exists "$name"; then
            return 0
        fi
        warn "unknown package in dependency closure: $name"
        return 1
    fi
    if [ "$deps_only" -eq 0 ] && [ ! -f "$work/upgrade/$name" ] && db_exists "$name"; then
        repo_ver="$(printf '%s' "$line" | cut -f2)"
        cur_ver="$(db_get "$name" version)"
        if [ -z "$repo_ver" ]; then
            return 0
        fi
        if [ -n "$cur_ver" ] && ! deb_gt "$repo_ver" "$cur_ver"; then
            return 0
        fi
    fi
    mkdir -p "$work/done" "$work/doing"
    : > "$work/doing/$name"
    deps="$(printf '%s' "$line" | cut -f5),$(printf '%s' "$line" | cut -f6)"
    while IFS= read -r term; do
        term="$(printf '%s' "$term" | sed 's/^ *//; s/ *$//')"
        [ -n "$term" ] || continue
        cand="$(choose_dep "$term" "$work")"
        if [ -z "$cand" ]; then
            warn "cannot resolve dependency: $term (for $name)"
            rm -f "$work/doing/$name"
            return 1
        fi
        cname="$(printf '%s' "$cand" | cut -f1)"
        if ! r_visit "$cname" "$work" 0; then
            rm -f "$work/doing/$name"
            return 1
        fi
    done <<EOF
$(printf '%s' "$deps" | tr ',' '\n')
EOF
    rm -f "$work/doing/$name"
    : > "$work/done/$name"
    if [ "$deps_only" -eq 0 ]; then
        printf '%s\n' "$name" >> "$work/order"
    fi
}
