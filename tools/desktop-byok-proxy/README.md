# Antigravity Desktop Companion BYOK Proxy

Zero-dependency **Node.js (>= 18)** loopback hybrid proxy that lets **Antigravity Desktop** and **Paired Remote Desktop** (`BACKEND_TYPE_REMOTE_CONTROL`) run your Android BYOK / Custom API Key profiles locally on Desktop **without patching the Desktop binary** and **without breaking Google OAuth** (required for Remote Desktop Relay).

## How It Works

Antigravity's `language_server` natively honors `CLOUD_CODE_URL=http://127.0.0.1:<port>/cloudcode`. This companion proxy mirrors Android's `CloudCodeHybridProxy` + `GeminiWireTranslator`:

- **Google Models & OAuth Passthrough:** Every Google model call, `loadCodeAssist`, quota query, and `Authorization: Bearer ...` OAuth header passes straight through to `https://daily-cloudcode-pa.googleapis.com` (with fallback to `https://cloudcode-pa.googleapis.com`). Tokens and keys are never stripped or logged.
- **BYOK Slot Injection (`M1500..M1649`):** Intercepts `/v1internal:fetchAvailableModels` and injects your enabled Android BYOK models (`agy-byok::*`, including `::effort=` thinking tiers and synthetic `gemini-pro-orchestrator-hybrid` on `M1650`) into deterministic placeholder slots matching your Android `slotMap`.
- **Multi-Protocol Wire Translation & Auto-Failover:** Translates CloudCode/Gemini inference requests (`generateContent`, `streamGenerateContent`, `countTokens`) to **OpenAI-compatible** (OpenRouter, OpenAI, DeepSeek, Groq, xAI, Mistral, Ollama/Custom), **Anthropic** (`/v1/messages` with `x-api-key` + `anthropic-version`), and **direct Gemini** (`/v1beta`) upstreams — including SSE streaming, tool calling, system instructions, thinking/effort mapping, and health-aware cooldown failover.

## Prerequisites

- **Node.js 18 or newer** (`node -v`). No `npm install` or external packages required.

## Step-by-Step Setup (Android -> Desktop -> Paired Remote Desktop)

### 1. Export Your BYOK Profiles on Android

1. Open **Antigravity for Android** -> **Settings -> Account -> AI Models & API Keys**.
2. In the **Profiles** tab, tap **Export**.
3. Enter a strong passphrase (recommended — encrypts with `PBKDF2-SHA256` 200,000 iterations + `AES-256-GCM`) and save or copy the `agy-byok-bundle-v1` JSON file.
4. Transfer the bundle file to your Desktop machine.

### 2. Import the Bundle on Desktop

```bash
node tools/desktop-byok-proxy/cli.mjs import ./agy-byok-bundle.json
```

You will be prompted securely for the passphrase (or set `AGY_BYOK_PASSPHRASE` / `--passphrase`). The imported config and `slotMap` are stored with **`0600`** permissions on Linux/macOS at:

- Linux/macOS: `~/.config/agy-desktop-byok/config.json`
- Windows: `%APPDATA%\agy-desktop-byok\config.json`

Verify your active slots:

```bash
node tools/desktop-byok-proxy/cli.mjs models
```

### 3. Start the Proxy & Antigravity Desktop

**Linux / macOS:**

```bash
bash tools/desktop-byok-proxy/start-desktop.sh
```

**Windows (PowerShell):**

```powershell
powershell -ExecutionPolicy Bypass -File tools\desktop-byok-proxy\start-desktop.ps1
```

**Manual / Headless Start:**

```bash
node tools/desktop-byok-proxy/cli.mjs start --port 45169
# In another shell:
CLOUD_CODE_URL=http://127.0.0.1:45169/cloudcode antigravity
```

Check proxy status anytime (never leaks secrets):

```bash
curl http://127.0.0.1:45169/health
```

### 4. Use with Paired Remote Desktop

1. Sign in to the same Google account on Antigravity Desktop (launched via step 3) so the Remote Desktop Relay stays connected via Google OAuth.
2. On Antigravity Android, pair with your Desktop (**Remote Desktop** / `BACKEND_TYPE_REMOTE_CONTROL`).
3. Select either Google models or your Custom API Key models (`M1500..M1649`) — Desktop executes BYOK models locally through the companion proxy while Google models and the Remote Desktop Relay remain unaffected.

## CLI Reference

| Command | Description |
| --- | --- |
| `node cli.mjs import <file\|-> [--passphrase ...] [--config <dest>] [--enable]` | Import encrypted/plaintext `agy-byok-bundle-v1` or raw `config_json_v1` |
| `node cli.mjs start [--port 45169] [--config <path>] [--upstream <urls>]` | Start strict-loopback HTTP proxy on `127.0.0.1:<port>` |
| `node cli.mjs models [--config <path>] [--json]` | List active BYOK models and `M1500..M1649` slot assignments |
| `node cli.mjs export [file\|-] [--plain] [--passphrase ...] [--config <path>]` | Re-export stored profiles as `agy-byok-bundle-v1` |

Environment variables: `AGY_BYOK_PROXY_PORT`, `AGY_BYOK_CONFIG_PATH`, `AGY_BYOK_CONFIG_DIR`, `AGY_BYOK_PASSPHRASE`, `AGY_CLOUDCODE_UPSTREAM`, `ANTIGRAVITY_DESKTOP_BIN`.

## Bundle Format (`agy-byok-bundle-v1`)

Plaintext envelope:

```json
{
  "format": "agy-byok-bundle-v1",
  "version": 1,
  "encrypted": false,
  "exportedAt": "2026-12-08T00:00:00.000Z",
  "config": { "schemaVersion": 2, "enabled": true, "profiles": [] },
  "slotMap": { "agy-byok::auto::gpt-4.1": 1500 }
}
```

Encrypted envelope (WebCrypto-compatible `PBKDF2-SHA256` + `AES-256-GCM`, no AAD, 16-byte auth tag appended to ciphertext, inner UTF-8 JSON `{"config":...,"slotMap":...}`):

```json
{
  "format": "agy-byok-bundle-v1",
  "version": 1,
  "encrypted": true,
  "exportedAt": "2026-12-08T00:00:00.000Z",
  "kdf": "PBKDF2-SHA256",
  "iterations": 200000,
  "salt": "<base64 16B>",
  "cipher": "AES-256-GCM",
  "iv": "<base64 12B>",
  "ciphertext": "<base64 ciphertext+16B_tag>"
}
```

## Security Model

- **Strict Loopback Binding:** Refuses non-loopback hosts (`0.0.0.0`, LAN IPs). Binds strictly to `127.0.0.1` (or `::1`).
- **Secret Storage:** Imported configs and exported files are written atomically with `0600` POSIX permissions inside a `0700` directory.
- **No Secret Logging:** `/health` and proxy logs never output OAuth `Authorization` headers, API keys, or custom secret headers.

## Running Automated Tests

```bash
node tools/desktop-byok-proxy/test.mjs
```
