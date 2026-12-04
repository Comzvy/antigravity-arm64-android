(function(){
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
var latestRefreshUserStatus = null;
var latestHelpers = null;
var quotaGeneration = 0;
var liveQuotaInFlight = false;
var liveQuotaInFlightGen = -1;
var lastLiveQuotaFetchAt = 0;
var suppressPassiveQuotaUntilMs = 0;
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
      var choice = c.modelOrAlias && c.modelOrAlias.choice;
      var modelVal = (choice && choice.case === 'model') ? choice.value : undefined;
      if ((typeof modelVal === 'number' && modelVal >= 2500 && modelVal <= 2650) || c.tagTitle === 'API Key') {
        continue;
      }
      var q = c.quotaInfo || {};
      var frac = typeof q.remainingFraction === 'number' ? q.remainingFraction : -1;
      var pct = frac >= 0 ? Math.max(0, Math.min(100, Math.round(frac * 100))) : -1;
      var resetMs = parseProtoTimestampMs(q.resetTime);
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

function isBucketedQuotaList(models) {
  if (!Array.isArray(models) || models.length === 0) return false;
  for (var i = 0; i < models.length; i++) {
    var lbl = String((models[i] && models[i].label) || '');
    if (lbl.indexOf(' • ') !== -1 || /\b(?:weekly|5-hour|5h)\b/i.test(lbl)) {
      return true;
    }
  }
  return false;
}

function getActiveAccountFromBridge() {
  try {
    var data = fetchAccountsState();
    var accounts = Array.isArray(data.accounts) ? data.accounts : [];
    for (var i = 0; i < accounts.length; i++) {
      if (accounts[i] && accounts[i].active) {
        return accounts[i];
      }
    }
  } catch (_) {}
  return null;
}

function syncDetailsToBridge() {
  var active = getActiveAccountFromBridge();
  var activeEmail = (active && active.email) ? String(active.email).trim() : '';
  var metaEmail = (latestUserMeta.email || '').trim();
  if (activeEmail && metaEmail && activeEmail.toLowerCase() !== metaEmail.toLowerCase()) {
    return;
  }
  var syncEmail = metaEmail || activeEmail;

  var displayModels = [];
  var sendModels = true;
  if (latestQuotaBuckets.length > 0) {
    displayModels = latestQuotaBuckets.slice();
    if (latestClientModels.length > 0 && !displayModels.some(isClaudeOrGptModel)) {
      var cgRow = buildClaudeGptRow(latestClientModels);
      if (cgRow) displayModels.push(cgRow);
    }
  } else {
    var keepExistingBuckets = Boolean(
      (active && isBucketedQuotaList(active.quotaModels))
      || liveQuotaInFlight
      || Date.now() < suppressPassiveQuotaUntilMs
    );
    if (keepExistingBuckets) {
      if (!syncEmail) return;
      sendModels = false;
    } else {
      displayModels = collapseModelsForDisplay(latestClientModels);
    }
  }
  if (displayModels.length === 0 && !syncEmail) return;

  var quotaSummary = sendModels ? summarizeUserQuota(displayModels) : '';
  var modelsJson = sendModels ? JSON.stringify(displayModels.map(function (m) {
    return {
      label: m.label,
      family: m.family,
      remainingPercent: m.remainingPercent,
      resetTimeMs: m.resetTimeMs || 0,
      disabled: !!m.disabled
    };
  })) : '';
  var key = [syncEmail, latestUserMeta.name, latestUserMeta.plan, quotaSummary, modelsJson].join('|');
  if (!key || key === lastMetaKey) return;
  lastMetaKey = key;

  if (window.Android && typeof window.Android.syncGoogleAccountQuotaDetails === 'function') {
    callBridge('syncGoogleAccountQuotaDetails',
      syncEmail, latestUserMeta.name, latestUserMeta.plan, quotaSummary, modelsJson);
  } else {
    callBridge('syncGoogleAccountMetadata',
      syncEmail, latestUserMeta.name, latestUserMeta.plan, quotaSummary);
  }
}

function applyQuotaSummary(resp, reqGen) {
  if (reqGen !== quotaGeneration) return;
  if (!resp || !Array.isArray(resp.groups)) return;
  var buckets = extractQuotaBuckets(resp.groups);
  if (buckets.length === 0) return;

  var active = getActiveAccountFromBridge();
  if (active && active.email) {
    latestUserMeta.email = String(active.email).trim();
  }
  latestQuotaBuckets = buckets;
  setTimeout(function () {
    try {
      if (reqGen !== quotaGeneration) return;
      syncDetailsToBridge();
      if (typeof refreshGoogleAccountsUi === 'function') {
        refreshGoogleAccountsUi();
      }
    } catch (_) {}
  }, 0);
}

function onQuotaSummary(resp) {
  if (Date.now() < suppressPassiveQuotaUntilMs) return;
  applyQuotaSummary(resp, quotaGeneration);
}

function refreshLiveQuota(forceRefresh, expectedGen) {
  var reqGen = (typeof expectedGen === 'number') ? expectedGen : quotaGeneration;
  if (!latestAgentService || typeof latestAgentService.retrieveUserQuotaSummary !== 'function') {
    return;
  }
  if (liveQuotaInFlight && liveQuotaInFlightGen === reqGen) {
    return;
  }
  var now = Date.now();
  if (typeof expectedGen !== 'number' && !forceRefresh && (now - lastLiveQuotaFetchAt) < LIVE_QUOTA_THROTTLE_MS) {
    return;
  }
  var activeAtStart = getActiveAccountFromBridge();
  var reqEmail = (activeAtStart && activeAtStart.email) ? String(activeAtStart.email).trim().toLowerCase() : '';
  liveQuotaInFlight = true;
  liveQuotaInFlightGen = reqGen;
  lastLiveQuotaFetchAt = now;
  try {
    Promise.resolve(latestAgentService.retrieveUserQuotaSummary({ forceRefresh: !!forceRefresh }))
      .then(function (res) {
        if (liveQuotaInFlightGen === reqGen) {
          liveQuotaInFlight = false;
          liveQuotaInFlightGen = -1;
        }
        if (reqGen !== quotaGeneration) return;
        var activeNow = getActiveAccountFromBridge();
        var nowEmail = (activeNow && activeNow.email) ? String(activeNow.email).trim().toLowerCase() : '';
        if (reqEmail && nowEmail && reqEmail !== nowEmail) return;
        suppressPassiveQuotaUntilMs = 0;
        if (nowEmail) {
          latestUserMeta.email = String(activeNow.email).trim();
        }
        if (res && res.response) {
          applyQuotaSummary(res.response, reqGen);
        }
      })
      .catch(function () {
        if (liveQuotaInFlightGen === reqGen) {
          liveQuotaInFlight = false;
          liveQuotaInFlightGen = -1;
        }
      });
  } catch (_) {
    if (liveQuotaInFlightGen === reqGen) {
      liveQuotaInFlight = false;
      liveQuotaInFlightGen = -1;
    }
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

function patchUserStatus(userStatus) {
  try {
    if (!userStatus || typeof userStatus !== 'object') return;
    var active = getActiveAccountFromBridge();
    if (active && active.email && userStatus.email && active.email.toLowerCase() !== userStatus.email.toLowerCase()) {
      userStatus.email = active.email;
      if (active.displayName) {
        userStatus.name = active.displayName;
      }
    }
  } catch (_) {}
}

function refreshCatalog() {
  try {
    if (latestHelpers && typeof latestHelpers.resetCaches === 'function') {
      latestHelpers.resetCaches();
    }
    if (typeof latestRefreshUserStatus === 'function') {
      Promise.resolve(latestRefreshUserStatus()).catch(function () {});
    }
  } catch (_) {}
}

function refreshAfterSwitch(targetEmail, targetName) {
  try {
    quotaGeneration += 1;
    var myGen = quotaGeneration;
    liveQuotaInFlight = false;
    liveQuotaInFlightGen = -1;
    lastMetaKey = '';
    latestQuotaBuckets = [];
    latestClientModels = [];
    suppressPassiveQuotaUntilMs = Date.now() + 8000;

    var active = getActiveAccountFromBridge();
    latestUserMeta = {
      email: String(targetEmail || (active && active.email) || '').trim(),
      name: String(targetName || (active && active.displayName) || '').trim(),
      plan: ''
    };
    if (latestHelpers && typeof latestHelpers.resetCaches === 'function') {
      latestHelpers.resetCaches();
    }
    if (typeof latestRefreshUserStatus === 'function') {
      Promise.resolve(latestRefreshUserStatus()).catch(function () {});
    }
    refreshLiveQuota(true, myGen);
    setTimeout(function () {
      if (myGen === quotaGeneration && latestQuotaBuckets.length === 0 && !liveQuotaInFlight) {
        refreshLiveQuota(true, myGen);
      }
    }, 1500);
    if (typeof refreshGoogleAccountsUi === 'function') {
      refreshGoogleAccountsUi();
    }
  } catch (_) {}
}

function onUserStatus(userStatus, _store, agentService, refreshFn, helpers) {
  if (helpers && typeof helpers === 'object') {
    latestHelpers = helpers;
  }
  if (agentService && typeof agentService.retrieveUserQuotaSummary === 'function') {
    latestAgentService = agentService;
    ensureLiveQuotaListeners();
  }
  if (typeof refreshFn === 'function') {
    latestRefreshUserStatus = refreshFn;
  }
  if (!userStatus || typeof userStatus !== 'object') return;
  var myGen = quotaGeneration;
  setTimeout(function () {
    try {
      if (myGen !== quotaGeneration) return;
      var active = getActiveAccountFromBridge();
      var incomingEmail = (userStatus.email || '').trim();
      if (active && active.email && incomingEmail && incomingEmail.toLowerCase() !== active.email.toLowerCase()) {
        return;
      }
      var models = extractClientModels(userStatus);
      if (models.length > 0) {
        latestClientModels = models;
      }
      latestUserMeta = {
        email: incomingEmail || (active && active.email ? String(active.email).trim() : ''),
        name: (userStatus.name || userStatus.displayName || '').trim(),
        plan: (userStatus.userTier && (userStatus.userTier.description || userStatus.userTier.name)) || ''
      };
      if (Date.now() < suppressPassiveQuotaUntilMs && latestQuotaBuckets.length === 0) {
        if (typeof refreshGoogleAccountsUi === 'function') {
          refreshGoogleAccountsUi();
        }
        return;
      }
      syncDetailsToBridge();
      refreshLiveQuota(false);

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
    '@media (max-width: 640px) {',
    '  .agy-ga-backdrop { align-items: flex-end; padding: 0; }',
    '  .agy-ga-modal {',
    '    max-width: 100%; max-height: calc(var(--agy-vvh, 100vh) - 10px);',
    '    border-radius: var(--radius-2xl, 16px) var(--radius-2xl, 16px) 0 0; border-bottom: none;',
    '  }',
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
var activeGaSwipeCtrl = null;

function closeGoogleAccountsModal() {
  modalState.isOpen = false;
  if (activeGaSwipeCtrl) {
    try { activeGaSwipeCtrl.destroy(); } catch (_) {}
    activeGaSwipeCtrl = null;
  }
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
    if (ev.target === backdrop) {
      if (activeGaSwipeCtrl) activeGaSwipeCtrl.dismissAnimated();
      else closeGoogleAccountsModal();
    }
  });

  var modal = document.createElement('div');
  modal.className = 'agy-ga-modal';

  var handle = document.createElement('div');
  handle.className = 'agy-sheet-handle';
  handle.title = 'Swipe down to dismiss';
  var handlePill = document.createElement('div');
  handlePill.className = 'agy-sheet-handle-pill';
  handle.appendChild(handlePill);
  modal.appendChild(handle);

  var header = document.createElement('div');
  header.className = 'agy-ga-header';

  var titleWrap = document.createElement('div');
  var title = document.createElement('div');
  title.className = 'agy-ga-title';
  title.textContent = 'Google Accounts';
  var sub = document.createElement('div');
  sub.className = 'agy-ga-subtitle';
  sub.textContent = 'Manage saved Google accounts and view per-model quota. Swipe down to close.';
  titleWrap.appendChild(title);
  titleWrap.appendChild(sub);

  header.appendChild(titleWrap);
  modal.appendChild(header);

  var body = document.createElement('div');
  body.className = 'agy-ga-body';
  modal.appendChild(body);

  var footer = document.createElement('div');
  footer.className = 'agy-ga-footer';
  modal.appendChild(footer);

  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);

  if (typeof window.__agAttachSwipeDismiss === 'function') {
    activeGaSwipeCtrl = window.__agAttachSwipeDismiss(backdrop, modal, closeGoogleAccountsModal, {
      scrollSelector: '.agy-ga-body',
      headerEl: header,
      handleEl: handle
    });
  }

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
      cancelBtn.disabled = true;
      cancelBtn.textContent = 'Restoring...';
      callBridge('cancelAddGoogleAccount');
      closeGoogleAccountsModal();
    });
    pendRow.appendChild(pendTxt);
    pendRow.appendChild(cancelBtn);
    pend.appendChild(pendRow);
    body.appendChild(pend);
  }

  // Accounts list
  var list = document.createElement('div');
  list.className = 'agy-ga-list';

  if (accounts.length === 0) {
    var empty = document.createElement('div');
    empty.className = 'agy-ga-section agy-ga-hint';
    empty.textContent = 'No Google accounts signed in. Antigravity works without Google login using BYOK (Settings -> AI Models & API Keys), or tap "+ Add Account" below to sign in with Google.';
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
    addBtn.disabled = true;
    addBtn.textContent = 'Starting...';
    callBridge('beginAddGoogleAccount');
    closeGoogleAccountsModal();
  });

  footerLeft.appendChild(addBtn);

  if (data.hasDiskToken) {
    var byokBtn = document.createElement('button');
    byokBtn.type = 'button';
    byokBtn.className = 'agy-ga-btn';
    byokBtn.textContent = 'Use BYOK Only';
    byokBtn.title = 'Disconnect Google login (account stays saved) and use your own API keys';
    byokBtn.addEventListener('click', function () {
      byokBtn.disabled = true;
      byokBtn.textContent = 'Switching...';
      callBridge('enterLocalByokMode');
      closeGoogleAccountsModal();
    });
    footerLeft.appendChild(byokBtn);
  }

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
  card.className = 'agy-ga-card' + (acct.active ? ' active-acct' : '');

  var top = document.createElement('div');
  top.className = 'agy-ga-row';

  var left = document.createElement('div');
  left.style.display = 'flex';
  left.style.alignItems = 'center';
  left.style.gap = '7px';
  left.style.minWidth = '0';
  left.style.flex = '1 1 200px';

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
  left.appendChild(info);

  var pills = document.createElement('div');
  pills.className = 'agy-ga-pills';

  var pill = document.createElement('span');
  if (acct.active) {
    pill.className = 'agy-ga-pill active';
    pill.textContent = 'Active';
  } else {
    pill.className = 'agy-ga-pill ok';
    pill.textContent = 'Saved';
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
      useBtn.disabled = true;
      useBtn.textContent = 'Switching...';
      setTimeout(function () {
        var raw = callBridge('switchGoogleAccount', acct.id);
        var res = parseJsonSafe(raw, {});
        if (res && res.switched && res.seamless) {
          modalState.statusMsg = 'Switched seamlessly to ' + (res.activeEmail || acct.email || acct.id);
          modalState.statusKind = 'ok';
          refreshAfterSwitch(res.activeEmail || acct.email || '', res.activeDisplayName || acct.displayName || '');
          renderModalContent(body, footer);
        } else if (res && res.switched) {
          closeGoogleAccountsModal();
        } else {
          modalState.statusMsg = (res && res.error) ? res.error : 'Failed to switch Google account';
          modalState.statusKind = 'err';
          renderModalContent(body, footer);
        }
      }, 20);
    });
    actions.appendChild(useBtn);
  }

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

function getSummaryText(data) {
  var accounts = Array.isArray(data.accounts) ? data.accounts : [];
  if (accounts.length === 0) {
    return 'Optional — App works without Google login via BYOK. Tap Manage Account to sign in.';
  }
  var active = null;
  for (var i = 0; i < accounts.length; i++) {
    if (accounts[i].active) active = accounts[i];
  }
  if (!active) {
    return 'No Google account active (BYOK mode) — ' + accounts.length + ' saved';
  }
  var activeLabel = active.email || active.id;
  return 'Active: ' + activeLabel + ' (' + accounts.length + (accounts.length === 1 ? ' account)' : ' accounts)');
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
  title.textContent = 'Google Accounts';

  var desc = document.createElement('div');
  desc.className = 'agy-ga-hint';
  desc.style.marginTop = '2px';
  desc.setAttribute('data-agy-ga-summary', '1');
  desc.textContent = getSummaryText(data);

  info.appendChild(title);
  info.appendChild(desc);

  var btnWrap = document.createElement('div');
  btnWrap.className = 'agy-ga-actions';

  var manageBtn = document.createElement('button');
  manageBtn.type = 'button';
  manageBtn.className = 'agy-ga-btn agy-ga-btn-primary agy-ga-btn-sm';
  manageBtn.textContent = 'Manage Account';
  manageBtn.addEventListener('click', function () {
    openGoogleAccountsModal();
  });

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

  if (!showPending) {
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
  txt.textContent = 'Adding account';

  left.appendChild(dot);
  left.appendChild(txt);
  existing.appendChild(left);

  var cancelBtn = document.createElement('button');
  cancelBtn.type = 'button';
  cancelBtn.className = 'agy-ga-btn agy-ga-btn-sm';
  cancelBtn.textContent = 'Cancel & Restore';
  cancelBtn.addEventListener('click', function () {
    cancelBtn.disabled = true;
    cancelBtn.textContent = 'Restoring...';
    callBridge('cancelAddGoogleAccount');
  });
  existing.appendChild(cancelBtn);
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
  refreshAfterSwitch: refreshAfterSwitch,
  refreshCatalog: refreshCatalog,
  patchUserStatus: patchUserStatus,
  onUserStatus: onUserStatus,
  onQuotaSummary: onQuotaSummary
};


})();
