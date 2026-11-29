# Antigravity Native Rust Runtime (`rust/`)

Zero-dependency, ARMv8.0-A (`-lse`) Rust workspace replacing Python/Bash runtime utilities and hot-path Java file/process operations:

- **`agy-daemon`** (`env/overlay/bin/agy-daemon`): Background scheduler, cron/interval/delay/file-watch/battery/GitHub/webhook task manager (< 3 MB RSS, 0% idle CPU).
- **`agy-fix-paths`** (`env/overlay/bin/agy-fix-paths`): Single-pass recursive prefix & shebang rewriter (`$PREFIX`), zero subprocess forks.
- **`agy-notify`** (`env/overlay/bin/agy-notify`): Native Android status notification CLI (`rish` + `cmd notification` fallback).
- **`libagy_native`** (`app/src/main/jniLibs/arm64-v8a/libagy_native.so`): JNI native library accelerating SHA-256 verification, `/proc` orphan core cleanup, and single-pass env tree preparation (symlinks, shebangs, prefixes).

## Build

```bash
bash modules/builder/00_build_rust.sh
```

## Tests

```bash
cargo test --manifest-path rust/Cargo.toml
```
