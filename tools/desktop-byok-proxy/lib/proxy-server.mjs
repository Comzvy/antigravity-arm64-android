/**
 * Loopback-only Desktop Companion Hybrid Proxy server (`/cloudcode/*` + `/health`).
 *
 * Mirrors Android's CloudCodeHybridProxy.java:
 * - Strict loopback bind (`127.0.0.1` only) for API key & Google OAuth safety.
 * - Intercepts `/cloudcode/v1internal:fetchAvailableModels` to inject enabled BYOK models
 *   into `MODEL_PLACEHOLDER_M1500..M1649` (`agy-byok::*` + `::effort=` variants) and
 *   synthetic `gemini-pro-orchestrator-hybrid` (`M1650`) when needed.
 * - Routes `agy-byok::*` inference (`generateContent`, `streamGenerateContent`, `countTokens`)
 *   through GeminiWireTranslator (OpenAI / Anthropic / native GenAI) with full auto-failover.
 * - Passes all Google CloudCode requests + `Authorization: Bearer ...` OAuth headers through
 *   transparently to upstream CloudCode hosts without ever stripping or logging tokens/keys.
 */

import fs from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import path from 'node:path';
import { Transform } from 'node:stream';
import zlib from 'node:zlib';
import { URL } from 'node:url';

import { loadStoredState, saveStoredState } from './bundle-crypto.mjs';
import {
  AiProfileHealth,
  STATUS_AUTH_ERROR,
  STATUS_EXHAUSTED,
  classifyHttpFailure,
  classifyNetworkFailure,
  redactSensitiveTokens,
} from './profile-health.mjs';
import {
  AUTO_PROFILE_ID,
  BYOK_MODEL_PREFIX,
  BYOK_ORCHESTRATOR_MODEL_ID,
  BYOK_ORCHESTRATOR_SLOT,
  BYOK_PLACEHOLDER_MAX,
  BYOK_PLACEHOLDER_START,
  DEFAULT_COOLDOWN_SECONDS,
  allocateStableByokSlot,
  buildCandidateChain,
  buildExhaustedPoolErrorMessage,
  clampEffortForSupported,
  extractCanonicalEfforts,
  extractSpecs,
  filterUsableSpecs,
  findModelSupportedEfforts,
  formatEffortDisplayName,
  getUsableProfilesForHybrid,
  isOfficialAnthropicUrl,
  isReasoningModelId,
  isValidModelId,
  makeByokModelKey,
  migrateAndNormalizeConfig,
  parseByokModelEffort,
  parseByokModelKey,
  parsePlaceholderSlot,
  resolvePlaceholderModelKey,
  resolveAnthropicMessagesUrl,
  resolveGenAiUrl,
  resolveModelForProfile,
  resolveOpenAiChatUrl,
  sanitizeSlotMap,
  validateGenAiModelId,
  validateUpstreamUrl,
} from './profile-store.mjs';
import {
  applyGenAiThinkingEffort,
  convertAnthropicJsonToCloudCode,
  convertOpenAiJsonToCloudCode,
  estimateApproxPromptTokens,
  geminiToAnthropicRequest,
  geminiToOpenAiRequest,
  streamAnthropicSseToCloudCode,
  streamOpenAiSseToCloudCode,
  wrapGenAiSseToCloudCode,
} from './wire-translator.mjs';

export const DEFAULT_PROXY_PORT = 45169;
export const PROXY_VERSION = '1.0.0';
export const DEFAULT_CLOUDCODE_HOSTS = Object.freeze([
  'https://daily-cloudcode-pa.googleapis.com',
  'https://cloudcode-pa.googleapis.com',
]);

const CONNECT_TIMEOUT_MS = 15_000;
const STREAM_READ_TIMEOUT_MS = 300_000;
const GENERATE_READ_TIMEOUT_MS = 300_000;
const NON_STREAM_READ_TIMEOUT_MS = 60_000;
export const MAX_REQUEST_BODY_BYTES = 64 * 1024 * 1024;
export const MAX_ERROR_BODY_BYTES = 1 * 1024 * 1024;

const LOOPBACK_HOST_HEADER_RE = /^(127\.0\.0\.1|localhost|\[::1\])(:\d+)?$/i;
const RFC7230_TOKEN_RE = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/;
const SECRET_HEADER_NAME_RE = /(auth|key|token|secret|cookie|credential|bearer|pass)/i;
const CORS_SAFELISTED_CONTENT_TYPES = new Set([
  'text/plain',
  'application/x-www-form-urlencoded',
  'multipart/form-data',
]);
const SUPPORTED_CONTENT_ENCODINGS = new Set(['', 'identity', 'gzip', 'x-gzip', 'br', 'deflate']);

const HOP_BY_HOP_HEADERS = new Set([
  'host',
  'content-length',
  'connection',
  'keep-alive',
  'proxy-authenticate',
  'proxy-authorization',
  'proxy-connection',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade',
  'content-encoding',
]);

function isPlainObject(v) {
  return Boolean(v && typeof v === 'object' && !Array.isArray(v));
}

/**
 * Enforces strict loopback binding so API keys and Google OAuth tokens are never exposed to LAN.
 */
export function normalizeLoopbackHost(host) {
  const h = typeof host === 'string' ? host.trim().toLowerCase() : '127.0.0.1';
  if (!h || h === '127.0.0.1' || h === 'localhost') return '127.0.0.1';
  if (h === '::1' || h === '[::1]') return '::1';
  throw new Error(
    `Refusing non-loopback bind host "${host}". Desktop BYOK Proxy strictly binds to loopback (127.0.0.1) to protect OAuth tokens and API keys.`,
  );
}

/**
 * Redacts Bearer tokens / API keys / URL credentials / active secrets from diagnostic text.
 */
export function redactSecrets(text, extraSecrets = []) {
  return redactSensitiveTokens(text, extraSecrets);
}

/**
 * Strips any URL userinfo credentials before exposing an upstream URL in /health or logs.
 */
export function sanitizeUrlForDisplay(rawUrl) {
  if (typeof rawUrl !== 'string' || !rawUrl.trim()) return '';
  try {
    const u = new URL(rawUrl.trim());
    u.username = '';
    u.password = '';
    return u.toString().replace(/\/+$/, '');
  } catch {
    return redactSecrets(rawUrl);
  }
}

/**
 * Validates incoming requests against browser CSRF and DNS-rebinding attacks:
 * - Enforces strict loopback `Host` header (`127.0.0.1`, `localhost`, `[::1]` with optional port)
 * - Rejects requests carrying `Origin` or `Sec-Fetch-Site` (other than `none`) with HTTP 403
 * - Rejects CORS-safelisted `Content-Type` (`text/plain`, `application/x-www-form-urlencoded`,
 *   `multipart/form-data`) on POST/PUT/PATCH `/cloudcode/*` with HTTP 415
 */
export function validateIncomingRequestSecurity(req, pathname) {
  const headers = (req && req.headers) || {};
  const hostHeader = typeof headers.host === 'string' ? headers.host.trim() : '';
  if (!hostHeader || !LOOPBACK_HOST_HEADER_RE.test(hostHeader)) {
    return {
      ok: false,
      status: 403,
      message: 'Forbidden: Host header must be a loopback address (127.0.0.1, localhost, or [::1])',
    };
  }

  if (headers.origin !== undefined && String(headers.origin).trim() !== '') {
    return {
      ok: false,
      status: 403,
      message: 'Forbidden: browser Origin header is not permitted',
    };
  }

  if (headers['sec-fetch-site'] !== undefined) {
    const sfs = String(headers['sec-fetch-site']).trim().toLowerCase();
    if (sfs && sfs !== 'none') {
      return {
        ok: false,
        status: 403,
        message: 'Forbidden: cross-origin Sec-Fetch-Site header is not permitted',
      };
    }
  }

  const method = String((req && req.method) || 'GET').toUpperCase();
  const isCloudCode = pathname === '/cloudcode' || pathname.startsWith('/cloudcode/');
  if (isCloudCode && (method === 'POST' || method === 'PUT' || method === 'PATCH')) {
    const rawCt = typeof headers['content-type'] === 'string' ? headers['content-type'] : '';
    const mediaType = rawCt.split(';')[0].trim().toLowerCase();
    if (mediaType && CORS_SAFELISTED_CONTENT_TYPES.has(mediaType)) {
      return {
        ok: false,
        status: 415,
        message: `Unsupported Media Type: "${mediaType}" is not permitted on /cloudcode/*; use application/json`,
      };
    }
  }

  return { ok: true, status: 200, message: '' };
}

/**
 * Sanitizes profile customHeaders:
 * - Blocks hop-by-hop and HTTP framing headers (Host, Content-Length, Transfer-Encoding, etc.)
 * - Validates RFC 7230 header field-name token chars and rejects CR/LF/NUL in values
 * - Deduplicates case-insensitively
 */
export function sanitizeCustomHeaders(rawCustomHeaders) {
  const result = {};
  const seenLower = new Map();
  if (!isPlainObject(rawCustomHeaders)) return result;
  for (const [k, v] of Object.entries(rawCustomHeaders)) {
    const kt = String(k || '').trim();
    const vt = String(v ?? '').trim();
    if (!kt || !vt) continue;
    const kl = kt.toLowerCase();
    if (HOP_BY_HOP_HEADERS.has(kl)) continue;
    if (!RFC7230_TOKEN_RE.test(kt)) continue;
    if (/[\r\n\x00]/.test(vt)) continue;
    const prevKey = seenLower.get(kl);
    if (prevKey !== undefined && prevKey !== kt) {
      delete result[prevKey];
    }
    seenLower.set(kl, kt);
    result[kt] = vt;
  }
  return result;
}

function setHeaderCaseInsensitive(headersObj, name, value) {
  const targetLower = name.toLowerCase();
  for (const existing of Object.keys(headersObj)) {
    if (existing.toLowerCase() === targetLower && existing !== name) {
      delete headersObj[existing];
    }
  }
  headersObj[name] = value;
}

function collectAttemptSecrets(cand, sanitizedCustomHeaders) {
  const secrets = [];
  if (cand && typeof cand.apiKey === 'string' && cand.apiKey.trim()) {
    secrets.push(cand.apiKey.trim());
  }
  if (isPlainObject(sanitizedCustomHeaders)) {
    for (const [k, v] of Object.entries(sanitizedCustomHeaders)) {
      if (SECRET_HEADER_NAME_RE.test(k) && typeof v === 'string' && v.trim()) {
        secrets.push(v.trim());
      }
    }
  }
  return secrets;
}

export function stripProxyEpochPrefix(subPath) {
  if (!subPath || typeof subPath !== 'string') return '/';
  if (subPath.startsWith('/s') && subPath.length > 2) {
    let i = 2;
    while (i < subPath.length && subPath[i] >= '0' && subPath[i] <= '9') {
      i++;
    }
    if (i > 2) {
      if (i === subPath.length) return '/';
      if (subPath[i] === '/') return subPath.slice(i);
    }
  }
  return subPath;
}

function isOrchestratorModelKey(k) {
  return (
    k === 'gemini-pro-coordinator' ||
    k === 'gemini-pro-orchestrator' ||
    (typeof k === 'string' && k.startsWith('gemini-pro-orchestrator-'))
  );
}

function isCatalogQuotaExhausted(entry, nowMs = Date.now()) {
  if (!isPlainObject(entry) || !isPlainObject(entry.quotaInfo)) return false;
  const rem = Number(entry.quotaInfo.remainingFraction);
  if (!Number.isFinite(rem) || rem > 0) return false;
  const rt = entry.quotaInfo.resetTime;
  let resetMs = 0;
  if (typeof rt === 'string' && rt.trim()) {
    const parsed = Date.parse(rt.trim());
    if (Number.isFinite(parsed)) resetMs = parsed;
  } else if (typeof rt === 'number' && Number.isFinite(rt)) {
    resetMs = rt > 1e12 ? rt : rt * 1000;
  } else if (isPlainObject(rt)) {
    const sec = Number(rt.seconds || 0);
    const nanos = Number(rt.nanos || 0);
    if (Number.isFinite(sec) && sec > 0) resetMs = sec * 1000 + Math.floor(nanos / 1e6);
  }
  return !(resetMs > 0 && resetMs <= nowMs);
}

function isStreamingPath(subPath) {
  return (
    typeof subPath === 'string' &&
    (subPath.includes('streamGenerateContent') || subPath.includes('streamProxyCommand'))
  );
}

function resolveReadTimeoutMs(subPath, forceStream = false) {
  if (forceStream || isStreamingPath(subPath)) return STREAM_READ_TIMEOUT_MS;
  if (typeof subPath === 'string' && subPath.includes('generateContent')) return GENERATE_READ_TIMEOUT_MS;
  return NON_STREAM_READ_TIMEOUT_MS;
}

function buildCatalogModelEntry({
  displayName,
  modelEnumName,
  supportsThinking,
  maxTokens,
  maxOutputTokens,
  tagTitle,
  disabled,
}) {
  const effectiveMaxTokens = maxTokens > 0 ? maxTokens : 128000;
  const desiredMaxOutputTokens = maxOutputTokens > 0 ? maxOutputTokens : 16384;
  // language_server computes MaxTokenLimit = contextWindow - 40000 and requires MaxTokenLimit <= contextWindow - maxOutputTokens,
  // so the published maxOutputTokens must never exceed 40000; hard cap it at 32768 (and never above the context window).
  const effectiveMaxOutputTokens = Math.min(desiredMaxOutputTokens, effectiveMaxTokens, 32768);
  const info = {
    displayName,
    model: modelEnumName,
    // liblanguage_server utils.GetCheckpointConfig clamps GOOGLE_VERTEX/GOOGLE_GEMINI/ANTHROPIC_VERTEX
    // to 256000 tokens. EVERGREEN uses GetDefaultCheckpointConfigForModel (maxTokens - 40000)
    // while preserving Gemini target semantics in IsGeminiTarget/resolveAPIProvider.
    apiProvider: 'API_PROVIDER_GOOGLE_EVERGREEN',
    modelProvider: 'MODEL_PROVIDER_GOOGLE',
    supportsThinking: Boolean(supportsThinking),
    supportsImages: true,
    recommended: true,
    maxTokens: effectiveMaxTokens,
    maxOutputTokens: effectiveMaxOutputTokens,
    quotaInfo: {
      remainingFraction: disabled ? 0.0 : 1.0,
    },
    supportedMimeTypes: {
      'text/plain': true,
      'image/png': true,
      'image/jpeg': true,
      'image/webp': true,
      'application/pdf': true,
    },
  };
  if (disabled) info.disabled = true;
  if (supportsThinking) info.thinkingBudget = 16384;
  if (tagTitle) info.tagTitle = tagTitle;
  return info;
}

/**
 * Computes the list of active BYOK catalog entries and allocates deterministic `M1500..M1649` slots.
 * Shared by both `/v1internal:fetchAvailableModels` injection and the `models` CLI command.
 */
export function buildActiveByokEntries(cfg, slotMap, health, nowMs = Date.now()) {
  if (!isPlainObject(cfg) || !cfg.enabled) {
    return { entries: [], slotMapChanged: false };
  }

  const multiMode = Boolean(cfg.multiProviderMode) || cfg.activeProvider === 'multi';
  const autoFailover = cfg.autoFailover !== false;
  const profiles = getUsableProfilesForHybrid(cfg, health, nowMs);
  if (profiles.length === 0) {
    return { entries: [], slotMapChanged: false };
  }

  const healthyModelIds = new Set();
  if (multiMode) {
    for (const sp of profiles) {
      if (!sp || (health && health.isHardBlocked(sp.id, nowMs))) continue;
      for (const mid of sp.enabledModelIds) {
        if (mid) healthyModelIds.add(mid.toLowerCase());
      }
    }
  }

  const pending = [];
  const activeKeys = new Set();
  const maxByokSlots = BYOK_PLACEHOLDER_MAX - BYOK_PLACEHOLDER_START;
  const limitCount = multiMode ? profiles.length : 1;

  for (let pi = 0; pi < limitCount; pi++) {
    const spec = profiles[pi];
    if (!spec || !spec.rawJson) continue;
    const blocked = Boolean(health && health.isHardBlocked(spec.id, nowMs));
    const statusCat = blocked && health ? health.getState(spec.id).status : '';
    const tag = blocked ? (statusCat === STATUS_AUTH_ERROR ? 'Auth Err' : 'Exhausted') : 'API Key';
    const targetPid = multiMode ? spec.id : AUTO_PROFILE_ID;
    const appendProfTag = multiMode && profiles.length > 1;

    const mArr = Array.isArray(spec.rawJson.models) ? spec.rawJson.models : [];
    for (const m of mArr) {
      if (pending.length >= maxByokSlots) break;
      if (!isPlainObject(m) || m.enabled === false) continue;
      const rawId = typeof m.modelId === 'string' ? m.modelId.trim() : '';
      if (!rawId) continue;
      if (multiMode && blocked && autoFailover && healthyModelIds.has(rawId.toLowerCase())) {
        continue;
      }

      let baseDisp = typeof m.displayName === 'string' && m.displayName.trim() ? m.displayName.trim() : rawId;
      if (appendProfTag && !baseDisp.includes(spec.name)) {
        baseDisp = `${baseDisp} [${spec.name}]`;
      }
      const supportsThinking = Boolean(m.supportsThinking);
      const maxTokens = Number(m.maxTokens) || 128000;
      const maxOutputTokens = Number(m.maxOutputTokens) || 16384;

      const efforts = extractCanonicalEfforts(m);
      const remainingSlots = maxByokSlots - pending.length;
      if (efforts.length >= 2 && efforts.length <= remainingSlots) {
        for (const ef of efforts) {
          const efKey = makeByokModelKey(targetPid, rawId, ef);
          if (activeKeys.has(efKey)) continue;
          activeKeys.add(efKey);
          pending.push({
            modelKey: efKey,
            displayName: `${baseDisp} (${formatEffortDisplayName(ef)})`,
            supportsThinking: ef !== 'none',
            maxTokens,
            maxOutputTokens,
            tagTitle: tag,
            disabled: blocked,
            profileId: spec.id,
            profileName: spec.name,
            providerId: spec.providerId,
            wireProtocol: spec.wireProtocol,
            rawModelId: rawId,
            effort: ef,
          });
        }
      } else {
        const modelKey = makeByokModelKey(targetPid, rawId);
        if (activeKeys.has(modelKey)) continue;
        activeKeys.add(modelKey);
        pending.push({
          modelKey,
          displayName: baseDisp,
          supportsThinking,
          maxTokens,
          maxOutputTokens,
          tagTitle: tag,
          disabled: blocked,
          profileId: spec.id,
          profileName: spec.name,
          providerId: spec.providerId,
          wireProtocol: spec.wireProtocol,
          rawModelId: rawId,
          effort: '',
        });
      }
    }
  }

  let slotMapChanged = false;
  const entries = [];
  for (const item of pending) {
    if (entries.length >= maxByokSlots) break;
    const { slot, changed } = allocateStableByokSlot(slotMap, item.modelKey, activeKeys);
    if (changed) slotMapChanged = true;
    entries.push({
      ...item,
      slot,
      enumName: `MODEL_PLACEHOLDER_M${slot}`,
    });
  }

  return { entries, slotMapChanged };
}

/**
 * Injects enabled BYOK models + synthetic Hybrid Orchestrator into a CloudCode `fetchAvailableModels` JSON root.
 */
export function injectHybridModelsIntoCatalog(root, { config, slotMap, health, runtimeState }, nowMs = Date.now()) {
  if (!isPlainObject(root) || !isPlainObject(config) || !config.enabled) {
    return { injectedIds: [], slotMapChanged: false };
  }

  if (!isPlainObject(root.models)) {
    root.models = {};
  }
  const modelsObj = root.models;

  const sortedIds = new Set();
  if (Array.isArray(root.agentModelSorts)) {
    for (const sObj of root.agentModelSorts) {
      if (!isPlainObject(sObj) || !Array.isArray(sObj.groups)) continue;
      for (const gObj of sObj.groups) {
        if (!isPlainObject(gObj) || !Array.isArray(gObj.modelIds)) continue;
        for (const mid of gObj.modelIds) {
          if (typeof mid === 'string' && mid.trim()) sortedIds.add(mid.trim());
        }
      }
    }
  }

  let hasEnabledOrchestrator = false;
  let hadNativeOrchestrator = false;
  let firstEnabledGoogleModelId = null;
  for (const [k, entry] of Object.entries(modelsObj)) {
    const entryDisabled = isPlainObject(entry) && entry.disabled === true;
    if (isOrchestratorModelKey(k)) {
      if (!entryDisabled && (sortedIds.size === 0 || sortedIds.has(k))) {
        hadNativeOrchestrator = true;
        if (!isCatalogQuotaExhausted(entry, nowMs)) {
          hasEnabledOrchestrator = true;
        }
      }
      continue;
    }
    if (!k.startsWith(BYOK_MODEL_PREFIX) && !entryDisabled && !isCatalogQuotaExhausted(entry, nowMs)) {
      if (firstEnabledGoogleModelId === null) {
        firstEnabledGoogleModelId = k;
      } else {
        const kLow = k.toLowerCase();
        const curLow = firstEnabledGoogleModelId.toLowerCase();
        const curGood = curLow.includes('high') || curLow.includes('medium');
        const kGood = kLow.includes('high') || kLow.includes('medium');
        if (!curGood && kGood) {
          firstEnabledGoogleModelId = k;
        }
      }
    }
  }
  if (runtimeState) {
    runtimeState.hasNativeEnabledOrchestrator = hasEnabledOrchestrator;
  }

  const { entries, slotMapChanged } = buildActiveByokEntries(config, slotMap, health, nowMs);
  if (entries.length === 0) {
    if (runtimeState) runtimeState.syntheticOrchestratorFallbackModel = null;
    return { injectedIds: [], slotMapChanged };
  }

  const injectedIds = [];
  for (const entry of entries) {
    modelsObj[entry.modelKey] = buildCatalogModelEntry({
      displayName: entry.displayName,
      modelEnumName: entry.enumName,
      supportsThinking: entry.supportsThinking,
      maxTokens: entry.maxTokens,
      maxOutputTokens: entry.maxOutputTokens,
      tagTitle: entry.tagTitle,
      disabled: entry.disabled,
    });
    injectedIds.push(entry.modelKey);
  }

  // Inject synthetic Hybrid Orchestrator when Google didn't expose a healthy native one
  // (missing, disabled, or quota-exhausted).
  if (!hasEnabledOrchestrator) {
    const firstByokKey = injectedIds[0];
    const orchEnum = `MODEL_PLACEHOLDER_M${BYOK_ORCHESTRATOR_SLOT}`;
    modelsObj[BYOK_ORCHESTRATOR_MODEL_ID] = buildCatalogModelEntry({
      displayName: 'Orchestrator',
      modelEnumName: orchEnum,
      supportsThinking: true,
      maxTokens: 1048576,
      maxOutputTokens: 32768,
      tagTitle: 'Hybrid',
      disabled: false,
    });
    injectedIds.unshift(BYOK_ORCHESTRATOR_MODEL_ID);
    if (runtimeState) {
      runtimeState.syntheticOrchestratorFallbackModel = hadNativeOrchestrator ? firstByokKey : (firstEnabledGoogleModelId || firstByokKey);
    }
  } else if (runtimeState) {
    runtimeState.syntheticOrchestratorFallbackModel = null;
  }

  // Append injected IDs into agentModelSorts[0].groups[0].modelIds
  if (!Array.isArray(root.agentModelSorts)) root.agentModelSorts = [];
  if (!isPlainObject(root.agentModelSorts[0])) {
    root.agentModelSorts[0] = { displayName: 'Recommended', groups: [] };
  }
  const firstSort = root.agentModelSorts[0];
  if (!Array.isArray(firstSort.groups)) firstSort.groups = [];
  if (!isPlainObject(firstSort.groups[0])) {
    firstSort.groups[0] = { modelIds: [] };
  }
  const targetGroup = firstSort.groups[0];
  if (!Array.isArray(targetGroup.modelIds)) targetGroup.modelIds = [];

  for (const id of injectedIds) {
    if (!targetGroup.modelIds.includes(id)) {
      targetGroup.modelIds.push(id);
    }
  }

  return { injectedIds, slotMapChanged };
}

function readIncomingBody(req, maxBytes = MAX_REQUEST_BODY_BYTES) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let settled = false;
    const onData = (chunk) => {
      if (settled) return;
      total += chunk.length;
      if (total > maxBytes) {
        settled = true;
        req.removeListener('data', onData);
        req.pause();
        const err = new Error(`Request body exceeds maximum allowed size (${maxBytes} bytes)`);
        err.statusCode = 413;
        err.code = 'ERR_BODY_TOO_LARGE';
        reject(err);
        return;
      }
      chunks.push(chunk);
    };
    req.on('data', onData);
    req.on('end', () => {
      if (!settled) {
        settled = true;
        resolve(Buffer.concat(chunks));
      }
    });
    req.on('error', (err) => {
      if (!settled) {
        settled = true;
        reject(err);
      }
    });
  });
}

function readStreamToBuffer(stream, maxBytes = MAX_REQUEST_BODY_BYTES) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let settled = false;
    stream.on('data', (c) => {
      if (settled) return;
      total += c.length;
      if (total > maxBytes) {
        settled = true;
        const err = new Error(`Stream body exceeds maximum allowed size (${maxBytes} bytes)`);
        err.code = 'ERR_BODY_TOO_LARGE';
        if (typeof stream.destroy === 'function' && !stream.destroyed) {
          stream.destroy(err);
        }
        reject(err);
        return;
      }
      chunks.push(c);
    });
    stream.on('end', () => {
      if (!settled) {
        settled = true;
        resolve(Buffer.concat(chunks));
      }
    });
    stream.on('error', (err) => {
      if (!settled) {
        settled = true;
        reject(err);
      }
    });
    stream.on('aborted', () => {
      if (!settled) {
        settled = true;
        reject(new Error('Upstream stream aborted mid-transfer'));
      }
    });
  });
}

function normalizeContentEncoding(contentEncoding) {
  if (typeof contentEncoding !== 'string') return '';
  return contentEncoding.split(',')[0].trim().toLowerCase();
}

export function isSupportedContentEncoding(contentEncoding) {
  return SUPPORTED_CONTENT_ENCODINGS.has(normalizeContentEncoding(contentEncoding));
}

export function decodeEncodedBuffer(buf, contentEncoding, maxOutputLength = MAX_REQUEST_BODY_BYTES) {
  if (!buf || buf.length === 0) return buf;
  const enc = normalizeContentEncoding(contentEncoding);
  if (enc === '' || enc === 'identity') return buf;
  if (enc === 'gzip' || enc === 'x-gzip') return zlib.gunzipSync(buf, { maxOutputLength });
  if (enc === 'br') return zlib.brotliDecompressSync(buf, { maxOutputLength });
  if (enc === 'deflate') return zlib.inflateSync(buf, { maxOutputLength });
  return buf;
}

function createDecodedResponseStream(upstreamRes, contentEncoding, maxOutputLength = MAX_REQUEST_BODY_BYTES) {
  const enc = normalizeContentEncoding(contentEncoding);
  let decoder = null;
  if (enc === 'gzip' || enc === 'x-gzip') {
    decoder = zlib.createGunzip({ maxOutputLength });
  } else if (enc === 'br') {
    decoder = zlib.createBrotliDecompress({ maxOutputLength });
  } else if (enc === 'deflate') {
    decoder = zlib.createInflate({ maxOutputLength });
  }
  if (!decoder) return upstreamRes;

  let decodedBytes = 0;
  const limiter = new Transform({
    transform(chunk, _encoding, callback) {
      decodedBytes += chunk.length;
      if (decodedBytes > maxOutputLength) {
        const err = new Error(`Decoded response stream exceeds maximum allowed size (${maxOutputLength} bytes)`);
        err.code = 'ERR_BODY_TOO_LARGE';
        callback(err);
        return;
      }
      callback(null, chunk);
    },
  });

  const tearDownUpstream = () => {
    if (!upstreamRes.destroyed) upstreamRes.destroy();
  };
  const tearDownDecoder = (err) => {
    if (!decoder.destroyed) decoder.destroy(err);
    if (!limiter.destroyed) limiter.destroy(err);
  };

  upstreamRes.on('error', (err) => tearDownDecoder(err));
  upstreamRes.on('aborted', () => tearDownDecoder(new Error('Upstream response aborted mid-stream')));
  decoder.on('error', (err) => {
    tearDownUpstream();
    if (!limiter.destroyed) limiter.destroy(err);
  });
  limiter.on('error', () => {
    if (!decoder.destroyed) decoder.destroy();
    tearDownUpstream();
  });
  limiter.on('close', () => {
    if (!decoder.destroyed) decoder.destroy();
    if (!upstreamRes.complete && !upstreamRes.destroyed) tearDownUpstream();
  });

  upstreamRes.pipe(decoder).pipe(limiter);
  return limiter;
}

function writeJsonResponse(res, status, obj, extraHeaders = null) {
  if (res.headersSent) return;
  const body = Buffer.from(JSON.stringify(obj), 'utf8');
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
    'Cache-Control': 'no-store',
    ...(extraHeaders || {}),
  });
  res.end(body);
}

function writeHttpJsonError(res, status, message, extraHeaders = null) {
  writeJsonResponse(
    res,
    status,
    {
      error: {
        message: String(message || 'Proxy error'),
        code: status,
      },
    },
    extraHeaders,
  );
}

function waitForDrainOrClose(res) {
  return new Promise((resolve) => {
    if (res.destroyed || res.writableEnded) {
      resolve();
      return;
    }
    const onDone = () => {
      res.removeListener('drain', onDone);
      res.removeListener('close', onDone);
      res.removeListener('error', onDone);
      resolve();
    };
    res.once('drain', onDone);
    res.once('close', onDone);
    res.once('error', onDone);
  });
}

function openHttpRequest({ urlString, method, headers, bodyBuf, timeoutMs, signal, selfPort = 0 }) {
  return new Promise((resolve, reject) => {
    if (signal && signal.aborted) {
      reject(new Error('Client cancelled request'));
      return;
    }
    let parsed;
    try {
      parsed = validateUpstreamUrl(urlString, { selfPort });
    } catch (err) {
      err.code = 'ERR_INVALID_UPSTREAM_URL';
      reject(err);
      return;
    }
    const mod = parsed.protocol === 'https:' ? https : http;
    const reqHeaders = { ...headers };
    if (bodyBuf && (method === 'POST' || method === 'PUT' || method === 'PATCH')) {
      reqHeaders['Content-Length'] = String(bodyBuf.length);
    }

    let settled = false;
    let activeTimeoutMs = CONNECT_TIMEOUT_MS;
    const upstreamReq = mod.request(
      {
        protocol: parsed.protocol,
        hostname: parsed.hostname,
        port: parsed.port || (parsed.protocol === 'https:' ? 443 : 80),
        path: `${parsed.pathname}${parsed.search}`,
        method,
        headers: reqHeaders,
        timeout: CONNECT_TIMEOUT_MS,
      },
      (upstreamRes) => {
        if (settled) {
          upstreamRes.on('error', () => {});
          upstreamRes.resume();
          return;
        }
        settled = true;
        activeTimeoutMs = timeoutMs;
        upstreamReq.setTimeout(timeoutMs);
        resolve({ upstreamReq, upstreamRes });
      },
    );

    const onAbort = () => {
      upstreamReq.destroy(new Error('Client cancelled request'));
    };
    if (signal) {
      signal.addEventListener('abort', onAbort, { once: true });
      upstreamReq.once('close', () => signal.removeEventListener('abort', onAbort));
    }

    upstreamReq.on('timeout', () => {
      upstreamReq.destroy(new Error(`Upstream timeout after ${activeTimeoutMs}ms`));
    });
    upstreamReq.on('error', (err) => {
      if (!settled) {
        settled = true;
        reject(err);
      }
    });

    if (bodyBuf && bodyBuf.length > 0 && (method === 'POST' || method === 'PUT' || method === 'PATCH')) {
      upstreamReq.write(bodyBuf);
    }
    upstreamReq.end();
  });
}

function buildForwardHeaders(incomingHeaders, method, headerOverrides = null) {
  const out = {};
  const overrideLower = new Set();
  if (headerOverrides) {
    for (const k of Object.keys(headerOverrides)) {
      overrideLower.add(k.toLowerCase());
    }
  }
  let hasContentType = false;
  for (const [rawKey, rawVal] of Object.entries(incomingHeaders || {})) {
    if (rawVal === undefined) continue;
    const kl = rawKey.toLowerCase();
    if (HOP_BY_HOP_HEADERS.has(kl) || overrideLower.has(kl)) continue;
    if (kl === 'content-type') hasContentType = true;
    // Preserve Authorization and all other application headers verbatim!
    out[rawKey] = Array.isArray(rawVal) ? rawVal.join(', ') : String(rawVal);
  }
  if (headerOverrides) {
    for (const [k, v] of Object.entries(headerOverrides)) {
      if (v !== undefined && v !== null) {
        out[k] = String(v);
        if (k.toLowerCase() === 'content-type') hasContentType = true;
      }
    }
  }
  if (!hasContentType && (method === 'POST' || method === 'PUT' || method === 'PATCH')) {
    out['Content-Type'] = 'application/json; charset=utf-8';
  }
  return out;
}

/**
 * Creates a loopback-only Desktop Companion Hybrid Proxy server instance.
 */
export function createHybridProxyServer(options = {}) {
  const host = normalizeLoopbackHost(options.host || '127.0.0.1');
  const requestedPort = options.port !== undefined ? Number(options.port) : DEFAULT_PROXY_PORT;
  if (!Number.isInteger(requestedPort) || requestedPort < 0 || requestedPort > 65535) {
    throw new Error(`Invalid port: ${options.port}`);
  }

  const cloudCodeHosts =
    Array.isArray(options.cloudCodeHosts) && options.cloudCodeHosts.length > 0
      ? options.cloudCodeHosts.map((h) => {
          const cleaned = String(h).trim().replace(/\/+$/, '');
          validateUpstreamUrl(cleaned);
          return cleaned;
        })
      : [...DEFAULT_CLOUDCODE_HOSTS];

  const configPath = options.configPath || null;
  const maxRequestBodyBytes =
    Number.isInteger(options.maxRequestBodyBytes) && options.maxRequestBodyBytes > 0
      ? options.maxRequestBodyBytes
      : MAX_REQUEST_BODY_BYTES;
  const persistSlots = options.persistSlots !== false && Boolean(configPath);
  const health = options.health || new AiProfileHealth();
  const logger = options.logger || {
    info: (msg) => console.log(`[agy-byok-proxy] ${redactSecrets(msg)}`),
    warn: (msg) => console.warn(`[agy-byok-proxy] ${redactSecrets(msg)}`),
  };

  let state = {
    config: migrateAndNormalizeConfig(options.initialConfig || {}),
    slotMap: sanitizeSlotMap(options.initialSlotMap || {}),
    mtimeMs: 0,
    size: 0,
    ino: 0,
  };

  const runtimeState = {
    hasNativeEnabledOrchestrator: false,
    syntheticOrchestratorFallbackModel: null,
  };

  const activeControllers = new Set();

  function getBoundPort() {
    const addr = server.address();
    return addr && typeof addr === 'object' ? addr.port : requestedPort;
  }

  function clearHealthForChangedProfiles(prevConfig, nextConfig) {
    const prevById = new Map(extractSpecs(prevConfig).map((s) => [s.id, s]));
    const nextSpecs = extractSpecs(nextConfig);
    const nextIds = new Set();
    for (const nextSpec of nextSpecs) {
      nextIds.add(nextSpec.id);
      const prevSpec = prevById.get(nextSpec.id);
      if (
        !prevSpec ||
        prevSpec.apiKey !== nextSpec.apiKey ||
        prevSpec.baseUrl !== nextSpec.baseUrl ||
        prevSpec.providerId !== nextSpec.providerId
      ) {
        health.clearProfile(nextSpec.id);
      }
    }
    for (const prevId of prevById.keys()) {
      if (!nextIds.has(prevId)) {
        health.clearProfile(prevId);
      }
    }
  }

  function reloadStateIfNeeded() {
    if (typeof options.getState === 'function') {
      const ext = options.getState();
      if (ext && isPlainObject(ext.config)) {
        const nextConfig = migrateAndNormalizeConfig(ext.config);
        clearHealthForChangedProfiles(state.config, nextConfig);
        state.config = nextConfig;
        state.slotMap = ext.slotMap || state.slotMap;
      }
      return state;
    }
    if (!configPath) return state;
    try {
      if (!fs.existsSync(configPath)) return state;
      const st = fs.statSync(configPath);
      if (st.mtimeMs !== state.mtimeMs || st.size !== state.size || st.ino !== state.ino) {
        const loaded = loadStoredState(configPath);
        clearHealthForChangedProfiles(state.config, loaded.config);
        state = {
          config: loaded.config,
          slotMap: loaded.slotMap,
          mtimeMs: loaded.mtimeMs,
          size: loaded.size,
          ino: loaded.ino,
        };
      }
    } catch (err) {
      logger.warn(`Failed to reload config: ${redactSecrets(err.message)}`);
    }
    return state;
  }

  function persistStateIfConfigured() {
    if (!persistSlots || !configPath) return;
    try {
      saveStoredState(configPath, { config: state.config, slotMap: state.slotMap });
      const st = fs.statSync(configPath);
      state.mtimeMs = st.mtimeMs;
      state.size = st.size;
      state.ino = st.ino;
    } catch (err) {
      logger.warn(`Failed to persist updated slotMap: ${redactSecrets(err.message)}`);
    }
  }

  // Initial load from disk if configured
  if (configPath) {
    reloadStateIfNeeded();
  }

  async function openGoogleUpstreamWithFallback(
    method,
    subPath,
    incomingHeaders,
    bodyBuf,
    timeoutMs,
    signal,
    headerOverrides = null,
  ) {
    const fwdHeaders = buildForwardHeaders(incomingHeaders, method, headerOverrides);
    const normalizedSubPath = subPath.startsWith('/') ? subPath : `/${subPath}`;
    const selfPort = getBoundPort();
    let lastErr = null;
    for (let i = 0; i < cloudCodeHosts.length; i++) {
      const targetUrl = `${cloudCodeHosts[i]}${normalizedSubPath}`;
      try {
        const opened = await openHttpRequest({
          urlString: targetUrl,
          method,
          headers: fwdHeaders,
          bodyBuf,
          timeoutMs,
          signal,
          selfPort,
        });
        const status = opened.upstreamRes.statusCode || 502;
        if ((status === 404 || status >= 500) && i + 1 < cloudCodeHosts.length && !signal.aborted) {
          opened.upstreamRes.on('error', () => {});
          opened.upstreamRes.resume();
          continue;
        }
        return opened;
      } catch (err) {
        lastErr = err;
        if (signal.aborted || i + 1 >= cloudCodeHosts.length) throw err;
      }
    }
    throw lastErr || new Error('All CloudCode upstream hosts failed');
  }

  async function forwardToGoogleUpstream(req, res, subPath, plainBodyBuf, signal) {
    const timeoutMs = resolveReadTimeoutMs(subPath, false);
    const { upstreamRes } = await openGoogleUpstreamWithFallback(
      req.method || 'POST',
      subPath,
      req.headers,
      plainBodyBuf,
      timeoutMs,
      signal,
    );

    const status = upstreamRes.statusCode || 200;
    const ct = upstreamRes.headers['content-type'] || 'application/json; charset=utf-8';
    const ce = upstreamRes.headers['content-encoding'];
    const bodyless = (req.method || '').toUpperCase() === 'HEAD' || status === 204 || status === 304;
    const isLoadCodeAssist = subPath.includes('loadCodeAssist') && status >= 200 && status < 300;
    const isStream =
      !bodyless &&
      !isLoadCodeAssist &&
      (String(ct).toLowerCase().includes('text/event-stream') || isStreamingPath(subPath));

    if (isStream) {
      const respHeaders = {
        'Content-Type': ct,
        'Cache-Control': 'no-cache',
      };
      if (ce) respHeaders['Content-Encoding'] = ce;
      res.writeHead(status, respHeaders);
      res.flushHeaders?.();

      await new Promise((resolve, reject) => {
        let settled = false;
        const cleanup = () => {
          res.removeListener('drain', onDrain);
          res.removeListener('close', onClientClose);
          res.removeListener('error', onClientError);
        };
        const finishResolve = () => {
          if (settled) return;
          settled = true;
          cleanup();
          resolve();
        };
        const finishReject = (err) => {
          if (settled) return;
          settled = true;
          cleanup();
          reject(err);
        };
        const onDrain = () => {
          if (!upstreamRes.destroyed) upstreamRes.resume();
        };
        const onClientClose = () => {
          if (!upstreamRes.destroyed) upstreamRes.destroy();
          finishResolve();
        };
        const onClientError = () => {
          if (!upstreamRes.destroyed) upstreamRes.destroy();
          finishResolve();
        };

        res.on('drain', onDrain);
        res.once('close', onClientClose);
        res.once('error', onClientError);

        upstreamRes.on('data', (chunk) => {
          if (res.destroyed || res.writableEnded) {
            if (!upstreamRes.destroyed) upstreamRes.destroy();
            return;
          }
          const ok = res.write(chunk);
          if (!ok) {
            upstreamRes.pause();
          }
        });
        upstreamRes.on('end', () => {
          if (!res.destroyed && !res.writableEnded) res.end();
          finishResolve();
        });
        upstreamRes.on('aborted', () => {
          const err = new Error('Upstream SSE response aborted mid-stream');
          if (!res.destroyed) res.destroy(err);
          finishReject(err);
        });
        upstreamRes.on('close', () => {
          if (!settled && !upstreamRes.complete) {
            const err = new Error('Upstream SSE connection closed unexpectedly');
            if (!res.destroyed) res.destroy(err);
            finishReject(err);
          }
        });
        upstreamRes.on('error', (err) => {
          if (!res.destroyed) res.destroy(err);
          finishReject(err);
        });
      });
      return;
    }

    const respBuf = bodyless ? Buffer.alloc(0) : await readStreamToBuffer(upstreamRes, maxRequestBodyBytes);
    const respHeaders = {
      'Content-Type': ct,
      'Content-Length': String(respBuf.length),
    };
    if (ce) respHeaders['Content-Encoding'] = ce;
    res.writeHead(status, respHeaders);
    res.end(respBuf);
  }

  async function handleFetchAvailableModels(req, res, subPath, plainBodyBuf, signal) {
    const { upstreamRes } = await openGoogleUpstreamWithFallback(
      req.method || 'POST',
      subPath,
      req.headers,
      plainBodyBuf,
      NON_STREAM_READ_TIMEOUT_MS,
      signal,
      { 'Accept-Encoding': 'gzip' },
    );
    const status = upstreamRes.statusCode || 200;
    const ct = upstreamRes.headers['content-type'] || 'application/json; charset=utf-8';
    const ce = upstreamRes.headers['content-encoding'];
    const rawBuf = await readStreamToBuffer(upstreamRes, maxRequestBodyBytes);

    if (status < 200 || status >= 300) {
      const hdrs = { 'Content-Type': ct, 'Content-Length': String(rawBuf.length) };
      if (ce) hdrs['Content-Encoding'] = ce;
      res.writeHead(status, hdrs);
      res.end(rawBuf);
      return;
    }

    if (!isSupportedContentEncoding(ce)) {
      // Preserve unknown Content-Encoding verbatim instead of echoing compressed bytes stripped of header
      const hdrs = { 'Content-Type': ct, 'Content-Length': String(rawBuf.length) };
      if (ce) hdrs['Content-Encoding'] = ce;
      res.writeHead(status, hdrs);
      res.end(rawBuf);
      return;
    }

    const plainResp = decodeEncodedBuffer(rawBuf, ce, maxRequestBodyBytes);
    let root;
    try {
      const txt = plainResp.toString('utf8');
      root = JSON.parse(txt.trim() ? txt : '{}');
    } catch {
      res.writeHead(status, {
        'Content-Type': ct,
        'Content-Length': String(plainResp.length),
      });
      res.end(plainResp);
      return;
    }

    const curState = reloadStateIfNeeded();
    const { slotMapChanged } = injectHybridModelsIntoCatalog(
      root,
      { config: curState.config, slotMap: curState.slotMap, health, runtimeState },
      Date.now(),
    );
    if (slotMapChanged) {
      persistStateIfConfigured();
    }

    const modified = Buffer.from(JSON.stringify(root), 'utf8');
    res.writeHead(200, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': String(modified.length),
    });
    res.end(modified);
  }

  async function executeByokAttempt({
    cand,
    actualModelId,
    effectiveEffort,
    innerGeminiReq,
    isStream,
    cooldownMs,
    res,
    signal,
  }) {
    const proto = cand.wireProtocol;
    const selfPort = getBoundPort();
    const sanitizedCustom = sanitizeCustomHeaders(cand.rawJson ? cand.rawJson.customHeaders : null);
    const activeSecrets = collectAttemptSecrets(cand, sanitizedCustom);

    let targetUrl;
    let outPayload;
    const reqHeaders = {
      'Content-Type': 'application/json; charset=utf-8',
      'User-Agent': `Antigravity-Desktop-BYOK-Proxy/${PROXY_VERSION}`,
      Accept: isStream ? 'text/event-stream' : 'application/json',
    };

    try {
      if (proto === 'genai') {
        const safeGenAiModel = validateGenAiModelId(actualModelId);
        targetUrl = resolveGenAiUrl(cand.baseUrl, safeGenAiModel, isStream);
        outPayload = applyGenAiThinkingEffort(innerGeminiReq, effectiveEffort);
        if (cand.apiKey) {
          reqHeaders['x-goog-api-key'] = cand.apiKey;
        }
      } else if (proto === 'anthropic') {
        targetUrl = resolveAnthropicMessagesUrl(cand.baseUrl);
        outPayload = geminiToAnthropicRequest(innerGeminiReq, actualModelId, cand.rawJson, isStream, effectiveEffort);
        reqHeaders['anthropic-version'] = '2023-06-01';
        if (cand.apiKey) {
          reqHeaders['x-api-key'] = cand.apiKey;
          if (!isOfficialAnthropicUrl(targetUrl)) {
            reqHeaders.Authorization = `Bearer ${cand.apiKey}`;
          }
        }
      } else {
        targetUrl = resolveOpenAiChatUrl(cand.baseUrl, cand.providerId, proto);
        outPayload = geminiToOpenAiRequest(innerGeminiReq, actualModelId, isStream, effectiveEffort, cand.providerId);
        if (cand.apiKey) {
          reqHeaders.Authorization = `Bearer ${cand.apiKey}`;
          if (cand.providerId === 'openrouter') {
            reqHeaders['HTTP-Referer'] = 'https://antigravity.google';
            reqHeaders['X-Title'] = 'Antigravity Desktop BYOK Proxy';
          }
        }
      }

      validateUpstreamUrl(targetUrl, { selfPort });
    } catch (validationErr) {
      return {
        outcome: 'TERMINAL_ERROR',
        decision: null,
        httpStatus: 400,
        contentType: 'application/json; charset=utf-8',
        errorBody: JSON.stringify({
          error: {
            message: redactSecrets(validationErr.message || 'Invalid upstream BYOK target', activeSecrets),
            code: 400,
          },
        }),
      };
    }

    for (const [k, v] of Object.entries(sanitizedCustom)) {
      setHeaderCaseInsensitive(reqHeaders, k, v);
    }

    const outBytes = Buffer.from(JSON.stringify(outPayload), 'utf8');
    const approxPromptTokens = estimateApproxPromptTokens(innerGeminiReq);

    try {
      const { upstreamRes } = await openHttpRequest({
        urlString: targetUrl,
        method: 'POST',
        headers: reqHeaders,
        bodyBuf: outBytes,
        timeoutMs: isStream ? STREAM_READ_TIMEOUT_MS : GENERATE_READ_TIMEOUT_MS,
        signal,
        selfPort,
      });

      const status = upstreamRes.statusCode || 502;
      const ce = upstreamRes.headers['content-encoding'];
      if (status < 200 || status >= 300) {
        let rawErr = Buffer.alloc(0);
        let errBody = '';
        try {
          rawErr = await readStreamToBuffer(upstreamRes, MAX_ERROR_BODY_BYTES);
          errBody = decodeEncodedBuffer(rawErr, ce, MAX_ERROR_BODY_BYTES).toString('utf8');
        } catch (errReadOrDecode) {
          if (signal && signal.aborted) {
            throw errReadOrDecode;
          }
          const fallbackMsg = redactSecrets(
            errReadOrDecode && errReadOrDecode.message
              ? errReadOrDecode.message
              : 'Failed to decode upstream error body',
            activeSecrets,
          );
          if (rawErr.length > 0 && !normalizeContentEncoding(ce)) {
            errBody = rawErr.subarray(0, Math.min(rawErr.length, 4096)).toString('utf8');
          } else {
            errBody = JSON.stringify({
              error: {
                code: status,
                message: `Upstream HTTP ${status} (${fallbackMsg})`,
              },
            });
          }
        }
        const retryAfter = upstreamRes.headers['retry-after'] || '';
        const decision = classifyHttpFailure(
          status,
          errBody,
          String(retryAfter),
          cooldownMs,
          Date.now(),
          activeSecrets,
        );
        if (decision.shouldFailover) {
          return {
            outcome: 'FAILOVER_RETRYABLE',
            decision,
            httpStatus: status,
            contentType: 'application/json; charset=utf-8',
            errorBody: redactSecrets(errBody, activeSecrets),
          };
        }
        return {
          outcome: 'TERMINAL_ERROR',
          decision: null,
          httpStatus: status,
          contentType: 'application/json; charset=utf-8',
          errorBody: redactSecrets(errBody, activeSecrets),
        };
      }

      const decodedStream = createDecodedResponseStream(upstreamRes, ce, maxRequestBodyBytes);

      if (isStream) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream; charset=utf-8',
          'Cache-Control': 'no-cache',
        });
        res.flushHeaders?.();

        const emitEvent = async (wrapperObj) => {
          if (res.destroyed || res.writableEnded) return;
          const ok = res.write(`data: ${JSON.stringify(wrapperObj)}\n\n`);
          if (!ok) {
            await waitForDrainOrClose(res);
          }
        };

        if (proto === 'genai') {
          await wrapGenAiSseToCloudCode(decodedStream, emitEvent);
        } else if (proto === 'anthropic') {
          await streamAnthropicSseToCloudCode(decodedStream, emitEvent, approxPromptTokens);
        } else {
          await streamOpenAiSseToCloudCode(decodedStream, emitEvent, approxPromptTokens);
        }
        if (!res.destroyed && !res.writableEnded) {
          res.end();
        }
      } else {
        const bodyBuf = await readStreamToBuffer(decodedStream, maxRequestBodyBytes);
        const bodyText = bodyBuf.toString('utf8');
        const parsed = bodyText.trim() ? JSON.parse(bodyText) : {};
        let ccObj;
        if (proto === 'genai') {
          ccObj = { response: parsed };
        } else if (proto === 'anthropic') {
          ccObj = convertAnthropicJsonToCloudCode(parsed, approxPromptTokens);
        } else {
          ccObj = convertOpenAiJsonToCloudCode(parsed, approxPromptTokens);
        }
        writeJsonResponse(res, 200, ccObj);
      }

      return { outcome: 'SUCCEEDED', decision: null, httpStatus: 200, contentType: '', errorBody: '' };
    } catch (err) {
      if (signal.aborted || res.headersSent) {
        if (res.headersSent && !res.destroyed && !res.writableEnded) {
          res.destroy(err);
        }
        return { outcome: 'COMMITTED_ERROR', decision: null, httpStatus: 0, contentType: '', errorBody: '' };
      }
      const decision = classifyNetworkFailure(err, cooldownMs, activeSecrets);
      return {
        outcome: 'FAILOVER_RETRYABLE',
        decision,
        httpStatus: 502,
        contentType: 'application/json; charset=utf-8',
        errorBody: '',
      };
    }
  }

  async function proxyByokInference(byokModelKey, cloudCodeReq, isStream, res, signal) {
    const parsed = parseByokModelKey(byokModelKey);
    if (!parsed) {
      writeHttpJsonError(res, 400, `Invalid BYOK model key: ${byokModelKey}`);
      return;
    }
    const [preferredProfileId, baseModelId] = parsed;
    if (!isValidModelId(baseModelId, { allowSlash: true })) {
      writeHttpJsonError(res, 400, `Invalid BYOK model ID: ${baseModelId}`);
      return;
    }

    const curState = reloadStateIfNeeded();
    const cfg = curState.config;
    const allSpecs = extractSpecs(cfg);
    const activeProfileId = typeof cfg.activeProfileId === 'string' ? cfg.activeProfileId : '';
    const autoFailover = cfg.autoFailover !== false;
    const cooldownMs = Math.max(30, Number(cfg.failoverCooldownSeconds) || DEFAULT_COOLDOWN_SECONDS) * 1000;

    const nowMs = Date.now();
    const usable = filterUsableSpecs(allSpecs);
    const chain = buildCandidateChain(allSpecs, activeProfileId, preferredProfileId, null, autoFailover, health, nowMs);

    if (chain.length === 0) {
      const errStatus = usable.length === 0 ? 400 : 429;
      writeHttpJsonError(res, errStatus, buildExhaustedPoolErrorMessage(usable, health, nowMs));
      return;
    }

    const innerGeminiReq = isPlainObject(cloudCodeReq.request) ? cloudCodeReq.request : cloudCodeReq;
    const primary = chain[0];
    if (
      primary.wireProtocol === 'genai' &&
      !isValidModelId(baseModelId, { allowSlash: false })
    ) {
      writeHttpJsonError(res, 400, `Invalid GenAI model ID: ${baseModelId}`);
      return;
    }
    const configuredActive = allSpecs.find((s) => s.id === activeProfileId) || null;
    const expectedPrimaryId =
      preferredProfileId && preferredProfileId !== AUTO_PROFILE_ID ? preferredProfileId : activeProfileId;
    const expectedPrimarySpec = allSpecs.find((s) => s.id === expectedPrimaryId) || configuredActive;
    const requestedEffort = parseByokModelEffort(byokModelKey);
    const requestedIsReasoning =
      (requestedEffort !== '' && requestedEffort !== 'none') || isReasoningModelId(baseModelId);

    const failureParts = [];
    let lastReason = '';
    let lastStatus = 502;

    for (let i = 0; i < chain.length; i++) {
      const cand = chain[i];
      const actualModelId = resolveModelForProfile(cand, baseModelId, primary.providerId, requestedIsReasoning);
      const candEfforts = findModelSupportedEfforts(cand, actualModelId);
      const effectiveEffort = clampEffortForSupported(requestedEffort, candEfforts);

      const attempt = await executeByokAttempt({
        cand,
        actualModelId,
        effectiveEffort,
        innerGeminiReq,
        isStream,
        cooldownMs,
        res,
        signal,
      });

      if (attempt.outcome === 'SUCCEEDED') {
        health.recordSuccess(cand.id, Date.now());
        if (i > 0 || (expectedPrimaryId && cand.id !== expectedPrimaryId)) {
          const fromSpec = i > 0 ? primary : expectedPrimarySpec;
          const reason = lastReason || 'Previous active profile exhausted/blocked';
          health.recordSwitchEvent({
            timestampMs: Date.now(),
            fromId: fromSpec ? fromSpec.id : '',
            fromName: fromSpec ? fromSpec.name : '',
            toId: cand.id,
            toName: cand.name,
            reason,
            modelUsed: actualModelId,
          });
          logger.info(
            `BYOK failover: ${fromSpec ? fromSpec.name : 'previous'} -> ${cand.name} (${actualModelId}): ${reason}`,
          );
        }
        return;
      }

      if (attempt.outcome === 'COMMITTED_ERROR') {
        return;
      }

      if (attempt.outcome === 'TERMINAL_ERROR') {
        if (!res.headersSent) {
          const bodyBuf = Buffer.from(attempt.errorBody || '', 'utf8');
          res.writeHead(attempt.httpStatus, {
            'Content-Type': attempt.contentType || 'application/json; charset=utf-8',
            'Content-Length': String(bodyBuf.length),
          });
          res.end(bodyBuf);
        }
        return;
      }

      if (attempt.decision) {
        health.recordFailure(cand.id, attempt.decision, Date.now());
        lastReason = attempt.decision.shortReason;
        if (attempt.decision.category === STATUS_EXHAUSTED || attempt.decision.category === STATUS_AUTH_ERROR) {
          logger.warn(`Profile "${cand.name}" marked ${attempt.decision.category}: ${lastReason}`);
        }
      } else {
        lastReason = `HTTP ${attempt.httpStatus}`;
      }
      if (attempt.httpStatus > 0) lastStatus = attempt.httpStatus;
      failureParts.push(`${cand.name}: ${lastReason}`);
    }

    if (!res.headersSent) {
      writeHttpJsonError(res, lastStatus, `All ${chain.length} BYOK profile(s) failed: ${failureParts.join('; ')}`);
    }
  }

  function normalizeByokModelKey(rawModel) {
    if (typeof rawModel !== 'string') return '';
    const m = rawModel.trim();
    const idx = m.indexOf(BYOK_MODEL_PREFIX);
    if (idx === 0 || (idx > 0 && m[idx - 1] === '/')) {
      return m.slice(idx);
    }
    return m;
  }

  function resolveFallbackByokKeyFromConfig() {
    const curState = reloadStateIfNeeded();
    const cfg = curState.config;
    if (!cfg) return '';
    const multiMode = Boolean(cfg.multiProviderMode || cfg.activeProvider === 'multi');
    const profiles = getUsableProfilesForHybrid(cfg, health);
    for (const spec of profiles) {
      if (!spec || !Array.isArray(spec.enabledModelIds) || spec.enabledModelIds.length === 0) continue;
      const targetPid = !multiMode ? AUTO_PROFILE_ID : spec.id;
      return makeByokModelKey(targetPid, spec.enabledModelIds[0]);
    }
    return '';
  }

  async function handleModelInference(req, res, subPath, plainBodyBuf, signal) {
    let bodyStr = plainBodyBuf.toString('utf8');
    let reqJson = {};
    try {
      reqJson = bodyStr.trim() ? JSON.parse(bodyStr) : {};
    } catch {
      reqJson = {};
    }

    let model = normalizeByokModelKey(typeof reqJson.model === 'string' ? reqJson.model : '');
    if (
      model === BYOK_ORCHESTRATOR_MODEL_ID ||
      (!runtimeState.hasNativeEnabledOrchestrator && model === 'gemini-pro-orchestrator')
    ) {
      const fallback = runtimeState.syntheticOrchestratorFallbackModel;
      if (fallback) {
        model = fallback;
        if (!model.startsWith(BYOK_MODEL_PREFIX)) {
          reqJson.model = model;
          bodyStr = JSON.stringify(reqJson);
          plainBodyBuf = Buffer.from(bodyStr, 'utf8');
        }
      }
    }

    const placeholderSlot = parsePlaceholderSlot(model);
    if (placeholderSlot === BYOK_ORCHESTRATOR_SLOT) {
      model = runtimeState.syntheticOrchestratorFallbackModel || BYOK_ORCHESTRATOR_MODEL_ID;
    } else if (placeholderSlot >= 0) {
      const placeholderKey = resolvePlaceholderModelKey(model, reloadStateIfNeeded().slotMap);
      if (!placeholderKey) {
        writeHttpJsonError(
          res,
          400,
          `Unknown BYOK model slot ${model}. Re-select the model in the Model Picker.`,
        );
        return;
      }
      model = placeholderKey;
    }
    model = normalizeByokModelKey(model);
    if (model === BYOK_ORCHESTRATOR_MODEL_ID) {
      const fallbackByok = resolveFallbackByokKeyFromConfig();
      if (fallbackByok) {
        model = fallbackByok;
      } else {
        writeHttpJsonError(
          res,
          400,
          'Hybrid Orchestrator has no active fallback model. Refresh models or re-select a model in the Model Picker.',
        );
        return;
      }
    }

    if (model.startsWith(BYOK_MODEL_PREFIX)) {
      if (subPath.startsWith('/v1internal:countTokens')) {
        const approxTokens = estimateApproxPromptTokens(isPlainObject(reqJson.request) ? reqJson.request : reqJson);
        writeJsonResponse(res, 200, { totalTokens: Math.max(1, approxTokens) });
        return;
      }
      const isStream = subPath.includes('streamGenerateContent');
      await proxyByokInference(model, reqJson, isStream, res, signal);
      return;
    }

    await forwardToGoogleUpstream(req, res, subPath, plainBodyBuf, signal);
  }

  function handleHealth(res) {
    const curState = reloadStateIfNeeded();
    const cfg = curState.config;
    const allSpecs = extractSpecs(cfg);
    const usable = filterUsableSpecs(allSpecs);
    const { entries } = buildActiveByokEntries(cfg, { ...curState.slotMap }, health, Date.now());
    const activePort = getBoundPort();
    const hostDisplay = host === '::1' ? '[::1]' : host;

    writeJsonResponse(res, 200, {
      ok: true,
      service: 'agy-desktop-byok-proxy',
      version: PROXY_VERSION,
      listen: `http://${hostDisplay}:${activePort}`,
      cloudCodeUrl: `http://${hostDisplay}:${activePort}/cloudcode`,
      configPath: configPath ? path.resolve(configPath) : '',
      byokEnabled: Boolean(cfg.enabled),
      usableProfiles: usable.length,
      totalProfiles: allSpecs.length,
      activeProfileId: cfg.activeProfileId || '',
      multiProviderMode: Boolean(cfg.multiProviderMode),
      injectedSlotCount: entries.length,
      upstreamHosts: cloudCodeHosts.map(sanitizeUrlForDisplay),
      health: health.toStatusJson(Date.now(), cfg.activeProfileId || ''),
    });
  }

  const server = http.createServer(async (req, res) => {
    const reqUrl = req.url || '/';
    const abortController = new AbortController();
    activeControllers.add(abortController);
    const onClientAbort = () => {
      if (!res.writableEnded) {
        abortController.abort();
      }
    };
    req.on('aborted', onClientAbort);
    res.on('close', onClientAbort);
    res.on('error', () => {
      abortController.abort();
    });

    try {
      const qIdx = reqUrl.indexOf('?');
      const pathname = qIdx >= 0 ? reqUrl.slice(0, qIdx) : reqUrl;

      const sec = validateIncomingRequestSecurity(req, pathname);
      if (!sec.ok) {
        writeHttpJsonError(res, sec.status, sec.message);
        return;
      }

      if (pathname === '/health' && (req.method === 'GET' || req.method === 'HEAD')) {
        if (req.method === 'HEAD') {
          res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
          res.end();
          return;
        }
        handleHealth(res);
        return;
      }

      if (pathname !== '/cloudcode' && !pathname.startsWith('/cloudcode/')) {
        writeHttpJsonError(res, 404, 'Not found. Use /health or /cloudcode/*');
        return;
      }

      let subPath = reqUrl.slice('/cloudcode'.length) || '/';
      subPath = stripProxyEpochPrefix(subPath);
      if (!subPath) subPath = '/';

      const incomingCe = req.headers['content-encoding'];
      if (incomingCe && !isSupportedContentEncoding(incomingCe)) {
        writeHttpJsonError(res, 415, `Unsupported Content-Encoding: ${String(incomingCe)}`);
        return;
      }

      const rawBody = await readIncomingBody(req, maxRequestBodyBytes);
      let plainBody;
      try {
        plainBody = decodeEncodedBuffer(rawBody, incomingCe, maxRequestBodyBytes);
      } catch (decErr) {
        if (decErr && (decErr.code === 'ERR_BUFFER_TOO_LARGE' || decErr.code === 'ERR_BODY_TOO_LARGE')) {
          decErr.statusCode = 413;
        } else if (decErr) {
          decErr.statusCode = 400;
        }
        throw decErr;
      }

      if (subPath.startsWith('/v1internal:fetchAvailableModels')) {
        await handleFetchAvailableModels(req, res, subPath, plainBody, abortController.signal);
        return;
      }

      if (
        subPath.startsWith('/v1internal:streamGenerateContent') ||
        subPath.startsWith('/v1internal:generateContent') ||
        subPath.startsWith('/v1internal:countTokens')
      ) {
        await handleModelInference(req, res, subPath, plainBody, abortController.signal);
        return;
      }

      await forwardToGoogleUpstream(req, res, subPath, plainBody, abortController.signal);
    } catch (err) {
      if (abortController.signal.aborted) {
        return;
      }
      const safeMsg = redactSecrets(err && err.message ? err.message : String(err));
      if (!res.headersSent) {
        if (err && (err.statusCode === 413 || err.code === 'ERR_BODY_TOO_LARGE')) {
          logger.warn(`Payload too large on ${reqUrl.split('?')[0]}: ${safeMsg}`);
          writeHttpJsonError(res, 413, `Payload too large: ${safeMsg}`, { Connection: 'close' });
          return;
        }
        if (err && (err.statusCode === 400 || err.statusCode === 415 || err.code === 'ERR_INVALID_UPSTREAM_URL')) {
          const code = err.statusCode || 400;
          logger.warn(`Rejected request on ${reqUrl.split('?')[0]} (${code}): ${safeMsg}`);
          writeHttpJsonError(res, code, safeMsg);
          return;
        }
        logger.warn(`Proxy error on ${reqUrl.split('?')[0]}: ${safeMsg}`);
        writeHttpJsonError(res, 502, `CloudCode proxy error: ${safeMsg}`);
      } else if (!res.destroyed && !res.writableEnded) {
        res.destroy(err);
      }
    } finally {
      activeControllers.delete(abortController);
    }
  });

  server.requestTimeout = 0;
  server.headersTimeout = 60_000;
  server.keepAliveTimeout = 65_000;

  return {
    server,
    host,
    health,
    getState: () => reloadStateIfNeeded(),
    start() {
      return new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(requestedPort, host, () => {
          server.removeListener('error', reject);
          const addr = server.address();
          const port = addr && typeof addr === 'object' ? addr.port : requestedPort;
          const hostDisplay = host === '::1' ? '[::1]' : host;
          resolve({
            host,
            port,
            listenUrl: `http://${hostDisplay}:${port}`,
            cloudCodeUrl: `http://${hostDisplay}:${port}/cloudcode`,
            healthUrl: `http://${hostDisplay}:${port}/health`,
          });
        });
      });
    },
    stop({ forceCloseDelayMs = 250 } = {}) {
      return new Promise((resolve) => {
        for (const ac of activeControllers) {
          ac.abort();
        }
        activeControllers.clear();
        if (!server.listening) {
          resolve();
          return;
        }
        server.closeIdleConnections?.();
        const timer = setTimeout(() => {
          server.closeAllConnections?.();
        }, Math.max(0, Number(forceCloseDelayMs) || 0));
        timer.unref?.();
        server.close(() => {
          clearTimeout(timer);
          resolve();
        });
      });
    },
  };
}
