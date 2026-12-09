# APK Build Pipeline (`modules/builder`)

Standalone Android APK compiler and packager that runs cleanly on Linux CI or on-device ARM64 Linux without Gradle or Android Studio. `build_apk.sh` drives standard Android SDK binaries (`aapt`, `javac`, `d8` via `r8.jar`, `zipalign`, `apksigner`) across nine stages.

## Build Stages

| Stage | Script | Inputs | Outputs | Role |
| :--- | :--- | :--- | :--- | :--- |
| **00** | `00_build_rust.sh` | `rust/` workspace | `env/overlay/bin/{agy-daemon,agy-fix-paths,agy-notify,agy-upgrade}`, `app/src/main/jniLibs/arm64-v8a/libagy_native.so` | Compiles ARMv8.0-A (`-lse`) Rust binaries & JNI library and refreshes `env/dist/env`. |
| **01** | `01_gen_config.py` | `config/app.env`, `AndroidManifest.xml` | `build/gen/**/BuildConfig.java`, `build/res/values/gen.xml`, `build/AndroidManifest.xml` | Injects version constants, ports, and dev/release package ID (`com.agy` / `com.agy.dev`). |
| **02** | `02_r_java.sh` | `AndroidManifest.xml`, `app/src/main/res`, `build/res` | `build/gen/**/R.java` | Generates resource IDs with `--auto-add-overlay`. |
| **03** | `03_compile_java.sh` | `@build/java_sources.txt`, `tools/android.jar` | `build/obj/**/*.class` | Compiles Java 8 bytecode using an `@argfile` to avoid `ARG_MAX`. |
| **04** | `04_dex.sh` | `@build/class_files.txt`, `tools/r8.jar`, `tools/android.jar` | `build/dex/classes.dex` | Compiles classes to Dalvik bytecode (`--min-api 24`). |
| **05** | `05_stage_assets.py` | `modules/core`, `modules/patches`, `web/`, `env/dist/env/`, `app/src/main/assets/` | `build/staging/assets/{runtime,web,env,remote,...}` | Stages patched `language_server` runtime, runs `web/build.sh` (excluding dev files such as `main.js`, `src/`, `tests/`, `patch_main.py`, `src.manifest`), copies `env`, and copies `app/src/main/assets/*` (e.g. `remote/byok-proxy.mjs`). |
| **06** | `06_package.sh` | Resources, `classes.dex`, `build/staging/assets/`, `$PROJECT_ROOT/app/src/main/jniLibs/` | `build/unaligned.apk` | Packages base APK, JNI `.so` libraries (`lib/arm64-v8a/`, resolved via `$PROJECT_ROOT` for custom `BUILD_DIR` safety), and compressed archives/media verbatim (`ZIP_STORED`). |
| **07** | `align.py` | `build/unaligned.apk` | `build/aligned.apk` | 4-byte ZIP alignment (4096-byte for `.so`) using `zipalign` or Data-Descriptor-safe streaming Python fallback. |
| **08** | `08_sign.sh` | `build/aligned.apk`, `$AGY_KEYSTORE_PATH` (or `tools/debug.keystore` for local dev) | `dist/antigravity.apk` (or `antigravity-dev.apk`) | Signs APK with v2 and v3 schemes only via `apksigner` (`--v1-signing-enabled false`, passwords passed via `env:` instead of argv); supports `AGY_KEYSTORE_PATH`, `AGY_KEY_ALIAS`, `AGY_STORE_PASS`, `AGY_KEY_PASS`, fail-closed `AGY_REQUIRE_RELEASE_KEYSTORE=1`, and `AGY_EXPECTED_CERT_SHA256` verification. |
| **09** | `09_verify.sh` | `dist/*.apk` | Verification stdout | Confirms signature and archive integrity with `apksigner verify`. |

## Usage

```bash
bash modules/builder/build_apk.sh            # Production APK (com.agy, dist/antigravity.apk)
bash modules/builder/build_apk.sh --dev      # Dev APK (com.agy.dev, dist/antigravity-dev.apk)
bash modules/builder/tests/run_all.sh        # Builder module checks
```
