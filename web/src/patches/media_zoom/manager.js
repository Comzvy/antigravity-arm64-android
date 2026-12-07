/**
 * patches/media_zoom/manager.js - Lifecycle coordinator for:
 *   1. Enhancing upstream [data-testid="media-modal"] image & Mermaid lightboxes
 *   2. Enhancing upstream [data-testid="zoomable-media-viewport"] image file tabs
 *   3. Tap-to-inspect inline images & inline SVG diagrams (with strict UI filter)
 *   4. Android hardware Back dismissal hook (__agHandleAndroidBack)
 */

var mzInstalled = false;
var mzStageEntries = [];
var mzViewportEntries = [];
var mzObserver = null;
var mzScanTimer = 0;
var mzBackHookInstalled = false;
var mzInlineTouchStart = null;
var mzInlineCleanups = [];

function findStageEntry(stage) {
  for (var i = 0; i < mzStageEntries.length; i++) {
    if (mzStageEntries[i].stage === stage) return mzStageEntries[i];
  }
  return null;
}

function findViewportEntry(viewport) {
  for (var i = 0; i < mzViewportEntries.length; i++) {
    if (mzViewportEntries[i].viewport === viewport) return mzViewportEntries[i];
  }
  return null;
}

function pruneDisconnectedEntries() {
  for (var i = mzStageEntries.length - 1; i >= 0; i--) {
    var e = mzStageEntries[i];
    if (!e.stage || e.stage.isConnected === false || (e.modal && e.modal.hasAttribute && e.modal.hasAttribute('data-closed'))) {
      mzStageEntries.splice(i, 1);
      try { e.destroy(); } catch (_) {}
    }
  }
  for (var j = mzViewportEntries.length - 1; j >= 0; j--) {
    var v = mzViewportEntries[j];
    if (!v.viewport || v.viewport.isConnected === false ||
        !v.stage || v.stage.isConnected === false ||
        !v.contentEl || v.contentEl.isConnected === false) {
      mzViewportEntries.splice(j, 1);
      try { v.destroy(); } catch (_) {}
    }
  }
}

function enhanceMediaModal(modalEl) {
  if (!modalEl || typeof modalEl.querySelector !== 'function') return null;
  if (modalEl.hasAttribute && modalEl.hasAttribute('data-closed')) return null;

  var stage = modalEl.querySelector(MZ_STAGE_SELECTOR);
  var img = stage ? stage.querySelector(MZ_MODAL_IMAGE_SELECTOR) : null;
  if (!stage || !img) return null;

  var existing = findStageEntry(stage);
  if (existing) return existing;

  var transformEl = stage.firstElementChild;
  if (!transformEl) return null;

  var doc = modalEl.ownerDocument || document;
  ensureMediaZoomStyles(doc);

  if (modalEl.classList) modalEl.classList.add('agy-mz-enhanced');

  var upstreamControls = modalEl.querySelector('[data-testid="media-modal-zoom-controls"]');
  var footerSlot = upstreamControls && upstreamControls.parentElement ? upstreamControls.parentElement : null;
  if (footerSlot && footerSlot.classList) {
    footerSlot.classList.add('agy-mz-footer-slot');
  }

  var toolbar = null;
  var controller = createZoomController({
    stage: stage,
    transformEl: transformEl,
    contentEl: img,
    keyScopeEl: modalEl,
    wheelZoomWithoutCtrl: true,
    onStateChange: function (st) {
      if (toolbar) toolbar.sync(st);
    }
  });

  if (footerSlot) {
    toolbar = buildZoomToolbar(controller, { doc: doc, variant: 'pill' });
    footerSlot.appendChild(toolbar.el);
  }

  // Reset zoom/pan if img src changes in place, and detach promptly if modal closes.
  var lastSrc = img.getAttribute ? img.getAttribute('src') : img.src;
  var imgObserver = null;
  try {
    if (typeof MutationObserver === 'function') {
      imgObserver = new MutationObserver(function () {
        if (modalEl && modalEl.hasAttribute && modalEl.hasAttribute('data-closed')) {
          pruneDisconnectedEntries();
          return;
        }
        var nextSrc = img.getAttribute ? img.getAttribute('src') : img.src;
        if (nextSrc !== lastSrc) {
          lastSrc = nextSrc;
          controller.resetToFit(false);
          controller.refreshMetrics();
        }
      });
      imgObserver.observe(img, { attributes: true, attributeFilter: ['src'] });
      imgObserver.observe(modalEl, { attributes: true, attributeFilter: ['data-closed'] });
    }
  } catch (_) {}

  var entry = {
    modal: modalEl,
    stage: stage,
    img: img,
    controller: controller,
    toolbar: toolbar,
    destroy: function () {
      try { if (imgObserver) imgObserver.disconnect(); } catch (_) {}
      try { if (toolbar) toolbar.destroy(); } catch (_) {}
      try { controller.destroy(); } catch (_) {}
      try {
        if (footerSlot && footerSlot.classList) footerSlot.classList.remove('agy-mz-footer-slot');
        if (modalEl && modalEl.classList) modalEl.classList.remove('agy-mz-enhanced');
      } catch (_) {}
    }
  };

  mzStageEntries.push(entry);
  return entry;
}

function enhanceMediaViewport(viewportEl) {
  if (!viewportEl || typeof viewportEl.querySelector !== 'function') return null;

  var stage = viewportEl.querySelector(MZ_VIEWPORT_STAGE_SELECTOR);
  // Strictly wait for [data-testid="image-file-viewer"] (rendered once blobUrl resolves)
  // rather than falling back to React-owned [data-testid="media-transform-layer"].
  var contentEl = viewportEl.querySelector(MZ_VIEWPORT_CONTENT_SELECTOR);
  if (!stage || !contentEl) return null;

  var existing = findViewportEntry(viewportEl);
  if (existing) {
    if (existing.stage === stage && existing.contentEl === contentEl) {
      return existing;
    }
    var oldIdx = mzViewportEntries.indexOf(existing);
    if (oldIdx >= 0) mzViewportEntries.splice(oldIdx, 1);
    try { existing.destroy(); } catch (_) {}
  }

  var doc = viewportEl.ownerDocument || document;
  ensureMediaZoomStyles(doc);

  if (viewportEl.classList) viewportEl.classList.add('agy-mz-viewport-enhanced');

  var toolbarHost = viewportEl.querySelector(MZ_VIEWPORT_TOOLBAR_SELECTOR);
  var toolbar = null;

  var controller = createZoomController({
    stage: stage,
    transformEl: contentEl,
    contentEl: contentEl,
    keyScopeEl: viewportEl,
    wheelZoomWithoutCtrl: false,
    allowMousePan: function (ev, st, spaceHeld) {
      if (ev.button === 1) return true;
      if (ev.button !== 0) return false;
      if (spaceHeld) return true;
      var panBtn = viewportEl.querySelector('[data-testid="media-mode-pan"]');
      return Boolean(panBtn && panBtn.getAttribute('aria-pressed') === 'true');
    },
    onStateChange: function (st) {
      if (toolbar) toolbar.sync(st);
    }
  });

  if (toolbarHost) {
    toolbar = buildZoomToolbar(controller, { doc: doc, variant: 'inline' });
    var dimsHud = toolbarHost.querySelector('[data-testid="media-dimensions-hud"]');
    if (dimsHud && dimsHud.parentNode === toolbarHost) {
      toolbarHost.insertBefore(toolbar.el, dimsHud);
    } else {
      toolbarHost.appendChild(toolbar.el);
    }
  }

  var entry = {
    viewport: viewportEl,
    stage: stage,
    contentEl: contentEl,
    controller: controller,
    toolbar: toolbar,
    destroy: function () {
      try { if (toolbar) toolbar.destroy(); } catch (_) {}
      try { controller.destroy(); } catch (_) {}
      try {
        if (viewportEl && viewportEl.classList) viewportEl.classList.remove('agy-mz-viewport-enhanced');
      } catch (_) {}
    }
  };

  mzViewportEntries.push(entry);
  return entry;
}

function scanAndEnhanceAll(doc) {
  var targetDoc = doc || (typeof document !== 'undefined' ? document : null);
  if (!targetDoc || typeof targetDoc.querySelectorAll !== 'function') return;

  pruneDisconnectedEntries();

  var modals = targetDoc.querySelectorAll(MZ_MODAL_SELECTOR);
  for (var i = 0; i < modals.length; i++) {
    enhanceMediaModal(modals[i]);
  }

  var viewports = targetDoc.querySelectorAll(MZ_VIEWPORT_SELECTOR);
  for (var j = 0; j < viewports.length; j++) {
    enhanceMediaViewport(viewports[j]);
  }
}

function scheduleScan(doc) {
  if (mzScanTimer) clearTimeout(mzScanTimer);
  mzScanTimer = setTimeout(function () {
    mzScanTimer = 0;
    try { scanAndEnhanceAll(doc); } catch (_) {}
  }, 32);
}

function installInlineTapInspector(doc) {
  if (!doc || typeof doc.addEventListener !== 'function') return;

  var lastTouchDragMs = 0;

  var onTouchStart = function (ev) {
    if (!ev.touches || ev.touches.length !== 1) {
      mzInlineTouchStart = null;
      return;
    }
    var t = ev.touches[0];
    mzInlineTouchStart = { x: t.clientX, y: t.clientY, time: nowMs(), moved: false };
  };

  var onTouchMove = function (ev) {
    if (!mzInlineTouchStart) return;
    if (!ev.touches || ev.touches.length !== 1) {
      mzInlineTouchStart.moved = true;
      lastTouchDragMs = nowMs();
      return;
    }
    var t = ev.touches[0];
    if (Math.hypot(t.clientX - mzInlineTouchStart.x, t.clientY - mzInlineTouchStart.y) > 10) {
      mzInlineTouchStart.moved = true;
      lastTouchDragMs = nowMs();
    }
  };

  var onTouchCancel = function () {
    mzInlineTouchStart = null;
  };

  var onClick = function (ev) {
    try {
      if (ev.defaultPrevented) return;
      if (ev.button !== undefined && ev.button !== 0) return;
      if (ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey) return;
      if (isInlineLightboxOpen()) return;
      // Bail if upstream media-modal is open (or was just opened during bubble phase).
      if (typeof doc.querySelector === 'function' && doc.querySelector(MZ_MODAL_SELECTOR + ':not([data-closed])')) {
        return;
      }

      // Ignore clicks while user has an active text selection.
      var win = doc.defaultView || window;
      if (win && typeof win.getSelection === 'function') {
        var sel = win.getSelection();
        if (sel && String(sel).trim().length > 0) return;
      }

      // If this click followed a touch drag/scroll, ignore it.
      var now = nowMs();
      if ((now - lastTouchDragMs) < 350) {
        mzInlineTouchStart = null;
        return;
      }
      if (mzInlineTouchStart) {
        var moved = mzInlineTouchStart.moved;
        var age = now - mzInlineTouchStart.time;
        mzInlineTouchStart = null;
        if (moved || age > 700) return;
      }

      var mediaEl = findInspectableInlineTarget(ev.target);
      if (!mediaEl) return;

      var info = extractInlineMediaInfo(mediaEl);
      if (!info || !info.src) return;

      ev.preventDefault();
      ev.stopPropagation();
      triggerMzHaptic('tap');
      openInlineLightbox(info, doc);
    } catch (_) {}
  };

  doc.addEventListener('touchstart', onTouchStart, { passive: true, capture: true });
  doc.addEventListener('touchmove', onTouchMove, { passive: true, capture: true });
  doc.addEventListener('touchcancel', onTouchCancel, { passive: true, capture: true });
  doc.addEventListener('click', onClick, false);

  mzInlineCleanups.push(function () {
    doc.removeEventListener('touchstart', onTouchStart, true);
    doc.removeEventListener('touchmove', onTouchMove, true);
    doc.removeEventListener('touchcancel', onTouchCancel, true);
    doc.removeEventListener('click', onClick, false);
  });
}

function dismissUpstreamMediaModal(doc) {
  var targetDoc = doc || (typeof document !== 'undefined' ? document : null);
  if (!targetDoc || typeof targetDoc.querySelector !== 'function') return false;

  var modal = targetDoc.querySelector(MZ_MODAL_SELECTOR + ':not([data-closed])');
  if (!modal) return false;

  var closeBtn = typeof modal.querySelector === 'function' ? modal.querySelector(MZ_MODAL_CLOSE_SELECTOR) : null;
  if (closeBtn && typeof closeBtn.click === 'function') {
    closeBtn.click();
    return true;
  }

  try {
    if (typeof KeyboardEvent === 'function' && typeof targetDoc.dispatchEvent === 'function') {
      targetDoc.dispatchEvent(new KeyboardEvent('keydown', {
        key: 'Escape',
        code: 'Escape',
        keyCode: 27,
        which: 27,
        bubbles: true,
        cancelable: true
      }));
      return true;
    }
  } catch (_) {}

  return false;
}

function installMediaZoomBackHook(global, doc) {
  if (mzBackHookInstalled) return;
  mzBackHookInstalled = true;

  var targetGlobal = global || window;
  var targetDoc = doc || document;

  function wrap() {
    var prev = targetGlobal.__agHandleAndroidBack;
    if (prev && prev.__agyMediaZoomWrapped) return;
    var wrapped = function () {
      try {
        if (isInlineLightboxOpen()) {
          closeInlineLightbox();
          return true;
        }
        if (dismissUpstreamMediaModal(targetDoc)) {
          return true;
        }
      } catch (_) {}
      if (typeof prev === 'function') {
        return prev.apply(this, arguments);
      }
      return false;
    };
    wrapped.__agyMediaZoomWrapped = true;
    targetGlobal.__agHandleAndroidBack = wrapped;
  }

  wrap();
  if (targetDoc && targetDoc.readyState === 'loading' && typeof targetDoc.addEventListener === 'function') {
    targetDoc.addEventListener('DOMContentLoaded', wrap, { once: true });
  }
  setTimeout(wrap, 200);
}

function installMediaZoom(global, doc) {
  var targetGlobal = global || (typeof window !== 'undefined' ? window : null);
  var targetDoc = doc || (targetGlobal && targetGlobal.document) || (typeof document !== 'undefined' ? document : null);
  if (!targetGlobal || !targetDoc) return false;

  if (mzInstalled) {
    ensureMediaZoomStyles(targetDoc);
    scanAndEnhanceAll(targetDoc);
    return false;
  }
  mzInstalled = true;

  ensureMediaZoomStyles(targetDoc);
  installMediaZoomBackHook(targetGlobal, targetDoc);
  installInlineTapInspector(targetDoc);

  function startObserving() {
    scanAndEnhanceAll(targetDoc);
    try {
      var obsRoot = targetDoc.body || targetDoc.documentElement;
      if (obsRoot && typeof MutationObserver === 'function' && !mzObserver) {
        mzObserver = new MutationObserver(function () {
          scheduleScan(targetDoc);
        });
        mzObserver.observe(obsRoot, { childList: true, subtree: true });
      }
    } catch (_) {}
  }

  if (targetDoc.readyState === 'loading' && typeof targetDoc.addEventListener === 'function') {
    targetDoc.addEventListener('DOMContentLoaded', startObserving, { once: true });
  } else {
    startObserving();
  }

  return true;
}

function teardownMediaZoom() {
  if (mzScanTimer) {
    clearTimeout(mzScanTimer);
    mzScanTimer = 0;
  }
  if (mzObserver) {
    try { mzObserver.disconnect(); } catch (_) {}
    mzObserver = null;
  }
  closeInlineLightbox();
  for (var i = mzStageEntries.length - 1; i >= 0; i--) {
    try { mzStageEntries[i].destroy(); } catch (_) {}
  }
  mzStageEntries = [];
  for (var j = mzViewportEntries.length - 1; j >= 0; j--) {
    try { mzViewportEntries[j].destroy(); } catch (_) {}
  }
  mzViewportEntries = [];
  for (var k = 0; k < mzInlineCleanups.length; k++) {
    try { mzInlineCleanups[k](); } catch (_) {}
  }
  mzInlineCleanups = [];
  mzInstalled = false;
}
