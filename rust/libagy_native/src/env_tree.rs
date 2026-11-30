use std::fs::{self, File};
use std::io::{Read, Write};
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::Path;
use std::process;

fn is_android_prefix_at(bytes: &[u8]) -> Option<usize> {
    if !bytes.starts_with(b"/data/") {
        return None;
    }
    let mut rest = &bytes[6..];
    let mut prefix_len = 6usize;
    if rest.starts_with(b"data/") {
        prefix_len += 5;
        rest = &rest[5..];
    } else if rest.starts_with(b"user/") {
        let after_user = &rest[5..];
        let digits = after_user.iter().take_while(|b| b.is_ascii_digit()).count();
        if digits > 0 && after_user.get(digits) == Some(&b'/') {
            prefix_len += 5 + digits + 1;
            rest = &after_user[digits + 1..];
        } else {
            return None;
        }
    } else {
        return None;
    }
    let pkg_len = rest
        .iter()
        .take_while(|&&b| b != b'/' && b != b'\n' && b != b'\r' && b != 0 && b != b' ' && b != b'\t' && b != b'"' && b != b'\'')
        .count();
    if pkg_len > 0 && rest[pkg_len..].starts_with(b"/files/usr") {
        Some(prefix_len + pkg_len + b"/files/usr".len())
    } else {
        None
    }
}

fn rewrite_prefixes_in_bytes(bytes: &[u8], target_prefix: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0usize;
    let mut changed = false;
    while i < bytes.len() {
        if let Some(full_len) = is_android_prefix_at(&bytes[i..]) {
            if &bytes[i..i + full_len] != target_prefix {
                changed = true;
            }
            out.extend_from_slice(target_prefix);
            i += full_len;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    if changed {
        Some(out)
    } else {
        None
    }
}

fn rewrite_env_shebang(bytes: &[u8], target_prefix: &[u8]) -> Option<Vec<u8>> {
    if !bytes.starts_with(b"#!") {
        return None;
    }
    let line_end = bytes.iter().position(|&b| b == b'\n').unwrap_or(bytes.len());
    let first_line = &bytes[2..line_end];
    let ws = first_line
        .iter()
        .position(|&b| b != b' ' && b != b'\t')
        .unwrap_or(first_line.len());
    let after_ws = &first_line[ws..];
    if !after_ws.starts_with(b"/usr/bin/env") {
        return None;
    }
    let after_env = &after_ws[b"/usr/bin/env".len()..];
    if after_env.is_empty() || (after_env[0] != b' ' && after_env[0] != b'\t') {
        return None;
    }
    let prog_start = after_env
        .iter()
        .position(|&b| b != b' ' && b != b'\t')
        .unwrap_or(after_env.len());
    if prog_start >= after_env.len() {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() + target_prefix.len());
    out.extend_from_slice(b"#!");
    out.extend_from_slice(target_prefix);
    out.extend_from_slice(b"/bin/");
    out.extend_from_slice(&after_env[prog_start..]);
    out.extend_from_slice(&bytes[line_end..]);
    Some(out)
}

pub fn prepare_env_tree(root: &Path, target_prefix: &str) -> i32 {
    let mut fixed_count = 0i32;
    let script_roots = ["bin", "etc", "lib", "libexec", "share", "include", "var"];
    let target_bytes = target_prefix.as_bytes();

    fn walk(dir: &Path, in_script_dir: bool, target_prefix: &str, target_bytes: &[u8], count: &mut i32) {
        let Ok(entries) = fs::read_dir(dir) else {
            return;
        };
        for entry in entries.flatten() {
            let p = entry.path();
            let Ok(meta) = fs::symlink_metadata(&p) else {
                continue;
            };
            if meta.file_type().is_symlink() {
                if let Ok(link_target) = fs::read_link(&p) {
                    let tstr = link_target.to_string_lossy();
                    let tbytes = tstr.as_bytes();
                    if let Some(plen) = is_android_prefix_at(tbytes) {
                        let suffix = &tstr[plen..];
                        if suffix.is_empty() || suffix.starts_with('/') {
                            let new_target = format!("{}{}", target_prefix, suffix);
                            if new_target != tstr.as_ref() {
                                let tmp = p.with_file_name(format!(
                                    "{}.agy-link-{}",
                                    p.file_name().and_then(|n| n.to_str()).unwrap_or("lnk"),
                                    process::id()
                                ));
                                if symlink(&new_target, &tmp).is_ok() {
                                    if fs::rename(&tmp, &p).is_ok() {
                                        *count += 1;
                                    } else {
                                        let _ = fs::remove_file(&tmp);
                                    }
                                }
                            }
                        }
                    }
                }
            } else if meta.is_dir() {
                walk(&p, in_script_dir, target_prefix, target_bytes, count);
            } else if in_script_dir && meta.is_file() {
                let Ok(mut f) = File::open(&p) else {
                    continue;
                };
                let mut buf = Vec::new();
                if f.read_to_end(&mut buf).is_err() || buf.is_empty() {
                    continue;
                }
                let check_len = buf.len().min(8192);
                if buf[..check_len].contains(&0) {
                    continue;
                }
                let mut changed = false;
                if let Some(next) = rewrite_env_shebang(&buf, target_bytes) {
                    buf = next;
                    changed = true;
                }
                if let Some(next) = rewrite_prefixes_in_bytes(&buf, target_bytes) {
                    buf = next;
                    changed = true;
                }
                if changed {
                    let tmp = p.with_file_name(format!(
                        "{}.agyfix.{}",
                        p.file_name().and_then(|n| n.to_str()).unwrap_or("tmp"),
                        process::id()
                    ));
                    if let Ok(mut out) = File::create(&tmp) {
                        if out.write_all(&buf).is_ok() {
                            let mode = meta.permissions().mode();
                            let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(mode));
                            if fs::rename(&tmp, &p).is_ok() {
                                *count += 1;
                            } else {
                                let _ = fs::remove_file(&tmp);
                            }
                        } else {
                            let _ = fs::remove_file(&tmp);
                        }
                    }
                }
            }
        }
    }

    let Ok(top_entries) = fs::read_dir(root) else {
        return 0;
    };
    for entry in top_entries.flatten() {
        let p = entry.path();
        let Ok(meta) = fs::symlink_metadata(&p) else {
            continue;
        };
        if meta.file_type().is_symlink() {
            if let Ok(link_target) = fs::read_link(&p) {
                let tstr = link_target.to_string_lossy();
                if let Some(plen) = is_android_prefix_at(tstr.as_bytes()) {
                    let suffix = &tstr[plen..];
                    if suffix.is_empty() || suffix.starts_with('/') {
                        let new_target = format!("{}{}", target_prefix, suffix);
                        if new_target != tstr.as_ref() {
                            let tmp = p.with_file_name(format!(".agy-link-{}", process::id()));
                            if symlink(&new_target, &tmp).is_ok() {
                                if fs::rename(&tmp, &p).is_ok() {
                                    fixed_count += 1;
                                } else {
                                    let _ = fs::remove_file(&tmp);
                                }
                            }
                        }
                    }
                }
            }
        } else if meta.is_dir() {
            let is_script = p
                .file_name()
                .and_then(|n| n.to_str())
                .map(|n| script_roots.contains(&n))
                .unwrap_or(false);
            walk(&p, is_script, target_prefix, target_bytes, &mut fixed_count);
        }
    }
    fixed_count
}
