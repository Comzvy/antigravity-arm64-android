# Antigravity Native Rust Runtime (`rust/`)

Zero-dependency, ARMv8.0-A (`-lse`) Rust workspace replacing Python/Bash runtime utilities and hot-path Java file/process/redaction/protocol operations:

- **`agy-daemon`** (`env/overlay/bin/agy-daemon`): Event-driven background scheduler and cron/interval/delay/file-watch/battery/GitHub/webhook task manager (< 3 MB RSS, 0% idle CPU / 0 idle wakeups). Uses a zero-dependency Linux `poll(2)` + `inotify` + `pipe2` self-pipe loop (`src/watcher.rs`) that sleeps indefinitely when 0 active tasks/fallback watchers exist or until the exact next task/cron deadline (`cron::next_match_unix_secs`), wakes immediately on `tasks.json` changes, local `watch_file` updates (with `statfs` FUSE/network interval fallback), and `SIGTERM`/`SIGINT`/`SIGHUP` signals (< 10 ms stop/reload latency). Includes strict Android package ID validation, POSIX shell-quoting for `rish` wake commands, cross-process `flock(LOCK_EX)` + PID-unique atomic `fsync`/rename persistence (`tasks.json`), corrupt-file backup preservation (`tasks.json.corrupt.<ts>`), synchronous `task run-now`, deduplicated `--daemon-child` logging with 2 MiB `daemon.log` -> `daemon.log.1` rotation, `curl -K -` stdin auth + lock-free GitHub polling, bounded webhook server (5s read/write timeouts, 16 KiB header / 64 KiB body caps, max 8 concurrent handlers with `503` backpressure), JSON nesting depth limit (64), per-task `AGY_TASK_TIMEOUT_SECS` process-group watchdog (`SIGTERM` → `SIGKILL`), `/proc/<pid>/cmdline` PID verification before signaling in `stop`, and `--version`/`-V`.
- **`agy-fix-paths`** (`env/overlay/bin/agy-fix-paths`): Single-pass recursive prefix & shebang rewriter (`$PREFIX`), zero subprocess forks, with 16 MiB size cap, 8 KiB binary NUL-byte header probe, `#!/usr/bin/env -S ...` preservation, `--version`/`-V`, `--help`/`-h`, and exit-2 rejection for unknown flags.
- **`agy-notify`** (`env/overlay/bin/agy-notify`): Native Android status notification CLI (`rish` + `cmd notification` fallback), with POSIX shell-quoted `rish` arguments, atomic icon staging inside a `0755` `shell`-owned `/data/local/tmp/.agy_notify_shell` directory (symlink-safe), both `cancel <tag>` and `cancel -t|--tag <tag>`, and `--version`/`-V`.
- **`agy-upgrade`** (`env/overlay/bin/agy-upgrade`): Native state backup/restore/in-place APK upgrade manager writing `0700`/`0600` archives to app-private `$HOME/agy-backups` by default (while preserving legacy `/storage/emulated/0/Documents/antigravity-backup` restore lookup and advising a shared-storage path before clean-install uninstalls), with pure-Rust tar header/symlink/hardlink/device/FIFO validation (supporting ustar, GNU LongName/LongLink, PAX headers, and safe `<home>/.gemini/` plugin symlinks), default credential/secret exclusion (`*oauth*`, `*token*`, `agy-google-accounts.json`, `mcp_config.json`, `local_llm_config.json`, `.bash_history`, `*.pem`, `*.key`) with opt-in `--include-secrets` (emitting explicit plaintext warnings), POSIX shell-quoted `rish pm install -r` with non-zero exit-code propagation (and `pkg install` exit propagation on restore), strict `restore` flag validation, and `--version`/`-V`.
- **`libagy_native`** (`app/src/main/jniLibs/arm64-v8a/libagy_native.so`): Modular JNI native library (`sha256`, `process`, `env_tree`, `redact`, `remote_util`) using UTF-16 JNI (`NewString`/`GetStringChars`/`ReleaseStringChars`), heap-allocated 128 KiB streaming `sha256_file` buffer (JNI thread-stack safe), bounded 8 KiB binary + 16 MiB size probes & `#!/usr/bin/env -S` shebang preservation in `env_tree`, `-`/`_` prefix-aware secret/header redaction in `redact` (`X-API-Key`, `X-Auth-Token`, `Set-Cookie`, `google_api_key`, `my_secret`, etc.), exact NUL-delimited executable/loader matching in `kill_orphan_cores`, plus an extensible feature registry (`src/features/mod.rs` exposed via `AgyNative.nativeDispatch(feature, action, payloadJson)` so new Rust features require zero new JNI glue).

## Build

```bash
bash modules/builder/00_build_rust.sh
```

## Tests

```bash
cargo test --manifest-path rust/Cargo.toml
```
