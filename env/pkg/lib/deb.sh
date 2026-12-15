#!/data/data/com.agy/files/usr/bin/bash
# deb.sh -- read .deb (ar archive) + extract members. No `ar` dependency.
# Uses dd/tail/head for ar, tar for payloads, and xz/gzip/zstd/bzip2 by suffix.

# ar_members FILE -> member names
ar_members() {
    local file="$1" off=8 hdr name size data
    while :; do
        hdr="$(dd if="$file" bs=1 skip="$off" count=60 2>/dev/null)"
        [ "${#hdr}" -ge 58 ] || break
        name="$(printf '%s' "$hdr" | cut -c1-16 | sed 's/[[:space:]]*$//; s:/$::')"
        size="$(printf '%s' "$hdr" | cut -c49-58 | sed 's/ //g')"
        [ -n "$name" ] && [ -n "$size" ] || break
        printf '%s\n' "$name"
        data=$((off + 60))
        off=$((data + size + (size % 2)))
    done
}

# ar_member FILE NAME -> raw member bytes on stdout
ar_member() {
    local file="$1" want="$2" off=8 hdr name size data
    while :; do
        hdr="$(dd if="$file" bs=1 skip="$off" count=60 2>/dev/null)"
        [ "${#hdr}" -ge 58 ] || return 1
        name="$(printf '%s' "$hdr" | cut -c1-16 | sed 's/[[:space:]]*$//; s:/$::')"
        size="$(printf '%s' "$hdr" | cut -c49-58 | sed 's/ //g')"
        [ -n "$size" ] || return 1
        data=$((off + 60))
        if [ "$name" = "$want" ]; then
            tail -c +$((data + 1)) "$file" | head -c "$size"
            return 0
        fi
        off=$((data + size + (size % 2)))
    done
}

deb_decode() { # NAME  (reads stdin)
    case "$1" in
        *.xz)  xz -dc ;;
        *.gz)  gzip -dc ;;
        *.zst) zstd -dc ;;
        *.bz2) bzip2 -dc ;;
        *)     cat ;;
    esac
}

deb_member_name() { # FILE control|data
    ar_members "$1" | grep -E "^$2\.tar\." | head -n 1
}

deb_field() { # FILE FIELD -> value (authoritative control)
    local f="$1" field="$2" m control_path val
    m="$(deb_member_name "$f" control)"
    [ -n "$m" ] || return 1
    control_path="$(ar_member "$f" "$m" | deb_decode "$m" | tar -tf - 2>/dev/null \
        | awk '$0 == "./control" || $0 == "control" { print; exit }')"
    [ -n "$control_path" ] || return 1
    val="$(ar_member "$f" "$m" | deb_decode "$m" \
        | tar -xOf - "$control_path" 2>/dev/null \
        | awk -v k="$field" 'index($0, k":") == 1 { sub(/^[^:]*: /, ""); print; exit }')"
    printf '%s\n' "$val"
}

deb_validate_tar_stream() { # reads raw tar on stdin -- fail closed on unsafe entries
    (
        set -o pipefail
        LC_ALL=C tar --numeric-owner -tvf - 2>/dev/null | awk -v prefix="${PREFIX:-}" '
            function normalize_abs(p,    m, tp, i, d, st, out) {
                m = split(p, tp, "/")
                d = 0
                for (i = 1; i <= m; i++) {
                    if (tp[i] == "" || tp[i] == ".") continue
                    if (tp[i] == "..") {
                        d--
                        if (d < 0) return ""
                    } else {
                        d++
                        st[d] = tp[i]
                    }
                }
                if (d == 0) return "/"
                out = ""
                for (i = 1; i <= d; i++) out = out "/" st[i]
                return out
            }
            function parse_prefix_path(raw, out,    p, n, i, rel) {
                if (raw == "" || substr(raw, 1, 1) == "/" || index(raw, "\\") > 0) return 0
                if (raw == "." || raw == "./") {
                    out["root"] = 1
                    out["n"] = 0
                    out["rel"] = ""
                    return 1
                }
                if (substr(raw, 1, 2) != "./") return 0
                p = substr(raw, 3)
                if (substr(p, length(p), 1) == "/") p = substr(p, 1, length(p) - 1)
                if (p == "") return 0
                n = split(p, out, "/")
                for (i = 1; i <= n; i++) {
                    if (out[i] == "" || out[i] == "." || out[i] == "..") return 0
                }
                if (out[1] != "data") return 0
                if (n >= 2 && out[2] != "data") return 0
                if (n >= 3) {
                    if (out[3] !~ /^[A-Za-z0-9][A-Za-z0-9+._-]*$/) return 0
                    if (app_id == "") app_id = out[3]
                    else if (out[3] != app_id) return 0
                }
                if (n >= 4 && out[4] != "files") return 0
                if (n >= 5 && out[5] != "usr") return 0
                rel = ""
                for (i = 6; i <= n; i++) rel = (rel == "") ? out[i] : (rel "/" out[i])
                out["root"] = 0
                out["n"] = n
                out["rel"] = rel
                return 1
            }
            function check_ancestors(parts, n,    i, anc) {
                anc = ""
                for (i = 6; i < n; i++) {
                    anc = (anc == "") ? parts[i] : (anc "/" parts[i])
                    if (anc in symlinks) return 0
                    dirs_used[anc] = 1
                }
                return 1
            }
            BEGIN {
                norm_prefix = (prefix != "") ? normalize_abs(prefix) : ""
                if (norm_prefix == "/") norm_prefix = ""
            }
            {
                entries++
                ftype = substr($0, 1, 1)
                # Allow only regular files, directories, symlinks, and validated hardlinks.
                # Reject device nodes (b/c), FIFOs (p), sockets (s), and unknown types.
                if (ftype != "-" && ftype != "d" && ftype != "l" && ftype != "h") {
                    bad = 1; next
                }
                if (!match($0, /^[-dlh][^ \t]+[ \t]+[^ \t]+[ \t]+[0-9]+[ \t]+[0-9-]+ [0-9:]+ /)) {
                    bad = 1; next
                }
                rest = substr($0, RLENGTH + 1)

                if (ftype == "l") {
                    idx = index(rest, " -> ")
                    if (idx <= 1 || index(substr(rest, idx + 4), " -> ") > 0) {
                        bad = 1; next
                    }
                    name = substr(rest, 1, idx - 1)
                    target = substr(rest, idx + 4)
                    delete pinfo
                    if (!parse_prefix_path(name, pinfo) || pinfo["n"] < 6) {
                        bad = 1; next
                    }
                    rel = pinfo["rel"]
                    if (!check_ancestors(pinfo, pinfo["n"])) {
                        bad = 1; next
                    }
                    if ((rel in dirs_used) || (rel in symlinks) || (rel in regfiles)) {
                        bad = 1; next
                    }
                    if (target == "" || index(target, "\\") > 0) {
                        bad = 1; next
                    }
                    if (substr(target, 1, 1) == "/") {
                        m = split(target, tp, "/")
                        esc = 0
                        for (i = 1; i <= m; i++) {
                            if (tp[i] == "..") { esc = 1; break }
                        }
                        if (esc) { bad = 1; next }
                        norm = normalize_abs(target)
                        allowed_app = "/data/" "data/" app_id "/files/" "usr/"
                        ok_abs = 0
                        if (norm != "" && index(norm, allowed_app) == 1 && length(norm) > length(allowed_app)) {
                            ok_abs = 1
                        }
                        if (norm != "" && norm_prefix != "" && index(norm, norm_prefix "/") == 1 && length(norm) > length(norm_prefix) + 1) {
                            ok_abs = 1
                        }
                        if (!ok_abs) { bad = 1; next }
                    } else {
                        d = pinfo["n"] - 6
                        m = split(target, tp, "/")
                        esc = 0
                        descended = 0
                        for (i = 1; i <= m; i++) {
                            if (tp[i] == "" || tp[i] == ".") continue
                            if (tp[i] == "..") {
                                if (descended) { esc = 1; break }
                                d--
                                if (d < 0) { esc = 1; break }
                            } else {
                                descended = 1
                                d++
                            }
                        }
                        if (esc || d <= 0) { bad = 1; next }
                    }
                    symlinks[rel] = 1
                    next
                }

                if (ftype == "h") {
                    idx = index(rest, " link to ")
                    if (idx <= 1 || index(substr(rest, idx + 9), " link to ") > 0) {
                        bad = 1; next
                    }
                    name = substr(rest, 1, idx - 1)
                    target = substr(rest, idx + 9)
                    delete pinfo; delete tinfo
                    if (!parse_prefix_path(name, pinfo) || pinfo["n"] < 6) {
                        bad = 1; next
                    }
                    if (!parse_prefix_path(target, tinfo) || tinfo["n"] < 6) {
                        bad = 1; next
                    }
                    rel = pinfo["rel"]
                    trel = tinfo["rel"]
                    if (!check_ancestors(pinfo, pinfo["n"]) || !check_ancestors(tinfo, tinfo["n"])) {
                        bad = 1; next
                    }
                    if ((rel in symlinks) || (rel in dirs_used) || !(trel in regfiles)) {
                        bad = 1; next
                    }
                    regfiles[rel] = 1
                    next
                }

                delete pinfo
                if (!parse_prefix_path(rest, pinfo)) {
                    bad = 1; next
                }
                if (pinfo["root"] || pinfo["n"] <= 5) {
                    if (ftype != "d") bad = 1
                    next
                }
                rel = pinfo["rel"]
                if (!check_ancestors(pinfo, pinfo["n"])) {
                    bad = 1; next
                }
                if (rel in symlinks) {
                    bad = 1; next
                }
                if (ftype == "-") {
                    if (rel in dirs_used) { bad = 1; next }
                    regfiles[rel] = 1
                } else if (ftype == "d") {
                    dirs_used[rel] = 1
                }
            }
            END { if (bad || entries == 0) exit 1 }
        '
    )
}

deb_validate_data() { # FILE -- reject unsafe/escaping/special archive entries
    local m
    m="$(deb_member_name "$1" data)"
    [ -n "$m" ] || return 1
    (
        set -o pipefail
        ar_member "$1" "$m" | deb_decode "$m" | deb_validate_tar_stream
    )
}

deb_extract_data() { # FILE DEST [STRIP]
    local m strip="${3:-${PKG_DEB_STRIP:-6}}"
    deb_validate_data "$1" || return 1
    m="$(deb_member_name "$1" data)"
    [ -n "$m" ] || return 1
    ar_member "$1" "$m" | deb_decode "$m" | tar -x --strip-components="$strip" -C "$2" 2>/dev/null
}

deb_files() { # FILE -> relative paths under the stripped data prefix
    local m strip="${PKG_DEB_STRIP:-6}"
    deb_validate_data "$1" || return 1
    m="$(deb_member_name "$1" data)"
    [ -n "$m" ] || return 1
    # Strip the leading N path components by position instead of matching a
    # hardcoded prefix string. The data prefix is the foreign (Termux) prefix
    # but has the same depth as ours, and the rewrite pass repoints every
    # occurrence of the foreign prefix -- including this file -- so matching a
    # literal here would break after installation.
    ar_member "$1" "$m" | deb_decode "$m" \
        | tar -t 2>/dev/null \
        | awk -v s="$strip" -F/ '{
              n = NF
              if (n > 0 && $n == "") n--
              if (n <= s) next
              out = ""
              for (i = s + 1; i <= n; i++) out = out (i > s + 1 ? "/" : "") $i
              print out
          }' \
        | grep -v '^$' | sort -u
}
