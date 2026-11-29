use std::ffi::{CStr, CString};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::os::raw::{c_char, c_int, c_void};
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::Path;
use std::process;

// Minimal JNI ABI definitions (ARM64 LP64).
type JniEnv = *mut *const JniNativeInterface;
type JClass = *mut c_void;
type JString = *mut c_void;
type JInt = i32;
type JBoolean = u8;

#[repr(C)]
pub struct JniNativeInterface {
    reserved0: *const c_void,
    reserved1: *const c_void,
    reserved2: *const c_void,
    reserved3: *const c_void,
    _pad: [*const c_void; 163],
    // Index 167: NewStringUTF
    new_string_utf: unsafe extern "C" fn(env: JniEnv, utf: *const c_char) -> JString,
    _pad2: *const c_void,
    // Index 169: GetStringUTFChars
    get_string_utf_chars:
        unsafe extern "C" fn(env: JniEnv, str: JString, is_copy: *mut JBoolean) -> *const c_char,
    // Index 170: ReleaseStringUTFChars
    release_string_utf_chars: unsafe extern "C" fn(env: JniEnv, str: JString, utf: *const c_char),
}

extern "C" {
    fn kill(pid: c_int, sig: c_int) -> c_int;
}

unsafe fn jstring_to_string(env: JniEnv, s: JString) -> Option<String> {
    if env.is_null() || (*env).is_null() || s.is_null() {
        return None;
    }
    let get_chars = (**env).get_string_utf_chars;
    let release_chars = (**env).release_string_utf_chars;
    let ptr = get_chars(env, s, std::ptr::null_mut());
    if ptr.is_null() {
        return None;
    }
    let out = CStr::from_ptr(ptr).to_string_lossy().into_owned();
    release_chars(env, s, ptr);
    Some(out)
}

unsafe fn string_to_jstring(env: JniEnv, s: &str) -> JString {
    if env.is_null() || (*env).is_null() {
        return std::ptr::null_mut();
    }
    let Ok(cstr) = CString::new(s) else {
        return std::ptr::null_mut();
    };
    let new_utf = (**env).new_string_utf;
    new_utf(env, cstr.as_ptr())
}

// ---------------------------------------------------------------------------
// Pure-Rust streaming SHA-256
// ---------------------------------------------------------------------------
struct Sha256 {
    state: [u32; 8],
    bitlen: u64,
    buffer: [u8; 64],
    buflen: usize,
}

const K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

impl Sha256 {
    fn new() -> Self {
        Self {
            state: [
                0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
            ],
            bitlen: 0,
            buffer: [0u8; 64],
            buflen: 0,
        }
    }

    fn transform(&mut self, block: &[u8; 64]) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            let j = i * 4;
            w[i] = u32::from_be_bytes([block[j], block[j + 1], block[j + 2], block[j + 3]]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }

        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = self.state;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = h
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);

            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }

        self.state[0] = self.state[0].wrapping_add(a);
        self.state[1] = self.state[1].wrapping_add(b);
        self.state[2] = self.state[2].wrapping_add(c);
        self.state[3] = self.state[3].wrapping_add(d);
        self.state[4] = self.state[4].wrapping_add(e);
        self.state[5] = self.state[5].wrapping_add(f);
        self.state[6] = self.state[6].wrapping_add(g);
        self.state[7] = self.state[7].wrapping_add(h);
    }

    fn update(&mut self, data: &[u8]) {
        for &byte in data {
            self.buffer[self.buflen] = byte;
            self.buflen += 1;
            if self.buflen == 64 {
                let block = self.buffer;
                self.transform(&block);
                self.bitlen = self.bitlen.wrapping_add(512);
                self.buflen = 0;
            }
        }
    }

    fn finalize(mut self) -> String {
        let mut i = self.buflen;
        if self.buflen < 56 {
            self.buffer[i] = 0x80;
            i += 1;
            while i < 56 {
                self.buffer[i] = 0;
                i += 1;
            }
        } else {
            self.buffer[i] = 0x80;
            i += 1;
            while i < 64 {
                self.buffer[i] = 0;
                i += 1;
            }
            let block = self.buffer;
            self.transform(&block);
            self.buffer[..56].fill(0);
        }

        self.bitlen = self.bitlen.wrapping_add((self.buflen as u64) * 8);
        self.buffer[56..64].copy_from_slice(&self.bitlen.to_be_bytes());
        let block = self.buffer;
        self.transform(&block);

        let mut hex = String::with_capacity(64);
        for word in self.state {
            use std::fmt::Write as _;
            let _ = write!(hex, "{:08x}", word);
        }
        hex
    }
}

pub fn sha256_file(path: &Path) -> Option<String> {
    let mut file = File::open(path).ok()?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 128 * 1024];
    loop {
        let n = file.read(&mut buf).ok()?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Some(hasher.finalize())
}

// ---------------------------------------------------------------------------
// Native orphan language_server process cleanup
// ---------------------------------------------------------------------------
fn kill_orphan_cores(my_pid: i32) -> bool {
    let Ok(entries) = fs::read_dir("/proc") else {
        return false;
    };
    let mut killed = false;
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name_str) = name.to_str() else {
            continue;
        };
        let Ok(pid) = name_str.parse::<i32>() else {
            continue;
        };
        if pid <= 0 || pid == my_pid {
            continue;
        }
        let cmdline_path = entry.path().join("cmdline");
        let Ok(mut f) = File::open(&cmdline_path) else {
            continue;
        };
        let mut buf = [0u8; 512];
        let Ok(n) = f.read(&mut buf) else {
            continue;
        };
        if n > 0 {
            let cmd = String::from_utf8_lossy(&buf[..n]);
            if cmd.contains("language_server") || cmd.contains("liblanguage_server") {
                unsafe {
                    if kill(pid, 9) == 0 {
                        killed = true;
                    }
                }
            }
        }
    }
    killed
}

// ---------------------------------------------------------------------------
// Single-pass env tree preparer (symlinks + shebangs + prefixes)
// ---------------------------------------------------------------------------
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

fn prepare_env_tree(root: &Path, target_prefix: &str) -> i32 {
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

// ---------------------------------------------------------------------------
// JNI Entrypoints
// ---------------------------------------------------------------------------
#[no_mangle]
pub unsafe extern "C" fn Java_com_agy_nativebridge_AgyNative_nativeSha256File(
    env: JniEnv,
    _class: JClass,
    path: JString,
) -> JString {
    let Some(path_str) = jstring_to_string(env, path) else {
        return std::ptr::null_mut();
    };
    match sha256_file(Path::new(&path_str)) {
        Some(hex) => string_to_jstring(env, &hex),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_agy_nativebridge_AgyNative_nativeKillOrphanCores(
    _env: JniEnv,
    _class: JClass,
    my_pid: JInt,
) -> JBoolean {
    if kill_orphan_cores(my_pid) { 1 } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_agy_nativebridge_AgyNative_nativePrepareEnvTree(
    env: JniEnv,
    _class: JClass,
    root_dir: JString,
    target_prefix: JString,
) -> JInt {
    let Some(root_str) = jstring_to_string(env, root_dir) else {
        return -1;
    };
    let Some(prefix_str) = jstring_to_string(env, target_prefix) else {
        return -1;
    };
    prepare_env_tree(Path::new(&root_str), &prefix_str)
}

#[cfg(test)]
mod tests {
    use super::Sha256;

    #[test]
    fn sha256_known_vectors() {
        let h1 = Sha256::new();
        assert_eq!(
            h1.finalize(),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        let mut h2 = Sha256::new();
        h2.update(b"abc");
        assert_eq!(
            h2.finalize(),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }
}
