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
