/**
 * patches/terminal_mobile/scroll.js - Smooth vertical touch scrolling with
 * momentum inertia, alternate-screen scroll translation, jump-to-bottom tracking,
 * and long-press-to-select support for xterm.js on Android WebView.
 */

function getTermCellHeight(term) {
  try {
    var h = term && term._core && term._core._renderService &&
      term._core._renderService.dimensions &&
      term._core._renderService.dimensions.css &&
      term._core._renderService.dimensions.css.cell &&
      term._core._renderService.dimensions.css.cell.height;
    if (typeof h === 'number' && isFinite(h) && h >= 8) {
      return h;
    }
  } catch (_) {}
  return 17;
}

function isTermAlternateBuffer(term) {
  try {
    return Boolean(term && term.buffer && term.buffer.active && term.buffer.active.type === 'alternate');
  } catch (_) {
    return false;
  }
}

function isTermScrolledUp(term) {
  try {
    var buf = term && term.buffer && term.buffer.active;
    if (!buf || buf.type === 'alternate') return false;
    return buf.baseY > 0 && buf.viewportY < buf.baseY;
  } catch (_) {
    return false;
  }
}

function scrollTerminalByLines(term, lines) {
  if (!term || !lines) return false;
  var count = Math.trunc(lines);
  if (count === 0) return false;

  if (isTermAlternateBuffer(term)) {
    var steps = Math.min(Math.abs(count), 6);
    var appCursor = Boolean(term.modes && term.modes.applicationCursorKeysMode);
    var seq = count > 0
      ? getKeySequence('down', { appCursorKeys: appCursor })
      : getKeySequence('up', { appCursorKeys: appCursor });
    if (seq && typeof term.input === 'function') {
      var payload = '';
      for (var i = 0; i < steps; i++) payload += seq;
      term.input(payload, true);
      return true;
    }
    return false;
  }

  if (typeof term.scrollLines === 'function') {
    term.scrollLines(count);
    return true;
  }
  return false;
}

function attachTerminalTouchScroll(entry) {
  var term = entry.term;
  var targetEl = entry.containerEl;
  if (!term || !targetEl) return function () {};

  var tracking = false;
  var scrolling = false;
  var startX = 0;
  var startY = 0;
  var lastY = 0;
  var lastTime = 0;
  var accumPx = 0;
  var velocityPxPerMs = 0;
  var inertiaRaf = 0;
  var longPressTimer = null;
  var longPressTriggered = false;
  var lastScrollEndMs = 0;

  function cancelInertia() {
    if (inertiaRaf) {
      try {
        if (typeof cancelAnimationFrame === 'function') cancelAnimationFrame(inertiaRaf);
      } catch (_) {}
      inertiaRaf = 0;
    }
  }

  function clearLongPress() {
    if (longPressTimer) {
      clearTimeout(longPressTimer);
      longPressTimer = null;
    }
  }

  function notifyScrollState() {
    if (typeof entry.updateScrollBottomPill === 'function') {
      entry.updateScrollBottomPill();
    }
  }

  function startInertia(initialVel) {
    if (isTermAlternateBuffer(term)) return;
    if (Math.abs(initialVel) < 0.18) return;
    cancelInertia();
    var vel = Math.max(-3.2, Math.min(3.2, initialVel));
    var carryPx = 0;
    var prevTs = Date.now();

    function step() {
      inertiaRaf = 0;
      var now = Date.now();
      var dt = Math.min(34, Math.max(8, now - prevTs));
      prevTs = now;

      carryPx += vel * dt;
      var cellH = getTermCellHeight(term);
      var lines = Math.trunc(carryPx / cellH);
      if (lines !== 0) {
        carryPx -= lines * cellH;
        var buf = term.buffer && term.buffer.active;
        var beforeY = buf ? buf.viewportY : -1;
        scrollTerminalByLines(term, lines);
        notifyScrollState();
        var afterY = buf ? buf.viewportY : -1;
        if (beforeY !== -1 && afterY === beforeY) {
          return;
        }
      }

      vel *= Math.pow(0.92, dt / 16);
      if (Math.abs(vel) >= 0.05 && typeof requestAnimationFrame === 'function') {
        inertiaRaf = requestAnimationFrame(step);
      }
    }

    if (typeof requestAnimationFrame === 'function') {
      inertiaRaf = requestAnimationFrame(step);
    }
  }

  function onTouchStart(ev) {
    if (!ev.touches || ev.touches.length !== 1) {
      tracking = false;
      scrolling = false;
      clearLongPress();
      return;
    }
    var touchEl = ev.target && ev.target.nodeType === 1 ? ev.target : (ev.target && ev.target.parentElement);
    if (touchEl && typeof touchEl.closest === 'function' && touchEl.closest('.agy-term-toolbar, .agy-term-scroll-bottom-btn, [data-testid="terminal-password-prompt-blocked"], .selection-popup')) {
      return;
    }
    cancelInertia();
    clearLongPress();
    var t = ev.touches[0];
    tracking = true;
    scrolling = false;
    longPressTriggered = false;
    startX = t.clientX;
    startY = t.clientY;
    lastY = t.clientY;
    lastTime = Date.now();
    accumPx = 0;
    velocityPxPerMs = 0;

    if (typeof entry.onActive === 'function') {
      entry.onActive();
    }

    longPressTimer = setTimeout(function () {
      longPressTimer = null;
      if (tracking && !scrolling) {
        longPressTriggered = true;
        tracking = false;
        triggerTermHaptic('long_press');
        if (typeof openSelectCopyModal === 'function') {
          openSelectCopyModal(term);
        }
      }
    }, 560);
  }

  function onTouchMove(ev) {
    if (!tracking || !ev.touches || ev.touches.length !== 1) return;
    var t = ev.touches[0];
    var dx = t.clientX - startX;
    var dy = t.clientY - startY;

    if (!scrolling) {
      if (Math.abs(dx) > 8 || Math.abs(dy) > 8) {
        clearLongPress();
      }
      if (Math.abs(dx) > 12 && Math.abs(dx) > Math.abs(dy) * 1.15) {
        tracking = false;
        return;
      }
      if (Math.abs(dy) > 8 && Math.abs(dy) > Math.abs(dx) * 1.1) {
        scrolling = true;
        accumPx = 0;
      } else {
        return;
      }
    }

    if (ev.cancelable) {
      ev.preventDefault();
    }
    ev.stopPropagation();

    var now = Date.now();
    var dt = Math.max(1, now - lastTime);
    // Finger moving UP => positive deltaY => scroll DOWN toward latest output.
    // Finger moving DOWN => negative deltaY => scroll UP into scrollback history.
    var deltaY = lastY - t.clientY;
    lastY = t.clientY;
    lastTime = now;

    var instVel = deltaY / dt;
    velocityPxPerMs = velocityPxPerMs * 0.55 + instVel * 0.45;
    accumPx += deltaY;

    var cellH = getTermCellHeight(term);
    var lines = Math.trunc(accumPx / cellH);
    if (lines !== 0) {
      accumPx -= lines * cellH;
      scrollTerminalByLines(term, lines);
      notifyScrollState();
    }
  }

  function onTouchEnd(ev) {
    clearLongPress();
    if (!tracking && !longPressTriggered) return;
    var wasScrolling = scrolling;
    var wasLongPress = longPressTriggered;
    var vel = velocityPxPerMs;
    var dtSinceLast = Date.now() - lastTime;

    tracking = false;
    scrolling = false;
    longPressTriggered = false;

    if (wasLongPress) {
      if (ev && ev.cancelable) ev.preventDefault();
      return;
    }

    if (wasScrolling) {
      lastScrollEndMs = Date.now();
      if (ev && ev.cancelable) ev.preventDefault();
      if (dtSinceLast < 120) {
        startInertia(vel);
      }
      notifyScrollState();
    }
  }

  function onClickCapture(ev) {
    if (Date.now() - lastScrollEndMs < 240) {
      ev.preventDefault();
      ev.stopPropagation();
    }
  }

  var scrollDisposable = null;
  try {
    if (typeof term.onScroll === 'function') {
      scrollDisposable = term.onScroll(notifyScrollState);
    }
  } catch (_) {}

  targetEl.addEventListener('touchstart', onTouchStart, { passive: true, capture: true });
  targetEl.addEventListener('touchmove', onTouchMove, { passive: false, capture: true });
  targetEl.addEventListener('touchend', onTouchEnd, { passive: false, capture: true });
  targetEl.addEventListener('touchcancel', onTouchEnd, { passive: true, capture: true });
  targetEl.addEventListener('click', onClickCapture, true);

  return function cleanup() {
    cancelInertia();
    clearLongPress();
    targetEl.removeEventListener('touchstart', onTouchStart, { capture: true });
    targetEl.removeEventListener('touchmove', onTouchMove, { capture: true });
    targetEl.removeEventListener('touchend', onTouchEnd, { capture: true });
    targetEl.removeEventListener('touchcancel', onTouchEnd, { capture: true });
    targetEl.removeEventListener('click', onClickCapture, true);
    if (scrollDisposable && typeof scrollDisposable.dispose === 'function') {
      try { scrollDisposable.dispose(); } catch (_) {}
    }
  };
}
