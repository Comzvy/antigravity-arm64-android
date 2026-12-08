# Contributing to Antigravity for Android

Thank you for your interest in contributing to **Antigravity for Android** (`Comzvy/antigravity-arm64-android`).

## Scope & Architecture Rules

Before making changes, keep these core constraints in mind:

1. **Android `minSdkVersion 24` (Android 7.0+):** Java code under `app/` compiles with `-source 1.8 -target 1.8`. Guard any Android API 26+/29+/30+ API calls behind `Build.VERSION.SDK_INT` checks.
2. **ARMv8.0-A Baseline (`-lse`):** Native Rust binaries under `rust/` must build from inside `rust/` (`cd rust && cargo build --release --target aarch64-linux-android`) so `rust/.cargo/config.toml` applies (`-C target-feature=-lse`, 0 LSE instructions, Bionic-only `NEEDED` libraries).
3. **Bionic vs. glibc Isolation:** Interactive terminal tools (`$PREFIX`) link against Android Bionic, while `language_server` runs under bundled `ld-linux-aarch64.so.1` + `modules/core/glibc/`. Never mix `LD_LIBRARY_PATH` or `LD_PRELOAD` across the two runtimes.
4. **Loopback Security Boundaries:** All local servers (`45157`, `45160`, `45162`) must bind strictly to `127.0.0.1`, authenticate mutating bridges/gateways with constant-time token checks, and never write secrets to `localStorage`, process argv, or unredacted logs.
5. **Documentation Sync:** Keep module `README.md` files (`app/`, `web/`, `rust/`, `env/`, `modules/*`) in sync whenever flags, interfaces, or file layouts change.
6. **Never Commit Secrets or Generated Artifacts:** Do not commit keystores, credentials, `web/generated/`, `build/`, `dist/`, or `__pycache__/`.

## Running Tests Locally

```bash
# Rust unit tests (5 crates)
cargo test --manifest-path rust/Cargo.toml

# Web bundle & patcher selftests
PYTHONDONTWRITEBYTECODE=1 bash web/tests/selftest.sh

# Desktop Companion BYOK proxy tests (Node.js >= 18)
node tools/desktop-byok-proxy/test.mjs

# Env pkg & termux-clipboard offline selftests
bash env/tests/selftest

# Full modular test suite (certificate expiry, core, patches, io, env, builder, web, proxy, optional Java, Rust, runner)
PYTHONDONTWRITEBYTECODE=1 bash test_all_modules.sh

# Build APK (dev edition com.agy.dev on port 45158)
PYTHONDONTWRITEBYTECODE=1 bash build.sh --dev
```

## Pull Requests

1. Fork the repository and create a focused branch from `main`.
2. Keep commits clean and scoped; include unit tests for non-trivial fixes or new logic.
3. Open a pull request against `main` — CI (`Run Automated Tests` and `Build Release APK`) runs automatically on every PR.

For security vulnerabilities, please follow [`SECURITY.md`](SECURITY.md) rather than opening a public issue or PR.
