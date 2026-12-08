# Antigravity Web Workbench (`web/`)

React/TypeScript SPA web workbench packaged into Android `assets/web/`, served from local asset cache under `https://127.0.0.1:<port>/`, and bridged to native Android APIs via `window.Android`.

## Layout

| Path | Purpose |
| :--- | :--- |
| `build.sh` | Concatenates fragments from `src.manifest` into `web/generated/**`, runs `patch_main.py` against a staged copy of `main.js` (`PYTHONDONTWRITEBYTECODE=1` / `-B`), and validates every output with `node --check`. |
| `patch_main.py` | Single-source non-destructive fail-closed patcher for staged `main.js` (details in [Bundle Patcher](#bundle-patcher)). |
| `index.html` | App entry HTML with fallback CSP matching `AppHtmlInjector`, inline SVG data-URI favicon, boot guards, modular `generated/patches/*.js`, `generated/bridge.core.js`, deferred `prism_bundle.js`, and patched `generated/main.js`. |
| `src/boot/` | `custom-elements-guard.js` and `theme-bootstrap.js` (`matchMedia` dark/light hook dispatching accurate per-query `matches`/`media` events for both `(prefers-color-scheme: dark)` and `(prefers-color-scheme: light)`). |
| `src/core/` | `window.process` polyfill, ConnectRPC `fetch` rewrite (`fetch-rewrite.js` with `Request.signal` preservation and startup-only transient retry scoping), CSRF injection (`csrf.js` stripping `?csrf_token=` via `history.replaceState` and URI-encoding cookie values), and loopback-validated endpoint discovery (`endpoints.js`). |
| `src/patches/` | Modular UI/UX enhancement bundles built on native Antigravity CSS tokens and token-gated native bridges (details in [Modular Patches](#modular-patches)). |
| `tests/selftest.sh` | Verifies upstream `web/main.js` stays unmodified, `generated/**` builds cleanly, no double-IIFE wrappers exist, `patch_main.py` is deterministic/idempotent/fail-closed, WebView hardening & input validation pass, bridge token gating holds, `tests/test_plugin_layout.sh` plugin layout/copy invariants pass, `tests/test_media_zoom.sh` image/diagram zoom & pan invariants pass, `tests/test_dom_observer_perf.sh` shared `MutationObserver` consolidation & streaming dormancy invariants pass, and theme `matchMedia`, observer debouncing, Google account JNI caching, and remote transport queue/backoff invariants pass. |

## Bundle Patcher

`patch_main.py` injects fail-closed mobile/Android hooks into a staged copy of `main.js`:

- **Desktop & Navigation UX:**
  - **Desktop Mode:** token-gated `Android.setDesktopMode` toggle in Appearance.
  - **Desktop Portrait UX (`__agDesktopPortraitPatch`):** responsive sidebar/aux-pane, touch ergonomics, and narrow portrait Settings.
  - **Desktop Mode Full-Screen Horizontal Swipe (`__agDesktopSwipePatch`):** swiping right/left from anywhere across the screen interior (excluding the 24px outer strips to avoid Android system back) opens/closes both the Left Sidebar and Right Side Panel (including portrait popover mode), plus loopback `__ag_sidecar_swipe` iframe message relay and `side-panel-popover-backdrop` Back hook.
  - **Settings Menu Drawer Swipe (`__agSettingsMenuSwipePatch`):** swipe right on the Settings `☰` button or screen interior to open and swipe left to close the Settings navigation drawer, plus `settings-menu-backdrop`/`settings-menu-drawer` testids for Android hardware Back.
  - **Side Question Insert-to-Main Fix (`__agSideQuestionInsertPatch`):** persists inserted Side Question quotes into Redux `inputDrafts` while the main composer is occluded by the mobile bottom sheet, portrait popover, or maximized aux pane so `kzd.onReveal()` preserves them instead of restoring a stale draft, then closes the mobile/popover sheet or unmaximizes the pane to reveal the main composer.
  - **Mobile Form & Workspace Presets:** Composer `+` IME Focus Fix (`__agComposerPlusPatch`), Default Project Directory (`/storage/emulated/0`, `__agDefaultProjectDirPatch`), Mobile Project Settings (`__agMobileProjectSettingsPatch`), Onboarding/No-Sandbox mobile presets, and Remote Top-Bar Avatar Spacer Removal (`__agRemoteAvatarSpacerPatch`).
- **AI Models, Hybrid Orchestrator & Accounts:**
  - **Google Accounts (`__agGoogleAccountsPatch`):** weekly/5-hour quota and seamless switch hooks.
  - **Hybrid Custom API Key Section (`__agHybridModelsPatch`):** dedicated Custom API Key section in Model Picker with `M1650` Orchestrator & `$ld` disabled-BYOK handling.
  - **Hybrid Orchestrator (`__agHybridOrchestratorPatch`):** unlocks `orchestratorModel`/`orchestratorExecutorModel` visibility and all enabled Google Account + BYOK models in `ZW`/`XW` for non-Orchestrator plans, fixes `G.Model.UNSPECIFIED` override cleanup, adds an ON/OFF toggle persisted in `agy_hybrid_orchestrator_v1`, composer pill `Hybrid` Planner → Executor readout, `< Orchestrator` Planner/Executor role badges, and `window.__agOrchestratorBridge`.
  - **Model Row Renderer Safety:** snapshots `_isFam = v.kind === "family"` before minified code reassigns `v` to icon details (preventing `Cannot read properties of undefined (reading 'kind')` blank-screen crashes on the Orchestrator row), and gates BYOK rows with `_showB = !(_hideByok && _gR.length > 0)` so the submenu stays usable in BYOK-only mode without a Google account.
- **Runtime, Voice & Native Bridges:**
  - Customizations Store Bridge (`__agCustomizationsStorePatch` exposing `window.__agCustomizationsStore`), External File Open / APK Install (`__agOpenExternalFilePatch`), Terminal `NOT_FOUND` Guard (`__agTerminalNotFoundPatch`), Terminal Mobile Resize & Copy Hooks (`__agTerminalMobilePatch` guarding `useAutoResize` & PTY `resize` against hidden/zero-width `cols=2` collapses and routing copy through `window.__agTerminalMobile`), Android Voice Input (`__agVoiceBridge`), AudioWorklet/getUserMedia fixes (`__agVoiceMicWorkletPatch`), MCP/Plugins fallback (`__agMcpPluginsFallback`), Remote Startup (`__agRemoteStartupPatch`), and Stream Resync (`__agStreamResyncPatch`).

## Modular Patches

Modules under `src/patches/` use native Antigravity CSS tokens (`--primary`, `--card`, `--text-sm`, `--text-xs` scaling with Appearance), pass `__AG_NATIVE_BRIDGE_TOKEN__` on all mutating `window.Android` calls, and share a single context-aware `document.body` `MutationObserver` scheduler (`window.__agDomScheduler`) so chat token streaming triggers zero Settings/Welcome/Customizations/Remote/Model-Picker DOM scans:

- **`web_optimizations/`:** `taps.js` (incl. composer `+` touch/IME stabilization and token-gated haptics), `viewport.js`, `gpu.js`, `dom-scheduler.js` (`window.__agDomScheduler` single shared `MutationObserver`, streaming-chat suppression, visibility/context predicates, per-subscriber trailing debounce, and `TreeWalker`/direct-text scoped host-column scanning with zero non-leaf `.textContent` flattening), and `mobile-ux.js` (incl. shared swipe-down sheet dismiss controller `window.__agAttachSwipeDismiss` & hardware Back navigation).
- **`theme_sync/`:** token-gated `onVisualThemeChanged`/`setTheme` with debounced class observer.
- **`ai_models_menu/`:** swipe-dismissed 3-tab BYOK & Hybrid Orchestrator sheet (`Profiles` with async health checks & live cooldown countdowns, `Edit Profile`, and `Orchestrator` with ON/OFF toggle, active Planner/Executor pair summary & grouped `< Model Name` effort pickers); No-Login BYOK mode with `BYOK READY` / `BYOK SETUP` badge, `Sign in with Google` action, and single `Without Account` button on the welcome screen.
- **`google_accounts/`:** swipe-dismissed multi-account Google OAuth manager with short-TTL cached `getGoogleAccounts` bridge reads + mutation invalidation, manual switching, add/remove, live per-model quota viewing, and `Use BYOK Only` to disconnect Google login without losing saved accounts.
- **`catalogue/`:** swipe-dismissed Catalogue bi-directionally synced with Customizations → Installed, validating HTTPS repo/ZIP URLs and subpaths.
- **`plugin_layout/`:** responsive layout CSS fixes for Plugin & Customizations views (OAuth/API key provider cards, `Paste code` + `Submit` controls, `Used for:` / `Domains:` / `Scopes:` wrapping, Signed-in accounts, MCP auth rows, Cloud connections, and Plugin Detail headers/callouts) keeping wide desktop layouts intact across light and dark themes.
- **`remote_desktop/`:** swipe-dismissed Settings ➔ Remote `Android` ⇄ `Desktop` Workspace Switcher, `MessagePortTransport` loopback-validated WebSocket bridge with bounded 256-message `pendingQueue`, jittered 1s–30s exponential reconnect backoff, origin-scoped `postMessage`, offline guards & recovery overlay, auto-discovery & hardened QR link parser.
- **`touch_model_menu/`, `voice_input/`, `startup_ready/`:** touch model picker, voice input bridge UI, and startup readiness hooks.
- **`terminal_mobile/`:** mobile terminal UX bundle (`window.__agTerminalMobile`) adding a theme-aware collapsible extra-keys toolbar (arrows `▲`/`▼`/`◀`/`▶` with DECCKM support and hold-to-repeat, `Esc`, `Tab`, sticky `Ctrl` for hardware & Android IME, `^C`/`^D`/`^L`/`^Z`, `Home`/`End`/`PgUp`/`PgDn`, `/`/`-`/`|`/`~`/`↵`, `Select`/`Copy`/`Paste`), smooth vertical touch scrolling with momentum inertia + alternate-screen scroll translation + jump-to-bottom pill, and a native selectable text Select & Copy bottom sheet with one-tap quick-copy chips (device codes, URLs) backed by token-gated `Android.copyToClipboard`/`readClipboard`.
- **`media_zoom/`:** theme-aware image & Mermaid diagram zoom/pan bundle (`window.__agMediaZoom`) upgrading upstream `media-modal` lightboxes and standalone `zoomable-media-viewport` tabs with full-viewport mobile framing, two-finger midpoint-anchored pinch-to-zoom (`25%`–`1000%`), one-finger/mouse pan with momentum inertia and smart bounds clamping, tap-anchored double-tap/double-click smart zoom & Fit reset, cursor-anchored wheel zoom, hold-to-repeat `−`/`+` & `1:1`/`Fit` compact pill controls, strict tap-to-inspect inline lightbox (excluding UI icons, avatars, badges, interactive controls, and `<= 48px` graphics), and Escape / Android Back dismissal across local WebView and Remote Control.

## Build & Test

```bash
bash web/build.sh
bash web/tests/selftest.sh
```
