(function(){
/**
 * patches/web_optimizations/taps.js - eliminate 300ms double-tap delay, refine
 * touch targets/scrollbars, and wire native Android haptic feedback on taps.
 */
'use strict';

function triggerNativeHaptic(type) {
  try {
    var a = window.Android || window.AndroidBridge;
    if (a && typeof a.performHapticFeedback === 'function') {
      a.performHapticFeedback(type || 'tap');
    }
  } catch (e) {}
}

function installTaps(doc) {
  try {
    var style = doc.createElement('style');
    style.setAttribute('data-agy', 'web-optimizations');
    style.textContent = [
      'button,a,[role="button"],[role="tab"],[role="menuitem"],input,select,textarea,summary{',
      '  touch-action:manipulation;',
      '  -webkit-tap-highlight-color:transparent;',
      '}',
      'button,[role="button"],[role="tab"],[role="menuitem"]{',
      '  user-select:none;',
      '  -webkit-user-select:none;',
      '  transition:transform 0.08s ease,opacity 0.12s ease;',
      '}',
      'button:active:not(:disabled),[role="button"]:active:not([aria-disabled="true"]){',
      '  transform:scale(0.96);',
      '}',
      'pre,code,.xterm,.monaco-editor,[data-testid="chat-container"],.prose{',
      '  user-select:text;',
      '  -webkit-user-select:text;',
      '}',
      '::-webkit-scrollbar{width:4px;height:4px;}',
      '::-webkit-scrollbar-track{background:transparent;}',
      '::-webkit-scrollbar-thumb{background:rgba(148,163,184,0.28);border-radius:999px;}',
      '::-webkit-scrollbar-thumb:hover{background:rgba(148,163,184,0.45);}',
      '@media (max-width: 768px){',
      '  input:not([type="checkbox"]):not([type="radio"]),select,textarea{',
      '    font-size:15px;',
      '  }',
      '}'
    ].join('\n');
    (doc.head || doc.documentElement).appendChild(style);

    var lastHapticMs = 0;
    var menuTouch = null;
    var lastMenuSyntheticClickMs = 0;

    function isEditableEl(el) {
      if (!el) return false;
      if (el.isContentEditable) return true;
      var tag = (el.tagName || '').toLowerCase();
      return tag === 'textarea' || tag === 'input' || tag === 'select';
    }

    function getComposerMenuTrigger(target) {
      if (!target || typeof target.closest !== 'function') return null;
      return target.closest(
        'button[aria-label="Add context"],' +
        'button[data-testid="model-selector-trigger"],' +
        'button[data-testid="permissions-selector-trigger"]'
      );
    }

    function isComposerTriggerDisabled(btn) {
      return !btn || Boolean(btn.disabled) || btn.getAttribute('aria-disabled') === 'true';
    }

    function isComposerMenuOpen(btn) {
      try {
        if (btn && (btn.getAttribute('aria-expanded') === 'true' || btn.hasAttribute('data-popup-open'))) {
          return true;
        }
        return Boolean(
          doc.querySelector(
            '[data-testid="model-selector-panel"],[data-testid="permissions-menu"],[role="menu"][data-open],[role="dialog"][data-open]'
          )
        );
      } catch (_) {
        return false;
      }
    }

    doc.addEventListener('pointerdown', function (ev) {
      try {
        var now = Date.now();
        if (now - lastHapticMs < 45) return;
        var t = ev.target;
        if (!t || typeof t.closest !== 'function') return;
        var interactive = t.closest('button,[role="button"],[role="tab"],[role="menuitem"],a[href],summary');
        if (interactive && !interactive.disabled && interactive.getAttribute('aria-disabled') !== 'true') {
          lastHapticMs = now;
          triggerNativeHaptic('tap');
        }
      } catch (_) {}
    }, { passive: true, capture: true });

    // Prevent mousedown on composer menu triggers ("+", AI model, permissions) from
    // blurring the editable input mid-tap (which shrinks the IME and shifts the
    // viewport away before click fires), then dismiss the keyboard when opened.
    doc.addEventListener('touchstart', function (ev) {
      try {
        if (!ev.touches || ev.touches.length !== 1) { menuTouch = null; return; }
        var btn = getComposerMenuTrigger(ev.target);
        if (isComposerTriggerDisabled(btn)) { menuTouch = null; return; }
        var touch = ev.touches[0];
        var kbOpenAttr = doc.documentElement && doc.documentElement.getAttribute('data-agy-kb-open') === 'true';
        menuTouch = {
          btn: btn,
          x: touch.clientX,
          y: touch.clientY,
          time: Date.now(),
          wasEditable: isEditableEl(doc.activeElement) || kbOpenAttr,
          clicked: false
        };
      } catch (_) {}
    }, { passive: true, capture: true });

    doc.addEventListener('mousedown', function (ev) {
      try {
        var btn = getComposerMenuTrigger(ev.target);
        if (btn && !isComposerTriggerDisabled(btn) && isEditableEl(doc.activeElement)) {
          ev.preventDefault();
        }
      } catch (_) {}
    }, { passive: false, capture: true });

    doc.addEventListener('click', function (ev) {
      try {
        var btn = getComposerMenuTrigger(ev.target);
        if (!btn) return;
        var now = Date.now();
        if (ev.isTrusted && (now - lastMenuSyntheticClickMs < 140)) {
          ev.preventDefault();
          ev.stopPropagation();
          return;
        }
        if (menuTouch && menuTouch.btn === btn && ev.isTrusted) {
          menuTouch.clicked = true;
        }
        if (isEditableEl(doc.activeElement)) {
          doc.activeElement.blur();
        }
      } catch (_) {}
    }, true);

    doc.addEventListener('touchend', function (ev) {
      try {
        var state = menuTouch;
        if (!state || !ev.changedTouches || ev.changedTouches.length === 0) return;
        var touch = ev.changedTouches[0];
        var dt = Date.now() - state.time;
        var dx = touch.clientX - state.x;
        var dy = touch.clientY - state.y;
        if (dt > 600 || (dx * dx + dy * dy) > 196) {
          menuTouch = null;
          return;
        }
        setTimeout(function () {
          try {
            if (state.wasEditable && state.btn && state.btn.isConnected &&
                !isComposerTriggerDisabled(state.btn) &&
                (!state.clicked || !isComposerMenuOpen(state.btn))) {
              if (isEditableEl(doc.activeElement)) {
                doc.activeElement.blur();
              }
              lastMenuSyntheticClickMs = Date.now();
              state.btn.click();
              setTimeout(function () {
                try {
                  if (state.btn && state.btn.isConnected &&
                      !isComposerTriggerDisabled(state.btn) &&
                      !isComposerMenuOpen(state.btn)) {
                    lastMenuSyntheticClickMs = Date.now();
                    state.btn.click();
                  }
                } catch (_) {}
              }, 40);
            }
          } catch (_) {}
          if (menuTouch === state) menuTouch = null;
        }, 80);
      } catch (_) {}
    }, { passive: true, capture: true });

    doc.addEventListener('touchcancel', function () {
      menuTouch = null;
    }, { passive: true, capture: true });
  } catch (e) {}
}


/**
 * patches/web_optimizations/viewport.js - keep --agy-vvh and --agy-kb-inset
 * accurate while the Android soft keyboard opens/closes, and smoothly scroll
 * focused inputs into view above the keyboard.
 */
function installViewport(global, doc) {
  try {
    var rootEl = doc.documentElement;
    if (!rootEl) return;

    var maxSeenHeight = global.innerHeight || 0;

    function updateViewportMetrics() {
      var vv = global.visualViewport;
      var vvh = vv && vv.height ? Math.round(vv.height) : (global.innerHeight || 0);
      var vw = vv && vv.width ? Math.round(vv.width) : (global.innerWidth || 0);
      var winH = Math.max(global.innerHeight || 0, vvh);
      if (winH > maxSeenHeight) {
        maxSeenHeight = winH;
      }
      var kbInset = Math.max(0, (maxSeenHeight || winH) - vvh);
      var kbOpen = kbInset > 110;

      rootEl.style.setProperty('--agy-vvh', vvh + 'px');
      rootEl.style.setProperty('--agy-kb-inset', kbInset + 'px');
      if (kbOpen) {
        rootEl.setAttribute('data-agy-kb-open', 'true');
      } else {
        rootEl.removeAttribute('data-agy-kb-open');
      }

      var isDesktop = false;
      try {
        isDesktop = (global.Android && typeof global.Android.isDesktopMode === 'function')
          ? Boolean(global.Android.isDesktopMode())
          : (global.localStorage && global.localStorage.getItem('ag_desktop_mode') === 'true');
      } catch (_) {}
      if (isDesktop) {
        rootEl.setAttribute('data-agy-desktop-mode', 'true');
      } else {
        rootEl.removeAttribute('data-agy-desktop-mode');
      }

      var isPortrait = vvh >= vw;
      var isNarrow = vw > 0 && vw < 768;
      rootEl.setAttribute('data-agy-orientation', isPortrait ? 'portrait' : 'landscape');
      if (isNarrow) {
        rootEl.setAttribute('data-agy-narrow', 'true');
      } else {
        rootEl.removeAttribute('data-agy-narrow');
      }

      if (kbOpen && doc.activeElement) {
        var tag = (doc.activeElement.tagName || '').toLowerCase();
        var isEditable = tag === 'textarea' || tag === 'input' || doc.activeElement.isContentEditable;
        if (isEditable && typeof doc.activeElement.scrollIntoView === 'function') {
          setTimeout(function () {
            try {
              doc.activeElement.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
            } catch (_) {}
          }, 60);
        }
      }
    }

    updateViewportMetrics();

    if (global.visualViewport) {
      global.visualViewport.addEventListener('resize', updateViewportMetrics, { passive: true });
      global.visualViewport.addEventListener('scroll', updateViewportMetrics, { passive: true });
    }
    global.addEventListener('resize', updateViewportMetrics, { passive: true });
    global.addEventListener('orientationchange', function () {
      maxSeenHeight = 0;
      setTimeout(updateViewportMetrics, 150);
    }, { passive: true });
  } catch (e) {}
}


/**
 * patches/web_optimizations/gpu.js - GPU-accelerate scroll/animation surfaces
 * and isolate layout for lists.
 */
function installGpu(doc) {
  try {
    if (!doc.querySelector('style[data-agy="gpu-acceleration"]')) {
      var gpu = doc.createElement('style');
      gpu.setAttribute('data-agy', 'gpu-acceleration');
      // Promote ONLY the real scroll containers. Never inline <code>/<pre>:
      // per-element layers explode on Mali and saturate RenderThread.
      gpu.textContent =
        'main, [data-testid="chat-container"], .scrollable {' +
        ' transform: translateZ(0);' +
        ' -webkit-overflow-scrolling: touch; }' +
        '[role="listitem"], .message-row, .artifact-viewer {' +
        ' contain: layout style; }' +
        '*{ -webkit-tap-highlight-color: transparent; }';
      (doc.head || doc.documentElement).appendChild(gpu);
    }
  } catch (e) {}
}

/**
 * patches/web_optimizations/mobile-ux.js - Android mobile UX enhancements:
 * 1. Smart Android Hardware Back Handler (`window.__agHandleAndroidBack`).
 * 2. Shared native swipe-down dismiss sheet controller (`window.__agAttachSwipeDismiss`).
 */

function isEditableInputTarget(el) {
  if (!el) return false;
  var tag = (el.tagName || '').toLowerCase();
  if (tag === 'textarea') return true;
  if (el.isContentEditable) return true;
  if (tag === 'input') {
    var type = (el.type || 'text').toLowerCase();
    return type === 'text' || type === 'search' || type === 'url' || type === 'email';
  }
  return false;
}

function installSwipeSheetStyles(doc) {
  if (!doc || doc.querySelector('style[data-agy="swipe-sheet-styles"]')) return;
  var style = doc.createElement('style');
  style.setAttribute('data-agy', 'swipe-sheet-styles');
  style.textContent = [
    '@keyframes agySheetSlideUp {',
    '  from { opacity: 0; transform: translateY(24px); }',
    '  to { opacity: 1; transform: translateY(0); }',
    '}',
    '@keyframes agyBackdropFadeIn {',
    '  from { opacity: 0; }',
    '  to { opacity: 1; }',
    '}',
    '.agy-sheet-handle {',
    '  display: flex; align-items: center; justify-content: center;',
    '  width: 100%; height: 28px; padding: 6px 0 4px 0;',
    '  flex-shrink: 0; cursor: grab; touch-action: none;',
    '  user-select: none; -webkit-user-select: none;',
    '}',
    '.agy-sheet-handle:active { cursor: grabbing; }',
    '.agy-sheet-handle-pill {',
    '  width: 40px; height: 4px; border-radius: 999px;',
    '  background: var(--border, rgba(128,128,128,0.45));',
    '  transition: background 0.15s ease, width 0.15s ease;',
    '}',
    '.agy-sheet-handle:hover .agy-sheet-handle-pill,',
    '.agy-sheet-handle:active .agy-sheet-handle-pill {',
    '  width: 48px;',
    '  background: var(--muted-foreground, rgba(128,128,128,0.72));',
    '}'
  ].join('\n');
  (doc.head || doc.documentElement).appendChild(style);
}

function installSwipeDismissHelper(global, doc) {
  global.__agAttachSwipeDismiss = function (backdrop, sheet, onClose, opts) {
    if (!backdrop || !sheet || typeof onClose !== 'function') {
      return { destroy: function () {}, dismissAnimated: function () { if (typeof onClose === 'function') onClose(); } };
    }
    installSwipeSheetStyles(doc);
    var options = opts || {};
    var canDismissFn = typeof options.canDismiss === 'function' ? options.canDismiss : function () { return true; };
    var scrollSelector = options.scrollSelector || '';
    var headerSelector = options.headerSelector || '';

    var destroyed = false;
    var closed = false;
    var tracking = false;
    var activeDrag = false;
    var fromHandle = false;
    var startX = 0;
    var startY = 0;
    var lastY = 0;
    var lastTime = 0;
    var velocityY = 0;
    var currentDy = 0;

    backdrop.style.animation = 'agyBackdropFadeIn 160ms ease-out';
    sheet.style.animation = 'agySheetSlideUp 200ms cubic-bezier(0.22, 1, 0.36, 1)';
    sheet.style.willChange = 'transform';

    function canDismiss() {
      try {
        return Boolean(canDismissFn());
      } catch (_) {
        return true;
      }
    }

    function isInteractiveTarget(target) {
      if (!target || typeof target.closest !== 'function') return false;
      return Boolean(target.closest('button, input, select, textarea, a, label, [role="button"], [contenteditable="true"]'));
    }

    function getScrollEl() {
      if (options.scrollEl && sheet.contains(options.scrollEl)) return options.scrollEl;
      return scrollSelector ? sheet.querySelector(scrollSelector) : null;
    }

    function getHeaderEl() {
      if (options.headerEl && sheet.contains(options.headerEl)) return options.headerEl;
      return headerSelector ? sheet.querySelector(headerSelector) : null;
    }

    function getHandleEl() {
      if (options.handleEl && sheet.contains(options.handleEl)) return options.handleEl;
      return sheet.querySelector('.agy-sheet-handle');
    }

    function hasScrolledAncestor(target) {
      var el = target;
      while (el && el !== sheet) {
        if (el.scrollTop > 1 && el.scrollHeight > el.clientHeight + 1) {
          return true;
        }
        el = el.parentElement;
      }
      return false;
    }

    function cleanup() {
      if (destroyed) return;
      destroyed = true;
      sheet.removeEventListener('touchstart', onTouchStart);
      sheet.removeEventListener('touchmove', onTouchMove);
      sheet.removeEventListener('touchend', onTouchEnd);
      sheet.removeEventListener('touchcancel', onTouchEnd);
      sheet.removeEventListener('mousedown', onMouseDown);
      doc.removeEventListener('mousemove', onMouseMove);
      doc.removeEventListener('mouseup', onMouseUp);
      doc.removeEventListener('keydown', onKeyDown);
    }

    function dismissAnimated() {
      if (closed) return;
      closed = true;
      cleanup();
      sheet.style.animation = 'none';
      sheet.style.transition = 'transform 185ms cubic-bezier(0.32, 0.72, 0, 1), opacity 185ms ease';
      sheet.style.transform = 'translateY(100%)';
      sheet.style.opacity = '0.6';
      backdrop.style.transition = 'background 185ms ease, opacity 185ms ease';
      backdrop.style.background = 'rgba(0, 0, 0, 0)';
      setTimeout(function () {
        try { onClose(); } catch (_) {}
      }, 185);
    }

    function springBack() {
      sheet.style.animation = 'none';
      sheet.style.transition = 'transform 200ms cubic-bezier(0.22, 1, 0.36, 1)';
      sheet.style.transform = 'translateY(0px)';
      backdrop.style.transition = 'background 200ms ease';
      backdrop.style.background = '';
      currentDy = 0;
    }

    function beginTracking(clientX, clientY, target, isMouse) {
      if (destroyed || closed) return false;
      var handleEl = getHandleEl();
      var headerEl = getHeaderEl();
      var scrollEl = getScrollEl();

      var onHandle = Boolean(handleEl && (target === handleEl || handleEl.contains(target)));
      var onHeader = Boolean(headerEl && (target === headerEl || headerEl.contains(target)));

      if (onHandle) {
        fromHandle = true;
      } else if (onHeader) {
        if (isInteractiveTarget(target)) return false;
        fromHandle = true;
      } else {
        if (isMouse || isInteractiveTarget(target)) return false;
        if (hasScrolledAncestor(target)) return false;
        if (scrollEl && scrollEl.scrollTop > 1) return false;
        fromHandle = false;
      }

      tracking = true;
      activeDrag = fromHandle;
      startX = clientX;
      startY = clientY;
      lastY = clientY;
      lastTime = Date.now();
      velocityY = 0;
      currentDy = 0;
      if (activeDrag) {
        sheet.style.animation = 'none';
        sheet.style.transition = 'none';
      }
      return true;
    }

    function updateTracking(clientX, clientY, ev) {
      if (!tracking || destroyed || closed) return;
      var dx = clientX - startX;
      var dy = clientY - startY;

      if (!activeDrag) {
        var scrollEl = getScrollEl();
        if (hasScrolledAncestor(ev && ev.target) || (scrollEl && scrollEl.scrollTop > 1)) {
          tracking = false;
          return;
        }
        if (dy > 6 && dy > Math.abs(dx) * 1.2) {
          activeDrag = true;
          sheet.style.animation = 'none';
          sheet.style.transition = 'none';
        } else if (dy < -4 || Math.abs(dx) > 10) {
          tracking = false;
          return;
        } else {
          return;
        }
      }

      if (ev && ev.cancelable) {
        ev.preventDefault();
      }
      var now = Date.now();
      var dt = Math.max(1, now - lastTime);
      velocityY = (clientY - lastY) / dt;
      lastY = clientY;
      lastTime = now;

      var rawDy = Math.max(0, dy);
      var effectiveDy = canDismiss() ? rawDy : (rawDy * 0.25);
      currentDy = effectiveDy;
      sheet.style.transform = 'translateY(' + effectiveDy.toFixed(1) + 'px)';

      var h = Math.max(200, sheet.offsetHeight || 420);
      var progress = Math.min(1, effectiveDy / h);
      var alpha = Math.max(0, 0.56 * (1 - progress * 0.85));
      backdrop.style.transition = 'none';
      backdrop.style.background = 'rgba(0, 0, 0, ' + alpha.toFixed(3) + ')';
    }

    function finishTracking() {
      if (!tracking) return;
      tracking = false;
      if (!activeDrag) return;
      activeDrag = false;

      var h = Math.max(200, sheet.offsetHeight || 420);
      var threshold = Math.min(100, h * 0.24);
      if (canDismiss() && (currentDy > threshold || (velocityY > 0.5 && currentDy > 28))) {
        dismissAnimated();
      } else {
        springBack();
      }
    }

    function onTouchStart(ev) {
      if (!ev.touches || ev.touches.length !== 1) return;
      beginTracking(ev.touches[0].clientX, ev.touches[0].clientY, ev.target, false);
    }

    function onTouchMove(ev) {
      if (!tracking || !ev.touches || ev.touches.length !== 1) return;
      updateTracking(ev.touches[0].clientX, ev.touches[0].clientY, ev);
    }

    function onTouchEnd() {
      finishTracking();
    }

    function onMouseDown(ev) {
      if (ev.button !== 0) return;
      if (beginTracking(ev.clientX, ev.clientY, ev.target, true)) {
        ev.preventDefault();
      }
    }

    function onMouseMove(ev) {
      if (!tracking) return;
      updateTracking(ev.clientX, ev.clientY, ev);
    }

    function onMouseUp() {
      finishTracking();
    }

    function onKeyDown(ev) {
      if (ev.key === 'Escape' && !destroyed && !closed) {
        if (!doc.body.contains(backdrop)) {
          cleanup();
          return;
        }
        if (canDismiss()) {
          ev.stopPropagation();
          dismissAnimated();
        }
      }
    }

    sheet.addEventListener('touchstart', onTouchStart, { passive: true });
    sheet.addEventListener('touchmove', onTouchMove, { passive: false });
    sheet.addEventListener('touchend', onTouchEnd, { passive: true });
    sheet.addEventListener('touchcancel', onTouchEnd, { passive: true });
    sheet.addEventListener('mousedown', onMouseDown);
    doc.addEventListener('mousemove', onMouseMove);
    doc.addEventListener('mouseup', onMouseUp);
    doc.addEventListener('keydown', onKeyDown);

    return {
      destroy: cleanup,
      dismissAnimated: dismissAnimated
    };
  };
}

function installAndroidBackHandler(global, doc) {
  global.__agHandleAndroidBack = function () {
    try {
      // 0. Close any open custom option picker bottom sheet first
      var pickerBackdrop = doc.querySelector('.agy-picker-backdrop');
      if (pickerBackdrop) {
        if (typeof global.__agCloseOptionPicker === 'function') {
          global.__agCloseOptionPicker();
          return true;
        }
        pickerBackdrop.remove();
        return true;
      }

      // 1. Close Remote Desktop, Google Accounts, Skills & Plugins Catalogue, or AI Models modal if open
      var remoteBackdrop = doc.querySelector('.agy-remote-backdrop');
      if (remoteBackdrop) {
        if (global.__agRemoteDesktop && typeof global.__agRemoteDesktop.closeModal === 'function') {
          global.__agRemoteDesktop.closeModal();
          return true;
        }
        remoteBackdrop.remove();
        return true;
      }

      var gaBackdrop = doc.querySelector('.agy-ga-backdrop');
      if (gaBackdrop) {
        if (global.__agGoogleAccounts && typeof global.__agGoogleAccounts.closeModal === 'function') {
          global.__agGoogleAccounts.closeModal();
          return true;
        }
        gaBackdrop.remove();
        return true;
      }

      var catBackdrop = doc.querySelector('.agy-cat-backdrop');
      if (catBackdrop) {
        if (global.__agCatalogue && typeof global.__agCatalogue.closeModal === 'function') {
          global.__agCatalogue.closeModal();
          return true;
        }
        catBackdrop.remove();
        return true;
      }

      var aiBackdrop = doc.querySelector('.agy-ai-backdrop');
      if (aiBackdrop) {
        var aiApi = global.__agAiModels || global.__agAiModelsMenu;
        if (aiApi && typeof aiApi.closeModal === 'function') {
          aiApi.closeModal();
          return true;
        }
        aiBackdrop.remove();
        return true;
      }

      // 2. Close open Settings navigation drawer, responsive sidebar drawer, or right side-panel popover if open
      var settingsMenuBackdrop = doc.querySelector('[data-testid="settings-menu-backdrop"]');
      if (settingsMenuBackdrop) {
        settingsMenuBackdrop.click();
        return true;
      }

      var sidebarBackdrop = doc.querySelector('[data-testid="sidebar-popover-backdrop"]');
      if (sidebarBackdrop) {
        var sbPointerEvents = sidebarBackdrop.style ? sidebarBackdrop.style.pointerEvents : '';
        if (sbPointerEvents !== 'auto' && global.getComputedStyle) {
          try { sbPointerEvents = global.getComputedStyle(sidebarBackdrop).pointerEvents; } catch (_) {}
        }
        if (sbPointerEvents === 'auto') {
          sidebarBackdrop.click();
          return true;
        }
      }

      var sidePanelBackdrop = doc.querySelector('[data-testid="side-panel-popover-backdrop"]');
      if (sidePanelBackdrop) {
        var spPointerEvents = sidePanelBackdrop.style ? sidePanelBackdrop.style.pointerEvents : '';
        if (spPointerEvents !== 'auto' && global.getComputedStyle) {
          try { spPointerEvents = global.getComputedStyle(sidePanelBackdrop).pointerEvents; } catch (_) {}
        }
        if (spPointerEvents === 'auto') {
          sidePanelBackdrop.click();
          return true;
        }
      }

      // 3. Close any open Radix / Base UI / standard dialog or popover
      var openDialogs = doc.querySelectorAll(
        '[role="dialog"][data-state="open"], [role="dialog"][data-open], [role="alertdialog"][data-state="open"], [role="alertdialog"][data-open], [role="menu"][data-open], [data-radix-popper-content-wrapper]'
      );
      if (openDialogs && openDialogs.length > 0) {
        doc.dispatchEvent(new KeyboardEvent('keydown', {
          key: 'Escape',
          code: 'Escape',
          keyCode: 27,
          which: 27,
          bubbles: true,
          cancelable: true
        }));
        return true;
      }

      // 4. Blur active input if focused
      if (doc.activeElement && isEditableInputTarget(doc.activeElement)) {
        doc.activeElement.blur();
        return true;
      }
    } catch (_) {}
    return false;
  };
}

function installMobileLayoutStyles(doc) {
  if (doc.querySelector('style[data-agy="mobile-layout-fixes"]')) return;
  var style = doc.createElement('style');
  style.setAttribute('data-agy', 'mobile-layout-fixes');
  style.textContent = [
    '.entrance-auth-panel {',
    '  width: 100% !important;',
    '  max-width: 100vw !important;',
    '  padding-left: 20px !important;',
    '  padding-right: 20px !important;',
    '  box-sizing: border-box !important;',
    '}',
    '.entrance-auth-panel > div {',
    '  width: 100% !important;',
    '  max-width: min(440px, calc(100vw - 40px)) !important;',
    '  box-sizing: border-box !important;',
    '  margin-left: auto !important;',
    '  margin-right: auto !important;',
    '}',
    '.entrance-auth-panel button {',
    '  max-width: 100% !important;',
    '  box-sizing: border-box !important;',
    '}',
    '@media (max-width: 540px) {',
    '  [class*="w-[480px]"] {',
    '    width: min(100%, calc(100vw - 40px)) !important;',
    '    max-width: min(440px, calc(100vw - 40px)) !important;',
    '    box-sizing: border-box !important;',
    '    margin-left: auto !important;',
    '    margin-right: auto !important;',
    '  }',
    '  [role="radiogroup"].flex.gap-6 {',
    '    flex-wrap: wrap !important;',
    '    padding-left: 20px !important;',
    '    padding-right: 20px !important;',
    '    gap: 12px !important;',
    '    box-sizing: border-box !important;',
    '  }',
    '  [role="radiogroup"] > button.w-60 {',
    '    width: min(100%, 340px) !important;',
    '  }',
    '}',
    '@media (max-width: 640px) {',
    '  .agy-card > div.flex.justify-between,',
    '  .agy-card > div > div.flex.justify-between {',
    '    flex-wrap: wrap !important;',
    '    row-gap: 8px !important;',
    '    column-gap: 12px !important;',
    '  }',
    '  .agy-card > div.flex.justify-between > div.flex-1,',
    '  .agy-card > div > div.flex.justify-between > div.flex-1 {',
    '    flex: 1 1 200px !important;',
    '    min-width: 0 !important;',
    '  }',
    '  .agy-card > div.flex.justify-between > div.shrink-0,',
    '  .agy-card > div > div.flex.justify-between > div.shrink-0 {',
    '    max-width: 100% !important;',
    '  }',
    '  .agy-card > div.flex.justify-between > div.shrink-0 button,',
    '  .agy-card > div > div.flex.justify-between > div.shrink-0 button,',
    '  .agy-card > div.flex.justify-between > div.shrink-0 [role="combobox"],',
    '  .agy-card > div > div.flex.justify-between > div.shrink-0 [role="combobox"],',
    '  .agy-card > div.flex.justify-between > div.shrink-0 select,',
    '  .agy-card > div > div.flex.justify-between > div.shrink-0 select {',
    '    max-width: 100% !important;',
    '  }',
    '}',
    'html[data-agy-desktop-mode="true"][data-agy-narrow="true"] [data-testid="sidebar-popover-backdrop"] + div[role="dialog"] {',
    '  width: min(296px, 84vw) !important;',
    '  min-width: min(260px, 84vw) !important;',
    '  max-width: 86vw !important;',
    '}',
    'html[data-agy-desktop-mode="true"][data-agy-narrow="true"] .agy-shell {',
    '  overflow-x: clip !important;',
    '}',
    'html[data-agy-desktop-mode="true"][data-agy-narrow="true"] .agy-shell header,',
    'html[data-agy-desktop-mode="true"][data-agy-narrow="true"] .agy-shell main {',
    '  min-width: 0 !important;',
    '  max-width: 100% !important;',
    '}'
  ].join('\n');
  (doc.head || doc.documentElement).appendChild(style);
}

function installMobileUx(global, doc) {
  try {
    installMobileLayoutStyles(doc);
    installSwipeDismissHelper(global, doc);
    installAndroidBackHandler(global, doc);
  } catch (e) {}
}

/**
 * patches/web_optimizations/public-api.js - install and expose.
 */
var global = window;

if (global.__AG_WEB_OPTIMIZATIONS__) return;
global.__AG_WEB_OPTIMIZATIONS__ = true;

var doc = global.document;
if (!doc) return;

installTaps(doc);
installViewport(global, doc);
installGpu(doc);
installMobileUx(global, doc);

global.__agWebOptimizations = { installed: true };



})();
