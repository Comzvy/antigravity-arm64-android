/**
 * patches/app_updates/modal.js - Update modal, floating pill, and safe
 * Markdown release notes renderer (escapes all untrusted HTML).
 */
'use strict';

var lastAutoPromptedVersion = '';

function escapeUpdateHtml(str) {
  return String(str == null ? '' : str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function formatInlineMarkdown(line) {
  var safe = escapeUpdateHtml(line);
  safe = safe.replace(/`([^`]+)`/g, '<code>$1</code>');
  safe = safe.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
  return safe;
}

function renderUpdateMarkdownNotes(markdown) {
  var raw = String(markdown || '').trim();
  if (!raw) return '<p>No release notes provided.</p>';
  var lines = raw.split(/\r?\n/);
  var out = [];
  var inList = false;
  for (var i = 0; i < lines.length; i++) {
    var line = lines[i].trim();
    if (!line) {
      if (inList) {
        out.push('</ul>');
        inList = false;
      }
      continue;
    }
    var hMatch = line.match(/^(#{1,3})\s+(.+)$/);
    if (hMatch) {
      if (inList) {
        out.push('</ul>');
        inList = false;
      }
      var level = hMatch[1].length;
      out.push('<h' + level + '>' + formatInlineMarkdown(hMatch[2]) + '</h' + level + '>');
      continue;
    }
    var liMatch = line.match(/^[-*+]\s+(.+)$/);
    if (liMatch) {
      if (!inList) {
        out.push('<ul>');
        inList = true;
      }
      out.push('<li>' + formatInlineMarkdown(liMatch[1]) + '</li>');
      continue;
    }
    if (inList) {
      out.push('</ul>');
      inList = false;
    }
    out.push('<p>' + formatInlineMarkdown(line) + '</p>');
  }
  if (inList) out.push('</ul>');
  return out.join('');
}

function updateFloatingPill(state) {
  if (typeof document === 'undefined' || !document.body) return;
  var existing = document.getElementById(APP_UPDATES_PILL_ID);
  var latest = state && state.latestRelease;
  var shouldShow = Boolean(state && state.updateAvailable && latest && !document.getElementById(APP_UPDATES_MODAL_BACKDROP_ID));
  if (!shouldShow) {
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
    return;
  }
  ensureAppUpdatesStyles();
  var pill = existing;
  if (!pill) {
    pill = document.createElement('button');
    pill.type = 'button';
    pill.id = APP_UPDATES_PILL_ID;
    pill.className = 'agy-upd-floating-pill';
    pill.addEventListener('click', function () {
      openAppUpdateModal();
    });
    document.body.appendChild(pill);
  }
  if (state.state === 'downloading') {
    pill.textContent = 'Downloading v' + latest.version + ' (' + (state.progressPercent || 0) + '%)';
  } else if (state.state === 'verifying') {
    pill.textContent = 'Verifying v' + latest.version + '...';
  } else if (state.state === 'ready') {
    pill.textContent = 'Install v' + latest.version;
  } else {
    pill.textContent = 'Update v' + latest.version;
  }
}

function closeAppUpdateModal() {
  if (typeof document === 'undefined') return;
  var backdrop = document.getElementById(APP_UPDATES_MODAL_BACKDROP_ID);
  if (backdrop && backdrop.parentNode) {
    backdrop.parentNode.removeChild(backdrop);
  }
  updateFloatingPill(getEffectiveUpdateState());
}

function openAppUpdateModal(stateOverride) {
  if (typeof document === 'undefined' || !document.body) return null;
  ensureAppUpdatesStyles();
  var st = stateOverride || getEffectiveUpdateState();
  var backdrop = document.getElementById(APP_UPDATES_MODAL_BACKDROP_ID);
  if (!backdrop) {
    backdrop = document.createElement('div');
    backdrop.id = APP_UPDATES_MODAL_BACKDROP_ID;
    backdrop.className = 'agy-upd-modal-backdrop';
    backdrop.addEventListener('click', function (ev) {
      if (ev.target === backdrop) closeAppUpdateModal();
    });
    document.body.appendChild(backdrop);
  }
  renderAppUpdateModalContents(backdrop, st);
  updateFloatingPill(st);
  return backdrop;
}

function renderAppUpdateModalContents(backdrop, st) {
  if (!backdrop) return;
  var latest = (st && st.latestRelease) ? st.latestRelease : null;
  var curVer = (st && st.currentVersion) ? st.currentVersion : getCurrentAppVersion();
  var phase = (st && st.state) ? String(st.state) : 'idle';
  var hasUpdate = Boolean(st && st.updateAvailable && latest);

  var modal = document.createElement('div');
  modal.className = 'agy-upd-modal';
  modal.setAttribute('role', 'dialog');
  modal.setAttribute('aria-modal', 'true');

  var head = document.createElement('div');
  head.className = 'agy-upd-modal-head';
  var title = document.createElement('div');
  title.className = 'agy-upd-title';
  title.textContent = hasUpdate ? ('Update Available: v' + latest.version) : 'Antigravity Updates';
  var closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'agy-upd-btn';
  closeBtn.textContent = 'Close';
  closeBtn.addEventListener('click', closeAppUpdateModal);
  head.appendChild(title);
  head.appendChild(closeBtn);

  var body = document.createElement('div');
  body.className = 'agy-upd-modal-body';

  var meta = document.createElement('div');
  meta.className = 'agy-upd-meta';
  var metaParts = ['Installed: v' + curVer];
  if (latest && latest.version) metaParts.push('Latest: v' + latest.version);
  if (latest && latest.assetSize > 0) metaParts.push('Size: ' + formatUpdateBytes(latest.assetSize));
  if (st && st.checksumVerified) metaParts.push('SHA-256 verified');
  meta.textContent = metaParts.join(' · ');
  body.appendChild(meta);

  var statusBox = document.createElement('div');
  statusBox.className = 'agy-upd-status'
    + (phase === 'error' ? ' agy-upd-status-err' : '')
    + (phase === 'ready' || phase === 'up-to-date' ? ' agy-upd-status-ok' : '')
    + (st && st.needsInstallPermission ? ' agy-upd-status-warn' : '');
  statusBox.textContent = (st && (st.lastError || st.message))
    ? (st.lastError || st.message)
    : 'Check GitHub Releases for the latest Antigravity Android APK.';
  body.appendChild(statusBox);

  if (phase === 'downloading' || phase === 'verifying') {
    var progWrap = document.createElement('div');
    progWrap.className = 'agy-upd-progress-wrap';
    var track = document.createElement('div');
    track.className = 'agy-upd-progress-track';
    var fill = document.createElement('div');
    fill.className = 'agy-upd-progress-fill';
    var pct = Math.max(0, Math.min(100, Number(st.progressPercent || 0)));
    fill.style.width = pct + '%';
    track.appendChild(fill);
    var pLabel = document.createElement('div');
    pLabel.className = 'agy-upd-meta';
    var dlStr = formatUpdateBytes(st.downloadedBytes);
    var totStr = formatUpdateBytes(st.totalBytes);
    pLabel.textContent = phase === 'verifying'
      ? 'Verifying SHA-256 checksum & APK signature...'
      : (dlStr && totStr ? (pct + '% · ' + dlStr + ' / ' + totStr) : (pct + '%'));
    progWrap.appendChild(track);
    progWrap.appendChild(pLabel);
    body.appendChild(progWrap);
  }

  if (latest && latest.notes) {
    var notes = document.createElement('div');
    notes.className = 'agy-upd-notes';
    notes.innerHTML = renderUpdateMarkdownNotes(latest.notes);
    body.appendChild(notes);
  }

  var foot = document.createElement('div');
  foot.className = 'agy-upd-modal-foot';

  var ghBtn = document.createElement('button');
  ghBtn.type = 'button';
  ghBtn.className = 'agy-upd-btn';
  ghBtn.textContent = 'GitHub Releases';
  ghBtn.addEventListener('click', function () {
    openExternalSafely((latest && latest.releaseUrl) || APP_UPDATES_RELEASES_URL);
  });
  foot.appendChild(ghBtn);

  if (phase === 'downloading') {
    var cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'agy-upd-btn agy-upd-btn-danger';
    cancelBtn.textContent = 'Pause';
    cancelBtn.addEventListener('click', function () {
      invokeUpdateAction('cancel');
    });
    foot.appendChild(cancelBtn);
  } else if (phase === 'ready') {
    var installBtn = document.createElement('button');
    installBtn.type = 'button';
    installBtn.className = 'agy-upd-btn agy-upd-btn-primary';
    installBtn.textContent = 'Install Now';
    installBtn.addEventListener('click', function () {
      invokeUpdateAction('install');
    });
    foot.appendChild(installBtn);
  } else if (hasUpdate && latest && latest.assetUrl) {
    var dlBtn = document.createElement('button');
    dlBtn.type = 'button';
    dlBtn.className = 'agy-upd-btn agy-upd-btn-primary';
    dlBtn.textContent = 'Download v' + latest.version;
    dlBtn.addEventListener('click', function () {
      invokeUpdateAction('download');
    });
    foot.appendChild(dlBtn);
  } else {
    var chkBtn = document.createElement('button');
    chkBtn.type = 'button';
    chkBtn.className = 'agy-upd-btn agy-upd-btn-primary';
    chkBtn.disabled = Boolean(st && st.checking);
    chkBtn.textContent = (st && st.checking) ? 'Checking...' : 'Check Again';
    chkBtn.addEventListener('click', function () {
      invokeUpdateAction('check', true);
    });
    foot.appendChild(chkBtn);
  }

  modal.appendChild(head);
  modal.appendChild(body);
  modal.appendChild(foot);
  backdrop.innerHTML = '';
  backdrop.appendChild(modal);
}
