#!/usr/bin/env node
/**
 * Comprehensive automated tests for Antigravity Desktop Companion BYOK Proxy.
 * Zero external dependencies — runs with `node tools/desktop-byok-proxy/test.mjs`.
 */

import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { Readable } from 'node:stream';
import { fileURLToPath } from 'node:url';
import zlib from 'node:zlib';

import {
  BUNDLE_CIPHER,
  BUNDLE_FORMAT,
  BUNDLE_KDF,
  BUNDLE_VERSION,
  DEFAULT_PBKDF2_ITERATIONS,
  createPlainBundle,
  decryptBundle,
  encryptBundle,
  loadStoredState,
  parseImportInput,
  saveStoredState,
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
  parseResetDurationMs,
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
  makeByokModelKey,
  migrateAndNormalizeConfig,
  parseByokModelEffort,
  parseByokModelKey,
  pickDefaultEffort,
  resolveAnthropicMessagesUrl,
  resolveModelForProfile,
  resolveOpenAiChatUrl,
} from './lib/profile-store.mjs';
import {
  createHybridProxyServer,
  normalizeLoopbackHost,
  redactSecrets,
  stripProxyEpochPrefix,
} from './lib/proxy-server.mjs';
import {
  applyGenAiThinkingEffort,
  convertAnthropicJsonToCloudCode,
  convertOpenAiJsonToCloudCode,
  geminiToAnthropicRequest,
  geminiToOpenAiRequest,
  mapEffortToAnthropicBudget,
  mapEffortToGeminiLevel,
  normalizeJsonSchemaType,
  normalizeSchemaTypes,
  streamAnthropicSseToCloudCode,
  streamOpenAiSseToCloudCode,
  wrapGenAiSseToCloudCode,
} from './lib/wire-translator.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const CLI_PATH = path.join(__dirname, 'cli.mjs');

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

  console.log(`\nALL ${passed} TESTS PASSED!`);
}

run().catch((err) => {
  console.error('\nTEST FAILED:', err);
  process.exit(1);
});
