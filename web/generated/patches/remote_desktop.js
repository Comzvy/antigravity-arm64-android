(function(){
/**
 * patches/remote_desktop/transport.js - Native MessagePort <-> Loopback WebSocket bridge.
 *
 * Activates ONLY in the isolated Desktop Remote WebView (where
 * window.__APP_CONFIG__.isRemoteControl === true and window.__AG_REMOTE_TARGET__
 * is injected by RemoteRelayServer).
 *
 * Hooks window.addEventListener BEFORE main.js runs so the exact instant main.js's
 * XChannelTransport (c0d) registers its INITIAL_CONFIG listener, we hand it a
 * MessageChannel port2 and multiplex all unary/stream/cancel RPCs over a single
 * loopback RFC 6455 WebSocket to RemoteRelayServer.
 */

function installNativeRemoteTransport() {
  if (typeof window === 'undefined') return;
  if (!window.__APP_CONFIG__ || !window.__APP_CONFIG__.isRemoteControl) return;
  var target = window.__AG_REMOTE_TARGET__;
  if (!target || !target.wsUrl || !target.uuid) return;
  if (window.__AG_REMOTE_TRANSPORT_INSTALLED__) return;
  window.__AG_REMOTE_TRANSPORT_INSTALLED__ = true;

  var sessionId = String(target.sessionId || ('agy-rc-' + Date.now()));
  var channel = new MessageChannel();
  var hostPort = channel.port1;
  var clientPort = channel.port2;
  var handshakeSent = false;

  var ws = null;
  var wsConnecting = false;
  var reconnectDelayMs = 500;
  var pendingQueue = [];
  var inflightIds = {};
  var hasReceivedData = false;
  var consecutiveNetErrors = 0;
  var consecutiveWsDrops = 0;

  function uint8ToBase64(bytes) {
    if (!bytes || !bytes.length) return '';
    var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
    var CHUNK = 0x8000;
    var parts = [];
    for (var i = 0; i < u8.length; i += CHUNK) {
      parts.push(String.fromCharCode.apply(null, u8.subarray(i, i + CHUNK)));
    }
    return btoa(parts.join(''));
  }

  function base64ToUint8(b64) {
    if (!b64) return new Uint8Array(0);
    var bin = atob(b64);
    var len = bin.length;
    var out = new Uint8Array(len);
    for (var i = 0; i < len; i++) {
      out[i] = bin.charCodeAt(i);
    }
    return out;
  }

  function postToMainJs(payload, transferables) {
    try {
      if (transferables && transferables.length) {
        hostPort.postMessage(payload, transferables);
      } else {
        hostPort.postMessage(payload);
      }
    } catch (e) {
      try {
        hostPort.postMessage(payload);
      } catch (_) {}
    }
  }

  function failAllInflight(reason) {
    var ids = Object.keys(inflightIds);
    inflightIds = {};
    for (var i = 0; i < ids.length; i++) {
      var callId = Number(ids[i]);
      postToMainJs({
        sessionId: sessionId,
        id: callId,
        kind: 'error',
        status: 503,
        canonicalCode: 14,
        errorText: reason || 'Remote relay connection closed'
      });
    }
  }

  function flushPendingQueue() {
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    while (pendingQueue.length > 0 && ws.readyState === WebSocket.OPEN) {
      var item = pendingQueue.shift();
      try {
        ws.send(item);
      } catch (_) {
        pendingQueue.unshift(item);
        break;
      }
    }
  }

  function ensureWebSocket() {
    if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    if (wsConnecting) return;
    wsConnecting = true;
    try {
      var socket = new WebSocket(target.wsUrl);
      ws = socket;

      socket.onopen = function () {
        wsConnecting = false;
        reconnectDelayMs = 500;
        consecutiveWsDrops = 0;
        flushPendingQueue();
      };

      socket.onmessage = function (ev) {
        if (!ev || typeof ev.data !== 'string') return;
        var msg;
        try {
          msg = JSON.parse(ev.data);
        } catch (_) {
          return;
        }
        if (!msg || typeof msg.id !== 'number') return;
        var id = msg.id;

        if (msg.type === 'data') {
          if (!hasReceivedData) {
            hasReceivedData = true;
            if (typeof window.__agRemoteOnTransportReady === 'function') {
              try { window.__agRemoteOnTransportReady(); } catch (_) {}
            }
          }
          consecutiveNetErrors = 0;
          var chunk = base64ToUint8(msg.chunkB64 || '');
          var resp = {
            sessionId: sessionId,
            id: id,
            kind: 'data',
            chunk: chunk
          };
          if (msg.headers && typeof msg.headers === 'object') {
            resp.headers = msg.headers;
          }
          // Unary calls settle on first data frame; streams keep id until done/error
          if (inflightIds[id] === 'unary') {
            delete inflightIds[id];
          }
          if (chunk.buffer && chunk.byteOffset === 0 && chunk.byteLength === chunk.buffer.byteLength && chunk.byteLength > 0) {
            postToMainJs(resp, [chunk.buffer]);
          } else {
            postToMainJs(resp);
          }
        } else if (msg.type === 'done') {
          delete inflightIds[id];
          postToMainJs({
            sessionId: sessionId,
            id: id,
            kind: 'done'
          });
        } else if (msg.type === 'error') {
          delete inflightIds[id];
          var st = typeof msg.status === 'number' ? msg.status : 500;
          var errMsg = {
            sessionId: sessionId,
            id: id,
            kind: 'error',
            status: st,
            errorText: msg.errorText || 'Remote relay error'
          };
          if (typeof msg.canonicalCode === 'number' && msg.canonicalCode >= 1 && msg.canonicalCode <= 16) {
            errMsg.canonicalCode = msg.canonicalCode;
          }
          if (st === 404 || st === 503 || st === 504 || errMsg.canonicalCode === 5 || errMsg.canonicalCode === 14) {
            consecutiveNetErrors++;
            if ((!hasReceivedData && consecutiveNetErrors >= 2) || consecutiveNetErrors >= 4) {
              if (typeof window.__agRemoteOnTransportError === 'function') {
                try { window.__agRemoteOnTransportError(errMsg.errorText); } catch (_) {}
              }
            }
          }
          postToMainJs(errMsg);
        }
      };

      socket.onerror = function () {
        wsConnecting = false;
      };

      socket.onclose = function () {
        wsConnecting = false;
        if (ws === socket) {
          ws = null;
        }
        consecutiveWsDrops++;
        if (consecutiveWsDrops >= 2 && typeof window.__agRemoteOnTransportError === 'function') {
          try {
            window.__agRemoteOnTransportError('Relay connection to Desktop lost or Desktop is offline.');
          } catch (_) {}
        }
        failAllInflight('Remote Desktop relay connection interrupted; reconnecting...');
        var delay = reconnectDelayMs;
        reconnectDelayMs = Math.min(reconnectDelayMs * 2, 3000);
        setTimeout(ensureWebSocket, delay);
      };
    } catch (_) {
      wsConnecting = false;
      setTimeout(ensureWebSocket, 1000);
    }
  }

  function sendOverWs(payloadObj) {
    var serialized = JSON.stringify(payloadObj);
    if (ws && ws.readyState === WebSocket.OPEN) {
      try {
        ws.send(serialized);
        return;
      } catch (_) {}
    }
    pendingQueue.push(serialized);
    ensureWebSocket();
  }

  hostPort.onmessage = function (ev) {
    var msg = ev && ev.data;
    if (!msg || typeof msg !== 'object') return;
    if (msg.sessionId && msg.sessionId !== sessionId) return;
    var id = msg.id;
    if (typeof id !== 'number') return;

    if (msg.kind === 'cancel') {
      delete inflightIds[id];
      sendOverWs({ type: 'cancel', id: id });
      return;
    }

    if (msg.kind === 'unary' || msg.kind === 'stream') {
      inflightIds[id] = msg.kind;
      sendOverWs({
        type: msg.kind,
        id: id,
        targetUuid: target.uuid,
        path: msg.path || '',
        headers: msg.headers || {},
        bodyB64: uint8ToBase64(msg.body)
      });
    }
  };

  function dispatchInitialConfig() {
    if (handshakeSent) return;
    handshakeSent = true;
    ensureWebSocket();
    try {
      window.postMessage({
        type: 'INITIAL_CONFIG',
        parentOrigin: window.location.origin,
        initialPath: '/',
        isByoa: false,
        remoteControlVersion: 'v2',
        messagePortEnabled: true,
        binaryUnaryEnabled: false,
        voiceTransportEnabled: false,
        portSessionId: sessionId
      }, '*', [clientPort]);
    } catch (e) {
      console.error('[AgyRemoteTransport] Failed to dispatch INITIAL_CONFIG:', e);
    }
  }

  // Intercept window.addEventListener before main.js executes so we hand over
  // clientPort at the exact moment XChannelTransport (c0d) registers its listener.
  var origAddEventListener = window.addEventListener.bind(window);
  window.addEventListener = function (type, listener, options) {
    var res = origAddEventListener(type, listener, options);
    if (!handshakeSent && type === 'message' && typeof listener === 'function') {
      try {
        var src = Function.prototype.toString.call(listener);
        if (src.indexOf('INITIAL_CONFIG') !== -1) {
          Promise.resolve().then(dispatchInitialConfig);
        }
      } catch (_) {}
    }
    return res;
  };

  // Start loopback WebSocket immediately so it is warm by the time main.js sends its first RPC.
  ensureWebSocket();

  // Safety fallback in case c0d listener was wrapped/bound indirectly
  setTimeout(function () {
    if (!handshakeSent) {
      dispatchInitialConfig();
    }
  }, 1500);
}

installNativeRemoteTransport();

/**
 * patches/remote_desktop/config.js - Unified native bridge wrappers & QR/UUID
 * parsing for both Android (window.Android) and Desktop (window.AgyRemoteBridge)
 * workspaces.
 */

var REMOTE_LOCAL_KEY = 'ag_remote_desktop_config';
var remoteInstancePending = {};
var remoteInstanceReqSeq = 0;

function isRemoteWorkspace() {
  return !!(window.__APP_CONFIG__ && window.__APP_CONFIG__.isRemoteControl);
}

function getActiveBridge() {
  if (isRemoteWorkspace() && window.AgyRemoteBridge) {
    return {
      kind: 'remote',
      api: window.AgyRemoteBridge,
      token: window.__AG_REMOTE_BRIDGE_TOKEN__ || ''
    };
  }
  if (window.Android) {
    return {
      kind: 'local',
      api: window.Android,
      token: window.__AG_NATIVE_BRIDGE_TOKEN__ || ''
    };
  }
  if (window.AgyRemoteBridge) {
    return {
      kind: 'remote',
      api: window.AgyRemoteBridge,
      token: window.__AG_REMOTE_BRIDGE_TOKEN__ || ''
    };
  }
  return { kind: 'none', api: null, token: '' };
}

function getWorkspaceState() {
  var b = getActiveBridge();
  try {
    if (b.api) {
      var raw = null;
      if (b.kind === 'remote' && typeof b.api.getWorkspaceState === 'function') {
        raw = b.api.getWorkspaceState(b.token);
      } else if (typeof b.api.getRemoteWorkspaceState === 'function') {
        raw = b.api.getRemoteWorkspaceState(b.token);
      }
      if (raw) {
        var parsed = JSON.parse(raw);
        if (parsed && parsed.ok !== false) {
          return {
            activeWorkspace: parsed.activeWorkspace || (isRemoteWorkspace() ? 'desktop' : 'local'),
            connected: !!parsed.connected,
            uuid: parsed.uuid || '',
            name: parsed.name || ''
          };
        }
      }
    }
  } catch (_) {}
  var target = window.__AG_REMOTE_TARGET__;
  if (isRemoteWorkspace() && target) {
    return {
      activeWorkspace: 'desktop',
      connected: true,
      uuid: target.uuid || '',
      name: target.name || 'Desktop'
    };
  }
  return {
    activeWorkspace: 'local',
    connected: false,
    uuid: '',
    name: ''
  };
}

function loadRemoteConfig() {
  var b = getActiveBridge();
  try {
    if (b.api && typeof b.api.getRemoteConfig === 'function') {
      var raw = b.api.getRemoteConfig(b.token);
      var parsed = JSON.parse(raw || '{}');
      if (parsed && Array.isArray(parsed.desktops)) {
        return {
          openInApp: true,
          lastUuid: parsed.lastUuid || '',
          desktops: parsed.desktops
        };
      }
    }
  } catch (_) {}
  try {
    var cached = JSON.parse(localStorage.getItem(REMOTE_LOCAL_KEY) || '{}');
    return {
      openInApp: true,
      lastUuid: cached.lastUuid || '',
      desktops: Array.isArray(cached.desktops) ? cached.desktops : []
    };
  } catch (_) {
    return { openInApp: true, lastUuid: '', desktops: [] };
  }
}

function saveRemoteDesktop(entry) {
  var payload = JSON.stringify(entry || {});
  var b = getActiveBridge();
  try {
    if (b.api && typeof b.api.saveRemoteDesktop === 'function') {
      var res = JSON.parse(b.api.saveRemoteDesktop(b.token, payload) || '{}');
      if (res && res.ok) return res;
    }
  } catch (_) {}
  var cfg = loadRemoteConfig();
  cfg.desktops.unshift(entry);
  try { localStorage.setItem(REMOTE_LOCAL_KEY, JSON.stringify(cfg)); } catch (_) {}
  return cfg;
}

function deleteRemoteDesktop(id) {
  var b = getActiveBridge();
  try {
    if (b.api && typeof b.api.deleteRemoteDesktop === 'function') {
      var res = JSON.parse(b.api.deleteRemoteDesktop(b.token, String(id || '')) || '{}');
      if (res && res.ok) return res;
    }
  } catch (_) {}
  var cfg = loadRemoteConfig();
  cfg.desktops = cfg.desktops.filter(function (d) { return d && d.id !== id; });
  try { localStorage.setItem(REMOTE_LOCAL_KEY, JSON.stringify(cfg)); } catch (_) {}
  return cfg;
}

function connectRemoteDesktop(uuidOrUrl, name) {
  var b = getActiveBridge();
  try {
    if (b.kind === 'remote' && b.api && typeof b.api.connectDesktop === 'function') {
      return !!b.api.connectDesktop(b.token, String(uuidOrUrl || ''), String(name || 'Desktop'));
    }
    if (b.api && typeof b.api.connectRemoteDesktop === 'function') {
      return !!b.api.connectRemoteDesktop(b.token, String(uuidOrUrl || ''), String(name || 'Desktop'));
    }
  } catch (_) {}
  return false;
}

function switchToLocalWorkspace() {
  var b = getActiveBridge();
  try {
    if (b.kind === 'remote' && b.api && typeof b.api.switchToLocal === 'function') {
      b.api.switchToLocal(b.token);
      return true;
    }
    if (b.api && typeof b.api.switchToLocalWorkspace === 'function') {
      b.api.switchToLocalWorkspace(b.token);
      return true;
    }
  } catch (_) {}
  return false;
}

function disconnectRemoteDesktop() {
  var b = getActiveBridge();
  try {
    if (b.kind === 'remote' && b.api && typeof b.api.disconnectDesktop === 'function') {
      b.api.disconnectDesktop(b.token);
      return true;
    }
    if (b.api && typeof b.api.disconnectRemoteDesktop === 'function') {
      b.api.disconnectRemoteDesktop(b.token);
      return true;
    }
  } catch (_) {}
  return false;
}

window.__onAgRemoteInstancesResult = function (requestId, data) {
  var cb = remoteInstancePending[requestId];
  if (cb) {
    delete remoteInstancePending[requestId];
    cb(data || { ok: false, instances: [] });
  }
};

function fetchOnlineDesktopInstances() {
  return new Promise(function (resolve) {
    var b = getActiveBridge();
    if (!b.api || typeof b.api.fetchRemoteInstancesAsync !== 'function') {
      resolve({ ok: false, error: 'Native remote discovery unavailable', instances: [] });
      return;
    }
    var reqId = 'rc-inst-' + (++remoteInstanceReqSeq) + '-' + Date.now();
    var timer = setTimeout(function () {
      if (remoteInstancePending[reqId]) {
        delete remoteInstancePending[reqId];
        resolve({ ok: false, error: 'Discovery timed out', instances: [] });
      }
    }, 15000);
    remoteInstancePending[reqId] = function (data) {
      clearTimeout(timer);
      resolve(data);
    };
    try {
      b.api.fetchRemoteInstancesAsync(b.token, reqId);
    } catch (e) {
      clearTimeout(timer);
      delete remoteInstancePending[reqId];
      resolve({ ok: false, error: (e && e.message) || 'Failed to query instances', instances: [] });
    }
  });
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
      } else if (obj && typeof obj.uuid === 'string') {
        text = obj.uuid.trim();
      }
    } catch (_) {}
  }

  // Recursively unwrap antigravity://?url=... and accounts.google.com/AccountChooser?Email=...&continue=...
  for (var hop = 0; hop < 4; hop++) {
    if (text.indexOf('antigravity://') === 0) {
      try {
        var deep = new URL(text);
        var inner = deep.searchParams.get('url');
        if (inner && inner.trim()) {
          text = inner.trim();
          continue;
        }
      } catch (_) {}
      break;
    }
    if (/^https?:\/\//i.test(text)) {
      try {
        var wrapper = new URL(text);
        var nextUrl = wrapper.searchParams.get('continue') || wrapper.searchParams.get('url');
        if (nextUrl && /^https?:\/\//i.test(nextUrl.trim())) {
          text = nextUrl.trim();
          continue;
        }
      } catch (_) {}
    }
    break;
  }

  // Accept bare instance UUID directly
  if (/^[a-zA-Z0-9_-]{8,128}$/.test(text)) {
    return {
      url: 'https://antigravity.google/remote/r/' + encodeURIComponent(text),
      instanceId: text,
      uuid: text,
      name: 'Desktop (' + text.slice(0, 8) + ')'
    };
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
    if (!instanceId) return null;

    var shortId = instanceId.slice(0, 8);
    return {
      url: u.toString(),
      instanceId: instanceId,
      uuid: instanceId,
      name: 'Desktop (' + shortId + ')'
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
 * patches/remote_desktop/styles.js - Native Antigravity token-matched styles
 * for Remote Settings modal, Workspace Switcher, status indicators, and overlay.
 */

var REMOTE_STYLE_ID = 'agy-remote-desktop-styles';

function ensureRemoteStyles() {
  if (document.getElementById(REMOTE_STYLE_ID)) return;
  var style = document.createElement('style');
  style.id = REMOTE_STYLE_ID;
  style.textContent = [
    '.agy-remote-dot {',
    '  width: 6px; height: 6px; border-radius: 999px; flex-shrink: 0;',
    '  display: inline-block; background: var(--muted-foreground, #6e6e6e);',
    '}',
    '.agy-remote-dot-online { background: var(--success, #22c55e); }',
    '.agy-remote-dot-idle { background: var(--warning, #f59e0b); }',
    '.agy-remote-dot-offline { background: var(--muted-foreground, #6e6e6e); }',
    '.agy-remote-pill {',
    '  display: inline-flex; align-items: center; gap: 4px; flex-shrink: 0;',
    '  font-size: var(--text-xs, 11px); font-weight: 600; line-height: 1.2;',
    '  padding: 2px 7px; border-radius: 999px; white-space: nowrap;',
    '}',
    '.agy-remote-pill-online { background: color-mix(in srgb, var(--success, #22c55e) 14%, transparent); color: var(--success, #22c55e); }',
    '.agy-remote-pill-idle { background: color-mix(in srgb, var(--warning, #f59e0b) 14%, transparent); color: var(--warning, #f59e0b); }',
    '.agy-remote-pill-offline { background: var(--secondary, rgba(128,128,128,0.14)); color: var(--muted-foreground, #8e8e93); }',
    /* Workspace Switcher inside Remote Settings modal */
    '.agy-remote-ws-switch {',
    '  display: flex; align-items: center; gap: 4px; padding: 3px;',
    '  border-radius: var(--radius-lg, 10px);',
    '  background: var(--secondary, rgba(128,128,128,0.12));',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '}',
    '.agy-remote-ws-tab {',
    '  appearance: none; border: 1px solid transparent; background: transparent;',
    '  flex: 1; min-width: 0; display: inline-flex; align-items: center; justify-content: center; gap: 5px;',
    '  height: 30px; padding: 0 8px; border-radius: var(--radius-md, 7px);',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.25; cursor: pointer;',
    '  color: var(--muted-foreground, #8e8e93); font-family: inherit;',
    '  transition: background 140ms ease, color 140ms ease, border-color 140ms ease;',
    '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; box-sizing: border-box;',
    '}',
    '.agy-remote-ws-tab:disabled { opacity: 0.48; cursor: not-allowed; }',
    '.agy-remote-ws-tab-active {',
    '  background: var(--background, #101010);',
    '  color: var(--foreground, #cccccc);',
    '  border-color: var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '}',
    '.agy-remote-ws-tab-desktop-active {',
    '  background: color-mix(in srgb, var(--primary, #007acc) 15%, transparent);',
    '  color: var(--primary, #007acc);',
    '  border-color: color-mix(in srgb, var(--primary, #007acc) 38%, transparent);',
    '}',
    /* Inline settings card & modal */
    '.agy-remote-inline-card {',
    '  width: 100%; box-sizing: border-box;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  background: var(--card, rgba(128,128,128,0.06));',
    '  border-radius: var(--radius-lg, 10px);',
    '  padding: 12px 14px; margin-bottom: 12px;',
    '}',
    '.agy-remote-backdrop {',
    '  position: fixed; inset: 0; z-index: 99998;',
    '  background: rgba(0, 0, 0, 0.56);',
    '  backdrop-filter: blur(4px); -webkit-backdrop-filter: blur(4px);',
    '  display: flex; align-items: center; justify-content: center;',
    '  padding: 12px; box-sizing: border-box;',
    '}',
    '.agy-remote-modal {',
    '  width: 100%; max-width: 540px; max-height: min(calc(var(--agy-vvh, 100vh) - 20px), 740px);',
    '  display: flex; flex-direction: column; overflow: hidden;',
    '  border-radius: var(--radius-xl, 12px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.25)));',
    '  background: var(--background, #101010);',
    '  color: var(--foreground, #cccccc);',
    '  box-shadow: 0 18px 44px rgba(0, 0, 0, 0.42);',
    '  font-family: inherit;',
    '}',
    '@media (max-width: 640px) {',
    '  .agy-remote-backdrop { align-items: flex-end; padding: 0; }',
    '  .agy-remote-modal {',
    '    max-width: 100%; max-height: calc(var(--agy-vvh, 100vh) - 10px);',
    '    border-radius: var(--radius-2xl, 16px) var(--radius-2xl, 16px) 0 0;',
    '    border-bottom: none;',
    '    padding-bottom: env(safe-area-inset-bottom, 0px);',
    '  }',
    '}',
    '.agy-remote-header {',
    '  display: flex; align-items: center; justify-content: space-between; gap: 10px;',
    '  padding: 10px 14px; border-bottom: 1px solid var(--border, rgba(128,128,128,0.18));',
    '}',
    '.agy-remote-title { font-size: var(--text-base, 14px); font-weight: 600; line-height: 1.3; margin: 0; }',
    '.agy-remote-body {',
    '  padding: 12px 14px; overflow-y: auto; -webkit-overflow-scrolling: touch;',
    '  display: flex; flex-direction: column; gap: 10px; flex: 1;',
    '}',
    '.agy-remote-section-hdr {',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px;',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.3;',
    '  color: var(--foreground, inherit);',
    '}',
    '.agy-remote-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; min-width: 0; }',
    '.agy-remote-pair-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 6px; width: 100%; }',
    '.agy-remote-manual-row { display: flex; align-items: center; gap: 6px; width: 100%; min-width: 0; }',
    '.agy-remote-btn {',
    '  appearance: none; border-radius: var(--radius-md, 7px);',
    '  height: 30px; padding: 0 10px;',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.25;',
    '  font-family: inherit; cursor: pointer; white-space: nowrap; flex-shrink: 0;',
    '  display: inline-flex; align-items: center; justify-content: center; gap: 5px;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.28)));',
    '  background: var(--secondary, rgba(128,128,128,0.14));',
    '  color: var(--foreground, inherit); box-sizing: border-box;',
    '}',
    '.agy-remote-btn:disabled { opacity: 0.48; cursor: not-allowed; }',
    '.agy-remote-btn-primary {',
    '  background: var(--primary, #007acc);',
    '  border-color: var(--primary, #007acc);',
    '  color: var(--primary-foreground, #ffffff);',
    '}',
    '.agy-remote-btn-danger {',
    '  background: color-mix(in srgb, var(--error, #ef4444) 12%, transparent);',
    '  border-color: color-mix(in srgb, var(--error, #ef4444) 35%, transparent);',
    '  color: var(--error, #ef4444);',
    '}',
    '.agy-remote-input {',
    '  flex: 1; min-width: 0; width: 100%; height: 32px; padding: 0 10px;',
    '  border-radius: var(--radius-md, 7px); box-sizing: border-box;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.28)));',
    '  background: var(--card, transparent); color: var(--foreground, inherit);',
    '  font-size: var(--text-sm, 12px); font-family: inherit; outline: none;',
    '}',
    '.agy-remote-input:focus { border-color: var(--primary, #007acc); }',
    '.agy-remote-scanner-box {',
    '  position: relative; width: 100%; aspect-ratio: 4 / 3; max-height: 240px;',
    '  background: #020617; border-radius: var(--radius-lg, 10px); overflow: hidden;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.28)));',
    '}',
    '.agy-remote-scanner-video { width: 100%; height: 100%; object-fit: cover; display: block; }',
    '.agy-remote-reticle {',
    '  position: absolute; inset: 16%; pointer-events: none;',
    '  border: 2px solid var(--primary, #007acc); border-radius: 12px;',
    '  box-shadow: 0 0 0 9999px rgba(0,0,0,0.35);',
    '}',
    '.agy-remote-card {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '  border-radius: var(--radius-lg, 9px); padding: 10px 11px;',
    '  display: flex; flex-direction: column; gap: 8px; box-sizing: border-box;',
    '}',
    '.agy-remote-card-top {',
    '  display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; min-width: 0;',
    '}',
    '.agy-remote-card-name {',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.35;',
    '  word-break: break-word; min-width: 0; flex: 1;',
    '}',
    '.agy-remote-card-bottom {',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; min-width: 0;',
    '}',
    '.agy-remote-card-id {',
    '  font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93);',
    '  font-family: var(--font-mono, monospace); overflow: hidden; text-overflow: ellipsis;',
    '  white-space: nowrap; min-width: 0; flex: 1 1 130px;',
    '}',
    '.agy-remote-card-active {',
    '  border-color: color-mix(in srgb, var(--primary, #007acc) 55%, transparent);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 10%, transparent);',
    '}',
    '.agy-remote-card-offline { opacity: 0.65; }',
    '.agy-remote-error-box {',
    '  border: 1px solid color-mix(in srgb, var(--error, #ef4444) 40%, transparent);',
    '  background: color-mix(in srgb, var(--error, #ef4444) 12%, transparent);',
    '  color: var(--error, #ef4444);',
    '  border-radius: var(--radius-md, 8px); padding: 8px 10px;',
    '  font-size: var(--text-xs, 11px); line-height: 1.45;',
    '}',
    '.agy-remote-auth-notice {',
    '  border: 1px solid color-mix(in srgb, var(--warning, #f59e0b) 40%, transparent);',
    '  background: color-mix(in srgb, var(--warning, #f59e0b) 10%, transparent);',
    '  color: var(--foreground, inherit);',
    '  border-radius: var(--radius-md, 8px); padding: 8px 10px;',
    '  font-size: var(--text-xs, 11px); line-height: 1.45;',
    '}',
    '.agy-remote-hint {',
    '  font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); line-height: 1.4;',
    '}',
    /* In-Desktop loading & offline recovery overlay */
    '.agy-remote-status-overlay {',
    '  position: fixed; inset: 0; z-index: 99990;',
    '  background: var(--background, #101010);',
    '  color: var(--foreground, #cccccc);',
    '  display: flex; align-items: center; justify-content: center;',
    '  padding: 18px; box-sizing: border-box; font-family: inherit;',
    '}',
    '.agy-remote-status-card {',
    '  width: 100%; max-width: 360px;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  background: var(--card, #191919);',
    '  border-radius: var(--radius-xl, 12px); padding: 18px 16px;',
    '  display: flex; flex-direction: column; align-items: center; text-align: center; gap: 10px;',
    '}',
    '.agy-remote-spinner {',
    '  width: 24px; height: 24px; border-radius: 999px;',
    '  border: 2.5px solid var(--border, rgba(128,128,128,0.25));',
    '  border-top-color: var(--primary, #007acc);',
    '  animation: agySpin 0.85s linear infinite;',
    '}',
    '@keyframes agySpin { to { transform: rotate(360deg); } }',
    /* Clean patched Desktop top-bar instance selector */
    '[data-testid="instance-selector-trigger"][data-agy-instance-trigger-patched="1"] {',
    '  display: inline-flex !important;',
    '  align-items: center !important;',
    '  gap: 5px !important;',
    '  height: 28px !important;',
    '  max-width: 165px !important;',
    '  padding: 0 9px !important;',
    '  border-radius: var(--radius-md, 7px) !important;',
    '  font-size: var(--text-xs, 11.5px) !important;',
    '  font-weight: 500 !important;',
    '  line-height: 1 !important;',
    '}',
    '.agy-remote-topbar-name {',
    '  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0;',
    '}',
    '.agy-remote-topbar-chev { font-size: 10px; opacity: 0.65; flex-shrink: 0; }'
  ].join('\n');
  (document.head || document.documentElement).appendChild(style);
}

/**
 * patches/remote_desktop/switcher.js - Workspace state tracking, subtle Remote
 * nav status dot, and in-Desktop loading & offline-recovery overlay.
 *
 * Workspace switching itself lives inside Settings -> Remote (modal.js); no
 * floating badge or sidebar switcher bar is injected.
 */

var REMOTE_OVERLAY_ID = 'agy-remote-status-overlay';
var currentWorkspaceState = getWorkspaceState();
var remoteBootResolved = false;
var remoteBootTimer = null;

function removeLegacyFloatingBadge() {
  var old = document.getElementById('agy-ws-floating-badge');
  if (old && old.parentNode) {
    old.parentNode.removeChild(old);
  }
}

function patchDesktopInstanceTrigger() {
  removeLegacyFloatingBadge();
  if (!isRemoteWorkspace()) return;

  var trigger = document.querySelector('[data-testid="instance-selector-trigger"]');
  if (!trigger) return;

  var st = currentWorkspaceState || getWorkspaceState();
  var target = window.__AG_REMOTE_TARGET__;
  var label = (st && st.name) || (target && target.name) || 'Desktop';

  if (trigger.getAttribute('data-agy-instance-trigger-patched') !== '1'
      || trigger.getAttribute('data-agy-instance-name') !== label) {
    ensureRemoteStyles();
    trigger.setAttribute('data-agy-instance-trigger-patched', '1');
    trigger.setAttribute('data-agy-instance-name', label);
    trigger.setAttribute('title', 'Connected Desktop: ' + label);
    trigger.innerHTML = '';

    var dot = document.createElement('span');
    dot.className = 'agy-remote-dot agy-remote-dot-online';
    var txt = document.createElement('span');
    txt.className = 'agy-remote-topbar-name';
    txt.textContent = label;
    var chev = document.createElement('span');
    chev.className = 'agy-remote-topbar-chev';
    chev.textContent = '▾';

    trigger.appendChild(dot);
    trigger.appendChild(txt);
    trigger.appendChild(chev);
  }

  if (trigger.getAttribute('data-agy-instance-click-bound') !== '1') {
    trigger.setAttribute('data-agy-instance-click-bound', '1');
    trigger.addEventListener('click', function (ev) {
      ev.preventDefault();
      ev.stopPropagation();
      if (typeof ev.stopImmediatePropagation === 'function') {
        ev.stopImmediatePropagation();
      }
      openRemoteModal(false);
    }, true);
  }
}

function updateRemoteNavIndicators() {
  var st = currentWorkspaceState || getWorkspaceState();
  var connected = !!st.connected && !!st.uuid;
  var navItems = document.querySelectorAll('[data-testid="settings-nav-item-Remote"]');
  for (var i = 0; i < navItems.length; i++) {
    var btn = navItems[i];
    var dot = btn.querySelector('[data-agy-remote-nav-dot]');
    if (connected) {
      if (!dot) {
        ensureRemoteStyles();
        dot = document.createElement('span');
        dot.setAttribute('data-agy-remote-nav-dot', '1');
        dot.className = 'agy-remote-dot agy-remote-dot-online';
        dot.style.marginLeft = 'auto';
        btn.appendChild(dot);
      }
    } else if (dot && dot.parentNode) {
      dot.parentNode.removeChild(dot);
    }
  }
}

function hideRemoteStatusOverlay() {
  remoteBootResolved = true;
  if (remoteBootTimer) {
    clearTimeout(remoteBootTimer);
    remoteBootTimer = null;
  }
  var el = document.getElementById(REMOTE_OVERLAY_ID);
  if (el && el.parentNode) {
    el.parentNode.removeChild(el);
  }
}

function renderRemoteStatusOverlay(mode, detailText) {
  if (!isRemoteWorkspace() || !document.body) return;
  ensureRemoteStyles();

  var st = currentWorkspaceState || getWorkspaceState();
  var targetName = (st && st.name) ? st.name : 'Desktop';

  var overlay = document.getElementById(REMOTE_OVERLAY_ID);
  if (!overlay) {
    overlay = document.createElement('div');
    overlay.id = REMOTE_OVERLAY_ID;
    overlay.className = 'agy-remote-status-overlay';
    document.body.appendChild(overlay);
  }
  overlay.innerHTML = '';

  var card = document.createElement('div');
  card.className = 'agy-remote-status-card';

  if (mode === 'loading') {
    var spinner = document.createElement('div');
    spinner.className = 'agy-remote-spinner';
    card.appendChild(spinner);

    var title = document.createElement('div');
    title.style.fontSize = 'var(--text-base, 14px)';
    title.style.fontWeight = '600';
    title.textContent = 'Connecting to ' + targetName + '...';
    card.appendChild(title);

    var hint = document.createElement('div');
    hint.className = 'agy-remote-hint';
    hint.textContent = 'Loading projects and conversations from Desktop, isolated from Android.';
    card.appendChild(hint);

    var actions = document.createElement('div');
    actions.className = 'agy-remote-row';
    actions.style.justifyContent = 'center';
    actions.style.marginTop = '4px';
    var backBtn = document.createElement('button');
    backBtn.type = 'button';
    backBtn.className = 'agy-remote-btn';
    backBtn.textContent = 'Back to Android';
    backBtn.addEventListener('click', function () {
      switchToLocalWorkspace();
    });
    actions.appendChild(backBtn);
    card.appendChild(actions);
  } else {
    var errTitle = document.createElement('div');
    errTitle.style.fontSize = 'var(--text-base, 14px)';
    errTitle.style.fontWeight = '600';
    errTitle.textContent = 'Disconnected from ' + targetName;
    card.appendChild(errTitle);

    var errMsg = document.createElement('div');
    errMsg.className = 'agy-remote-hint';
    errMsg.textContent = detailText || 'Desktop is offline or Remote Control is disabled.';
    card.appendChild(errMsg);

    var errActions = document.createElement('div');
    errActions.className = 'agy-remote-row';
    errActions.style.justifyContent = 'center';
    errActions.style.marginTop = '6px';

    var retryBtn = document.createElement('button');
    retryBtn.type = 'button';
    retryBtn.className = 'agy-remote-btn agy-remote-btn-primary';
    retryBtn.textContent = 'Retry';
    retryBtn.addEventListener('click', function () {
      remoteBootResolved = false;
      renderRemoteStatusOverlay('loading', '');
      window.location.reload();
    });

    var androidBtn = document.createElement('button');
    androidBtn.type = 'button';
    androidBtn.className = 'agy-remote-btn';
    androidBtn.textContent = 'Back to Android';
    androidBtn.addEventListener('click', function () {
      switchToLocalWorkspace();
    });

    errActions.appendChild(retryBtn);
    errActions.appendChild(androidBtn);
    card.appendChild(errActions);
  }

  overlay.appendChild(card);
}

function initRemoteBootOverlay() {
  if (!isRemoteWorkspace()) return;
  if (remoteBootResolved) return;
  if (document.querySelector('[data-testid="conversation-list-sidebar"]')) {
    hideRemoteStatusOverlay();
    return;
  }
  renderRemoteStatusOverlay('loading', '');
  if (!remoteBootTimer) {
    remoteBootTimer = setTimeout(function () {
      if (!remoteBootResolved && !document.querySelector('[data-testid="conversation-list-sidebar"]')) {
        renderRemoteStatusOverlay('error',
          'Desktop did not respond (it may be offline or disconnected).');
      }
    }, 12000);
  }
}

window.__agRemoteOnTransportReady = function () {
  hideRemoteStatusOverlay();
};

window.__agRemoteOnTransportError = function (msg) {
  if (!isRemoteWorkspace()) return;
  if (remoteBootTimer) {
    clearTimeout(remoteBootTimer);
    remoteBootTimer = null;
  }
  renderRemoteStatusOverlay('error', msg);
};

window.__onAgWorkspaceState = function (state) {
  if (state && typeof state === 'object') {
    currentWorkspaceState = {
      activeWorkspace: state.activeWorkspace || (isRemoteWorkspace() ? 'desktop' : 'local'),
      connected: !!state.connected,
      uuid: state.uuid || '',
      name: state.name || ''
    };
  } else {
    currentWorkspaceState = getWorkspaceState();
  }
  updateRemoteNavIndicators();
  patchDesktopInstanceTrigger();
  if (typeof window.__agOnRemoteModalWorkspaceRefresh === 'function') {
    try { window.__agOnRemoteModalWorkspaceRefresh(); } catch (_) {}
  }
};

/**
 * patches/remote_desktop/modal.js - Settings -> Remote Workspace Switcher,
 * Online Desktops discovery (with strict offline guards), Saved Desktops, and QR pairing.
 */

var activeStream = null;
var scanTimer = null;
var activeRemoteSwipeCtrl = null;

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
  if (activeRemoteSwipeCtrl) {
    try { activeRemoteSwipeCtrl.destroy(); } catch (_) {}
    activeRemoteSwipeCtrl = null;
  }
  window.__onAgRemoteConnectResult = null;
  window.__agOnRemoteModalWorkspaceRefresh = null;
  var el = document.querySelector('.agy-remote-backdrop');
  if (el && el.parentNode) {
    el.parentNode.removeChild(el);
    return true;
  }
  return false;
}

function sortInstancesByStatus(list) {
  var rank = { online: 0, idle: 1, offline: 2, unknown: 3 };
  return (list || []).slice().sort(function (a, b) {
    var ra = rank[a && a.status] !== undefined ? rank[a.status] : 3;
    var rb = rank[b && b.status] !== undefined ? rank[b.status] : 3;
    if (ra !== rb) return ra - rb;
    return String((a && a.name) || '').localeCompare(String((b && b.name) || ''));
  });
}

function openRemoteModal(autoStartScanner) {
  ensureRemoteStyles();
  closeRemoteModal();

  var cfg = loadRemoteConfig();
  var wsState = getWorkspaceState();
  var scannerOpen = !!autoStartScanner;
  var connectingUuid = '';
  var connectError = '';
  var discoveryState = {
    loading: true,
    authRequired: false,
    error: '',
    instances: []
  };

  var backdrop = document.createElement('div');
  backdrop.className = 'agy-remote-backdrop';
  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop) {
      if (activeRemoteSwipeCtrl) activeRemoteSwipeCtrl.dismissAnimated();
      else closeRemoteModal();
    }
  });

  var modal = document.createElement('div');
  modal.className = 'agy-remote-modal';

  var handle = document.createElement('div');
  handle.className = 'agy-sheet-handle';
  handle.title = 'Swipe down to dismiss';
  var handlePill = document.createElement('div');
  handlePill.className = 'agy-sheet-handle-pill';
  handle.appendChild(handlePill);
  modal.appendChild(handle);

  var header = document.createElement('div');
  header.className = 'agy-remote-header';
  var title = document.createElement('h2');
  title.className = 'agy-remote-title';
  title.textContent = 'Remote Desktop';
  header.appendChild(title);
  modal.appendChild(header);

  var body = document.createElement('div');
  body.className = 'agy-remote-body';
  modal.appendChild(body);
  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);

  if (typeof window.__agAttachSwipeDismiss === 'function') {
    activeRemoteSwipeCtrl = window.__agAttachSwipeDismiss(backdrop, modal, closeRemoteModal, {
      scrollSelector: '.agy-remote-body',
      headerEl: header,
      handleEl: handle
    });
  }

  function buildStatusPill(status) {
    var pill = document.createElement('span');
    var cls = status === 'online'
      ? 'agy-remote-pill-online'
      : (status === 'idle' ? 'agy-remote-pill-idle' : 'agy-remote-pill-offline');
    pill.className = 'agy-remote-pill ' + cls;
    var dot = document.createElement('span');
    dot.className = 'agy-remote-dot ' + (status === 'online'
      ? 'agy-remote-dot-online'
      : (status === 'idle' ? 'agy-remote-dot-idle' : 'agy-remote-dot-offline'));
    var txt = document.createElement('span');
    txt.textContent = status === 'online' ? 'Online' : (status === 'idle' ? 'Idle' : 'Offline');
    pill.appendChild(dot);
    pill.appendChild(txt);
    return pill;
  }

  function refreshOnlineInstances() {
    discoveryState.loading = true;
    discoveryState.error = '';
    discoveryState.authRequired = false;
    render();
    fetchOnlineDesktopInstances().then(function (res) {
      if (!document.body.contains(backdrop)) return;
      discoveryState.loading = false;
      discoveryState.authRequired = !!(res && res.authRequired);
      discoveryState.error = (res && !res.ok && !res.authRequired) ? (res.error || 'Failed to load Desktops') : '';
      discoveryState.instances = sortInstancesByStatus((res && Array.isArray(res.instances)) ? res.instances : []);
      render();
    });
  }

  function startConnect(uuidOrUrl, name, parsedUuid) {
    var targetId = parsedUuid || uuidOrUrl || '';
    connectingUuid = targetId;
    connectError = '';
    render();
    if (!connectRemoteDesktop(uuidOrUrl, name)) {
      connectingUuid = '';
      connectError = 'Invalid Desktop Remote Control ID or URL.';
      render();
    }
  }

  window.__onAgRemoteConnectResult = function (res) {
    if (!document.body.contains(backdrop)) return;
    connectingUuid = '';
    if (res && res.ok) {
      closeRemoteModal();
      return;
    }
    connectError = (res && res.error) ? res.error : 'Desktop is offline or unreachable.';
    refreshOnlineInstances();
  };

  window.__agOnRemoteModalWorkspaceRefresh = function () {
    if (document.body.contains(backdrop)) render();
  };

  function render() {
    stopQrScanner();
    wsState = getWorkspaceState();
    var inDesktop = isRemoteWorkspace();
    var hasConnectedDesktop = !!(wsState.connected && wsState.uuid);
    var desktopTabLabel = hasConnectedDesktop && wsState.name ? wsState.name : 'Desktop';

    // Map discovered instances by UUID so Saved Desktops know live online/offline status
    var liveByUuid = {};
    for (var idx = 0; idx < discoveryState.instances.length; idx++) {
      var instItem = discoveryState.instances[idx];
      if (instItem && instItem.uuid) {
        liveByUuid[instItem.uuid] = instItem;
      }
    }

    body.innerHTML = '';

    // 1. Workspace Switcher inside Remote Settings
    var swHdr = document.createElement('div');
    swHdr.className = 'agy-remote-section-hdr';
    var swTitle = document.createElement('span');
    swTitle.textContent = 'Workspace';
    swHdr.appendChild(swTitle);
    if (hasConnectedDesktop) {
      var discBtn = document.createElement('button');
      discBtn.type = 'button';
      discBtn.className = 'agy-remote-btn agy-remote-btn-danger';
      discBtn.textContent = 'Disconnect';
      discBtn.addEventListener('click', function () {
        closeRemoteModal();
        disconnectRemoteDesktop();
      });
      swHdr.appendChild(discBtn);
    }
    body.appendChild(swHdr);

    var swBar = document.createElement('div');
    swBar.className = 'agy-remote-ws-switch';

    var androidTab = document.createElement('button');
    androidTab.type = 'button';
    androidTab.className = 'agy-remote-ws-tab' + (!inDesktop ? ' agy-remote-ws-tab-active' : '');
    androidTab.textContent = 'Android';
    androidTab.addEventListener('click', function () {
      if (inDesktop) {
        closeRemoteModal();
        switchToLocalWorkspace();
      }
    });

    var connectedLive = hasConnectedDesktop ? liveByUuid[wsState.uuid] : null;
    var connectedIsOffline = !!(connectedLive && connectedLive.status === 'offline');
    var desktopTab = document.createElement('button');
    desktopTab.type = 'button';
    desktopTab.className = 'agy-remote-ws-tab' + (inDesktop ? ' agy-remote-ws-tab-desktop-active' : '');
    desktopTab.disabled = !hasConnectedDesktop || connectedIsOffline || (connectingUuid === wsState.uuid && hasConnectedDesktop);
    var dDot = document.createElement('span');
    dDot.className = 'agy-remote-dot ' + ((hasConnectedDesktop && !connectedIsOffline) ? 'agy-remote-dot-online' : 'agy-remote-dot-offline');
    var dTxt = document.createElement('span');
    dTxt.style.overflow = 'hidden';
    dTxt.style.textOverflow = 'ellipsis';
    dTxt.textContent = (connectingUuid && connectingUuid === wsState.uuid)
      ? 'Connecting...'
      : (connectedIsOffline ? ((wsState.name || 'Desktop') + ' (Offline)') : desktopTabLabel);
    desktopTab.appendChild(dDot);
    desktopTab.appendChild(dTxt);
    desktopTab.addEventListener('click', function () {
      if (!inDesktop && hasConnectedDesktop && !connectedIsOffline) {
        startConnect(wsState.uuid, wsState.name || 'Desktop', wsState.uuid);
      }
    });

    swBar.appendChild(androidTab);
    swBar.appendChild(desktopTab);
    body.appendChild(swBar);

    if (connectError) {
      var errBanner = document.createElement('div');
      errBanner.className = 'agy-remote-error-box';
      errBanner.textContent = connectError;
      body.appendChild(errBanner);
    }

    // 2. Online Desktops (Auto-Discovered)
    var onlineHdr = document.createElement('div');
    onlineHdr.className = 'agy-remote-section-hdr';
    var onlineCount = 0;
    for (var c = 0; c < discoveryState.instances.length; c++) {
      if (discoveryState.instances[c].status !== 'offline') onlineCount++;
    }
    var onlineTitle = document.createElement('span');
    onlineTitle.textContent = 'Desktops (' + onlineCount + ' online)';
    var refreshBtn = document.createElement('button');
    refreshBtn.type = 'button';
    refreshBtn.className = 'agy-remote-btn';
    refreshBtn.textContent = discoveryState.loading ? 'Refreshing...' : 'Refresh';
    refreshBtn.disabled = discoveryState.loading;
    refreshBtn.addEventListener('click', refreshOnlineInstances);
    onlineHdr.appendChild(onlineTitle);
    onlineHdr.appendChild(refreshBtn);
    body.appendChild(onlineHdr);

    if (discoveryState.loading) {
      var loadHint = document.createElement('div');
      loadHint.className = 'agy-remote-hint';
      loadHint.textContent = 'Checking Desktop Antigravity instances on your Google account...';
      body.appendChild(loadHint);
    } else if (discoveryState.authRequired) {
      var authBox = document.createElement('div');
      authBox.className = 'agy-remote-auth-notice';
      authBox.textContent = 'Sign in with your Google account in Antigravity Android first to auto-discover and connect to your Desktop Antigravity instances.';
      body.appendChild(authBox);
    } else if (discoveryState.error) {
      var errEl = document.createElement('div');
      errEl.className = 'agy-remote-error-box';
      errEl.textContent = discoveryState.error;
      body.appendChild(errEl);
    } else if (discoveryState.instances.length === 0) {
      var emptyOnline = document.createElement('div');
      emptyOnline.className = 'agy-remote-hint';
      emptyOnline.textContent = 'No Desktop instances online. Enable Settings -> Application -> Enable Remote Control on Desktop Antigravity, then tap Refresh.';
      body.appendChild(emptyOnline);
    } else {
      discoveryState.instances.forEach(function (inst) {
        var isOffline = inst.status === 'offline';
        var isActive = hasConnectedDesktop && wsState.uuid === inst.uuid;
        var isConnecting = connectingUuid === inst.uuid;

        var card = document.createElement('div');
        card.className = 'agy-remote-card'
          + (isActive ? ' agy-remote-card-active' : '')
          + (isOffline ? ' agy-remote-card-offline' : '');

        var topLine = document.createElement('div');
        topLine.className = 'agy-remote-card-top';
        var nm = document.createElement('span');
        nm.className = 'agy-remote-card-name';
        nm.textContent = inst.name || 'Desktop';
        topLine.appendChild(nm);
        topLine.appendChild(buildStatusPill(inst.status));

        var bottomLine = document.createElement('div');
        bottomLine.className = 'agy-remote-card-bottom';
        var sub = document.createElement('span');
        sub.className = 'agy-remote-card-id';
        sub.textContent = inst.version ? ('Antigravity v' + inst.version) : inst.uuid.slice(0, 12);

        var goBtn = document.createElement('button');
        goBtn.type = 'button';
        goBtn.className = 'agy-remote-btn' + (isOffline || isActive ? '' : ' agy-remote-btn-primary');
        if (isConnecting) {
          goBtn.textContent = 'Connecting...';
          goBtn.disabled = true;
        } else if (isOffline) {
          goBtn.textContent = 'Offline';
          goBtn.disabled = true;
        } else if (isActive) {
          goBtn.textContent = inDesktop ? 'Active' : 'Switch';
          goBtn.disabled = inDesktop;
        } else {
          goBtn.textContent = 'Connect';
          goBtn.disabled = !!connectingUuid;
        }
        goBtn.addEventListener('click', function () {
          if (isOffline || goBtn.disabled) return;
          startConnect(inst.uuid, inst.name || 'Desktop', inst.uuid);
        });

        bottomLine.appendChild(sub);
        bottomLine.appendChild(goBtn);
        card.appendChild(topLine);
        card.appendChild(bottomLine);
        body.appendChild(card);
      });
    }

    // 3. Pair via QR / Link
    var pairHdr = document.createElement('div');
    pairHdr.className = 'agy-remote-section-hdr';
    pairHdr.textContent = 'Pair via QR Code or Link';
    body.appendChild(pairHdr);

    var statusEl = document.createElement('div');
    statusEl.className = 'agy-remote-hint';
    statusEl.style.color = 'var(--primary, #007acc)';
    statusEl.style.display = 'none';

    function showStatus(msg, isErr) {
      statusEl.textContent = msg;
      statusEl.style.color = isErr ? 'var(--error, #ef4444)' : 'var(--primary, #007acc)';
      statusEl.style.display = msg ? 'block' : 'none';
    }

    function handleScannedText(raw) {
      var parsed = parseRemoteQrPayload(raw);
      if (!parsed || !parsed.instanceId) {
        showStatus('QR / input does not contain a valid Desktop Remote Control link or ID: ' + String(raw).slice(0, 80), true);
        return false;
      }
      scannerOpen = false;
      cfg = saveRemoteDesktop(parsed);
      startConnect(parsed.instanceId, parsed.name, parsed.instanceId);
      return true;
    }

    var actRow = document.createElement('div');
    actRow.className = 'agy-remote-pair-grid';

    var scanBtn = document.createElement('button');
    scanBtn.type = 'button';
    scanBtn.className = 'agy-remote-btn agy-remote-btn-primary';
    scanBtn.textContent = scannerOpen ? 'Stop Camera' : 'Scan QR';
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
    imgBtn.textContent = 'QR Image';
    imgBtn.addEventListener('click', function () {
      fileInput.click();
    });
    actRow.appendChild(imgBtn);
    body.appendChild(actRow);
    body.appendChild(fileInput);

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
        showStatus('Camera API unavailable. Paste the Remote Control link or ID below.', true);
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

    var manualRow = document.createElement('div');
    manualRow.className = 'agy-remote-manual-row';
    var urlInput = document.createElement('input');
    urlInput.type = 'text';
    urlInput.className = 'agy-remote-input';
    urlInput.placeholder = 'Remote URL or Desktop ID';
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

    // 4. Saved Desktops (cross-referenced with live status to block offline connections)
    var listTitle = document.createElement('div');
    listTitle.className = 'agy-remote-section-hdr';
    listTitle.textContent = 'Saved Desktops (' + cfg.desktops.length + ')';
    body.appendChild(listTitle);

    if (cfg.desktops.length === 0) {
      var empty = document.createElement('div');
      empty.className = 'agy-remote-hint';
      empty.textContent = 'No saved desktop connections yet.';
      body.appendChild(empty);
    } else {
      cfg.desktops.forEach(function (item) {
        var itemUuid = item.instanceId || item.uuid || '';
        var live = itemUuid ? liveByUuid[itemUuid] : null;
        var discoveryDone = !discoveryState.loading && !discoveryState.authRequired && !discoveryState.error;
        var resolvedStatus = live ? live.status : (discoveryDone ? 'offline' : 'unknown');
        var isOffline = resolvedStatus === 'offline';
        var isActive = hasConnectedDesktop && itemUuid && wsState.uuid === itemUuid;
        var isConnecting = connectingUuid && connectingUuid === itemUuid;

        var card = document.createElement('div');
        card.className = 'agy-remote-card'
          + (isActive ? ' agy-remote-card-active' : '')
          + (isOffline ? ' agy-remote-card-offline' : '');

        var topLine = document.createElement('div');
        topLine.className = 'agy-remote-card-top';
        var nm = document.createElement('span');
        nm.className = 'agy-remote-card-name';
        nm.textContent = (live && live.name) ? live.name : (item.name || 'Desktop');
        topLine.appendChild(nm);
        if (resolvedStatus !== 'unknown') {
          topLine.appendChild(buildStatusPill(resolvedStatus));
        }

        var bottomLine = document.createElement('div');
        bottomLine.className = 'agy-remote-card-bottom';
        var uTxt = document.createElement('span');
        uTxt.className = 'agy-remote-card-id';
        uTxt.textContent = itemUuid || item.url || '';

        var btns = document.createElement('div');
        btns.className = 'agy-remote-row';
        btns.style.flexWrap = 'nowrap';
        btns.style.flexShrink = '0';
        var goBtn = document.createElement('button');
        goBtn.type = 'button';
        goBtn.className = 'agy-remote-btn' + (isOffline || isActive ? '' : ' agy-remote-btn-primary');
        if (isConnecting) {
          goBtn.textContent = 'Connecting...';
          goBtn.disabled = true;
        } else if (isOffline) {
          goBtn.textContent = 'Offline';
          goBtn.disabled = true;
        } else if (isActive) {
          goBtn.textContent = inDesktop ? 'Active' : 'Switch';
          goBtn.disabled = inDesktop;
        } else {
          goBtn.textContent = 'Connect';
          goBtn.disabled = !!connectingUuid;
        }
        goBtn.addEventListener('click', function () {
          if (isOffline || goBtn.disabled) return;
          startConnect(itemUuid || item.url, (live && live.name) || item.name, itemUuid);
        });
        var delBtn = document.createElement('button');
        delBtn.type = 'button';
        delBtn.className = 'agy-remote-btn agy-remote-btn-danger';
        delBtn.textContent = 'Delete';
        delBtn.addEventListener('click', function () {
          cfg = deleteRemoteDesktop(item.id || itemUuid);
          render();
        });
        btns.appendChild(goBtn);
        btns.appendChild(delBtn);

        bottomLine.appendChild(uTxt);
        bottomLine.appendChild(btns);
        card.appendChild(topLine);
        card.appendChild(bottomLine);
        body.appendChild(card);
      });
    }
  }

  refreshOnlineInstances();
}

/**
 * patches/remote_desktop/inject.js - Injects Settings -> Remote nav item,
 * Settings -> Application Remote Desktop card, and remote boot overlay check.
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
    var st = currentWorkspaceState || getWorkspaceState();
    var card = document.createElement('div');
    card.className = 'agy-remote-inline-card';
    card.setAttribute(REMOTE_CARD_MARKER, '1');

    var row = document.createElement('div');
    row.className = 'agy-remote-row';
    row.style.justifyContent = 'space-between';
    row.style.gap = '10px';

    var info = document.createElement('div');
    info.style.flex = '1 1 220px';
    info.style.minWidth = '0';
    var t = document.createElement('div');
    t.style.fontSize = 'var(--text-sm, 12px)';
    t.style.fontWeight = '600';
    t.textContent = isRemoteWorkspace()
      ? ('Workspace: Desktop (' + (st.name || 'Connected') + ')')
      : 'Remote Desktop Workspace';
    var d = document.createElement('div');
    d.className = 'agy-remote-hint';
    d.style.marginTop = '2px';
    d.textContent = 'Switch between Android and Desktop workspaces or pair a Desktop PC.';
    info.appendChild(t);
    info.appendChild(d);

    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'agy-remote-btn agy-remote-btn-primary';
    btn.textContent = 'Open Remote';
    btn.addEventListener('click', function () {
      openRemoteModal(false);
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
    updateRemoteNavIndicators();
    patchDesktopInstanceTrigger();
    if (isRemoteWorkspace() && !remoteBootResolved && document.querySelector('[data-testid="conversation-list-sidebar"]')) {
      hideRemoteStatusOverlay();
    }
  } catch (_) {}
}

function installBackDismissHook() {
  var prevBack = window.__agHandleAndroidBack;
  window.__agHandleAndroidBack = function () {
    if (closeRemoteModal()) return true;
    return typeof prevBack === 'function' ? !!prevBack() : false;
  };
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
    installBackDismissHook();
    currentWorkspaceState = getWorkspaceState();
    initRemoteBootOverlay();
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
 * patches/remote_desktop/public-api.js - Public API for Native Remote Desktop Workspace.
 */

window.__agRemoteDesktop = {
  openModal: function () { openRemoteModal(false); },
  openScanner: function () { openRemoteModal(true); },
  closeModal: closeRemoteModal,
  switchToLocal: switchToLocalWorkspace,
  connectDesktop: connectRemoteDesktop,
  disconnectDesktop: disconnectRemoteDesktop,
  getWorkspaceState: getWorkspaceState,
  fetchOnlineInstances: fetchOnlineDesktopInstances
};


})();
