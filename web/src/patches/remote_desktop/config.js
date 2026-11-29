/**
 * patches/remote_desktop/config.js - Bridge wrappers & QR payload parsing for Desktop Remote Control.
 */

var REMOTE_LOCAL_KEY = 'ag_remote_desktop_config';

function getBridgeToken() {
  return window.__AG_NATIVE_BRIDGE_TOKEN__ || '';
}

function loadRemoteConfig() {
  try {
    if (window.Android && typeof window.Android.getRemoteConfig === 'function') {
      var raw = window.Android.getRemoteConfig(getBridgeToken());
      var parsed = JSON.parse(raw || '{}');
      if (parsed && Array.isArray(parsed.desktops)) {
        return {
          openInApp: parsed.openInApp !== false,
          desktops: parsed.desktops
        };
      }
    }
  } catch (_) {}
  try {
    var cached = JSON.parse(localStorage.getItem(REMOTE_LOCAL_KEY) || '{}');
    return {
      openInApp: cached.openInApp !== false,
      desktops: Array.isArray(cached.desktops) ? cached.desktops : []
    };
  } catch (_) {
    return { openInApp: true, desktops: [] };
  }
}

function saveRemoteDesktop(entry) {
  var payload = JSON.stringify(entry || {});
  try {
    if (window.Android && typeof window.Android.saveRemoteDesktop === 'function') {
      var res = JSON.parse(window.Android.saveRemoteDesktop(getBridgeToken(), payload) || '{}');
      if (res && res.ok) return res;
    }
  } catch (_) {}
  var cfg = loadRemoteConfig();
  cfg.desktops.unshift(entry);
  try { localStorage.setItem(REMOTE_LOCAL_KEY, JSON.stringify(cfg)); } catch (_) {}
  return cfg;
}

function deleteRemoteDesktop(id) {
  try {
    if (window.Android && typeof window.Android.deleteRemoteDesktop === 'function') {
      var res = JSON.parse(window.Android.deleteRemoteDesktop(getBridgeToken(), String(id || '')) || '{}');
      if (res && res.ok) return res;
    }
  } catch (_) {}
  var cfg = loadRemoteConfig();
  cfg.desktops = cfg.desktops.filter(function (d) { return d && d.id !== id; });
  try { localStorage.setItem(REMOTE_LOCAL_KEY, JSON.stringify(cfg)); } catch (_) {}
  return cfg;
}

function setRemotePreferences(prefs) {
  var payload = JSON.stringify(prefs || {});
  try {
    if (window.Android && typeof window.Android.setRemotePreferences === 'function') {
      var res = JSON.parse(window.Android.setRemotePreferences(getBridgeToken(), payload) || '{}');
      if (res && res.ok) return res;
    }
  } catch (_) {}
  var cfg = loadRemoteConfig();
  if (prefs && typeof prefs.openInApp === 'boolean') cfg.openInApp = prefs.openInApp;
  try { localStorage.setItem(REMOTE_LOCAL_KEY, JSON.stringify(cfg)); } catch (_) {}
  return cfg;
}

function connectRemoteDesktop(url, name) {
  try {
    if (window.Android && typeof window.Android.connectRemoteDesktop === 'function') {
      return !!window.Android.connectRemoteDesktop(getBridgeToken(), String(url || ''), String(name || 'Desktop'));
    }
  } catch (_) {}
  try {
    window.open(url, '_blank', 'noopener');
    return true;
  } catch (_) {
    return false;
  }
}

function parseRemoteQrPayload(rawText) {
  if (!rawText) return null;
  var text = String(rawText).trim();
  if (!text) return null;

  // Handle JSON QR payloads if any
  if (text.charAt(0) === '{') {
    try {
      var obj = JSON.parse(text);
      if (obj && typeof obj.url === 'string') {
        text = obj.url.trim();
      }
    } catch (_) {}
  }

  // Handle antigravity:// deep links wrapping ?url=
  if (text.indexOf('antigravity://') === 0) {
    try {
      var deep = new URL(text);
      var inner = deep.searchParams.get('url');
      if (inner) text = inner.trim();
    } catch (_) {}
  }

  try {
    var u = new URL(text);
    if (u.protocol !== 'https:' && u.protocol !== 'http:') return null;
    if (!u.hostname) return null;

    var instanceId = '';
    var m = u.pathname.match(/\/r\/([^/?#]+)/);
    if (m && m[1]) {
      instanceId = decodeURIComponent(m[1]);
    }

    var shortId = instanceId ? instanceId.slice(0, 8) : '';
    var label = shortId ? ('Desktop (' + shortId + ')') : u.host;
    return {
      url: u.toString(),
      instanceId: instanceId,
      name: label
    };
  } catch (_) {
    return null;
  }
}
