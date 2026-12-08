/**
 * Health, reset-time parsing, hard-block vs transient cooldown tracking,
 * and failover event recorder for BYOK API profiles.
 *
 * Parity port of Android's AiProfileHealth.java.
 */

export const STATUS_HEALTHY = 'healthy';
export const STATUS_EXHAUSTED = 'exhausted';
export const STATUS_RATE_LIMITED = 'rate_limited';
export const STATUS_AUTH_ERROR = 'auth_error';
export const STATUS_SERVER_ERROR = 'server_error';
export const STATUS_MODEL_ERROR = 'model_error';
export const STATUS_NETWORK_ERROR = 'network_error';
export const STATUS_CLIENT_ERROR = 'client_error';

const MAX_SWITCH_EVENTS = 10;
const MAX_PARSED_RESET_MS = 7 * 86_400_000;

const RELATIVE_HMS_RE =
  /\bin\s+(\d+)\s*h(?:ours?|rs?)?\b(?:\s*(?:,|and)?\s*(\d+)\s*m(?:in(?:utes?|s)?)?\b)?(?:\s*(?:,|and)?\s*(\d+)\s*s(?:ec(?:onds?|s)?)?\b)?/i;
const RELATIVE_MS_RE =
  /\bin\s+(\d+)\s*m(?:in(?:utes?|s)?)?\b(?:\s*(?:,|and)?\s*(\d+)\s*s(?:ec(?:onds?|s)?)?\b)?/i;
const RELATIVE_S_RE =
  /(?:\bin|retry(?:\s+again)?\s+in)\s+(\d+(?:\.\d+)?)\s*(s(?:ec(?:onds?|s)?)?|m(?:in(?:utes?|s)?)?|h(?:ours?|rs?)?)\b/i;
const UTC_CLOCK_RE = /resets?\s+(?:at\s+)?(\d{1,2}):(\d{2})(?::(\d{2}))?\s*UTC\b/i;
const ISO_UTC_RE = /(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.\d+)?Z/;

function clampCooldown(ms) {
  if (!Number.isFinite(ms) || ms <= 0) return 300_000;
  if (ms < 30_000) return 30_000;
  return Math.min(ms, 86_400_000);
}

function clampParsedReset(ms) {
  if (ms < 15_000) return 15_000;
  return Math.min(ms, MAX_PARSED_RESET_MS);
}

function parseIntSafe(s) {
  if (!s) return 0;
  const n = Number.parseInt(s, 10);
  return Number.isFinite(n) ? n : 0;
}

function containsAny(haystack, needles) {
  if (!haystack) return false;
  for (const needle of needles) {
    if (needle && haystack.includes(needle)) return true;
  }
  return false;
}

export function extractJsonStringField(json, field) {
  if (!json || typeof json !== 'string' || !field) return '';
  try {
    const parsed = JSON.parse(json);
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      if (Object.prototype.hasOwnProperty.call(parsed, field) && typeof parsed[field] === 'string') {
        return parsed[field].trim();
      }
      if (
        parsed.error &&
        typeof parsed.error === 'object' &&
        !Array.isArray(parsed.error) &&
        Object.prototype.hasOwnProperty.call(parsed.error, field) &&
        typeof parsed.error[field] === 'string'
      ) {
        return parsed.error[field].trim();
      }
      return '';
    }
  } catch {
    // Fallback to safe scanner for truncated/non-JSON payloads
  }

  const needle = `"${field}"`;
  let searchFrom = 0;
  while (searchFrom < json.length) {
    const idx = json.indexOf(needle, searchFrom);
    if (idx < 0) return '';
    let pos = idx + needle.length;
    while (pos < json.length && /\s/.test(json[pos])) pos++;
    if (pos >= json.length || json[pos] !== ':') {
      searchFrom = idx + needle.length;
      continue;
    }
    pos++;
    while (pos < json.length && /\s/.test(json[pos])) pos++;
    if (pos >= json.length || json[pos] !== '"') {
      // Non-string value (null, number, bool, object, array): do NOT grab next key/string!
      searchFrom = pos + 1;
      continue;
    }
    let out = '';
    let escaped = false;
    for (let i = pos + 1; i < json.length; i++) {
      const c = json[i];
      if (escaped) {
        out += c;
        escaped = false;
      } else if (c === '\\') {
        escaped = true;
      } else if (c === '"') {
        break;
      } else {
        out += c;
      }
    }
    return out.trim();
  }
  return '';
}

export function redactSensitiveTokens(text, extraSecrets = []) {
  if (!text || typeof text !== 'string') return '';
  let out = text
    .replace(/(https?:\/\/)([^/@\s]+)@/gi, '$1[REDACTED]@')
    .replace(/(Bearer\s+)[A-Za-z0-9._~+/-]+=*/gi, '$1[REDACTED]')
    .replace(/((?:x-api-key|x-goog-api-key|api[-_]?key)\s*[:=]\s*["']?)[A-Za-z0-9._~+/-]{4,}/gi, '$1[REDACTED]')
    .replace(/([?&](?:key|api_key|apikey|token|access_token)=)[^&\s'"}\]]+/gi, '$1[REDACTED]')
    .replace(
      /\b(sk-[A-Za-z0-9_-]{8,}|AIza[0-9A-Za-z_-]{16,}|ya29\.[0-9A-Za-z._-]{10,}|gsk_[0-9A-Za-z_-]{10,}|xai-[0-9A-Za-z_-]{10,}|hf_[0-9A-Za-z_-]{10,}|r8_[0-9A-Za-z_-]{10,})\b/g,
      '[REDACTED]',
    );
  if (Array.isArray(extraSecrets) && extraSecrets.length > 0) {
    const uniq = Array.from(
      new Set(
        extraSecrets
          .filter((s) => typeof s === 'string' && s.trim().length >= 6)
          .map((s) => s.trim()),
      ),
    ).sort((a, b) => b.length - a.length);
    for (const secret of uniq) {
      if (out.includes(secret)) {
        out = out.split(secret).join('[REDACTED]');
      }
    }
  }
  return out;
}

function extractShortError(body, extraSecrets = []) {
  if (!body || typeof body !== 'string') return '';
  const trimmed = body.trim();
  if (!trimmed) return '';
  let extracted = extractJsonStringField(trimmed, 'message');
  if (!extracted) extracted = extractJsonStringField(trimmed, 'detail');
  const clean = redactSensitiveTokens((extracted || trimmed).replace(/\s+/g, ' '), extraSecrets);
  return clean.length > 140 ? `${clean.slice(0, 140)}...` : clean;
}

function formatReason(statusCode, label, preview) {
  if (!preview) return `HTTP ${statusCode} (${label})`;
  return `HTTP ${statusCode} (${label}): ${preview}`;
}

function parseRetryAfterMs(retryAfterHeader, nowMs) {
  if (!retryAfterHeader || typeof retryAfterHeader !== 'string') return 0;
  const trimmed = retryAfterHeader.trim();
  if (!trimmed) return 0;
  if (/^\d+$/.test(trimmed)) {
    const sec = Number.parseInt(trimmed, 10);
    const ms = sec * 1000;
    return ms > 0 ? clampParsedReset(ms) : 0;
  }
  const parsedMs = Date.parse(trimmed);
  if (Number.isFinite(parsedMs)) {
    const delta = parsedMs - nowMs;
    if (delta > 0) return clampParsedReset(delta);
  }
  return 0;
}

export function parseResetDurationMs(retryAfterHeader, responseBody, nowMs = Date.now()) {
  const hdrMs = parseRetryAfterMs(retryAfterHeader, nowMs);
  if (hdrMs > 0) return hdrMs;
  if (!responseBody || typeof responseBody !== 'string' || !responseBody.trim()) return 0;

  const mHms = RELATIVE_HMS_RE.exec(responseBody);
  if (mHms) {
    const h = parseIntSafe(mHms[1]);
    const m = parseIntSafe(mHms[2]);
    const s = parseIntSafe(mHms[3]);
    const ms = (h * 3600 + m * 60 + s) * 1000;
    if (ms > 0) return clampParsedReset(ms);
  }

  const mMs = RELATIVE_MS_RE.exec(responseBody);
  if (mMs) {
    const m = parseIntSafe(mMs[1]);
    const s = parseIntSafe(mMs[2]);
    const ms = (m * 60 + s) * 1000;
    if (ms > 0) return clampParsedReset(ms);
  }

  const mS = RELATIVE_S_RE.exec(responseBody);
  if (mS) {
    const val = Number.parseFloat(mS[1]);
    if (Number.isFinite(val)) {
      const unit = mS[2].toLowerCase();
      const mult = unit.startsWith('h') ? 3_600_000 : unit.startsWith('m') ? 60_000 : 1000;
      const ms = Math.round(val * mult);
      if (ms > 0) return clampParsedReset(ms);
    }
  }

  const mUtc = UTC_CLOCK_RE.exec(responseBody);
  if (mUtc) {
    const hour = parseIntSafe(mUtc[1]);
    const min = parseIntSafe(mUtc[2]);
    const sec = parseIntSafe(mUtc[3]);
    if (hour >= 0 && hour <= 23 && min >= 0 && min <= 59 && sec >= 0 && sec <= 59) {
      const d = new Date(nowMs);
      let target = Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate(), hour, min, sec, 0);
      if (target <= nowMs) target += 86_400_000;
      return clampParsedReset(target - nowMs);
    }
  }

  const mIso = ISO_UTC_RE.exec(responseBody);
  if (mIso) {
    const parsed = Date.parse(`${mIso[1]}Z`);
    if (Number.isFinite(parsed)) {
      const delta = parsed - nowMs;
      if (delta > 0) return clampParsedReset(delta);
    }
  }

  return 0;
}

export function classifyHttpFailure(
  statusCode,
  responseBody,
  retryAfterHeader,
  configuredCooldownMs,
  nowMs = Date.now(),
  extraSecrets = [],
) {
  const baseCd = clampCooldown(configuredCooldownMs);
  const bodyLower = typeof responseBody === 'string' ? responseBody.toLowerCase() : '';
  const preview = extractShortError(responseBody, extraSecrets);

  if (statusCode === 401) {
    const cd = Math.max(baseCd, 86_400_000);
    return {
      shouldFailover: true,
      category: STATUS_AUTH_ERROR,
      cooldownMs: cd,
      shortReason: formatReason(statusCode, 'Invalid/expired API key', preview),
      statusCode,
      permanent: true,
    };
  }
  if (statusCode === 402) {
    const cd = Math.max(baseCd, 86_400_000);
    return {
      shouldFailover: true,
      category: STATUS_EXHAUSTED,
      cooldownMs: cd,
      shortReason: formatReason(statusCode, 'Credit/payment required', preview),
      statusCode,
      permanent: true,
    };
  }
  if (statusCode === 403) {
    const isQuotaOrBilling = containsAny(bodyLower, [
      'quota',
      'credit',
      'balance',
      'billing',
      'limit',
      'exhausted',
      'budget',
      'suspended',
      'used up',
      'payment',
      'resource_exhausted',
    ]);
    if (isQuotaOrBilling) {
      const resetMs = parseResetDurationMs(retryAfterHeader, responseBody, nowMs);
      if (resetMs > 0) {
        return {
          shouldFailover: true,
          category: STATUS_EXHAUSTED,
          cooldownMs: resetMs,
          shortReason: formatReason(statusCode, 'Quota/credit exhausted', preview),
          statusCode,
          permanent: false,
        };
      }
      return {
        shouldFailover: true,
        category: STATUS_EXHAUSTED,
        cooldownMs: Math.max(baseCd, 86_400_000),
        shortReason: formatReason(statusCode, 'Quota/access denied', preview),
        statusCode,
        permanent: true,
      };
    }
    return {
      shouldFailover: true,
      category: STATUS_AUTH_ERROR,
      cooldownMs: Math.max(baseCd, 86_400_000),
      shortReason: formatReason(statusCode, 'API key rejected', preview),
      statusCode,
      permanent: true,
    };
  }
  if (statusCode === 429) {
    const explicitExhaustion = containsAny(bodyLower, [
      'insufficient_quota',
      'exceeded your current quota',
      'credit',
      'balance',
      'billing',
      'spend limit',
      'budget',
      'payment',
      'used up',
      'daily limit',
      'free usage',
      'monthly limit',
      'usage limit',
      'out of credits',
      'perday',
      'per day',
      'rpd',
      'resets at',
    ]);
    const isPerMinuteBurst = containsAny(bodyLower, [
      'per minute',
      'perminute',
      'rpm',
      'tpm',
      'requests per minute',
      'tokens per minute',
      'too many requests per',
    ]);
    const quotaHint = containsAny(bodyLower, ['quota', 'resource_exhausted']);

    if (explicitExhaustion || (quotaHint && !isPerMinuteBurst)) {
      const resetMs = parseResetDurationMs(retryAfterHeader, responseBody, nowMs);
      if (resetMs > 0) {
        return {
          shouldFailover: true,
          category: STATUS_EXHAUSTED,
          cooldownMs: resetMs,
          shortReason: formatReason(statusCode, 'Quota/credit exhausted', preview),
          statusCode,
          permanent: false,
        };
      }
      return {
        shouldFailover: true,
        category: STATUS_EXHAUSTED,
        cooldownMs: Math.max(baseCd, 21_600_000),
        shortReason: formatReason(statusCode, 'Quota/credit exhausted', preview),
        statusCode,
        permanent: true,
      };
    }

    const retryMs = parseResetDurationMs(retryAfterHeader, responseBody, nowMs);
    const cd = retryMs > 0 ? Math.min(retryMs, 1_800_000) : Math.min(baseCd, 60_000);
    return {
      shouldFailover: true,
      category: STATUS_RATE_LIMITED,
      cooldownMs: cd,
      shortReason: formatReason(statusCode, 'Rate limited', preview),
      statusCode,
      permanent: false,
    };
  }
  if (
    statusCode === 500 ||
    statusCode === 502 ||
    statusCode === 503 ||
    statusCode === 504 ||
    (statusCode >= 520 && statusCode <= 529)
  ) {
    return {
      shouldFailover: true,
      category: STATUS_SERVER_ERROR,
      cooldownMs: Math.min(baseCd, 30_000),
      shortReason: formatReason(statusCode, 'Upstream server error', preview),
      statusCode,
      permanent: false,
    };
  }
  if (statusCode === 400 || statusCode === 404) {
    if (
      containsAny(bodyLower, [
        'credit balance',
        'insufficient_quota',
        'insufficient quota',
        'insufficient credits',
        'insufficient balance',
        'insufficient funds',
        'exceeded your current quota',
        'quota exceeded',
        'billing',
        'payment required',
        'spend limit',
        'spending limit',
        'account suspended',
        'out of credits',
        'no credits',
        'credits used up',
        'quota used up',
      ])
    ) {
      return {
        shouldFailover: true,
        category: STATUS_EXHAUSTED,
        cooldownMs: Math.max(baseCd, 86_400_000),
        shortReason: formatReason(statusCode, 'Credit/billing exhausted', preview),
        statusCode,
        permanent: true,
      };
    }
    if (
      containsAny(bodyLower, [
        'api_key_invalid',
        'api key not valid',
        'invalid api key',
        'invalid_api_key',
        'key expired',
        'unauthorized',
        'permission denied',
        'authentication',
      ])
    ) {
      return {
        shouldFailover: true,
        category: STATUS_AUTH_ERROR,
        cooldownMs: Math.max(baseCd, 86_400_000),
        shortReason: formatReason(statusCode, 'Invalid/expired API key', preview),
        statusCode,
        permanent: true,
      };
    }
    if (
      containsAny(bodyLower, [
        'model_not_found',
        'model not found',
        'not_found_error',
        'does not exist',
        'not supported',
        'is not found for api version',
      ])
    ) {
      return {
        shouldFailover: true,
        category: STATUS_MODEL_ERROR,
        cooldownMs: 30_000,
        shortReason: formatReason(statusCode, 'Model unavailable', preview),
        statusCode,
        permanent: false,
      };
    }
    return {
      shouldFailover: false,
      category: STATUS_CLIENT_ERROR,
      cooldownMs: 0,
      shortReason: formatReason(statusCode, 'Bad request', preview),
      statusCode,
      permanent: false,
    };
  }
  return {
    shouldFailover: false,
    category: STATUS_CLIENT_ERROR,
    cooldownMs: 0,
    shortReason: formatReason(statusCode, 'HTTP error', preview),
    statusCode,
    permanent: false,
  };
}

export function classifyNetworkFailure(err, configuredCooldownMs, extraSecrets = []) {
  const baseCd = clampCooldown(configuredCooldownMs);
  const cd = Math.min(baseCd, 30_000);
  let msg =
    err && typeof err.message === 'string' && err.message.trim()
      ? err.message.trim()
      : err && err.name
        ? err.name
        : 'Network error';
  msg = redactSensitiveTokens(msg.replace(/\s+/g, ' '), extraSecrets);
  if (msg.length > 140) msg = `${msg.slice(0, 140)}...`;
  return {
    shouldFailover: true,
    category: STATUS_NETWORK_ERROR,
    cooldownMs: cd,
    shortReason: `Network error: ${msg}`,
    statusCode: 0,
    permanent: false,
  };
}

function createEmptyState() {
  return {
    status: STATUS_HEALTHY,
    lastError: '',
    lastErrorCode: 0,
    failedAtMs: 0,
    cooldownUntilMs: 0,
    lastSuccessAtMs: 0,
    consecutiveFailures: 0,
    permanent: false,
  };
}

export class AiProfileHealth {
  constructor() {
    this.states = new Map();
    this.recentSwitches = [];
  }

  recordFailure(profileId, decision, nowMs = Date.now()) {
    if (!profileId || !String(profileId).trim() || !decision) return;
    let st = this.states.get(profileId);
    if (!st) {
      st = createEmptyState();
      this.states.set(profileId, st);
    }
    const prevConsec = st.consecutiveFailures;
    st.status = decision.category;
    st.lastError = decision.shortReason || '';
    st.lastErrorCode = decision.statusCode || 0;
    st.failedAtMs = nowMs;
    st.permanent = Boolean(decision.permanent);
    st.consecutiveFailures = prevConsec + 1;

    if (decision.permanent) {
      st.cooldownUntilMs = Number.MAX_SAFE_INTEGER;
    } else if (decision.cooldownMs > 0) {
      let effectiveCd = decision.cooldownMs;
      if (decision.category !== STATUS_EXHAUSTED && decision.category !== STATUS_AUTH_ERROR) {
        const mult = 1 << Math.min(prevConsec, 3);
        const scaled = decision.cooldownMs * mult;
        const cap = Math.max(decision.cooldownMs, 300_000);
        effectiveCd = Math.min(scaled, cap);
      }
      st.cooldownUntilMs = nowMs + effectiveCd;
    } else {
      st.cooldownUntilMs = 0;
    }
  }

  recordSuccess(profileId, nowMs = Date.now()) {
    if (!profileId || !String(profileId).trim()) return;
    let st = this.states.get(profileId);
    if (!st) {
      st = createEmptyState();
      this.states.set(profileId, st);
    }
    st.status = STATUS_HEALTHY;
    st.lastError = '';
    st.lastErrorCode = 0;
    st.cooldownUntilMs = 0;
    st.lastSuccessAtMs = nowMs;
    st.consecutiveFailures = 0;
    st.permanent = false;
  }

  clearTransientIfNotExhausted(profileId) {
    if (!profileId || !String(profileId).trim()) return;
    const st = this.states.get(profileId);
    if (
      st &&
      st.status !== STATUS_EXHAUSTED &&
      st.status !== STATUS_AUTH_ERROR &&
      st.status !== STATUS_HEALTHY &&
      !st.permanent
    ) {
      st.status = STATUS_HEALTHY;
      st.lastError = '';
      st.lastErrorCode = 0;
      st.cooldownUntilMs = 0;
      st.consecutiveFailures = 0;
      st.permanent = false;
    }
  }

  recordSwitchEvent(ev) {
    if (!ev) return;
    this.recentSwitches.unshift({
      timestampMs: ev.timestampMs ?? Date.now(),
      fromId: ev.fromId || '',
      fromName: ev.fromName || '',
      toId: ev.toId || '',
      toName: ev.toName || '',
      reason: ev.reason || '',
      modelUsed: ev.modelUsed || '',
    });
    while (this.recentSwitches.length > MAX_SWITCH_EVENTS) {
      this.recentSwitches.pop();
    }
  }

  isHardBlocked(profileId, nowMs = Date.now()) {
    if (!profileId) return false;
    const st = this.states.get(profileId);
    if (!st) return false;
    const hardCategory = st.status === STATUS_EXHAUSTED || st.status === STATUS_AUTH_ERROR;
    if (!hardCategory) return false;
    if (st.permanent) return true;
    if (st.cooldownUntilMs > 0 && nowMs < st.cooldownUntilMs) return true;
    st.status = STATUS_HEALTHY;
    st.cooldownUntilMs = 0;
    st.permanent = false;
    return false;
  }

  isInCooldown(profileId, nowMs = Date.now()) {
    if (!profileId) return false;
    const st = this.states.get(profileId);
    if (!st) return false;
    if (st.permanent) return true;
    if (st.cooldownUntilMs <= 0) return false;
    if (nowMs >= st.cooldownUntilMs) {
      st.status = STATUS_HEALTHY;
      st.cooldownUntilMs = 0;
      st.permanent = false;
      return false;
    }
    return true;
  }

  getCooldownUntilMs(profileId) {
    const st = this.states.get(profileId);
    return st ? st.cooldownUntilMs : 0;
  }

  getEarliestHardBlockResetMs(profileIds, nowMs = Date.now()) {
    if (!Array.isArray(profileIds)) return 0;
    let earliest = 0;
    for (const id of profileIds) {
      if (!this.isHardBlocked(id, nowMs)) continue;
      const st = this.states.get(id);
      if (st && !st.permanent && st.cooldownUntilMs > nowMs) {
        const rem = st.cooldownUntilMs - nowMs;
        if (earliest === 0 || rem < earliest) earliest = rem;
      }
    }
    return earliest;
  }

  getState(profileId) {
    const st = this.states.get(profileId);
    return st ? { ...st } : createEmptyState();
  }

  getRecentSwitches() {
    return this.recentSwitches.map((s) => ({ ...s }));
  }

  clearProfile(profileId) {
    if (profileId) this.states.delete(profileId);
  }

  clearAll() {
    this.states.clear();
    this.recentSwitches.length = 0;
  }

  toStatusJson(nowMs = Date.now(), activeProfileId = '') {
    const profiles = {};
    for (const [pid, st] of this.states.entries()) {
      const inCd = this.isInCooldown(pid, nowMs);
      const hardBlocked = this.isHardBlocked(pid, nowMs);
      const remainingMs = !inCd || st.permanent ? 0 : Math.max(0, st.cooldownUntilMs - nowMs);
      profiles[pid] = {
        status: inCd ? st.status : STATUS_HEALTHY,
        inCooldown: inCd,
        permanent: inCd && st.permanent,
        hardBlocked,
        cooldownRemainingMs: remainingMs,
        cooldownUntilMs: inCd && !st.permanent ? st.cooldownUntilMs : 0,
        lastError: st.lastError || '',
        lastErrorCode: st.lastErrorCode || 0,
        failedAtMs: st.failedAtMs || 0,
        lastSuccessAtMs: st.lastSuccessAtMs || 0,
        consecutiveFailures: st.consecutiveFailures || 0,
      };
    }
    return {
      ok: true,
      nowMs,
      activeProfileId: activeProfileId || '',
      profiles,
      recentSwitches: this.getRecentSwitches(),
    };
  }
}
