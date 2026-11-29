use std::env;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process;

fn resolve_prefix() -> PathBuf {
    if let Ok(p) = env::var("PREFIX") {
        if !p.is_empty() {
            return PathBuf::from(p);
        }
    }
    if let Ok(exe) = env::current_exe() {
        if let Some(bin_dir) = exe.parent() {
            if let Some(prefix) = bin_dir.parent() {
                return prefix.to_path_buf();
            }
        }
    }
    PathBuf::from("/data/user/0/com.agy/files/usr")
}

fn is_text_bytes(bytes: &[u8]) -> bool {
    let check_len = bytes.len().min(8192);
    !bytes[..check_len].contains(&0)
}

/// Replaces `/data/(data|user/<digits>)/<pkg>/files/usr` with `new_prefix`.
fn rewrite_android_prefixes(bytes: &[u8], new_prefix: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    let mut changed = false;

    while i < bytes.len() {
        if bytes[i..].starts_with(b"/data/") {
            let mut rest = &bytes[i + 6..];
            let mut prefix_len = 6usize;

            let matched_scope = if rest.starts_with(b"data/") {
                prefix_len += 5;
                rest = &rest[5..];
                true
            } else if rest.starts_with(b"user/") {
                let after_user = &rest[5..];
                let digits = after_user
                    .iter()
                    .take_while(|b| b.is_ascii_digit())
                    .count();
                if digits > 0 && after_user.get(digits) == Some(&b'/') {
                    prefix_len += 5 + digits + 1;
                    rest = &after_user[digits + 1..];
                    true
                } else {
                    false
                }
            } else {
                false
            };

            if matched_scope {
                let pkg_len = rest.iter().take_while(|&&b| b != b'/' && b != b'\n' && b != b'\r' && b != 0 && b != b' ' && b != b'\t' && b != b'"' && b != b'\'').count();
                if pkg_len > 0 && rest[pkg_len..].starts_with(b"/files/usr") {
                    let full_len = prefix_len + pkg_len + b"/files/usr".len();
                    let found = &bytes[i..i + full_len];
                    if found != new_prefix {
                        changed = true;
                    }
                    out.extend_from_slice(new_prefix);
                    i += full_len;
                    continue;
                }
            }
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

/// Rewrites line 1 `#! */usr/bin/env <prog>` -> `#!<new_prefix>/bin/<prog>`.
fn rewrite_env_shebang(bytes: &[u8], new_prefix: &[u8]) -> Option<Vec<u8>> {
    if !bytes.starts_with(b"#!") {
        return None;
    }
    let line_end = bytes.iter().position(|&b| b == b'\n').unwrap_or(bytes.len());
    let first_line = &bytes[2..line_end];
    let trimmed = first_line
        .iter()
        .position(|&b| b != b' ' && b != b'\t')
        .unwrap_or(first_line.len());
    let after_ws = &first_line[trimmed..];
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
    let tail = &after_env[prog_start..];
    let mut out = Vec::with_capacity(bytes.len() + new_prefix.len());
    out.extend_from_slice(b"#!");
    out.extend_from_slice(new_prefix);
    out.extend_from_slice(b"/bin/");
    out.extend_from_slice(tail);
    out.extend_from_slice(&bytes[line_end..]);
    Some(out)
}

fn process_file(path: &Path, new_prefix: &[u8], count: &mut usize) {
    let Ok(meta) = fs::symlink_metadata(path) else {
        return;
    };
    if meta.file_type().is_symlink() || !meta.is_file() {
        return;
    }
    let Ok(mut f) = File::open(path) else {
        return;
    };
    let mut buf = Vec::new();
    if f.read_to_end(&mut buf).is_err() || buf.is_empty() {
        return;
    }
    if !is_text_bytes(&buf) {
        return;
    }

    let mut modified = false;
    let mut current = buf;

    if let Some(next) = rewrite_android_prefixes(&current, new_prefix) {
        current = next;
        modified = true;
    }
    if let Some(next) = rewrite_env_shebang(&current, new_prefix) {
        current = next;
        modified = true;
    }

    if !modified {
        return;
    }

    let tmp_name = format!(
        "{}.agyfix.{}",
        path.file_name().and_then(|n| n.to_str()).unwrap_or("tmp"),
        process::id()
    );
    let tmp_path = path.with_file_name(tmp_name);
    if let Ok(mut out) = File::create(&tmp_path) {
        if out.write_all(&current).is_ok() {
            let mode = meta.permissions().mode();
            let _ = fs::set_permissions(&tmp_path, fs::Permissions::from_mode(mode));
            if fs::rename(&tmp_path, path).is_ok() {
                *count += 1;
                return;
            }
        }
        let _ = fs::remove_file(&tmp_path);
    }
}

fn walk_dir(dir: &Path, new_prefix: &[u8], count: &mut usize) {
    let Ok(meta) = fs::symlink_metadata(dir) else {
        return;
    };
    if meta.file_type().is_symlink() {
        return;
    }
    if meta.is_file() {
        process_file(dir, new_prefix, count);
        return;
    }
    if !meta.is_dir() {
        return;
    }
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let p = entry.path();
        let Ok(m) = fs::symlink_metadata(&p) else {
            continue;
        };
        if m.file_type().is_symlink() {
            continue;
        }
        if m.is_dir() {
            walk_dir(&p, new_prefix, count);
        } else if m.is_file() {
            process_file(&p, new_prefix, count);
        }
    }
}

fn main() {
    let prefix = resolve_prefix();
    let prefix_str = prefix.to_string_lossy().into_owned();
    let args: Vec<String> = env::args().skip(1).collect();
    let targets: Vec<PathBuf> = if args.is_empty() {
        vec![prefix.clone()]
    } else {
        args.into_iter().map(PathBuf::from).collect()
    };

    let mut count = 0usize;
    for target in &targets {
        walk_dir(target, prefix_str.as_bytes(), &mut count);
    }
    println!("agy-fix-paths: rewrote {} file(s) -> {}", count, prefix_str);
}

#[cfg(test)]
mod tests {
    use super::{rewrite_android_prefixes, rewrite_env_shebang};

    #[test]
    fn rewrites_termux_prefixes() {
        let input = b"#!/data/data/com.termux/files/usr/bin/bash\nFOO=/data/user/0/com.agy.dev/files/usr/lib\n";
        let target = b"/data/user/0/com.agy/files/usr";
        let out = rewrite_android_prefixes(input, target).unwrap();
        assert_eq!(
            String::from_utf8_lossy(&out),
            "#!/data/user/0/com.agy/files/usr/bin/bash\nFOO=/data/user/0/com.agy/files/usr/lib\n"
        );
    }

    #[test]
    fn rewrites_env_shebang() {
        let input = b"#! /usr/bin/env python3 -u\nprint(1)\n";
        let target = b"/data/user/0/com.agy/files/usr";
        let out = rewrite_env_shebang(input, target).unwrap();
        assert_eq!(
            String::from_utf8_lossy(&out),
            "#!/data/user/0/com.agy/files/usr/bin/python3 -u\nprint(1)\n"
        );
    }
}
