/**
 * patches/google_accounts/config.js - Bridge I/O, View-Usage-style quota sync,
 * Claude/Third-party shared-bucket exhaustion, step-error detection, and model fallback.
 *
 * First fragment of patches/google_accounts.js: owns the guard and shared scope.
 */
'use strict';

if (window.__APP_CONFIG__ && window.__APP_CONFIG__.isRemoteControl) {
  return;
}
if (window.__agGoogleAccounts && window.__agGoogleAccounts.__installed) {
  return;
}

var BRIDGE_LOAD_TS = Date.now();
var MODEL_QUOTA_SETTLE_MS = 2500;
var STEP_QUOTA_SETTLE_MS = 3000;
var QUOTA_DEBOUNCE_MS = 3000;
var LOCAL_RETRY_COOLDOWN_MS = 20000;
var LIVE_QUOTA_THROTTLE_MS = 10000;
var LIVE_QUOTA_INTERVAL_MS = 60000;
var PENDING_RESUME_KEY = 'agy_ga_pending_resume_v1';
var POST_SWITCH_RETRY_KEY = 'agy_ga_post_switch_retry_v1';
var SEEN_ERRORS_KEY = 'agy_ga_seen_errors_v1';

var lastQuotaReportAt = 0;
var lastQuotaKey = '';
var lastMetaKey = '';
var handledTaskErrorKeys = {};
var lastLocalRetryByCascade = {};
var latestStore = null;
var latestAgentService = null;
var liveQuotaInFlight = false;
var lastLiveQuotaFetchAt = 0;
var liveQuotaListenersInstalled = false;
var latestClientModels = [];
var latestQuotaBuckets = [];
var latestUserMeta = { email: '', name: '', plan: '' };
var modalState = {
  isOpen: false,
  statusMsg: '',
  statusKind: ''
};

function getBridgeToken() {
  return window.__AG_NATIVE_BRIDGE_TOKEN__ || '';
}

function callBridge(method) {
  try {
    var a = window.Android;
    if (!a || typeof a[method] !== 'function') return null;
    var args = [getBridgeToken()];
    for (var i = 1; i < arguments.length; i++) {
      args.push(arguments[i]);
    }
    return a[method].apply(a, args);
  } catch (_) {
    return null;
  }
}

function parseJsonSafe(raw, fallback) {
  if (!raw || typeof raw !== 'string') return fallback;
  try {
    return JSON.parse(raw);
  } catch (_) {
    return fallback;
  }
}

function readStorageJson(key) {
  try {
    var raw = window.localStorage.getItem(key);
    return raw ? JSON.parse(raw) : null;
  } catch (_) {
    return null;
  }
}

function writeStorageJson(key, obj) {
  try {
    if (obj === null || obj === undefined) {
      window.localStorage.removeItem(key);
    } else {
      window.localStorage.setItem(key, JSON.stringify(obj));
    }
  } catch (_) {}
}

function hasSeenErrorId(errorId) {
  if (!errorId) return false;
  var arr = readStorageJson(SEEN_ERRORS_KEY);
  return Array.isArray(arr) && arr.indexOf(errorId) !== -1;
}

function markErrorIdSeen(errorId) {
  if (!errorId) return;
  var arr = readStorageJson(SEEN_ERRORS_KEY);
  if (!Array.isArray(arr)) arr = [];
  if (arr.indexOf(errorId) === -1) {
    arr.push(errorId);
    if (arr.length > 50) arr = arr.slice(arr.length - 50);
    writeStorageJson(SEEN_ERRORS_KEY, arr);
  }
}

function fetchAccountsState() {
  var raw = callBridge('getGoogleAccounts');
  var parsed = parseJsonSafe(raw, null);
  if (!parsed || typeof parsed !== 'object') {
    return {
      ok: false,
      hasDiskToken: false,
      byokEnabled: false,
      autoSwitchEnabled: true,
      defaultCooldownSeconds: 1800,
      activeAccountId: '',
      pendingAddAccount: false,
      accounts: [],
      recentSwitches: []
    };
  }
  return parsed;
}

function formatDurationMs(ms) {
  if (!ms || ms <= 0) return 'now';
  var totalMin = Math.max(1, Math.ceil(ms / 60000));
  var d = Math.floor(totalMin / 1440);
  var h = Math.floor((totalMin % 1440) / 60);
  var m = totalMin % 60;
  if (d > 0) return h > 0 ? (d + 'd ' + h + 'h') : (d + 'd');
  if (h > 0) return m > 0 ? (h + 'h ' + m + 'm') : (h + 'h');
  return m + 'm';
}

function detectModelFamily(label) {
  var s = String(label || '').toLowerCase();
  if (s.indexOf('claude') !== -1) return 'claude';
  if (s.indexOf('gemini') !== -1) return 'gemini';
  return 'other';
}

function stripThinkingEffort(label) {
  var s = String(label || '').trim();
  if (!s) return '';
  if (/^orchestrator\s*\(/i.test(s)) return 'Orchestrator';
  return s.replace(/\s*\((?:xhigh|high|medium|low|thinking|minimal|fast|default)\)\s*$/i, '').trim();
}

function isThirdPartyOrClaude(label, text) {
  var s = (String(label || '') + ' ' + String(text || '')).toLowerCase();
  return s.indexOf('claude') !== -1
    || s.indexOf('third-party') !== -1
    || s.indexOf('third_party') !== -1;
}

function isQuotaErrorText(text, errorCode) {
  if (errorCode === 429 || errorCode === 8) return true;
  var s = String(text || '');
  return /third[- ]?party\s+quota|quota\s+(?:reached|exceeded|exhausted|limit)|resource_exhausted|quota_exhausted|rate_limit_exceeded/i.test(s);
}

function parseProtoTimestampMs(ts) {
  if (!ts) return 0;
  if (typeof ts === 'number') {
    return ts < 10000000000 ? Math.floor(ts * 1000) : Math.floor(ts);
  }
  if (typeof ts === 'string') {
    var trimmed = ts.trim();
    if (!trimmed) return 0;
    if (/^\d+$/.test(trimmed)) {
      var n = Number(trimmed);
      return n < 10000000000 ? n * 1000 : n;
    }
    var ms = Date.parse(trimmed);
    return isFinite(ms) ? ms : 0;
  }
  if (typeof ts === 'object' && typeof ts.seconds !== 'undefined') {
    var sec = Number(ts.seconds);
    if (isFinite(sec) && sec > 0) {
      return Math.floor(sec * 1000);
    }
  }
  return 0;
}

function formatProtoTimestampStr(ts) {
  if (!ts) return '';
  if (typeof ts === 'string') return ts;
  var ms = parseProtoTimestampMs(ts);
  return ms > 0 ? String(Math.floor(ms / 1000)) : '';
}

function extractClientModels(userStatus) {
  var out = [];
  try {
    var configs = userStatus && userStatus.cascadeModelConfigData && userStatus.cascadeModelConfigData.clientModelConfigs;
    if (!Array.isArray(configs)) return out;
    for (var i = 0; i < configs.length; i++) {
      var c = configs[i];
      if (!c || !c.label) continue;
      var q = c.quotaInfo || {};
      var frac = typeof q.remainingFraction === 'number' ? q.remainingFraction : -1;
      var pct = frac >= 0 ? Math.max(0, Math.min(100, Math.round(frac * 100))) : -1;
      var resetMs = parseProtoTimestampMs(q.resetTime);
      var choice = c.modelOrAlias && c.modelOrAlias.choice;
      var modelVal = (choice && choice.case === 'model') ? choice.value : undefined;
      out.push({
        label: String(c.label).trim(),
        modelValue: modelVal,
        family: detectModelFamily(c.label),
        remainingFraction: frac,
        remainingPercent: pct,
        resetTimeMs: resetMs,
        disabled: !!c.disabled
      });
    }
  } catch (_) {}
  return out;
}

function formatQuotaLabel(label) {
  var s = String(label || '').trim();
  if (!s) return '';
  s = s.replace(/\bGemini\s+Models\b/gi, 'Gemini');
  s = s.replace(/\bClaude\s+and\s+GPT\s+models?\b/gi, 'Claude & GPT');
  s = s.replace(/\bWeekly\s+Limit(?:\s+Remaining)?\b/gi, 'Weekly');
  s = s.replace(/\b(?:Five|5)\s+Hour\s+Limit(?:\s+Remaining)?\b/gi, '5-Hour');
  s = s.replace(/\b5h\s+limit\b/gi, '5-Hour');
  s = s.replace(/\bDaily\s+Limit(?:\s+Remaining)?\b/gi, 'Daily');
  return s.replace(/\s+/g, ' ').trim();
}

function isClaudeOrGptModel(m) {
  if (!m) return false;
  if (m.family === 'claude') return true;
  var s = String(m.label || '').toLowerCase();
  return s.indexOf('claude') !== -1 || /\bgpt\b/.test(s);
}

function buildClaudeGptRow(models) {
  var minPct = -1;
  var earliestReset = 0;
  var allDisabled = true;
  var count = 0;
  for (var i = 0; i < models.length; i++) {
    var m = models[i];
    if (!isClaudeOrGptModel(m)) continue;
    count++;
    if (!m.disabled) allDisabled = false;
    if (m.remainingPercent >= 0 && (minPct < 0 || m.remainingPercent < minPct)) {
      minPct = m.remainingPercent;
    }
    if (m.resetTimeMs > 0 && (earliestReset <= 0 || m.resetTimeMs < earliestReset)) {
      earliestReset = m.resetTimeMs;
    }
  }
  if (count === 0) return null;
  return {
    label: 'Claude & GPT',
    family: 'claude',
    remainingPercent: minPct,
    resetTimeMs: earliestReset,
    disabled: allDisabled
  };
}

function collapseModelsForDisplay(models) {
  if (!Array.isArray(models) || models.length === 0) return [];
  var alreadyBucketed = false;
  for (var a = 0; a < models.length; a++) {
    var lbl = String((models[a] && models[a].label) || '').toLowerCase();
    if (lbl.indexOf('claude and gpt') !== -1 || lbl.indexOf('claude & gpt') !== -1 || lbl.indexOf(' • ') !== -1) {
      alreadyBucketed = true;
      break;
    }
  }
  if (alreadyBucketed) {
    return models.slice();
  }

  var byBase = {};
  var order = [];
  var claudeGptModels = [];
  for (var i = 0; i < models.length; i++) {
    var m = models[i];
    if (!m || !m.label) continue;
    if (isClaudeOrGptModel(m)) {
      claudeGptModels.push(m);
      continue;
    }
    var base = stripThinkingEffort(m.label) || m.label;
    var key = base.toLowerCase();
    if (!byBase[key]) {
      byBase[key] = {
        label: base,
        family: m.family || detectModelFamily(base),
        remainingPercent: m.remainingPercent,
        resetTimeMs: m.resetTimeMs || 0,
        disabled: !!m.disabled
      };
      order.push(key);
    } else {
      var cur = byBase[key];
      if (m.remainingPercent >= 0 && (cur.remainingPercent < 0 || m.remainingPercent < cur.remainingPercent)) {
        cur.remainingPercent = m.remainingPercent;
      }
      if (m.resetTimeMs > 0 && (cur.resetTimeMs <= 0 || m.resetTimeMs < cur.resetTimeMs)) {
        cur.resetTimeMs = m.resetTimeMs;
      }
      cur.disabled = cur.disabled && !!m.disabled;
    }
  }
  var out = order.map(function (k) { return byBase[k]; });
  var cgRow = buildClaudeGptRow(claudeGptModels);
  if (cgRow) out.push(cgRow);
  return out;
}

function extractQuotaBuckets(groups) {
  var out = [];
  if (!Array.isArray(groups)) return out;
  for (var i = 0; i < groups.length; i++) {
    var g = groups[i];
    if (!g) continue;
    var gName = String(g.displayName || '').trim();
    var buckets = g.buckets;
    if (Array.isArray(buckets) && buckets.length > 0) {
      for (var j = 0; j < buckets.length; j++) {
        var b = buckets[j];
        if (!b) continue;
        var bName = String(b.displayName || '').trim();
        if (!gName && !bName) continue;
        var label;
        if (gName && bName) {
          label = bName.toLowerCase().indexOf(gName.toLowerCase()) !== -1
            ? bName
            : (gName + ' • ' + bName);
        } else {
          label = gName || bName;
        }
        var frac = (b.remaining && b.remaining.case === 'remainingFraction' && typeof b.remaining.value === 'number')
          ? b.remaining.value : -1;
        var pct = frac >= 0 ? Math.max(0, Math.min(100, Math.round(frac * 100))) : -1;
        var resetMs = parseProtoTimestampMs(b.resetTime);
        out.push({
          label: formatQuotaLabel(label),
          family: detectModelFamily(gName + ' ' + bName),
          remainingPercent: pct,
          resetTimeMs: resetMs,
          disabled: !!b.disabled
        });
      }
    } else if (gName) {
      out.push({
        label: formatQuotaLabel(gName),
        family: detectModelFamily(gName),
        remainingPercent: -1,
        resetTimeMs: 0,
        disabled: false
      });
    }
  }
  return out;
}

function isClientModelAvailable(m, nowMs) {
  if (!m || m.disabled) return false;
  if (m.remainingPercent > 0) return true;
  if (m.remainingPercent === 0 && m.resetTimeMs > 0 && m.resetTimeMs <= nowMs) return true;
  return m.remainingPercent < 0;
}

function hasRemainingClaudeModel(models, nowMs) {
  if (!Array.isArray(models) || models.length === 0) return false;
  for (var i = 0; i < models.length; i++) {
    var m = models[i];
    if (m && m.family === 'claude' && isClientModelAvailable(m, nowMs) && m.remainingPercent > 0) {
      return true;
    }
  }
  return false;
}

function markLocalModelExhausted(modelLabel, reason, nowMs) {
  var zeroClaude = isThirdPartyOrClaude(modelLabel, reason);
  var baseTarget = stripThinkingEffort(modelLabel).toLowerCase();

  function applyTo(list) {
    if (!Array.isArray(list)) return;
    for (var i = 0; i < list.length; i++) {
      var m = list[i];
      if (!m || !m.label) continue;
      if (zeroClaude) {
        if (m.family === 'claude') {
          m.remainingFraction = 0;
          m.remainingPercent = 0;
          if (!m.resetTimeMs || m.resetTimeMs <= nowMs) m.resetTimeMs = nowMs + 1800000;
        }
      } else if (baseTarget) {
        var baseLbl = stripThinkingEffort(m.label).toLowerCase();
        if (baseLbl === baseTarget || baseLbl.indexOf(baseTarget) !== -1 || baseTarget.indexOf(baseLbl) !== -1) {
          m.remainingFraction = 0;
          m.remainingPercent = 0;
          if (!m.resetTimeMs || m.resetTimeMs <= nowMs) m.resetTimeMs = nowMs + 1800000;
        }
      }
    }
  }
  applyTo(latestClientModels);
  applyTo(latestQuotaBuckets);
}

function pickBestModel(models, preferredLabel, preferredValue, excludeLabel, reason, nowMs) {
  if (!Array.isArray(models) || models.length === 0) return null;
  var prefLbl = String(preferredLabel || '').trim().toLowerCase();
  var exclBase = stripThinkingEffort(excludeLabel).toLowerCase();
  var exclClaude = !!excludeLabel && isThirdPartyOrClaude(excludeLabel, reason);

  var candidates = [];
  for (var i = 0; i < models.length; i++) {
    var m = models[i];
    if (!m || m.modelValue === undefined || !isClientModelAvailable(m, nowMs)) continue;
    if (exclClaude && m.family === 'claude') continue;
    var mBase = stripThinkingEffort(m.label).toLowerCase();
    if (exclBase && (mBase === exclBase || mBase.indexOf(exclBase) !== -1)) continue;
    candidates.push(m);
  }
  if (candidates.length === 0) return null;

  // 1. Exact same model (preferredValue or preferredLabel)
  for (var j = 0; j < candidates.length; j++) {
    var c = candidates[j];
    if (preferredValue !== undefined && c.modelValue === preferredValue) return c;
    if (prefLbl && c.label.toLowerCase() === prefLbl) return c;
  }

  // 2. Same family, highest remaining quota
  var prefFamily = detectModelFamily(preferredLabel);
  var bestSameFam = null;
  for (var k = 0; k < candidates.length; k++) {
    var s = candidates[k];
    if (s.family === prefFamily) {
      if (!bestSameFam || s.remainingPercent > bestSameFam.remainingPercent) {
        bestSameFam = s;
      }
    }
  }
  if (bestSameFam) return bestSameFam;

  // 3. Any available model (prefer Claude if available, else highest remaining %)
  var bestAny = null;
  for (var n = 0; n < candidates.length; n++) {
    var a = candidates[n];
    var scoreA = (a.family === 'claude' ? 1000 : 0) + (a.remainingPercent >= 0 ? a.remainingPercent : 50);
    var scoreB = bestAny ? ((bestAny.family === 'claude' ? 1000 : 0) + (bestAny.remainingPercent >= 0 ? bestAny.remainingPercent : 50)) : -1;
    if (!bestAny || scoreA > scoreB) {
      bestAny = a;
    }
  }
  return bestAny;
}

function selectModelInStore(store, cascadeId, modelValue) {
  if (!store || typeof store.dispatch !== 'function' || modelValue === undefined) {
    return false;
  }
  try {
    var payload = cascadeId
      ? { conversationId: cascadeId, model: modelValue }
      : { model: modelValue };
    store.dispatch({ type: 'modelSelection/modelPicked', payload: payload });
    return true;
  } catch (_) {
    return false;
  }
}

function summarizeUserQuota(displayModels) {
  try {
    if (!Array.isArray(displayModels) || displayModels.length === 0) return '';
    var exhausted = 0;
    var ready = 0;
    for (var i = 0; i < displayModels.length; i++) {
      var m = displayModels[i];
      if (!m) continue;
      if (m.disabled || m.remainingPercent === 0) {
        exhausted++;
      } else if (m.remainingPercent > 0) {
        ready++;
      }
    }
    var total = ready + exhausted;
    if (total === 0) return '';
    if (ready === 0) return 'All models exhausted';
    return ready + '/' + total + ' available';
  } catch (_) {
    return '';
  }
}

function syncDetailsToBridge() {
  var displayModels = latestQuotaBuckets.length > 0
    ? latestQuotaBuckets.slice()
    : collapseModelsForDisplay(latestClientModels);
  if (latestQuotaBuckets.length > 0 && latestClientModels.length > 0) {
    var hasCg = displayModels.some(isClaudeOrGptModel);
    if (!hasCg) {
      var cgRow = buildClaudeGptRow(latestClientModels);
      if (cgRow) displayModels.push(cgRow);
    }
  }
  if (displayModels.length === 0 && !latestUserMeta.email) return;

  var quotaSummary = summarizeUserQuota(displayModels);
  var modelsJson = JSON.stringify(displayModels.map(function (m) {
    return {
      label: m.label,
      family: m.family,
      remainingPercent: m.remainingPercent,
      resetTimeMs: m.resetTimeMs || 0,
      disabled: !!m.disabled
    };
  }));
  var key = [latestUserMeta.email, latestUserMeta.name, latestUserMeta.plan, quotaSummary, modelsJson].join('|');
  if (!key || key === lastMetaKey) return;
  lastMetaKey = key;

  if (window.Android && typeof window.Android.syncGoogleAccountQuotaDetails === 'function') {
    callBridge('syncGoogleAccountQuotaDetails',
      latestUserMeta.email, latestUserMeta.name, latestUserMeta.plan, quotaSummary, modelsJson);
  } else {
    callBridge('syncGoogleAccountMetadata',
      latestUserMeta.email, latestUserMeta.name, latestUserMeta.plan, quotaSummary);
  }
}

function onQuotaSummary(resp) {
  if (!resp || !Array.isArray(resp.groups)) return;
  var buckets = extractQuotaBuckets(resp.groups);
  if (buckets.length > 0) {
    latestQuotaBuckets = buckets;
    setTimeout(function () {
      try {
        syncDetailsToBridge();
        if (typeof refreshGoogleAccountsUi === 'function') {
          refreshGoogleAccountsUi();
        }
      } catch (_) {}
    }, 0);
  }
}

function refreshLiveQuota(forceRefresh) {
  if (!latestAgentService || typeof latestAgentService.retrieveUserQuotaSummary !== 'function') {
    return;
  }
  if (liveQuotaInFlight) {
    return;
  }
  var now = Date.now();
  if (!forceRefresh && (now - lastLiveQuotaFetchAt) < LIVE_QUOTA_THROTTLE_MS) {
    return;
  }
  liveQuotaInFlight = true;
  lastLiveQuotaFetchAt = now;
  try {
    Promise.resolve(latestAgentService.retrieveUserQuotaSummary({ forceRefresh: !!forceRefresh }))
      .then(function (res) {
        liveQuotaInFlight = false;
        if (res && res.response) {
          onQuotaSummary(res.response);
        }
      })
      .catch(function () {
        liveQuotaInFlight = false;
      });
  } catch (_) {
    liveQuotaInFlight = false;
  }
}

function ensureLiveQuotaListeners() {
  if (liveQuotaListenersInstalled) return;
  liveQuotaListenersInstalled = true;
  try {
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', function () {
        if (document.visibilityState === 'visible') {
          refreshLiveQuota(false);
        }
      });
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('agy:host-resume', function () {
        refreshLiveQuota(false);
      });
      setInterval(function () {
        if (typeof document === 'undefined' || !document.hidden) {
          refreshLiveQuota(false);
        }
      }, LIVE_QUOTA_INTERVAL_MS);
    }
  } catch (_) {}
}

function onUserStatus(userStatus, store, agentService) {
  if (store && typeof store.dispatch === 'function') {
    latestStore = store;
  }
  if (agentService && typeof agentService.retrieveUserQuotaSummary === 'function') {
    latestAgentService = agentService;
    ensureLiveQuotaListeners();
  }
  if (!userStatus || typeof userStatus !== 'object') return;
  setTimeout(function () {
    try {
      var now = Date.now();
      var models = extractClientModels(userStatus);
      if (models.length > 0) {
        latestClientModels = models;
      }
      latestUserMeta = {
        email: (userStatus.email || '').trim(),
        name: (userStatus.name || userStatus.displayName || '').trim(),
        plan: (userStatus.userTier && (userStatus.userTier.description || userStatus.userTier.name)) || ''
      };
      syncDetailsToBridge();
      refreshLiveQuota(false);

      // If we just auto-switched accounts during an active task, pick same model (or any available)
      var pendingResume = readStorageJson(PENDING_RESUME_KEY);
      if (pendingResume && (now - (pendingResume.createdAt || 0)) < 120000 && models.length > 0) {
        writeStorageJson(PENDING_RESUME_KEY, null);
        var picked = pickBestModel(
          models,
          pendingResume.modelLabel || '',
          pendingResume.modelValue,
          '',
          '',
          now
        );
        if (picked && latestStore) {
          selectModelInStore(latestStore, pendingResume.cascadeId || '', picked.modelValue);
          if (pendingResume.cascadeId) {
            writeStorageJson(POST_SWITCH_RETRY_KEY, {
              cascadeId: pendingResume.cascadeId,
              createdAt: now
            });
          }
          if (typeof showSwitchingBanner === 'function') {
            showSwitchingBanner('Switched account • Model: ' + picked.label);
          }
        }
      }

      if (typeof refreshGoogleAccountsUi === 'function') {
        refreshGoogleAccountsUi();
      }
    } catch (_) {}
  }, 0);
}

function handleQuotaTrigger(opts) {
  var now = Date.now();
  var cascadeId = opts.cascadeId || '';
  var modelLabel = opts.modelLabel || '';
  var modelValue = opts.modelValue;
  var resetTs = formatProtoTimestampStr(opts.resetTimestamp || '');
  var reasonText = opts.reason || 'Quota exhausted';

  if (opts.userStatus) {
    var parsedModels = extractClientModels(opts.userStatus);
    if (parsedModels.length > 0) {
      latestClientModels = parsedModels;
    }
  }

  // Single-shot retry right after account switch + model selection
  var postRetry = readStorageJson(POST_SWITCH_RETRY_KEY);
  if (postRetry && (!cascadeId || postRetry.cascadeId === cascadeId) && (now - (postRetry.createdAt || 0)) < 30000) {
    writeStorageJson(POST_SWITCH_RETRY_KEY, null);
    if (typeof opts.retry === 'function') {
      opts.retry();
      return;
    }
  }

  markLocalModelExhausted(modelLabel, reasonText, now);
  syncDetailsToBridge();

  var claudeStillHas = hasRemainingClaudeModel(latestClientModels, now)
    && !isThirdPartyOrClaude(modelLabel, reasonText);

  // 1. If Claude quota is still available on this account, stay on account and switch model
  if (claudeStillHas) {
    var sameAcctPick = pickBestModel(latestClientModels, modelLabel, modelValue, modelLabel, reasonText, now);
    if (sameAcctPick && latestStore) {
      selectModelInStore(latestStore, cascadeId, sameAcctPick.modelValue);
      if (typeof showSwitchingBanner === 'function') {
        showSwitchingBanner('Limit reached — switched to ' + sameAcctPick.label);
      }
      var lastR = lastLocalRetryByCascade[cascadeId || '_'] || 0;
      if (typeof opts.retry === 'function' && (now - lastR) >= LOCAL_RETRY_COOLDOWN_MS) {
        lastLocalRetryByCascade[cascadeId || '_'] = now;
        setTimeout(function () {
          try { opts.retry(); } catch (_) {}
        }, 150);
      }
    }
    refreshLiveQuota(true);
    return;
  }

  // 2. Claude / third-party quota exhausted: attempt account auto-switch
  if (cascadeId) {
    writeStorageJson(PENDING_RESUME_KEY, {
      cascadeId: cascadeId,
      modelLabel: modelLabel,
      modelValue: modelValue,
      createdAt: now
    });
  }

  var reportLabel = isThirdPartyOrClaude(modelLabel, reasonText) && !modelLabel ? 'Claude' : modelLabel;
  var raw = callBridge('reportGoogleQuotaExhausted',
    String(reportLabel || ''),
    String(resetTs || ''),
    String(reasonText));
  var res = parseJsonSafe(raw, null);
  if (res && res.switched) {
    if (typeof showSwitchingBanner === 'function') {
      showSwitchingBanner('Quota exhausted — switching account...');
    }
    return;
  }

  // 3. No backup account switched: clear pending resume and fall back to any available model on current account
  writeStorageJson(PENDING_RESUME_KEY, null);
  var fallbackPick = pickBestModel(latestClientModels, modelLabel, modelValue, modelLabel, reasonText, now);
  if (fallbackPick && latestStore) {
    selectModelInStore(latestStore, cascadeId, fallbackPick.modelValue);
    if (typeof showSwitchingBanner === 'function') {
      showSwitchingBanner('Switched model to ' + fallbackPick.label);
    }
    var lastR2 = lastLocalRetryByCascade[cascadeId || '_'] || 0;
    if (typeof opts.retry === 'function' && (now - lastR2) >= LOCAL_RETRY_COOLDOWN_MS) {
      lastLocalRetryByCascade[cascadeId || '_'] = now;
      setTimeout(function () {
        try { opts.retry(); } catch (_) {}
      }, 150);
    }
  }
    if (typeof refreshGoogleAccountsUi === 'function') {
    refreshGoogleAccountsUi();
  }
  refreshLiveQuota(true);
}

function onTaskQuotaError(info) {
  if (!info || typeof info !== 'object') return;
  var taskKey = String(info.cascadeId || '') + ':' + String(info.stepIndex !== undefined ? info.stepIndex : '');
  if (taskKey !== ':' && handledTaskErrorKeys[taskKey]) {
    return;
  }
  handledTaskErrorKeys[taskKey] = true;

  setTimeout(function () {
    try {
      handleQuotaTrigger({
        cascadeId: info.cascadeId || '',
        modelLabel: info.modelLabel || '',
        modelValue: info.modelValue,
        resetTimestamp: info.resetTimestamp || '',
        userStatus: info.userStatus,
        reason: (info.kind || 'quota_exhausted') + ' ' + (info.errorText || ''),
        retry: info.retry
      });
    } catch (_) {}
  }, 0);
}

function onStepQuotaError(info) {
  if (!info || typeof info !== 'object') return;
  var combined = String(info.message || '') + ' ' + String(info.details || '');
  if (!isQuotaErrorText(combined, info.errorCode)) {
    return;
  }
  var errId = String(info.errorId || '').trim();
  if (errId && hasSeenErrorId(errId)) {
    return;
  }

  var now = Date.now();
  var stepMs = parseProtoTimestampMs(info.stepTime);
  if (stepMs > 0) {
    if ((now - stepMs) > 30000) {
      if (errId) markErrorIdSeen(errId);
      return;
    }
  } else if ((now - BRIDGE_LOAD_TS) < STEP_QUOTA_SETTLE_MS) {
    if (errId) markErrorIdSeen(errId);
    return;
  }

  if (errId) markErrorIdSeen(errId);

  setTimeout(function () {
    try {
      var key = 'step|' + combined.slice(0, 60);
      var tNow = Date.now();
      if ((tNow - lastQuotaReportAt) < QUOTA_DEBOUNCE_MS && key === lastQuotaKey) {
        return;
      }
      lastQuotaReportAt = tNow;
      lastQuotaKey = key;
      handleQuotaTrigger({
        cascadeId: '',
        modelLabel: isThirdPartyOrClaude('', combined) ? 'Claude' : '',
        resetTimestamp: '',
        userStatus: info.userStatus,
        reason: combined.slice(0, 140)
      });
    } catch (_) {}
  }, 0);
}

function onModelQuotaBlocked(info) {
  if (!info || typeof info !== 'object') return;
  if (Date.now() - BRIDGE_LOAD_TS < MODEL_QUOTA_SETTLE_MS) {
    return;
  }
  var now = Date.now();
  if (hasRemainingClaudeModel(latestClientModels, now)) {
    return;
  }

  var modelLabel = info.modelLabel || '';
  var code = info.code || 'MODEL_QUOTA_LIMIT_EXCEEDED';
  var key = String(modelLabel) + '|' + String(code);
  if (now - lastQuotaReportAt < QUOTA_DEBOUNCE_MS && key === lastQuotaKey) {
    return;
  }
  lastQuotaReportAt = now;
  lastQuotaKey = key;

  var resetTs = formatProtoTimestampStr(info.resetTime || '');
  setTimeout(function () {
    try {
      if (hasRemainingClaudeModel(latestClientModels, Date.now())) {
        return;
      }
      var raw = callBridge('reportGoogleQuotaExhausted',
        String(modelLabel),
        String(resetTs),
        'Model blocked: ' + String(code));
      var res = parseJsonSafe(raw, null);
      if (res && res.switched && typeof showSwitchingBanner === 'function') {
        showSwitchingBanner('Quota exhausted — switching account...');
      }
      if (typeof refreshGoogleAccountsUi === 'function') {
        refreshGoogleAccountsUi();
      }
    } catch (_) {}
  }, 0);
}
