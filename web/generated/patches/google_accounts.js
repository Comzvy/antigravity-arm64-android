(function(){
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

/**
 * patches/google_accounts/styles.js - Native Antigravity CSS token-matched styles
 * for the Google Accounts & Auto-Switch UI, detailed quota bars, and compact banner.
 */

var GA_STYLE_ID = 'agy-google-accounts-styles';

function ensureGaStyles() {
  if (document.getElementById(GA_STYLE_ID)) return;
  var style = document.createElement('style');
  style.id = GA_STYLE_ID;
  style.textContent = [
    '.agy-ga-backdrop {',
    '  position: fixed; inset: 0; z-index: 99998;',
    '  background: rgba(0, 0, 0, 0.56);',
    '  backdrop-filter: blur(4px); -webkit-backdrop-filter: blur(4px);',
    '  display: flex; align-items: center; justify-content: center;',
    '  padding: 12px; box-sizing: border-box;',
    '}',
    '.agy-ga-modal {',
    '  width: 100%; max-width: 580px; max-height: min(calc(var(--agy-vvh, 100vh) - 20px), 740px);',
    '  background: var(--background, #101010); color: var(--foreground, #cccccc);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.25)));',
    '  border-radius: var(--radius-xl, 12px); box-shadow: 0 18px 44px rgba(0, 0, 0, 0.42);',
    '  display: flex; flex-direction: column; overflow: hidden; font-family: inherit;',
    '}',
    '.agy-ga-drag-pill {',
    '  width: 36px; height: 4px; border-radius: 999px;',
    '  background: var(--border, rgba(128,128,128,0.35)); margin: 7px auto 0 auto; display: none; flex-shrink: 0;',
    '}',
    '@media (max-width: 640px) {',
    '  .agy-ga-backdrop { align-items: flex-end; padding: 0; }',
    '  .agy-ga-modal {',
    '    max-width: 100%; max-height: calc(var(--agy-vvh, 100vh) - 10px);',
    '    border-radius: var(--radius-2xl, 16px) var(--radius-2xl, 16px) 0 0; border-bottom: none;',
    '  }',
    '  .agy-ga-drag-pill { display: block; }',
    '}',
    '.agy-ga-header {',
    '  padding: 10px 14px; border-bottom: 1px solid var(--border, rgba(128,128,128,0.18));',
    '  display: flex; align-items: center; justify-content: space-between; gap: 10px;',
    '}',
    '.agy-ga-title { font-size: var(--text-base, 14px); font-weight: 600; line-height: 1.3; margin: 0; }',
    '.agy-ga-subtitle { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); margin-top: 2px; line-height: 1.35; }',
    '.agy-ga-body {',
    '  padding: 12px 14px; overflow-y: auto; -webkit-overflow-scrolling: touch;',
    '  flex: 1; display: flex; flex-direction: column; gap: 10px;',
    '}',
    '.agy-ga-footer {',
    '  padding: 10px 14px calc(10px + env(safe-area-inset-bottom, 0px)) 14px;',
    '  border-top: 1px solid var(--border, rgba(128,128,128,0.18));',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '}',
    '.agy-ga-section {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  border-radius: var(--radius-lg, 9px); padding: 10px 12px; display: flex; flex-direction: column; gap: 8px;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '}',
    '.agy-ga-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }',
    '.agy-ga-inline-card {',
    '  width: 100%; box-sizing: border-box;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  border-radius: var(--radius-lg, 10px); padding: 12px 14px;',
    '  background: var(--card, rgba(128,128,128,0.06));',
    '  display: flex; flex-direction: column; gap: 8px;',
    '}',
    '.agy-ga-hint { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); line-height: 1.4; }',
    '.agy-ga-btn {',
    '  height: 30px; padding: 0 10px; border-radius: var(--radius-md, 7px);',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.25;',
    '  font-family: inherit; cursor: pointer; box-sizing: border-box; flex-shrink: 0;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--secondary, rgba(128,128,128,0.14)); color: var(--foreground, inherit);',
    '  display: inline-flex; align-items: center; justify-content: center; gap: 5px;',
    '  transition: all 0.14s ease; white-space: nowrap;',
    '}',
    '.agy-ga-btn:disabled { opacity: 0.48; cursor: not-allowed; }',
    '.agy-ga-btn-primary {',
    '  background: var(--primary, #007acc); color: var(--primary-foreground, #ffffff);',
    '  border-color: var(--primary, #007acc);',
    '}',
    '.agy-ga-btn-danger {',
    '  color: var(--error, #ef4444);',
    '  border-color: color-mix(in srgb, var(--error, #ef4444) 35%, transparent);',
    '}',
    '.agy-ga-btn-sm { height: 26px; padding: 0 8px; font-size: var(--text-xs, 11px); border-radius: var(--radius-sm, 6px); }',
    '.agy-ga-login-btn-full {',
    '  width: 100%; height: 36px; border-radius: var(--radius-md, 8px);',
    '  font-size: var(--text-sm, 13px); margin-top: 2px;',
    '}',
    '.agy-ga-select {',
    '  height: 28px; padding: 0 8px; border-radius: var(--radius-md, 7px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--background, transparent); color: var(--foreground, inherit);',
    '  font-size: var(--text-xs, 11.5px); font-family: inherit; outline: none;',
    '}',
    '.agy-ga-check { display: inline-flex; align-items: center; gap: 6px; font-size: var(--text-sm, 12px); font-weight: 600; cursor: pointer; }',
    '.agy-ga-list { display: flex; flex-direction: column; gap: 7px; }',
    '.agy-ga-card {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  background: var(--background, rgba(128,128,128,0.03));',
    '  border-radius: var(--radius-md, 8px); padding: 9px 10px;',
    '  display: flex; flex-direction: column; gap: 7px;',
    '}',
    '.agy-ga-card.active-acct { box-shadow: inset 3px 0 0 var(--success, #22c55e); border-color: color-mix(in srgb, var(--success, #22c55e) 35%, transparent); }',
    '.agy-ga-card.disabled-acct { opacity: 0.6; }',
    '.agy-ga-prio {',
    '  font-size: var(--text-xs, 10px); font-weight: 700; padding: 1px 5px; border-radius: 4px;',
    '  background: var(--secondary, rgba(128,128,128,0.18)); flex-shrink: 0;',
    '}',
    '.agy-ga-email { font-size: var(--text-sm, 12.5px); font-weight: 600; word-break: break-all; }',
    '.agy-ga-meta { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); }',
    '.agy-ga-pills { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }',
    '.agy-ga-pill {',
    '  font-size: var(--text-xs, 10px); font-weight: 700; padding: 2px 7px; border-radius: 999px; white-space: nowrap;',
    '}',
    '.agy-ga-pill.active { background: color-mix(in srgb, var(--success, #22c55e) 16%, transparent); color: var(--success, #22c55e); border: 1px solid color-mix(in srgb, var(--success, #22c55e) 35%, transparent); }',
    '.agy-ga-pill.ok { background: color-mix(in srgb, var(--primary, #007acc) 14%, transparent); color: var(--primary, #007acc); border: 1px solid color-mix(in srgb, var(--primary, #007acc) 32%, transparent); }',
    '.agy-ga-pill.warn { background: color-mix(in srgb, var(--warning, #f59e0b) 16%, transparent); color: var(--warning, #f59e0b); border: 1px solid color-mix(in srgb, var(--warning, #f59e0b) 35%, transparent); }',
    '.agy-ga-pill.err { background: color-mix(in srgb, var(--error, #ef4444) 16%, transparent); color: var(--error, #ef4444); border: 1px solid color-mix(in srgb, var(--error, #ef4444) 35%, transparent); }',
    '.agy-ga-pill.off { background: var(--secondary, rgba(128,128,128,0.12)); color: var(--muted-foreground, inherit); border: 1px solid var(--border, rgba(128,128,128,0.25)); }',
    '.agy-ga-quota-box {',
    '  display: flex; flex-direction: column; gap: 4px; padding: 6px 8px;',
    '  border-radius: var(--radius-sm, 6px); background: var(--card, rgba(128,128,128,0.05));',
    '  border: 1px solid var(--border, rgba(128,128,128,0.14));',
    '}',
    '.agy-ga-quota-row {',
    '  display: grid; grid-template-columns: minmax(0, 1fr) 56px 76px; align-items: center; gap: 8px;',
    '  font-size: var(--text-xs, 10.5px); line-height: 1.3;',
    '}',
    '.agy-ga-quota-name { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; color: var(--foreground, inherit); }',
    '.agy-ga-quota-bar { width: 56px; height: 5px; border-radius: 999px; background: var(--secondary, rgba(128,128,128,0.2)); overflow: hidden; }',
    '.agy-ga-quota-fill { height: 100%; border-radius: 999px; transition: width 0.2s ease; }',
    '.agy-ga-quota-fill.high { background: var(--success, #22c55e); }',
    '.agy-ga-quota-fill.mid { background: var(--warning, #f59e0b); }',
    '.agy-ga-quota-fill.low { background: var(--error, #ef4444); }',
    '.agy-ga-quota-val { font-family: var(--font-mono, monospace); font-variant-numeric: tabular-nums; font-size: 10px; color: var(--muted-foreground, #8e8e93); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; text-align: right; }',
    '.agy-ga-actions { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }',
    '.agy-ga-notice {',
    '  font-size: var(--text-xs, 11px); padding: 8px 10px; border-radius: var(--radius-md, 7px); line-height: 1.4;',
    '  background: color-mix(in srgb, var(--warning, #f59e0b) 12%, transparent);',
    '  border: 1px solid color-mix(in srgb, var(--warning, #f59e0b) 32%, transparent);',
    '}',
    '.agy-ga-status { font-size: var(--text-xs, 11px); padding: 7px 10px; border-radius: var(--radius-md, 7px); line-height: 1.35; }',
    '.agy-ga-status.ok { background: color-mix(in srgb, var(--success, #22c55e) 14%, transparent); color: var(--success, #22c55e); }',
    '.agy-ga-status.err { background: color-mix(in srgb, var(--error, #ef4444) 14%, transparent); color: var(--error, #ef4444); }',
    '.agy-ga-banner {',
    '  position: fixed; top: calc(env(safe-area-inset-top, 0px) + 10px);',
    '  left: 12px; right: 12px; margin: 0 auto; max-width: 400px;',
    '  z-index: 99997; box-sizing: border-box;',
    '  background: var(--card, #18181b); color: var(--foreground, #f4f4f5);',
    '  border: 1px solid var(--card-border, var(--primary, #007acc));',
    '  border-radius: 10px; padding: 6px 10px;',
    '  box-shadow: 0 6px 20px rgba(0, 0, 0, 0.28);',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: nowrap;',
    '}',
    '.agy-ga-banner-left {',
    '  display: flex; align-items: center; gap: 7px; min-width: 0; flex: 1;',
    '}',
    '.agy-ga-banner-dot {',
    '  width: 7px; height: 7px; border-radius: 50%; flex-shrink: 0;',
    '  background: var(--primary, #007acc);',
    '}',
    '.agy-ga-banner-text {',
    '  font-size: 12px; font-weight: 500; line-height: 1.25;',
    '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;',
    '}'
  ].join('\n');
  (document.head || document.documentElement).appendChild(style);
}

/**
 * patches/google_accounts/modal.js - Google Accounts & Auto-Switch management modal
 * with clean View-Usage-style per-model remaining quota breakdown.
 */

var MODAL_ID = 'agy-google-accounts-modal';

function closeGoogleAccountsModal() {
  modalState.isOpen = false;
  var existing = document.getElementById(MODAL_ID);
  if (existing && existing.parentNode) {
    existing.parentNode.removeChild(existing);
  }
}

function openGoogleAccountsModal() {
  ensureGaStyles();
  closeGoogleAccountsModal();
  modalState.isOpen = true;
  modalState.statusMsg = '';
  modalState.statusKind = '';

  var backdrop = document.createElement('div');
  backdrop.id = MODAL_ID;
  backdrop.className = 'agy-ga-backdrop';
  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop) closeGoogleAccountsModal();
  });

  var modal = document.createElement('div');
  modal.className = 'agy-ga-modal';

  var pill = document.createElement('div');
  pill.className = 'agy-ga-drag-pill';
  modal.appendChild(pill);

  var header = document.createElement('div');
  header.className = 'agy-ga-header';

  var titleWrap = document.createElement('div');
  var title = document.createElement('div');
  title.className = 'agy-ga-title';
  title.textContent = 'Google Accounts & Auto-Switch';
  var sub = document.createElement('div');
  sub.className = 'agy-ga-subtitle';
  sub.textContent = 'Automatically switches account when quota is exhausted.';
  titleWrap.appendChild(title);
  titleWrap.appendChild(sub);

  var closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'agy-ga-btn agy-ga-btn-sm';
  closeBtn.textContent = 'Close';
  closeBtn.addEventListener('click', closeGoogleAccountsModal);

  header.appendChild(titleWrap);
  header.appendChild(closeBtn);
  modal.appendChild(header);

  var body = document.createElement('div');
  body.className = 'agy-ga-body';
  modal.appendChild(body);

  var footer = document.createElement('div');
  footer.className = 'agy-ga-footer';
  modal.appendChild(footer);

  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);

  renderModalContent(body, footer);
  refreshLiveQuota(true);
}

function renderModalContent(body, footer) {
  if (!body || !footer) return;
  var data = fetchAccountsState();
  var accounts = Array.isArray(data.accounts) ? data.accounts : [];

  body.innerHTML = '';
  footer.innerHTML = '';

  if (modalState.statusMsg) {
    var st = document.createElement('div');
    st.className = 'agy-ga-status ' + (modalState.statusKind || 'ok');
    st.textContent = modalState.statusMsg;
    body.appendChild(st);
  }

  if (data.byokEnabled) {
    var byokNote = document.createElement('div');
    byokNote.className = 'agy-ga-notice';
    byokNote.textContent = 'BYOK API Key mode is currently enabled. Google account auto-switch is paused while using custom API keys.';
    body.appendChild(byokNote);
  }

  if (data.pendingAddAccount) {
    var pend = document.createElement('div');
    pend.className = 'agy-ga-notice';
    var pendRow = document.createElement('div');
    pendRow.className = 'agy-ga-row';
    pendRow.style.flexWrap = 'nowrap';
    var pendTxt = document.createElement('span');
    pendTxt.textContent = 'Adding new Google account...';
    var cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    cancelBtn.textContent = 'Cancel & Restore';
    cancelBtn.addEventListener('click', function () {
      callBridge('cancelAddGoogleAccount');
      closeGoogleAccountsModal();
    });
    pendRow.appendChild(pendTxt);
    pendRow.appendChild(cancelBtn);
    pend.appendChild(pendRow);
    body.appendChild(pend);
  }

  // Settings bar
  var settingsSec = document.createElement('div');
  settingsSec.className = 'agy-ga-section';

  var settingsRow = document.createElement('div');
  settingsRow.className = 'agy-ga-row';

  var checkLbl = document.createElement('label');
  checkLbl.className = 'agy-ga-check';
  var check = document.createElement('input');
  check.type = 'checkbox';
  check.checked = data.autoSwitchEnabled !== false;
  var checkTxt = document.createElement('span');
  checkTxt.textContent = 'Auto-switch on quota limit';
  checkLbl.appendChild(check);
  checkLbl.appendChild(checkTxt);

  check.addEventListener('change', function () {
    callBridge('saveGoogleAccountSettings', !!check.checked, Number(data.defaultCooldownSeconds || 1800));
    modalState.statusMsg = 'Auto-switch settings saved.';
    modalState.statusKind = 'ok';
    renderModalContent(body, footer);
  });

  settingsRow.appendChild(checkLbl);
  settingsSec.appendChild(settingsRow);
  body.appendChild(settingsSec);

  // Accounts list
  var list = document.createElement('div');
  list.className = 'agy-ga-list';

  if (accounts.length === 0) {
    var empty = document.createElement('div');
    empty.className = 'agy-ga-section agy-ga-hint';
    empty.textContent = 'No Google accounts saved yet. Sign in with a Google account or click "+ Add Google Account" below.';
    list.appendChild(empty);
  } else {
    for (var i = 0; i < accounts.length; i++) {
      list.appendChild(buildAccountCard(accounts[i], i, accounts.length, body, footer));
    }
  }
  body.appendChild(list);

  // Footer
  var footerLeft = document.createElement('div');
  footerLeft.className = 'agy-ga-actions';

  var addBtn = document.createElement('button');
  addBtn.type = 'button';
  addBtn.className = 'agy-ga-btn agy-ga-btn-primary';
  addBtn.textContent = '+ Add Account';
  addBtn.disabled = !!data.pendingAddAccount;
  addBtn.addEventListener('click', function () {
    callBridge('beginAddGoogleAccount');
    closeGoogleAccountsModal();
  });

  footerLeft.appendChild(addBtn);

  var footerRight = document.createElement('div');
  footerRight.className = 'agy-ga-hint';
  footerRight.textContent = accounts.length === 1 ? '1 account' : (accounts.length + ' accounts');

  footer.appendChild(footerLeft);
  footer.appendChild(footerRight);
}

function buildQuotaBreakdown(acct) {
  var rawModels = Array.isArray(acct.quotaModels) ? acct.quotaModels : [];
  var models = collapseModelsForDisplay(rawModels);
  if (models.length === 0) {
    var hint = document.createElement('div');
    hint.className = 'agy-ga-hint';
    hint.textContent = 'Switch to this account once to sync model quota details.';
    return hint;
  }

  var now = Date.now();
  var box = document.createElement('div');
  box.className = 'agy-ga-quota-box';
  for (var i = 0; i < models.length; i++) {
    var m = models[i];
    if (!m || !m.label) continue;
    var row = document.createElement('div');
    row.className = 'agy-ga-quota-row';

    var name = document.createElement('span');
    name.className = 'agy-ga-quota-name';
    name.textContent = formatQuotaLabel(m.label);

    var pct = typeof m.remainingPercent === 'number' ? m.remainingPercent : -1;
    var bar = document.createElement('div');
    bar.className = 'agy-ga-quota-bar';
    var fill = document.createElement('div');
    fill.className = 'agy-ga-quota-fill ' + (m.disabled ? 'low' : (pct >= 50 ? 'high' : (pct > 0 ? 'mid' : 'low')));
    fill.style.width = (m.disabled ? 0 : (pct >= 0 ? pct : 0)) + '%';
    bar.appendChild(fill);

    var remMs = (m.resetTimeMs && m.resetTimeMs > now) ? (m.resetTimeMs - now) : 0;
    var val = document.createElement('span');
    val.className = 'agy-ga-quota-val';
    if (m.disabled) {
      val.textContent = 'Unavailable';
    } else if (pct === 0 && remMs > 0) {
      val.textContent = '0% • ' + formatDurationMs(remMs);
    } else if (pct >= 0) {
      val.textContent = pct + '%';
    } else {
      val.textContent = 'Ready';
    }

    row.appendChild(name);
    row.appendChild(bar);
    row.appendChild(val);
    box.appendChild(row);
  }
  return box;
}

function buildAccountCard(acct, idx, total, body, footer) {
  var card = document.createElement('div');
  card.className = 'agy-ga-card'
    + (acct.active ? ' active-acct' : '')
    + (acct.enabled === false ? ' disabled-acct' : '');

  var top = document.createElement('div');
  top.className = 'agy-ga-row';

  var left = document.createElement('div');
  left.style.display = 'flex';
  left.style.alignItems = 'center';
  left.style.gap = '7px';
  left.style.minWidth = '0';
  left.style.flex = '1 1 200px';

  var prio = document.createElement('span');
  prio.className = 'agy-ga-prio';
  prio.textContent = '#' + (idx + 1);

  var info = document.createElement('div');
  info.style.minWidth = '0';
  var emailEl = document.createElement('div');
  emailEl.className = 'agy-ga-email';
  emailEl.textContent = acct.email || acct.displayName || acct.id;
  var metaEl = document.createElement('div');
  metaEl.className = 'agy-ga-meta';
  var parts = [];
  if (acct.planName) parts.push(acct.planName);
  if (acct.quotaSummary) parts.push(acct.quotaSummary);
  metaEl.textContent = parts.join(' • ') || 'OAuth token saved';

  info.appendChild(emailEl);
  info.appendChild(metaEl);
  left.appendChild(prio);
  left.appendChild(info);

  var pills = document.createElement('div');
  pills.className = 'agy-ga-pills';

  var pill = document.createElement('span');
  if (acct.enabled === false) {
    pill.className = 'agy-ga-pill off';
    pill.textContent = 'Disabled';
  } else if (acct.allModelsExhausted || acct.inCooldown) {
    pill.className = 'agy-ga-pill err';
    pill.textContent = 'Exhausted';
  } else if (acct.active) {
    pill.className = 'agy-ga-pill active';
    pill.textContent = 'Active';
  } else {
    pill.className = 'agy-ga-pill ok';
    pill.textContent = 'Ready';
  }
  pills.appendChild(pill);

  top.appendChild(left);
  top.appendChild(pills);
  card.appendChild(top);

  card.appendChild(buildQuotaBreakdown(acct));

  var actions = document.createElement('div');
  actions.className = 'agy-ga-actions';

  if (!acct.active) {
    var useBtn = document.createElement('button');
    useBtn.type = 'button';
    useBtn.className = 'agy-ga-btn agy-ga-btn-sm agy-ga-btn-primary';
    useBtn.textContent = 'Use Now';
    useBtn.addEventListener('click', function () {
      callBridge('switchGoogleAccount', acct.id);
      closeGoogleAccountsModal();
    });
    actions.appendChild(useBtn);
  }

  if (idx > 0) {
    var upBtn = document.createElement('button');
    upBtn.type = 'button';
    upBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    upBtn.textContent = 'Up';
    upBtn.addEventListener('click', function () {
      callBridge('moveGoogleAccountPriority', acct.id, -1);
      renderModalContent(body, footer);
    });
    actions.appendChild(upBtn);
  }

  if (idx < total - 1) {
    var dnBtn = document.createElement('button');
    dnBtn.type = 'button';
    dnBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    dnBtn.textContent = 'Down';
    dnBtn.addEventListener('click', function () {
      callBridge('moveGoogleAccountPriority', acct.id, 1);
      renderModalContent(body, footer);
    });
    actions.appendChild(dnBtn);
  }

  var toggleBtn = document.createElement('button');
  toggleBtn.type = 'button';
  toggleBtn.className = 'agy-ga-btn agy-ga-btn-sm';
  toggleBtn.textContent = acct.enabled === false ? 'Enable' : 'Disable';
  toggleBtn.addEventListener('click', function () {
    callBridge('setGoogleAccountEnabled', acct.id, acct.enabled === false);
    renderModalContent(body, footer);
  });
  actions.appendChild(toggleBtn);

  var rmBtn = document.createElement('button');
  rmBtn.type = 'button';
  rmBtn.className = 'agy-ga-btn agy-ga-btn-sm agy-ga-btn-danger';
  rmBtn.textContent = 'Remove';
  rmBtn.addEventListener('click', function () {
    callBridge('removeGoogleAccount', acct.id);
    modalState.statusMsg = 'Removed account ' + (acct.email || acct.id);
    modalState.statusKind = 'ok';
    renderModalContent(body, footer);
  });
  actions.appendChild(rmBtn);

  card.appendChild(actions);
  return card;
}

/**
 * patches/google_accounts/inject.js - Injects Google Accounts card into Settings -> Account,
 * Saved Accounts button on Login/Welcome screen, and compact floating Add/Switching banner.
 */

var GA_CARD_MARKER = 'data-agy-google-accounts-card';
var GA_LOGIN_BTN_MARKER = 'data-agy-google-accounts-login-btn';
var GA_BANNER_ID = 'agy-google-accounts-banner';
var switchingToastText = '';

function getSummaryText(data) {
  var accounts = Array.isArray(data.accounts) ? data.accounts : [];
  if (accounts.length === 0) {
    return 'Sign in with multiple Google accounts to auto-switch when Claude quota runs out.';
  }
  var active = null;
  var readyCount = 0;
  for (var i = 0; i < accounts.length; i++) {
    if (accounts[i].active) active = accounts[i];
    if (accounts[i].enabled !== false && !accounts[i].inCooldown && !accounts[i].allModelsExhausted) readyCount++;
  }
  var activeLabel = active ? (active.email || active.id) : 'None';
  var autoLabel = data.autoSwitchEnabled !== false ? 'Auto-Switch ON' : 'Auto-Switch OFF';
  return 'Active: ' + activeLabel + ' (' + readyCount + '/' + accounts.length + ' ready) • ' + autoLabel;
}

function createInlineGoogleAccountsCard() {
  ensureGaStyles();
  var data = fetchAccountsState();
  var card = document.createElement('div');
  card.className = 'agy-ga-inline-card';
  card.setAttribute(GA_CARD_MARKER, '1');

  var top = document.createElement('div');
  top.className = 'agy-ga-row';
  top.style.gap = '10px';

  var info = document.createElement('div');
  info.style.flex = '1 1 220px';
  info.style.minWidth = '0';

  var title = document.createElement('div');
  title.style.fontSize = 'var(--text-sm, 12px)';
  title.style.fontWeight = '600';
  title.textContent = 'Google Accounts (Auto-Switch)';

  var desc = document.createElement('div');
  desc.className = 'agy-ga-hint';
  desc.style.marginTop = '2px';
  desc.setAttribute('data-agy-ga-summary', '1');
  desc.textContent = getSummaryText(data);

  info.appendChild(title);
  info.appendChild(desc);

  var btnWrap = document.createElement('div');
  btnWrap.className = 'agy-ga-actions';

  var addBtn = document.createElement('button');
  addBtn.type = 'button';
  addBtn.className = 'agy-ga-btn agy-ga-btn-sm';
  addBtn.textContent = '+ Add Account';
  addBtn.addEventListener('click', function () {
    callBridge('beginAddGoogleAccount');
  });

  var manageBtn = document.createElement('button');
  manageBtn.type = 'button';
  manageBtn.className = 'agy-ga-btn agy-ga-btn-primary agy-ga-btn-sm';
  manageBtn.textContent = 'Manage';
  manageBtn.addEventListener('click', function () {
    openGoogleAccountsModal();
  });

  btnWrap.appendChild(addBtn);
  btnWrap.appendChild(manageBtn);

  top.appendChild(info);
  top.appendChild(btnWrap);
  card.appendChild(top);
  return card;
}

function findSettingsStack(el) {
  var cur = el;
  while (cur && cur !== document.body) {
    var cls = typeof cur.className === 'string' ? cur.className : '';
    if (cls.indexOf('flex-col') !== -1 && (cls.indexOf('gap-8') !== -1 || cls.indexOf('max-w-2xl') !== -1)) {
      return cur;
    }
    cur = cur.parentElement;
  }
  return null;
}

function updateFloatingBanner(data) {
  var existing = document.getElementById(GA_BANNER_ID);
  var showPending = !!(data && data.pendingAddAccount);
  var showSwitching = !!switchingToastText;

  if (!showPending && !showSwitching) {
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
    return;
  }

  ensureGaStyles();
  if (!existing) {
    existing = document.createElement('div');
    existing.id = GA_BANNER_ID;
    existing.className = 'agy-ga-banner';
    document.body.appendChild(existing);
  }
  existing.innerHTML = '';

  var left = document.createElement('div');
  left.className = 'agy-ga-banner-left';

  var dot = document.createElement('span');
  dot.className = 'agy-ga-banner-dot';

  var txt = document.createElement('span');
  txt.className = 'agy-ga-banner-text';
  txt.textContent = showSwitching ? switchingToastText : 'Adding account';

  left.appendChild(dot);
  left.appendChild(txt);
  existing.appendChild(left);

  if (showPending && !showSwitching) {
    var cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    cancelBtn.textContent = 'Cancel & Restore';
    cancelBtn.addEventListener('click', function () {
      callBridge('cancelAddGoogleAccount');
    });
    existing.appendChild(cancelBtn);
  }
}

function showSwitchingBanner(msg) {
  switchingToastText = msg || 'Switching Google account...';
  updateFloatingBanner(fetchAccountsState());
  setTimeout(function () {
    switchingToastText = '';
    updateFloatingBanner(fetchAccountsState());
  }, 4500);
}

function refreshGoogleAccountsUi() {
  try {
    var data = fetchAccountsState();
    var summaryEls = document.querySelectorAll('[data-agy-ga-summary]');
    var text = getSummaryText(data);
    for (var i = 0; i < summaryEls.length; i++) {
      summaryEls[i].textContent = text;
    }
    updateFloatingBanner(data);
    if (modalState.isOpen) {
      var modalEl = document.getElementById(MODAL_ID);
      if (modalEl) {
        var b = modalEl.querySelector('.agy-ga-body');
        var f = modalEl.querySelector('.agy-ga-footer');
        if (b && f) renderModalContent(b, f);
      }
    }
  } catch (_) {}
}

function scanAndInjectGoogleAccounts() {
  try {
    var data = fetchAccountsState();
    updateFloatingBanner(data);

    // 1. Inject inline card into Settings -> Account
    var descriptions = document.querySelectorAll('div, p, span');
    for (var i = 0; i < descriptions.length; i++) {
      var el = descriptions[i];
      if (el.children.length > 0) continue;
      var text = (el.textContent || '').trim();
      if (text === 'Manage your plan, credentials, and general preferences.') {
        var pageCol = findSettingsStack(el);
        if (pageCol && !pageCol.querySelector('[' + GA_CARD_MARKER + ']')) {
          var sectionsStack = pageCol.querySelector('.gap-8') || pageCol;
          var card = createInlineGoogleAccountsCard();
          if (sectionsStack.firstChild) {
            sectionsStack.insertBefore(card, sectionsStack.firstChild);
          } else {
            sectionsStack.appendChild(card);
          }
        }
      }
    }

    // 2. Inject "Saved Accounts (N)" button on Login / Welcome screen (hidden while pendingAddAccount)
    var savedCount = Array.isArray(data.accounts) ? data.accounts.length : 0;
    if (savedCount > 0 && !data.pendingAddAccount) {
      var buttons = document.querySelectorAll('button, a');
      for (var j = 0; j < buttons.length; j++) {
        var btn = buttons[j];
        var txt = (btn.textContent || '').trim();
        var isWelcomeGoogle = txt === 'Continue with Google';
        var isInlineSignIn = txt === 'Sign In' || txt === 'Sign in with Google';
        if ((isWelcomeGoogle || isInlineSignIn) && btn.parentElement) {
          if (!btn.parentElement.querySelector('[' + GA_LOGIN_BTN_MARKER + ']')) {
            ensureGaStyles();
            var acctBtn = document.createElement('button');
            acctBtn.type = 'button';
            acctBtn.setAttribute(GA_LOGIN_BTN_MARKER, '1');
            if (isWelcomeGoogle) {
              acctBtn.className = 'agy-ga-btn agy-ga-login-btn-full';
            } else {
              acctBtn.className = 'agy-ga-btn agy-ga-btn-sm';
              acctBtn.style.marginLeft = '8px';
            }
            acctBtn.textContent = 'Saved Accounts (' + savedCount + ')';
            acctBtn.addEventListener('click', function (ev) {
              ev.preventDefault();
              ev.stopPropagation();
              openGoogleAccountsModal();
            });
            btn.parentElement.appendChild(acctBtn);
          }
        }
      }
    }
  } catch (_) {}
}

function installGoogleAccountsMenu() {
  var scheduled = false;
  var observer = new MutationObserver(function () {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(function () {
      scheduled = false;
      scanAndInjectGoogleAccounts();
    });
  });

  function start() {
    if (!document.body) return;
    scanAndInjectGoogleAccounts();
    observer.observe(document.body, { childList: true, subtree: true });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  } else {
    start();
  }
}

installGoogleAccountsMenu();

/**
 * patches/google_accounts/public-api.js - Public window.__agGoogleAccounts facade.
 */
window.__agGoogleAccounts = {
  __installed: true,
  openModal: openGoogleAccountsModal,
  closeModal: closeGoogleAccountsModal,
  refresh: refreshGoogleAccountsUi,
  refreshLiveQuota: refreshLiveQuota,
  onUserStatus: onUserStatus,
  onQuotaSummary: onQuotaSummary,
  onTaskQuotaError: onTaskQuotaError,
  onStepQuotaError: onStepQuotaError,
  onModelQuotaBlocked: onModelQuotaBlocked
};


})();
