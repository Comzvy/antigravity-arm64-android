<div align="center">
  <img src="docs/assets/logo.png" alt="Antigravity for Android" width="72" />
  <h1>Antigravity for Android</h1>
  <p>
    Run the <strong>Antigravity AI coding agent on Android</strong> (ARM64 APK).<br />
    Antigravity <strong>v2.37.0</strong> (Linux ARM64) runs natively on Android Bionic — no PRoot, chroot, or root.
  </p>
  <p>
    <a href="https://github.com/Comzvy/antigravity-arm64-android/releases/latest"><img src="https://img.shields.io/github/v/release/Comzvy/antigravity-arm64-android?style=flat-square&color=38bdf8" alt="Release" /></a>
    <a href="https://github.com/Comzvy/antigravity-arm64-android/actions/workflows/build-and-release.yml"><img src="https://img.shields.io/github/actions/workflow/status/Comzvy/antigravity-arm64-android/build-and-release.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
    <img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square" alt="Android 7.0+" />
    <img src="https://img.shields.io/badge/ARM64-v8.0%2B-6366F1?style=flat-square" alt="ARM64 v8.0+" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-F59E0B?style=flat-square" alt="License" /></a>
  </p>
  <p>
    <strong><a href="https://github.com/Comzvy/antigravity-arm64-android/releases/latest">Download APK</a></strong>
    &nbsp;·&nbsp;
    <a href="#features">Features</a>
    &nbsp;·&nbsp;
    <a href="#quick-start">Quick Start</a>
    &nbsp;·&nbsp;
    <a href="#build-from-source">Build</a>
    &nbsp;·&nbsp;
    <a href="RELEASE_NOTES.md">Release Notes</a>
  </p>
</div>

<br />

<p align="center">
  <img alt="Antigravity for Android interface" src="docs/assets/hero_dark.png" width="100%" />
</p>

## Features

At a glance:

| Area | What you get | Where to find it |
| :--- | :--- | :--- |
| Native core | Antigravity v2.37.0 agent running natively on Android | Starts automatically |
| AI providers (BYOK) | Gemini, OpenAI, Claude, OpenRouter, Groq, DeepSeek, custom endpoints with auto-failover | **Settings ➔ Models & Usage** (or **Account**) ➔ **AI Models & API Keys** |
| Google accounts (`main`) | Multiple Google sign-ins with real-time quota & failover | **Settings ➔ Account** ➔ **Google Accounts (Auto-Switch)** |
| Remote Desktop | Control a desktop Antigravity workspace from your phone | **Settings ➔ Remote** (and **Settings ➔ Application**) |
| Terminal & packages | PTY bash shell, `pkg` package manager, git/python/node | Built-in terminal |
| Background tasks | `agy-daemon` scheduler (cron, interval, file watch, battery, GitHub PRs) | Terminal: `agy-daemon` |
| Skills & Plugins | One-tap catalogue (10 plugins, 23 skills) | **Settings ➔ Skills & Plugins** (or `/customizations`) |
| Voice | Speech-to-text and text-to-speech | Composer mic button |
| Shizuku | Optional elevated ADB shell (`rish`) | Terminal: `rish -c "..."` |

## Download

Get the latest release from [GitHub Releases](https://github.com/Comzvy/antigravity-arm64-android/releases/latest):

| File | Details |
| :--- | :--- |
| **`antigravity-vX.Y.Z-arm64.apk`** | Production release (~125 MB, `com.agy`, port `45157`, Android 7.0+ ARM64) |
| **`SHA256SUMS.txt`** | SHA-256 checksum for package verification |

Verify the download:

```bash
sha256sum -c SHA256SUMS.txt
```

> [!NOTE]
> **Seamless upgrades:** Signed with the repository keystore — installs directly over earlier `v2.x` builds without losing local data.

## Requirements

| Requirement | Details |
| :--- | :--- |
| **OS** | Android 7.0+ (API 24) |
| **Architecture** | ARM64 (`aarch64` / ARMv8.0-A+, LSE/SIMD emulated via `liblse_compat.so`) |
| **Storage** | ~125 MB APK plus space for the extracted Bionic runtime & packages |
| **Optional** | [Shizuku](https://shizuku.rikka.app/) for elevated ADB shell (`rish`) |

## Quick Start

1. Download `antigravity-v2.37.0-arm64.apk` from the [latest release](https://github.com/Comzvy/antigravity-arm64-android/releases/latest) (installs cleanly over existing `v2.x` builds).
2. Grant **All Files Access**, and **Microphone** if using voice mode (optional: Shizuku).
3. Install CLI tools inside the built-in terminal:
   ```bash
   pkg update && pkg install git python nodejs bash
   ```
4. Configure BYOK API keys under **Settings ➔ Models & Usage** (or **Account**) ➔ **AI Models & API Keys**, browse extensions under **Settings ➔ Skills & Plugins**, or pair a computer under **Settings ➔ Remote**.

## Feature Details

### Native Antigravity Core (No PRoot, No Root)
- Runs the official Linux ARM64 `language_server` (Antigravity **v2.37.0**) directly on Android, using a bundled glibc loader. There is no PRoot, chroot, or root, so it starts fast and avoids translation overhead.
- **Works on older CPUs:** `liblse_compat.so` emulates ARMv8.1+ instructions (LSE atomics, RDM, DotProd, LRCPC, FCMA) through a `SIGILL` handler, so ARMv8.0-A phones (for example Cortex-A53, Snapdragon 680/685) do not crash.
- **Android compatibility patches** (`modules/patches/`): the binary is patched to fit Android's seccomp rules (`faccessat2` → `faccessat`, `fchmodat2` → `fchmodat`), the Bionic filesystem layout (`/etc/resolv.conf`, PTY shell path), and in-process command execution without user namespaces.
- **Integrity checks:** every runtime file is verified with SHA-256 manifests at install time.
- **Stays alive in the background:** a foreground service with wake/Wi-Fi locks keeps the agent working when the screen is off. The persistent notification has a **Stop** button that shuts down the core, gateway, and daemon cleanly.

### Multi-Provider AI Gateway (BYOK)
- Open **Settings ➔ Models & Usage** (or **Account**) ➔ **AI Models & API Keys**, or tap **Use API Key** on the sign-in screen.
- Bring your own API keys for **Google Gemini, OpenAI, Anthropic Claude, OpenRouter, Groq, DeepSeek**, or any **OpenAI- or Anthropic-compatible** endpoint.
- **Multiple profiles with automatic failover:** save several keys or providers, order them by priority, and when one runs out of credit or returns errors the app switches to the next one (with cooldown, sticky promotion, and live health status).
- **Protocol translation:** a local gateway (`127.0.0.1:45160`) exposes `/v1/chat/completions`, `/v1/messages`, and `/v1beta/...` and translates between OpenAI and Anthropic formats, including streaming (SSE).
- Keys are stored only on the device (app-private storage) and are never sent anywhere except the provider you choose.

### Google Multi-Account Sign-In
*(available on `main`, upcoming release)*
- Manage accounts from **Settings ➔ Account ➔ Google Accounts (Auto-Switch)** or the **Saved Accounts** button on the sign-in screen.
- Sign in with more than one Google account through Chrome Custom Tabs, monitor real-time quota, and switch, reorder, or remove accounts.
- When one account hits its quota, the next account is used automatically.
- Tokens are kept in a private `0600` vault on the device (`agy-google-accounts.json`).

### Remote Desktop
- Pair with Antigravity on your computer from **Settings ➔ Remote**, by scanning the QR code with the camera or pasting the remote-control link.
- Switch between the **Android** and **Desktop** workspaces with one tap, and run desktop projects from your phone.
- OAuth sessions refresh automatically, so you do not need to sign out and back in after a restart. The app checks whether the desktop is offline first and shows a recovery screen if it is.
- Each desktop gets isolated storage. Traffic goes through Antigravity's cloud relay over a local multiplexed WebSocket (`127.0.0.1:45162`).

### Built-in Terminal & Linux Userland
- Full **PTY bash shell** with `xterm-256color`, running in a self-contained Bionic `$PREFIX` (`<app-files>/usr`) that is extracted on first launch.
- **`pkg` package manager** (pure Bash/AWK, Termux-compatible repositories): `pkg install git python nodejs bash`, `pkg search`, `pkg remove`, `pkg selftest`.
- Hardcoded Termux paths, shebangs, and symlinks are rewritten automatically. Run `agy-fix-paths` after `pip`/`npm` global installs.
- The agent can run commands, edit files, and use git in your projects under `/storage/emulated/0/` (the default project folder).

### Native Rust Tools
Small native binaries for ARMv8.0-A that replace the earlier Python/Bash tools:

| Tool | Purpose |
| :--- | :--- |
| `agy-daemon` | Background task scheduler: delay, interval, cron, file-watch, battery-level, GitHub PR, and webhook triggers (< 3 MB RAM, 0% idle CPU). Runs AI prompts or shell commands. |
| `agy-notify` | Post or cancel Android status-bar notifications from the terminal. |
| `agy-fix-paths` | Rewrites `$PREFIX` paths and shebangs in one pass. |
| `agy-upgrade` | Backs up and restores app state and handles in-place APK upgrades. |
| `libagy_native.so` | JNI accelerator for SHA-256, process cleanup, env setup, and log redaction, with Java fallbacks. |

Example:
```bash
agy-daemon task add --name "Nightly Clean" --cron "0 3 * * *" --command "rm -rf ~/.gemini/tmp/*"
agy-notify post -t "Build Finished" -m "Tests passed"
```

### Skills & Plugins Catalogue
- A built-in catalogue of **10 plugins and 23 skills** with one-tap install and uninstall from **Settings ➔ Skills & Plugins** or the `/customizations` Marketplace view (synced bi-directionally with the **Customizations ➔ Installed** tab on `main`).
- Archives are extracted with path-traversal protection. Optional tools such as the `rtk` ARM64 binary are installed automatically.

### Voice Mode
- **Speech-to-text:** on-device Android `SpeechRecognizer` (streaming), or cloud transcription through Whisper (OpenAI/Groq) or Gemini with 16 kHz PCM capture.
- **Text-to-speech:** reads replies aloud with native Android TTS.

### Mobile-Friendly Interface
- Touch-optimized workbench: bottom sheets, larger tap targets, a touch model picker, and IME-safe composer `+` menus that avoid soft-keyboard focus conflicts.
- Long-press a project folder to open **Project Settings**. The folder picker starts at `/storage/emulated/0/`.
- **Desktop Mode** toggle (**Settings ➔ Appearance**) for the full desktop layout on tablets, foldables, and portrait phones (`main`).
- Light/dark/system theme kept in sync across the WebView, system bars, and launcher icon. The hardware Back button works smartly, and files download to the Downloads folder.

### Shizuku Integration (Optional)
- With [Shizuku](https://shizuku.rikka.app/) running, the agent and terminal can use an elevated ADB shell (`uid=2000`) through `rish`: install APKs (`pm`), read `logcat`, use `dumpsys`, and access `Android/data`.
- The local gateway also offers `notify`, `clipboard`, `vibrate`, `toast`, `open_url`, and `system_info` helpers to the agent.

### Privacy & Security
- Everything runs locally on loopback (`127.0.0.1`). The JavaScript bridge requires a token, and logs are redacted before they are stored.
- Release APKs are signed with the same keystore, so updates install over each other and keep your data. Every release ships `SHA256SUMS.txt`.

## Build from Source

```bash
bash build.sh            # dist/antigravity.apk (production, com.agy, port 45157)
                         # CI renames the release asset to antigravity-v<APP_VERSION_NAME>-arm64.apk
bash build.sh --dev      # dist/antigravity-dev.apk
bash test_all_modules.sh # full modular & live core test suite
```

## Structure

| Directory | Purpose |
| :--- | :--- |
| [`.github/`](.github/) | CI build workflow and release-notes generator |
| [`app/`](app/) | Android host — Activities, WebView bridge, AI router, Remote Desktop, multi-account OAuth, `CatalogueManager`, foreground service |
| [`web/`](web/) | Workbench UI bundle and modular JS patches |
| [`modules/`](modules/) | APK builder, runtime packager, ELF binary patchers, standalone runner |
| [`env/`](env/) | Bionic userspace bootstrap, `pkg` package manager, overlay scripts, and `liblse_compat.so` |
| [`rust/`](rust/) | Native Rust tools (`agy-daemon`, `agy-notify`, `agy-fix-paths`, `agy-upgrade`) and the `libagy_native.so` JNI library |
| [`config/`](config/) | Version, build, and runtime constants |
| [`docs/`](docs/) | Logo and screenshot assets |

---

<p align="center">
  <sub>Maintained by <a href="https://github.com/Comzvy">Comzvy</a> · Licensed under <a href="LICENSE">Apache-2.0</a></sub>
</p>
