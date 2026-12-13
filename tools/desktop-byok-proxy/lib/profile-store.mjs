/**
 * Multi-profile BYOK store, v1->v2 config migration, failover candidate ordering,
 * slot allocation (M1500..M1649), and cross-provider URL/model resolution.
 *
 * Parity port of Android's AiProfileStore.java + AiModelManager.java helpers.
 */

export const CURRENT_SCHEMA_VERSION = 2;
export const DEFAULT_COOLDOWN_SECONDS = 300;
export const BYOK_MODEL_PREFIX = 'agy-byok::';
export const AUTO_PROFILE_ID = 'auto';
export const BYOK_EFFORT_MARKER = '::effort=';
export const BYOK_PLACEHOLDER_START = 1500;
export const BYOK_PLACEHOLDER_MAX = 1650;
export const BYOK_ORCHESTRATOR_SLOT = 1650;
export const BYOK_ORCHESTRATOR_MODEL_ID = 'gemini-pro-orchestrator-hybrid';
export const BYOK_SETUP_ERROR =
  'No API key configured yet. Import your Android BYOK bundle (`node cli.mjs import <bundle.json>`) to enable Custom API Key models.';

export const CANONICAL_EFFORT_ORDER = Object.freeze([
  'none',
  'minimal',
  'low',
  'medium',
  'high',
  'xhigh',
  'max',
]);

export const PROVIDER_ORDER = Object.freeze([
  'gemini',
  'openrouter',
  'openai',
  'anthropic',
  'custom_anthropic',
  'deepseek',
  'groq',
  'xai',
  'mistral',
  'custom',
]);

function makeModel(modelId, displayName, supportsThinking, enabled, maxTokens, maxOutputTokens) {
  return {
    modelId,
    displayName,
    supportsThinking,
    enabled,
    maxTokens,
    maxOutputTokens,
  };
}

function makeProvider(name, description, baseUrl, wireProtocol, models) {
  return {
    name,
    description,
    apiKey: '',
    baseUrl,
    wireProtocol,
    customHeaders: {},
    models,
  };
}

export function buildDefaultConfig() {
  return {
    schemaVersion: CURRENT_SCHEMA_VERSION,
    enabled: false,
    activeProvider: 'gemini',
    activeProfileId: '',
    autoFailover: true,
    failoverCooldownSeconds: DEFAULT_COOLDOWN_SECONDS,
    multiProviderMode: false,
    profiles: [],
    providers: {
      gemini: makeProvider(
        'Google Gemini API',
        'Use an API Key from Google AI Studio (aistudio.google.com)',
        'https://generativelanguage.googleapis.com',
        'genai',
        [
          makeModel('gemini-2.5-pro', 'Gemini 2.5 Pro', true, true, 1048576, 65536),
          makeModel('gemini-2.5-flash', 'Gemini 2.5 Flash', true, true, 1048576, 65536),
          makeModel('gemini-2.5-flash-lite-preview-06-17', 'Gemini 2.5 Flash-Lite', true, true, 1048576, 65536),
          makeModel('gemini-2.0-flash', 'Gemini 2.0 Flash', false, true, 1048576, 8192),
        ],
      ),
      openai: makeProvider(
        'OpenAI',
        'GPT-4.1, GPT-4o, o3, and o4-mini using your OpenAI API Key',
        'https://api.openai.com/v1',
        'openai',
        [
          makeModel('gpt-4.1', 'GPT-4.1', false, true, 1047576, 32768),
          makeModel('gpt-4.1-mini', 'GPT-4.1 Mini', false, true, 1047576, 32768),
          makeModel('gpt-4o', 'GPT-4o', false, true, 128000, 16384),
          makeModel('o4-mini', 'OpenAI o4-mini (Reasoning)', true, true, 200000, 100000),
          makeModel('o3', 'OpenAI o3 (Reasoning)', true, true, 200000, 100000),
        ],
      ),
      anthropic: makeProvider(
        'Anthropic Claude',
        'Claude 4.5 / 4 Sonnet, Opus 4 & Claude 3.7 via Anthropic Messages API (/v1/messages)',
        'https://api.anthropic.com/v1',
        'anthropic',
        [
          makeModel('claude-sonnet-4-5-20250929', 'Claude 4.5 Sonnet', true, true, 200000, 64000),
          makeModel('claude-sonnet-4-20250514', 'Claude 4 Sonnet', true, true, 200000, 64000),
          makeModel('claude-opus-4-20250514', 'Claude 4 Opus', true, true, 200000, 32000),
          makeModel('claude-3-7-sonnet-latest', 'Claude 3.7 Sonnet', true, true, 200000, 64000),
          makeModel('claude-3-5-haiku-latest', 'Claude 3.5 Haiku', false, true, 200000, 8192),
        ],
      ),
      custom_anthropic: makeProvider(
        'Custom Anthropic Endpoint',
        'Any Anthropic Messages API (/v1/messages) compatible endpoint, proxy, or relay',
        'https://api.anthropic.com/v1',
        'anthropic',
        [
          makeModel('claude-sonnet-4-5-20250929', 'Claude 4.5 Sonnet (Custom)', true, true, 200000, 64000),
          makeModel('claude-sonnet-4-20250514', 'Claude 4 Sonnet (Custom)', true, true, 200000, 64000),
          makeModel('claude-opus-4-20250514', 'Claude 4 Opus (Custom)', true, true, 200000, 32000),
          makeModel('claude-3-7-sonnet-latest', 'Claude 3.7 Sonnet (Custom)', true, true, 200000, 64000),
        ],
      ),
      openrouter: makeProvider(
        'OpenRouter (All AI Models)',
        'Access hundreds of AI models (Claude, Gemini, GPT, DeepSeek, Llama, Qwen) with a single API Key',
        'https://openrouter.ai/api/v1',
        'openai',
        [
          makeModel('anthropic/claude-sonnet-4', 'Claude 4 Sonnet (OpenRouter)', true, true, 200000, 64000),
          makeModel('anthropic/claude-3.7-sonnet', 'Claude 3.7 Sonnet (OpenRouter)', true, true, 200000, 64000),
          makeModel('google/gemini-2.5-pro-preview', 'Gemini 2.5 Pro (OpenRouter)', true, true, 1048576, 65536),
          makeModel('google/gemini-2.5-flash-preview', 'Gemini 2.5 Flash (OpenRouter)', true, true, 1048576, 65536),
          makeModel('openai/gpt-4.1', 'GPT-4.1 (OpenRouter)', false, true, 1047576, 32768),
          makeModel('deepseek/deepseek-r1', 'DeepSeek R1 (OpenRouter)', true, true, 128000, 32768),
          makeModel('deepseek/deepseek-chat-v3-0324', 'DeepSeek V3 (OpenRouter)', false, true, 128000, 16384),
          makeModel('qwen/qwq-32b', 'Qwen QwQ 32B (OpenRouter)', true, true, 128000, 16384),
        ],
      ),
      deepseek: makeProvider(
        'DeepSeek',
        'Official DeepSeek V3 (Chat) & DeepSeek R1 (Reasoner) API',
        'https://api.deepseek.com/v1',
        'openai',
        [
          makeModel('deepseek-chat', 'DeepSeek V3 (Chat)', false, true, 64000, 8192),
          makeModel('deepseek-reasoner', 'DeepSeek R1 (Reasoner)', true, true, 64000, 8192),
        ],
      ),
      groq: makeProvider(
        'Groq Cloud',
        'Ultra-fast LPU inference for Llama 3.3, DeepSeek R1 Distill, and Qwen QwQ',
        'https://api.groq.com/openai/v1',
        'openai',
        [
          makeModel('llama-3.3-70b-versatile', 'Llama 3.3 70B Versatile', false, true, 128000, 32768),
          makeModel('deepseek-r1-distill-llama-70b', 'DeepSeek R1 Distill Llama 70B', true, true, 128000, 16384),
          makeModel('qwen-qwq-32b', 'Qwen QwQ 32B', true, true, 128000, 16384),
          makeModel('llama-3.1-8b-instant', 'Llama 3.1 8B Instant', false, true, 128000, 8192),
        ],
      ),
      xai: makeProvider(
        'xAI (Grok)',
        'Grok 3 & Grok 3 Mini using your xAI API Key',
        'https://api.x.ai/v1',
        'openai',
        [
          makeModel('grok-3-beta', 'Grok 3', false, true, 131072, 16384),
          makeModel('grok-3-mini-beta', 'Grok 3 Mini (Reasoning)', true, true, 131072, 16384),
        ],
      ),
      mistral: makeProvider(
        'Mistral AI / Codestral',
        'Codestral & Mistral Large using your Mistral API Key',
        'https://api.mistral.ai/v1',
        'openai',
        [
          makeModel('codestral-latest', 'Codestral (Coding)', false, true, 256000, 16384),
          makeModel('mistral-large-latest', 'Mistral Large', false, true, 128000, 16384),
        ],
      ),
      custom: makeProvider(
        'Custom Endpoint / Local LLM',
        'Any OpenAI-, Anthropic-, or Gemini-compatible endpoint (Ollama, vLLM, LiteLLM, Together, Fireworks, etc.)',
        'http://127.0.0.1:11434/v1',
        'openai',
        [makeModel('qwen2.5-coder:7b', 'Qwen 2.5 Coder 7B (Local)', false, true, 128000, 8192)],
      ),
    },
  };
}

export function trimTrailingSlashes(url) {
  let s = typeof url === 'string' ? url.trim() : '';
  while (s.endsWith('/')) {
    s = s.slice(0, -1);
  }
  return s;
}

export function isKeylessAllowed(providerId) {
  return providerId === 'custom' || providerId === 'custom_anthropic';
}

export function normalizeWireProtocol(rawProtocol, providerId) {
  const p = typeof rawProtocol === 'string' ? rawProtocol.trim().toLowerCase() : '';
  if (p === 'genai' || p === 'gemini' || p === 'google-genai') return 'genai';
  if (p === 'anthropic' || p === 'messages') return 'anthropic';
  if (p === 'openai') return 'openai';
  const pid = typeof providerId === 'string' ? providerId.trim().toLowerCase() : '';
  if (pid === 'gemini') return 'genai';
  if (pid === 'anthropic' || pid === 'custom_anthropic') return 'anthropic';
  return 'openai';
}

export function isUsableProfile(p) {
  if (!p || !p.enabled) return false;
  if ((p.apiKey && p.apiKey.length > 0) || p.hasCustomHeaders) return true;
  return isKeylessAllowed(p.providerId) && Boolean(p.baseUrl && p.baseUrl.length > 0);
}

export function filterUsableSpecs(allSpecs) {
  if (!Array.isArray(allSpecs)) return [];
  return allSpecs.filter((s) => isUsableProfile(s));
}

export function isReasoningModelId(id) {
  if (!id || typeof id !== 'string') return false;
  const lower = id.toLowerCase();
  return (
    lower.includes('o1') ||
    lower.includes('o3') ||
    lower.includes('o4') ||
    lower.includes('reasoner') ||
    lower.includes('-r1') ||
    lower.includes('/r1') ||
    lower.includes('qwq') ||
    lower.includes('thinking') ||
    lower.includes('claude-3-7') ||
    lower.includes('claude-sonnet-4') ||
    lower.includes('claude-opus-4') ||
    lower.includes('claude-4') ||
    lower.includes('gemini-2.5') ||
    lower.includes('gemini-3') ||
    lower.includes('grok-3-mini')
  );
}

export function normalizeEffortValue(raw) {
  if (raw == null) return '';
  const s = String(raw).trim().toLowerCase();
  if (!s) return '';
  if (s === 'off' || s === 'disabled') return 'none';
  if (s === 'extra_high' || s === 'extra high' || s === 'extra-high') return 'xhigh';
  if (CANONICAL_EFFORT_ORDER.includes(s)) return s;
  return '';
}

export function canonicalizeEfforts(rawEfforts) {
  if (!Array.isArray(rawEfforts) || rawEfforts.length === 0) return [];
  const present = new Set();
  for (const r of rawEfforts) {
    const norm = normalizeEffortValue(r);
    if (norm) present.add(norm);
  }
  if (present.size === 0) return [];
  const out = [];
  for (const c of CANONICAL_EFFORT_ORDER) {
    if (present.has(c)) out.push(c);
  }
  return out;
}

export function pickDefaultEffort(canonicalEfforts, apiDefault) {
  if (!Array.isArray(canonicalEfforts) || canonicalEfforts.length === 0) return '';
  const normDef = normalizeEffortValue(apiDefault);
  if (normDef && canonicalEfforts.includes(normDef)) return normDef;
  if (canonicalEfforts.includes('medium')) return 'medium';
  if (canonicalEfforts.includes('high')) return 'high';
  for (const c of canonicalEfforts) {
    if (c !== 'none') return c;
  }
  return canonicalEfforts[0];
}

export function formatEffortDisplayName(effort) {
  const norm = normalizeEffortValue(effort);
  switch (norm) {
    case 'none':
      return 'Off';
    case 'minimal':
      return 'Minimal';
    case 'low':
      return 'Low';
    case 'medium':
      return 'Medium';
    case 'high':
      return 'High';
    case 'xhigh':
      return 'Extra High';
    case 'max':
      return 'Max';
    default:
      return '';
  }
}

export function clampEffortForSupported(requestedEffort, supportedEfforts) {
  const normReq = normalizeEffortValue(requestedEffort);
  if (!normReq) return '';
  if (supportedEfforts == null) return normReq;
  if (!Array.isArray(supportedEfforts) || supportedEfforts.length === 0) return '';
  const canonical = canonicalizeEfforts(supportedEfforts);
  if (canonical.length === 0) return '';
  if (canonical.includes(normReq)) return normReq;
  const reqIdx = CANONICAL_EFFORT_ORDER.indexOf(normReq);
  if (reqIdx < 0) return pickDefaultEffort(canonical, null);
  let best = canonical[0];
  let bestDist = Infinity;
  for (const cand of canonical) {
    const candIdx = CANONICAL_EFFORT_ORDER.indexOf(cand);
    const dist = Math.abs(candIdx - reqIdx);
    if (dist < bestDist) {
      bestDist = dist;
      best = cand;
    }
  }
  return best;
}

export function makeByokModelKey(profileId, rawModelId, effort = '') {
  const pid = profileId != null ? String(profileId).trim() : '';
  const mid = rawModelId != null ? String(rawModelId).trim() : '';
  const base = `${BYOK_MODEL_PREFIX}${pid}::${mid}`;
  const eff = normalizeEffortValue(effort);
  return eff ? `${base}${BYOK_EFFORT_MARKER}${eff}` : base;
}

export function parseByokModelEffort(key) {
  if (typeof key !== 'string' || !key.startsWith(BYOK_MODEL_PREFIX)) return '';
  const markerIdx = key.lastIndexOf(BYOK_EFFORT_MARKER);
  if (markerIdx < 0) return '';
  return normalizeEffortValue(key.slice(markerIdx + BYOK_EFFORT_MARKER.length));
}

/**
 * Parses `agy-byok::<profileId>::<rawModelId>[::effort=<tier>]`.
 * Returns `[profileId, rawModelId]` or `null` if invalid.
 */
export function parseByokModelKey(key) {
  if (typeof key !== 'string' || !key.startsWith(BYOK_MODEL_PREFIX)) return null;
  let trimmed = key;
  const markerIdx = trimmed.lastIndexOf(BYOK_EFFORT_MARKER);
  if (markerIdx >= 0) {
    trimmed = trimmed.slice(0, markerIdx);
  }
  const rest = trimmed.slice(BYOK_MODEL_PREFIX.length);
  const sep = rest.indexOf('::');
  if (sep <= 0 || sep + 2 >= rest.length) return null;
  const pid = rest.slice(0, sep).trim();
  const mid = rest.slice(sep + 2).trim();
  if (!pid || !mid) return null;
  return [pid, mid];
}

function isPlainObject(v) {
  return Boolean(v && typeof v === 'object' && !Array.isArray(v));
}

export function isDangerousPropKey(key) {
  return key === '__proto__' || key === 'constructor' || key === 'prototype';
}

function hasOwn(obj, key) {
  return Boolean(obj && typeof obj === 'object' && Object.prototype.hasOwnProperty.call(obj, key));
}

export function sanitizeJsonTree(val, depth = 0) {
  if (depth > 16) {
    throw new Error('Bundle nesting depth exceeded');
  }
  if (val === null || typeof val !== 'object') return val;
  if (Array.isArray(val)) {
    return val.map((item) => sanitizeJsonTree(item, depth + 1));
  }
  const out = Object.create(null);
  for (const k of Object.keys(val)) {
    if (isDangerousPropKey(k)) continue;
    out[k] = sanitizeJsonTree(val[k], depth + 1);
  }
  return Object.assign({}, out);
}

function deepClone(obj) {
  return sanitizeJsonTree(JSON.parse(JSON.stringify(obj)), 0);
}

export function isValidModelId(modelId, { allowSlash = true } = {}) {
  if (typeof modelId !== 'string') return false;
  const s = modelId.trim();
  if (!s || s.length > 256) return false;
  if (s.includes('..') || /[\\?#\s\x00-\x1f\x7f]/.test(s)) return false;
  if (!allowSlash && /[\/%@:]/.test(s)) return false;
  return true;
}

export function validateGenAiModelId(modelId) {
  const s = typeof modelId === 'string' ? modelId.trim() : '';
  if (!isValidModelId(s, { allowSlash: false })) {
    throw new Error(`Invalid GenAI model ID: "${String(modelId ?? '')}"`);
  }
  return s;
}

export function isOfficialAnthropicUrl(rawUrl) {
  if (typeof rawUrl !== 'string' || !rawUrl.trim()) return false;
  try {
    const parsed = new URL(rawUrl.trim());
    return parsed.hostname.toLowerCase() === 'api.anthropic.com';
  } catch {
    return false;
  }
}

function parseIpv6Groups(rawHost) {
  let host = rawHost;
  if (host.startsWith('[') && host.endsWith(']')) {
    host = host.slice(1, -1);
  }
  const zoneIdx = host.indexOf('%');
  if (zoneIdx >= 0) host = host.slice(0, zoneIdx);
  if (!host.includes(':')) return null;

  // Handle embedded IPv4 suffix (e.g. ::ffff:169.254.169.254)
  const lastColon = host.lastIndexOf(':');
  const tail = host.slice(lastColon + 1);
  if (tail.includes('.')) {
    const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(tail);
    if (!m) return null;
    const octs = m.slice(1).map((x) => Number.parseInt(x, 10));
    if (octs.some((o) => o < 0 || o > 255)) return null;
    const hi = ((octs[0] << 8) | octs[1]).toString(16);
    const lo = ((octs[2] << 8) | octs[3]).toString(16);
    host = `${host.slice(0, lastColon + 1)}${hi}:${lo}`;
  }

  const parts = host.split('::');
  if (parts.length > 2) return null;
  const left = parts[0] ? parts[0].split(':') : [];
  const right = parts.length === 2 && parts[1] ? parts[1].split(':') : [];
  const missing = 8 - (left.length + right.length);
  if (parts.length === 1 && missing !== 0) return null;
  if (parts.length === 2 && missing < 1) return null;

  const full = [...left, ...Array(Math.max(0, missing)).fill('0'), ...right];
  if (full.length !== 8) return null;
  const groups = [];
  for (const seg of full) {
    if (!/^[0-9a-fA-F]{1,4}$/.test(seg)) return null;
    groups.push(Number.parseInt(seg, 16));
  }
  return groups;
}

export function validateUpstreamUrl(rawUrl, { selfPort = 0 } = {}) {
  if (typeof rawUrl !== 'string' || !rawUrl.trim()) {
    throw new Error('Upstream URL is empty');
  }
  let parsed;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    throw new Error(`Invalid upstream URL: "${rawUrl}"`);
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error(`Refusing unsupported upstream URL scheme "${parsed.protocol}" (only http: and https: allowed)`);
  }
  const rawHost = parsed.hostname.toLowerCase();
  if (!rawHost) {
    throw new Error('Upstream URL is missing hostname');
  }
  const bareHost = rawHost.startsWith('[') && rawHost.endsWith(']') ? rawHost.slice(1, -1) : rawHost;
  const hostNoTrailingDot = bareHost.endsWith('.') ? bareHost.slice(0, -1) : bareHost;

  if (
    hostNoTrailingDot === 'metadata.google.internal' ||
    hostNoTrailingDot === 'metadata.goog' ||
    hostNoTrailingDot === 'metadata' ||
    hostNoTrailingDot === 'instance-data' ||
    hostNoTrailingDot.endsWith('.metadata.google.internal')
  ) {
    throw new Error(`Refusing blocked cloud metadata upstream host "${rawHost}"`);
  }

  let isLoopback = hostNoTrailingDot === 'localhost' || hostNoTrailingDot.endsWith('.localhost');

  const ipv4Match = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(hostNoTrailingDot);
  if (ipv4Match) {
    const a = Number.parseInt(ipv4Match[1], 10);
    const b = Number.parseInt(ipv4Match[2], 10);
    const c = Number.parseInt(ipv4Match[3], 10);
    const d = Number.parseInt(ipv4Match[4], 10);
    if (a === 169 && b === 254) {
      throw new Error(`Refusing blocked link-local/IMDS upstream address "${rawHost}"`);
    }
    if (a === 100 && b === 100 && c === 100 && d === 200) {
      throw new Error(`Refusing blocked cloud metadata/IMDS upstream address "${rawHost}"`);
    }
    if (a === 127 || (a === 0 && b === 0 && c === 0 && d === 0)) {
      isLoopback = true;
    }
  } else if (hostNoTrailingDot.includes(':')) {
    const groups = parseIpv6Groups(hostNoTrailingDot);
    if (groups) {
      // Link-local fe80::/10
      if ((groups[0] & 0xffc0) === 0xfe80) {
        throw new Error(`Refusing blocked link-local IPv6 upstream address "${rawHost}"`);
      }
      // AWS IPv6 IMDS fd00:ec2::254
      if (
        groups[0] === 0xfd00 &&
        groups[1] === 0x0ec2 &&
        groups[2] === 0 &&
        groups[3] === 0 &&
        groups[4] === 0 &&
        groups[5] === 0 &&
        groups[6] === 0 &&
        groups[7] === 0x0254
      ) {
        throw new Error(`Refusing blocked cloud metadata IPv6 upstream address "${rawHost}"`);
      }
      // Embedded IPv4 in IPv6:
      // - IPv4-mapped ::ffff:0:0/96
      // - IPv4-translated ::ffff:0:0:0/96
      // - IPv4-compatible ::a.b.c.d (excluding :: and ::1)
      // - NAT64 well-known 64:ff9b::/96 and local-use 64:ff9b:1::/48
      const isIpv4Mapped =
        groups[0] === 0 &&
        groups[1] === 0 &&
        groups[2] === 0 &&
        groups[3] === 0 &&
        groups[4] === 0 &&
        groups[5] === 0xffff;
      const isIpv4Translated =
        groups[0] === 0 &&
        groups[1] === 0 &&
        groups[2] === 0 &&
        groups[3] === 0 &&
        groups[4] === 0xffff &&
        groups[5] === 0;
      const isIpv4Compatible =
        groups[0] === 0 &&
        groups[1] === 0 &&
        groups[2] === 0 &&
        groups[3] === 0 &&
        groups[4] === 0 &&
        groups[5] === 0 &&
        !(groups[6] === 0 && (groups[7] === 0 || groups[7] === 1));
      const isNat64 =
        groups[0] === 0x0064 &&
        groups[1] === 0xff9b &&
        (groups[2] === 0 || groups[2] === 1) &&
        groups[3] === 0 &&
        groups[4] === 0 &&
        groups[5] === 0;
      if (isIpv4Mapped || isIpv4Translated || isIpv4Compatible || isNat64) {
        const a = (groups[6] >> 8) & 0xff;
        const b = groups[6] & 0xff;
        const c = (groups[7] >> 8) & 0xff;
        const d = groups[7] & 0xff;
        if (a === 169 && b === 254) {
          throw new Error(`Refusing blocked link-local/IMDS IPv4-mapped upstream address "${rawHost}"`);
        }
        if (a === 100 && b === 100 && c === 100 && d === 200) {
          throw new Error(`Refusing blocked cloud metadata/IMDS IPv4-mapped upstream address "${rawHost}"`);
        }
        if (a === 127 || (a === 0 && b === 0 && c === 0 && d === 0)) {
          isLoopback = true;
        }
      }
      // IPv6 loopback ::1 or unspecified ::
      const allZeroPrefix =
        groups[0] === 0 &&
        groups[1] === 0 &&
        groups[2] === 0 &&
        groups[3] === 0 &&
        groups[4] === 0 &&
        groups[5] === 0 &&
        groups[6] === 0;
      if (allZeroPrefix && (groups[7] === 1 || groups[7] === 0)) {
        isLoopback = true;
      }
    }
  }

  if (selfPort > 0 && isLoopback) {
    const effectivePort = parsed.port ? Number.parseInt(parsed.port, 10) : parsed.protocol === 'https:' ? 443 : 80;
    if (effectivePort === selfPort) {
      throw new Error(`Refusing self-proxy loopback upstream target on port ${selfPort}`);
    }
  }

  return parsed;
}

function normalizeProfileJson(src, defProviders, index) {
  let providerId = typeof src.providerId === 'string' ? src.providerId.trim() : 'custom';
  if (!providerId || providerId === 'multi' || isDangerousPropKey(providerId)) providerId = 'custom';
  const defProv =
    isPlainObject(defProviders) && hasOwn(defProviders, providerId) && isPlainObject(defProviders[providerId])
      ? defProviders[providerId]
      : null;

  let id = typeof src.id === 'string' ? src.id.trim() : '';
  if (!id) id = `prof_${index}_${providerId}`;

  const defName = defProv && typeof defProv.name === 'string' ? defProv.name : providerId;
  let name = typeof src.name === 'string' ? src.name.trim() : '';
  if (!name) name = defName;

  let baseUrl = typeof src.baseUrl === 'string' ? src.baseUrl.trim() : '';
  if (!baseUrl && defProv && typeof defProv.baseUrl === 'string') {
    baseUrl = defProv.baseUrl;
  }

  const rawProto =
    typeof src.wireProtocol === 'string' && src.wireProtocol.trim()
      ? src.wireProtocol
      : defProv && typeof defProv.wireProtocol === 'string'
        ? defProv.wireProtocol
        : 'openai';
  const wireProtocol = normalizeWireProtocol(rawProto, providerId);

  const customHeaders = isPlainObject(src.customHeaders) ? deepClone(src.customHeaders) : {};
  let models = Array.isArray(src.models) ? deepClone(src.models) : null;
  if ((!models || models.length === 0) && defProv && Array.isArray(defProv.models)) {
    models = deepClone(defProv.models);
  }

  return {
    id,
    name,
    providerId,
    apiKey: typeof src.apiKey === 'string' ? src.apiKey.trim() : '',
    baseUrl,
    wireProtocol,
    customHeaders,
    models: models || [],
    enabled: typeof src.enabled === 'boolean' ? src.enabled : true,
    priority: Number.isFinite(Number(src.priority)) ? Math.trunc(Number(src.priority)) : index,
  };
}

function findProfileJsonInArray(arr, profileId) {
  if (!Array.isArray(arr) || !profileId) return null;
  for (const p of arr) {
    if (isPlainObject(p) && p.id === profileId) return p;
  }
  return null;
}

function pickFirstEnabledProfileId(arr) {
  if (!Array.isArray(arr) || arr.length === 0) return '';
  for (const p of arr) {
    if (isPlainObject(p) && p.enabled !== false) return String(p.id || '');
  }
  return isPlainObject(arr[0]) ? String(arr[0].id || '') : '';
}

export function syncLegacyProvidersFromProfiles(cfg) {
  if (!isPlainObject(cfg)) return;
  const profiles = Array.isArray(cfg.profiles) ? cfg.profiles : [];
  if (!isPlainObject(cfg.providers)) cfg.providers = {};
  const activeProfileId = typeof cfg.activeProfileId === 'string' ? cfg.activeProfileId : '';
  const multiMode = Boolean(cfg.multiProviderMode);

  let activeProf = findProfileJsonInArray(profiles, activeProfileId);
  if (!activeProf && profiles.length > 0) activeProf = profiles[0];
  if (multiMode) {
    cfg.activeProvider = 'multi';
  } else if (activeProf && typeof activeProf.providerId === 'string' && activeProf.providerId) {
    cfg.activeProvider = activeProf.providerId;
  }

  for (const p of profiles) {
    if (!isPlainObject(p) || !p.providerId) continue;
    const pid = String(p.providerId).trim();
    if (!pid || isDangerousPropKey(pid)) continue;
    if (!hasOwn(cfg.providers, pid) || !isPlainObject(cfg.providers[pid])) {
      cfg.providers[pid] = {};
    }
    const target = cfg.providers[pid];
    const isActive = p === activeProf;
    if (isActive || !(typeof target.apiKey === 'string' && target.apiKey.trim())) {
      target.apiKey = typeof p.apiKey === 'string' ? p.apiKey : '';
      target.baseUrl = typeof p.baseUrl === 'string' ? p.baseUrl : '';
      target.wireProtocol = typeof p.wireProtocol === 'string' ? p.wireProtocol : 'openai';
      target.customHeaders = isPlainObject(p.customHeaders) ? deepClone(p.customHeaders) : {};
      if (Array.isArray(p.models) && p.models.length > 0) {
        target.models = deepClone(p.models);
      }
    }
  }
}

export function migrateAndNormalizeConfig(saved, defaultsInput = null) {
  const defaults = defaultsInput ? deepClone(defaultsInput) : buildDefaultConfig();
  const src = isPlainObject(saved) ? saved : {};

  if (typeof src.enabled === 'boolean') {
    defaults.enabled = src.enabled;
  }
  const rawActiveProvider =
    typeof src.activeProvider === 'string' && src.activeProvider.trim()
      ? src.activeProvider.trim()
      : defaults.activeProvider || 'gemini';
  const savedActiveProvider = isDangerousPropKey(rawActiveProvider) ? 'gemini' : rawActiveProvider;
  defaults.activeProvider = savedActiveProvider;

  defaults.multiProviderMode =
    typeof src.multiProviderMode === 'boolean'
      ? src.multiProviderMode
      : savedActiveProvider === 'multi';

  defaults.autoFailover = typeof src.autoFailover === 'boolean' ? src.autoFailover : true;

  let cooldownSec = Number.isFinite(Number(src.failoverCooldownSeconds))
    ? Math.trunc(Number(src.failoverCooldownSeconds))
    : DEFAULT_COOLDOWN_SECONDS;
  if (cooldownSec < 30) cooldownSec = 30;
  if (cooldownSec > 86400) cooldownSec = 86400;
  defaults.failoverCooldownSeconds = cooldownSec;

  const defProviders = defaults.providers;
  if (isPlainObject(defProviders) && isPlainObject(src.providers)) {
    for (const k of Object.keys(src.providers)) {
      if (isDangerousPropKey(k)) continue;
      const sProv = src.providers[k];
      if (!isPlainObject(sProv)) continue;
      const dProv = hasOwn(defProviders, k) ? defProviders[k] : null;
      if (!isPlainObject(dProv)) {
        defProviders[k] = deepClone(sProv);
        continue;
      }
      if (typeof sProv.apiKey === 'string') dProv.apiKey = sProv.apiKey;
      if (typeof sProv.baseUrl === 'string' && sProv.baseUrl.trim()) {
        dProv.baseUrl = sProv.baseUrl.trim();
      }
      if (typeof sProv.wireProtocol === 'string' && sProv.wireProtocol.trim()) {
        let savedProto = sProv.wireProtocol.trim();
        if (k === 'anthropic' && savedProto === 'openai' && isOfficialAnthropicUrl(dProv.baseUrl)) {
          savedProto = 'anthropic';
        }
        dProv.wireProtocol = savedProto;
      }
      if (isPlainObject(sProv.customHeaders)) {
        dProv.customHeaders = deepClone(sProv.customHeaders);
      }
      if (Array.isArray(sProv.models) && sProv.models.length > 0) {
        dProv.models = deepClone(sProv.models);
      }
    }
  }

  const normalizedProfiles = [];
  if (Array.isArray(src.profiles) && src.profiles.length > 0) {
    for (let i = 0; i < src.profiles.length; i++) {
      const sp = src.profiles[i];
      if (!isPlainObject(sp)) continue;
      normalizedProfiles.push(normalizeProfileJson(sp, defProviders, i));
    }
  } else if (isPlainObject(defProviders)) {
    // Auto-migrate legacy v1 providers into v2 profiles
    const isEnabled = Boolean(defaults.enabled);
    const orderedPids = [];
    if (savedActiveProvider !== 'multi' && Object.prototype.hasOwnProperty.call(defProviders, savedActiveProvider)) {
      orderedPids.push(savedActiveProvider);
    }
    for (const pid of PROVIDER_ORDER) {
      if (!orderedPids.includes(pid)) orderedPids.push(pid);
    }
    let prio = 0;
    for (const pid of orderedPids) {
      if (isDangerousPropKey(pid) || !hasOwn(defProviders, pid)) continue;
      const prov = defProviders[pid];
      if (!isPlainObject(prov)) continue;
      const key = typeof prov.apiKey === 'string' ? prov.apiKey.trim() : '';
      const ch = isPlainObject(prov.customHeaders) ? prov.customHeaders : {};
      const hasCh = Object.keys(ch).length > 0;
      const isActiveCustom =
        isEnabled &&
        pid === savedActiveProvider &&
        isKeylessAllowed(pid) &&
        Boolean(typeof prov.baseUrl === 'string' && prov.baseUrl.trim());
      if (!key && !hasCh && !isActiveCustom) continue;
      normalizedProfiles.push({
        id: `migrated_${pid}`,
        name: typeof prov.name === 'string' && prov.name ? prov.name : pid,
        providerId: pid,
        apiKey: key,
        baseUrl: typeof prov.baseUrl === 'string' ? prov.baseUrl : '',
        wireProtocol: normalizeWireProtocol(prov.wireProtocol || 'openai', pid),
        customHeaders: deepClone(ch),
        models: Array.isArray(prov.models) ? deepClone(prov.models) : [],
        enabled: true,
        priority: prio++,
      });
    }
  }

  for (let i = 0; i < normalizedProfiles.length; i++) {
    normalizedProfiles[i].priority = i;
  }

  let activeProfileId = typeof src.activeProfileId === 'string' ? src.activeProfileId.trim() : '';
  if (!activeProfileId || !findProfileJsonInArray(normalizedProfiles, activeProfileId)) {
    activeProfileId = pickFirstEnabledProfileId(normalizedProfiles);
  }

  defaults.schemaVersion = CURRENT_SCHEMA_VERSION;
  defaults.profiles = normalizedProfiles;
  defaults.activeProfileId = activeProfileId;
  syncLegacyProvidersFromProfiles(defaults);
  return defaults;
}

export function extractSpecs(cfg) {
  const out = [];
  if (!isPlainObject(cfg) || !Array.isArray(cfg.profiles)) return out;
  for (let i = 0; i < cfg.profiles.length; i++) {
    const p = cfg.profiles[i];
    if (!isPlainObject(p)) continue;
    const id = typeof p.id === 'string' && p.id.trim() ? p.id.trim() : `prof_${i}`;
    const providerId = typeof p.providerId === 'string' && p.providerId.trim() ? p.providerId.trim() : 'custom';
    const name = typeof p.name === 'string' && p.name.trim() ? p.name.trim() : providerId;
    const apiKey = typeof p.apiKey === 'string' ? p.apiKey.trim() : '';
    const baseUrl = trimTrailingSlashes(p.baseUrl || '');
    const wireProtocol = normalizeWireProtocol(p.wireProtocol || 'openai', providerId);
    const enabled = typeof p.enabled === 'boolean' ? p.enabled : true;
    const priority = Number.isFinite(Number(p.priority)) ? Math.trunc(Number(p.priority)) : i;
    const hasCustomHeaders = isPlainObject(p.customHeaders) && Object.keys(p.customHeaders).length > 0;

    const enabledModelIds = [];
    const allModelIds = [];
    const thinkingModelIds = [];
    if (Array.isArray(p.models)) {
      for (const m of p.models) {
        if (!isPlainObject(m)) continue;
        const mid = typeof m.modelId === 'string' ? m.modelId.trim() : '';
        if (!mid) continue;
        allModelIds.push(mid);
        if (m.enabled !== false) {
          enabledModelIds.push(mid);
          if (Boolean(m.supportsThinking) || isReasoningModelId(mid)) {
            thinkingModelIds.push(mid);
          }
        }
      }
    }

    out.push({
      id,
      name,
      providerId,
      apiKey,
      baseUrl,
      wireProtocol,
      enabled,
      priority,
      hasCustomHeaders,
      enabledModelIds,
      allModelIds,
      thinkingModelIds,
      rawJson: p,
    });
  }
  return out;
}

function findById(list, id) {
  if (!id || !Array.isArray(list)) return null;
  for (const p of list) {
    if (p && p.id === id) return p;
  }
  return null;
}

function findFirstByProvider(list, providerId) {
  if (!providerId || !Array.isArray(list)) return null;
  const target = providerId.toLowerCase();
  for (const p of list) {
    if (p && String(p.providerId || '').toLowerCase() === target) return p;
  }
  return null;
}

export function selectFirstHealthyProfile(usable, activeProfileId, health, nowMs = Date.now()) {
  if (!Array.isArray(usable) || usable.length === 0) return null;
  const sorted = [...usable].sort((a, b) => a.priority - b.priority);
  const active = findById(sorted, activeProfileId);
  if (active && (!health || !health.isHardBlocked(active.id, nowMs))) {
    return active;
  }
  for (const p of sorted) {
    if (!health || !health.isHardBlocked(p.id, nowMs)) {
      return p;
    }
  }
  return active || sorted[0];
}

export function resolveActiveSpec(usable, allSpecs, activeProfileId) {
  if (activeProfileId) {
    const inUsable = findById(usable, activeProfileId);
    if (inUsable) return inUsable;
    if (Array.isArray(allSpecs)) {
      for (const s of allSpecs) {
        if (s && s.id === activeProfileId && s.enabled) return s;
      }
    }
  }
  if (Array.isArray(usable) && usable.length > 0) return usable[0];
  return Array.isArray(allSpecs) && allSpecs.length > 0 ? allSpecs[0] : null;
}

export function getUsableProfilesForHybrid(cfg, health, nowMs = Date.now()) {
  const allSpecs = extractSpecs(cfg);
  const usable = filterUsableSpecs(allSpecs);
  if (usable.length === 0) return [];

  const activeId = typeof cfg.activeProfileId === 'string' ? cfg.activeProfileId : '';
  const multiMode = Boolean(cfg.multiProviderMode) || cfg.activeProvider === 'multi';
  if (!multiMode) {
    const picked = selectFirstHealthyProfile(usable, activeId, health, nowMs);
    return picked ? [picked] : [];
  }

  const active = resolveActiveSpec(usable, allSpecs, activeId);
  const out = [];
  if (active) out.push(active);
  for (const s of usable) {
    if (!active || active.id !== s.id) out.push(s);
  }
  return out;
}

export function buildCandidateChain(
  allProfiles,
  activeProfileId,
  preferredProfileId,
  preferredProviderId,
  autoFailover,
  health,
  nowMs = Date.now(),
) {
  const usable = filterUsableSpecs(allProfiles);
  if (usable.length === 0) return [];
  usable.sort((a, b) => a.priority - b.priority);

  const effPreferredId = preferredProfileId === AUTO_PROFILE_ID ? null : preferredProfileId;
  let primary = findById(usable, effPreferredId);
  if (!primary && preferredProviderId) {
    primary = findFirstByProvider(usable, preferredProviderId);
  }
  if (!primary) {
    primary = findById(usable, activeProfileId);
  }
  if (!primary) {
    primary = usable[0];
  }

  if (!autoFailover) {
    if (health && health.isHardBlocked(primary.id, nowMs)) return [];
    return [primary];
  }

  const chain = [];
  const addedIds = new Set();

  const primaryHardBlocked = Boolean(health && health.isHardBlocked(primary.id, nowMs));
  const primaryInCooldown = Boolean(health && health.isInCooldown(primary.id, nowMs));
  if (!primaryHardBlocked && !primaryInCooldown) {
    chain.push(primary);
    addedIds.add(primary.id);
  }

  // Same-provider healthy backups first
  const primaryProvLower = String(primary.providerId || '').toLowerCase();
  for (const p of usable) {
    if (addedIds.has(p.id)) continue;
    if (
      String(p.providerId || '').toLowerCase() === primaryProvLower &&
      (!health || (!health.isHardBlocked(p.id, nowMs) && !health.isInCooldown(p.id, nowMs)))
    ) {
      chain.push(p);
      addedIds.add(p.id);
    }
  }

  // Cross-provider healthy backups next
  for (const p of usable) {
    if (addedIds.has(p.id)) continue;
    if (!health || (!health.isHardBlocked(p.id, nowMs) && !health.isInCooldown(p.id, nowMs))) {
      chain.push(p);
      addedIds.add(p.id);
    }
  }

  // Last-resort recovery: ONLY transient cooled-down profiles (NEVER hard-blocked keys)
  const transientCooled = [];
  for (const p of usable) {
    if (addedIds.has(p.id)) continue;
    if (health && health.isHardBlocked(p.id, nowMs)) continue;
    transientCooled.push(p);
  }
  transientCooled.sort((a, b) => {
    const ca = health ? health.getCooldownUntilMs(a.id) : 0;
    const cb = health ? health.getCooldownUntilMs(b.id) : 0;
    if (ca !== cb) return ca - cb;
    return a.priority - b.priority;
  });
  for (const p of transientCooled) {
    chain.push(p);
    addedIds.add(p.id);
  }

  return chain;
}

function normalizeModelKey(modelId) {
  if (!modelId || typeof modelId !== 'string') return '';
  let s = modelId.trim().toLowerCase();
  const slash = s.lastIndexOf('/');
  if (slash >= 0 && slash + 1 < s.length) {
    s = s.slice(slash + 1);
  }
  s = s.replaceAll('-latest', '').replaceAll('-preview', '').replaceAll('-beta', '');
  s = s.replace(/-20\d{6}$/, '');
  return s;
}

export function resolveModelForProfile(target, requestedModelId, originProviderId, requestedIsReasoning) {
  if (!target) return requestedModelId || '';
  const req = typeof requestedModelId === 'string' ? requestedModelId.trim() : '';
  const reqLower = req.toLowerCase();

  // 1. Exact case-insensitive match
  if (req) {
    for (const m of target.enabledModelIds) {
      if (m.toLowerCase() === reqLower) return m;
    }
    for (const m of target.allModelIds) {
      if (m.toLowerCase() === reqLower) return m;
    }
  }

  // 2. Normalized vendor/date-suffix match
  const reqNorm = normalizeModelKey(req);
  if (reqNorm) {
    for (const m of target.enabledModelIds) {
      const candNorm = normalizeModelKey(m);
      if (candNorm === reqNorm || candNorm.includes(reqNorm) || reqNorm.includes(candNorm)) {
        return m;
      }
    }
    for (const m of target.allModelIds) {
      const candNorm = normalizeModelKey(m);
      if (candNorm === reqNorm || candNorm.includes(reqNorm) || reqNorm.includes(candNorm)) {
        return m;
      }
    }
  }

  // 3. Same provider family passthrough (only for validated model IDs)
  const allowSlash = target.wireProtocol !== 'genai';
  if (
    req &&
    isValidModelId(req, { allowSlash }) &&
    originProviderId &&
    originProviderId.toLowerCase() === String(target.providerId || '').toLowerCase()
  ) {
    return req;
  }

  // 4. Cross-provider fallback
  if (requestedIsReasoning && target.thinkingModelIds.length > 0) {
    return target.thinkingModelIds[0];
  }
  if (target.enabledModelIds.length > 0) return target.enabledModelIds[0];
  if (target.allModelIds.length > 0) return target.allModelIds[0];
  return isValidModelId(req, { allowSlash }) ? req : '';
}

export function extractCanonicalEfforts(modelJson) {
  if (!isPlainObject(modelJson) || !Array.isArray(modelJson.supportedEfforts)) return [];
  const raw = modelJson.supportedEfforts
    .map((x) => (typeof x === 'string' ? x.trim() : ''))
    .filter(Boolean);
  return canonicalizeEfforts(raw);
}

export function findModelSupportedEfforts(spec, modelId) {
  if (!spec || !spec.rawJson || !modelId) return null;
  const mArr = spec.rawJson.models;
  if (!Array.isArray(mArr)) return null;
  const target = modelId.trim().toLowerCase();
  for (const m of mArr) {
    if (isPlainObject(m) && typeof m.modelId === 'string' && m.modelId.trim().toLowerCase() === target) {
      if (!Object.prototype.hasOwnProperty.call(m, 'supportedEfforts')) return null;
      return extractCanonicalEfforts(m);
    }
  }
  return null;
}

/**
 * Extracts the slot from a catalog placeholder enum (`MODEL_PLACEHOLDER_M15xx`), or -1.
 */
export function parsePlaceholderSlot(model) {
  if (typeof model !== 'string') return -1;
  let m = model.trim();
  const slash = m.lastIndexOf('/');
  if (slash >= 0) m = m.slice(slash + 1);
  m = m.toUpperCase();
  if (!m.startsWith('MODEL_PLACEHOLDER_M')) return -1;
  const slot = Number(m.slice('MODEL_PLACEHOLDER_M'.length).trim());
  if (!Number.isInteger(slot)) return -1;
  if (slot < BYOK_PLACEHOLDER_START && slot !== BYOK_ORCHESTRATOR_SLOT) return -1;
  return slot;
}

/**
 * Maps a catalog placeholder enum back to its `agy-byok::` model key via the persisted slotMap.
 * Returns null when the slot has no live mapping (stale slot from an older catalog).
 */
export function resolvePlaceholderModelKey(model, slotMap) {
  const slot = parsePlaceholderSlot(model);
  if (slot < 0 || !isPlainObject(slotMap)) return null;
  for (const [k, v] of Object.entries(slotMap)) {
    if (v === slot) return k;
  }
  return null;
}

/**
 * Sanitizes an imported slotMap keeping only unique integer slots in [1500, 1650).
 */
export function sanitizeSlotMap(rawSlotMap) {
  const clean = {};
  if (!isPlainObject(rawSlotMap)) return clean;
  const used = new Set();
  for (const [k, v] of Object.entries(rawSlotMap)) {
    if (!k || typeof k !== 'string' || k.length > 512 || isDangerousPropKey(k)) continue;
    const slot = Number(v);
    if (!Number.isInteger(slot)) continue;
    if (slot < BYOK_PLACEHOLDER_START || slot >= BYOK_PLACEHOLDER_MAX) continue;
    if (used.has(slot)) continue;
    clean[k] = slot;
    used.add(slot);
  }
  return clean;
}

/**
 * Deterministic stable slot allocation in [1500, 1650) matching Android AiModelManager.allocateStableByokSlot.
 */
export function allocateStableByokSlot(slotMap, modelKey, activeKeys) {
  if (!slotMap || !modelKey || isDangerousPropKey(modelKey)) {
    return { slot: BYOK_PLACEHOLDER_START, changed: false };
  }
  const existing = hasOwn(slotMap, modelKey) ? slotMap[modelKey] : undefined;
  if (Number.isInteger(existing) && existing >= BYOK_PLACEHOLDER_START && existing < BYOK_PLACEHOLDER_MAX) {
    return { slot: existing, changed: false };
  }

  const used = new Set();
  for (const v of Object.values(slotMap)) {
    if (Number.isInteger(v) && v >= BYOK_PLACEHOLDER_START && v < BYOK_PLACEHOLDER_MAX) {
      used.add(v);
    }
  }

  let chosen = -1;
  for (let s = BYOK_PLACEHOLDER_START; s < BYOK_PLACEHOLDER_MAX; s++) {
    if (!used.has(s)) {
      chosen = s;
      break;
    }
  }

  if (chosen < 0) {
    let victimKey = null;
    let victimSlot = -1;
    for (const [k, v] of Object.entries(slotMap)) {
      if (!activeKeys || !activeKeys.has(k)) {
        if (Number.isInteger(v) && v >= BYOK_PLACEHOLDER_START && v < BYOK_PLACEHOLDER_MAX) {
          victimKey = k;
          victimSlot = v;
          break;
        }
      }
    }
    if (victimKey !== null) {
      delete slotMap[victimKey];
      chosen = victimSlot;
    } else {
      chosen = BYOK_PLACEHOLDER_START;
    }
  }

  slotMap[modelKey] = chosen;
  return { slot: chosen, changed: true };
}

export function resolveOpenAiChatUrl(rawBaseUrl, providerId, wireProtocol) {
  let baseUrl = trimTrailingSlashes(rawBaseUrl);
  validateUpstreamUrl(baseUrl);
  if (baseUrl.endsWith('/chat/completions')) return baseUrl;
  if (baseUrl.endsWith('/messages')) {
    baseUrl = baseUrl.slice(0, -'/messages'.length);
  }
  if ((providerId === 'gemini' || wireProtocol === 'genai') && !baseUrl.includes('/openai')) {
    if (baseUrl.endsWith('/v1beta')) return `${baseUrl}/openai/chat/completions`;
    return `${baseUrl}/v1beta/openai/chat/completions`;
  }
  if (baseUrl.endsWith('/v1') || baseUrl.endsWith('/openai') || baseUrl.endsWith('/v1beta')) {
    return `${baseUrl}/chat/completions`;
  }
  return `${baseUrl}/v1/chat/completions`;
}

export function resolveAnthropicMessagesUrl(rawBaseUrl) {
  let baseUrl = trimTrailingSlashes(rawBaseUrl || 'https://api.anthropic.com/v1');
  validateUpstreamUrl(baseUrl);
  if (baseUrl.endsWith('/messages')) return baseUrl;
  if (baseUrl.endsWith('/chat/completions')) {
    baseUrl = baseUrl.slice(0, -'/chat/completions'.length);
  }
  if (baseUrl.endsWith('/v1') || baseUrl.endsWith('/v1beta') || baseUrl.endsWith('/anthropic')) {
    return `${baseUrl}/messages`;
  }
  return `${baseUrl}/v1/messages`;
}

export function resolveGenAiUrl(rawBaseUrl, actualModelId, isStream) {
  let baseUrl = trimTrailingSlashes(rawBaseUrl || 'https://generativelanguage.googleapis.com');
  validateUpstreamUrl(baseUrl);
  const safeModelId = validateGenAiModelId(actualModelId);
  if (baseUrl.endsWith('/v1beta')) {
    baseUrl = baseUrl.slice(0, -'/v1beta'.length);
  }
  const action = isStream ? 'streamGenerateContent?alt=sse' : 'generateContent';
  return `${baseUrl}/v1beta/models/${encodeURIComponent(safeModelId)}:${action}`;
}

export function formatDurationHuman(ms) {
  if (!Number.isFinite(ms) || ms <= 0) return 'now';
  const totalSec = Math.max(1, Math.ceil(ms / 1000));
  const hours = Math.floor(totalSec / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  const secs = totalSec % 60;
  if (hours > 0) return mins > 0 ? `${hours}h ${mins}m` : `${hours}h`;
  if (mins > 0) return secs > 0 ? `${mins}m ${secs}s` : `${mins}m`;
  return `${secs}s`;
}

export function buildExhaustedPoolErrorMessage(usable, health, nowMs = Date.now()) {
  if (!Array.isArray(usable) || usable.length === 0) return BYOK_SETUP_ERROR;
  const ids = usable.filter(Boolean).map((s) => s.id);
  const earliestResetMs = health ? health.getEarliestHardBlockResetMs(ids, nowMs) : 0;
  if (earliestResetMs > 0) {
    return `All ${usable.length} enabled API key profile(s) are exhausted or invalid (next reset in ${formatDurationHuman(earliestResetMs)}). Re-import a fresh key or restart the proxy.`;
  }
  return `All ${usable.length} enabled API key profile(s) are exhausted or invalid. Re-import a fresh key or restart the proxy.`;
}
