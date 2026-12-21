/**
 * patches/app_updates/inject.js - Settings card injection, native bridge calls,
 * and live state synchronization for Antigravity Android auto-updates.
 */
'use strict';

var androidUpdaterState = null;

function callAndroidUpdaterBridge(action, arg) {
  var bridge = getAndroidUpdaterBridge();
  var tok = getAppUpdatesBridgeToken();
  if (!bridge || !tok) return null;
  try {
    var raw = '';
    if (action === 'status' && typeof bridge.getAppUpdateState === 'function') {
      raw = bridge.getAppUpdateState(tok);
    } else if (action === 'check' && typeof bridge.checkForAppUpdates === 'function') {
      raw = bridge.checkForAppUpdates(tok, Boolean(arg));
    } else if (action === 'download' && typeof bridge.downloadAppUpdate === 'function') {
      raw = bridge.downloadAppUpdate(tok);
    } else if (action === 'cancel' && typeof bridge.cancelAppUpdateDownload === 'function') {
      raw = bridge.cancelAppUpdateDownload(tok);
    } else if (action === 'install' && typeof bridge.installAppUpdate === 'function') {
      raw = bridge.installAppUpdate(tok);
    } else if (action === 'prefs' && typeof bridge.setAppUpdatePrefs === 'function') {
      raw = bridge.setAppUpdatePrefs(tok, JSON.stringify(arg || {}));
    }
    if (raw) {
      var parsed = JSON.parse(raw);
      if (parsed && typeof parsed === 'object') return parsed;
    }
  } catch (_) {}
  return null;
}

function getEffectiveUpdateState() {
  if (androidUpdaterState) return androidUpdaterState;
  var fresh = callAndroidUpdaterBridge('status');
  if (fresh) {
    androidUpdaterState = fresh;
    return fresh;
  }
  return {
    ok: true,
    currentVersion: getCurrentAppVersion(),
    state: 'idle',
    checking: false,
    updateAvailable: false,
    autoCheck: true,
    includePrereleases: false,
    message: ''
  };
}

function invokeUpdateAction(action, arg) {
  var res = callAndroidUpdaterBridge(action, arg);
  if (res) {
    applyLiveUpdateState(res, { allowAutoPopup: false });
  }
  return Promise.resolve(res);
}

function applyLiveUpdateState(nextState, opts) {
  if (!nextState || typeof nextState !== 'object') return;
  androidUpdaterState = nextState;
  refreshAppUpdatesCard(nextState);
  var backdrop = typeof document !== 'undefined' ? document.getElementById(APP_UPDATES_MODAL_BACKDROP_ID) : null;
  if (backdrop) {
    renderAppUpdateModalContents(backdrop, nextState);
  }
  updateFloatingPill(nextState);

  if (opts && opts.allowAutoPopup && nextState.updateAvailable && nextState.latestRelease) {
    var ver = String(nextState.latestRelease.version || '');
    if (ver && ver !== lastAutoPromptedVersion && nextState.state === 'available') {
      lastAutoPromptedVersion = ver;
      openAppUpdateModal(nextState);
    }
  }
}

function formatCheckTime(iso) {
  if (!iso || typeof iso !== 'string') return '';
  try {
    var d = new Date(iso);
    if (isNaN(d.getTime())) return '';
    return d.toLocaleString();
  } catch (_) {
    return '';
  }
}

function makeUpdaterToggleRow(label, sub, checked, onChange) {
  var row = document.createElement('label');
  row.className = 'agy-upd-toggle-row';
  var txt = document.createElement('div');
  txt.className = 'agy-upd-toggle-text';
  var l = document.createElement('div');
  l.className = 'agy-upd-toggle-label';
  l.textContent = label;
  var s = document.createElement('div');
  s.className = 'agy-upd-toggle-sub';
  s.textContent = sub;
  txt.appendChild(l);
  txt.appendChild(s);
  var cb = document.createElement('input');
  cb.type = 'checkbox';
  cb.className = 'agy-upd-checkbox';
  cb.checked = Boolean(checked);
  cb.addEventListener('change', function () {
    onChange(Boolean(cb.checked));
  });
  row.appendChild(txt);
  row.appendChild(cb);
  return row;
}

function renderAndroidUpdatesCard(card, stateOverride) {
  card.innerHTML = '';
  var st = stateOverride || getEffectiveUpdateState();
  var curVer = (st && st.currentVersion) ? st.currentVersion : getCurrentAppVersion();
  var latest = (st && st.latestRelease) ? st.latestRelease : null;
  var hasUpdate = Boolean(st && st.updateAvailable && latest);
  var phase = (st && st.state) ? String(st.state) : 'idle';

  var head = document.createElement('div');
  head.className = 'agy-upd-head';

  var titleWrap = document.createElement('div');
  titleWrap.className = 'agy-upd-title-wrap';
  var title = document.createElement('div');
  title.className = 'agy-upd-title';
  title.textContent = 'App Updates (GitHub Releases)';
  var desc = document.createElement('div');
  desc.className = 'agy-upd-desc';
  desc.textContent = 'Check, download, verify SHA-256, and install signed updates from Comzvy/antigravity-arm64-android.';
  titleWrap.appendChild(title);
  titleWrap.appendChild(desc);

  var pill = document.createElement('span');
  pill.className = 'agy-upd-pill' + (hasUpdate ? ' agy-upd-pill-new' : '');
  pill.textContent = hasUpdate ? ('v' + curVer + ' → v' + latest.version) : ('v' + curVer);

  head.appendChild(titleWrap);
  head.appendChild(pill);
  card.appendChild(head);

  var statusBox = document.createElement('div');
  statusBox.className = 'agy-upd-status'
    + (phase === 'error' ? ' agy-upd-status-err' : '')
    + (phase === 'ready' || phase === 'up-to-date' ? ' agy-upd-status-ok' : '')
    + (st && st.needsInstallPermission ? ' agy-upd-status-warn' : '');
  statusBox.textContent = (st && (st.lastError || st.message))
    ? (st.lastError || st.message)
    : 'Ready to check for updates.';
  card.appendChild(statusBox);

  if (phase === 'downloading' || phase === 'verifying') {
    var progWrap = document.createElement('div');
    progWrap.className = 'agy-upd-progress-wrap';
    var track = document.createElement('div');
    track.className = 'agy-upd-progress-track';
    var fill = document.createElement('div');
    fill.className = 'agy-upd-progress-fill';
    fill.style.width = Math.max(0, Math.min(100, Number(st.progressPercent || 0))) + '%';
    track.appendChild(fill);
    progWrap.appendChild(track);
    card.appendChild(progWrap);
  }

  var actions = document.createElement('div');
  actions.className = 'agy-upd-actions';

  if (isAndroidNativeUpdaterAvailable()) {
    var checkBtn = document.createElement('button');
    checkBtn.type = 'button';
    checkBtn.className = 'agy-upd-btn' + (!hasUpdate ? ' agy-upd-btn-primary' : '');
    checkBtn.disabled = Boolean(st && st.checking) || phase === 'downloading' || phase === 'verifying';
    checkBtn.textContent = (st && st.checking) ? 'Checking...' : 'Check for Updates';
    checkBtn.addEventListener('click', function () {
      invokeUpdateAction('check', true);
    });
    actions.appendChild(checkBtn);

    if (phase === 'downloading') {
      var pauseBtn = document.createElement('button');
      pauseBtn.type = 'button';
      pauseBtn.className = 'agy-upd-btn agy-upd-btn-danger';
      pauseBtn.textContent = 'Pause';
      pauseBtn.addEventListener('click', function () {
        invokeUpdateAction('cancel');
      });
      actions.appendChild(pauseBtn);
    } else if (phase === 'ready') {
      var installBtn = document.createElement('button');
      installBtn.type = 'button';
      installBtn.className = 'agy-upd-btn agy-upd-btn-primary';
      installBtn.textContent = 'Install v' + latest.version;
      installBtn.addEventListener('click', function () {
        invokeUpdateAction('install');
      });
      actions.appendChild(installBtn);
    } else if (hasUpdate && latest && latest.assetUrl) {
      var dlBtn = document.createElement('button');
      dlBtn.type = 'button';
      dlBtn.className = 'agy-upd-btn agy-upd-btn-primary';
      dlBtn.textContent = 'Download v' + latest.version;
      dlBtn.addEventListener('click', function () {
        invokeUpdateAction('download');
      });
      actions.appendChild(dlBtn);
    }

    if (latest) {
      var notesBtn = document.createElement('button');
      notesBtn.type = 'button';
      notesBtn.className = 'agy-upd-btn';
      notesBtn.textContent = 'Release Notes';
      notesBtn.addEventListener('click', function () {
        openAppUpdateModal(st);
      });
      actions.appendChild(notesBtn);
    }
  } else {
    var ghBtn = document.createElement('button');
    ghBtn.type = 'button';
    ghBtn.className = 'agy-upd-btn agy-upd-btn-primary';
    ghBtn.textContent = 'Open GitHub Releases';
    ghBtn.addEventListener('click', function () {
      openExternalSafely(APP_UPDATES_RELEASES_URL);
    });
    actions.appendChild(ghBtn);
  }
  card.appendChild(actions);

  if (isAndroidNativeUpdaterAvailable()) {
    var toggles = document.createElement('div');
    toggles.className = 'agy-upd-toggles';
    toggles.appendChild(makeUpdaterToggleRow(
      'Automatic update check',
      'Check GitHub Releases automatically when the app starts',
      st.autoCheck !== false,
      function (val) {
        invokeUpdateAction('prefs', { autoCheck: val });
      }
    ));
    toggles.appendChild(makeUpdaterToggleRow(
      'Include pre-releases',
      'Also offer beta/RC builds published on GitHub',
      Boolean(st.includePrereleases),
      function (val) {
        invokeUpdateAction('prefs', { includePrereleases: val });
      }
    ));
    card.appendChild(toggles);
  }

  var lastStr = formatCheckTime(st && st.lastCheckAt);
  if (lastStr) {
    var meta = document.createElement('div');
    meta.className = 'agy-upd-meta';
    meta.textContent = 'Last checked: ' + lastStr;
    card.appendChild(meta);
  }
}

function refreshAppUpdatesCard(stateOverride) {
  if (typeof document === 'undefined') return;
  var sec = document.getElementById(APP_UPDATES_SECTION_ID);
  if (!sec) return;
  var card = sec.querySelector('[data-agy="app-updates-card"]');
  if (card) renderAndroidUpdatesCard(card, stateOverride);
}

function findSettingsHostContainer() {
  var nodes = document.querySelectorAll('h1, h2, h3, [role="heading"]');
  for (var i = 0; i < nodes.length; i++) {
    var txt = (nodes[i].textContent || '').trim().toLowerCase();
    if (txt === 'general' || txt === 'appearance' || txt === 'settings') {
      var cur = nodes[i].parentElement;
      while (cur && cur !== document.body) {
        var cls = typeof cur.className === 'string' ? cur.className : '';
        if (cls.indexOf('space-y-6') !== -1 || (cls.indexOf('flex-col') !== -1 && (cls.indexOf('gap-6') !== -1 || cls.indexOf('gap-8') !== -1 || cls.indexOf('max-w-') !== -1))) {
          return cur;
        }
        cur = cur.parentElement;
      }
    }
  }
  return null;
}

function tryInjectAppUpdatesSection() {
  if (typeof document === 'undefined' || document.getElementById(APP_UPDATES_SECTION_ID)) return;
  var host = findSettingsHostContainer();
  if (!host) return;
  ensureAppUpdatesStyles();
  var section = document.createElement('div');
  section.id = APP_UPDATES_SECTION_ID;
  section.setAttribute('data-agy', 'app-updates-section');
  var card = document.createElement('div');
  card.className = 'agy-upd-card';
  card.setAttribute('data-agy', 'app-updates-card');
  section.appendChild(card);
  host.appendChild(section);
  renderAndroidUpdatesCard(card);
}

var appUpdatesObserver = null;
var appUpdatesDebounce = null;

function installAppUpdatesInjector() {
  if (typeof document === 'undefined') return;
  var initial = getEffectiveUpdateState();
  updateFloatingPill(initial);

  var schedule = function () {
    if (appUpdatesDebounce) return;
    appUpdatesDebounce = setTimeout(function () {
      appUpdatesDebounce = null;
      tryInjectAppUpdatesSection();
    }, 300);
  };

  if (document.body) {
    tryInjectAppUpdatesSection();
    if (typeof MutationObserver !== 'undefined' && !appUpdatesObserver) {
      appUpdatesObserver = new MutationObserver(schedule);
      appUpdatesObserver.observe(document.body, { childList: true, subtree: true });
    }
  } else {
    document.addEventListener('DOMContentLoaded', installAppUpdatesInjector, { once: true });
  }
}
