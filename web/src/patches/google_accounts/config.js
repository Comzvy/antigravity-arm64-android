/**
 * patches/google_accounts/config.js - Bridge I/O and View-Usage-style quota sync.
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

var LIVE_QUOTA_THROTTLE_MS = 10000;
var LIVE_QUOTA_INTERVAL_MS = 60000;

var lastMetaKey = '';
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

function fetchAccountsState() {
  var raw = callBridge('getGoogleAccounts');
  var parsed = parseJsonSafe(raw, null);
  if (!parsed || typeof parsed !== 'object') {
    return {
      ok: false,
      hasDiskToken: false,
      byokEnabled: false,
      autoSwitchEnabled: false,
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

function onUserStatus(userStatus, _store, agentService) {
  if (agentService && typeof agentService.retrieveUserQuotaSummary === 'function') {
    latestAgentService = agentService;
    ensureLiveQuotaListeners();
  }
  if (!userStatus || typeof userStatus !== 'object') return;
  setTimeout(function () {
    try {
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

      if (typeof refreshGoogleAccountsUi === 'function') {
        refreshGoogleAccountsUi();
      }
    } catch (_) {}
  }, 0);
}
