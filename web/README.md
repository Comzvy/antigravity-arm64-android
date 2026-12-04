# Antigravity Web Workbench (`web/`)

React/TypeScript SPA web workbench packaged into Android `assets/web/`, served from local asset cache under `https://127.0.0.1:<port>/`, and bridged to native Android APIs via `window.Android`.

## Layout

| Path | Purpose |
| :--- | :--- |
| `build.sh` | Concatenates fragments from `src.manifest` into `web/generated/**`, runs `patch_main.py` (or `patch_main.js` on hosts without Python 3) against a staged copy of `main.js`, and validates every output with `node --check`. |
| `patch_main.py` / `patch_main.js` | Non-destructive patchers (with identical behavior) injecting **Desktop Mode** into Appearance, **Desktop Portrait UX** (`__agDesktopPortraitPatch` — responsive sidebar/aux-pane, touch ergonomics, narrow portrait Settings), **Customizations Store Bridge** (`__agCustomizationsStorePatch` exposing `window.__agCustomizationsStore`), **External File Open / APK Install** (`__agOpenExternalFilePatch`), **Terminal `NOT_FOUND` Guard** (`__agTerminalNotFoundPatch`), **Android Voice Input** (`__agVoiceBridge`), **AudioWorklet/getUserMedia** fixes (`__agVoiceMicWorkletPatch`), **Onboarding/No-Sandbox** mobile presets, **MCP/Plugins fallback** (`__agMcpPluginsFallback`), **Remote Startup** (`__agRemoteStartupPatch`), **Stream Resync** (`__agStreamResyncPatch`), **Composer `+` IME Focus Fix** (`__agComposerPlusPatch`), **Default Project Directory** (`/storage/emulated/0`, `__agDefaultProjectDirPatch`), **Mobile Project Settings** (`__agMobileProjectSettingsPatch`), **Remote Top-Bar Avatar Spacer Removal** (`__agRemoteAvatarSpacerPatch`), **Google Accounts Weekly/5-Hour Quota & Seamless Switch Hooks** (`__agGoogleAccountsPatch`), **Hybrid Custom API Key Section** (`__agHybridModelsPatch` — dedicated Custom API Key section in Model Picker with `M1650` Orchestrator & `$ld` disabled-BYOK handling), and **Hybrid Orchestrator** (`__agHybridOrchestratorPatch` — unlocks `orchestratorModel`/`orchestratorExecutorModel` visibility and all enabled Google Account + BYOK models in `ZW`/`XW` for non-Orchestrator plans, fixes `G.Model.UNSPECIFIED` override cleanup, adds ON/OFF toggle persisted in `agy_hybrid_orchestrator_v1`, composer pill `Hybrid` Planner → Executor readout, `< Orchestrator` Planner/Executor role badges, and `window.__agOrchestratorBridge`). |
| `index.html` | App entry HTML loading boot guards, modular `generated/patches/*.js`, `generated/bridge.core.js`, deferred `prism_bundle.js`, and patched `generated/main.js`. |
| `src/boot/` | `custom-elements-guard.js` and `theme-bootstrap.js` (`matchMedia` dark/light hook). |
| `src/core/` | `window.process` polyfill, ConnectRPC `fetch` rewrite (`fetch-rewrite.js`), CSRF injection, and endpoint discovery. |
| `src/patches/` | Modular UI/UX enhancements styled with native Antigravity CSS tokens (`--primary`, `--card`, `--text-sm`, `--text-xs` scaling with Appearance): `web_optimizations/` (`taps.js` incl. composer `+` touch/IME stabilization, `viewport.js`, `gpu.js`, `mobile-ux.js` incl. shared swipe-down sheet dismiss controller `window.__agAttachSwipeDismiss` & hardware Back navigation), `touch_model_menu/`, `theme_sync/`, `ai_models_menu/` (swipe-dismissed 3-tab BYOK & Hybrid Orchestrator sheet: `Profiles` with async health checks & live cooldown countdowns, `Edit Profile`, and `Orchestrator` with ON/OFF toggle, active Planner/Executor pair summary & grouped `< Model Name` effort pickers; No-Login BYOK mode with `BYOK READY` / `BYOK SETUP` badge, a `Sign in with Google` action, and `Use API Key (No Google Login)` / `Skip Login (BYOK Mode)` buttons on the welcome screen), `google_accounts/` (swipe-dismissed multi-account Google OAuth manager with manual switching, add/remove, live per-model quota viewing, and `Use BYOK Only` to disconnect Google login without losing saved accounts), `catalogue/` (swipe-dismissed Catalogue bi-directionally synced with Customizations → Installed), `remote_desktop/` (swipe-dismissed Settings ➔ Remote `Android` ⇄ `Desktop` Workspace Switcher, `MessagePortTransport` loopback WebSocket bridge, offline guards & recovery overlay, auto-discovery & live QR scanner), `voice_input/`, and `startup_ready/`. |
| `tests/selftest.sh` | Verifies upstream `web/main.js` stays unmodified, `generated/**` builds cleanly, and no double-IIFE wrappers exist. |

## Build & Test

```bash
bash web/build.sh
bash web/tests/selftest.sh
```
