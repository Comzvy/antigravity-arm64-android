(function(){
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

/**
 * patches/remote_desktop/qr_decoder.js - BarcodeDetector QR scanner for live video & image files.
 */

function hasNativeBarcodeDetector() {
  return typeof window.BarcodeDetector === 'function';
}

function createQrDetector() {
  if (!hasNativeBarcodeDetector()) return null;
  try {
    return new window.BarcodeDetector({ formats: ['qr_code'] });
  } catch (_) {
    try {
      return new window.BarcodeDetector();
    } catch (__) {
      return null;
    }
  }
}

function detectQrFromSource(detector, source) {
  if (!detector || !source) return Promise.resolve(null);
  return detector.detect(source).then(function (codes) {
    if (Array.isArray(codes) && codes.length > 0) {
      for (var i = 0; i < codes.length; i++) {
        if (codes[i] && codes[i].rawValue) {
          return String(codes[i].rawValue).trim();
        }
      }
    }
    return null;
  }).catch(function () {
    return null;
  });
}

function scanQrFromImageFile(file) {
  var detector = createQrDetector();
  if (!detector || !file) {
    return Promise.reject(new Error('QR image scanning requires Android WebView BarcodeDetector support.'));
  }
  if (typeof createImageBitmap === 'function') {
    return createImageBitmap(file).then(function (bmp) {
      return detectQrFromSource(detector, bmp).finally(function () {
        if (bmp && typeof bmp.close === 'function') bmp.close();
      });
    });
  }
  return new Promise(function (resolve, reject) {
    var img = new Image();
    var objUrl = URL.createObjectURL(file);
    img.onload = function () {
      detectQrFromSource(detector, img).then(resolve, reject).finally(function () {
        URL.revokeObjectURL(objUrl);
      });
    };
    img.onerror = function () {
      URL.revokeObjectURL(objUrl);
      reject(new Error('Failed to load selected image'));
    };
    img.src = objUrl;
  });
}

/**
 * patches/remote_desktop/styles.js - Theme-matched styles for Remote Desktop modal & QR scanner.
 */

var REMOTE_STYLE_ID = 'agy-remote-desktop-styles';

function ensureRemoteStyles() {
  if (document.getElementById(REMOTE_STYLE_ID)) return;
  var style = document.createElement('style');
  style.id = REMOTE_STYLE_ID;
  style.textContent = [
    '.agy-remote-inline-card {',
    '  border: 1px solid var(--border, rgba(148,163,184,0.25));',
    '  background: var(--card, rgba(128,128,128,0.06));',
    '  border-radius: 12px;',
    '  padding: 14px 16px;',
    '  margin-bottom: 16px;',
    '}',
    '.agy-remote-backdrop {',
    '  position: fixed; inset: 0; z-index: 99998;',
    '  background: rgba(0, 0, 0, 0.58);',
    '  backdrop-filter: blur(4px);',
    '  display: flex; align-items: center; justify-content: center;',
    '  padding: 14px; box-sizing: border-box;',
    '}',
    '.agy-remote-modal {',
    '  width: 100%; max-width: 560px; max-height: 90vh;',
    '  display: flex; flex-direction: column; overflow: hidden;',
    '  border-radius: 16px;',
    '  border: 1px solid var(--border, rgba(148,163,184,0.28));',
    '  background: var(--background, #0f172a);',
    '  color: var(--foreground, #f8fafc);',
    '  box-shadow: 0 20px 50px rgba(0,0,0,0.45);',
    '}',
    '.agy-remote-header {',
    '  display: flex; align-items: center; justify-content: space-between;',
    '  padding: 14px 16px; border-bottom: 1px solid var(--border, rgba(148,163,184,0.2));',
    '}',
    '.agy-remote-body {',
    '  padding: 16px; overflow-y: auto; display: flex; flex-direction: column; gap: 14px;',
    '}',
    '.agy-remote-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }',
    '.agy-remote-btn {',
    '  appearance: none; border-radius: 8px; padding: 8px 12px;',
    '  font-size: 13px; font-weight: 500; cursor: pointer;',
    '  border: 1px solid var(--border, rgba(148,163,184,0.3));',
    '  background: var(--secondary, rgba(148,163,184,0.14));',
    '  color: var(--foreground, inherit);',
    '}',
    '.agy-remote-btn-primary {',
    '  background: #2563eb; border-color: #2563eb; color: #ffffff;',
    '}',
    '.agy-remote-btn-danger {',
    '  background: rgba(239,68,68,0.14); border-color: rgba(239,68,68,0.35); color: #ef4444;',
    '}',
    '.agy-remote-input {',
    '  flex: 1; min-width: 180px; padding: 8px 10px; border-radius: 8px;',
    '  border: 1px solid var(--border, rgba(148,163,184,0.3));',
    '  background: var(--background, transparent); color: var(--foreground, inherit);',
    '  font-size: 13px; outline: none;',
    '}',
    '.agy-remote-scanner-box {',
    '  position: relative; width: 100%; aspect-ratio: 4 / 3; max-height: 280px;',
    '  background: #020617; border-radius: 12px; overflow: hidden;',
    '  border: 1px solid var(--border, rgba(148,163,184,0.3));',
    '}',
    '.agy-remote-scanner-video {',
    '  width: 100%; height: 100%; object-fit: cover; display: block;',
    '}',
    '.agy-remote-reticle {',
    '  position: absolute; inset: 16%; pointer-events: none;',
    '  border: 2px solid rgba(56, 189, 248, 0.85); border-radius: 14px;',
    '  box-shadow: 0 0 0 9999px rgba(0,0,0,0.35);',
    '}',
    '.agy-remote-card {',
    '  border: 1px solid var(--border, rgba(148,163,184,0.22));',
    '  border-radius: 10px; padding: 10px 12px;',
    '  display: flex; align-items: center; justify-content: space-between; gap: 10px;',
    '}',
    '.agy-remote-hint { font-size: 12px; opacity: 0.78; line-height: 1.4; }'
  ].join('\n');
  (document.head || document.documentElement).appendChild(style);
}

/**
 * patches/remote_desktop/modal.js - Remote Desktop pairing modal + live QR barcode scanner.
 */

var activeStream = null;
var scanTimer = null;

function stopQrScanner() {
  if (scanTimer) {
    clearTimeout(scanTimer);
    scanTimer = null;
  }
  if (activeStream) {
    try {
      var tracks = activeStream.getTracks ? activeStream.getTracks() : [];
      for (var i = 0; i < tracks.length; i++) {
        tracks[i].stop();
      }
    } catch (_) {}
    activeStream = null;
  }
}

function closeRemoteModal() {
  stopQrScanner();
  var el = document.querySelector('.agy-remote-backdrop');
  if (el && el.parentNode) {
    el.parentNode.removeChild(el);
  }
}

function openRemoteModal(autoStartScanner) {
  ensureRemoteStyles();
  closeRemoteModal();

  var cfg = loadRemoteConfig();
  var scannerOpen = !!autoStartScanner;

  var backdrop = document.createElement('div');
  backdrop.className = 'agy-remote-backdrop';
  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop) closeRemoteModal();
  });

  var modal = document.createElement('div');
  modal.className = 'agy-remote-modal';

  // Header
  var header = document.createElement('div');
  header.className = 'agy-remote-header';
  var title = document.createElement('div');
  title.style.fontSize = '15px';
  title.style.fontWeight = '600';
  title.textContent = 'Remote Desktop (Scan QR)';
  var closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'agy-remote-btn';
  closeBtn.textContent = 'Close';
  closeBtn.addEventListener('click', closeRemoteModal);
  header.appendChild(title);
  header.appendChild(closeBtn);
  modal.appendChild(header);

  var body = document.createElement('div');
  body.className = 'agy-remote-body';
  modal.appendChild(body);
  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);

  function render() {
    stopQrScanner();
    body.innerHTML = '';

    var intro = document.createElement('div');
    intro.className = 'agy-remote-hint';
    intro.textContent = 'On Desktop Antigravity, open Settings -> Application -> Enable Remote Control, then scan the QR code to open and run your desktop projects directly from Android.';
    body.appendChild(intro);

    var statusEl = document.createElement('div');
    statusEl.className = 'agy-remote-hint';
    statusEl.style.color = '#38bdf8';
    statusEl.style.display = 'none';

    function showStatus(msg, isErr) {
      statusEl.textContent = msg;
      statusEl.style.color = isErr ? '#f87171' : '#38bdf8';
      statusEl.style.display = msg ? 'block' : 'none';
    }

    function handleScannedText(raw) {
      var parsed = parseRemoteQrPayload(raw);
      if (!parsed) {
        showStatus('QR code does not contain a valid Remote Control URL: ' + String(raw).slice(0, 80), true);
        return false;
      }
      scannerOpen = false;
      cfg = saveRemoteDesktop(parsed);
      closeRemoteModal();
      connectRemoteDesktop(parsed.url, parsed.name);
      return true;
    }

    // Actions row
    var actRow = document.createElement('div');
    actRow.className = 'agy-remote-row';

    var scanBtn = document.createElement('button');
    scanBtn.type = 'button';
    scanBtn.className = 'agy-remote-btn agy-remote-btn-primary';
    scanBtn.textContent = scannerOpen ? 'Stop Camera' : 'Scan Desktop QR Code';
    scanBtn.addEventListener('click', function () {
      scannerOpen = !scannerOpen;
      render();
    });
    actRow.appendChild(scanBtn);

    var fileInput = document.createElement('input');
    fileInput.type = 'file';
    fileInput.accept = 'image/*';
    fileInput.style.display = 'none';
    fileInput.addEventListener('change', function () {
      var f = fileInput.files && fileInput.files[0];
      if (!f) return;
      showStatus('Decoding QR from image...', false);
      scanQrFromImageFile(f).then(function (val) {
        if (!val) {
          showStatus('No QR code detected in selected image.', true);
        } else {
          handleScannedText(val);
        }
      }).catch(function (err) {
        showStatus(err && err.message ? err.message : 'Failed to decode QR image.', true);
      });
    });

    var imgBtn = document.createElement('button');
    imgBtn.type = 'button';
    imgBtn.className = 'agy-remote-btn';
    imgBtn.textContent = 'Scan QR Image';
    imgBtn.addEventListener('click', function () {
      fileInput.click();
    });
    actRow.appendChild(imgBtn);
    actRow.appendChild(fileInput);
    body.appendChild(actRow);

    // Live camera scanner
    if (scannerOpen) {
      var box = document.createElement('div');
      box.className = 'agy-remote-scanner-box';
      var video = document.createElement('video');
      video.className = 'agy-remote-scanner-video';
      video.setAttribute('playsinline', '');
      video.muted = true;
      var reticle = document.createElement('div');
      reticle.className = 'agy-remote-reticle';
      box.appendChild(video);
      box.appendChild(reticle);
      body.appendChild(box);

      if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
        showStatus('Camera API unavailable. Paste the Remote Control link below or use Scan QR Image.', true);
      } else {
        showStatus('Point camera at the Desktop Antigravity QR code...', false);
        navigator.mediaDevices.getUserMedia({
          video: { facingMode: { ideal: 'environment' } },
          audio: false
        }).then(function (stream) {
          if (!document.body.contains(video)) {
            stream.getTracks().forEach(function (t) { t.stop(); });
            return;
          }
          activeStream = stream;
          video.srcObject = stream;
          video.play().catch(function () {});

          var detector = createQrDetector();
          if (!detector) {
            showStatus('Camera active, but BarcodeDetector is unavailable on this WebView. Paste link below or update Android System WebView.', true);
            return;
          }
          var tick = function () {
            if (!activeStream || !document.body.contains(video)) return;
            if (video.readyState >= 2) {
              detectQrFromSource(detector, video).then(function (val) {
                if (val && handleScannedText(val)) return;
                scanTimer = setTimeout(tick, 140);
              });
            } else {
              scanTimer = setTimeout(tick, 140);
            }
          };
          scanTimer = setTimeout(tick, 200);
        }).catch(function (err) {
          showStatus('Camera permission denied or unavailable: ' + (err && err.message ? err.message : 'error'), true);
        });
      }
    }

    body.appendChild(statusEl);

    // Manual URL input
    var manualRow = document.createElement('div');
    manualRow.className = 'agy-remote-row';
    var urlInput = document.createElement('input');
    urlInput.type = 'url';
    urlInput.className = 'agy-remote-input';
    urlInput.placeholder = 'Or paste Remote Control URL (https://.../r/...)';
    var connectManualBtn = document.createElement('button');
    connectManualBtn.type = 'button';
    connectManualBtn.className = 'agy-remote-btn agy-remote-btn-primary';
    connectManualBtn.textContent = 'Connect';
    connectManualBtn.addEventListener('click', function () {
      handleScannedText(urlInput.value);
    });
    manualRow.appendChild(urlInput);
    manualRow.appendChild(connectManualBtn);
    body.appendChild(manualRow);

    // Open in-app preference
    var prefRow = document.createElement('label');
    prefRow.className = 'agy-remote-row';
    prefRow.style.fontSize = '13px';
    prefRow.style.cursor = 'pointer';
    var prefChk = document.createElement('input');
    prefChk.type = 'checkbox';
    prefChk.checked = cfg.openInApp !== false;
    prefChk.addEventListener('change', function () {
      cfg = setRemotePreferences({ openInApp: prefChk.checked });
    });
    prefRow.appendChild(prefChk);
    prefRow.appendChild(document.createTextNode('Open remote desktop inside Antigravity app'));
    body.appendChild(prefRow);

    // Saved Desktops
    var listTitle = document.createElement('div');
    listTitle.style.fontSize = '13px';
    listTitle.style.fontWeight = '600';
    listTitle.textContent = 'Saved Desktops (' + cfg.desktops.length + ')';
    body.appendChild(listTitle);

    if (cfg.desktops.length === 0) {
      var empty = document.createElement('div');
      empty.className = 'agy-remote-hint';
      empty.textContent = 'No saved desktop connections yet. Tap "Scan Desktop QR Code" above to pair.';
      body.appendChild(empty);
    } else {
      cfg.desktops.forEach(function (item) {
        var card = document.createElement('div');
        card.className = 'agy-remote-card';

        var meta = document.createElement('div');
        meta.style.minWidth = '0';
        meta.style.flex = '1';
        var nm = document.createElement('div');
        nm.style.fontSize = '13px';
        nm.style.fontWeight = '600';
        nm.style.overflow = 'hidden';
        nm.style.textOverflow = 'ellipsis';
        nm.textContent = item.name || 'Desktop';
        var uTxt = document.createElement('div');
        uTxt.className = 'agy-remote-hint';
        uTxt.style.overflow = 'hidden';
        uTxt.style.textOverflow = 'ellipsis';
        uTxt.style.whiteSpace = 'nowrap';
        uTxt.textContent = item.url || '';
        meta.appendChild(nm);
        meta.appendChild(uTxt);

        var btns = document.createElement('div');
        btns.className = 'agy-remote-row';
        var goBtn = document.createElement('button');
        goBtn.type = 'button';
        goBtn.className = 'agy-remote-btn agy-remote-btn-primary';
        goBtn.textContent = 'Run';
        goBtn.addEventListener('click', function () {
          closeRemoteModal();
          connectRemoteDesktop(item.url, item.name);
        });
        var delBtn = document.createElement('button');
        delBtn.type = 'button';
        delBtn.className = 'agy-remote-btn agy-remote-btn-danger';
        delBtn.textContent = 'Delete';
        delBtn.addEventListener('click', function () {
          cfg = deleteRemoteDesktop(item.id);
          render();
        });
        btns.appendChild(goBtn);
        btns.appendChild(delBtn);

        card.appendChild(meta);
        card.appendChild(btns);
        body.appendChild(card);
      });
    }
  }

  render();
}

/**
 * patches/remote_desktop/inject.js - Injects "Remote" into Settings nav (desktop & mobile) and Application card.
 */

var REMOTE_NAV_MARKER = 'data-agy-remote-nav';
var REMOTE_CARD_MARKER = 'data-agy-remote-card';

function injectRemoteSettingsNav() {
  var anchors = document.querySelectorAll(
    '[data-testid="settings-nav-item-App"], [data-testid="settings-nav-item-Appearance"], [data-testid="settings-nav-item-General"]'
  );
  var processed = [];

  for (var i = 0; i < anchors.length; i++) {
    var anchor = anchors[i];
    var sidebar = typeof anchor.closest === 'function' ? anchor.closest('[data-testid="settings-sidebar"]') : null;

    if (sidebar) {
      if (processed.indexOf(sidebar) !== -1) continue;
      processed.push(sidebar);
      if (sidebar.querySelector('[' + REMOTE_NAV_MARKER + ']')) continue;

      var sideTarget =
        sidebar.querySelector('[data-testid="settings-nav-item-App"]') ||
        sidebar.querySelector('[data-testid="settings-nav-item-Appearance"]') ||
        anchor;
      var anchorRow = sideTarget.parentElement;
      if (!anchorRow || !anchorRow.parentElement) continue;

      var clonedRow = anchorRow.cloneNode(true);
      clonedRow.setAttribute(REMOTE_NAV_MARKER, '1');
      var sideBtn = clonedRow.querySelector('button');
      if (!sideBtn) continue;

      var kids = Array.prototype.slice.call(clonedRow.children || []);
      for (var k = 0; k < kids.length; k++) {
        if (kids[k] !== sideBtn && kids[k].parentNode === clonedRow) {
          clonedRow.removeChild(kids[k]);
        }
      }

      sideBtn.setAttribute('data-testid', 'settings-nav-item-Remote');
      if (sideBtn.classList) {
        sideBtn.classList.remove('bg-sidebar-secondary');
        sideBtn.classList.add('hover:bg-sidebar-muted');
      }
      var sideSpan = sideBtn.querySelector('span');
      if (sideSpan) {
        sideSpan.textContent = 'Remote';
        if (sideSpan.classList) {
          sideSpan.classList.remove('text-foreground');
          sideSpan.classList.add('text-secondary-foreground');
        }
      } else {
        sideBtn.textContent = 'Remote';
      }
      sideBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        ev.stopPropagation();
        openRemoteModal(false);
      });
      anchorRow.parentElement.insertBefore(clonedRow, anchorRow.nextSibling);
    } else {
      var container = anchor.parentElement;
      if (!container) continue;
      if (processed.indexOf(container) !== -1) continue;
      processed.push(container);
      if (container.querySelector('[' + REMOTE_NAV_MARKER + ']')) continue;

      var mobTarget =
        container.querySelector('[data-testid="settings-nav-item-App"]') ||
        container.querySelector('[data-testid="settings-nav-item-Appearance"]') ||
        anchor;
      var clonedBtn = mobTarget.cloneNode(true);
      clonedBtn.setAttribute(REMOTE_NAV_MARKER, '1');
      clonedBtn.setAttribute('data-testid', 'settings-nav-item-Remote');

      var mobSpan = clonedBtn.querySelector('span');
      if (mobSpan) {
        mobSpan.textContent = 'Remote';
      } else {
        clonedBtn.textContent = 'Remote';
      }
      clonedBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        ev.stopPropagation();
        openRemoteModal(false);
      });
      container.insertBefore(clonedBtn, mobTarget.nextSibling);
    }
  }
}

function injectRemoteAppCard() {
  var rcSection = document.getElementById('remote-control');
  if (rcSection && rcSection.parentElement && !rcSection.parentElement.querySelector('[' + REMOTE_CARD_MARKER + ']')) {
    ensureRemoteStyles();
    var card = document.createElement('div');
    card.className = 'agy-remote-inline-card';
    card.setAttribute(REMOTE_CARD_MARKER, '1');

    var row = document.createElement('div');
    row.className = 'agy-remote-row';
    row.style.justifyContent = 'space-between';

    var info = document.createElement('div');
    info.style.flex = '1';
    info.style.minWidth = '180px';
    var t = document.createElement('div');
    t.style.fontSize = '14px';
    t.style.fontWeight = '600';
    t.textContent = 'Connect to Desktop (Scan QR)';
    var d = document.createElement('div');
    d.className = 'agy-remote-hint';
    d.textContent = 'Scan the QR code shown in Desktop Antigravity to run desktop projects directly from this device.';
    info.appendChild(t);
    info.appendChild(d);

    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'agy-remote-btn agy-remote-btn-primary';
    btn.textContent = 'Scan QR';
    btn.addEventListener('click', function () {
      openRemoteModal(true);
    });

    row.appendChild(info);
    row.appendChild(btn);
    card.appendChild(row);
    rcSection.parentElement.insertBefore(card, rcSection.nextSibling);
  }
}

function scanAndInjectRemote() {
  try {
    injectRemoteSettingsNav();
    injectRemoteAppCard();
  } catch (_) {}
}

function installRemoteDesktopInjector() {
  var scheduled = false;
  var observer = new MutationObserver(function () {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(function () {
      scheduled = false;
      scanAndInjectRemote();
    });
  });

  function start() {
    if (!document.body) return;
    scanAndInjectRemote();
    observer.observe(document.body, { childList: true, subtree: true });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  } else {
    start();
  }
}

installRemoteDesktopInjector();

/**
 * patches/remote_desktop/public-api.js - Public API for Remote Desktop QR scanner.
 */

window.__agRemoteDesktop = {
  openModal: function () { openRemoteModal(false); },
  openScanner: function () { openRemoteModal(true); },
  closeModal: closeRemoteModal
};


})();
