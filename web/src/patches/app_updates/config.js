/**
 * patches/app_updates/config.js - Canonical GitHub Releases updater config
 * and bridge helpers for Antigravity Android.
 */
'use strict';

if (typeof window !== 'undefined' && window.__APP_CONFIG__ && window.__APP_CONFIG__.isRemoteControl) {
  return;
}
if (typeof window !== 'undefined' && window.__AG_APP_UPDATES_INSTALLED__) {
  return;
}

var APP_UPDATES_REPO_OWNER = 'Comzvy';
var APP_UPDATES_REPO_NAME = 'antigravity-arm64-android';
var APP_UPDATES_REPO_URL = 'https://github.com/Comzvy/antigravity-arm64-android';
var APP_UPDATES_RELEASES_URL = 'https://github.com/Comzvy/antigravity-arm64-android/releases';
var APP_UPDATES_SECTION_ID = 'agy-app-updates-section';
var APP_UPDATES_STYLE_ID = 'agy-app-updates-styles';
var APP_UPDATES_MODAL_BACKDROP_ID = 'agy-app-updates-modal-backdrop';
var APP_UPDATES_PILL_ID = 'agy-app-updates-floating-pill';
var APP_UPDATES_DEFAULT_VERSION = '2.41.1';

function getAppUpdatesBridgeToken() {
  try {
    return (typeof window !== 'undefined' && typeof window.__AG_NATIVE_BRIDGE_TOKEN__ === 'string')
      ? window.__AG_NATIVE_BRIDGE_TOKEN__
      : '';
  } catch (_) {
    return '';
  }
}

function getCurrentAppVersion() {
  try {
    if (typeof window !== 'undefined' && window.__APP_CONFIG__) {
      var cfg = window.__APP_CONFIG__;
      var v = cfg.appVersion || cfg.version || cfg.appVersionName || '';
      if (typeof v === 'string' && v.trim()) {
        return v.trim().replace(/^v/i, '');
      }
    }
  } catch (_) {}
  return APP_UPDATES_DEFAULT_VERSION;
}

function getAndroidUpdaterBridge() {
  try {
    if (typeof window === 'undefined') return null;
    var b = window.Android || window.AndroidBridge;
    if (b && typeof b.getAppUpdateState === 'function' && typeof b.checkForAppUpdates === 'function') {
      return b;
    }
  } catch (_) {}
  return null;
}

function isAndroidNativeUpdaterAvailable() {
  return Boolean(getAndroidUpdaterBridge() && getAppUpdatesBridgeToken());
}

function formatUpdateBytes(bytes) {
  var n = Number(bytes);
  if (!isFinite(n) || n <= 0) return '';
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / (1024 * 1024)).toFixed(1) + ' MB';
}

function openExternalSafely(url) {
  if (!url || typeof url !== 'string') return false;
  try {
    if (typeof window !== 'undefined' && typeof window.open === 'function') {
      window.open(url, '_blank', 'noopener,noreferrer');
      return true;
    }
  } catch (_) {}
  return false;
}
