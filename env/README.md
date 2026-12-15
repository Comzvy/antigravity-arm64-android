# Bionic Userland Environment (`env/`)

Self-contained AArch64 Android Bionic userland prefix (`$PREFIX` at `<app-files>/usr`), pure Bash/AWK package manager (`pkg`), path relocation helpers, and runtime service scripts — no root or PRoot required.

## Directory Layout

| Path | Purpose |
| :--- | :--- |
| `build.sh` | Stages `bootstrap.tar.gz`, `overlay/`, `pkg/`, and cryptographic `manifest.json` into `env/dist/env/`. |
| `bootstrap/` | `pack_bootstrap.py` input (`bootstrap-aarch64.zip`) and generated `bootstrap.tar.gz`. |
| `packages/` | Pre-seeded `.deb` packages ingested directly into the initial bootstrap archive (e.g., `git.deb`). |
| `overlay/` | Files copied verbatim into `$PREFIX` (`bin/agy-daemon`, `bin/agy-fix-paths`, `bin/agy-notify`, `bin/agy-upgrade` compiled from `rust/`, `bin/rish`, `bin/termux-clipboard-set`, `bin/termux-clipboard-get` bridged to the AGY System Gateway clipboard handler, `etc/profile`, `etc/profile.d/00-env.sh` setting `PATH="$PREFIX/bin:/system/bin"`, `etc/tls/`, `lib/libtermux-exec.so`). |
| `pkg/` | Pure Bash/AWK package manager (`pkg` + `lib/{db,deb,fetch,index,resolver,util,version}.sh`, `index.awk`, `vercmp.awk`). |
| `liblse_compat/` | C source (`liblse_compat.c`) and glibc shared library (`liblse_compat.so`) emulating ARMv8.1+ LSE atomics, RDM, DotProd, LRCPC/LRCPC2, and FCMA instructions via `SIGILL` trapping with `AT_HWCAP` feature gating and async-signal-safe `raw_rt_sigaction` fallback restoration. |
| `scripts/` | `pack_bootstrap.py` and `make_manifest.py`. |
| `tests/` | `selftest` (offline `pkg`/vercmp/resolver/deb checks), `invariant` (1:1 staging & symlink checks), and `e3` (full live prefix verification). |

## Prefix Relocation, Package Integrity & Runtime Separation

- **Bionic vs. Glibc isolation:** Terminal tools (`bash`, `git`, `pkg`, Python) link against Android Bionic libc in `$PREFIX`, while `language_server` runs under glibc via `libloader.so --preload liblse_compat.so`. Consequently, `00-env.sh` only preloads `$PREFIX/lib/liblse_compat.so` if present in the Bionic prefix and keeps `$PREFIX/lib` separate from the core glibc library path.
- **Dynamic path rewriting:** `EnvInstaller` rewrites hardcoded Termux paths (scoped strictly to `[A-Za-z0-9._-]+` package IDs so shell/AWK code is never corrupted) and absolute symlinks inside `$PREFIX` on install; `pkg install` invokes `rewrite_prefix`, and users can run `agy-fix-paths` after installing scripts via `pip` or `npm`.
- **Fail-closed `pkg` verification & safety:** `pkg update` verifies `Packages.gz` against `Release`/`InRelease` `SHA256` entries; `fetch` requires a valid 64-hex SHA-256; `deb_validate_data` validates tar metadata (rejecting device nodes, FIFOs, escaping symlinks/hardlinks, and symlink-parent traversal); runtime bridges validate binary names (`^[A-Za-z0-9._+-]+$`) and single-quote exec paths; `pkg install` & `pkg upgrade` upgrade outdated targets and transitive rolling-ABI dependencies in the closure, keep strict `(= ver)` installed reverse-dependencies in lockstep (e.g. `curl`↔`libcurl`, `llama-cpp-backend-*`↔`llama-cpp`), and fetch/validate all `.deb` archives in Phase 1 before unpacking in Phase 2; and `pkg remove` validates package names, guards `Essential: yes` packages and installed reverse dependencies (`Depends`/`Pre-Depends`, overrideable with `--force`), and removes orphaned `runtime/bin/*` wrappers.

## Commands & Tests

```bash
bash env/build.sh bootstrap   # Repack bootstrap-aarch64.zip + packages/*.deb -> bootstrap.tar.gz
bash env/build.sh assets      # Stage env/dist/env + manifest.json
bash env/tests/selftest       # Offline pkg & script unit tests
bash env/tests/invariant      # Verify 1:1 staged assets and symlink count
bash env/tests/e3             # Live extraction + Bionic exec + curl TLS + pkg install test
```
