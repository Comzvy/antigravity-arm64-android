# Usage Guide

[README](../README.md) · [Architecture](architecture.md) · [Docs Index](README.md) · [Release Notes](../RELEASE_NOTES.md)

## 1. Install & First Launch

1. Download `antigravity-vX.Y.Z-arm64.apk` and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/Comzvy/antigravity-arm64-android/releases/latest) and verify with `sha256sum -c SHA256SUMS.txt` (see [`.github/SECURITY.md`](../.github/SECURITY.md#apk-signing--provenance-v2383) for SLSA provenance and signing certificate verification).
2. Install the APK (enable *Install unknown apps* if prompted). First launch extracts `$PREFIX` and verifies the core SHA-256 manifest.
3. Grant **All Files Access** so the agent and terminal can work in `/storage/emulated/0/` (grant **Microphone** for Voice Mode and **Camera** for Remote QR scanning if needed).
4. **No Google login required:** the core starts in local BYOK Gateway mode, so you can tap **Without Account** on the welcome screen and add a key in **Settings ➔ Account ➔ AI Models & API Keys**. Google sign-in is optional — only needed for Google-account models or **Hybrid** mode (**Use BYOK Only** and **Sign in with Google** switch between them at any time).

## 2. Terminal, `pkg` & Shared Storage (`noexec`)

Open the built-in terminal and bootstrap common CLI tools:

```bash
pkg update && pkg install git python nodejs bash
```

If you install global Node or Python packages, rewrite hardcoded shebangs once:

```bash
agy-fix-paths
```

> [!TIP]
> **Running scripts in `/storage/emulated/0/`:** Android mounts shared storage with `noexec`, so `./script.sh` fails with `Permission denied`. Always invoke scripts via their interpreter (`bash script.sh` or `python script.py`), and keep native compiled binaries inside `$PREFIX/bin` or `$HOME/`.
>
> For git repositories on shared storage, configure safe directory once:
> ```bash
> export GIT_CONFIG_NOSYSTEM=1
> git config --global --add safe.directory "$(pwd)"
> ```

## 3. Configuring BYOK Keys, Failover & Hybrid Orchestrator

1. Open **Settings ➔ Models & Usage** (or **Account**) ➔ **AI Models & API Keys**, or tap **Without Account** on the welcome screen (or **Use API Key** on inline sign-in prompts).
2. In **Edit Profile**, choose a provider preset (e.g., Gemini API, OpenRouter, Anthropic, Custom Anthropic, or Local Ollama), enter your API key/Base URL, tap **Test Connection** to discover supported models, and optionally adjust per-model **Max ctx** (`maxTokens`).
3. In **Profiles**, enable multiple profiles and press-and-hold any card to drag-and-drop reorder priority. When a profile hits quota limits or errors, Antigravity automatically fails over to the next healthy profile.
4. Open the **Local HF** tab to install `llama.cpp` and download/run offline ARM64 Hugging Face GGUF models directly on-device via managed `$PREFIX/bin/llama-server`.
5. Open the **Orchestrator** tab to enable **Hybrid Orchestrator**, pick any combination of **Google Account** and **Custom API Key** models for **Planner** and **Executor**, and inspect the live `Hybrid` pill in the composer.
6. *(Optional — Desktop & Paired Remote Desktop)* Tap **Export** in **Profiles** to save a passphrase-encrypted `agy-byok-bundle-v1` file (`PBKDF2-SHA256` + `AES-256-GCM`), then import it into the zero-dependency Node.js Desktop Companion BYOK Proxy — see [`tools/desktop-byok-proxy/README.md`](../tools/desktop-byok-proxy/README.md).

## 4. Managing Multiple Google Accounts

1. Open **Settings ➔ Account ➔ Google Accounts** (or tap **Saved Accounts** on the sign-in screen).
2. Tap **+ Add Account** to sign in with an additional Google account via Chrome Custom Tabs; returning from **Use BYOK Only** via **Sign in with Google** automatically resumes the saved active/previous Google account without a fresh login.
3. Inspect each account's isolated **Weekly** and **5-Hour** quota bars, and tap an account to switch immediately without restarting the core server.

## 5. Pairing Remote Desktop

1. Start Antigravity on your computer and open its Remote Control pairing QR code or link.
2. On Android, open **Settings ➔ Remote** (or **Settings ➔ Application ➔ Open Remote**).
3. Scan the QR code with your camera or paste the link, then use the **Android ⇄ Desktop** switcher to jump between local mobile projects and your desktop workspace.
4. *(Optional — Android API Keys on Remote Desktop)* Open the Remote Desktop Model Picker and enable **Android API Keys (BYOK)** using **Desktop Loopback** (1-tap automatic proxy over any network/5G) or **Direct LAN / Tailscale** (zero files written on Desktop).

## 6. Installing Skills, Plugins & MCP Servers

1. Open **Settings ➔ Skills & Plugins** (or type `/customizations` in chat to browse Marketplace).
2. Browse the 4 tabs (**Installed**, **Plugins**, **Skills**, **MCP**) featuring **18 non-Marketplace plugins**, **48 curated skills**, and **29 Android-ARM64-safe MCP servers** with automatic 15-category filter chips.
3. Install, configure, toggle, or uninstall extensions and MCP servers (`~/.gemini/config/mcp_config.json`, secret-redacted) anytime from the **Installed** tab (bi-directionally synced with Customizations and live ConnectRPC MCP state).

### MCP servers that run through `npx` (`Error: "npx" is not installed or not on PATH`)

MCP clients spawn servers with a minimal environment — usually no `LD_LIBRARY_PATH`, and a `PATH` that may only contain `/system/bin`. Under that environment both `npx` and `#!/usr/bin/env node` shebangs fail (`CANNOT LINK EXECUTABLE ... library "libz.so.1" not found`), so any catalogue entry whose command is `npx` cannot start.

Install the server globally and point the MCP entry at the launcher wrapper instead:

```bash
pkg install nodejs npm
npm install -g @modelcontextprotocol/server-github
```

Then set `command` to `$PREFIX/bin/agy-mcp-github` (shipped in `env/overlay/bin/`), keeping the token in `env`:

```json
{
  "mcpServers": {
    "github": {
      "command": "/data/user/0/com.agy/files/usr/bin/agy-mcp-github",
      "args": [],
      "env": {
        "GITHUB_PERSONAL_ACCESS_TOKEN": "ghp_...",
        "PATH": "/data/user/0/com.agy/files/usr/bin:/system/bin"
      }
    }
  }
}
```

`agy-mcp-github` derives `PREFIX` from its own location, exports `PATH`/`LD_LIBRARY_PATH`/`TMPDIR`, points Node at the bundled CA store (`$PREFIX/etc/tls/cert.pem`) so HTTPS calls do not fail with `unable to get local issuer certificate`, and execs `node` on the server entrypoint directly. The same pattern applies to other `npx`-based MCP servers — only the global package name and entrypoint path change.


## 7. Background Tasks (`agy-daemon`), Notifications (`agy-notify`) & Backups (`agy-upgrade`)

Schedule persistent jobs that run under the foreground service even when the screen is off:

```bash
# Check daemon status
agy-daemon status

# Schedule a recurring cron shell job
agy-daemon task add --name "Nightly Clean" --cron "0 3 * * *" --command "rm -rf ~/.gemini/tmp/*"

# Schedule a delayed AI prompt
agy-daemon task add --name "Review Code" --delay 30m --prompt "Check test results and summarize changes"

# Watch a file or monitor battery level
agy-daemon task add --name "Battery Alert" --battery-below 15 --command "agy-notify post -t 'Low Battery' -m 'Save your work'"

# List or inspect scheduled tasks, and manage notifications
agy-daemon task list
agy-notify cancel -t "Battery Alert"

# Back up / restore agent brain, skills, configs, and pkg manifests
# (credentials/tokens are excluded by default; pass --include-secrets to archive them)
agy-upgrade backup                                                     # app-private $HOME/agy-backups (in-place upgrades)
agy-upgrade backup /storage/emulated/0/Documents/antigravity-backup/latest.tar.gz  # survives app uninstall / clean install
agy-upgrade restore
```

## 8. Voice Mode, Mobile Controls & Optional Shizuku

- **Voice Input & TTS:** Tap the microphone button in the composer to dictate via Android `SpeechRecognizer` or cloud transcription.
- **Touch, Media Zoom & Terminal Shortcuts:** Pinch/wheel zoom, drag-pan, or double-tap any chat image or Mermaid diagram (with fullscreen lightbox and long-press popup suppression). Use the built-in mobile terminal toolbar, touch scroll, native in-place selection with floating Copy/Paste pill & Android ActionMode Paste, and `termux-clipboard-get` / `termux-clipboard-set` for quick copy/paste. Long-press any project folder to open **Project Settings**, toggle **Desktop Mode** under **Settings ➔ Appearance**, and use swipe-down gestures or Android hardware **Back** to dismiss sheets cleanly.
- **Agent Notifications & Clean Shutdown:** Enable agent alerts in Settings to receive desktop-style native Android notifications when an agent finishes or needs action (tap a notification to jump directly to that conversation). Tap **Stop** on the persistent monochrome Android notification to stop the core server, gateway, wake locks, and `agy-daemon` cleanly.
- **Shizuku (`rish`):** Start the [Shizuku](https://shizuku.rikka.app/) app on your device, then run `rish -c "pm list packages -3"` or `rish -c "logcat -d -t 100"` from the built-in terminal.

## Troubleshooting & Upgrades

- **Upgrading without losing data:** Releases `v2.38.3+` install directly over earlier `v2.38.3+` installs while preserving data. If upgrading from `<= v2.38.2` (legacy debug keystore), run `agy-upgrade backup` (or on `v2.40.3+` before any clean-install uninstall, pass a shared-storage path such as `agy-upgrade backup /storage/emulated/0/Documents/antigravity-backup/latest.tar.gz` since uninstalling deletes `$HOME`), uninstall the old app once, install **`v2.38.4+`** directly, and run `agy-upgrade restore`.
- **`Permission denied` running a script in `/storage/emulated/0/`:** Caused by Android's `noexec` mount flag on shared storage. Run `bash your_script.sh` or `python your_script.py` instead of `./your_script.sh`.
- **`rish: Server is not running`:** Open the Shizuku app and ensure its service is running and authorized for Antigravity (`com.agy`).
- **Remote Desktop shows offline recovery:** Verify the desktop Antigravity host is awake and connected to the internet, then tap retry on the recovery overlay.
