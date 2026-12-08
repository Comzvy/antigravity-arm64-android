#!/usr/bin/env node
/**
 * Antigravity Desktop Companion BYOK Proxy CLI.
 * Zero-dependency Node.js (>=18) tool for importing/exporting `agy-byok-bundle-v1`
 * profiles from Android, listing active M1500..M1649 slots, and running the
 * strict-loopback CloudCode Hybrid Proxy (`CLOUD_CODE_URL=http://127.0.0.1:<port>/cloudcode`).
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  BUNDLE_FORMAT,
  MAX_BUNDLE_BYTES,
  createPlainBundle,
  encryptBundle,
  getDefaultConfigPath,
  isEncryptedBundleObject,
  loadStoredState,
  parseImportInput,
  saveStoredState,
  writeSecretJsonFile,
} from './lib/bundle-crypto.mjs';
import { AiProfileHealth } from './lib/profile-health.mjs';
import {
  extractSpecs,
  filterUsableSpecs,
} from './lib/profile-store.mjs';
import {
  DEFAULT_PROXY_PORT,
  PROXY_VERSION,
  buildActiveByokEntries,
  createHybridProxyServer,
  normalizeLoopbackHost,
} from './lib/proxy-server.mjs';

function checkNodeVersion() {
  const major = Number.parseInt(process.versions.node.split('.')[0], 10);
  if (!Number.isFinite(major) || major < 18) {
    console.error(`Error: Node.js >= 18 is required (detected v${process.versions.node}).`);
    process.exit(1);
  }
}

const BOOLEAN_FLAGS = new Set(['plain', 'enable', 'json', 'help', 'version']);
const VALUE_FLAGS = new Set(['passphrase', 'config', 'port', 'host', 'upstream']);

function parseBooleanFlagValue(flagName, rawVal) {
  const norm = String(rawVal).trim().toLowerCase();
  if (norm === 'true' || norm === '1' || norm === 'yes') return true;
  if (norm === 'false' || norm === '0' || norm === 'no') return false;
  throw new Error(`Invalid boolean value for --${flagName}: "${rawVal}" (expected true or false)`);
}

export function parseStrictPort(rawPort) {
  const str = String(rawPort ?? '').trim();
  if (!/^\d+$/.test(str)) {
    throw new Error(`Invalid port: ${rawPort}`);
  }
  const port = Number.parseInt(str, 10);
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    throw new Error(`Invalid port: ${rawPort}`);
  }
  return port;
}

export function parseCliArgs(argv) {
  const positionals = [];
  const flags = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--') {
      positionals.push(...argv.slice(i + 1));
      break;
    }
    if (arg.startsWith('--')) {
      const eqIdx = arg.indexOf('=');
      if (eqIdx >= 0) {
        const key = arg.slice(2, eqIdx);
        const val = arg.slice(eqIdx + 1);
        if (VALUE_FLAGS.has(key)) {
          flags[key] = val;
        } else if (BOOLEAN_FLAGS.has(key)) {
          flags[key] = parseBooleanFlagValue(key, val);
        } else {
          throw new Error(`Unknown option: --${key}`);
        }
      } else {
        const key = arg.slice(2);
        if (BOOLEAN_FLAGS.has(key)) {
          flags[key] = true;
        } else if (VALUE_FLAGS.has(key)) {
          if (i + 1 >= argv.length) {
            throw new Error(`Option --${key} requires a value`);
          }
          flags[key] = argv[++i];
        } else {
          throw new Error(`Unknown option: --${key}`);
        }
      }
    } else if (arg === '-h') {
      flags.help = true;
    } else if (arg === '-p') {
      if (i + 1 >= argv.length) throw new Error('Option -p requires a value');
      flags.port = argv[++i];
    } else if (arg === '-c') {
      if (i + 1 >= argv.length) throw new Error('Option -c requires a value');
      flags.config = argv[++i];
    } else if (arg === '-v') {
      flags.version = true;
    } else if (arg.startsWith('-') && arg.length > 1) {
      throw new Error(`Unknown option: ${arg}`);
    } else {
      positionals.push(arg);
    }
  }
  return { positionals, flags };
}

/**
 * Pure state machine for hidden terminal input handling Enter, Backspace,
 * Ctrl-C (\u0003), Ctrl-D (\u0004), and ANSI escape sequences (ESC [ ... / ESC O ...).
 */
export function processHiddenPromptChunk(state, str) {
  for (let i = 0; i < str.length; i++) {
    const ch = str[i];
    const code = ch.charCodeAt(0);

    if (state.escState === 'esc') {
      if (ch === '[' || ch === 'O') {
        state.escState = 'csi';
      } else {
        state.escState = 'none';
      }
      continue;
    }
    if (state.escState === 'csi') {
      if (code >= 0x40 && code <= 0x7e) {
        state.escState = 'none';
      }
      continue;
    }

    if (ch === '\u001b') {
      state.escState = 'esc';
      continue;
    }
    if (ch === '\r' || ch === '\n') {
      return { action: 'submit', value: state.buf };
    }
    if (ch === '\u0003' || ch === '\u0004') {
      return { action: 'cancel', reason: ch === '\u0004' ? 'Prompt cancelled (EOF)' : 'Prompt cancelled' };
    }
    if (ch === '\u007f' || ch === '\b') {
      if (state.buf.length > 0) state.buf = state.buf.slice(0, -1);
      continue;
    }
    if (code < 0x20) {
      continue;
    }
    state.buf += ch;
  }
  return { action: 'continue' };
}

function promptHidden(promptText) {
  return new Promise((resolve, reject) => {
    if (!process.stdin.isTTY) {
      reject(new Error('Passphrase required. Supply AGY_BYOK_PASSPHRASE (or --passphrase) in non-interactive shells.'));
      return;
    }
    const stdin = process.stdin;
    const stderr = process.stderr;
    stderr.write(promptText);
    const wasRaw = Boolean(stdin.isRaw);
    if (typeof stdin.setRawMode === 'function') stdin.setRawMode(true);
    stdin.resume();

    const state = { buf: '', escState: 'none' };
    const onData = (chunk) => {
      const res = processHiddenPromptChunk(state, chunk.toString('utf8'));
      if (res.action === 'submit') {
        cleanup();
        stderr.write('\n');
        resolve(res.value);
      } else if (res.action === 'cancel') {
        cleanup();
        stderr.write('\n');
        reject(new Error(res.reason));
      }
    };
    const cleanup = () => {
      stdin.removeListener('data', onData);
      if (typeof stdin.setRawMode === 'function') stdin.setRawMode(wasRaw);
      stdin.pause();
    };
    stdin.on('data', onData);
  });
}

function readAllStdin(maxBytes = MAX_BUNDLE_BYTES) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let settled = false;
    process.stdin.on('data', (c) => {
      if (settled) return;
      total += c.length;
      if (total > maxBytes) {
        settled = true;
        process.stdin.destroy();
        reject(new Error(`Stdin bundle exceeds maximum allowed size (${maxBytes} bytes)`));
        return;
      }
      chunks.push(c);
    });
    process.stdin.on('end', () => {
      if (!settled) {
        settled = true;
        resolve(Buffer.concat(chunks).toString('utf8'));
      }
    });
    process.stdin.on('error', (err) => {
      if (!settled) {
        settled = true;
        reject(err);
      }
    });
  });
}

function warnCliPassphraseExposure() {
  console.error(
    'Warning: --passphrase exposes secrets in process listings (ps) and shell history; prefer the interactive prompt or AGY_BYOK_PASSPHRASE.',
  );
}

function printUsage() {
  console.log(`Antigravity Desktop Companion Hybrid BYOK Proxy v${PROXY_VERSION}

Usage:
  node cli.mjs <command> [options]

Commands:
  import <file|->    Import an Android agy-byok-bundle-v1 (encrypted or plaintext)
                     or raw config_json_v1 into local Desktop storage (0600 perms).
                     Options:
                       --passphrase <str>  Bundle passphrase (prefer prompt or AGY_BYOK_PASSPHRASE;
                                           CLI args are visible in process listings & shell history)
                       -c, --config <path> Destination config path
                       --enable            Force BYOK enabled=true on import

  start              Start the strict-loopback CloudCode Hybrid Proxy server.
                     Options:
                       -p, --port <num>    Loopback port (default: ${DEFAULT_PROXY_PORT} or AGY_BYOK_PROXY_PORT)
                       --host <loopback>   Loopback bind host (default: 127.0.0.1; non-loopback refused)
                       -c, --config <path> Path to imported config file
                       --upstream <urls>   Comma-separated CloudCode upstream base URLs

  models             List active BYOK models and their M1500..M1649 placeholder slots.
                     Options:
                       -c, --config <path> Path to imported config file
                       --json              Emit machine-readable JSON output

  export [file|-]    Re-export stored BYOK profiles as agy-byok-bundle-v1.
                     Options:
                       --plain             Export unencrypted plaintext bundle
                       --passphrase <str>  Encryption passphrase (prefer prompt or AGY_BYOK_PASSPHRASE)
                       -c, --config <path> Source config file path

  help               Show this help message (-h, --help, -v, --version).

Default config path:
  ${getDefaultConfigPath()}
`);
}

async function cmdImport(positionals, flags) {
  const inputArg = positionals[0];
  if (!inputArg) {
    throw new Error('Usage: node cli.mjs import <bundle.json|-> [--passphrase <pass>] [--config <dest>]');
  }

  let rawText;
  if (inputArg === '-') {
    rawText = await readAllStdin(MAX_BUNDLE_BYTES);
  } else {
    const absIn = path.resolve(inputArg);
    if (!fs.existsSync(absIn)) {
      throw new Error(`Input file not found: ${absIn}`);
    }
    const stat = fs.statSync(absIn);
    if (stat.size > MAX_BUNDLE_BYTES) {
      throw new Error(`Input file exceeds maximum allowed bundle size (${MAX_BUNDLE_BYTES} bytes): ${absIn}`);
    }
    rawText = fs.readFileSync(absIn, 'utf8');
  }

  let preParsed;
  try {
    preParsed = JSON.parse(rawText);
  } catch (err) {
    throw new Error(`Input file is not valid JSON: ${err.message}`);
  }

  let passphrase = '';
  if (typeof flags.passphrase === 'string') {
    warnCliPassphraseExposure();
    passphrase = flags.passphrase;
  } else if (process.env.AGY_BYOK_PASSPHRASE) {
    passphrase = process.env.AGY_BYOK_PASSPHRASE;
  } else if (isEncryptedBundleObject(preParsed)) {
    passphrase = await promptHidden('Enter bundle passphrase: ');
  }

  const imported = parseImportInput(preParsed, passphrase);
  if (flags.enable === true) {
    imported.config.enabled = true;
  }

  const destPath = typeof flags.config === 'string' ? path.resolve(flags.config) : getDefaultConfigPath();
  const slotMapCopy = { ...imported.slotMap };
  const health = new AiProfileHealth();
  const { entries } = buildActiveByokEntries(imported.config, slotMapCopy, health, Date.now());

  const savedPath = saveStoredState(destPath, {
    config: imported.config,
    slotMap: slotMapCopy,
  });

  const allSpecs = extractSpecs(imported.config);
  const usable = filterUsableSpecs(allSpecs);

  console.log(`Imported BYOK bundle successfully!`);
  console.log(`  Source format:   ${imported.sourceFormat}${imported.encrypted ? ' (AES-256-GCM encrypted)' : ' (plaintext)'}`);
  console.log(`  Saved to:        ${savedPath} (mode 0600 on POSIX)`);
  console.log(`  BYOK enabled:    ${imported.config.enabled ? 'yes' : 'no'}`);
  console.log(`  Profiles:        ${usable.length} usable / ${allSpecs.length} total`);
  console.log(`  Active slots:    ${entries.length} (MODEL_PLACEHOLDER_M1500..M1649)`);
  if (!imported.config.enabled && usable.length > 0) {
    console.log(`  Note: BYOK is disabled in the imported config. Re-run with --enable to activate.`);
  }
}

async function cmdModels(flags) {
  const cfgPath = typeof flags.config === 'string' ? path.resolve(flags.config) : getDefaultConfigPath();
  const loaded = loadStoredState(cfgPath);
  const health = new AiProfileHealth();
  const slotMapCopy = { ...loaded.slotMap };
  const { entries } = buildActiveByokEntries(loaded.config, slotMapCopy, health, Date.now());

  if (flags.json === true) {
    const safeEntries = entries.map((e) => ({
      slot: e.slot,
      enumName: e.enumName,
      modelKey: e.modelKey,
      displayName: e.displayName,
      profileId: e.profileId,
      profileName: e.profileName,
      providerId: e.providerId,
      wireProtocol: e.wireProtocol,
      rawModelId: e.rawModelId,
      effort: e.effort || null,
      supportsThinking: e.supportsThinking,
      disabled: e.disabled,
    }));
    console.log(
      JSON.stringify(
        {
          configPath: loaded.filePath,
          exists: loaded.exists,
          byokEnabled: Boolean(loaded.config.enabled),
          multiProviderMode: Boolean(loaded.config.multiProviderMode),
          count: safeEntries.length,
          models: safeEntries,
        },
        null,
        2,
      ),
    );
    return;
  }

  if (!loaded.exists) {
    console.log(`No imported config found at ${loaded.filePath}`);
    console.log(`Run: node cli.mjs import <android-export.json>`);
    return;
  }

  const allSpecs = extractSpecs(loaded.config);
  const usable = filterUsableSpecs(allSpecs);
  console.log(`Config: ${loaded.filePath}`);
  console.log(
    `BYOK enabled: ${loaded.config.enabled ? 'yes' : 'no'} | Profiles: ${usable.length}/${allSpecs.length} usable | Multi-provider: ${loaded.config.multiProviderMode ? 'on' : 'off'}`,
  );
  if (entries.length === 0) {
    console.log('No active BYOK models will be injected.');
    return;
  }
  console.log('');
  console.log('SLOT   PROTOCOL   DISPLAY NAME                           SYNTHETIC MODEL KEY');
  console.log('-----  ---------  -------------------------------------  ----------------------------------------');
  for (const e of entries) {
    const slotStr = `M${e.slot}`.padEnd(5);
    const protoStr = String(e.wireProtocol).padEnd(9);
    const nameStr =
      e.displayName.length > 37 ? `${e.displayName.slice(0, 34)}...` : e.displayName.padEnd(37);
    console.log(`${slotStr}  ${protoStr}  ${nameStr}  ${e.modelKey}`);
  }
}

async function cmdExport(positionals, flags) {
  const outArg = positionals[0] || '-';
  const cfgPath = typeof flags.config === 'string' ? path.resolve(flags.config) : getDefaultConfigPath();
  const loaded = loadStoredState(cfgPath);
  if (!loaded.exists) {
    throw new Error(`No imported config found at ${loaded.filePath}`);
  }

  let bundle;
  if (flags.plain === true) {
    bundle = createPlainBundle({
      config: loaded.config,
      slotMap: loaded.slotMap,
    });
    console.error('Warning: exporting UNENCRYPTED plaintext bundle containing API keys.');
  } else {
    let passphrase = '';
    if (typeof flags.passphrase === 'string') {
      warnCliPassphraseExposure();
      passphrase = flags.passphrase;
    } else if (process.env.AGY_BYOK_PASSPHRASE) {
      passphrase = process.env.AGY_BYOK_PASSPHRASE;
    } else {
      const p1 = await promptHidden('Enter passphrase to encrypt bundle: ');
      if (!p1) throw new Error('Passphrase cannot be empty (use --plain for unencrypted export).');
      const p2 = await promptHidden('Confirm passphrase: ');
      if (p1 !== p2) throw new Error('Passphrases do not match.');
      passphrase = p1;
    }
    bundle = encryptBundle({
      config: loaded.config,
      slotMap: loaded.slotMap,
      passphrase,
    });
  }

  if (outArg === '-') {
    process.stdout.write(`${JSON.stringify(bundle, null, 2)}\n`);
    return;
  }

  const saved = writeSecretJsonFile(outArg, bundle);
  console.log(`Exported ${BUNDLE_FORMAT} (${bundle.encrypted ? 'encrypted' : 'plaintext'}) to ${saved}`);
}

async function cmdStart(flags) {
  const rawPort =
    flags.port !== undefined
      ? flags.port
      : process.env.AGY_BYOK_PROXY_PORT !== undefined
        ? process.env.AGY_BYOK_PROXY_PORT
        : DEFAULT_PROXY_PORT;
  const port = parseStrictPort(rawPort);

  const host = normalizeLoopbackHost(typeof flags.host === 'string' ? flags.host : '127.0.0.1');
  const cfgPath = typeof flags.config === 'string' ? path.resolve(flags.config) : getDefaultConfigPath();

  const upstreamRaw =
    typeof flags.upstream === 'string' ? flags.upstream : process.env.AGY_CLOUDCODE_UPSTREAM || '';
  const cloudCodeHosts = upstreamRaw
    ? upstreamRaw
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean)
    : undefined;

  const loaded = loadStoredState(cfgPath);
  const proxy = createHybridProxyServer({
    host,
    port,
    configPath: cfgPath,
    cloudCodeHosts,
  });

  const info = await proxy.start();
  const state = proxy.getState();
  const allSpecs = extractSpecs(state.config);
  const usable = filterUsableSpecs(allSpecs);
  const { entries } = buildActiveByokEntries(state.config, { ...state.slotMap }, proxy.health, Date.now());

  console.log(`Antigravity Desktop Companion BYOK Proxy v${PROXY_VERSION}`);
  console.log(`  Listen:         ${info.listenUrl}`);
  console.log(`  CLOUD_CODE_URL: ${info.cloudCodeUrl}`);
  console.log(`  Health:         ${info.healthUrl}`);
  console.log(`  Config:         ${cfgPath} (${loaded.exists ? 'loaded' : 'not yet imported'})`);
  console.log(
    `  BYOK status:    enabled=${Boolean(state.config.enabled)}, usableProfiles=${usable.length}, activeSlots=${entries.length}`,
  );
  console.log('');
  console.log(`Launch Antigravity Desktop with:`);
  console.log(`  CLOUD_CODE_URL=${info.cloudCodeUrl}`);
  console.log(`Press Ctrl+C to stop.`);

  let shuttingDown = false;
  const shutdown = async (sig) => {
    if (shuttingDown) return;
    shuttingDown = true;
    console.log(`\nReceived ${sig}; shutting down Desktop BYOK Proxy...`);
    try {
      await proxy.stop();
    } catch {
      // ignore shutdown error
    }
    process.exit(0);
  };
  process.on('SIGINT', () => {
    void shutdown('SIGINT');
  });
  process.on('SIGTERM', () => {
    void shutdown('SIGTERM');
  });
}

async function main() {
  checkNodeVersion();
  const { positionals, flags } = parseCliArgs(process.argv.slice(2));
  if (flags.version === true) {
    console.log(PROXY_VERSION);
    return;
  }
  const cmd = positionals[0] || 'help';
  if (flags.help === true || cmd === 'help') {
    printUsage();
    return;
  }

  switch (cmd) {
    case 'import':
      await cmdImport(positionals.slice(1), flags);
      break;
    case 'start':
      await cmdStart(flags);
      break;
    case 'models':
      await cmdModels(flags);
      break;
    case 'export':
      await cmdExport(positionals.slice(1), flags);
      break;
    default:
      throw new Error(`Unknown command "${cmd}". Run "node cli.mjs help" for usage.`);
  }
}

const isDirectExecution =
  Boolean(process.argv[1]) && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));

if (isDirectExecution) {
  main().catch((err) => {
    console.error(`Error: ${err && err.message ? err.message : String(err)}`);
    process.exit(1);
  });
}
