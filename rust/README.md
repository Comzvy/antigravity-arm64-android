# Antigravity Native Rust Runtime (`rust/`)

Zero-dependency, ARMv8.0-A (`-lse`) Rust workspace replacing Python/Bash runtime utilities and hot-path Java file/process/redaction/protocol operations:

- **`agy-daemon`** (`env/overlay/bin/agy-daemon`): Background scheduler, cron/interval/delay/file-watch/battery/GitHub/webhook task manager (< 3 MB RSS, 0% idle CPU), with strict Android package ID validation and POSIX shell-quoting for `rish` wake commands.
- **`agy-fix-paths`** (`env/overlay/bin/agy-fix-paths`): Single-pass recursive prefix & shebang rewriter (`$PREFIX`), zero subprocess forks.
- **`agy-notify`** (`env/overlay/bin/agy-notify`): Native Android status notification CLI (`rish` + `cmd notification` fallback), with POSIX shell-quoted `rish` arguments and atomic icon staging inside a `0755` `shell`-owned `/data/local/tmp/.agy_notify_shell` directory (symlink-safe).
- **`agy-upgrade`** (`env/overlay/bin/agy-upgrade`): Native state backup/restore/in-place APK upgrade manager with tar path-traversal verification and POSIX shell-quoted `rish pm install -r` invocation.
- **`libagy_native`** (`app/src/main/jniLibs/arm64-v8a/libagy_native.so`): Modular JNI native library (`sha256`, `process`, `env_tree`, `redact`, `remote_util`) plus an extensible feature registry (`src/features/mod.rs` exposed via `AgyNative.nativeDispatch(feature, action, payloadJson)` so new Rust features require zero new JNI glue).

## Build

```bash
bash modules/builder/00_build_rust.sh
```

## Tests

```bash
cargo test --manifest-path rust/Cargo.toml
```
