use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::Path;
use std::process;

const MAX_TEXT_FILE_BYTES: u64 = 16 * 1024 * 1024; // 16 MiB
const BINARY_PROBE_BYTES: usize = 8192;

fn read_text_from_reader<R: Read>(mut reader: R, meta_len: u64) -> Option<Vec<u8>> {
    if meta_len == 0 || meta_len > MAX_TEXT_FILE_BYTES {
        return None;
    }
    let mut probe = [0u8; BINARY_PROBE_BYTES];
    let mut probe_len = 0usize;
    while probe_len < BINARY_PROBE_BYTES {
        match reader.read(&mut probe[probe_len..]) {
            Ok(0) => break,
            Ok(n) => probe_len += n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return None,
        }
    }
    if probe_len == 0 || probe[..probe_len].contains(&0) {
        return None;
    }
    let cap = (meta_len as usize)
        .min(MAX_TEXT_FILE_BYTES as usize)
        .max(probe_len);
    let mut buf = Vec::with_capacity(cap);
    buf.extend_from_slice(&probe[..probe_len]);
    if probe_len == BINARY_PROBE_BYTES {
        let remaining_limit = (MAX_TEXT_FILE_BYTES as usize)
            .saturating_sub(probe_len)
            .saturating_add(1);
        if reader
            .take(remaining_limit as u64)
            .read_to_end(&mut buf)
            .is_err()
        {
            return None;
        }
        if buf.len() as u64 > MAX_TEXT_FILE_BYTES {
            return None;
        }
    }
    Some(buf)
}

fn read_text_file_bounded(path: &Path, meta_len: u64) -> Option<Vec<u8>> {
    if meta_len == 0 || meta_len > MAX_TEXT_FILE_BYTES {
        return None;
    }
    let f = File::open(path).ok()?;
    read_text_from_reader(f, meta_len)
}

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
    let tail = &after_env[prog_start..];
    let first_tok_end = tail
        .iter()
        .position(|&b| b == b' ' || b == b'\t' || b == b'\r')
        .unwrap_or(tail.len());
    let first_tok = &tail[..first_tok_end];
    let preserve_env = first_tok.starts_with(b"-")
        || first_tok.contains(&b'=')
        || first_tok.starts_with(b"/");
    let mut out = Vec::with_capacity(bytes.len() + target_prefix.len() + 8);
    out.extend_from_slice(b"#!");
    out.extend_from_slice(target_prefix);
    if preserve_env {
        out.extend_from_slice(b"/bin/env ");
    } else {
        out.extend_from_slice(b"/bin/");
    }
    out.extend_from_slice(tail);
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
                let Some(mut buf) = read_text_file_bounded(&p, meta.len()) else {
                    continue;
                };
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;
    use std::rc::Rc;

    struct CountingReader<'a> {
        data: &'a [u8],
        pos: usize,
        bytes_read: Rc<Cell<usize>>,
    }

    impl<'a> Read for CountingReader<'a> {
        fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
            let rem = self.data.len().saturating_sub(self.pos);
            let n = rem.min(out.len());
            out[..n].copy_from_slice(&self.data[self.pos..self.pos + n]);
            self.pos += n;
            self.bytes_read.set(self.bytes_read.get() + n);
            Ok(n)
        }
    }

    #[test]
    fn skips_oversized_and_binary_files_without_full_read() {
        // Oversized (> 16 MiB) must be rejected before reading a single byte.
        let large_count = Rc::new(Cell::new(0usize));
        let large_reader = CountingReader {
            data: b"#!/data/data/com.termux/files/usr/bin/sh\n",
            pos: 0,
            bytes_read: Rc::clone(&large_count),
        };
        assert!(read_text_from_reader(large_reader, MAX_TEXT_FILE_BYTES + 1).is_none());
        assert_eq!(large_count.get(), 0, "oversized file should not be read");

        // Large binary ELF (256 KiB) must be rejected after reading <= 8 KiB probe.
        let mut bin_payload = vec![b'A'; 256 * 1024];
        bin_payload[0..8].copy_from_slice(b"\x7fELF\x02\x01\x01\x00");
        let bin_count = Rc::new(Cell::new(0usize));
        let bin_reader = CountingReader {
            data: &bin_payload,
            pos: 0,
            bytes_read: Rc::clone(&bin_count),
        };
        assert!(read_text_from_reader(bin_reader, bin_payload.len() as u64).is_none());
        assert!(
            bin_count.get() <= BINARY_PROBE_BYTES,
            "binary probe read {} bytes (limit {})",
            bin_count.get(),
            BINARY_PROBE_BYTES
        );

        // Regular multi-chunk text file (> 8 KiB) must be read completely.
        let text_payload = vec![b'x'; 20 * 1024];
        let text_count = Rc::new(Cell::new(0usize));
        let text_reader = CountingReader {
            data: &text_payload,
            pos: 0,
            bytes_read: Rc::clone(&text_count),
        };
        let out = read_text_from_reader(text_reader, text_payload.len() as u64).unwrap();
        assert_eq!(out.len(), text_payload.len());
        assert_eq!(text_count.get(), text_payload.len());
    }

    #[test]
    fn prepare_env_tree_rewrites_text_and_skips_binary_and_oversized() {
        let root = std::env::temp_dir().join(format!("agy_env_tree_test_{}", process::id()));
        let _ = fs::remove_dir_all(&root);
        let bin_dir = root.join("bin");
        fs::create_dir_all(&bin_dir).unwrap();

        let script = bin_dir.join("hello.sh");
        fs::write(&script, b"#!/data/data/com.termux/files/usr/bin/bash\necho ok\n").unwrap();

        let elf = bin_dir.join("tool.elf");
        let mut elf_bytes = b"\x7fELF\x02\x01\x01\x00/data/data/com.termux/files/usr/bin/bash".to_vec();
        elf_bytes.resize(32 * 1024, b'Z');
        fs::write(&elf, &elf_bytes).unwrap();

        let huge = bin_dir.join("huge.txt");
        {
            let mut f = File::create(&huge).unwrap();
            f.write_all(b"/data/data/com.termux/files/usr/bin/bash\n").unwrap();
            f.set_len(MAX_TEXT_FILE_BYTES + 4096).unwrap();
        }

        let fixed = prepare_env_tree(&root, "/data/user/0/com.agy/files/usr");
        assert_eq!(fixed, 1);
        assert_eq!(
            fs::read_to_string(&script).unwrap(),
            "#!/data/user/0/com.agy/files/usr/bin/bash\necho ok\n"
        );
        assert_eq!(fs::read(&elf).unwrap(), elf_bytes);
        let mut huge_head = [0u8; 41];
        File::open(&huge).unwrap().read_exact(&mut huge_head).unwrap();
        assert_eq!(&huge_head, b"/data/data/com.termux/files/usr/bin/bash\n");

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn rewrite_env_shebang_preserves_env_flags() {
        let target = b"/data/user/0/com.agy/files/usr";
        assert_eq!(
            String::from_utf8_lossy(
                &rewrite_env_shebang(b"#!/usr/bin/env -S python3 -u\n", target).unwrap()
            ),
            "#!/data/user/0/com.agy/files/usr/bin/env -S python3 -u\n"
        );
        assert_eq!(
            String::from_utf8_lossy(
                &rewrite_env_shebang(b"#!/usr/bin/env bash\n", target).unwrap()
            ),
            "#!/data/user/0/com.agy/files/usr/bin/bash\n"
        );
    }
}
