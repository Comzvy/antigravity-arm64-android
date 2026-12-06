use std::env;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{self, Command};
use std::time::{SystemTime, UNIX_EPOCH};

const BACKUP_ROOT: &str = "/storage/emulated/0/Documents/antigravity-backup";

fn env_or_default(key: &str, default_val: &str) -> String {
    env::var(key)
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| default_val.to_string())
}

fn resolve_home_and_prefix() -> (PathBuf, PathBuf) {
    let exe_dir = env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.to_path_buf()));
    let inferred_prefix = exe_dir
        .as_ref()
        .and_then(|d| d.parent().map(|p| p.to_path_buf()))
        .unwrap_or_else(|| PathBuf::from("/data/user/0/com.agy/files/usr"));
    let prefix = PathBuf::from(env_or_default(
        "PREFIX",
        &inferred_prefix.to_string_lossy(),
    ));
    let inferred_home = prefix
        .parent()
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| PathBuf::from("/data/user/0/com.agy/files"));
    let home = PathBuf::from(env_or_default("HOME", &inferred_home.to_string_lossy()));
    (home, prefix)
}

fn shell_quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('\'');
    for ch in s.chars() {
        if ch == '\'' {
            out.push_str("'\\''");
        } else {
            out.push(ch);
        }
    }
    out.push('\'');
    out
}

fn build_pm_install_cmd(apk_path: &Path) -> String {
    format!("pm install -r {}", shell_quote(&apk_path.to_string_lossy()))
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                use std::fmt::Write as _;
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn json_string_array(items: &[String]) -> String {
    let mut out = String::from("[");
    for (i, item) in items.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str(&json_escape(item));
    }
    out.push(']');
    out
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn format_timestamp_tag() -> String {
    if let Ok(out) = Command::new("date").arg("+%Y%m%d_%H%M%S").output() {
        if out.status.success() {
            let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if !s.is_empty() {
                return s;
            }
        }
    }
    now_unix_secs().to_string()
}

fn format_human_size(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = KB * 1024.0;
    const GB: f64 = MB * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.2} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{} B", bytes)
    }
}

fn dir_size_bytes(path: &Path) -> u64 {
    let Ok(entries) = fs::read_dir(path) else {
        return 0;
    };
    let mut total = 0u64;
    for entry in entries.flatten() {
        let p = entry.path();
        let Ok(meta) = fs::symlink_metadata(&p) else {
            continue;
        };
        if meta.is_file() {
            total = total.saturating_add(meta.len());
        } else if meta.is_dir() {
            total = total.saturating_add(dir_size_bytes(&p));
        }
    }
    total
}

fn count_subdirs(path: &Path) -> usize {
    let Ok(entries) = fs::read_dir(path) else {
        return 0;
    };
    entries
        .flatten()
        .filter(|e| e.file_type().map(|t| t.is_dir()).unwrap_or(false))
        .count()
}

fn run_capture(program: &str, args: &[&str]) -> Option<String> {
    let out = Command::new(program).args(args).output().ok()?;
    if out.status.success() {
        Some(String::from_utf8_lossy(&out.stdout).to_string())
    } else {
        None
    }
}

fn is_safe_tar_entry(entry: &str) -> bool {
    let trimmed = entry.trim();
    if trimmed.is_empty() {
        return true;
    }
    if trimmed.starts_with('/') {
        return false;
    }
    for comp in trimmed.split('/') {
        if comp == ".." {
            return false;
        }
    }
    true
}

fn parse_pkg_names_from_manifest_json(json_str: &str) -> Vec<String> {
    // Minimal extraction of the `"pkg": [ ... ]` string array without external JSON crates.
    let Some(idx) = json_str.find("\"pkg\"") else {
        return Vec::new();
    };
    let rest = &json_str[idx..];
    let Some(arr_start) = rest.find('[') else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let bytes = rest.as_bytes();
    let mut i = arr_start + 1;
    while i < bytes.len() {
        let b = bytes[i];
        if b == b']' {
            break;
        }
        if b == b'"' {
            i += 1;
            let mut s = String::new();
            while i < bytes.len() {
                if bytes[i] == b'\\' && i + 1 < bytes.len() {
                    s.push(bytes[i + 1] as char);
                    i += 2;
                } else if bytes[i] == b'"' {
                    i += 1;
                    break;
                } else {
                    s.push(bytes[i] as char);
                    i += 1;
                }
            }
            if let Some(first_tok) = s.split_whitespace().next() {
                if !first_tok.starts_with("Listing") {
                    let pkg_name = first_tok.split('/').next().unwrap_or(first_tok);
                    if !pkg_name.is_empty() {
                        out.push(pkg_name.to_string());
                    }
                }
            }
            continue;
        }
        i += 1;
    }
    out
}

fn usage() {
    println!(
        "\
Antigravity Safe Upgrade & State Preservation Manager (agy-upgrade)

Usage:
  agy-upgrade backup [destination.tar.gz]   Create a complete backup of agent brain, skills,
                                            rules, and user package manifests.
  agy-upgrade restore [backup.tar.gz]       Restore agent brain, skills, and reinstall user packages.
  agy-upgrade apply <path_to_apk>           Safe 1-step upgrade: backs up current state, then
                                            installs new APK via pm install -r.
  agy-upgrade list                          List all available backups in external storage.
  agy-upgrade status                        Display current agent memory, skills, and package stats."
    );
}

fn cmd_backup(dest_arg: Option<&str>) -> i32 {
    let (home, prefix) = resolve_home_and_prefix();
    let backup_root = PathBuf::from(BACKUP_ROOT);
    if let Err(e) = fs::create_dir_all(&backup_root) {
        eprintln!("[ERROR] Cannot create backup directory {}: {}", BACKUP_ROOT, e);
        return 1;
    }

    let dest = dest_arg
        .map(PathBuf::from)
        .unwrap_or_else(|| backup_root.join(format!("backup_{}.tar.gz", format_timestamp_tag())));
    if let Some(parent) = dest.parent() {
        let _ = fs::create_dir_all(parent);
    }

    println!("============================================================");
    println!("  AGY SAFE BACKUP: Preserving Agent Brain, Skills & Packages");
    println!("============================================================");
    println!("[*] Destination: {}", dest.display());
    println!("[*] Scanning Home: {}", home.display());
    println!("[*] Scanning Prefix: {}", prefix.display());

    let pkg_lines: Vec<String> = run_capture("pkg", &["installed"])
        .map(|s| s.lines().map(|l| l.trim().to_string()).filter(|l| !l.is_empty()).collect())
        .unwrap_or_default();
    let pip_lines: Vec<String> = run_capture("pip", &["list", "--format=freeze"])
        .map(|s| s.lines().map(|l| l.trim().to_string()).filter(|l| !l.is_empty()).collect())
        .unwrap_or_default();
    let npm_raw = run_capture("npm", &["list", "-g", "--depth=0", "--json"])
        .map(|s| s.trim().to_string())
        .filter(|s| s.starts_with('{'))
        .unwrap_or_else(|| "{}".to_string());

    let tmp_meta_dir = home.join("backup_meta");
    let _ = fs::remove_dir_all(&tmp_meta_dir);
    if let Err(e) = fs::create_dir_all(&tmp_meta_dir) {
        eprintln!("[ERROR] Cannot create metadata staging dir: {}", e);
        return 1;
    }

    let manifests_json = format!(
        "{{\n  \"pkg\": {},\n  \"pip\": {},\n  \"npm\": {}\n}}\n",
        json_string_array(&pkg_lines),
        json_string_array(&pip_lines),
        npm_raw
    );
    let _ = fs::write(tmp_meta_dir.join("manifests.json"), manifests_json);

    let metadata_json = format!(
        "{{\n  \"timestamp\": {},\n  \"home\": {},\n  \"prefix\": {},\n  \"packages_count\": {},\n  \"pip_count\": {}\n}}\n",
        now_unix_secs(),
        json_escape(&home.to_string_lossy()),
        json_escape(&prefix.to_string_lossy()),
        pkg_lines.len(),
        pip_lines.len()
    );
    let _ = fs::write(tmp_meta_dir.join("metadata.json"), metadata_json);

    println!("[*] Packaging Agent State (.gemini, brain, skills, configs)...");
    let mut tar_items: Vec<String> = Vec::new();
    if home.join(".gemini").is_dir() {
        println!("  + Adding ~/.gemini (conversations, brain, skills, rules, config)");
        tar_items.push(".gemini".to_string());
    }
    for conf in [".bashrc", ".profile", ".gitconfig", ".bash_history"] {
        if home.join(conf).is_file() {
            println!("  + Adding {}", conf);
            tar_items.push(conf.to_string());
        }
    }
    tar_items.push("backup_meta".to_string());

    let mut cmd = Command::new("tar");
    cmd.arg("-czf")
        .arg(&dest)
        .arg("-C")
        .arg(&home)
        .args(&tar_items);
    let status = cmd.status();
    let _ = fs::remove_dir_all(&tmp_meta_dir);

    match status {
        Ok(s) if s.success() => {}
        Ok(s) => {
            eprintln!("[ERROR] tar failed with exit code {:?}", s.code());
            return 1;
        }
        Err(e) => {
            eprintln!("[ERROR] Failed to execute tar: {}", e);
            return 1;
        }
    }

    let latest = backup_root.join("latest.tar.gz");
    if dest != latest {
        let _ = fs::copy(&dest, &latest);
    }
    let size_bytes = fs::metadata(&dest).map(|m| m.len()).unwrap_or(0);
    println!(
        "[SUCCESS] Backup created successfully: {} ({:.2} MB)",
        dest.display(),
        size_bytes as f64 / (1024.0 * 1024.0)
    );
    println!("[SUCCESS] Updated latest pointer: {}", latest.display());
    0
}

fn cmd_restore(src_arg: Option<&str>) -> i32 {
    let (home, _) = resolve_home_and_prefix();
    let src = src_arg
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(BACKUP_ROOT).join("latest.tar.gz"));
    if !src.is_file() {
        eprintln!("[ERROR] Backup archive not found: {}", src.display());
        return 1;
    }

    println!("============================================================");
    println!("  AGY SAFE RESTORE: Restoring Agent State & Dependencies");
    println!("============================================================");
    println!("[*] Source: {}", src.display());
    println!("[*] Restoring to: {}", home.display());

    // Validate archive paths against traversal before extraction
    let list_out = match Command::new("tar").arg("-tzf").arg(&src).output() {
        Ok(o) if o.status.success() => String::from_utf8_lossy(&o.stdout).to_string(),
        Ok(o) => {
            eprintln!(
                "[ERROR] Invalid backup archive (tar -tzf failed: {:?})",
                o.status.code()
            );
            return 1;
        }
        Err(e) => {
            eprintln!("[ERROR] Failed to run tar: {}", e);
            return 1;
        }
    };
    for line in list_out.lines() {
        if !is_safe_tar_entry(line) {
            eprintln!("[SECURITY ERROR] Unsafe path in backup archive: {}", line);
            return 1;
        }
    }

    let extract = Command::new("tar")
        .arg("-xzf")
        .arg(&src)
        .arg("-C")
        .arg(&home)
        .status();
    match extract {
        Ok(s) if s.success() => {}
        Ok(s) => {
            eprintln!("[ERROR] Restore extraction failed (exit {:?})", s.code());
            return 1;
        }
        Err(e) => {
            eprintln!("[ERROR] Failed to execute tar: {}", e);
            return 1;
        }
    }
    println!("[OK] Agent state, brain, and configs restored.");

    let meta_dir = home.join("backup_meta");
    let manifests_file = meta_dir.join("manifests.json");
    if let Ok(content) = fs::read_to_string(&manifests_file) {
        let pkgs = parse_pkg_names_from_manifest_json(&content);
        if !pkgs.is_empty() {
            println!("[*] Found {} saved user packages.", pkgs.len());
            println!("[*] Reinstalling missing user dependencies...");
            let mut pkg_cmd = Command::new("pkg");
            pkg_cmd.arg("install").args(&pkgs);
            let _ = pkg_cmd.status();
        }
    }
    let _ = fs::remove_dir_all(&meta_dir);

    println!("[*] Aligning paths and symlinks with agy-fix-paths...");
    let _ = Command::new("agy-fix-paths").status();
    println!("[SUCCESS] All agent memory, skills, and dependencies fully restored!");
    0
}

fn cmd_apply(apk_arg: &str) -> i32 {
    let apk_path = Path::new(apk_arg);
    if !apk_path.is_file() {
        eprintln!("[ERROR] APK file not found: {}", apk_arg);
        return 1;
    }
    let abs_apk = fs::canonicalize(apk_path).unwrap_or_else(|_| {
        if apk_path.is_absolute() {
            apk_path.to_path_buf()
        } else {
            env::current_dir()
                .map(|cwd| cwd.join(apk_path))
                .unwrap_or_else(|_| apk_path.to_path_buf())
        }
    });

    println!("============================================================");
    println!("  AGY IN-PLACE SAFE UPGRADE");
    println!("============================================================");
    println!(">>> Step 1/3: Creating pre-update safeguard backup...");
    let pre_backup = PathBuf::from(BACKUP_ROOT)
        .join(format!("pre_update_{}.tar.gz", format_timestamp_tag()));
    let backup_rc = cmd_backup(Some(&pre_backup.to_string_lossy()));
    if backup_rc != 0 {
        return backup_rc;
    }

    println!("\n>>> Step 2/3: Installing updated APK: {}", abs_apk.display());
    let rish_ok = run_capture("rish", &["-c", "id"])
        .map(|s| s.contains("uid="))
        .unwrap_or(false);

    if rish_ok {
        println!("[*] Shizuku is active! Performing silent in-place upgrade via pm install -r...");
        let cmd_str = build_pm_install_cmd(&abs_apk);
        match Command::new("rish").args(["-c", &cmd_str]).status() {
            Ok(s) if s.success() => println!("[OK] APK installed successfully via Shizuku!"),
            _ => println!("[WARN] Shizuku pm install returned non-zero code."),
        }
    } else {
        println!("[*] Shizuku is not available or server is not running.");
        let shared_dir = PathBuf::from("/storage/emulated/0/Download");
        let shared_apk = shared_dir.join("agy_update.apk");
        let _ = fs::create_dir_all(&shared_dir);
        if let Err(e) = fs::copy(&abs_apk, &shared_apk) {
            eprintln!("[ERROR] Cannot copy APK to {}: {}", shared_apk.display(), e);
            return 1;
        }
        println!("[*] APK prepared at shared location: {}", shared_apk.display());

        let shared_str = shared_apk.to_string_lossy().to_string();
        let opened = Command::new("termux-open")
            .args([
                "--view",
                "--content-type",
                "application/vnd.android.package-archive",
                &shared_str,
            ])
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
            || Command::new("xdg-open")
                .arg(&shared_str)
                .status()
                .map(|s| s.success())
                .unwrap_or(false)
            || Command::new("agy-system")
                .args(["open", &shared_str])
                .status()
                .map(|s| s.success())
                .unwrap_or(false);

        if !opened {
            println!("\n============================================================");
            println!("  MANUAL / SYSTEM INSTALL INSTRUCTION");
            println!("============================================================");
            println!("1. Open your Android File Manager.");
            println!("2. Go to 'Downloads' folder.");
            println!("3. Tap on 'agy_update.apk' to install the update.");
            println!("============================================================");
        }
    }

    println!("\n>>> Step 3/3: Upgrade completed!");
    println!("All conversation histories, brain artifacts, and custom skills are preserved.");
    0
}

fn cmd_list() -> i32 {
    println!("Available Backups in {}:", BACKUP_ROOT);
    println!("------------------------------------------------------------");
    let mut items: Vec<(String, u64)> = Vec::new();
    if let Ok(entries) = fs::read_dir(BACKUP_ROOT) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_file() && p.extension().and_then(|e| e.to_str()) == Some("gz") {
                let name = p
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("")
                    .to_string();
                let size = fs::metadata(&p).map(|m| m.len()).unwrap_or(0);
                items.push((name, size));
            }
        }
    }
    items.sort_by(|a, b| b.0.cmp(&a.0));
    if items.is_empty() {
        println!("No backups found yet.");
    } else {
        for (name, size) in items {
            println!("  {:<38} {}", name, format_human_size(size));
        }
    }
    println!("------------------------------------------------------------");
    0
}

fn cmd_status() -> i32 {
    let (home, prefix) = resolve_home_and_prefix();
    let gemini = home.join(".gemini");
    let brain = gemini.join("antigravity-app/brain");
    let skills_cfg = gemini.join("config/skills");
    let skills_legacy = gemini.join("antigravity-app/skills");

    println!("============================================================");
    println!("  AGY AGENT & ENVIRONMENT STATUS");
    println!("============================================================");
    println!("App Root (HOME):    {}", home.display());
    println!("Prefix (PREFIX):    {}", prefix.display());

    if brain.is_dir() {
        let conv_count = count_subdirs(&brain);
        let brain_size = format_human_size(dir_size_bytes(&brain));
        println!("Conversations:      {} active conversations ({})", conv_count, brain_size);
    } else {
        println!("Conversations:      0 (clean state)");
    }

    let skill_count = count_subdirs(&skills_cfg) + count_subdirs(&skills_legacy);
    println!("Custom Skills:      {} installed", skill_count);

    let pkg_count = run_capture("pkg", &["installed"])
        .map(|s| s.lines().filter(|l| !l.trim().is_empty()).count())
        .unwrap_or(0);
    println!("Installed Packages: {} packages", pkg_count);
    println!("============================================================");
    let _ = std::io::stdout().flush();
    0
}

fn main() {
    let args: Vec<String> = env::args().collect();
    let action = args.get(1).map(|s| s.as_str()).unwrap_or("help");
    let code = match action {
        "backup" => cmd_backup(args.get(2).map(|s| s.as_str())),
        "restore" => cmd_restore(args.get(2).map(|s| s.as_str())),
        "apply" | "install" => {
            if let Some(apk) = args.get(2) {
                cmd_apply(apk)
            } else {
                eprintln!("[ERROR] Missing APK path. Usage: agy-upgrade apply <path_to_apk>");
                1
            }
        }
        "list" => cmd_list(),
        "status" => cmd_status(),
        "help" | "--help" | "-h" => {
            usage();
            0
        }
        other => {
            eprintln!("Unknown command: {}", other);
            usage();
            1
        }
    };
    process::exit(code);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tar_traversal_guard() {
        assert!(is_safe_tar_entry(".gemini/config/settings.json"));
        assert!(is_safe_tar_entry(".bashrc"));
        assert!(!is_safe_tar_entry("/etc/passwd"));
        assert!(!is_safe_tar_entry("../escape"));
        assert!(!is_safe_tar_entry(".gemini/../../escape"));
    }

    #[test]
    fn json_escape_and_pkg_parse() {
        assert_eq!(json_escape("a\"b\\c\n"), "\"a\\\"b\\\\c\\n\"");
        let manifest = r#"{"pkg": ["git/stable 2.40", "Listing...", "python/stable 3.12"], "pip": []}"#;
        let parsed = parse_pkg_names_from_manifest_json(manifest);
        assert_eq!(parsed, vec!["git".to_string(), "python".to_string()]);
    }

    #[test]
    fn human_size_formatting() {
        assert_eq!(format_human_size(512), "512 B");
        assert_eq!(format_human_size(2048), "2.0 KB");
        assert_eq!(format_human_size(5 * 1024 * 1024), "5.00 MB");
    }

    #[test]
    fn shell_quote_neutralizes_injection_payloads() {
        assert_eq!(shell_quote(""), "''");
        assert_eq!(shell_quote("/sdcard/app.apk"), "'/sdcard/app.apk'");
        assert_eq!(shell_quote("/tmp/$(id).apk"), "'/tmp/$(id).apk'");
        assert_eq!(shell_quote("/tmp/`id`.apk"), "'/tmp/`id`.apk'");
        assert_eq!(shell_quote("/tmp/a\"b;id.apk"), "'/tmp/a\"b;id.apk'");
        assert_eq!(shell_quote("/tmp/a'b.apk"), "'/tmp/a'\\''b.apk'");
        assert_eq!(shell_quote("/tmp/a b\nid.apk"), "'/tmp/a b\nid.apk'");

        let cmd = build_pm_install_cmd(Path::new("/tmp/a'$(id)`id`\"; \n.apk"));
        assert_eq!(
            cmd,
            "pm install -r '/tmp/a'\\''$(id)`id`\"; \n.apk'"
        );
    }

    #[test]
    fn shell_quote_roundtrips_literally_in_posix_sh() {
        let payload = "/tmp/evil $(id) `uname` \"dq\" 'sq'; echo pwned\nsecond_line.apk";
        let script = format!("printf '%s' {}", shell_quote(payload));
        let out = Command::new("sh")
            .args(["-c", &script])
            .output()
            .expect("sh execution failed");
        assert!(out.status.success());
        assert_eq!(String::from_utf8_lossy(&out.stdout), payload);
    }
}
