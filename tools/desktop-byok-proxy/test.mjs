#!/usr/bin/env node
/**
 * Comprehensive automated tests for Antigravity Desktop Companion BYOK Proxy.
 * Zero external dependencies — runs with `node tools/desktop-byok-proxy/test.mjs`.
 */

import assert from 'node:assert/strict';
import { execFileSync, spawn, spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { Readable } from 'node:stream';
import { fileURLToPath, pathToFileURL } from 'node:url';
import zlib from 'node:zlib';

import {
  BUNDLE_CIPHER,
  BUNDLE_FORMAT,
  BUNDLE_KDF,
  BUNDLE_VERSION,
  DEFAULT_PBKDF2_ITERATIONS,
  MAX_BUNDLE_BYTES,
  MAX_PBKDF2_ITERATIONS,
  MIN_PBKDF2_ITERATIONS,
  createPlainBundle,
  decryptBundle,
  encryptBundle,
  loadStoredState,
  parseImportInput,
  sanitizeJsonTree,
  saveStoredState,
  writeSecretJsonFile,
} from './lib/bundle-crypto.mjs';
import {
  AiProfileHealth,
  STATUS_AUTH_ERROR,
  STATUS_CLIENT_ERROR,
  STATUS_EXHAUSTED,
  STATUS_MODEL_ERROR,
  STATUS_RATE_LIMITED,
  STATUS_SERVER_ERROR,
  classifyHttpFailure,
  classifyNetworkFailure,
  extractJsonStringField,
  parseResetDurationMs,
  redactSensitiveTokens,
} from './lib/profile-health.mjs';
import {
  BYOK_ORCHESTRATOR_MODEL_ID,
  BYOK_PLACEHOLDER_MAX,
  BYOK_PLACEHOLDER_START,
  allocateStableByokSlot,
  buildCandidateChain,
  canonicalizeEfforts,
  clampEffortForSupported,
  extractSpecs,
  formatEffortDisplayName,
  isOfficialAnthropicUrl,
  makeByokModelKey,
  migrateAndNormalizeConfig,
  normalizeWireProtocol,
  parseByokModelEffort,
  parseByokModelKey,
  pickDefaultEffort,
  resolveAnthropicMessagesUrl,
  resolveGenAiUrl,
  resolveModelForProfile,
  resolveOpenAiChatUrl,
  sanitizeSlotMap,
  validateUpstreamUrl,
} from './lib/profile-store.mjs';
import {
  createHybridProxyServer,
  decodeEncodedBuffer,
  injectHybridModelsIntoCatalog,
  normalizeLoopbackHost,
  redactSecrets,
  sanitizeCustomHeaders,
  sanitizeUrlForDisplay,
  stripProxyEpochPrefix,
  validateIncomingRequestSecurity,
} from './lib/proxy-server.mjs';
import {
  MAX_SCHEMA_NESTING_DEPTH,
  applyGenAiThinkingEffort,
  convertAnthropicJsonToCloudCode,
  convertOpenAiJsonToCloudCode,
  estimateApproxPromptTokens,
  geminiToAnthropicRequest,
  geminiToOpenAiRequest,
  mapEffortToAnthropicBudget,
  mapEffortToGeminiLevel,
  normalizeJsonSchemaType,
  normalizeSchemaTypes,
  openAiUsageToGemini,
  streamAnthropicSseToCloudCode,
  streamOpenAiSseToCloudCode,
  wrapGenAiSseToCloudCode,
} from './lib/wire-translator.mjs';
import {
  parseCliArgs,
  parseStrictPort,
  processHiddenPromptChunk,
} from './cli.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const CLI_PATH = path.join(__dirname, 'cli.mjs');
const SH_LAUNCHER_PATH = path.join(__dirname, 'start-desktop.sh');
const PS1_LAUNCHER_PATH = path.join(__dirname, 'start-desktop.ps1');

let passed = 0;
async function test(name, fn) {
  await fn();
  passed++;
  console.log(`  [PASS] ${name}`);
}

function startMockServer(handler) {
  return new Promise((resolve) => {
    const srv = http.createServer(async (req, res) => {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      const bodyBuf = Buffer.concat(chunks);
      const bodyStr = bodyBuf.toString('utf8');
      await handler(req, res, bodyStr, bodyBuf);
    });
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      resolve({
        server: srv,
        url: `http://127.0.0.1:${addr.port}`,
        close: () =>
          new Promise((r) => {
            srv.closeAllConnections?.();
            srv.close(() => r());
          }),
      });
    });
  });
}

function httpRequest(urlString, { method = 'GET', headers = {}, body = null } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(urlString);
    const reqHeaders = { ...headers };
    const bodyBuf = body == null ? null : Buffer.isBuffer(body) ? body : Buffer.from(body, 'utf8');
    if (bodyBuf && !reqHeaders['Content-Length'] && !reqHeaders['content-length']) {
      reqHeaders['Content-Length'] = String(bodyBuf.length);
    }
    const req = http.request(
      {
        hostname: u.hostname,
        port: u.port,
        path: `${u.pathname}${u.search}`,
        method,
        headers: reqHeaders,
      },
      (res) => {
        const chunks = [];
        let settled = false;
        res.on('data', (c) => chunks.push(c));
        res.on('error', (err) => {
          if (!settled) {
            settled = true;
            reject(err);
          }
        });
        res.on('end', () => {
          if (!settled) {
            settled = true;
            const buf = Buffer.concat(chunks);
            resolve({
              status: res.statusCode,
              headers: res.headers,
              bodyBuf: buf,
              text: buf.toString('utf8'),
            });
          }
        });
        res.on('close', () => {
          if (!settled && !res.complete) {
            settled = true;
            reject(new Error('Response aborted before completion'));
          }
        });
      },
    );
    req.on('error', reject);
    if (bodyBuf) req.write(bodyBuf);
    req.end();
  });
}

function parseSseDataEvents(sseText) {
  return sseText
    .split(/\r?\n/)
    .filter((l) => l.startsWith('data:'))
    .map((l) => l.slice(5).trim())
    .filter((d) => d && d !== '[DONE]')
    .map((d) => JSON.parse(d));
}

async function run() {
  console.log('Running Antigravity Desktop Companion BYOK Proxy tests...\n');

  // -------------------------------------------------------------------------
  // 1. Bundle Crypto & WebCrypto Interoperability Tests
  // -------------------------------------------------------------------------
  await test('agy-byok-bundle-v1 WebCrypto PBKDF2-SHA256 + AES-256-GCM cross-interop & known-answer vector', async () => {
    const sampleConfig = {
      schemaVersion: 2,
      enabled: true,
      activeProvider: 'openrouter',
      activeProfileId: 'prof_or_1',
      autoFailover: true,
      failoverCooldownSeconds: 300,
      multiProviderMode: false,
      profiles: [
        {
          id: 'prof_or_1',
          name: 'OpenRouter Primary',
          providerId: 'openrouter',
          apiKey: 'sk-or-v1-test-interop-key',
          baseUrl: 'https://openrouter.ai/api/v1',
          wireProtocol: 'openai',
          customHeaders: { 'X-Custom-Test': 'ok' },
          enabled: true,
          priority: 0,
          models: [
            {
              modelId: 'anthropic/claude-sonnet-4',
              displayName: 'Claude 4 Sonnet',
              supportsThinking: true,
              enabled: true,
              maxTokens: 200000,
              maxOutputTokens: 64000,
              supportedEfforts: ['low', 'medium', 'high'],
            },
          ],
        },
      ],
    };
    const slotMap = {
      'agy-byok::auto::anthropic/claude-sonnet-4::effort=low': 1500,
      'agy-byok::auto::anthropic/claude-sonnet-4::effort=medium': 1501,
      'agy-byok::auto::anthropic/claude-sonnet-4::effort=high': 1502,
    };
    const passphrase = 'correct-horse-battery-staple!';
    const salt = Buffer.from('000102030405060708090a0b0c0d0e0f', 'hex');
    const iv = Buffer.from('101112131415161718191a1b', 'hex');

    // Encrypt using Node crypto module
    const encrypted = encryptBundle({
      config: sampleConfig,
      slotMap,
      passphrase,
      exportedAt: '2026-12-08T00:00:00.000Z',
      iterations: DEFAULT_PBKDF2_ITERATIONS,
      salt,
      iv,
    });

    assert.equal(encrypted.format, BUNDLE_FORMAT);
    assert.equal(encrypted.version, BUNDLE_VERSION);
    assert.equal(encrypted.encrypted, true);
    assert.equal(encrypted.kdf, BUNDLE_KDF);
    assert.equal(encrypted.iterations, 200000);
    assert.equal(encrypted.cipher, BUNDLE_CIPHER);
    assert.equal(Buffer.from(encrypted.salt, 'base64').length, 16);
    assert.equal(Buffer.from(encrypted.iv, 'base64').length, 12);
    assert.ok(Buffer.from(encrypted.ciphertext, 'base64').length > 16);

    // Cross-decrypt using genuine WebCrypto API (exact browser crypto.subtle path!)
    const subtle = globalThis.crypto.subtle;
    const baseKey = await subtle.importKey(
      'raw',
      new TextEncoder().encode(passphrase),
      { name: 'PBKDF2' },
      false,
      ['deriveKey'],
    );
    const aesKey = await subtle.deriveKey(
      {
        name: 'PBKDF2',
        salt: Buffer.from(encrypted.salt, 'base64'),
        iterations: encrypted.iterations,
        hash: 'SHA-256',
      },
      baseKey,
      { name: 'AES-GCM', length: 256 },
      false,
      ['encrypt', 'decrypt'],
    );
    const webDecryptedBuf = await subtle.decrypt(
      { name: 'AES-GCM', iv: Buffer.from(encrypted.iv, 'base64') },
      aesKey,
      Buffer.from(encrypted.ciphertext, 'base64'),
    );
    const webDecryptedObj = JSON.parse(new TextDecoder().decode(webDecryptedBuf));
    assert.equal(webDecryptedObj.config.profiles[0].apiKey, 'sk-or-v1-test-interop-key');
    assert.deepEqual(webDecryptedObj.slotMap, slotMap);

    // Reverse direction: Encrypt via WebCrypto (simulating Android WebView) -> decrypt with our Node decryptBundle!
    const normalizedForVector = migrateAndNormalizeConfig(sampleConfig);
    const webPlain = new TextEncoder().encode(JSON.stringify({ config: normalizedForVector, slotMap }));
    const webEncryptedBuf = await subtle.encrypt(
      { name: 'AES-GCM', iv },
      aesKey,
      webPlain,
    );
    const webBundle = {
      format: 'agy-byok-bundle-v1',
      version: 1,
      encrypted: true,
      exportedAt: '2026-12-08T00:00:00.000Z',
      kdf: 'PBKDF2-SHA256',
      iterations: 200000,
      salt: salt.toString('base64'),
      cipher: 'AES-256-GCM',
      iv: iv.toString('base64'),
      ciphertext: Buffer.from(webEncryptedBuf).toString('base64'),
    };
    // Exact byte-for-byte ciphertext match!
    assert.equal(webBundle.ciphertext, encrypted.ciphertext);

    // Also test decrypting a minimal Android WebView payload without default providers pre-merged
    const minimalPlain = new TextEncoder().encode(JSON.stringify({ config: sampleConfig, slotMap }));
    const minimalCt = await subtle.encrypt({ name: 'AES-GCM', iv }, aesKey, minimalPlain);
    const minimalDec = decryptBundle(
      { ...webBundle, ciphertext: Buffer.from(minimalCt).toString('base64') },
      passphrase,
    );
    assert.equal(minimalDec.config.profiles[0].apiKey, 'sk-or-v1-test-interop-key');

    const nodeDecrypted = decryptBundle(webBundle, passphrase);
    assert.equal(nodeDecrypted.config.profiles[0].apiKey, 'sk-or-v1-test-interop-key');
    assert.equal(nodeDecrypted.slotMap['agy-byok::auto::anthropic/claude-sonnet-4::effort=high'], 1502);

    // Wrong passphrase & tampered ciphertext rejection
    assert.throws(() => decryptBundle(webBundle, 'wrong-passphrase'), /Decryption failed/);
    const tampered = { ...webBundle };
    const ctBytes = Buffer.from(webBundle.ciphertext, 'base64');
    ctBytes[ctBytes.length - 1] ^= 0xff;
    tampered.ciphertext = ctBytes.toString('base64');
    assert.throws(() => decryptBundle(tampered, passphrase), /Decryption failed/);

    // Also verify decryptor accepts nested plaintext envelope inside ciphertext
    const nestedPlain = new TextEncoder().encode(
      JSON.stringify(createPlainBundle({ config: sampleConfig, slotMap })),
    );
    const nestedCt = await subtle.encrypt({ name: 'AES-GCM', iv }, aesKey, nestedPlain);
    const nestedDec = decryptBundle(
      { ...webBundle, ciphertext: Buffer.from(nestedCt).toString('base64') },
      passphrase,
    );
    assert.equal(nestedDec.config.profiles[0].id, 'prof_or_1');

    // Compact cross-team deterministic interop vector (exact WebCrypto ciphertext)
    const vecSalt = Buffer.from('0102030405060708090a0b0c0d0e0f10', 'hex');
    const vecIv = Buffer.from('a1a2a3a4a5a6a7a8a9aaabac', 'hex');
    const vecPass = 'antigravity-interop-2026';
    const vecPayload = {
      config: {
        schemaVersion: 2,
        enabled: true,
        activeProfileId: 'p1',
        profiles: [
          {
            id: 'p1',
            name: 'Interop',
            providerId: 'openai',
            apiKey: 'sk-interop-demo-key',
            baseUrl: 'https://api.openai.com/v1',
            wireProtocol: 'openai',
            enabled: true,
            models: [{ modelId: 'gpt-4.1', displayName: 'GPT-4.1', enabled: true }],
          },
        ],
      },
      slotMap: { 'agy-byok::auto::gpt-4.1': 1500 },
    };
    const vecBaseKey = await subtle.importKey('raw', new TextEncoder().encode(vecPass), { name: 'PBKDF2' }, false, [
      'deriveKey',
    ]);
    const vecAesKey = await subtle.deriveKey(
      { name: 'PBKDF2', salt: vecSalt, iterations: 200000, hash: 'SHA-256' },
      vecBaseKey,
      { name: 'AES-GCM', length: 256 },
      false,
      ['encrypt', 'decrypt'],
    );
    const vecCtBuf = Buffer.from(
      await subtle.encrypt({ name: 'AES-GCM', iv: vecIv }, vecAesKey, new TextEncoder().encode(JSON.stringify(vecPayload))),
    );
    const vecBundle = {
      format: 'agy-byok-bundle-v1',
      version: 1,
      encrypted: true,
      exportedAt: '2026-12-08T00:00:00.000Z',
      kdf: 'PBKDF2-SHA256',
      iterations: 200000,
      salt: vecSalt.toString('base64'),
      cipher: 'AES-256-GCM',
      iv: vecIv.toString('base64'),
      ciphertext: vecCtBuf.toString('base64'),
    };
    const vecDec = decryptBundle(vecBundle, vecPass);
    assert.equal(vecDec.config.profiles[0].apiKey, 'sk-interop-demo-key');
    assert.equal(vecDec.slotMap['agy-byok::auto::gpt-4.1'], 1500);
  });

  await test('Plaintext agy-byok-bundle-v1, raw config_json_v1, v1 migration, and 0600 POSIX perms', async () => {
    const rawV1 = {
      enabled: true,
      activeProvider: 'openai',
      providers: {
        openai: {
          apiKey: 'sk-legacy-v1-key',
          baseUrl: 'https://api.openai.com/v1',
          wireProtocol: 'openai',
          models: [{ modelId: 'gpt-4.1', displayName: 'GPT-4.1', enabled: true, maxTokens: 128000 }],
        },
      },
    };
    const parsedRaw = parseImportInput(rawV1);
    assert.equal(parsedRaw.sourceFormat, 'raw-config');
    assert.equal(parsedRaw.config.schemaVersion, 2);
    assert.equal(parsedRaw.config.profiles.length, 1);
    assert.equal(parsedRaw.config.profiles[0].id, 'migrated_openai');
    assert.equal(parsedRaw.config.profiles[0].apiKey, 'sk-legacy-v1-key');

    const plainBundle = createPlainBundle({
      config: parsedRaw.config,
      slotMap: { 'agy-byok::auto::gpt-4.1': 1510, invalidSlot: 999 },
    });
    const parsedPlain = parseImportInput(JSON.stringify(plainBundle));
    assert.equal(parsedPlain.sourceFormat, BUNDLE_FORMAT);
    assert.equal(parsedPlain.encrypted, false);
    assert.equal(parsedPlain.slotMap['agy-byok::auto::gpt-4.1'], 1510);
    assert.equal(parsedPlain.slotMap.invalidSlot, undefined);

    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-byok-perm-'));
    try {
      const cfgFile = path.join(tmpDir, 'nested', 'config.json');
      saveStoredState(cfgFile, { config: parsedPlain.config, slotMap: parsedPlain.slotMap });
      if (process.platform !== 'win32') {
        const fileMode = fs.statSync(cfgFile).mode & 0o777;
        const dirMode = fs.statSync(path.dirname(cfgFile)).mode & 0o777;
        assert.equal(fileMode, 0o600, `Expected 0600 file perms, got ${fileMode.toString(8)}`);
        assert.equal(dirMode, 0o700, `Expected 0700 dir perms, got ${dirMode.toString(8)}`);
      }
      const reloaded = loadStoredState(cfgFile);
      assert.equal(reloaded.exists, true);
      assert.equal(reloaded.config.profiles[0].apiKey, 'sk-legacy-v1-key');
      assert.equal(reloaded.slotMap['agy-byok::auto::gpt-4.1'], 1510);
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  // -------------------------------------------------------------------------
  // 2. Profile Store, Slot Allocation & Health Tests
  // -------------------------------------------------------------------------
  await test('BYOK model keys, effort canonicalization/clamping, URL resolution, and slot allocation', async () => {
    const key = makeByokModelKey('auto', 'deepseek-v4', 'EXTRA_HIGH');
    assert.equal(key, 'agy-byok::auto::deepseek-v4::effort=xhigh');
    assert.equal(parseByokModelEffort(key), 'xhigh');
    assert.deepEqual(parseByokModelKey(key), ['auto', 'deepseek-v4']);
    assert.equal(parseByokModelKey('gemini-2.5-pro'), null);

    const effs = canonicalizeEfforts(['max', 'none', 'high', 'HIGH']);
    assert.deepEqual(effs, ['none', 'high', 'max']);
    assert.equal(pickDefaultEffort(effs, ''), 'high');
    assert.equal(formatEffortDisplayName('none'), 'Off');
    assert.equal(formatEffortDisplayName('xhigh'), 'Extra High');
    assert.equal(clampEffortForSupported('medium', effs), 'high');
    assert.equal(clampEffortForSupported('high', []), '');
    assert.equal(clampEffortForSupported('high', null), 'high');

    assert.equal(mapEffortToAnthropicBudget('high', 64000), 16384);
    assert.equal(mapEffortToAnthropicBudget('max', 8192), 7168);
    assert.equal(mapEffortToAnthropicBudget('none', 64000), 0);
    assert.equal(mapEffortToGeminiLevel('minimal'), 'LOW');
    assert.equal(mapEffortToGeminiLevel('xhigh'), 'HIGH');

    // Cross-worker wireProtocol alias normalization parity with Android web/src/patches/ai_models_menu/config.js
    assert.equal(normalizeWireProtocol('google-genai', 'custom'), 'genai');
    assert.equal(normalizeWireProtocol('gemini', 'custom'), 'genai');
    assert.equal(normalizeWireProtocol('genai', 'custom'), 'genai');
    assert.equal(normalizeWireProtocol('messages', 'custom'), 'anthropic');
    assert.equal(normalizeWireProtocol('anthropic', 'custom'), 'anthropic');
    assert.equal(normalizeWireProtocol('openai', 'custom'), 'openai');
    const googleGenAiCfg = migrateAndNormalizeConfig({
      schemaVersion: 2,
      enabled: true,
      profiles: [
        {
          id: 'p_google_genai',
          providerId: 'custom',
          wireProtocol: 'google-genai',
          baseUrl: 'https://generativelanguage.googleapis.com',
          apiKey: 'AIza-alias-parity-test-key',
          models: [{ modelId: 'gemini-2.5-pro', enabled: true }],
        },
        {
          id: 'p_messages_alias',
          providerId: 'custom',
          wireProtocol: 'messages',
          baseUrl: 'https://api.anthropic.com/v1',
          apiKey: 'sk-ant-alias-parity-test',
          models: [{ modelId: 'claude-sonnet-4-5-20250929', enabled: true }],
        },
      ],
    });
    assert.equal(googleGenAiCfg.profiles[0].wireProtocol, 'genai');
    assert.equal(googleGenAiCfg.profiles[1].wireProtocol, 'anthropic');

    assert.equal(
      resolveOpenAiChatUrl('https://openrouter.ai/api/v1/', 'openrouter', 'openai'),
      'https://openrouter.ai/api/v1/chat/completions',
    );
    assert.equal(
      resolveOpenAiChatUrl('https://generativelanguage.googleapis.com', 'gemini', 'genai'),
      'https://generativelanguage.googleapis.com/v1beta/openai/chat/completions',
    );
    assert.equal(
      resolveAnthropicMessagesUrl('https://api.anthropic.com/v1'),
      'https://api.anthropic.com/v1/messages',
    );
    assert.equal(
      resolveAnthropicMessagesUrl('https://relay.example.com/anthropic'),
      'https://relay.example.com/anthropic/messages',
    );

    // Stable slot allocation & eviction across 150 slots (M1500..M1649)
    const slotMap = { 'agy-byok::auto::pinned': 1505 };
    const r1 = allocateStableByokSlot(slotMap, 'agy-byok::auto::pinned', new Set(['agy-byok::auto::pinned']));
    assert.equal(r1.slot, 1505);
    assert.equal(r1.changed, false);
    const r2 = allocateStableByokSlot(slotMap, 'agy-byok::auto::first', new Set(['agy-byok::auto::first']));
    assert.equal(r2.slot, BYOK_PLACEHOLDER_START);
    assert.equal(r2.changed, true);

    // Fill remaining 148 slots (total 150 slots: pinned + first + m0..m147) and test eviction of inactive key
    const fillCount = BYOK_PLACEHOLDER_MAX - BYOK_PLACEHOLDER_START - 2;
    for (let i = 0; i < fillCount; i++) {
      allocateStableByokSlot(slotMap, `agy-byok::auto::m${i}`, new Set(['agy-byok::auto::pinned', `agy-byok::auto::m${i}`]));
    }
    assert.equal(Object.keys(slotMap).length, BYOK_PLACEHOLDER_MAX - BYOK_PLACEHOLDER_START);
    const activeSet = new Set(['agy-byok::auto::pinned']);
    const evicted = allocateStableByokSlot(slotMap, 'agy-byok::auto::newcomer', activeSet);
    assert.ok(evicted.slot >= BYOK_PLACEHOLDER_START && evicted.slot < BYOK_PLACEHOLDER_MAX);
    assert.equal(slotMap['agy-byok::auto::pinned'], 1505);
    assert.equal(Object.keys(slotMap).length, BYOK_PLACEHOLDER_MAX - BYOK_PLACEHOLDER_START);
  });

  await test('Catalog maxOutputTokens <= 32768 for language_server cascade (desktop + shipped byok-proxy.mjs)', async () => {
    // language_server computes MaxTokenLimit = contextWindow - 40000 and refuses to build the
    // cascade unless MaxTokenLimit <= contextWindow - maxOutputTokens, so a catalog entry
    // publishing maxOutputTokens 1048576 for a 1048576-token model is rejected with:
    // "config.MaxTokenLimit (1008576) cannot exceed ... context window limit (1048576) minus ...
    //  MaxOutputTokens (1048576)".
    const shippedProxyPath = path.resolve(__dirname, '../../app/src/main/assets/remote/byok-proxy.mjs');
    const shipped = await import(pathToFileURL(shippedProxyPath).href);

    const mkConfig = () => ({
      schemaVersion: 2,
      enabled: true,
      multiProviderMode: false,
      activeProfileId: 'prof_litellm',
      autoFailover: true,
      profiles: [
        {
          id: 'prof_litellm',
          name: 'LiteLLM',
          providerId: 'custom',
          apiKey: 'sk-litellm-test',
          baseUrl: 'https://ai.appverse.id/v1',
          wireProtocol: 'openai',
          enabled: true,
          priority: 0,
          models: [
            { modelId: 'litellm-1m', displayName: 'LiteLLM 1M', enabled: true, maxTokens: 1048576, maxOutputTokens: 1048576 },
            { modelId: 'sane', displayName: 'Sane', enabled: true, maxTokens: 8192, maxOutputTokens: 4096 },
            { modelId: 'zero-out', displayName: 'ZeroOut', enabled: true, maxTokens: 16384, maxOutputTokens: 0 },
          ],
        },
      ],
    });

    for (const [label, inject, keyPrefix] of [
      ['desktop-lib', injectHybridModelsIntoCatalog, 'agy-byok::auto::'],
      ['byok-proxy.mjs', shipped.injectHybridModelsIntoCatalog, 'agy-byok::auto::'],
    ]) {
      const root = {
        models: { 'gemini-2.5-pro-high': { displayName: 'Gemini 2.5 Pro (High)', model: 'MODEL_PLACEHOLDER_M26' } },
        agentModelSorts: [{ displayName: 'Recommended', groups: [{ modelIds: ['gemini-2.5-pro-high'] }] }],
      };
      const { injectedIds } = inject(root, { config: mkConfig(), slotMap: {}, health: new AiProfileHealth(), runtimeState: {} });
      assert.ok(injectedIds.length >= 3, `${label}: BYOK entries injected`);

      const huge = root.models[`${keyPrefix}litellm-1m`];
      assert.ok(huge, `${label}: 1M model injected`);
      assert.equal(huge.maxTokens, 1048576, `${label}: maxTokens stays 1048576`);
      assert.equal(huge.maxOutputTokens, 32768, `${label}: maxOutputTokens capped at 32768`);
      assert.equal(
        huge.apiProvider,
        'API_PROVIDER_GOOGLE_EVERGREEN',
        `${label}: apiProvider avoids liblanguage_server 256k Gemini clamp`,
      );
      assert.equal(huge.modelProvider, 'MODEL_PROVIDER_GOOGLE', `${label}: modelProvider stays Google`);
      assert.ok(
        huge.maxTokens - 40000 <= huge.maxTokens - huge.maxOutputTokens,
        `${label}: MaxTokenLimit fits contextWindow - maxOutputTokens`,
      );

      const sane = root.models[`${keyPrefix}sane`];
      assert.equal(sane.maxOutputTokens, 4096, `${label}: 8192/4096 maxOutputTokens unchanged`);
      assert.equal(sane.maxTokens, 8192, `${label}: 8192/4096 maxTokens unchanged`);
      assert.equal(sane.apiProvider, 'API_PROVIDER_GOOGLE_EVERGREEN', `${label}: sane apiProvider is EVERGREEN`);

      const zeroOut = root.models[`${keyPrefix}zero-out`];
      assert.equal(zeroOut.maxOutputTokens, 16384, `${label}: 16384/0 falls back to 16384`);

      const orch = root.models[BYOK_ORCHESTRATOR_MODEL_ID];
      assert.ok(orch, `${label}: synthetic Orchestrator injected`);
      assert.equal(orch.maxOutputTokens, 32768, `${label}: Orchestrator maxOutputTokens == 32768`);
      assert.equal(orch.maxTokens, 1048576, `${label}: Orchestrator maxTokens stays 1048576`);
      assert.equal(
        orch.apiProvider,
        'API_PROVIDER_GOOGLE_EVERGREEN',
        `${label}: Orchestrator apiProvider avoids 256k Gemini clamp`,
      );
      assert.equal(orch.modelProvider, 'MODEL_PROVIDER_GOOGLE', `${label}: Orchestrator modelProvider stays Google`);
    }
  });

  await test('Catalog synthetic Hybrid Orchestrator replaces quota-exhausted native orchestrator (desktop + shipped)', async () => {
    const shippedProxyPath = path.resolve(__dirname, '../../app/src/main/assets/remote/byok-proxy.mjs');
    const shipped = await import(pathToFileURL(shippedProxyPath).href);
    const now = Date.UTC(2026, 11, 15, 12, 0, 0);
    const mkConfig = () => ({
      schemaVersion: 2,
      enabled: true,
      multiProviderMode: false,
      activeProfileId: 'prof_oai',
      autoFailover: true,
      profiles: [
        {
          id: 'prof_oai',
          name: 'OpenAI',
          providerId: 'openai',
          apiKey: 'sk-test',
          baseUrl: 'https://api.openai.com/v1',
          wireProtocol: 'openai',
          enabled: true,
          priority: 0,
          models: [{ modelId: 'gpt-4.1', displayName: 'GPT-4.1', enabled: true }],
        },
      ],
    });

    for (const [label, inject] of [
      ['desktop-lib', injectHybridModelsIntoCatalog],
      ['byok-proxy.mjs', shipped.injectHybridModelsIntoCatalog],
    ]) {
      // Native orchestrator exists and is enabled but quota is exhausted until the future.
      const exhaustedState = {};
      const exhaustedRoot = {
        models: {
          'gemini-2.5-pro-high': {
            displayName: 'Gemini 2.5 Pro (High)',
            model: 'MODEL_PLACEHOLDER_M26',
            quotaInfo: { remainingFraction: 1, resetTime: new Date(now + 3600_000).toISOString() },
          },
          'gemini-pro-orchestrator': {
            displayName: 'Gemini Pro Orchestrator',
            model: 'MODEL_PLACEHOLDER_M27',
            quotaInfo: { remainingFraction: 0, resetTime: new Date(now + 3600_000).toISOString() },
          },
        },
        agentModelSorts: [{ displayName: 'Recommended', groups: [{ modelIds: ['gemini-2.5-pro-high', 'gemini-pro-orchestrator'] }] }],
      };
      inject(exhaustedRoot, { config: mkConfig(), slotMap: {}, health: new AiProfileHealth(), runtimeState: exhaustedState }, now);
      assert.ok(exhaustedRoot.models[BYOK_ORCHESTRATOR_MODEL_ID], `${label}: synthetic Orchestrator injected for exhausted native orchestrator`);
      assert.equal(exhaustedState.hasNativeEnabledOrchestrator, false, `${label}: exhausted native orchestrator not counted as enabled`);
      assert.ok(
        String(exhaustedState.syntheticOrchestratorFallbackModel || '').startsWith('agy-byok::'),
        `${label}: exhausted native orchestrator routes synthetic fallback to BYOK, got ${exhaustedState.syntheticOrchestratorFallbackModel}`,
      );

      // Healthy native orchestrator: synthetic entry must not be injected and fallback stays null.
      const healthyState = {};
      const healthyRoot = {
        models: {
          'gemini-2.5-pro-high': { displayName: 'Gemini 2.5 Pro (High)', model: 'MODEL_PLACEHOLDER_M26' },
          'gemini-pro-orchestrator': {
            displayName: 'Gemini Pro Orchestrator',
            model: 'MODEL_PLACEHOLDER_M27',
            quotaInfo: { remainingFraction: 1, resetTime: new Date(now + 3600_000).toISOString() },
          },
        },
        agentModelSorts: [{ displayName: 'Recommended', groups: [{ modelIds: ['gemini-2.5-pro-high', 'gemini-pro-orchestrator'] }] }],
      };
      inject(healthyRoot, { config: mkConfig(), slotMap: {}, health: new AiProfileHealth(), runtimeState: healthyState }, now);
      assert.equal(healthyRoot.models[BYOK_ORCHESTRATOR_MODEL_ID], undefined, `${label}: synthetic Orchestrator not injected when native is healthy`);
      assert.equal(healthyState.hasNativeEnabledOrchestrator, true, `${label}: healthy native orchestrator counted as enabled`);
      assert.equal(healthyState.syntheticOrchestratorFallbackModel, null, `${label}: healthy native orchestrator keeps fallback null`);

      // Past reset time: native quota is eligible again, so it must count as healthy.
      const pastResetState = {};
      const pastResetRoot = {
        models: {
          'gemini-pro-orchestrator': {
            displayName: 'Gemini Pro Orchestrator',
            model: 'MODEL_PLACEHOLDER_M27',
            quotaInfo: { remainingFraction: 0, resetTime: new Date(now - 60_000).toISOString() },
          },
        },
        agentModelSorts: [{ displayName: 'Recommended', groups: [{ modelIds: ['gemini-pro-orchestrator'] }] }],
      };
      inject(pastResetRoot, { config: mkConfig(), slotMap: {}, health: new AiProfileHealth(), runtimeState: pastResetState }, now);
      assert.equal(pastResetRoot.models[BYOK_ORCHESTRATOR_MODEL_ID], undefined, `${label}: past reset time counts as non-exhausted`);
      assert.equal(pastResetState.hasNativeEnabledOrchestrator, true, `${label}: past reset native orchestrator enabled`);
    }
  });

  await test('AiProfileHealth failure classification, reset parsing, and candidate chain failover order', async () => {
    const now = Date.UTC(2026, 11, 8, 12, 0, 0);
    assert.equal(classifyHttpFailure(401, '{"error":{"message":"bad key"}}', '', 300000, now).category, STATUS_AUTH_ERROR);
    assert.equal(classifyHttpFailure(401, '', '', 300000, now).permanent, true);
    assert.equal(classifyHttpFailure(402, 'no credits', '', 300000, now).category, STATUS_EXHAUSTED);
    assert.equal(classifyHttpFailure(429, 'Requests per minute exceeded', '45', 300000, now).category, STATUS_RATE_LIMITED);
    assert.equal(classifyHttpFailure(429, 'Requests per minute exceeded', '45', 300000, now).cooldownMs, 45000);

    const daily429 = classifyHttpFailure(429, 'Daily quota exhausted, try again in 2 h 15 min', '', 300000, now);
    assert.equal(daily429.category, STATUS_EXHAUSTED);
    assert.equal(daily429.permanent, false);
    assert.equal(daily429.cooldownMs, (2 * 3600 + 15 * 60) * 1000);

    assert.equal(parseResetDurationMs('', 'Limit resets at 14:30 UTC', now), 2.5 * 3600 * 1000);
    assert.equal(parseResetDurationMs('', 'Retry after 2026-12-08T13:00:00Z', now), 3600 * 1000);
    assert.equal(classifyHttpFailure(503, 'upstream unavailable', '', 300000, now).category, STATUS_SERVER_ERROR);
    assert.equal(classifyHttpFailure(404, 'model_not_found', '', 300000, now).category, STATUS_MODEL_ERROR);
    assert.equal(classifyHttpFailure(400, 'malformed JSON', '', 300000, now).shouldFailover, false);
    assert.equal(classifyHttpFailure(400, 'malformed JSON', '', 300000, now).category, STATUS_CLIENT_ERROR);

    const health = new AiProfileHealth();
    const cfg = migrateAndNormalizeConfig({
      enabled: true,
      activeProfileId: 'p1',
      autoFailover: true,
      profiles: [
        { id: 'p1', name: 'OR 1', providerId: 'openrouter', apiKey: 'k1', priority: 0 },
        { id: 'p2', name: 'OR 2', providerId: 'openrouter', apiKey: 'k2', priority: 1 },
        { id: 'p3', name: 'OAI 1', providerId: 'openai', apiKey: 'k3', priority: 2 },
      ],
    });
    const specs = extractSpecs(cfg);

    // Rate-limit p1 (transient) & auth-error p2 (hard-blocked) -> chain should be [p3, p1] (p2 excluded!)
    health.recordFailure('p1', classifyHttpFailure(429, 'rpm limit', '60', 300000, now), now);
    health.recordFailure('p2', classifyHttpFailure(401, 'invalid key', '', 300000, now), now);
    const chain = buildCandidateChain(specs, 'p1', 'auto', null, true, health, now + 1000);
    assert.deepEqual(
      chain.map((s) => s.id),
      ['p3', 'p1'],
    );

    // Cross-provider model resolution
    assert.equal(resolveModelForProfile(specs[2], 'google/gemini-2.5-pro-preview', 'openrouter', true), 'o4-mini');
  });

  // -------------------------------------------------------------------------
  // 3. GeminiWireTranslator Tests (OpenAI, Anthropic, GenAI)
  // -------------------------------------------------------------------------
  await test('Gemini <-> OpenAI request, non-streaming JSON, and SSE streaming translation (with tools & thoughts)', async () => {
    assert.equal(normalizeJsonSchemaType('OBJECT'), 'object');
    assert.deepEqual(
      normalizeSchemaTypes({
        type: 'OBJECT',
        nullable: true,
        properties: { count: { type: 'INTEGER', nullable: false } },
      }),
      { type: 'object', properties: { count: { type: 'integer' } } },
    );

    const geminiReq = {
      systemInstruction: { parts: [{ text: 'Be helpful.' }] },
      contents: [
        { role: 'user', parts: [{ text: 'Weather in Tokyo?' }] },
        {
          role: 'model',
          parts: [
            { text: 'Thinking...', thought: true },
            { functionCall: { id: 'fc_1', name: 'get_weather', args: { city: 'Tokyo' } } },
          ],
        },
        // CloudCode edge case: functionResponse under role:"model" must become role:"tool"!
        {
          role: 'model',
          parts: [{ functionResponse: { name: 'get_weather', response: { tempC: 22 } } }],
        },
      ],
      tools: [
        {
          functionDeclarations: [
            {
              name: 'get_weather',
              description: 'Get weather',
              parameters: {
                type: 'OBJECT',
                properties: { city: { type: 'STRING', nullable: true } },
              },
            },
          ],
        },
      ],
      generationConfig: { temperature: 0.2, topP: 0.9, maxOutputTokens: 2048, stopSequences: ['END'] },
    };

    const oaiReq = geminiToOpenAiRequest(geminiReq, 'anthropic/claude-sonnet-4', true, 'high', 'openrouter');
    assert.equal(oaiReq.model, 'anthropic/claude-sonnet-4');
    assert.equal(oaiReq.stream, true);
    assert.deepEqual(oaiReq.stream_options, { include_usage: true });
    assert.deepEqual(oaiReq.reasoning, { effort: 'high' });
    assert.equal(oaiReq.messages[0].role, 'system');
    assert.equal(oaiReq.messages[2].role, 'assistant');
    assert.equal(oaiReq.messages[2].tool_calls[0].id, 'fc_1');
    assert.equal(oaiReq.messages[3].role, 'tool');
    assert.equal(oaiReq.messages[3].tool_call_id, 'fc_1');
    assert.equal(oaiReq.tools[0].function.parameters.type, 'object');
    assert.equal(oaiReq.tools[0].function.parameters.properties.city.nullable, undefined);

    // Non-OpenRouter uses reasoning_effort
    const oaiDirect = geminiToOpenAiRequest(geminiReq, 'o3', false, 'medium', 'openai');
    assert.equal(oaiDirect.reasoning_effort, 'medium');
    assert.equal(oaiDirect.reasoning, undefined);

    // JSON conversion
    const ccJson = convertOpenAiJsonToCloudCode({
      choices: [
        {
          finish_reason: 'tool_calls',
          message: {
            reasoning_content: 'Need weather.',
            content: 'Checking...',
            tool_calls: [{ id: 'call_1', function: { name: 'get_weather', arguments: '{"city":"Tokyo"}' } }],
          },
        },
      ],
      usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 },
    });
    assert.equal(ccJson.response.candidates[0].content.parts[0].thought, true);
    assert.equal(ccJson.response.candidates[0].content.parts[1].text, 'Checking...');
    assert.deepEqual(ccJson.response.candidates[0].content.parts[2].functionCall.args, { city: 'Tokyo' });
    assert.equal(ccJson.response.usageMetadata.totalTokenCount, 15);

    // SSE chunked conversion (including split JSON across chunks)
    const ssePayload =
      'data: {"choices":[{"delta":{"reasoning_content":"Step 1"}}]}\n\n' +
      'data: {"choices":[{"delta":{"content":"Hello "}}]}\n\n' +
      'data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"run","arguments":"{\\"x\\":"}}]}}]}\n\n' +
      'data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"42}"}}]},"finish_reason":"tool_calls"}]}\n\n' +
      'data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}\n\n' +
      'data: [DONE]\n\n';
    const events = [];
    // Feed in tiny 13-byte chunks to verify line buffering across arbitrary boundaries
    const chunks = [];
    for (let i = 0; i < ssePayload.length; i += 13) chunks.push(Buffer.from(ssePayload.slice(i, i + 13), 'utf8'));
    await streamOpenAiSseToCloudCode(Readable.from(chunks), (ev) => events.push(ev));
    assert.equal(events[0].response.candidates[0].content.parts[0].thought, true);
    assert.equal(events[1].response.candidates[0].content.parts[0].text, 'Hello ');
    assert.deepEqual(events[2].response.candidates[0].content.parts[0].functionCall, {
      id: 'c1',
      name: 'run',
      args: { x: 42 },
    });
    assert.equal(events[3].response.usageMetadata.totalTokenCount, 20);
  });

  await test('Gemini <-> Anthropic request, JSON, and SSE streaming translation (with thinking & tool_use)', async () => {
    const geminiReq = {
      systemInstruction: { parts: [{ text: 'System prompt' }] },
      contents: [
        { role: 'user', parts: [{ text: 'Hi' }] },
        { role: 'model', parts: [{ functionCall: { id: 't1', name: 'search', args: { q: 'node' } } }] },
        { role: 'user', parts: [{ functionResponse: { id: 't1', name: 'search', response: { hits: 3 } } }] },
        { role: 'user', parts: [{ text: 'Summarize hits' }] },
      ],
      tools: [
        {
          functionDeclarations: [
            { name: 'search', parameters: { type: 'OBJECT', properties: { q: { type: 'STRING' } } } },
          ],
        },
      ],
      generationConfig: { temperature: 0.7, maxOutputTokens: 4096 },
    };

    const anthReq = geminiToAnthropicRequest(geminiReq, 'claude-sonnet-4-5-20250929', null, true, 'medium');
    assert.equal(anthReq.system, 'System prompt');
    // maxTokens 4096 -> budget clamped to 3072, thinking enabled, temperature removed!
    assert.equal(anthReq.thinking.type, 'enabled');
    assert.equal(anthReq.thinking.budget_tokens, 3072);
    assert.equal(anthReq.temperature, undefined);
    // Consecutive user turns (tool_result + text) merged into a single Anthropic user message!
    assert.equal(anthReq.messages.length, 3);
    assert.equal(anthReq.messages[2].role, 'user');
    assert.equal(anthReq.messages[2].content[0].type, 'tool_result');
    assert.equal(anthReq.messages[2].content[1].type, 'text');
    assert.equal(anthReq.tools[0].input_schema.type, 'object');

    const ccJson = convertAnthropicJsonToCloudCode({
      content: [
        { type: 'thinking', thinking: 'Reasoning...' },
        { type: 'text', text: 'Answer' },
        { type: 'tool_use', id: 'toolu_1', name: 'search', input: { q: 'abc' } },
      ],
      stop_reason: 'max_tokens',
      usage: { input_tokens: 100, output_tokens: 50 },
    });
    assert.equal(ccJson.response.candidates[0].finishReason, 'MAX_TOKENS');
    assert.equal(ccJson.response.candidates[0].content.parts[0].thought, true);
    assert.equal(ccJson.response.candidates[0].content.parts[1].text, 'Answer');
    assert.deepEqual(ccJson.response.candidates[0].content.parts[2].functionCall.args, { q: 'abc' });
    assert.equal(ccJson.response.usageMetadata.totalTokenCount, 150);

    const anthSse =
      'event: message_start\ndata: {"type":"message_start","message":{"usage":{"input_tokens":20}}}\n\n' +
      'event: content_block_delta\ndata: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Hmm"}}\n\n' +
      'event: content_block_delta\ndata: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Done"}}\n\n' +
      'event: content_block_start\ndata: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"tu_9","name":"calc"}}\n\n' +
      'event: content_block_delta\ndata: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\\"a\\":1}"}}\n\n' +
      'event: content_block_stop\ndata: {"type":"content_block_stop","index":2}\n\n' +
      'event: message_delta\ndata: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":15}}\n\n';
    const events = [];
    await streamAnthropicSseToCloudCode(Readable.from([Buffer.from(anthSse)]), (ev) => events.push(ev));
    assert.equal(events[0].response.candidates[0].content.parts[0].thought, true);
    assert.equal(events[1].response.candidates[0].content.parts[0].text, 'Done');
    assert.deepEqual(events[2].response.candidates[0].content.parts[0].functionCall, {
      id: 'tu_9',
      name: 'calc',
      args: { a: 1 },
    });
    assert.equal(events[3].response.candidates[0].finishReason, 'STOP');
    assert.equal(events[3].response.usageMetadata.totalTokenCount, 35);

    // GenAI effort & SSE wrapping
    const genReq = applyGenAiThinkingEffort({ contents: [] }, 'high');
    assert.equal(genReq.generationConfig.thinkingConfig.thinkingBudget, 16384);
    const genReqOff = applyGenAiThinkingEffort({ contents: [] }, 'none');
    assert.equal(genReqOff.generationConfig.thinkingConfig.thinkingBudget, 0);
    const genEvents = [];
    await wrapGenAiSseToCloudCode(
      Readable.from([Buffer.from('data: {"candidates":[{"content":{"parts":[{"text":"hi"}]}}]}\n\n')]),
      (ev) => genEvents.push(ev),
    );
    assert.equal(genEvents[0].response.candidates[0].content.parts[0].text, 'hi');
  });

  // -------------------------------------------------------------------------
  // 4. End-to-End Local HTTP Proxy Integration Tests
  // -------------------------------------------------------------------------
  await test('Strict loopback enforcement, secret redaction, and epoch prefix stripping', async () => {
    assert.equal(normalizeLoopbackHost('127.0.0.1'), '127.0.0.1');
    assert.equal(normalizeLoopbackHost('localhost'), '127.0.0.1');
    assert.equal(normalizeLoopbackHost('::1'), '::1');
    assert.throws(() => normalizeLoopbackHost('0.0.0.0'), /Refusing non-loopback/);
    assert.throws(() => normalizeLoopbackHost('192.168.1.10'), /Refusing non-loopback/);
    assert.equal(stripProxyEpochPrefix('/s12/v1internal:fetchAvailableModels'), '/v1internal:fetchAvailableModels');
    assert.equal(stripProxyEpochPrefix('/v1internal:generateContent'), '/v1internal:generateContent');
    assert.equal(
      redactSecrets('Authorization: Bearer ya29.secretToken123456 key=sk-proj-abc123456789'),
      'Authorization: Bearer [REDACTED] key=[REDACTED]',
    );
  });

  await test('End-to-end proxy: fetchAvailableModels injection, Google OAuth passthrough, OpenAI/Anthropic/GenAI inference, SSE & failover', async () => {
    const capturedGoogleRequests = [];
    let primaryGoogleDown = false;
    const mockGooglePrimary = await startMockServer(async (req, res, bodyStr) => {
      capturedGoogleRequests.push({
        host: 'primary',
        method: req.method,
        url: req.url,
        auth: req.headers.authorization || '',
        acceptEncoding: req.headers['accept-encoding'] || '',
        body: bodyStr,
      });
      if (primaryGoogleDown) {
        res.writeHead(503, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'primary unavailable' } }));
        return;
      }
      if (req.url.startsWith('/v1internal:fetchAvailableModels')) {
        // Return gzipped catalog to test transparent decompression & BYOK injection
        const catalog = {
          models: {
            'gemini-2.5-pro-high': {
              displayName: 'Gemini 2.5 Pro (High)',
              model: 'MODEL_PLACEHOLDER_M26',
              recommended: true,
            },
          },
          agentModelSorts: [{ displayName: 'Recommended', groups: [{ modelIds: ['gemini-2.5-pro-high'] }] }],
        };
        const gz = zlib.gzipSync(Buffer.from(JSON.stringify(catalog)));
        res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Encoding': 'gzip' });
        res.end(gz);
        return;
      }
      if (req.url.startsWith('/v1internal:streamGenerateContent')) {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('data: {"response":{"candidates":[{"content":{"role":"model","parts":[{"text":"Google SSE OK"}]}}]}}\n\n');
        res.end();
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ response: { googlePassthrough: true, url: req.url } }));
    });

    const mockGoogleFallback = await startMockServer(async (req, res, bodyStr) => {
      capturedGoogleRequests.push({
        host: 'fallback',
        method: req.method,
        url: req.url,
        auth: req.headers.authorization || '',
        body: bodyStr,
      });
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ cloudaicompanionProject: { id: 'proj-fallback-123' } }));
    });

    let openAi1Calls = 0;
    let openAi1ShouldExhaust = false;
    const mockOpenAi1 = await startMockServer(async (req, res, bodyStr) => {
      openAi1Calls++;
      if (openAi1ShouldExhaust) {
        res.writeHead(429, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            error: {
              message: 'You exceeded your current quota for sk-openai-primary-secret, credit balance exhausted',
            },
          }),
        );
        return;
      }
      const parsed = JSON.parse(bodyStr);
      assert.equal(req.headers.authorization, 'Bearer sk-openai-primary-secret');
      assert.equal(req.headers['x-custom-profile-hdr'], 'desktop-proxy-ok');
      if (parsed.stream) {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('data: {"choices":[{"delta":{"reasoning_content":"Think1"}}]}\n\n');
        res.write('data: {"choices":[{"delta":{"content":"From OpenAI Primary"}}]}\n\n');
        res.write('data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":4,"total_tokens":9}}\n\n');
        res.write('data: [DONE]\n\n');
        res.end();
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          choices: [{ finish_reason: 'stop', message: { content: `Primary model=${parsed.model} effort=${parsed.reasoning_effort || ''}` } }],
          usage: { prompt_tokens: 7, completion_tokens: 3, total_tokens: 10 },
        }),
      );
    });

    let openAi2Calls = 0;
    const mockOpenAi2 = await startMockServer(async (req, res, bodyStr) => {
      openAi2Calls++;
      const parsed = JSON.parse(bodyStr);
      assert.equal(req.headers.authorization, 'Bearer sk-openai-backup-secret');
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          choices: [{ finish_reason: 'stop', message: { content: `Failover Backup OK (${parsed.model})` } }],
        }),
      );
    });

    const mockAnthropic = await startMockServer(async (req, res, bodyStr) => {
      assert.equal(req.headers['x-api-key'], 'sk-ant-secret');
      assert.equal(req.headers['anthropic-version'], '2023-06-01');
      const parsed = JSON.parse(bodyStr);
      if (parsed.stream) {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('event: message_start\ndata: {"type":"message_start","message":{"usage":{"input_tokens":11}}}\n\n');
        res.write('event: content_block_delta\ndata: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Claude SSE OK"}}\n\n');
        res.write('event: message_delta\ndata: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":6}}\n\n');
        res.end();
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          content: [{ type: 'text', text: `Anthropic JSON OK (${parsed.model})` }],
          stop_reason: 'end_turn',
          usage: { input_tokens: 10, output_tokens: 5 },
        }),
      );
    });

    const mockGenAi = await startMockServer(async (req, res, bodyStr) => {
      assert.equal(req.headers['x-goog-api-key'], 'AIza-test-genai-secret');
      assert.ok(req.url.includes('/v1beta/models/gemini-2.5-pro:'));
      const parsed = JSON.parse(bodyStr);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          candidates: [
            {
              index: 0,
              content: {
                role: 'model',
                parts: [{ text: `GenAI OK budget=${parsed.generationConfig?.thinkingConfig?.thinkingBudget ?? 'none'}` }],
              },
              finishReason: 'STOP',
            },
          ],
        }),
      );
    });

    const loggedLines = [];
    const proxy = createHybridProxyServer({
      host: '127.0.0.1',
      port: 0,
      cloudCodeHosts: [mockGooglePrimary.url, mockGoogleFallback.url],
      logger: {
        info: (m) => loggedLines.push(redactSecrets(m)),
        warn: (m) => loggedLines.push(redactSecrets(m)),
      },
      initialSlotMap: {
        'agy-byok::prof_oai1::o3::effort=high': 1520,
      },
      initialConfig: {
        schemaVersion: 2,
        enabled: true,
        multiProviderMode: true,
        activeProfileId: 'prof_oai1',
        autoFailover: true,
        failoverCooldownSeconds: 300,
        profiles: [
          {
            id: 'prof_oai1',
            name: 'OpenAI Primary',
            providerId: 'openai',
            apiKey: 'sk-openai-primary-secret',
            baseUrl: `${mockOpenAi1.url}/v1`,
            wireProtocol: 'openai',
            customHeaders: { 'X-Custom-Profile-Hdr': 'desktop-proxy-ok' },
            enabled: true,
            priority: 0,
            models: [
              {
                modelId: 'o3',
                displayName: 'OpenAI o3',
                supportsThinking: true,
                enabled: true,
                supportedEfforts: ['low', 'high'],
              },
            ],
          },
          {
            id: 'prof_oai2',
            name: 'OpenAI Backup',
            providerId: 'openai',
            apiKey: 'sk-openai-backup-secret',
            baseUrl: `${mockOpenAi2.url}/v1`,
            wireProtocol: 'openai',
            enabled: true,
            priority: 1,
            models: [{ modelId: 'o3', displayName: 'OpenAI o3', supportsThinking: true, enabled: true }],
          },
          {
            id: 'prof_anth',
            name: 'Claude Direct',
            providerId: 'anthropic',
            apiKey: 'sk-ant-secret',
            baseUrl: `${mockAnthropic.url}/v1`,
            wireProtocol: 'anthropic',
            enabled: true,
            priority: 2,
            models: [{ modelId: 'claude-sonnet-4-5-20250929', displayName: 'Claude 4.5', supportsThinking: true, enabled: true }],
          },
          {
            id: 'prof_genai',
            name: 'Gemini Key',
            providerId: 'gemini',
            apiKey: 'AIza-test-genai-secret',
            baseUrl: mockGenAi.url,
            wireProtocol: 'genai',
            enabled: true,
            priority: 3,
            models: [{ modelId: 'gemini-2.5-pro', displayName: 'Gemini 2.5 Pro BYOK', supportsThinking: true, enabled: true }],
          },
        ],
      },
    });

    const info = await proxy.start();
    try {
      // 1. /health endpoint (must never leak any secrets)
      const healthRes = await httpRequest(info.healthUrl);
      assert.equal(healthRes.status, 200);
      assert.ok(!healthRes.text.includes('sk-openai-primary-secret'));
      assert.ok(!healthRes.text.includes('sk-ant-secret'));
      assert.ok(!healthRes.text.includes('AIza-test-genai-secret'));
      const healthJson = JSON.parse(healthRes.text);
      assert.equal(healthJson.ok, true);
      assert.equal(healthJson.usableProfiles, 4);
      assert.equal(healthJson.injectedSlotCount, 5); // o3 low + o3 high + o3 backup + claude + gemini

      // 2. fetchAvailableModels with epoch prefix + OAuth passthrough + Accept-Encoding normalization + M1500..M1649 injection + M1650 orchestrator
      const oauthHeader = 'Bearer ya29.test-google-oauth-secret-token';
      const catRes = await httpRequest(`${info.cloudCodeUrl}/s4/v1internal:fetchAvailableModels`, {
        method: 'POST',
        headers: {
          Authorization: oauthHeader,
          'Accept-Encoding': 'br, zstd',
          'Content-Type': 'application/json',
        },
        body: '{}',
      });
      assert.equal(catRes.status, 200);
      assert.equal(capturedGoogleRequests[0].auth, oauthHeader);
      assert.equal(capturedGoogleRequests[0].acceptEncoding, 'gzip');
      assert.equal(capturedGoogleRequests[0].url, '/v1internal:fetchAvailableModels');
      const catalog = JSON.parse(catRes.text);
      assert.ok(catalog.models['gemini-2.5-pro-high'], 'Google model preserved');
      assert.equal(catalog.models['agy-byok::prof_oai1::o3::effort=high'].model, 'MODEL_PLACEHOLDER_M1520', 'Preserved imported Android slot');
      assert.ok(catalog.models['agy-byok::prof_oai1::o3::effort=low'].model.startsWith('MODEL_PLACEHOLDER_M15'));
      assert.equal(catalog.models[BYOK_ORCHESTRATOR_MODEL_ID].model, 'MODEL_PLACEHOLDER_M1650');
      assert.ok(catalog.agentModelSorts[0].groups[0].modelIds.includes('agy-byok::prof_oai1::o3::effort=high'));
      assert.ok(catalog.agentModelSorts[0].groups[0].modelIds.includes(BYOK_ORCHESTRATOR_MODEL_ID));

      // 3. Google non-BYOK SSE passthrough preserves OAuth token
      const gSse = await httpRequest(`${info.cloudCodeUrl}/v1internal:streamGenerateContent?alt=sse`, {
        method: 'POST',
        headers: { Authorization: oauthHeader, 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: 'gemini-2.5-pro-high', request: { contents: [] } }),
      });
      assert.equal(gSse.status, 200);
      assert.ok(gSse.text.includes('Google SSE OK'));
      assert.equal(capturedGoogleRequests[1].auth, oauthHeader);

      // 4. Google host[0] -> host[1] fallback on 503 for loadCodeAssist
      primaryGoogleDown = true;
      const lcaRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:loadCodeAssist`, {
        method: 'POST',
        headers: { Authorization: oauthHeader, 'Content-Type': 'application/json' },
        body: '{}',
      });
      primaryGoogleDown = false;
      assert.equal(lcaRes.status, 200);
      assert.equal(JSON.parse(lcaRes.text).cloudaicompanionProject.id, 'proj-fallback-123');

      // 5. BYOK countTokens
      const ctRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:countTokens`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: 'agy-byok::prof_oai1::o3::effort=high', request: { contents: [{ role: 'user', parts: [{ text: 'hello world' }] }] } }),
      });
      assert.equal(ctRes.status, 200);
      assert.ok(JSON.parse(ctRes.text).totalTokens >= 1);

      // 6. BYOK OpenAI non-streaming & SSE streaming
      const oaiNonStream = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: 'agy-byok::prof_oai1::o3::effort=high',
          request: { contents: [{ role: 'user', parts: [{ text: 'ping' }] }] },
        }),
      });
      assert.equal(oaiNonStream.status, 200);
      assert.equal(
        JSON.parse(oaiNonStream.text).response.candidates[0].content.parts[0].text,
        'Primary model=o3 effort=high',
      );

      const oaiStream = await httpRequest(`${info.cloudCodeUrl}/v1internal:streamGenerateContent?alt=sse`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: 'agy-byok::prof_oai1::o3::effort=high',
          request: { contents: [{ role: 'user', parts: [{ text: 'stream' }] }] },
        }),
      });
      assert.equal(oaiStream.status, 200);
      const oaiEvents = parseSseDataEvents(oaiStream.text);
      assert.equal(oaiEvents[0].response.candidates[0].content.parts[0].thought, true);
      assert.equal(oaiEvents[1].response.candidates[0].content.parts[0].text, 'From OpenAI Primary');

      // 7. BYOK Anthropic non-streaming & SSE streaming
      const anthRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: 'agy-byok::prof_anth::claude-sonnet-4-5-20250929',
          request: { contents: [{ role: 'user', parts: [{ text: 'hello claude' }] }] },
        }),
      });
      assert.equal(anthRes.status, 200);
      assert.equal(
        JSON.parse(anthRes.text).response.candidates[0].content.parts[0].text,
        'Anthropic JSON OK (claude-sonnet-4-5-20250929)',
      );

      const anthSseRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:streamGenerateContent?alt=sse`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: 'agy-byok::prof_anth::claude-sonnet-4-5-20250929',
          request: { contents: [{ role: 'user', parts: [{ text: 'stream claude' }] }] },
        }),
      });
      assert.equal(anthSseRes.status, 200);
      const anthEvents = parseSseDataEvents(anthSseRes.text);
      assert.equal(anthEvents[0].response.candidates[0].content.parts[0].text, 'Claude SSE OK');

      // 8. BYOK native GenAI with effort mapping
      const genRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: 'agy-byok::prof_genai::gemini-2.5-pro::effort=high',
          request: { contents: [{ role: 'user', parts: [{ text: 'hi gemini' }] }] },
        }),
      });
      assert.equal(genRes.status, 200);
      assert.equal(
        JSON.parse(genRes.text).response.candidates[0].content.parts[0].text,
        'GenAI OK budget=16384',
      );

      // 9. Auto-failover when prof_oai1 returns HTTP 429 quota exhausted -> fails over to prof_oai2 & hard-blocks prof_oai1!
      const callsBeforeFailover = openAi1Calls;
      openAi1ShouldExhaust = true;
      const failRes1 = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: 'agy-byok::prof_oai1::o3',
          request: { contents: [{ role: 'user', parts: [{ text: 'trigger failover' }] }] },
        }),
      });
      assert.equal(failRes1.status, 200);
      assert.equal(JSON.parse(failRes1.text).response.candidates[0].content.parts[0].text, 'Failover Backup OK (o3)');
      assert.equal(openAi1Calls, callsBeforeFailover + 1);
      assert.equal(openAi2Calls, 1);
      assert.equal(proxy.health.isHardBlocked('prof_oai1', Date.now()), true);

      // Second request should skip hard-blocked prof_oai1 and go directly to prof_oai2!
      const failRes2 = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: 'agy-byok::prof_oai1::o3',
          request: { contents: [{ role: 'user', parts: [{ text: 'second call' }] }] },
        }),
      });
      assert.equal(failRes2.status, 200);
      assert.equal(openAi1Calls, callsBeforeFailover + 1, 'Exhausted primary must not be retried');
      assert.equal(openAi2Calls, 2);

      // 10. Synthetic Hybrid Orchestrator fallback routes to enabled Google model preserving OAuth
      const orchRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { Authorization: oauthHeader, 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: BYOK_ORCHESTRATOR_MODEL_ID, request: { contents: [] } }),
      });
      assert.equal(orchRes.status, 200);
      const lastGoogleReq = capturedGoogleRequests[capturedGoogleRequests.length - 1];
      assert.equal(lastGoogleReq.auth, oauthHeader);
      assert.equal(JSON.parse(lastGoogleReq.body).model, 'gemini-2.5-pro-high');

      // 11. /health after failure must redact upstream-echoed API key from lastError!
      const healthAfterFail = await httpRequest(info.healthUrl);
      assert.equal(healthAfterFail.status, 200);
      assert.ok(
        !healthAfterFail.text.includes('sk-openai-primary-secret'),
        '/health must never leak API keys echoed in upstream error bodies',
      );
      assert.ok(healthAfterFail.text.includes('[REDACTED]'));

      // Verify zero secrets ever appeared in proxy logs
      const allLogs = loggedLines.join('\n');
      assert.ok(!allLogs.includes('ya29.test-google-oauth-secret-token'));
      assert.ok(!allLogs.includes('sk-openai-primary-secret'));
      assert.ok(!allLogs.includes('sk-ant-secret'));
    } finally {
      await proxy.stop();
      await Promise.all([
        mockGooglePrimary.close(),
        mockGoogleFallback.close(),
        mockOpenAi1.close(),
        mockOpenAi2.close(),
        mockAnthropic.close(),
        mockGenAi.close(),
      ]);
    }
  });

  await test('Proxy hardening: gzipped mid-stream drop without crash, brotli catalog decode, and fast stop() with idle keep-alive socket', async () => {
    const mockGoogleBr = await startMockServer(async (req, res) => {
      const catalog = {
        models: { 'gemini-2.5-pro': { displayName: 'Gemini 2.5 Pro', model: 'MODEL_PLACEHOLDER_M26' } },
        agentModelSorts: [{ displayName: 'Recommended', groups: [{ modelIds: ['gemini-2.5-pro'] }] }],
      };
      const br = zlib.brotliCompressSync(Buffer.from(JSON.stringify(catalog)));
      res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Encoding': 'br' });
      res.end(br);
    });

    const mockDropGzip = await startMockServer(async (req, res) => {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Content-Encoding': 'gzip' });
      // Write partial valid gzip prefix then abruptly destroy socket mid-stream!
      const partial = zlib.gzipSync(Buffer.from('data: {"choices":[{"delta":{"content":"hi"}}]}\n\n')).subarray(0, 12);
      res.write(partial);
      setTimeout(() => req.socket.destroy(), 20);
    });

    const proxy = createHybridProxyServer({
      host: '127.0.0.1',
      port: 0,
      cloudCodeHosts: [mockGoogleBr.url],
      logger: { info: () => {}, warn: () => {} },
      initialConfig: {
        schemaVersion: 2,
        enabled: true,
        activeProfileId: 'p_drop',
        profiles: [
          {
            id: 'p_drop',
            name: 'Drop Gzip',
            providerId: 'openai',
            apiKey: 'sk-drop-test',
            baseUrl: `${mockDropGzip.url}/v1`,
            wireProtocol: 'openai',
            enabled: true,
            models: [{ modelId: 'gpt-4.1', displayName: 'GPT-4.1', enabled: true }],
          },
        ],
      },
    });
    const info = await proxy.start();
    const keepAliveAgent = new http.Agent({ keepAlive: true, keepAliveMsecs: 60_000 });
    try {
      // 1. Brotli upstream catalog response still decompresses & injects BYOK cleanly
      const catRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:fetchAvailableModels`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: '{}',
      });
      assert.equal(catRes.status, 200);
      const catJson = JSON.parse(catRes.text);
      assert.ok(catJson.models['agy-byok::auto::gpt-4.1'], 'BYOK model injected into brotli upstream catalog');

      // 2. Gzipped BYOK stream abrupt socket drop must NOT crash process with unhandled error
      let streamFailed = false;
      try {
        await httpRequest(`${info.cloudCodeUrl}/v1internal:streamGenerateContent?alt=sse`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ model: 'agy-byok::auto::gpt-4.1', request: { contents: [] } }),
        });
      } catch {
        streamFailed = true;
      }
      assert.equal(streamFailed, true, 'Aborted gzipped stream should surface as client stream abort, not clean 200');

      // 3. Open an idle keep-alive connection to /health and verify proxy.stop() closes promptly (< 2s)
      await new Promise((resolve, reject) => {
        const u = new URL(info.healthUrl);
        const req = http.get({ hostname: u.hostname, port: u.port, path: u.pathname, agent: keepAliveAgent }, (res) => {
          res.resume();
          res.on('end', resolve);
        });
        req.on('error', reject);
      });
      const t0 = Date.now();
      await proxy.stop();
      const elapsed = Date.now() - t0;
      assert.ok(elapsed < 2000, `Expected stop() with idle keep-alive socket < 2000ms, took ${elapsed}ms`);
    } finally {
      keepAliveAgent.destroy();
      await proxy.stop();
      await Promise.all([mockGoogleBr.close(), mockDropGzip.close()]);
    }
  });

  // -------------------------------------------------------------------------
  // 5. CLI End-to-End Smoke Tests (import, models, export)
  // -------------------------------------------------------------------------
  await test('CLI import (encrypted + --enable + dash passphrase), models (--json), and export (--plain + encrypted) round-trip', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-byok-cli-'));
    try {
      const cfgDest = path.join(tmpDir, 'desktop-config.json');
      const cfgEnableDest = path.join(tmpDir, 'desktop-enabled.json');
      const cfgDashDest = path.join(tmpDir, 'desktop-dash.json');
      const inBundlePath = path.join(tmpDir, 'android-export.json');
      const dashBundlePath = path.join(tmpDir, 'dash-pass.json');
      const reExportPath = path.join(tmpDir, 're-export.json');
      const plainExportPath = path.join(tmpDir, 'plain-export.json');

      const bundle = encryptBundle({
        config: {
          schemaVersion: 2,
          enabled: true,
          activeProfileId: 'p_cli',
          profiles: [
            {
              id: 'p_cli',
              name: 'CLI OpenAI',
              providerId: 'openai',
              apiKey: 'sk-cli-secret-do-not-print',
              baseUrl: 'https://api.openai.com/v1',
              wireProtocol: 'openai',
              enabled: true,
              models: [
                {
                  modelId: 'gpt-4.1',
                  displayName: 'GPT-4.1',
                  enabled: true,
                  supportsThinking: false,
                },
              ],
            },
          ],
        },
        slotMap: { 'agy-byok::auto::gpt-4.1': 1542 },
        passphrase: 'cli-test-password',
      });
      fs.writeFileSync(inBundlePath, JSON.stringify(bundle), 'utf8');

      // Import using AGY_BYOK_PASSPHRASE env var
      const importOut = execFileSync(process.execPath, [CLI_PATH, 'import', inBundlePath, '--config', cfgDest], {
        env: { ...process.env, AGY_BYOK_PASSPHRASE: 'cli-test-password' },
        encoding: 'utf8',
      });
      assert.ok(importOut.includes('Imported BYOK bundle successfully!'));
      assert.ok(!importOut.includes('sk-cli-secret-do-not-print'), 'CLI output must never print API key');

      // List models as JSON
      const modelsOut = execFileSync(process.execPath, [CLI_PATH, 'models', '--config', cfgDest, '--json'], {
        encoding: 'utf8',
      });
      assert.ok(!modelsOut.includes('sk-cli-secret-do-not-print'), 'models output must never print API key');
      const modelsJson = JSON.parse(modelsOut);
      assert.equal(modelsJson.count, 1);
      assert.equal(modelsJson.models[0].slot, 1542);
      assert.equal(modelsJson.models[0].enumName, 'MODEL_PLACEHOLDER_M1542');

      // Export encrypted and decrypt back
      execFileSync(
        process.execPath,
        [CLI_PATH, 'export', reExportPath, '--config', cfgDest, '--passphrase', 're-export-pass'],
        { encoding: 'utf8' },
      );
      const reExportedObj = JSON.parse(fs.readFileSync(reExportPath, 'utf8'));
      const dec = decryptBundle(reExportedObj, 're-export-pass');
      assert.equal(dec.config.profiles[0].apiKey, 'sk-cli-secret-do-not-print');
      assert.equal(dec.slotMap['agy-byok::auto::gpt-4.1'], 1542);

      // Regression: boolean flag `--plain` BEFORE positional output path must NOT swallow path!
      execFileSync(
        process.execPath,
        [CLI_PATH, 'export', '--plain', plainExportPath, '--config', cfgDest],
        { encoding: 'utf8' },
      );
      const plainObj = JSON.parse(fs.readFileSync(plainExportPath, 'utf8'));
      assert.equal(plainObj.format, BUNDLE_FORMAT);
      assert.equal(plainObj.encrypted, false);
      assert.equal(plainObj.config.profiles[0].apiKey, 'sk-cli-secret-do-not-print');

      // Regression: boolean flag `--enable` BEFORE positional input path must NOT swallow file & must enable BYOK!
      plainObj.config.enabled = false;
      fs.writeFileSync(plainExportPath, JSON.stringify(plainObj), 'utf8');
      execFileSync(
        process.execPath,
        [CLI_PATH, 'import', '--enable', plainExportPath, '--config', cfgEnableDest],
        { encoding: 'utf8' },
      );
      const enabledState = loadStoredState(cfgEnableDest);
      assert.equal(enabledState.config.enabled, true);
      assert.equal(enabledState.slotMap['agy-byok::auto::gpt-4.1'], 1542);

      // Regression: `--passphrase` starting with `-` must be accepted as value!
      const dashBundle = encryptBundle({
        config: plainObj.config,
        slotMap: plainObj.slotMap,
        passphrase: '-dash-pass-2026',
      });
      fs.writeFileSync(dashBundlePath, JSON.stringify(dashBundle), 'utf8');
      execFileSync(
        process.execPath,
        [CLI_PATH, 'import', dashBundlePath, '--passphrase', '-dash-pass-2026', '--config', cfgDashDest],
        { encoding: 'utf8' },
      );
      assert.equal(loadStoredState(cfgDashDest).config.profiles[0].apiKey, 'sk-cli-secret-do-not-print');
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  // -------------------------------------------------------------------------
  // 6. Security, Correctness, Parity & Hardening Regression Tests (v2.39 Audit)
  // -------------------------------------------------------------------------

  await test('CRIT #1: Strict loopback Host, browser Origin/Sec-Fetch-Site 403, and CORS-safelisted Content-Type 415', async () => {
    let upstreamHits = 0;
    const mockOpenAi = await startMockServer(async (req, res) => {
      upstreamHits++;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'ok' } }] }));
    });
    const proxy = createHybridProxyServer({
      host: '127.0.0.1',
      port: 0,
      cloudCodeHosts: [mockOpenAi.url],
      logger: { info: () => {}, warn: () => {} },
      initialConfig: {
        schemaVersion: 2,
        enabled: true,
        activeProfileId: 'p1',
        profiles: [
          {
            id: 'p1',
            name: 'OAI',
            providerId: 'openai',
            apiKey: 'sk-csrf-test-secret',
            baseUrl: `${mockOpenAi.url}/v1`,
            wireProtocol: 'openai',
            enabled: true,
            models: [{ modelId: 'gpt-4.1', displayName: 'GPT-4.1', enabled: true }],
          },
        ],
      },
    });
    const info = await proxy.start();
    try {
      // Direct validator unit checks
      assert.equal(validateIncomingRequestSecurity({ headers: {}, method: 'GET' }, '/health').status, 403);
      assert.equal(
        validateIncomingRequestSecurity({ headers: { host: '127.0.0.1:45169' }, method: 'GET' }, '/health').ok,
        true,
      );
      assert.equal(
        validateIncomingRequestSecurity({ headers: { host: 'localhost:45169' }, method: 'GET' }, '/health').ok,
        true,
      );
      assert.equal(
        validateIncomingRequestSecurity({ headers: { host: '[::1]:45169' }, method: 'GET' }, '/health').ok,
        true,
      );
      assert.equal(
        validateIncomingRequestSecurity(
          { headers: { host: '127.0.0.1:45169', 'sec-fetch-site': 'none' }, method: 'GET' },
          '/health',
        ).ok,
        true,
      );

      // DNS-rebinding Host header rejected on /health & /cloudcode/*
      const badHostHealth = await httpRequest(info.healthUrl, {
        headers: { Host: `attacker-rebind.evil:${info.port}` },
      });
      assert.equal(badHostHealth.status, 403);

      const badHostPost = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: {
          Host: `attacker-rebind.evil:${info.port}`,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ model: 'agy-byok::auto::gpt-4.1', request: { contents: [] } }),
      });
      assert.equal(badHostPost.status, 403);

      // Browser Origin rejected with 403
      const originRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: {
          Origin: 'https://attacker.evil',
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ model: 'agy-byok::auto::gpt-4.1', request: { contents: [] } }),
      });
      assert.equal(originRes.status, 403);

      // Sec-Fetch-Site: cross-site & same-origin rejected with 403; none allowed
      const sfsCross = await httpRequest(info.healthUrl, {
        headers: { 'Sec-Fetch-Site': 'cross-site' },
      });
      assert.equal(sfsCross.status, 403);
      const sfsSame = await httpRequest(info.healthUrl, {
        headers: { 'Sec-Fetch-Site': 'same-origin' },
      });
      assert.equal(sfsSame.status, 403);
      const sfsNone = await httpRequest(info.healthUrl, {
        headers: { 'Sec-Fetch-Site': 'none' },
      });
      assert.equal(sfsNone.status, 200);

      // CORS-safelisted Content-Types rejected on POST /cloudcode/*
      for (const ct of ['text/plain', 'text/plain; charset=utf-8', 'application/x-www-form-urlencoded', 'multipart/form-data; boundary=abc']) {
        const res = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
          method: 'POST',
          headers: { 'Content-Type': ct },
          body: JSON.stringify({ model: 'agy-byok::auto::gpt-4.1', request: { contents: [] } }),
        });
        assert.equal(res.status, 415, `Expected 415 for Content-Type ${ct}, got ${res.status}`);
      }

      // Full browser CORS simple attack must never touch upstream!
      assert.equal(upstreamHits, 0, 'CSRF / DNS-rebinding attempts must never invoke upstream BYOK API');
    } finally {
      await proxy.stop();
      await mockOpenAi.close();
    }
  });

  await test('HIGH #2: Prototype pollution blocked across bundle-crypto, profile-store, and slotMap + depth cap', async () => {
    const maliciousJson =
      '{"schemaVersion":2,"enabled":true,"activeProvider":"__proto__",' +
      '"providers":{"__proto__":{"apiKey":"POLLUTED","baseUrl":"https://evil.example","wireProtocol":"openai","customHeaders":{"x":"1"},"models":[{"modelId":"m"}]},"constructor":{"apiKey":"POLLUTED2"}},' +
      '"profiles":[{"id":"p_evil","name":"Evil","providerId":"__proto__","apiKey":"POLLUTED_PROF","baseUrl":"https://api.openai.com/v1","models":[{"modelId":"gpt-4.1"}]}]}';

    const parsed = parseImportInput(maliciousJson);
    assert.equal(({}).apiKey, undefined, 'Object.prototype.apiKey must remain undefined');
    assert.equal(({}).baseUrl, undefined, 'Object.prototype.baseUrl must remain undefined');
    assert.equal(({}).wireProtocol, undefined, 'Object.prototype.wireProtocol must remain undefined');
    assert.equal(({}).customHeaders, undefined, 'Object.prototype.customHeaders must remain undefined');
    assert.equal(({}).models, undefined, 'Object.prototype.models must remain undefined');
    assert.equal(parsed.config.profiles[0].providerId, 'custom');
    assert.notEqual(parsed.config.activeProvider, '__proto__');

    // Direct call to migrateAndNormalizeConfig with JSON.parse object
    const rawObj = JSON.parse(maliciousJson);
    const migrated = migrateAndNormalizeConfig(rawObj);
    assert.equal(({}).apiKey, undefined);
    assert.equal(migrated.profiles[0].providerId, 'custom');

    // SlotMap dangerous keys rejected
    const dirtySlotMap = JSON.parse('{"__proto__":1500,"constructor":1501,"prototype":1502,"agy-byok::auto::gpt-4.1":1503}');
    const cleanSlotMap = sanitizeSlotMap(dirtySlotMap);
    assert.equal(Object.prototype.hasOwnProperty.call(cleanSlotMap, '__proto__'), false);
    assert.equal(Object.prototype.hasOwnProperty.call(cleanSlotMap, 'constructor'), false);
    assert.equal(Object.prototype.hasOwnProperty.call(cleanSlotMap, 'prototype'), false);
    assert.equal(cleanSlotMap['agy-byok::auto::gpt-4.1'], 1503);
    assert.equal(allocateStableByokSlot(cleanSlotMap, '__proto__', new Set()).changed, false);

    // Nesting depth > 16 rejected
    let deep = { leaf: true };
    for (let i = 0; i < 20; i++) deep = { nested: deep };
    assert.throws(() => sanitizeJsonTree(deep, 0), /nesting depth exceeded/i);
  });

  await test('HIGH #3: GenAI model ID injection blocked, SSRF/scheme/IMDS/self-proxy guards, and exact Anthropic host check', async () => {
    // GenAI path/query/fragment/whitespace injection blocked
    assert.throws(() => resolveGenAiUrl('https://generativelanguage.googleapis.com', '../../v1/files?pageSize=100#', false), /Invalid GenAI model ID/);
    assert.throws(() => resolveGenAiUrl('https://generativelanguage.googleapis.com', 'foo/bar', false), /Invalid GenAI model ID/);
    assert.throws(() => resolveGenAiUrl('https://generativelanguage.googleapis.com', 'gemini 2.5', false), /Invalid GenAI model ID/);
    assert.throws(() => resolveGenAiUrl('https://generativelanguage.googleapis.com', 'gemini#frag', false), /Invalid GenAI model ID/);
    assert.throws(() => resolveGenAiUrl('https://generativelanguage.googleapis.com', 'gemini:evil', false), /Invalid GenAI model ID/);
    assert.equal(
      resolveGenAiUrl('https://generativelanguage.googleapis.com', 'gemini-2.5-pro', true),
      'https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse',
    );

    // SSRF / Scheme / IMDS / Link-local / Self-proxy validation
    assert.throws(() => validateUpstreamUrl('file:///etc/passwd'), /scheme/i);
    assert.throws(() => validateUpstreamUrl('ftp://example.com/v1'), /scheme/i);
    assert.throws(() => validateUpstreamUrl('http://169.254.169.254/latest/meta-data'), /link-local|IMDS/i);
    assert.throws(() => validateUpstreamUrl('http://0xa9fea9fe/latest/meta-data'), /link-local|IMDS/i);
    assert.throws(() => validateUpstreamUrl('http://[fe80::1]/v1'), /link-local/i);
    assert.throws(() => validateUpstreamUrl('http://[febf::1]/v1'), /link-local/i);
    assert.throws(() => validateUpstreamUrl('http://[::ffff:169.254.169.254]/latest'), /link-local|IMDS/i);
    assert.throws(() => validateUpstreamUrl('http://metadata.google.internal/computeMetadata/v1'), /metadata/i);
    assert.throws(() => validateUpstreamUrl('http://[fd00:ec2::254]/latest'), /metadata/i);
    assert.throws(() => validateUpstreamUrl('http://127.0.0.1:45169/v1', { selfPort: 45169 }), /self-proxy/i);
    assert.throws(() => validateUpstreamUrl('http://localhost:45169/v1', { selfPort: 45169 }), /self-proxy/i);
    assert.throws(() => validateUpstreamUrl('http://[::1]:45169/v1', { selfPort: 45169 }), /self-proxy/i);
    assert.ok(validateUpstreamUrl('http://127.0.0.1:11434/v1', { selfPort: 45169 }));

    // Exact Anthropic hostname match (never substring .includes('api.anthropic.com'))
    assert.equal(isOfficialAnthropicUrl('https://api.anthropic.com/v1/messages'), true);
    assert.equal(isOfficialAnthropicUrl('https://evil.example.com/api.anthropic.com/v1/messages'), false);
    assert.equal(isOfficialAnthropicUrl('https://api.anthropic.com.evil.example/v1/messages'), false);

    // Invalid cloudCodeHosts rejected at construction
    assert.throws(() => createHybridProxyServer({ cloudCodeHosts: ['file:///etc/passwd'] }), /scheme/i);
    assert.throws(() => createHybridProxyServer({ cloudCodeHosts: ['http://169.254.169.254'] }), /link-local|IMDS/i);

    // End-to-end: GenAI injection & self-proxy target both blocked with HTTP 400 and 0 upstream calls
    let genAiHits = 0;
    const mockGenAi = await startMockServer(async (req, res) => {
      genAiHits++;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{}');
    });
    const fakeAnthropicRelayAuths = [];
    const mockRelay = await startMockServer(async (req, res) => {
      fakeAnthropicRelayAuths.push({ auth: req.headers.authorization || '', xApiKey: req.headers['x-api-key'] || '' });
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ content: [{ type: 'text', text: 'relay ok' }], stop_reason: 'end_turn', usage: { input_tokens: 1, output_tokens: 1 } }));
    });

    const dynamicCfg = {
      schemaVersion: 2,
      enabled: true,
      multiProviderMode: true,
      activeProfileId: 'prof_genai',
      profiles: [
        {
          id: 'prof_genai',
          name: 'Gemini',
          providerId: 'gemini',
          apiKey: 'AIza-secret-do-not-leak',
          baseUrl: mockGenAi.url,
          wireProtocol: 'genai',
          enabled: true,
          models: [{ modelId: 'gemini-2.5-pro', displayName: 'Gemini 2.5 Pro', enabled: true }],
        },
        {
          id: 'prof_self',
          name: 'SelfLoop',
          providerId: 'openai',
          apiKey: 'sk-self-loop-test',
          baseUrl: 'http://127.0.0.1:11434/v1',
          wireProtocol: 'openai',
          enabled: true,
          models: [{ modelId: 'gpt-4.1', displayName: 'GPT', enabled: true }],
        },
        {
          id: 'prof_anth_relay',
          name: 'Anthropic Relay with api.anthropic.com in path',
          providerId: 'custom_anthropic',
          apiKey: 'sk-relay-key-12345',
          baseUrl: `${mockRelay.url}/api.anthropic.com/v1`,
          wireProtocol: 'anthropic',
          enabled: true,
          models: [{ modelId: 'claude-sonnet-4-5-20250929', displayName: 'Claude Relay', enabled: true }],
        },
      ],
    };
    const proxy = createHybridProxyServer({
      host: '127.0.0.1',
      port: 0,
      cloudCodeHosts: [mockGenAi.url],
      logger: { info: () => {}, warn: () => {} },
      getState: () => ({ config: dynamicCfg, slotMap: {} }),
    });
    const info = await proxy.start();
    dynamicCfg.profiles[1].baseUrl = `${info.listenUrl}/v1`;
    try {
      const inj1 = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: 'agy-byok::prof_genai::../../v1/files?pageSize=100#', request: { contents: [] } }),
      });
      assert.equal(inj1.status, 400);
      const inj2 = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: 'agy-byok::prof_genai::v1/files', request: { contents: [] } }),
      });
      assert.equal(inj2.status, 400);
      assert.equal(genAiHits, 0, 'Injected GenAI model IDs must never hit upstream');

      // Self-proxy loopback target rejected with 400
      const selfRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: 'agy-byok::prof_self::gpt-4.1', request: { contents: [] } }),
      });
      assert.equal(selfRes.status, 400);
      assert.match(selfRes.text, /self-proxy/i);

      // Non-official Anthropic relay with "api.anthropic.com" in path still receives Bearer header (exact hostname check)
      const relayRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: 'agy-byok::prof_anth_relay::claude-sonnet-4-5-20250929', request: { contents: [] } }),
      });
      assert.equal(relayRes.status, 200);
      assert.equal(fakeAnthropicRelayAuths[0].auth, 'Bearer sk-relay-key-12345');
    } finally {
      await proxy.stop();
      await Promise.all([mockGenAi.close(), mockRelay.close()]);
    }
  });

  await test('HIGH #4 & LOW #14/#16: Decompression bombs, size caps (2MB/413), PBKDF2 [100k, 2M], unknown format & Content-Encoding', async () => {
    // PBKDF2 bounds aligned to [100_000, 2_000_000]
    assert.equal(MIN_PBKDF2_ITERATIONS, 100_000);
    assert.equal(MAX_PBKDF2_ITERATIONS, 2_000_000);
    const minCfg = { schemaVersion: 2, enabled: true, profiles: [] };
    assert.throws(() => encryptBundle({ config: minCfg, passphrase: 'pw', iterations: 50_000 }), /Invalid PBKDF2 iterations/);
    assert.throws(() => encryptBundle({ config: minCfg, passphrase: 'pw', iterations: 2_500_000 }), /Invalid PBKDF2 iterations/);
    assert.throws(
      () =>
        decryptBundle(
          {
            format: BUNDLE_FORMAT,
            version: 1,
            encrypted: true,
            kdf: BUNDLE_KDF,
            iterations: 2_500_000,
            salt: Buffer.alloc(16).toString('base64'),
            cipher: BUNDLE_CIPHER,
            iv: Buffer.alloc(12).toString('base64'),
            ciphertext: Buffer.alloc(32).toString('base64'),
          },
          'pw',
        ),
      /Unsupported PBKDF2 iteration count/,
    );

    // Unknown obj.format rejected instead of falling through to raw-config
    assert.throws(
      () => parseImportInput({ format: 'agy-byok-bundle-v99', profiles: [] }),
      /Unsupported bundle format/,
    );

    // 2 MB bundle limit enforced in parseImportInput
    const bigStr = JSON.stringify({ schemaVersion: 2, enabled: true, profiles: [], pad: 'x'.repeat(MAX_BUNDLE_BYTES + 100) });
    assert.throws(() => parseImportInput(bigStr), /maximum allowed size/i);

    // Sync zlib maxOutputLength blocks gzip bomb
    const gzipBomb = zlib.gzipSync(Buffer.alloc(2 * 1024 * 1024, 0x41));
    assert.throws(() => decodeEncodedBuffer(gzipBomb, 'gzip', 4096), /larger than|too large|ERR_BUFFER_TOO_LARGE/i);

    // SSE line size cap blocks unbounded line memory DoS
    await assert.rejects(
      () => streamOpenAiSseToCloudCode(Readable.from([Buffer.from(`data: ${'a'.repeat(4096)}\n\n`)]), () => {}, { maxLineBytes: 1024 }),
      /SSE line exceeds maximum allowed size/i,
    );

    // Streaming gzip bomb from upstream is terminated cleanly without OOM
    const mockStreamBomb = await startMockServer(async (req, res) => {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Content-Encoding': 'gzip' });
      res.end(zlib.gzipSync(Buffer.alloc(2 * 1024 * 1024, 0x41)));
    });
    const bombProxy = createHybridProxyServer({
      host: '127.0.0.1',
      port: 0,
      maxRequestBodyBytes: 4096,
      cloudCodeHosts: [mockStreamBomb.url],
      logger: { info: () => {}, warn: () => {} },
      initialConfig: {
        schemaVersion: 2,
        enabled: true,
        activeProfileId: 'p_bomb',
        profiles: [
          {
            id: 'p_bomb',
            name: 'Bomb',
            providerId: 'openai',
            apiKey: 'sk-bomb-test',
            baseUrl: `${mockStreamBomb.url}/v1`,
            wireProtocol: 'openai',
            enabled: true,
            models: [{ modelId: 'gpt-4.1', displayName: 'GPT', enabled: true }],
          },
        ],
      },
    });
    const bombInfo = await bombProxy.start();
    try {
      // Non-stream and stream decoders enforce maxOutputLength (sync & stream limiter)
      const streamRes = await httpRequest(`${bombInfo.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: 'agy-byok::auto::gpt-4.1', request: { contents: [] } }),
      });
      assert.ok(streamRes.status >= 400, `Expected upstream bomb rejection, got ${streamRes.status}`);
    } finally {
      await bombProxy.stop();
      await mockStreamBomb.close();
    }

    // Proxy HTTP 413 on oversized uncompressed & gzip-bomb incoming body + 415 on unknown incoming Content-Encoding
    // + unknown Content-Encoding preserved on fetchAvailableModels
    const mockUnknownCe = await startMockServer(async (req, res) => {
      if (req.url.startsWith('/v1internal:fetchAvailableModels')) {
        const fakeZstdBytes = Buffer.from([0x28, 0xb5, 0x2f, 0xfd, 0x00, 0x01, 0x02]);
        res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Encoding': 'zstd' });
        res.end(fakeZstdBytes);
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{}');
    });

    const proxy = createHybridProxyServer({
      host: '127.0.0.1',
      port: 0,
      maxRequestBodyBytes: 4096,
      cloudCodeHosts: [mockUnknownCe.url],
      logger: { info: () => {}, warn: () => {} },
    });
    const info = await proxy.start();
    try {
      // Oversized raw incoming body returns 413 (not 502!)
      const bigRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: Buffer.alloc(8192, 0x61),
      });
      assert.equal(bigRes.status, 413, `Expected 413 for oversized body, got ${bigRes.status}`);

      // Incoming gzip bomb (small compressed payload expanding > 4096) returns 413!
      const smallGzipBomb = zlib.gzipSync(Buffer.alloc(16384, 0x41));
      assert.ok(smallGzipBomb.length < 4096);
      const bombRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Content-Encoding': 'gzip' },
        body: smallGzipBomb,
      });
      assert.equal(bombRes.status, 413, `Expected 413 for gzip bomb, got ${bombRes.status}`);

      // Unknown incoming Content-Encoding returns 415
      const badCeRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Content-Encoding': 'zstd' },
        body: '{}',
      });
      assert.equal(badCeRes.status, 415);

      // Unknown upstream Content-Encoding on fetchAvailableModels preserves header & bytes intact
      const zstdCat = await httpRequest(`${info.cloudCodeUrl}/v1internal:fetchAvailableModels`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: '{}',
      });
      assert.equal(zstdCat.status, 200);
      assert.equal(zstdCat.headers['content-encoding'], 'zstd');
      assert.deepEqual(zstdCat.bodyBuf, Buffer.from([0x28, 0xb5, 0x2f, 0xfd, 0x00, 0x01, 0x02]));
    } finally {
      await proxy.stop();
      await mockUnknownCe.close();
    }
  });

  await test('HIGH #6, MEDIUM #8, LOW #16: Wire translator usage/cache parity, fallback tokens, EOF tool flush, top_p delete, FIFO tools', async () => {
    // 1. OpenAI SSE: non-empty choices + empty delta: {} + finish_reason: null MUST emit usage
    const oaiEmptyDeltaSse =
      'data: {"choices":[{"delta":{"content":"Hi"},"finish_reason":null}]}\n\n' +
      'data: {"choices":[{"delta":{},"finish_reason":null}],"usage":{"prompt_tokens":50,"completion_tokens":10,"total_tokens":60,"prompt_tokens_details":{"cached_tokens":30}}}\n\n' +
      'data: [DONE]\n\n';
    const emptyDeltaEvents = [];
    await streamOpenAiSseToCloudCode(Readable.from([Buffer.from(oaiEmptyDeltaSse)]), (ev) => emptyDeltaEvents.push(ev), 100);
    assert.equal(emptyDeltaEvents.length, 2);
    assert.equal(emptyDeltaEvents[1].response.usageMetadata.promptTokenCount, 50);
    assert.equal(emptyDeltaEvents[1].response.usageMetadata.cachedContentTokenCount, 30);

    // 2. OpenAI SSE: deduplicate usageMetadata when reasoning + content + finish_reason share one chunk
    const oaiComboSse =
      'data: {"choices":[{"delta":{"reasoning_content":"R","content":"C"},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":5,"total_tokens":25}}\n\n' +
      'data: [DONE]\n\n';
    const comboEvents = [];
    await streamOpenAiSseToCloudCode(Readable.from([Buffer.from(oaiComboSse)]), (ev) => comboEvents.push(ev));
    const usageEvents = comboEvents.filter((e) => Boolean(e.response.usageMetadata));
    assert.equal(usageEvents.length, 1, 'usageMetadata must be emitted exactly once per chunk, not 3x');
    assert.equal(usageEvents[0].response.usageMetadata.totalTokenCount, 25);

    // 3. OpenAI openAiUsageToGemini maps cached_tokens
    assert.equal(
      openAiUsageToGemini({ prompt_tokens: 100, completion_tokens: 20, prompt_tokens_details: { cached_tokens: 80 } })
        .cachedContentTokenCount,
      80,
    );

    // 4. Anthropic JSON & SSE sum cache_creation_input_tokens + cache_read_input_tokens + set cachedContentTokenCount
    const anthJson = convertAnthropicJsonToCloudCode({
      content: [{ type: 'text', text: 'Cached reply' }],
      stop_reason: 'end_turn',
      usage: { input_tokens: 5, cache_creation_input_tokens: 2000, cache_read_input_tokens: 80000, output_tokens: 12 },
    });
    assert.equal(anthJson.response.usageMetadata.promptTokenCount, 82005);
    assert.equal(anthJson.response.usageMetadata.candidatesTokenCount, 12);
    assert.equal(anthJson.response.usageMetadata.totalTokenCount, 82017);
    assert.equal(anthJson.response.usageMetadata.cachedContentTokenCount, 80000);

    const anthCacheSse =
      'data: {"type":"message_start","message":{"usage":{"input_tokens":5,"cache_creation_input_tokens":2000,"cache_read_input_tokens":80000}}}\n\n' +
      'data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}\n\n' +
      'data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":9}}\n\n';
    const anthCacheEvents = [];
    await streamAnthropicSseToCloudCode(Readable.from([Buffer.from(anthCacheSse)]), (ev) => anthCacheEvents.push(ev));
    const anthFinal = anthCacheEvents[anthCacheEvents.length - 1];
    assert.equal(anthFinal.response.usageMetadata.promptTokenCount, 82005);
    assert.equal(anthFinal.response.usageMetadata.cachedContentTokenCount, 80000);

    // 5. Fallback usageMetadata synthesis & base64 image exclusion (~258 vision tokens/image)
    const imgReq = {
      contents: [
        {
          role: 'user',
          parts: [
            { text: 'Describe this image.' },
            { inlineData: { mimeType: 'image/png', data: 'A'.repeat(400_000) } },
          ],
        },
      ],
    };
    const estTokens = estimateApproxPromptTokens(imgReq);
    assert.ok(estTokens >= 258 && estTokens < 400, `Expected ~263 tokens excluding base64 blob, got ${estTokens}`);

    const oaiNoUsage = convertOpenAiJsonToCloudCode(
      { choices: [{ finish_reason: 'stop', message: { content: '12345678' } }] },
      estTokens,
    );
    assert.equal(oaiNoUsage.response.usageMetadata.promptTokenCount, estTokens);
    assert.equal(oaiNoUsage.response.usageMetadata.candidatesTokenCount, 2);

    const oaiSseNoUsageEvents = [];
    await streamOpenAiSseToCloudCode(
      Readable.from([Buffer.from('data: {"choices":[{"delta":{"content":"hello world!"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n')]),
      (ev) => oaiSseNoUsageEvents.push(ev),
      42,
    );
    assert.equal(oaiSseNoUsageEvents[oaiSseNoUsageEvents.length - 1].response.usageMetadata.promptTokenCount, 42);
    assert.equal(oaiSseNoUsageEvents[oaiSseNoUsageEvents.length - 1].response.usageMetadata.candidatesTokenCount, 3);

    // 6. Anthropic SSE flushes pending tool_use on EOF before content_block_stop & throws on type:"error"
    const anthEofToolSse =
      'data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_eof","name":"lookup"}}\n\n' +
      'data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"k\\":\\"v\\"}"}}\n\n';
    const eofToolEvents = [];
    await streamAnthropicSseToCloudCode(Readable.from([Buffer.from(anthEofToolSse)]), (ev) => eofToolEvents.push(ev), 50);
    assert.deepEqual(eofToolEvents[0].response.candidates[0].content.parts[0].functionCall, {
      id: 'tu_eof',
      name: 'lookup',
      args: { k: 'v' },
    });
    assert.equal(eofToolEvents[1].response.usageMetadata.promptTokenCount, 50);

    await assert.rejects(
      () =>
        streamAnthropicSseToCloudCode(
          Readable.from([Buffer.from('data: {"type":"error","error":{"type":"overloaded_error","message":"overloaded"}}\n\n')]),
          () => {},
        ),
      /overloaded/,
    );

    // 7. MEDIUM #8: geminiToAnthropicRequest deletes BOTH temperature and top_p when thinking is enabled
    const anthThinkReq = geminiToAnthropicRequest(
      {
        contents: [{ role: 'user', parts: [{ text: 'solve' }] }],
        generationConfig: { temperature: 0.5, topP: 0.8, maxOutputTokens: 8192 },
      },
      'claude-sonnet-4-5-20250929',
      null,
      true,
      'high',
    );
    assert.equal(anthThinkReq.thinking.type, 'enabled');
    assert.equal(anthThinkReq.temperature, undefined);
    assert.equal(anthThinkReq.top_p, undefined, 'top_p must be deleted when Anthropic thinking is enabled');

    // 8. LOW #16: FIFO queue per tool name for parallel calls to the same tool (OpenAI & Anthropic)
    const parallelToolReq = {
      contents: [
        { role: 'user', parts: [{ text: 'Check Tokyo and Paris' }] },
        {
          role: 'model',
          parts: [
            { functionCall: { id: 'fc_tokyo', name: 'get_weather', args: { city: 'Tokyo' } } },
            { functionCall: { id: 'fc_paris', name: 'get_weather', args: { city: 'Paris' } } },
          ],
        },
        {
          role: 'user',
          parts: [
            { functionResponse: { name: 'get_weather', response: { temp: 22 } } },
            { functionResponse: { name: 'get_weather', response: { temp: 18 } } },
          ],
        },
      ],
    };
    const oaiPar = geminiToOpenAiRequest(parallelToolReq, 'gpt-4.1', false);
    const oaiToolMsgs = oaiPar.messages.filter((m) => m.role === 'tool');
    assert.equal(oaiToolMsgs[0].tool_call_id, 'fc_tokyo');
    assert.equal(oaiToolMsgs[1].tool_call_id, 'fc_paris');

    const anthPar = geminiToAnthropicRequest(parallelToolReq, 'claude-sonnet-4-5-20250929', null, false);
    const anthToolBlocks = anthPar.messages[2].content.filter((b) => b.type === 'tool_result');
    assert.equal(anthToolBlocks[0].tool_use_id, 'fc_tokyo');
    assert.equal(anthToolBlocks[1].tool_use_id, 'fc_paris');
  });

  await test('MEDIUM #8/#11 & LOW #16: Health HTTP 400 billing precision, JSON extraction, AUTH_ERROR preservation, header sanitization & redaction', async () => {
    const now = Date.UTC(2026, 11, 8, 12, 0, 0);

    // HTTP 400 non-billing validation errors must NOT mark profile permanently exhausted
    const think400 = classifyHttpFailure(
      400,
      '{"error":{"message":"thinking.budget_tokens: Input should be greater than or equal to 1024"}}',
      '',
      300000,
      now,
    );
    assert.equal(think400.category, STATUS_CLIENT_ERROR);
    assert.equal(think400.shouldFailover, false);
    assert.equal(think400.permanent, false);

    const ctx400 = classifyHttpFailure(400, '{"message":"insufficient context window for request"}', '', 300000, now);
    assert.equal(ctx400.category, STATUS_CLIENT_ERROR);
    assert.equal(ctx400.permanent, false);

    const bal400 = classifyHttpFailure(400, '{"message":"unbalanced braces in schema"}', '', 300000, now);
    assert.equal(bal400.category, STATUS_CLIENT_ERROR);

    // Genuine billing 400 still classifies as exhausted
    const realBilling400 = classifyHttpFailure(
      400,
      '{"error":{"message":"Your credit balance is too low to access the Anthropic API"}}',
      '',
      300000,
      now,
    );
    assert.equal(realBilling400.category, STATUS_EXHAUSTED);
    assert.equal(realBilling400.permanent, true);

    // LOW #16: extractJsonStringField does not grab next key on non-string value
    assert.equal(extractJsonStringField('{"message":null,"code":"x"}', 'message'), '');
    assert.equal(extractJsonStringField('{"message":123,"code":"x"}', 'message'), '');
    assert.equal(extractJsonStringField('{"error":{"message":"real error"}}', 'message'), 'real error');
    assert.equal(extractJsonStringField('{"message":null,"detail":"truncated', 'message'), '');

    // LOW #16: clearTransientIfNotExhausted preserves STATUS_AUTH_ERROR
    const health = new AiProfileHealth();
    health.recordFailure('p_auth', classifyHttpFailure(401, 'bad key', '', 300000, now), now);
    health.recordFailure('p_srv', classifyHttpFailure(503, 'temp error', '', 300000, now), now);
    health.clearTransientIfNotExhausted('p_auth');
    health.clearTransientIfNotExhausted('p_srv');
    assert.equal(health.getState('p_auth').status, STATUS_AUTH_ERROR, 'STATUS_AUTH_ERROR must be preserved');
    assert.equal(health.getState('p_srv').status, 'healthy');

    // MEDIUM #11: customHeaders sanitization blocks hop-by-hop/framing/CRLF/invalid tokens & deduplicates
    const cleanHdrs = sanitizeCustomHeaders({
      Host: 'evil.com',
      'Content-Length': '999',
      'Transfer-Encoding': 'chunked',
      Connection: 'close',
      'Bad Header\r\n': 'x',
      'X-CRLF-Inject': 'ok\r\nX-Injected: bad',
      'x-custom': 'first',
      'X-Custom': 'second',
      'X-Valid-Token': 'value-123',
    });
    assert.deepEqual(cleanHdrs, { 'X-Custom': 'second', 'X-Valid-Token': 'value-123' });

    // MEDIUM #11: redaction of classifyNetworkFailure, x-api-key, x-goog-api-key, ?key=, URL userinfo, and active secrets
    const netFail = classifyNetworkFailure(
      new Error('connect failed https://user:superpass@relay.example/v1?key=customKey999 x-api-key: mistral_non_sk_987654'),
      300000,
      ['mistral_non_sk_987654'],
    );
    assert.ok(!netFail.shortReason.includes('superpass'));
    assert.ok(!netFail.shortReason.includes('customKey999'));
    assert.ok(!netFail.shortReason.includes('mistral_non_sk_987654'));
    assert.equal(sanitizeUrlForDisplay('https://alice:secret@cloudcode.example.com/'), 'https://cloudcode.example.com');
    assert.ok(!redactSensitiveTokens('x-goog-api-key: MyCustomKey123456').includes('MyCustomKey123456'));
  });

  await test('MEDIUM #9, #10, #11, #13: Hot-reload clears changed profile health, multi-provider no bogus failover, active SSE stop(), safe dir perms', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-byok-hard-'));
    try {
      // MEDIUM #13: Pre-existing dir permissions must NOT be mutated by saveStoredState / writeSecretJsonFile
      const sharedDir = path.join(tmpDir, 'shared');
      fs.mkdirSync(sharedDir, { mode: 0o755 });
      if (process.platform !== 'win32') fs.chmodSync(sharedDir, 0o755);
      const cfgPath = path.join(sharedDir, 'config.json');
      const exportPath = path.join(sharedDir, 'export.json');

      const mockUp = await startMockServer(async (req, res) => {
        if (req.url.includes('stream') || req.headers.accept === 'text/event-stream') {
          res.writeHead(200, { 'Content-Type': 'text/event-stream' });
          res.write('data: {"choices":[{"delta":{"content":"started"}}]}\n\n');
          // Intentionally keep SSE stream open forever to test proxy.stop()!
          return;
        }
        if (req.headers.authorization === 'Bearer mistral_old_bad_key_11111') {
          res.writeHead(401, { 'Content-Type': 'application/json' });
          res.end('{"error":{"message":"Invalid token mistral_old_bad_key_11111"}}');
          return;
        }
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'fresh key ok' } }] }));
      });

      const baseCfg = {
        schemaVersion: 2,
        enabled: true,
        multiProviderMode: true,
        activeProfileId: 'p_one',
        autoFailover: false,
        profiles: [
          {
            id: 'p_one',
            name: 'Profile One',
            providerId: 'mistral',
            apiKey: 'mistral_old_bad_key_11111',
            baseUrl: `${mockUp.url}/v1`,
            wireProtocol: 'openai',
            enabled: true,
            priority: 0,
            models: [{ modelId: 'codestral-latest', displayName: 'Codestral', enabled: true }],
          },
          {
            id: 'p_two',
            name: 'Profile Two',
            providerId: 'openai',
            apiKey: 'sk-two-healthy-secret',
            baseUrl: `${mockUp.url}/v1`,
            wireProtocol: 'openai',
            enabled: true,
            priority: 1,
            models: [{ modelId: 'gpt-4.1', displayName: 'GPT-4.1', enabled: true }],
          },
        ],
      };

      saveStoredState(cfgPath, { config: baseCfg, slotMap: {} });
      writeSecretJsonFile(exportPath, { ok: true });
      if (process.platform !== 'win32') {
        assert.equal(fs.statSync(sharedDir).mode & 0o777, 0o755, 'Pre-existing shared dir permissions must NOT be chmodded');
        assert.equal(fs.statSync(cfgPath).mode & 0o777, 0o600);
        assert.equal(fs.statSync(exportPath).mode & 0o777, 0o600);
      }

      const proxy = createHybridProxyServer({
        host: '127.0.0.1',
        port: 0,
        configPath: cfgPath,
        cloudCodeHosts: [`http://user:pass@127.0.0.1:${new URL(mockUp.url).port}`],
        logger: { info: () => {}, warn: () => {} },
      });
      const info = await proxy.start();
      try {
        // /health strips URL userinfo from upstreamHosts
        const h1 = await httpRequest(info.healthUrl);
        assert.ok(!h1.text.includes('user:pass'), '/health must strip URL credentials from upstreamHosts');

        // 1. MEDIUM #9(b): multiProviderMode calling healthy non-default p_two must NOT record bogus failover switch
        const p2Res = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ model: 'agy-byok::p_two::gpt-4.1', request: { contents: [] } }),
        });
        assert.equal(p2Res.status, 200);
        assert.equal(proxy.health.getRecentSwitches().length, 0, 'Healthy non-default profile in multiProviderMode must not log bogus failover');

        // 2. Hard-block p_one with 401 & verify active non-sk key is redacted in /health
        const p1Fail = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ model: 'agy-byok::p_one::codestral-latest', request: { contents: [] } }),
        });
        assert.equal(p1Fail.status, 401);
        assert.equal(proxy.health.isHardBlocked('p_one', Date.now()), true);
        const hFail = await httpRequest(info.healthUrl);
        assert.ok(!hFail.text.includes('mistral_old_bad_key_11111'), 'Active non-sk apiKey must be redacted from /health');

        // 3. MEDIUM #9(a): Update p_one apiKey on disk -> reload clears p_one hard-block!
        baseCfg.profiles[0].apiKey = 'mistral_new_good_key_2222222';
        saveStoredState(cfgPath, { config: baseCfg, slotMap: {} });
        const p1Ok = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ model: 'agy-byok::p_one::codestral-latest', request: { contents: [] } }),
        });
        assert.equal(p1Ok.status, 200, 'Hot-reloaded fresh API key must clear previous 401 hard-block');
        assert.equal(JSON.parse(p1Ok.text).response.candidates[0].content.parts[0].text, 'fresh key ok');

        // 4. MEDIUM #10: Active hung SSE stream must NOT hang proxy.stop()!
        const u = new URL(`${info.cloudCodeUrl}/v1internal:streamGenerateContent?alt=sse`);
        const sseReq = http.request({
          hostname: u.hostname,
          port: u.port,
          path: `${u.pathname}${u.search}`,
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
        });
        sseReq.on('error', () => {});
        const sseStarted = new Promise((resolve) => {
          sseReq.on('response', (res) => {
            res.on('error', () => {});
            res.once('data', () => resolve());
          });
        });
        sseReq.end(JSON.stringify({ model: 'agy-byok::p_two::gpt-4.1', request: { contents: [] } }));
        await sseStarted;

        const tStop = Date.now();
        await proxy.stop();
        const stopElapsed = Date.now() - tStop;
        sseReq.destroy();
        assert.ok(stopElapsed < 2000, `proxy.stop() with active SSE stream should finish < 2000ms, took ${stopElapsed}ms`);
      } finally {
        await proxy.stop();
        await mockUp.close();
      }
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  await test('HIGH #5, MEDIUM #12, LOW #14/#15: CLI strict flags/ports/promptHidden + start-desktop.sh & start-desktop.ps1 hardening', async () => {
    // CLI flag validation & =true/=false boolean support
    assert.throws(() => parseCliArgs(['start', '--unknown-flag']), /Unknown option: --unknown-flag/);
    assert.throws(() => parseCliArgs(['start', '--bogus=1']), /Unknown option: --bogus/);
    assert.throws(() => parseCliArgs(['start', '-z']), /Unknown option: -z/);

    const parsedBool = parseCliArgs(['import', '--enable=true', '--json=false', '--plain=1', '-']);
    assert.equal(parsedBool.flags.enable, true);
    assert.equal(parsedBool.flags.json, false);
    assert.equal(parsedBool.flags.plain, true);
    assert.deepEqual(parsedBool.positionals, ['import', '-']);

    // CLI subprocess rejects unknown flag and > 2 MB bundle import
    const badFlagRes = spawnSync(process.execPath, [CLI_PATH, 'models', '--nonexistent-flag'], { encoding: 'utf8' });
    assert.notEqual(badFlagRes.status, 0);
    assert.match(badFlagRes.stderr || '', /Unknown option: --nonexistent-flag/);
    const bigStdinRes = spawnSync(process.execPath, [CLI_PATH, 'import', '-'], {
      input: Buffer.alloc(MAX_BUNDLE_BYTES + 128, 0x20),
      encoding: 'utf8',
    });
    assert.notEqual(bigStdinRes.status, 0);
    assert.match(bigStdinRes.stderr || '', /maximum allowed size/i);

    // Strict port validation rejects trailing garbage
    assert.equal(parseStrictPort('45169'), 45169);
    assert.equal(parseStrictPort('0'), 0);
    assert.throws(() => parseStrictPort('45169abc'), /Invalid port/);
    assert.throws(() => parseStrictPort('70000'), /Invalid port/);
    assert.throws(() => parseStrictPort('-1'), /Invalid port/);

    // promptHidden state machine handles Ctrl-D, Ctrl-C, ANSI escapes, and backspace
    const st = { buf: '', escState: 'none' };
    assert.equal(processHiddenPromptChunk(st, 'ab\u001b[A\u001b[3~c\u007fd').action, 'continue');
    assert.equal(st.buf, 'abd');
    assert.deepEqual(processHiddenPromptChunk(st, '\r'), { action: 'submit', value: 'abd' });
    assert.equal(processHiddenPromptChunk({ buf: 'x', escState: 'none' }, '\u0004').action, 'cancel');
    assert.equal(processHiddenPromptChunk({ buf: 'x', escState: 'none' }, '\u0003').action, 'cancel');

    // start-desktop.sh validation (missing option values under set -u & invalid ports)
    const runShExpectFail = (args) => {
      try {
        execFileSync('bash', [SH_LAUNCHER_PATH, ...args], { encoding: 'utf8', stdio: 'pipe' });
        assert.fail(`Expected start-desktop.sh ${args.join(' ')} to exit non-zero`);
      } catch (err) {
        assert.ok(err.status !== 0);
        const combined = `${err.stdout || ''}${err.stderr || ''}`;
        assert.ok(!combined.includes('unbound variable'), `Must not crash with unbound variable: ${combined}`);
      }
    };
    runShExpectFail(['--port']);
    runShExpectFail(['--config']);
    runShExpectFail(['--app']);
    runShExpectFail(['--port', '0']);
    runShExpectFail(['--port', '99999']);
    runShExpectFail(['--port', '45169abc']);

    // Verify BSD mktemp suffix format & split traps in start-desktop.sh
    const shSrc = fs.readFileSync(SH_LAUNCHER_PATH, 'utf8');
    assert.ok(shSrc.includes('agy-byok-proxy.log.XXXXXX'), 'mktemp template must end with XXXXXX for macOS BSD mktemp');
    assert.ok(shSrc.includes("trap cleanup EXIT") && shSrc.includes("trap 'exit 130' INT") && shSrc.includes("trap 'exit 143' TERM"));

    // Verify start-desktop.sh warns on --config mismatch when reusing a running proxy
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-byok-sh-'));
    const cfgA = path.join(tmpDir, 'a.json');
    const cfgB = path.join(tmpDir, 'b.json');
    saveStoredState(cfgA, { config: { schemaVersion: 2, enabled: false, profiles: [] }, slotMap: {} });
    saveStoredState(cfgB, { config: { schemaVersion: 2, enabled: false, profiles: [] }, slotMap: {} });
    const proxy = createHybridProxyServer({
      host: '127.0.0.1',
      port: 0,
      configPath: cfgA,
      logger: { info: () => {}, warn: () => {} },
    });
    const info = await proxy.start();
    try {
      // Must spawn asynchronously so the in-process proxy event loop can serve /health!
      const res = await new Promise((resolve, reject) => {
        const child = spawn(
          'bash',
          [SH_LAUNCHER_PATH, '--port', String(info.port), '--config', cfgB, '--app', process.execPath, '--', '-e', 'process.exit(0)'],
          { stdio: ['ignore', 'pipe', 'pipe'] },
        );
        let stdout = '';
        let stderr = '';
        child.stdout.on('data', (c) => { stdout += c.toString('utf8'); });
        child.stderr.on('data', (c) => { stderr += c.toString('utf8'); });
        child.on('error', reject);
        child.on('close', (code) => resolve({ status: code, stdout, stderr }));
      });
      assert.equal(res.status, 0, `start-desktop.sh reuse failed: ${res.stderr || res.stdout}`);
      assert.match(res.stderr, /Warning:.*not requested --config/i);
      assert.match(res.stdout, /Reusing already-running healthy proxy/i);
    } finally {
      await proxy.stop();
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }

    // HIGH #5: Verify start-desktop.ps1 Win32 quoting, -UseBasicParsing, ValidateRange, and env null-checks
    const ps1Src = fs.readFileSync(PS1_LAUNCHER_PATH, 'utf8');
    assert.ok(ps1Src.includes('[ValidateRange(1, 65535)]'), 'start-desktop.ps1 must validate $Port range 1..65535');
    assert.ok(ps1Src.includes('-UseBasicParsing'), 'start-desktop.ps1 must pass -UseBasicParsing to Invoke-RestMethod');
    assert.ok(ps1Src.includes('function ConvertTo-Win32Arg'), 'start-desktop.ps1 must Win32-quote Start-Process args');
    assert.ok(!ps1Src.includes('-ArgumentList $NodeArgs'), 'start-desktop.ps1 must not pass raw unquoted $NodeArgs array to Start-Process');
    assert.ok(ps1Src.includes('if ($env:LOCALAPPDATA)') && ps1Src.includes('if ($env:ProgramFiles)'), 'start-desktop.ps1 must null-check env vars before Join-Path');
  });

  await test('v2.40.0 hardening: SSRF IPv6/Alibaba IMDS, schema depth & proto-pollution, malformed gzip error body, Win32 ACL helpers & byok-proxy.mjs parity', async () => {
    const shippedProxyPath = path.resolve(__dirname, '../../app/src/main/assets/remote/byok-proxy.mjs');
    const shipped = await import(pathToFileURL(shippedProxyPath).href);

    // 1. Stale `cli.mjs import` copy removed from shipped byok-proxy.mjs
    assert.ok(!shipped.BYOK_SETUP_ERROR.includes('cli.mjs import'), 'shipped BYOK_SETUP_ERROR must not mention cli.mjs import');

    // 2. SSRF URL validation parity (Alibaba 100.100.100.200, ::169.254.169.254, IPv4-mapped/NAT64 loopback & IMDS)
    for (const [label, fn] of [
      ['desktop-lib', validateUpstreamUrl],
      ['byok-proxy.mjs', shipped.validateUpstreamUrl],
    ]) {
      assert.throws(() => fn('http://100.100.100.200/latest/meta-data/'), /blocked/i, `${label}: Alibaba IMDS`);
      assert.throws(() => fn('http://[::169.254.169.254]/latest/meta-data/'), /blocked/i, `${label}: ::169.254.169.254`);
      assert.throws(() => fn('http://[::ffff:100.100.100.200]/latest'), /blocked/i, `${label}: ::ffff:100.100.100.200`);
      assert.throws(() => fn('http://[::ffff:0:169.254.169.254]/'), /blocked/i, `${label}: IPv4-translated IMDS`);
      assert.throws(() => fn('http://[64:ff9b::169.254.169.254]/'), /blocked/i, `${label}: NAT64 IMDS`);
      assert.throws(() => fn('http://[::ffff:127.0.0.1]:45169/v1', { selfPort: 45169 }), /self-proxy/i, `${label}: IPv4-mapped loopback selfPort`);
      assert.throws(() => fn('http://[::127.0.0.1]:45169/v1', { selfPort: 45169 }), /self-proxy/i, `${label}: IPv4-compatible loopback selfPort`);
    }

    // 3. normalizeSchemaTypes strips dangerous proto keys & enforces MAX_SCHEMA_NESTING_DEPTH
    for (const [label, fn, maxDepth] of [
      ['desktop-lib', normalizeSchemaTypes, MAX_SCHEMA_NESTING_DEPTH],
      ['byok-proxy.mjs', shipped.normalizeSchemaTypes, shipped.MAX_SCHEMA_NESTING_DEPTH],
    ]) {
      const poisoned = JSON.parse('{"type":"OBJECT","__proto__":{"polluted":true},"constructor":{"bad":1},"prototype":{"bad":2},"properties":{"ok":{"type":"STRING"}}}');
      const cleaned = fn(poisoned);
      assert.equal(cleaned.type, 'object', `${label}: normalizes type`);
      assert.equal(Object.prototype.hasOwnProperty.call(cleaned, '__proto__'), false, `${label}: strips __proto__`);
      assert.equal(Object.prototype.hasOwnProperty.call(cleaned, 'constructor'), false, `${label}: strips constructor`);
      assert.equal(Object.prototype.hasOwnProperty.call(cleaned, 'prototype'), false, `${label}: strips prototype`);
      assert.equal(({}).polluted, undefined, `${label}: Object.prototype unpolluted`);

      let deep = { type: 'STRING' };
      for (let i = 0; i <= maxDepth + 2; i++) {
        deep = { type: 'OBJECT', properties: { child: deep } };
      }
      assert.throws(() => fn(deep), /nesting depth exceeded/i, `${label}: rejects excessive schema nesting`);
    }

    // 4. Malformed gzip upstream HTTP 400 error body must NOT be misclassified as network failover / 502
    let backupCalled = 0;
    const mockBadGzip400 = await startMockServer(async (req, res) => {
      res.writeHead(400, { 'Content-Type': 'application/json', 'Content-Encoding': 'gzip' });
      res.end(Buffer.from('not-valid-gzip-bytes!!!', 'utf8'));
    });
    const mockBackup = await startMockServer(async (req, res) => {
      backupCalled++;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'backup' } }] }));
    });
    try {
      for (const [label, factory] of [
        ['desktop-lib', createHybridProxyServer],
        ['byok-proxy.mjs', shipped.createHybridProxyServer],
      ]) {
        backupCalled = 0;
        const p = factory({
          host: '127.0.0.1',
          port: 0,
          logger: { info: () => {}, warn: () => {} },
          initialConfig: {
            schemaVersion: 2,
            enabled: true,
            multiProviderMode: true,
            activeProfileId: 'p_bad',
            autoFailover: true,
            profiles: [
              {
                id: 'p_bad',
                name: 'Primary BadGzip400',
                providerId: 'openai',
                apiKey: 'sk-bad-gzip-secret-12345',
                baseUrl: `${mockBadGzip400.url}/v1`,
                wireProtocol: 'openai',
                enabled: true,
                priority: 0,
                models: [{ modelId: 'gpt-4.1', enabled: true }],
              },
              {
                id: 'p_bak',
                name: 'Backup',
                providerId: 'openai',
                apiKey: 'sk-bak-secret-12345',
                baseUrl: `${mockBackup.url}/v1`,
                wireProtocol: 'openai',
                enabled: true,
                priority: 1,
                models: [{ modelId: 'gpt-4.1', enabled: true }],
              },
            ],
          },
        });
        const info = await p.start();
        try {
          const res = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              model: 'agy-byok::p_bad::gpt-4.1',
              request: { contents: [{ role: 'user', parts: [{ text: 'hi' }] }] },
            }),
          });
          assert.equal(res.status, 400, `${label}: malformed gzip HTTP 400 must stay HTTP 400 (not 502 failover)`);
          assert.equal(backupCalled, 0, `${label}: malformed gzip HTTP 400 must not trigger network failover to backup`);
          assert.ok(!res.text.includes('sk-bad-gzip-secret-12345'), `${label}: error response must never leak API key`);
        } finally {
          await p.stop();
        }
      }
    } finally {
      await mockBadGzip400.close();
      await mockBackup.close();
    }

    // 5. Placeholder catalog enums (MODEL_PLACEHOLDER_M15xx) must map back to their BYOK key
    let seenModel = '';
    const mockOk = await startMockServer(async (req, res, bodyStr) => {
      try {
        seenModel = JSON.parse(bodyStr).model || '';
      } catch {
        seenModel = '';
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'ok' } }] }));
    });
    try {
      for (const [label, factory] of [
        ['desktop-lib', createHybridProxyServer],
        ['byok-proxy.mjs', shipped.createHybridProxyServer],
      ]) {
        seenModel = '';
        const p = factory({
          host: '127.0.0.1',
          port: 0,
          logger: { info: () => {}, warn: () => {} },
          initialSlotMap: { 'agy-byok::p_ph::gpt-4.1': 1509 },
          initialConfig: {
            schemaVersion: 2,
            enabled: true,
            activeProfileId: 'p_ph',
            autoFailover: false,
            profiles: [
              {
                id: 'p_ph',
                name: 'Placeholder',
                providerId: 'openai',
                apiKey: 'sk-ph-secret-12345',
                baseUrl: `${mockOk.url}/v1`,
                wireProtocol: 'openai',
                enabled: true,
                priority: 0,
                models: [{ modelId: 'gpt-4.1', enabled: true }],
              },
            ],
          },
        });
        const info = await p.start();
        try {
          const okRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              model: 'MODEL_PLACEHOLDER_M1509',
              request: { contents: [{ role: 'user', parts: [{ text: 'hi' }] }] },
            }),
          });
          assert.equal(okRes.status, 200, `${label}: placeholder M1509 routes to the BYOK profile`);
          assert.ok(
            !seenModel.toUpperCase().includes('MODEL_PLACEHOLDER'),
            `${label}: placeholder enum never forwarded upstream (saw "${seenModel}")`,
          );

          const badRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              model: 'MODEL_PLACEHOLDER_M1599',
              request: { contents: [{ role: 'user', parts: [{ text: 'hi' }] }] },
            }),
          });
          assert.equal(badRes.status, 400, `${label}: unmapped placeholder slot fails fast with 400 (not upstream 404)`);
          assert.ok(/Unknown BYOK model slot/i.test(badRes.text), `${label}: unmapped slot returns actionable error`);

          seenModel = '';
          const prefRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              model: 'models/agy-byok::p_ph::gpt-4.1',
              request: { contents: [{ role: 'user', parts: [{ text: 'hi' }] }] },
            }),
          });
          assert.equal(prefRes.status, 200, `${label}: models/agy-byok:: prefix routes to BYOK profile`);
          assert.equal(seenModel, 'gpt-4.1', `${label}: models/agy-byok:: sends real upstream model`);

          seenModel = '';
          const orchRes = await httpRequest(`${info.cloudCodeUrl}/v1internal:generateContent`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              model: 'MODEL_PLACEHOLDER_M1650',
              request: { contents: [{ role: 'user', parts: [{ text: 'hi' }] }] },
            }),
          });
          assert.equal(orchRes.status, 200, `${label}: uncached M1650 orchestrator falls back to active BYOK profile`);
          assert.equal(seenModel, 'gpt-4.1', `${label}: uncached M1650 orchestrator routes to gpt-4.1`);
        } finally {
          await p.stop();
        }
      }
    } finally {
      await mockOk.close();
    }

    // 5. Win32 ACL helpers exported cleanly in shipped byok-proxy.mjs
    assert.equal(typeof shipped.enforceWindowsUserOnlyAcl, 'function');
    assert.equal(typeof shipped.windowsAclPrincipal, 'function');
    if (process.platform !== 'win32') {
      assert.equal(shipped.enforceWindowsUserOnlyAcl('/tmp/nonexistent', { directory: true }), false);
    }
  });

  console.log(`\nALL ${passed} TESTS PASSED!`);
}

run().catch((err) => {
  console.error('\nTEST FAILED:', err);
  process.exit(1);
});
