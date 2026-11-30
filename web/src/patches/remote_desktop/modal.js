/**
 * patches/remote_desktop/modal.js - Settings -> Remote Workspace Switcher,
 * Online Desktops discovery (with strict offline guards), Saved Desktops, and QR pairing.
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
    if (ev.target === backdrop) closeRemoteModal();
  });

  var modal = document.createElement('div');
  modal.className = 'agy-remote-modal';

  var header = document.createElement('div');
  header.className = 'agy-remote-header';
  var title = document.createElement('div');
  title.style.fontSize = '15px';
  title.style.fontWeight = '600';
  title.textContent = 'Remote Desktop';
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
    var desktopTabLabel = hasConnectedDesktop && wsState.name ? wsState.name : 'Desktop (Disconnected)';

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
    androidTab.textContent = 'Android (Local)';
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

        var meta = document.createElement('div');
        meta.style.minWidth = '0';
        meta.style.flex = '1';

        var topLine = document.createElement('div');
        topLine.className = 'agy-remote-row';
        topLine.style.gap = '6px';
        var nm = document.createElement('span');
        nm.style.fontSize = '13px';
        nm.style.fontWeight = '600';
        nm.style.overflow = 'hidden';
        nm.style.textOverflow = 'ellipsis';
        nm.textContent = inst.name || 'Desktop';
        topLine.appendChild(nm);
        topLine.appendChild(buildStatusPill(inst.status));

        var sub = document.createElement('div');
        sub.className = 'agy-remote-hint';
        sub.textContent = inst.version ? ('Antigravity v' + inst.version) : inst.uuid.slice(0, 12);
        meta.appendChild(topLine);
        meta.appendChild(sub);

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

        card.appendChild(meta);
        card.appendChild(goBtn);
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
    statusEl.style.color = '#38bdf8';
    statusEl.style.display = 'none';

    function showStatus(msg, isErr) {
      statusEl.textContent = msg;
      statusEl.style.color = isErr ? '#f87171' : '#38bdf8';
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
    manualRow.className = 'agy-remote-row';
    var urlInput = document.createElement('input');
    urlInput.type = 'text';
    urlInput.className = 'agy-remote-input';
    urlInput.placeholder = 'Paste Remote Control URL (https://.../r/...) or Desktop ID';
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

        var meta = document.createElement('div');
        meta.style.minWidth = '0';
        meta.style.flex = '1';

        var topLine = document.createElement('div');
        topLine.className = 'agy-remote-row';
        topLine.style.gap = '6px';
        var nm = document.createElement('span');
        nm.style.fontSize = '13px';
        nm.style.fontWeight = '600';
        nm.style.overflow = 'hidden';
        nm.style.textOverflow = 'ellipsis';
        nm.textContent = (live && live.name) ? live.name : (item.name || 'Desktop');
        topLine.appendChild(nm);
        if (resolvedStatus !== 'unknown') {
          topLine.appendChild(buildStatusPill(resolvedStatus));
        }

        var uTxt = document.createElement('div');
        uTxt.className = 'agy-remote-hint';
        uTxt.style.overflow = 'hidden';
        uTxt.style.textOverflow = 'ellipsis';
        uTxt.style.whiteSpace = 'nowrap';
        uTxt.textContent = itemUuid || item.url || '';
        meta.appendChild(topLine);
        meta.appendChild(uTxt);

        var btns = document.createElement('div');
        btns.className = 'agy-remote-row';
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

        card.appendChild(meta);
        card.appendChild(btns);
        body.appendChild(card);
      });
    }
  }

  refreshOnlineInstances();
}
