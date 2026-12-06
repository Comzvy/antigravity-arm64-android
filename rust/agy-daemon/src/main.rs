mod cron;
mod json;

use json::Json;
use std::collections::{BTreeMap, HashSet};
use std::env;
use std::fs::{self, File, OpenOptions};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::unix::io::AsRawFd;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{self, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
    fn setsid() -> i32;
    fn dup2(oldfd: i32, newfd: i32) -> i32;
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
}

static STOP_REQUESTED: AtomicBool = AtomicBool::new(false);

extern "C" fn handle_sigterm(_sig: i32) {
    STOP_REQUESTED.store(true, Ordering::SeqCst);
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

fn is_valid_android_app_id(s: &str) -> bool {
    if s.is_empty() || s.len() > 255 {
        return false;
    }
    let mut segment_count = 0usize;
    for seg in s.split('.') {
        let mut chars = seg.chars();
        match chars.next() {
            Some(first) if first.is_ascii_alphabetic() => {}
            _ => return false,
        }
        if !chars.all(|c| c.is_ascii_alphanumeric() || c == '_') {
            return false;
        }
        segment_count += 1;
    }
    segment_count >= 2
}

fn resolve_app_id(
    agy_app_id: Option<&str>,
    rish_app_id: Option<&str>,
    prefix: &Path,
) -> String {
    agy_app_id
        .filter(|s| is_valid_android_app_id(s))
        .or_else(|| rish_app_id.filter(|s| is_valid_android_app_id(s)))
        .or_else(|| {
            let files_dir = prefix.parent()?;
            if files_dir.file_name()?.to_str()? != "files" {
                return None;
            }
            files_dir
                .parent()?
                .file_name()?
                .to_str()
                .filter(|s| is_valid_android_app_id(s))
        })
        .map(|s| s.to_string())
        .unwrap_or_default()
}

fn build_wake_am_cmd(app_id: &str) -> Option<String> {
    if !is_valid_android_app_id(app_id) {
        return None;
    }
    Some(format!(
        "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p {}",
        shell_quote(app_id)
    ))
}

#[derive(Clone)]
struct Paths {
    prefix: PathBuf,
    home: PathBuf,
    app_id: String,
    rish_bin: PathBuf,
    bash_bin: PathBuf,
    notify_bin: PathBuf,
    config_dir: PathBuf,
    tasks_file: PathBuf,
    log_file: PathBuf,
    pid_file: PathBuf,
}

impl Paths {
    fn resolve() -> Self {
        let prefix = env::var("PREFIX")
            .ok()
            .filter(|s| !s.is_empty())
            .map(PathBuf::from)
            .or_else(|| {
                env::current_exe()
                    .ok()
                    .and_then(|p| p.parent().and_then(|b| b.parent()).map(|u| u.to_path_buf()))
            })
            .unwrap_or_else(|| PathBuf::from("/data/user/0/com.agy/files/usr"));

        let home = env::var("HOME")
            .ok()
            .filter(|s| !s.is_empty())
            .map(PathBuf::from)
            .or_else(|| prefix.parent().map(|p| p.to_path_buf()))
            .unwrap_or_else(|| PathBuf::from("/data/user/0/com.agy/files"));

        let agy_env = env::var("AGY_APPLICATION_ID").ok();
        let rish_env = env::var("RISH_APPLICATION_ID").ok();
        let app_id = resolve_app_id(agy_env.as_deref(), rish_env.as_deref(), &prefix);

        let config_dir = home.join(".gemini").join("antigravity-app").join("daemon");
        Self {
            rish_bin: prefix.join("bin").join("rish"),
            bash_bin: prefix.join("bin").join("bash"),
            notify_bin: prefix.join("bin").join("agy-notify"),
            tasks_file: config_dir.join("tasks.json"),
            log_file: config_dir.join("daemon.log"),
            pid_file: config_dir.join("daemon.pid"),
            prefix,
            home,
            app_id,
            config_dir,
        }
    }
}

fn now_secs_f64() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

fn now_secs_i64() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

fn now_millis() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

fn log_msg(paths: &Paths, msg: &str) {
    let ts = cron::format_timestamp(now_secs_i64());
    let line = format!("[{}] {}", ts, msg);
    println!("{}", line);
    let _ = fs::create_dir_all(&paths.config_dir);
    if let Ok(mut f) = OpenOptions::new()
        .create(true)
        .append(true)
        .open(&paths.log_file)
    {
        let _ = writeln!(f, "{}", line);
    }
}

fn notify(paths: &Paths, title: &str, message: &str, tag: Option<&str>) {
    log_msg(paths, &format!("Notification: {} - {}", title, message));
    let bin = if paths.notify_bin.is_file() {
        paths.notify_bin.to_string_lossy().into_owned()
    } else {
        "agy-notify".to_string()
    };
    let mut cmd = Command::new(&bin);
    cmd.args(["post", "-t", title, "-m", message]);
    if let Some(t) = tag {
        cmd.args(["--tag", t]);
    }
    let _ = cmd.stdout(Stdio::null()).stderr(Stdio::null()).status();
}

fn load_tasks(paths: &Paths) -> Vec<Json> {
    let Ok(raw) = fs::read_to_string(&paths.tasks_file) else {
        return Vec::new();
    };
    match json::parse(&raw) {
        Ok(Json::Arr(arr)) => arr,
        _ => Vec::new(),
    }
}

fn save_tasks(paths: &Paths, tasks: &[Json]) {
    let _ = fs::create_dir_all(&paths.config_dir);
    let tmp = paths.tasks_file.with_extension("json.tmp");
    let content = Json::Arr(tasks.to_vec()).to_pretty_string();
    if let Ok(mut f) = File::create(&tmp) {
        if f.write_all(content.as_bytes()).is_ok() {
            let _ = fs::rename(&tmp, &paths.tasks_file);
        }
    }
}

fn get_running_pid(paths: &Paths) -> Option<i32> {
    let raw = fs::read_to_string(&paths.pid_file).ok()?;
    let pid: i32 = raw.trim().parse().ok()?;
    if pid <= 0 {
        return None;
    }
    let alive = unsafe { kill(pid, 0) == 0 };
    if alive {
        Some(pid)
    } else {
        None
    }
}

fn wake_antigravity_app(paths: &Paths) {
    let Some(am_cmd) = build_wake_am_cmd(&paths.app_id) else {
        log_msg(paths, "Cannot wake app: application id unavailable or invalid");
        return;
    };
    log_msg(paths, "Waking Antigravity activity to foreground...");
    if paths.rish_bin.is_file() {
        let _ = Command::new(&paths.rish_bin)
            .args(["-c", &am_cmd])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    } else {
        let _ = Command::new("am")
            .args([
                "start",
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.LAUNCHER",
                "-p",
                &paths.app_id,
            ])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
}

fn execute_task_async(
    paths: Paths,
    task: Json,
    running: Arc<Mutex<HashSet<String>>>,
    tasks_lock: Arc<Mutex<()>>,
) {
    let task_id = task
        .get_str("id")
        .unwrap_or("unknown")
        .to_string();
    {
        let mut guard = running.lock().unwrap();
        if guard.contains(&task_id) {
            log_msg(&paths, &format!("Task [{}] already running. Skipping overlap.", task_id));
            return;
        }
        guard.insert(task_id.clone());
    }

    thread::spawn(move || {
        let name = task.get_str("name").unwrap_or(&task_id).to_string();
        let mut command = task.get_str("command").unwrap_or("").to_string();
        let prompt = task.get_str("prompt").unwrap_or("").to_string();
        let project = task.get_str("project").unwrap_or("").to_string();
        let convo_id = task.get_str("conversation_id").unwrap_or("").to_string();
        let wake_app = task.get_bool("wake_app").unwrap_or(false);

        log_msg(&paths, &format!("Worker started for task [{}] (ID: {})", name, task_id));

        if command.is_empty() && !prompt.is_empty() {
            let clipped: String = prompt.chars().take(100).collect();
            command = format!(
                "agy-notify post -t 'AI Task Trigger' -m {}",
                shell_quote(&clipped)
            );
        }

        notify(
            &paths,
            "Antigravity Daemon",
            &format!("Running task: {}", name),
            Some(&format!("task_{}", task_id)),
        );

        let start_t = now_secs_i64();
        let shell = if paths.bash_bin.is_file() {
            paths.bash_bin.to_string_lossy().into_owned()
        } else {
            "/system/bin/sh".to_string()
        };
        let cwd = if !project.is_empty() && Path::new(&project).is_dir() {
            PathBuf::from(&project)
        } else {
            paths.home.clone()
        };

        let existing_path = env::var("PATH").unwrap_or_default();
        let new_path = format!("{}/bin:{}", paths.prefix.display(), existing_path);

        let mut cmd = Command::new(&shell);
        cmd.arg("-c")
            .arg(&command)
            .current_dir(&cwd)
            .env("PATH", &new_path)
            .env("HOME", &paths.home)
            .env("PREFIX", &paths.prefix)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        if !convo_id.is_empty() {
            cmd.env("AGY_CONVERSATION_ID", &convo_id);
        }
        if !project.is_empty() {
            cmd.env("AGY_PROJECT_DIR", &project);
        }

        let (success, output) = match cmd.output() {
            Ok(out) => {
                let mut combined = String::from_utf8_lossy(&out.stdout).into_owned();
                let err_s = String::from_utf8_lossy(&out.stderr);
                if !err_s.is_empty() {
                    if !combined.is_empty() {
                        combined.push('\n');
                    }
                    combined.push_str(&err_s);
                }
                (out.status.success(), combined.trim().to_string())
            }
            Err(e) => (false, format!("Execution error: {}", e)),
        };

        let duration = (now_secs_i64() - start_t).max(0);
        let status_str = if success {
            "Completed successfully"
        } else {
            "Failed"
        };
        let summary: String = output.chars().take(200).collect();
        log_msg(
            &paths,
            &format!(
                "Task [{}] {} in {}s. Output summary: {}",
                name, status_str, duration, summary
            ),
        );

        let short_out: String = output.chars().take(120).collect();
        notify(
            &paths,
            &format!("Task {}: {}", status_str, name),
            &format!("Finished in {}s. {}", duration, short_out),
            Some(&format!("task_done_{}", task_id)),
        );

        if wake_app {
            wake_antigravity_app(&paths);
        }

        {
            let _lock = tasks_lock.lock().unwrap();
            let mut all_tasks = load_tasks(&paths);
            for t in &mut all_tasks {
                if t.get_str("id") == Some(&task_id) {
                    if let Some(obj) = t.as_obj_mut() {
                        obj.insert(
                            "last_run_status".into(),
                            Json::Str(if success { "success" } else { "failed" }.into()),
                        );
                        obj.insert("last_run_duration".into(), Json::Num(duration as f64));
                        obj.insert("last_run_ts".into(), Json::Num(now_secs_f64()));
                        let stored: String = output.chars().take(1000).collect();
                        obj.insert("last_output".into(), Json::Str(stored));
                    }
                    break;
                }
            }
            save_tasks(&paths, &all_tasks);
        }

        let mut guard = running.lock().unwrap();
        guard.remove(&task_id);
    });
}

fn check_github_repo(paths: &Paths, trigger: &mut BTreeMap<String, Json>, endpoint: &str) -> bool {
    let Some(repo) = trigger.get("repo").and_then(|v| v.as_str()).map(|s| s.to_string()) else {
        return false;
    };
    let url = format!("https://api.github.com/repos/{}/{}?state=open", repo, endpoint);
    let token = env::var("GITHUB_TOKEN")
        .ok()
        .filter(|s| !s.is_empty())
        .or_else(|| trigger.get("token").and_then(|v| v.as_str()).map(|s| s.to_string()));

    let mut cmd = Command::new("curl");
    cmd.args([
        "-fsSL",
        "--max-time",
        "15",
        "-H",
        "User-Agent: Antigravity-Daemon",
        "-H",
        "Accept: application/vnd.github.v3+json",
    ]);
    if let Some(tok) = token {
        cmd.arg("-H").arg(format!("Authorization: token {}", tok));
    }
    cmd.arg(&url);

    let Ok(out) = cmd.output() else {
        return false;
    };
    if !out.status.success() {
        return false;
    }
    let body = String::from_utf8_lossy(&out.stdout);
    let Ok(Json::Arr(items)) = json::parse(&body) else {
        return false;
    };

    let count_key = format!("last_{}_count", endpoint);
    let prev = trigger.get(&count_key).and_then(|v| v.as_i64());
    let cur = items.len() as i64;
    trigger.insert(count_key, Json::Num(cur as f64));
    trigger.insert("last_check_ts".into(), Json::Num(now_secs_f64()));

    if let Some(last) = prev {
        if cur > last {
            let title = items
                .first()
                .and_then(|x| x.get_str("title"))
                .unwrap_or("New item");
            log_msg(
                paths,
                &format!("GitHub trigger fired for {} ({}): '{}'", repo, endpoint, title),
            );
            return true;
        }
    }
    false
}

fn check_file_watcher(paths: &Paths, trigger: &mut BTreeMap<String, Json>) -> bool {
    let Some(target_path) = trigger.get("path").and_then(|v| v.as_str()).map(|s| s.to_string()) else {
        return false;
    };
    let Ok(meta) = fs::metadata(&target_path) else {
        return false;
    };
    let Ok(mtime) = meta.modified() else {
        return false;
    };
    let secs = mtime
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0);
    let last_mtime = trigger
        .get("last_mtime")
        .and_then(|v| v.as_f64())
        .unwrap_or(0.0);
    if last_mtime == 0.0 {
        trigger.insert("last_mtime".into(), Json::Num(secs));
        return false;
    }
    if secs > last_mtime {
        trigger.insert("last_mtime".into(), Json::Num(secs));
        log_msg(paths, &format!("File watch trigger fired for: {}", target_path));
        return true;
    }
    false
}

fn check_battery(paths: &Paths, trigger: &BTreeMap<String, Json>) -> bool {
    let Some(below) = trigger.get("below_level").and_then(|v| v.as_i64()) else {
        return false;
    };
    if !paths.rish_bin.is_file() {
        return false;
    }
    let Ok(out) = Command::new(&paths.rish_bin)
        .args(["-c", "dumpsys battery"])
        .output()
    else {
        return false;
    };
    let text = String::from_utf8_lossy(&out.stdout);
    for line in text.lines() {
        if let Some((_, val)) = line.split_once("level:") {
            if let Ok(lvl) = val.trim().parse::<i64>() {
                return lvl <= below;
            }
        }
    }
    false
}

fn const_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() || a.is_empty() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn handle_webhook_conn(
    mut stream: TcpStream,
    port: u16,
    paths: &Paths,
    running: &Arc<Mutex<HashSet<String>>>,
    tasks_lock: &Arc<Mutex<()>>,
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let Ok(cloned) = stream.try_clone() else {
        return;
    };
    let mut reader = BufReader::new(cloned);
    let mut req_line = String::new();
    if reader.read_line(&mut req_line).is_err() {
        return;
    }
    let parts: Vec<&str> = req_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0];
    let path = parts[1];

    let mut content_length: usize = 0;
    let mut provided_token = String::new();
    loop {
        let mut hline = String::new();
        if reader.read_line(&mut hline).unwrap_or(0) == 0 {
            break;
        }
        let trimmed = hline.trim();
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            let kl = k.trim().to_ascii_lowercase();
            if kl == "content-length" {
                content_length = v.trim().parse().unwrap_or(0);
            } else if kl == "x-agy-token" {
                provided_token = v.trim().to_string();
            }
        }
    }

    let send_resp = |s: &mut TcpStream, code: u16, status_txt: &str, body: &str| {
        let resp = format!(
            "HTTP/1.1 {} {}\r\nContent-Type: application/json\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            code,
            status_txt,
            body.len(),
            body
        );
        let _ = s.write_all(resp.as_bytes());
    };

    if method != "POST" || path != "/" {
        send_resp(&mut stream, 404, "Not Found", "{\"status\":\"not_found\"}");
        return;
    }
    if content_length > 64 * 1024 {
        send_resp(&mut stream, 413, "Payload Too Large", "{\"status\":\"body_too_large\"}");
        return;
    }

    let mut body_buf = vec![0u8; content_length];
    if content_length > 0 && reader.read_exact(&mut body_buf).is_err() {
        send_resp(&mut stream, 400, "Bad Request", "{\"status\":\"invalid_body\"}");
        return;
    }

    let tasks = {
        let _lock = tasks_lock.lock().unwrap();
        load_tasks(paths)
    };
    let mut authorized = Vec::new();
    for task in tasks {
        let enabled = task.get_bool("enabled").unwrap_or(true);
        let trig = task.get("trigger");
        let ttype = trig.and_then(|t| t.get_str("type")).unwrap_or("");
        let tport = trig.and_then(|t| t.get_f64("port")).unwrap_or(45199.0) as u16;
        let expected = trig.and_then(|t| t.get_str("token")).unwrap_or("");
        if enabled
            && ttype == "webhook"
            && tport == port
            && const_time_eq(provided_token.as_bytes(), expected.as_bytes())
        {
            authorized.push(task);
        }
    }

    if authorized.is_empty() {
        send_resp(&mut stream, 401, "Unauthorized", "{\"status\":\"unauthorized\"}");
        return;
    }

    let body_preview = String::from_utf8_lossy(&body_buf);
    let clipped: String = body_preview.chars().take(200).collect();
    log_msg(
        paths,
        &format!("Authenticated webhook on port {}: {}", port, clipped),
    );
    let fired = authorized.len();
    for task in authorized {
        execute_task_async(
            paths.clone(),
            task,
            Arc::clone(running),
            Arc::clone(tasks_lock),
        );
    }
    send_resp(
        &mut stream,
        200,
        "OK",
        &format!("{{\"status\":\"ok\",\"fired\":{}}}", fired),
    );
}

fn spawn_webhook_listener(
    port: u16,
    paths: Paths,
    running: Arc<Mutex<HashSet<String>>>,
    tasks_lock: Arc<Mutex<()>>,
) {
    thread::spawn(move || match TcpListener::bind(("127.0.0.1", port)) {
        Ok(listener) => {
            log_msg(
                &paths,
                &format!("Authenticated local webhook receiver listening on 127.0.0.1:{}", port),
            );
            for stream in listener.incoming().flatten() {
                if STOP_REQUESTED.load(Ordering::SeqCst) {
                    break;
                }
                handle_webhook_conn(stream, port, &paths, &running, &tasks_lock);
            }
        }
        Err(e) => {
            log_msg(&paths, &format!("Webhook listener failed on port {}: {}", port, e));
        }
    });
}

fn daemon_loop(paths: Paths) {
    unsafe {
        signal(15, handle_sigterm); // SIGTERM
        signal(2, handle_sigterm); // SIGINT
    }
    log_msg(&paths, "Antigravity background micro-daemon loop started (Rust).");

    let running = Arc::new(Mutex::new(HashSet::<String>::new()));
    let tasks_lock = Arc::new(Mutex::new(()));
    let mut webhook_ports = HashSet::<u16>::new();

    while !STOP_REQUESTED.load(Ordering::SeqCst) {
        let mut to_run = Vec::new();
        {
            let _lock = tasks_lock.lock().unwrap();
            let mut tasks = load_tasks(&paths);
            let now = now_secs_f64();
            let now_i = now as i64;
            let now_lt = cron::local_now(now_i);
            let mut changed = false;

            for task in &mut tasks {
                if !task.get_bool("enabled").unwrap_or(true) {
                    continue;
                }
                let mut should_run = false;
                let executed = task.get_bool("executed").unwrap_or(false);

                let ttype = task
                    .get("trigger")
                    .and_then(|t| t.get_str("type"))
                    .unwrap_or("delay")
                    .to_string();

                if let Some(obj) = task.as_obj_mut() {
                    if let Some(Json::Obj(trig)) = obj.get_mut("trigger") {
                        match ttype.as_str() {
                            "once" | "delay" => {
                                let run_at = trig.get("run_at").and_then(|v| v.as_f64()).unwrap_or(0.0);
                                if now >= run_at && !executed {
                                    should_run = true;
                                    changed = true;
                                }
                            }
                            "interval" => {
                                let interval = trig.get("interval_sec").and_then(|v| v.as_f64()).unwrap_or(300.0);
                                let last_run = trig.get("last_run").and_then(|v| v.as_f64()).unwrap_or(0.0);
                                if (now - last_run) >= interval {
                                    should_run = true;
                                    trig.insert("last_run".into(), Json::Num(now));
                                    changed = true;
                                }
                            }
                            "cron" => {
                                let expr = trig.get("cron").and_then(|v| v.as_str()).unwrap_or("").to_string();
                                let last_min = trig.get("last_cron_min").and_then(|v| v.as_i64()).unwrap_or(0);
                                let curr_min = now_i / 60;
                                if curr_min > last_min && cron::matches_cron(&expr, now_lt) {
                                    should_run = true;
                                    trig.insert("last_cron_min".into(), Json::Num(curr_min as f64));
                                    changed = true;
                                }
                            }
                            "github_pr" => {
                                let interval = trig.get("interval_sec").and_then(|v| v.as_f64()).unwrap_or(180.0);
                                let last_check = trig.get("last_check_ts").and_then(|v| v.as_f64()).unwrap_or(0.0);
                                if (now - last_check) >= interval {
                                    if check_github_repo(&paths, trig, "pulls") {
                                        should_run = true;
                                    }
                                    changed = true;
                                }
                            }
                            "github_issue" => {
                                let interval = trig.get("interval_sec").and_then(|v| v.as_f64()).unwrap_or(180.0);
                                let last_check = trig.get("last_check_ts").and_then(|v| v.as_f64()).unwrap_or(0.0);
                                if (now - last_check) >= interval {
                                    if check_github_repo(&paths, trig, "issues") {
                                        should_run = true;
                                    }
                                    changed = true;
                                }
                            }
                            "watch_file" => {
                                let interval = trig.get("interval_sec").and_then(|v| v.as_f64()).unwrap_or(15.0);
                                let last_check = trig.get("last_check_ts").and_then(|v| v.as_f64()).unwrap_or(0.0);
                                if (now - last_check) >= interval {
                                    trig.insert("last_check_ts".into(), Json::Num(now));
                                    if check_file_watcher(&paths, trig) {
                                        should_run = true;
                                    }
                                    changed = true;
                                }
                            }
                            "battery" => {
                                let interval = trig.get("interval_sec").and_then(|v| v.as_f64()).unwrap_or(300.0);
                                let last_check = trig.get("last_check_ts").and_then(|v| v.as_f64()).unwrap_or(0.0);
                                if (now - last_check) >= interval {
                                    trig.insert("last_check_ts".into(), Json::Num(now));
                                    if check_battery(&paths, trig) {
                                        should_run = true;
                                    }
                                    changed = true;
                                }
                            }
                            "webhook" => {
                                let port = trig.get("port").and_then(|v| v.as_f64()).unwrap_or(45199.0) as u16;
                                if !webhook_ports.contains(&port) {
                                    webhook_ports.insert(port);
                                    spawn_webhook_listener(
                                        port,
                                        paths.clone(),
                                        Arc::clone(&running),
                                        Arc::clone(&tasks_lock),
                                    );
                                }
                            }
                            _ => {}
                        }
                    }

                    if should_run && (ttype == "once" || ttype == "delay") {
                        obj.insert("executed".into(), Json::Bool(true));
                        obj.insert("enabled".into(), Json::Bool(false));
                    } else if should_run && ttype == "battery" {
                        obj.insert("enabled".into(), Json::Bool(false));
                    }
                }

                if should_run {
                    to_run.push(task.clone());
                }
            }

            if changed {
                save_tasks(&paths, &tasks);
            }
        }

        for task in to_run {
            execute_task_async(
                paths.clone(),
                task,
                Arc::clone(&running),
                Arc::clone(&tasks_lock),
            );
        }

        for _ in 0..50 {
            if STOP_REQUESTED.load(Ordering::SeqCst) {
                break;
            }
            thread::sleep(Duration::from_millis(100));
        }
    }

    let _ = fs::remove_file(&paths.pid_file);
    log_msg(&paths, "Antigravity background micro-daemon stopped.");
}

fn cmd_start(paths: &Paths, foreground: bool) {
    if let Some(pid) = get_running_pid(paths) {
        println!("[agy-daemon] Daemon is already running (PID: {}).", pid);
        return;
    }

    let _ = fs::create_dir_all(&paths.config_dir);

    if foreground {
        println!(
            "[agy-daemon] Running in foreground (PID: {}). Press Ctrl+C to exit.",
            process::id()
        );
        let _ = fs::write(&paths.pid_file, process::id().to_string());
        daemon_loop(paths.clone());
        return;
    }

    println!("[agy-daemon] Starting background daemon...");
    let exe = match env::current_exe() {
        Ok(p) => p,
        Err(e) => {
            eprintln!("[agy-daemon] Cannot resolve executable path: {}", e);
            process::exit(1);
        }
    };

    let devnull = OpenOptions::new().read(true).open("/dev/null").ok();
    let logf = OpenOptions::new()
        .create(true)
        .append(true)
        .open(&paths.log_file)
        .ok();

    let mut cmd = Command::new(exe);
    cmd.arg("--daemon-child")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

    let log_fd = logf.as_ref().map(|f| f.as_raw_fd());
    let null_fd = devnull.as_ref().map(|f| f.as_raw_fd());

    unsafe {
        cmd.pre_exec(move || {
            setsid();
            if let Some(fd) = null_fd {
                dup2(fd, 0);
            }
            if let Some(fd) = log_fd {
                dup2(fd, 1);
                dup2(fd, 2);
            }
            Ok(())
        });
    }

    match cmd.spawn() {
        Ok(child) => {
            let _ = fs::write(&paths.pid_file, child.id().to_string());
            std::mem::forget(child);
        }
        Err(e) => {
            eprintln!("[agy-daemon] Failed to spawn daemon: {}", e);
            process::exit(1);
        }
    }
}

fn cmd_stop(paths: &Paths) {
    let Some(pid) = get_running_pid(paths) else {
        let _ = fs::remove_file(&paths.pid_file);
        println!("[agy-daemon] Daemon is not running.");
        return;
    };

    println!("[agy-daemon] Stopping daemon (PID: {})...", pid);
    unsafe {
        kill(pid, 15); // SIGTERM
    }
    let mut alive = true;
    for _ in 0..15 {
        thread::sleep(Duration::from_millis(200));
        if unsafe { kill(pid, 0) != 0 } {
            alive = false;
            break;
        }
    }
    if alive {
        println!("[agy-daemon] Force killing unresponsive daemon...");
        unsafe {
            kill(pid, 9); // SIGKILL
        }
    }
    let _ = fs::remove_file(&paths.pid_file);
    println!("[agy-daemon] Daemon stopped.");
}

fn cmd_status(paths: &Paths) {
    let pid = get_running_pid(paths);
    let tasks = load_tasks(paths);
    let active_count = tasks
        .iter()
        .filter(|t| t.get_bool("enabled").unwrap_or(true))
        .count();

    println!("--------------------------------------------------");
    println!(" Antigravity Autonomous Background Daemon (v2)");
    println!("--------------------------------------------------");
    if let Some(p) = pid {
        println!("Status:       RUNNING (PID: {})", p);
    } else {
        println!("Status:       STOPPED");
    }
    println!("Tasks:        {} active / {} total", active_count, tasks.len());
    println!("Config Dir:   {}", paths.config_dir.display());
    println!("Tasks File:   {}", paths.tasks_file.display());
    println!("Log File:     {}", paths.log_file.display());
    println!("--------------------------------------------------");
    if let Ok(raw) = fs::read_to_string(&paths.log_file) {
        println!("Recent logs:");
        let lines: Vec<&str> = raw.lines().collect();
        let start = lines.len().saturating_sub(5);
        for line in &lines[start..] {
            println!("  {}", line);
        }
    }
}

fn generate_hex_token() -> String {
    let mut bytes = [0u8; 24];
    if let Ok(mut f) = File::open("/dev/urandom") {
        let _ = f.read_exact(&mut bytes);
    } else {
        let t = now_millis();
        for (i, b) in bytes.iter_mut().enumerate() {
            *b = ((t >> ((i % 8) * 8)) & 0xff) as u8;
        }
    }
    let mut out = String::with_capacity(48);
    for b in bytes {
        out.push_str(&format!("{:02x}", b));
    }
    out
}

fn cmd_task_add(paths: &Paths, args: &[String]) {
    let mut name = None;
    let mut command = String::new();
    let mut prompt = String::new();
    let mut project = String::new();
    let mut convo_id = env::var("AGY_CONVERSATION_ID").unwrap_or_default();
    let mut delay = None;
    let mut interval = None;
    let mut cron_expr = None;
    let mut github_pr = None;
    let mut github_issue = None;
    let mut watch_file = None;
    let mut battery_below = None;
    let mut webhook_port = None;
    let mut webhook_token = None;
    let mut wake_app = false;
    let mut json_out = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--name" if i + 1 < args.len() => {
                i += 1;
                name = Some(args[i].clone());
            }
            "--command" if i + 1 < args.len() => {
                i += 1;
                command = args[i].clone();
            }
            "--prompt" if i + 1 < args.len() => {
                i += 1;
                prompt = args[i].clone();
            }
            "--project" if i + 1 < args.len() => {
                i += 1;
                project = args[i].clone();
            }
            "--conversation-id" if i + 1 < args.len() => {
                i += 1;
                convo_id = args[i].clone();
            }
            "--delay" if i + 1 < args.len() => {
                i += 1;
                delay = Some(args[i].clone());
            }
            "--interval" if i + 1 < args.len() => {
                i += 1;
                interval = Some(args[i].clone());
            }
            "--cron" if i + 1 < args.len() => {
                i += 1;
                cron_expr = Some(args[i].clone());
            }
            "--github-pr" if i + 1 < args.len() => {
                i += 1;
                github_pr = Some(args[i].clone());
            }
            "--github-issue" if i + 1 < args.len() => {
                i += 1;
                github_issue = Some(args[i].clone());
            }
            "--watch-file" if i + 1 < args.len() => {
                i += 1;
                watch_file = Some(args[i].clone());
            }
            "--battery-below" if i + 1 < args.len() => {
                i += 1;
                battery_below = Some(args[i].clone());
            }
            "--webhook-port" if i + 1 < args.len() => {
                i += 1;
                webhook_port = Some(args[i].clone());
            }
            "--webhook-token" if i + 1 < args.len() => {
                i += 1;
                webhook_token = Some(args[i].clone());
            }
            "--wake-app" => wake_app = true,
            "--json" => json_out = true,
            _ => {}
        }
        i += 1;
    }

    let now = now_secs_f64();
    let mut trig = BTreeMap::new();
    if let Some(d) = delay {
        let sec = cron::parse_duration(&d).unwrap_or(60) as f64;
        trig.insert("type".into(), Json::Str("delay".into()));
        trig.insert("run_at".into(), Json::Num(now + sec));
        trig.insert("delay_sec".into(), Json::Num(sec));
    } else if let Some(iv) = interval.clone().filter(|_| github_pr.is_none() && github_issue.is_none() && watch_file.is_none() && battery_below.is_none()) {
        let sec = cron::parse_duration(&iv).unwrap_or(300) as f64;
        trig.insert("type".into(), Json::Str("interval".into()));
        trig.insert("interval_sec".into(), Json::Num(sec));
        trig.insert("last_run".into(), Json::Num(now));
    } else if let Some(c) = cron_expr {
        trig.insert("type".into(), Json::Str("cron".into()));
        trig.insert("cron".into(), Json::Str(c.trim().to_string()));
        trig.insert("last_cron_min".into(), Json::Num(0.0));
    } else if let Some(repo) = github_pr {
        let sec = cron::parse_duration(interval.as_deref().unwrap_or("180s")).unwrap_or(180) as f64;
        trig.insert("type".into(), Json::Str("github_pr".into()));
        trig.insert("repo".into(), Json::Str(repo));
        trig.insert("interval_sec".into(), Json::Num(sec));
    } else if let Some(repo) = github_issue {
        let sec = cron::parse_duration(interval.as_deref().unwrap_or("180s")).unwrap_or(180) as f64;
        trig.insert("type".into(), Json::Str("github_issue".into()));
        trig.insert("repo".into(), Json::Str(repo));
        trig.insert("interval_sec".into(), Json::Num(sec));
    } else if let Some(wf) = watch_file {
        let abs = fs::canonicalize(&wf).unwrap_or_else(|_| PathBuf::from(&wf));
        let sec = cron::parse_duration(interval.as_deref().unwrap_or("15s")).unwrap_or(15) as f64;
        trig.insert("type".into(), Json::Str("watch_file".into()));
        trig.insert("path".into(), Json::Str(abs.to_string_lossy().into_owned()));
        trig.insert("interval_sec".into(), Json::Num(sec));
    } else if let Some(bat) = battery_below {
        let lvl: i64 = bat.parse().unwrap_or(15);
        let sec = cron::parse_duration(interval.as_deref().unwrap_or("300s")).unwrap_or(300) as f64;
        trig.insert("type".into(), Json::Str("battery".into()));
        trig.insert("below_level".into(), Json::Num(lvl as f64));
        trig.insert("interval_sec".into(), Json::Num(sec));
    } else if let Some(wp) = webhook_port {
        let port: u16 = wp.parse().unwrap_or(45199);
        let tok = webhook_token.unwrap_or_else(generate_hex_token);
        trig.insert("type".into(), Json::Str("webhook".into()));
        trig.insert("port".into(), Json::Num(port as f64));
        trig.insert("token".into(), Json::Str(tok));
    } else {
        let msg = "Missing trigger. Provide --delay, --interval, --cron, --github-pr, --github-issue, --watch-file, --battery-below, or --webhook-port";
        if json_out {
            println!("{{\"error\": \"{}\"}}", msg);
        } else {
            println!("[agy-daemon] error: {}", msg);
        }
        process::exit(1);
    }

    let task_id = format!("task_{}", (now_millis() % 1_000_000) as u64);
    let task_name = name.unwrap_or_else(|| task_id.clone());

    let mut obj = BTreeMap::new();
    obj.insert("id".into(), Json::Str(task_id.clone()));
    obj.insert("name".into(), Json::Str(task_name.clone()));
    obj.insert("command".into(), Json::Str(command));
    obj.insert("prompt".into(), Json::Str(prompt));
    obj.insert("project".into(), Json::Str(project));
    obj.insert("conversation_id".into(), Json::Str(convo_id));
    obj.insert("wake_app".into(), Json::Bool(wake_app));
    obj.insert("trigger".into(), Json::Obj(trig.clone()));
    obj.insert("enabled".into(), Json::Bool(true));
    obj.insert("created_at".into(), Json::Num(now));

    let new_task = Json::Obj(obj);
    let mut tasks = load_tasks(paths);
    tasks.push(new_task.clone());
    save_tasks(paths, &tasks);

    if json_out {
        let mut out = BTreeMap::new();
        out.insert("status".into(), Json::Str("success".into()));
        out.insert("task".into(), new_task);
        println!("{}", Json::Obj(out).to_pretty_string());
    } else {
        println!("[agy-daemon] Task added: {} (ID: {})", task_name, task_id);
        if trig.get("type").and_then(|v| v.as_str()) == Some("webhook") {
            let port = trig.get("port").and_then(|v| v.as_i64()).unwrap_or(45199);
            let tok = trig.get("token").and_then(|v| v.as_str()).unwrap_or("");
            println!("[agy-daemon] POST http://127.0.0.1:{}/", port);
            println!("[agy-daemon] Include header X-AGY-Token: {}", tok);
        }
    }
}

fn cmd_task_list(paths: &Paths, args: &[String]) {
    let json_out = args.iter().any(|a| a == "--json");
    let active_only = args.iter().any(|a| a == "--active-only");
    let mut tasks = load_tasks(paths);
    if active_only {
        tasks.retain(|t| t.get_bool("enabled").unwrap_or(true));
    }
    if json_out {
        println!("{}", Json::Arr(tasks).to_pretty_string());
        return;
    }
    println!("Total scheduled tasks: {}", tasks.len());
    for t in &tasks {
        let id = t.get_str("id").unwrap_or("");
        let name = t.get_str("name").unwrap_or("");
        let status = if t.get_bool("enabled").unwrap_or(false) {
            "Active"
        } else {
            "Disabled"
        };
        let last_st = t.get_str("last_run_status").unwrap_or("never");
        let ttype = t
            .get("trigger")
            .and_then(|tr| tr.get_str("type"))
            .unwrap_or("unknown");
        println!("- [{}] {} | Status: {} | Last: {}", id, name, status, last_st);
        println!("  Trigger: {}", ttype);
        if let Some(c) = t.get_str("command").filter(|s| !s.is_empty()) {
            println!("  Command: {}", c);
        }
        if let Some(p) = t.get_str("prompt").filter(|s| !s.is_empty()) {
            println!("  AI Prompt: {}", p);
        }
        if let Some(pr) = t.get_str("project").filter(|s| !s.is_empty()) {
            println!("  Project: {}", pr);
        }
    }
}

fn cmd_task_modify(paths: &Paths, args: &[String], mode: &str) {
    let json_out = args.iter().any(|a| a == "--json");
    let target = args
        .iter()
        .find(|a| !a.starts_with('-'))
        .map(|s| s.as_str())
        .unwrap_or("");
    if target.is_empty() {
        eprintln!("[agy-daemon] Missing task id or name");
        process::exit(1);
    }

    let mut tasks = load_tasks(paths);
    let mut found = false;

    if mode == "remove" {
        let before = tasks.len();
        tasks.retain(|t| t.get_str("id") != Some(target) && t.get_str("name") != Some(target));
        found = tasks.len() < before;
    } else {
        for t in &mut tasks {
            if t.get_str("id") == Some(target) || t.get_str("name") == Some(target) {
                found = true;
                if mode == "pause" {
                    if let Some(obj) = t.as_obj_mut() {
                        obj.insert("enabled".into(), Json::Bool(false));
                    }
                } else if mode == "resume" {
                    if let Some(obj) = t.as_obj_mut() {
                        obj.insert("enabled".into(), Json::Bool(true));
                        obj.insert("executed".into(), Json::Bool(false));
                    }
                } else if mode == "run-now" {
                    let task_clone = t.clone();
                    let running = Arc::new(Mutex::new(HashSet::new()));
                    let lock = Arc::new(Mutex::new(()));
                    println!(
                        "[agy-daemon] Triggering immediate run for task [{}]...",
                        task_clone.get_str("id").unwrap_or("")
                    );
                    execute_task_async(paths.clone(), task_clone.clone(), running, lock);
                    thread::sleep(Duration::from_millis(200));
                    if json_out {
                        println!(
                            "{{\"status\":\"triggered\",\"id\":\"{}\"}}",
                            task_clone.get_str("id").unwrap_or("")
                        );
                    }
                    return;
                } else if mode == "logs" {
                    println!(
                        "Task: {} [{}]",
                        t.get_str("name").unwrap_or(""),
                        t.get_str("id").unwrap_or("")
                    );
                    println!(
                        "Last Status:   {}",
                        t.get_str("last_run_status").unwrap_or("none")
                    );
                    println!(
                        "Last Duration: {}s",
                        t.get_f64("last_run_duration").unwrap_or(0.0) as i64
                    );
                    let ts_str = t
                        .get_f64("last_run_ts")
                        .map(|v| cron::format_timestamp(v as i64))
                        .unwrap_or_else(|| "never".to_string());
                    println!("Last Run Time: {}", ts_str);
                    println!("Last Output:");
                    println!(
                        "{}",
                        t.get_str("last_output")
                            .unwrap_or("(no output recorded)")
                    );
                    return;
                }
                break;
            }
        }
    }

    if found {
        save_tasks(paths, &tasks);
        let msg = format!("Task {}d: {}", mode, target);
        if json_out {
            println!("{{\"status\":\"success\",\"message\":\"{}\"}}", msg);
        } else {
            println!("[agy-daemon] {}", msg);
        }
    } else {
        let msg = format!("Task not found: {}", target);
        if json_out {
            println!("{{\"status\":\"error\",\"message\":\"{}\"}}", msg);
        } else {
            println!("[agy-daemon] {}", msg);
        }
    }
}

fn print_help() {
    println!(
        "agy-daemon - Antigravity Autonomous Background Daemon & Task Manager (Rust)\n\
         Usage:\n\
           agy-daemon start [--foreground|-f]\n\
           agy-daemon stop | restart | status\n\
           agy-daemon task add|list|remove|pause|resume|run-now|logs [options]\n\
           agy-daemon add|list|remove|clear [options]"
    );
}

fn main() {
    let paths = Paths::resolve();
    let args: Vec<String> = env::args().skip(1).collect();
    if args.is_empty() {
        print_help();
        return;
    }

    match args[0].as_str() {
        "--daemon-child" => {
            let _ = fs::create_dir_all(&paths.config_dir);
            let _ = fs::write(&paths.pid_file, process::id().to_string());
            daemon_loop(paths);
        }
        "start" => {
            let fg = args[1..].iter().any(|a| a == "--foreground" || a == "-f");
            cmd_start(&paths, fg);
        }
        "stop" => cmd_stop(&paths),
        "restart" => {
            cmd_stop(&paths);
            thread::sleep(Duration::from_secs(1));
            cmd_start(&paths, false);
        }
        "status" => cmd_status(&paths),
        "add" => cmd_task_add(&paths, &args[1..]),
        "list" => cmd_task_list(&paths, &args[1..]),
        "remove" => cmd_task_modify(&paths, &args[1..], "remove"),
        "clear" => {
            save_tasks(&paths, &[]);
            if args[1..].iter().any(|a| a == "--json") {
                println!("{{\"status\":\"cleared\"}}");
            } else {
                println!("[agy-daemon] All scheduled tasks cleared.");
            }
        }
        "task" => {
            let sub = args.get(1).map(|s| s.as_str()).unwrap_or("");
            let rest = if args.len() > 2 { &args[2..] } else { &[][..] };
            match sub {
                "add" => cmd_task_add(&paths, rest),
                "list" => cmd_task_list(&paths, rest),
                "remove" => cmd_task_modify(&paths, rest, "remove"),
                "pause" => cmd_task_modify(&paths, rest, "pause"),
                "resume" => cmd_task_modify(&paths, rest, "resume"),
                "run-now" => cmd_task_modify(&paths, rest, "run-now"),
                "logs" => cmd_task_modify(&paths, rest, "logs"),
                _ => print_help(),
            }
        }
        _ => print_help(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_android_app_id_strictly() {
        assert!(is_valid_android_app_id("com.agy"));
        assert!(is_valid_android_app_id("com.agy.dev"));
        assert!(is_valid_android_app_id("org.example_1.app2"));

        assert!(!is_valid_android_app_id(""));
        assert!(!is_valid_android_app_id("com"));
        assert!(!is_valid_android_app_id(".com.agy"));
        assert!(!is_valid_android_app_id("com.agy."));
        assert!(!is_valid_android_app_id("com..agy"));
        assert!(!is_valid_android_app_id("1com.agy"));
        assert!(!is_valid_android_app_id("com.1agy"));
        assert!(!is_valid_android_app_id("com.agy-dev"));
        assert!(!is_valid_android_app_id("com.agy; id"));
        assert!(!is_valid_android_app_id("$(touch /tmp/x)"));
        assert!(!is_valid_android_app_id("`id`"));
        assert!(!is_valid_android_app_id("com.agy\nid"));
        assert!(!is_valid_android_app_id("com.agy'$(id)'"));
    }

    #[test]
    fn resolve_and_wake_cmd_reject_malicious_app_ids() {
        let prefix = Path::new("/data/user/0/com.agy/files/usr");
        assert_eq!(resolve_app_id(Some("com.agy.dev"), None, prefix), "com.agy.dev");
        assert_eq!(
            resolve_app_id(Some("com.agy; id"), Some("com.agy.dev"), prefix),
            "com.agy.dev"
        );
        assert_eq!(
            resolve_app_id(Some("$(touch /tmp/x)"), Some("bad;id"), prefix),
            "com.agy"
        );
        assert_eq!(
            resolve_app_id(Some("com.agy; id"), None, Path::new("/tmp/custom/usr")),
            ""
        );

        assert_eq!(
            build_wake_am_cmd("com.agy").as_deref(),
            Some("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p 'com.agy'")
        );
        assert_eq!(
            build_wake_am_cmd("com.agy.dev").as_deref(),
            Some("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p 'com.agy.dev'")
        );
        assert_eq!(build_wake_am_cmd("com.agy; id"), None);
        assert_eq!(build_wake_am_cmd("$(touch /tmp/x)"), None);
        assert_eq!(build_wake_am_cmd(""), None);
    }

    #[test]
    fn shell_quote_handles_special_chars() {
        assert_eq!(shell_quote("com.agy"), "'com.agy'");
        assert_eq!(shell_quote("a'b"), "'a'\\''b'");
        assert_eq!(shell_quote("$(id)`id`;\n"), "'$(id)`id`;\n'");
    }
}
