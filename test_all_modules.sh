#!/usr/bin/env bash
# test_all_modules.sh - Master test runner for the complete Antigravity v2 modular project.

set -euo pipefail

export PYTHONDONTWRITEBYTECODE=1

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Auto-discover JDK bin when javac/java are installed under JAVA_HOME or $PREFIX/lib/jvm
if ! command -v javac >/dev/null 2>&1 || ! command -v java >/dev/null 2>&1; then
    for jvm_bin in \
        "${JAVA_HOME:-}/bin" \
        "${PREFIX:-}/lib/jvm"/*/bin; do
        if [ -x "$jvm_bin/javac" ] && [ -x "$jvm_bin/java" ]; then
            export PATH="$jvm_bin:$PATH"
            export JAVA_HOME="${JAVA_HOME:-$(cd "$jvm_bin/.." && pwd)}"
            break
        fi
    done
fi

CARGO_TEST_TMP=""
JAVA_TEST_TMP=""
PROXY_SMOKE_TMP=""
cleanup() {
    if [ -n "$CARGO_TEST_TMP" ] && [ -d "$CARGO_TEST_TMP" ]; then
        rm -rf "$CARGO_TEST_TMP"
    fi
    if [ -n "$JAVA_TEST_TMP" ] && [ -d "$JAVA_TEST_TMP" ]; then
        rm -rf "$JAVA_TEST_TMP"
    fi
    if [ -n "$PROXY_SMOKE_TMP" ] && [ -d "$PROXY_SMOKE_TMP" ]; then
        rm -rf "$PROXY_SMOKE_TMP"
    fi
}
trap cleanup EXIT

GREEN='\033[0;32m'
BLUE='\033[0;34m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
NC='\033[0m'

# ---------------------------------------------------------------------------
# Skip accounting (V9). A skipped step is NOT a passing step: the previous
# banner below was unconditional, so losing the whole 32-suite Java block (the
# `[SKIP]` paths) still printed "ALL MODULES ... PASSING!" and exited 0.
# Every skip must be recorded here and reflected in the final verdict.
# ---------------------------------------------------------------------------
SKIP_COUNT=0
SKIP_REASONS=()
JAVA_TESTS_SKIPPED=0
record_skip() {
    local reason="$1"
    SKIP_COUNT=$((SKIP_COUNT + 1))
    SKIP_REASONS+=("$reason")
    echo -e "${YELLOW}[SKIP] ${reason}${NC}"
}

echo -e "\n${BLUE}================================================================${NC}"
echo -e "${BLUE}  ANTIGRAVITY V2 - FULL MODULAR TEST SUITE (Level 999999+1)     ${NC}"
echo -e "${BLUE}================================================================${NC}\n"

echo -e "${BLUE}>>> [1/12] Checking bundled core TLS certificate expiry...${NC}"
CERT_FILE="$PROJECT_ROOT/app/src/main/res/raw/agy_core_cert.pem"
[ -f "$CERT_FILE" ] || { echo "[ERROR] Missing bundled TLS cert: $CERT_FILE" >&2; exit 1; }
if command -v openssl >/dev/null 2>&1; then
    CERT_END="$(openssl x509 -in "$CERT_FILE" -noout -enddate)"
    if ! openssl x509 -in "$CERT_FILE" -noout -checkend $((30 * 86400)); then
        echo "[ERROR] Bundled TLS cert expired or expires within 30 days ($CERT_END)" >&2
        exit 1
    fi
    if ! openssl x509 -in "$CERT_FILE" -noout -checkend $((60 * 86400)); then
        echo "[WARNING] Bundled TLS cert expires within 60 days ($CERT_END)" >&2
    fi
    echo "[OK] Bundled TLS cert valid for >30 days ($CERT_END)"
else
    python3 -B - "$CERT_FILE" <<'PY'
import ssl, sys, time
cert_path = sys.argv[1]
info = ssl._ssl._test_decode_cert(cert_path)
not_after = info.get("notAfter")
if not not_after:
    print(f"[ERROR] Unable to read notAfter from {cert_path}", file=sys.stderr)
    sys.exit(1)
remaining = ssl.cert_time_to_seconds(not_after) - time.time()
days = int(remaining // 86400)
if remaining < 30 * 86400:
    print(f"[ERROR] Bundled TLS cert expired or expires within 30 days (notAfter={not_after}, {days}d left)", file=sys.stderr)
    sys.exit(1)
if remaining < 60 * 86400:
    print(f"[WARNING] Bundled TLS cert expires within 60 days (notAfter={not_after}, {days}d left)", file=sys.stderr)
print(f"[OK] Bundled TLS cert valid for >30 days (notAfter={not_after}, {days}d left)")
PY
fi

echo -e "\n${BLUE}>>> [2/12] Testing modules/core...${NC}"
bash "$PROJECT_ROOT/modules/core/tests/run_all.sh"

echo -e "\n${BLUE}>>> [3/12] Testing modules/patches...${NC}"
bash "$PROJECT_ROOT/modules/patches/tests/run_all.sh"

echo -e "\n${BLUE}>>> [4/12] Testing modules/io...${NC}"
bash "$PROJECT_ROOT/modules/io/tests/run_all.sh"

echo -e "\n${BLUE}>>> [5/12] Testing modules/env...${NC}"
bash "$PROJECT_ROOT/modules/env/tests/run_all.sh"

echo -e "\n${BLUE}>>> [6/12] Testing env/tests/selftest...${NC}"
bash "$PROJECT_ROOT/env/tests/selftest"

echo -e "\n${BLUE}>>> [7/12] Testing modules/builder...${NC}"
bash "$PROJECT_ROOT/modules/builder/tests/run_all.sh"

echo -e "\n${BLUE}>>> [8/12] Testing web bundles & patches...${NC}"
PYTHONDONTWRITEBYTECODE=1 bash "$PROJECT_ROOT/web/tests/selftest.sh"

echo -e "\n${BLUE}>>> [9/12] Testing tools/desktop-byok-proxy & shipped byok-proxy.mjs...${NC}"
bash -n "$PROJECT_ROOT/tools/desktop-byok-proxy/start-desktop.sh"
command -v node >/dev/null 2>&1 || { echo "[ERROR] node is required to run tools/desktop-byok-proxy/test.mjs" >&2; exit 1; }
node "$PROJECT_ROOT/tools/desktop-byok-proxy/test.mjs"
node --check "$PROJECT_ROOT/app/src/main/assets/remote/byok-proxy.mjs"
PROXY_TMP_BASE="${HOME:-/tmp}/tmp"
mkdir -p "$PROXY_TMP_BASE"
PROXY_SMOKE_TMP="$(mktemp -d "$PROXY_TMP_BASE/agy-byok-smoke.XXXXXX")"
node --input-type=module - "$PROJECT_ROOT/app/src/main/assets/remote/byok-proxy.mjs" "$PROXY_SMOKE_TMP" <<'JS'
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';

const proxyScript = path.resolve(process.argv[2]);
const tmpDir = path.resolve(process.argv[3]);
const configPath = path.join(tmpDir, 'config.json');
const pidFile = path.join(tmpDir, 'proxy.pid');

const child = spawn(
  process.execPath,
  [proxyScript, '--host', '127.0.0.1', '--port', '0', '--config', configPath, '--pid-file', pidFile],
  { stdio: ['ignore', 'pipe', 'pipe'] },
);
let stderr = '';
child.stderr.setEncoding('utf8');
child.stderr.on('data', (chunk) => (stderr += chunk));

try {
  const startup = await new Promise((resolve, reject) => {
    let buf = '';
    const timer = setTimeout(() => reject(new Error(`proxy startup timeout (stderr: ${stderr})`)), 10000);
    child.once('exit', (code, sig) => {
      clearTimeout(timer);
      reject(new Error(`proxy exited early (code=${code}, sig=${sig}, stderr=${stderr})`));
    });
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (chunk) => {
      buf += chunk;
      const nl = buf.indexOf('\n');
      if (nl >= 0) {
        clearTimeout(timer);
        try {
          resolve(JSON.parse(buf.slice(0, nl).trim()));
        } catch (err) {
          reject(new Error(`invalid startup JSON: ${buf} (${err.message})`));
        }
      }
    });
  });

  assert.equal(startup.ok, true);
  assert.ok(startup.port > 0 && startup.port !== 45157 && startup.port !== 45158, `bad ephemeral port: ${startup.port}`);
  assert.ok(fs.existsSync(pidFile), 'expected pid file to be created');

  const body = await new Promise((resolve, reject) => {
    http.get(startup.healthUrl, (res) => {
      let data = '';
      res.setEncoding('utf8');
      res.on('data', (c) => (data += c));
      res.on('end', () => resolve({ status: res.statusCode, data }));
    }).on('error', reject);
  });
  assert.equal(body.status, 200, `unexpected /health status: ${body.status}`);
  const parsed = JSON.parse(body.data);
  assert.equal(typeof parsed, 'object');

  const exitInfo = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      child.kill('SIGKILL');
      reject(new Error('proxy shutdown timeout'));
    }, 5000);
    child.once('exit', (code, signal) => {
      clearTimeout(timer);
      resolve({ code, signal });
    });
    child.kill('SIGTERM');
  });
  assert.equal(exitInfo.code, 0, `expected clean exit 0 on SIGTERM, got code=${exitInfo.code} signal=${exitInfo.signal}`);
  assert.ok(!fs.existsSync(pidFile), 'expected pid file to be removed on clean shutdown');
  console.log(`[OK] shipped byok-proxy.mjs syntax + spawned /health smoke + clean shutdown passed (ephemeral port ${startup.port})`);
} finally {
  if (child.exitCode === null && child.signalCode === null) {
    child.kill('SIGKILL');
  }
}
JS

echo -e "\n${BLUE}>>> [10/12] Testing pure-JVM Android Java unit tests (optional)...${NC}"
JAVAC_BIN="$(command -v javac 2>/dev/null || true)"
JAVA_BIN="$(command -v java 2>/dev/null || true)"
if [ -z "$JAVAC_BIN" ] && [ -n "${PREFIX:-}" ] && [ -x "$PREFIX/lib/jvm/java-21-openjdk/bin/javac" ]; then
    JAVAC_BIN="$PREFIX/lib/jvm/java-21-openjdk/bin/javac"
fi
if [ -z "$JAVA_BIN" ] && [ -n "${PREFIX:-}" ] && [ -x "$PREFIX/lib/jvm/java-21-openjdk/bin/java" ]; then
    JAVA_BIN="$PREFIX/lib/jvm/java-21-openjdk/bin/java"
fi
ANDROID_JAR="$PROJECT_ROOT/tools/android.jar"
if [ -n "$JAVAC_BIN" ] && [ -n "$JAVA_BIN" ] && [ -f "$ANDROID_JAR" ]; then
    JAVA_TMP_BASE="${HOME:-/tmp}/tmp"
    mkdir -p "$JAVA_TMP_BASE"
    JAVA_TEST_TMP="$(mktemp -d "$JAVA_TMP_BASE/agy-jtest.XXXXXX")"
    mkdir -p "$JAVA_TEST_TMP/build" "$JAVA_TEST_TMP/classes" "$JAVA_TEST_TMP/io"

    ANDROID_JSON_URLS=(
        "https://maven-central.storage-download.googleapis.com/maven2/com/vaadin/external/google/android-json/0.0.20131108.vaadin1/android-json-0.0.20131108.vaadin1.jar"
        "https://repo1.maven.org/maven2/com/vaadin/external/google/android-json/0.0.20131108.vaadin1/android-json-0.0.20131108.vaadin1.jar"
        "https://repo.maven.apache.org/maven2/com/vaadin/external/google/android-json/0.0.20131108.vaadin1/android-json-0.0.20131108.vaadin1.jar"
    )
    ANDROID_JSON_SHA256="dfb7bae2f404cfe0b72b4d23944698cb716b7665171812a0a4d0f5926c0fac79"
    ANDROID_JSON_LOCAL=""
    if [ -n "${ANDROID_JSON_JAR:-}" ] && [ -f "$ANDROID_JSON_JAR" ]; then
        ANDROID_JSON_LOCAL="$(cd "$(dirname "$ANDROID_JSON_JAR")" && pwd)/$(basename "$ANDROID_JSON_JAR")"
    elif [ -f "$PROJECT_ROOT/tools/android-json.jar" ]; then
        ANDROID_JSON_LOCAL="$PROJECT_ROOT/tools/android-json.jar"
    elif command -v curl >/dev/null 2>&1; then
        for url in "${ANDROID_JSON_URLS[@]}"; do
            if curl -fsSL --connect-timeout 10 --max-time 30 --retry 4 --retry-delay 3 --retry-all-errors -o "$JAVA_TEST_TMP/android-json.jar.part" "$url"; then
                if echo "${ANDROID_JSON_SHA256}  $JAVA_TEST_TMP/android-json.jar.part" | sha256sum -c -; then
                    mv "$JAVA_TEST_TMP/android-json.jar.part" "$JAVA_TEST_TMP/android-json.jar"
                    ANDROID_JSON_LOCAL="$JAVA_TEST_TMP/android-json.jar"
                    break
                fi
                rm -f "$JAVA_TEST_TMP/android-json.jar.part"
            fi
        done
        if [ -z "$ANDROID_JSON_LOCAL" ]; then
            record_skip "Java unit tests: unable to fetch android-json.jar from any mirror (offline?); set ANDROID_JSON_JAR or place tools/android-json.jar"
            JAVA_TESTS_SKIPPED=1
        fi
    else
        record_skip "Java unit tests: curl not available and tools/android-json.jar absent"
        JAVA_TESTS_SKIPPED=1
    fi

    if [ -n "$ANDROID_JSON_LOCAL" ]; then
        (
            cd "$PROJECT_ROOT"
            python3 -B modules/builder/01_gen_config.py "$JAVA_TEST_TMP/build" >/dev/null
            find app/src/test/java -name "*.java" | sort > "$JAVA_TEST_TMP/test_srcs.txt"

            "$JAVAC_BIN" -J-Djava.io.tmpdir="$JAVA_TEST_TMP/io" \
                -source 11 -target 11 -encoding UTF-8 \
                -cp "$ANDROID_JSON_LOCAL:tools/android.jar" \
                -sourcepath "app/src/main/java:$JAVA_TEST_TMP/build/gen" \
                -d "$JAVA_TEST_TMP/classes" \
                @"$JAVA_TEST_TMP/test_srcs.txt"

            ran=0
            while IFS= read -r test_file; do
                cls="${test_file#app/src/test/java/}"
                cls="${cls%.java}"
                cls="${cls//\//.}"
                echo "--> Running $cls"
                "$JAVA_BIN" -Djava.io.tmpdir="$JAVA_TEST_TMP/io" \
                    -cp "$JAVA_TEST_TMP/classes:$ANDROID_JSON_LOCAL:tools/android.jar" "$cls"
                ran=$((ran + 1))
            done < <(find app/src/test/java -name "*Test.java" | sort)
            [ "$ran" -ge 32 ] || { echo "[ERROR] Expected at least 32 Java test suites, ran $ran" >&2; exit 1; }
            echo "[OK] Ran $ran pure-JVM Android Java test suites"
        )
    fi
else
    record_skip "Java unit tests: javac/java or tools/android.jar not found"
    JAVA_TESTS_SKIPPED=1
fi

echo -e "\n${BLUE}>>> [11/12] Testing rust workspace (cargo test)...${NC}"
if [ -z "${CARGO_TARGET_DIR:-}" ] && [[ "$PROJECT_ROOT" == /storage/* ]]; then
    TMP_BASE="${TMPDIR:-${HOME:-/tmp}/.tmp}"
    mkdir -p "$TMP_BASE"
    CARGO_TEST_TMP="$(mktemp -d "$TMP_BASE/agy-cargo-test.XXXXXX")"
    CARGO_TARGET_DIR="$CARGO_TEST_TMP" cargo test --manifest-path "$PROJECT_ROOT/rust/Cargo.toml"
else
    cargo test --manifest-path "$PROJECT_ROOT/rust/Cargo.toml"
fi

echo -e "\n${BLUE}>>> [12/12] Running Live E2E Server & Runtime Test...${NC}"
bash "$PROJECT_ROOT/modules/runner/test_e2e.sh"

# ---------------------------------------------------------------------------
# Final verdict (V9). The 32 pure-JVM Android Java suites are a required part of
# this run: if they did not run, the green banner below would certify work that
# never happened. Fail unless the operator explicitly opts out.
# ---------------------------------------------------------------------------
if [ "$JAVA_TESTS_SKIPPED" -eq 1 ] && [ "${AGY_ALLOW_JAVA_SKIP:-0}" != "1" ]; then
    echo -e "\n${RED}================================================================${NC}"
    echo -e "${RED}  FAILED: pure-JVM Android Java test suites did NOT run.        ${NC}"
    echo -e "${RED}  Install javac/java + tools/android.jar (or set ANDROID_JSON_JAR),${NC}"
    echo -e "${RED}  or re-run with AGY_ALLOW_JAVA_SKIP=1 to accept the gap.       ${NC}"
    echo -e "${RED}================================================================${NC}\n"
    exit 1
fi

echo -e "\n${GREEN}================================================================${NC}"
if [ "$SKIP_COUNT" -gt 0 ]; then
    echo -e "${YELLOW}  PASSED WITH $SKIP_COUNT SKIP(S) - NOT FULLY VERIFIED          ${NC}"
    for skip_reason in "${SKIP_REASONS[@]}"; do
        echo -e "${YELLOW}    - $skip_reason${NC}"
    done
else
    echo -e "${GREEN}  ALL MODULES IN ANTIGRAVITY V2 FULLY VERIFIED AND PASSING!     ${NC}"
fi
echo -e "${GREEN}================================================================${NC}\n"
