/**
 * patches/web_optimizations/taps.js - eliminate 300ms double-tap delay, refine
 * touch targets/scrollbars, and wire native Android haptic feedback on taps.
 */
'use strict';

function triggerNativeHaptic(type) {
  try {
    var a = window.Android || window.AndroidBridge;
    if (a && typeof a.performHapticFeedback === 'function') {
      a.performHapticFeedback(window.__AG_NATIVE_BRIDGE_TOKEN__ || '', type || 'tap');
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
        'button[data-testid="chat-composer-attach"],' +
        'button[data-testid$="-composer-attach"],' +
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

