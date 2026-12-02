# Antigravity Web Workbench (`web/`)

React/TypeScript SPA web workbench packaged into Android `assets/web/`, served from local asset cache under `https://127.0.0.1:<port>/`, and bridged to native Android APIs via `window.Android`.

## Layout

| Path | Purpose |
| :--- | :--- |
| `build.sh` | Concatenates fragments from `src.manifest` into `web/generated/**`, runs `patch_main.py` (or `patch_main.js` on hosts without Python 3) against a staged copy of `main.js`, and validates every output with `node --check`. |
| `patch_main.py` / `patch_main.js` | Non-destructive patchers (with identical behavior) injecting **Desktop Mode** into Appearance, **Desktop Portrait UX** (`__agDesktopPortraitPatch` — responsive sidebar/aux-pane, touch ergonomics, narrow portrait Settings), **Customizations Store Bridge** (`__agCustomizationsStorePatch` exposing `window.__agCustomizationsStore`), **External File Open / APK Install** (`__agOpenExternalFilePatch`), **Terminal `NOT_FOUND` Guard** (`__agTerminalNotFoundPatch`), **Android Voice Input** (`__agVoiceBridge`), **AudioWorklet/getUserMedia** fixes (`__agVoiceMicWorkletPatch`), **Onboarding/No-Sandbox** mobile presets, **MCP/Plugins fallback** (`__agMcpPluginsFallback`), **Remote Startup** (`__agRemoteStartupPatch`), **Stream Resync** (`__agStreamResyncPatch`), **Composer `+` IME Focus Fix** (`__agComposerPlusPatch`), **Default Project Directory** (`/storage/emulated/0`, `__agDefaultProjectDirPatch`), **Mobile Project Settings** (`__agMobileProjectSettingsPatch`), **Remote Top-Bar Avatar Spacer Removal** (`__agRemoteAvatarSpacerPatch`), **Google Accounts Weekly/5-Hour Quota & Seamless Switch Hooks** (`__agGoogleAccountsPatch`), and **Hybrid Custom API Key Section** (`__agHybridModelsPatch` — dedicated Custom API Key section in Model Picker while Google Account stays active). |
| `index.html` | App entry HTML loading boot guards, modular `generated/patches/*.js`, `generated/bridge.core.js`, deferred `prism_bundle.js`, and patched `generated/main.js`. |
| `src/boot/` | `custom-elements-guard.js` and `theme-bootstrap.js` (`matchMedia` dark/light hook). |
| `src/core/` | `window.process` polyfill, ConnectRPC `fetch` rewrite (`fetch-rewrite.js`), CSRF injection, and endpoint discovery. |
| `src/patches/` | Modular UI/UX enhancements styled with native Antigravity CSS tokens (`--primary`, `--card`, `--text-sm`, `--text-xs` scaling with Appearance): `web_optimizations/` (`taps.js` incl. composer `+` touch/IME stabilization, `viewport.js`, `gpu.js`, `mobile-ux.js`), `touch_model_menu/`, `theme_sync/`, `ai_models_menu/` (multi-profile BYOK manager with priority ordering, live health/cooldown status, and auto-failover settings), `google_accounts/` (multi-account Google OAuth manager with manual switching, add/remove, and live per-model quota viewing), `catalogue/` (bi-directionally synced with Customizations → Installed tab for plugins, skills, and plugin-provided skills), `remote_desktop/` (Settings ➔ Remote `Android` ⇄ `Desktop` Workspace Switcher, `MessagePortTransport` loopback WebSocket bridge, offline guards & recovery overlay, auto-discovery & live QR scanner), `voice_input/`, and `startup_ready/`. |
| `tests/selftest.sh` | Verifies upstream `web/main.js` stays unmodified, `generated/**` builds cleanly, and no double-IIFE wrappers exist. |

## Build & Test

```bash
bash web/build.sh
bash web/tests/selftest.sh
```
