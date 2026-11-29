use std::env;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{SystemTime, UNIX_EPOCH};

const USAGE: &str = "\
Usage: agy-notify [post|cancel|list] [options]
Commands:
  post    -t <title> [-s <subtitle>] [-m <message>] [--tag <tag>]
  cancel  <tag>
  list    Show active notifications";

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

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    let cmd = args.first().map(|s| s.as_str()).unwrap_or("post");
    let rest = if args.is_empty() { &[][..] } else { &args[1..] };

    let prefix = resolve_prefix();
    let rish_bin = prefix.join("bin").join("rish");
    let has_rish = rish_bin.is_file();

    let now_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);

    let mut title = String::from("Antigravity");
    let mut subtitle = String::new();
    let mut message = String::new();
    let mut tag = format!("agy_{}", now_secs);

    if cmd == "cancel" {
        if rest.len() != 1 || rest[0].is_empty() {
            eprintln!("agy-notify: cancel requires exactly one tag\n{}", USAGE);
            std::process::exit(2);
        }
        let target_tag = &rest[0];
        if has_rish {
            let _ = Command::new(&rish_bin)
                .arg("-c")
                .arg(format!("cmd notification cancel {}", shell_quote(target_tag)))
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status();
        }
        return;
    }

    if cmd == "list" {
        if has_rish {
            if let Ok(out) = Command::new(&rish_bin)
                .arg("-c")
                .arg("dumpsys notification --noredact")
                .output()
            {
                let text = String::from_utf8_lossy(&out.stdout);
                let mut shown = 0usize;
                for line in text.lines() {
                    if line.contains("pkg=")
                        || line.contains("android.title=")
                        || line.contains("android.text=")
                    {
                        println!("{}", line);
                        shown += 1;
                        if shown >= 40 {
                            break;
                        }
                    }
                }
            }
        } else {
            println!("[agy-notify] rish unavailable to inspect system notification tray");
        }
        return;
    }

    if cmd != "post" {
        println!("{}", USAGE);
        std::process::exit(1);
    }

    let mut i = 0;
    while i < rest.len() {
        match rest[i].as_str() {
            "-t" | "--title" => {
                i += 1;
                if i >= rest.len() {
                    eprintln!("agy-notify: missing value for -t");
                    std::process::exit(2);
                }
                title = rest[i].clone();
            }
            "-s" | "--subtitle" => {
                i += 1;
                if i >= rest.len() {
                    eprintln!("agy-notify: missing value for -s");
                    std::process::exit(2);
                }
                subtitle = rest[i].clone();
            }
            "-m" | "--message" => {
                i += 1;
                if i >= rest.len() {
                    eprintln!("agy-notify: missing value for -m");
                    std::process::exit(2);
                }
                message = rest[i].clone();
            }
            "--tag" => {
                i += 1;
                if i >= rest.len() {
                    eprintln!("agy-notify: missing value for --tag");
                    std::process::exit(2);
                }
                tag = rest[i].clone();
            }
            other => {
                if message.is_empty() {
                    message = other.to_string();
                }
            }
        }
        i += 1;
    }

    if message.is_empty() && !title.is_empty() {
        message = title;
        title = String::from("Antigravity");
    }

    let body_text = if subtitle.is_empty() {
        message.clone()
    } else {
        format!("[{}] {}", subtitle, message)
    };

    if has_rish {
        let logo_cache = "/data/local/tmp/agy_logo.png";
        let env_logo = env::var("AGY_LOGO").unwrap_or_default();
        let candidates = [
            PathBuf::from(env_logo),
            prefix.join("share/antigravity/logo.png"),
            prefix.join("share/pixmaps/antigravity.png"),
        ];
        let src_logo = candidates
            .iter()
            .find(|p| !p.as_os_str().is_empty() && p.is_file());

        let mut large_icon_opt = String::new();
        if let Some(logo) = src_logo {
            let exists = Command::new(&rish_bin)
                .arg("-c")
                .arg(format!("test -f {}", logo_cache))
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status()
                .map(|s| s.success())
                .unwrap_or(false);
            if !exists {
                let _ = Command::new(&rish_bin)
                    .arg("-c")
                    .arg(format!(
                        "cp -f {} {} && chmod 644 {}",
                        shell_quote(&logo.to_string_lossy()),
                        shell_quote(logo_cache),
                        shell_quote(logo_cache)
                    ))
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .status();
            }
            let cached = Command::new(&rish_bin)
                .arg("-c")
                .arg(format!("test -f {}", logo_cache))
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status()
                .map(|s| s.success())
                .unwrap_or(false);
            if cached {
                large_icon_opt = format!("-I file://{} ", logo_cache);
            }
        }

        let cmd_str = format!(
            "cmd notification post -S bigtext {}-t {} {} {}",
            large_icon_opt,
            shell_quote(&title),
            shell_quote(&tag),
            shell_quote(&body_text)
        );
        if Command::new(&rish_bin)
            .arg("-c")
            .arg(&cmd_str)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
        {
            return;
        }
    }

    if Path::new("/system/bin/cmd").exists() {
        if Command::new("/system/bin/cmd")
            .args([
                "notification",
                "post",
                "-S",
                "bigtext",
                "-t",
                &title,
                &tag,
                &body_text,
            ])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
        {
            return;
        }
    }

    println!("[agy-notify] notification queued: {} - {}", title, message);
}

#[cfg(test)]
mod tests {
    use super::shell_quote;

    #[test]
    fn quotes_single_quotes() {
        assert_eq!(shell_quote("a'b"), "'a'\\''b'");
        assert_eq!(shell_quote("hello"), "'hello'");
    }
}
