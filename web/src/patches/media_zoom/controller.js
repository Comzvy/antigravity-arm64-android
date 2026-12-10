/**
 * patches/media_zoom/controller.js - Unified GPU-accelerated zoom & pan
 * gesture engine supporting:
 *   - Two-finger pinch-to-zoom + simultaneous two-finger pan anchored at midpoint
 *   - One-finger touch pan & mouse drag with smooth inertia & smart bounds clamping
 *   - Double-tap (touch) & double-click (mouse) smart zoom anchored at tap point
 *   - Cursor-anchored mouse wheel / trackpad zoom
 *   - Keyboard shortcuts (+, -, 0, 1, arrow pan when zoomed)
 *   - Crisp SVG re-rasterization settle lifecycle & zero-leak teardown
 */

function createZoomController(opts) {
  var stage = opts && opts.stage;
  var transformEl = opts && opts.transformEl;
  var contentEl = (opts && opts.contentEl) || transformEl;
  var keyScopeEl = (opts && opts.keyScopeEl) || stage;
  var contextMenuScopeEl = (opts && opts.contextMenuScopeEl) || stage;
  var wheelZoomWithoutCtrl = opts && opts.wheelZoomWithoutCtrl !== undefined ? Boolean(opts.wheelZoomWithoutCtrl) : true;
  var allowMousePanFn = typeof (opts && opts.allowMousePan) === 'function' ? opts.allowMousePan : null;
  var onBackdropTap = typeof (opts && opts.onBackdropTap) === 'function' ? opts.onBackdropTap : null;
  var onStateChange = typeof (opts && opts.onStateChange) === 'function' ? opts.onStateChange : null;

  var doc = (stage && stage.ownerDocument) || document;
  var win = (doc && doc.defaultView) || window;

  var state = { scale: 1, tx: 0, ty: 0 };
  var destroyed = false;

  // RAF / animation / settle timers
  var renderRafId = 0;
  var inertiaRafId = 0;
  var animTimerId = 0;
  var settleTimerId = 0;
  var isAnimating = false;
  var isInteracting = false;

  // Touch / gesture tracking
  var gestureMode = 'none'; // 'none' | 'pan' | 'pinch'
  var dragStartX = 0;
  var dragStartY = 0;
  var dragOriginTx = 0;
  var dragOriginTy = 0;
  var dragMoved = false;
  var dragTouchId = null;

  var pinchStartState = null;
  var pinchStartMid = null;
  var pinchStartDist = 1;

  // Velocity tracking for smooth inertia
  var velX = 0;
  var velY = 0;
  var lastMoveX = 0;
  var lastMoveY = 0;
  var lastMoveTime = 0;

  // Tap & double-tap tracking
  var tapStart = null;
  var lastTap = null;
  var lastTouchEndMs = 0;
  var suppressClickUntil = 0;

  // Mouse drag tracking
  var mouseDragging = false;
  var spaceHeld = false;

  // Cached natural/base dimensions fallback
  var cachedBaseW = 0;
  var cachedBaseH = 0;

  function measureMetrics() {
    var sr = stage && typeof stage.getBoundingClientRect === 'function'
      ? stage.getBoundingClientRect()
      : { left: 0, top: 0, width: (stage && stage.clientWidth) || 360, height: (stage && stage.clientHeight) || 640 };
    var stageW = Math.max(1, Number(sr.width) || (stage && stage.clientWidth) || 360);
    var stageH = Math.max(1, Number(sr.height) || (stage && stage.clientHeight) || 640);
    var centerX = (Number(sr.left) || 0) + stageW / 2;
    var centerY = (Number(sr.top) || 0) + stageH / 2;

    var el = contentEl;
    if (el && el.tagName && el.tagName.toLowerCase() !== 'img' && typeof el.querySelector === 'function') {
      var innerImg = el.querySelector('img');
      if (innerImg) el = innerImg;
    }

    var baseW = 0;
    var baseH = 0;
    if (el) {
      if (Number(el.offsetWidth) > 0 && Number(el.offsetHeight) > 0) {
        baseW = Number(el.offsetWidth);
        baseH = Number(el.offsetHeight);
      } else if (typeof el.getBoundingClientRect === 'function') {
        var cr = el.getBoundingClientRect();
        if (cr && cr.width > 0 && cr.height > 0) {
          if (Math.abs(state.scale - 1) <= 0.01) {
            baseW = cr.width;
            baseH = cr.height;
          } else if (cachedBaseW > 0 && cachedBaseH > 0) {
            baseW = cachedBaseW;
            baseH = cachedBaseH;
          } else {
            baseW = cr.width / (state.scale || 1);
            baseH = cr.height / (state.scale || 1);
          }
        }
      }
    }

    if (baseW > 0 && baseH > 0) {
      cachedBaseW = baseW;
      cachedBaseH = baseH;
    } else {
      baseW = cachedBaseW || stageW;
      baseH = cachedBaseH || stageH;
    }

    var naturalW = el ? (Number(el.naturalWidth) || 0) : 0;
    var naturalH = el ? (Number(el.naturalHeight) || 0) : 0;

    return {
      stageW: stageW,
      stageH: stageH,
      centerX: centerX,
      centerY: centerY,
      baseW: baseW,
      baseH: baseH,
      naturalW: naturalW,
      naturalH: naturalH
    };
  }

  function updateStageClasses() {
    if (!stage || !stage.classList) return;
    if (isInteracting) stage.classList.add('agy-mz-interacting');
    else stage.classList.remove('agy-mz-interacting');

    if (isAnimating) stage.classList.add('agy-mz-animating');
    else stage.classList.remove('agy-mz-animating');

    if (state.scale > 1.01) stage.classList.add('agy-mz-can-pan');
    else stage.classList.remove('agy-mz-can-pan');

    if (gestureMode === 'pan' || mouseDragging) stage.classList.add('agy-mz-dragging');
    else stage.classList.remove('agy-mz-dragging');
  }

  function applyTransformNow() {
    renderRafId = 0;
    if (destroyed || !transformEl || !transformEl.style) return;
    var txStr = (Math.round(state.tx * 100) / 100) + 'px';
    var tyStr = (Math.round(state.ty * 100) / 100) + 'px';
    var scStr = String(Math.round(state.scale * 10000) / 10000);
    transformEl.style.transform = 'translate3d(' + txStr + ', ' + tyStr + ', 0) scale(' + scStr + ')';
    updateStageClasses();
    if (onStateChange) {
      try {
        onStateChange({ scale: state.scale, tx: state.tx, ty: state.ty, atFit: mzIsAtFit(state) });
      } catch (_) {}
    }
  }

  function scheduleRender(immediate) {
    if (destroyed) return;
    if (immediate) {
      if (renderRafId) {
        cancelRaf(renderRafId);
        renderRafId = 0;
      }
      applyTransformNow();
      return;
    }
    if (!renderRafId) {
      renderRafId = scheduleRaf(applyTransformNow);
    }
  }

  function stopInertia() {
    if (inertiaRafId) {
      cancelRaf(inertiaRafId);
      inertiaRafId = 0;
    }
  }

  function clearAnimation() {
    if (animTimerId) {
      clearTimeout(animTimerId);
      animTimerId = 0;
    }
    isAnimating = false;
  }

  function dismissOpenContextMenus() {
    if (!doc || typeof doc.querySelector !== 'function') return false;
    var popup = null;
    try {
      popup = doc.querySelector(MZ_CONTEXT_MENU_POPUP_SELECTOR);
    } catch (_) {
      popup = null;
    }
    if (!popup) return false;
    try {
      if (typeof KeyboardEvent === 'function') {
        var esc = new KeyboardEvent('keydown', {
          key: 'Escape',
          code: 'Escape',
          keyCode: 27,
          which: 27,
          bubbles: true,
          cancelable: true
        });
        try { esc.__agyMzInternalDismiss = true; } catch (_) {}
        if (typeof popup.dispatchEvent === 'function') {
          popup.dispatchEvent(esc);
          return true;
        }
        if (typeof doc.dispatchEvent === 'function') {
          doc.dispatchEvent(esc);
          return true;
        }
      }
    } catch (_) {}
    return false;
  }

  function beginInteraction() {
    dismissOpenContextMenus();
    stopInertia();
    clearAnimation();
    if (settleTimerId) {
      clearTimeout(settleTimerId);
      settleTimerId = 0;
    }
    isInteracting = true;
    updateStageClasses();
  }

  function scheduleSettle() {
    if (settleTimerId) clearTimeout(settleTimerId);
    settleTimerId = setTimeout(function () {
      settleTimerId = 0;
      if (destroyed || gestureMode !== 'none' || mouseDragging || inertiaRafId) return;
      isInteracting = false;
      updateStageClasses();
    }, 140);
  }

  function setState(nextScale, nextTx, nextTy, animate) {
    if (destroyed) return;
    dismissOpenContextMenus();
    var m = measureMetrics();
    var s = mzClampZoom(nextScale);
    var clamped = mzClampPan(nextTx, nextTy, m.stageW, m.stageH, m.baseW, m.baseH, s);
    state.scale = s;
    state.tx = clamped.x;
    state.ty = clamped.y;

    if (animate) {
      stopInertia();
      if (settleTimerId) {
        clearTimeout(settleTimerId);
        settleTimerId = 0;
      }
      isInteracting = false;
      isAnimating = true;
      updateStageClasses();
      scheduleRender(true);
      if (animTimerId) clearTimeout(animTimerId);
      animTimerId = setTimeout(function () {
        animTimerId = 0;
        isAnimating = false;
        updateStageClasses();
      }, MZ_ANIM_DURATION_MS + 30);
    } else {
      clearAnimation();
      scheduleRender(false);
    }
  }

  function zoomTo(targetScale, anchorClientX, anchorClientY, animate) {
    var m = measureMetrics();
    var ax = typeof anchorClientX === 'number' && Number.isFinite(anchorClientX) ? (anchorClientX - m.centerX) : 0;
    var ay = typeof anchorClientY === 'number' && Number.isFinite(anchorClientY) ? (anchorClientY - m.centerY) : 0;
    var next = mzZoomAtPoint(state, targetScale, ax, ay, m);
    setState(next.scale, next.tx, next.ty, Boolean(animate));
  }

  function zoomByStep(direction, animate) {
    var nextScale = mzGetNextZoomStep(state.scale, direction);
    zoomTo(nextScale, undefined, undefined, animate !== false);
  }

  function resetToFit(animate) {
    setState(1, 0, 0, animate !== false);
  }

  function toggleActualOrFit(animate) {
    if (!mzIsAtFit(state)) {
      resetToFit(animate !== false);
      return;
    }
    var m = measureMetrics();
    var actual = mzComputeActualSizeScale(m);
    zoomTo(actual, undefined, undefined, animate !== false);
  }

  function handleSmartDoubleTap(clientX, clientY) {
    var m = measureMetrics();
    var decision = mzComputeSmartDoubleTapScale(state, m);
    triggerMzHaptic('tap');
    if (decision.isReset) {
      resetToFit(true);
    } else {
      zoomTo(decision.targetScale, clientX, clientY, true);
    }
  }

  function startInertiaLoop() {
    stopInertia();
    var m = measureMetrics();
    var bounds = mzComputePanBounds(m.stageW, m.stageH, m.baseW, m.baseH, state.scale);
    if (bounds.maxX <= 0 && bounds.maxY <= 0) {
      velX = 0;
      velY = 0;
      scheduleSettle();
      return;
    }
    if (Math.hypot(velX, velY) < MZ_INERTIA_MIN_VELOCITY) {
      velX = 0;
      velY = 0;
      scheduleSettle();
      return;
    }

    var prevTime = nowMs();
    function tick(ts) {
      inertiaRafId = 0;
      if (destroyed || gestureMode !== 'none' || mouseDragging) return;
      var now = typeof ts === 'number' && ts > 0 ? ts : nowMs();
      var dt = Math.max(1, now - prevTime);
      prevTime = now;

      var metrics = measureMetrics();
      var step = mzStepInertia(state, velX, velY, dt, metrics);
      state.tx = step.tx;
      state.ty = step.ty;
      velX = step.vx;
      velY = step.vy;
      applyTransformNow();

      if (!step.done) {
        inertiaRafId = scheduleRaf(tick);
      } else {
        scheduleSettle();
      }
    }
    inertiaRafId = scheduleRaf(tick);
  }

  function recordVelocitySample(x, y) {
    var now = nowMs();
    var dt = now - lastMoveTime;
    if (dt > 0 && dt < 120) {
      var instVx = (x - lastMoveX) / dt;
      var instVy = (y - lastMoveY) / dt;
      velX = velX * 0.45 + instVx * 0.55;
      velY = velY * 0.45 + instVy * 0.55;
    }
    lastMoveX = x;
    lastMoveY = y;
    lastMoveTime = now;
  }

  function findTouchById(touchList, id) {
    if (!touchList) return null;
    for (var i = 0; i < touchList.length; i++) {
      if (touchList[i].identifier === id) return touchList[i];
    }
    return null;
  }

  function initPinch(t0, t1) {
    var m = measureMetrics();
    gestureMode = 'pinch';
    tapStart = null;
    lastTap = null;
    dragMoved = true;
    velX = 0;
    velY = 0;
    pinchStartState = { scale: state.scale, tx: state.tx, ty: state.ty };
    pinchStartMid = {
      x: (t0.clientX + t1.clientX) / 2 - m.centerX,
      y: (t0.clientY + t1.clientY) / 2 - m.centerY
    };
    pinchStartDist = Math.max(1, Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY));
    suppressClickUntil = nowMs() + 450;
    beginInteraction();
  }

  function initTouchPan(t, isFreshStart) {
    gestureMode = 'pan';
    dragTouchId = t.identifier;
    dragStartX = t.clientX;
    dragStartY = t.clientY;
    dragOriginTx = state.tx;
    dragOriginTy = state.ty;
    dragMoved = !isFreshStart;
    velX = 0;
    velY = 0;
    lastMoveX = t.clientX;
    lastMoveY = t.clientY;
    lastMoveTime = nowMs();
    if (isFreshStart) {
      tapStart = { x: t.clientX, y: t.clientY, time: nowMs(), target: t.target };
    } else {
      tapStart = null;
    }
    beginInteraction();
  }

  var MZ_STAGE_INTERACTIVE_SELECTOR = [
    'button',
    'a[href]',
    '[role="button"]',
    '[role="menuitem"]',
    '[role="option"]',
    '[role="checkbox"]',
    '[role="radio"]',
    '[role="switch"]',
    '[role="combobox"]',
    'input',
    'textarea',
    'select',
    '[contenteditable="true"]',
    '[data-agy-no-zoom]'
  ].join(',');

  function getEventElement(target) {
    if (!target) return null;
    if (target.nodeType === 1) return target;
    return target.parentElement || null;
  }

  function isEventInsideEl(ev, el) {
    if (!ev || !el) return false;
    var t = getEventElement(ev.target);
    if (!t) return false;
    if (t === el) return true;
    return typeof el.contains === 'function' ? el.contains(t) : false;
  }

  function isEventInsideStage(ev) {
    return isEventInsideEl(ev, stage);
  }

  function isEventInsideContextMenuScope(ev) {
    if (contextMenuScopeEl && contextMenuScopeEl.hasAttribute && contextMenuScopeEl.hasAttribute('data-closed')) {
      return false;
    }
    return isEventInsideEl(ev, contextMenuScopeEl) ||
      isEventInsideEl(ev, stage) ||
      isEventInsideEl(ev, contentEl);
  }

  function isInteractiveInsideStage(target) {
    var el = getEventElement(target);
    if (!el || el === stage || el === contentEl) return false;
    var match = null;
    try {
      match = typeof el.closest === 'function' ? el.closest(MZ_STAGE_INTERACTIVE_SELECTOR) : null;
    } catch (_) {
      match = null;
    }
    if (!match || match === stage || match === contentEl) return false;
    return typeof stage.contains === 'function' ? stage.contains(match) : true;
  }

  function stopEventCompletely(ev) {
    if (!ev) return;
    if (ev.cancelable !== false && typeof ev.preventDefault === 'function') ev.preventDefault();
    if (typeof ev.stopImmediatePropagation === 'function') ev.stopImmediatePropagation();
    if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
  }

  function onContextMenuCapture(ev) {
    if (destroyed) return;
    if (!isEventInsideContextMenuScope(ev)) return;
    if (isEditableTarget(getEventElement(ev.target))) return;
    stopEventCompletely(ev);
  }

  function onTouchStart(ev) {
    if (destroyed || !ev.touches || ev.touches.length === 0) return;
    if (ev.touches.length >= 2) {
      if (ev.cancelable) ev.preventDefault();
      if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
      initPinch(ev.touches[0], ev.touches[1]);
      return;
    }
    if (ev.touches.length === 1) {
      if (isInteractiveInsideStage(ev.target)) return;
      // Prevent upstream Base UI ContextMenu.Trigger (onTouchStart) from arming
      // its 500ms touch long-press menu timer while viewing/panning/pinching.
      if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
      initTouchPan(ev.touches[0], true);
    }
  }

  function onTouchMove(ev) {
    if (destroyed || !ev.touches || ev.touches.length === 0) return;

    if (ev.touches.length >= 2) {
      if (ev.cancelable) ev.preventDefault();
      if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
      if (gestureMode !== 'pinch' || !pinchStartState) {
        initPinch(ev.touches[0], ev.touches[1]);
        return;
      }
      var t0 = ev.touches[0];
      var t1 = ev.touches[1];
      var m = measureMetrics();
      var currMid = {
        x: (t0.clientX + t1.clientX) / 2 - m.centerX,
        y: (t0.clientY + t1.clientY) / 2 - m.centerY
      };
      var currDist = Math.max(1, Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY));
      var next = mzComputePinchTransform(pinchStartState, pinchStartMid, pinchStartDist, currMid, currDist, m);
      state.scale = next.scale;
      state.tx = next.tx;
      state.ty = next.ty;
      suppressClickUntil = nowMs() + 450;
      scheduleRender(false);
      return;
    }

    if (gestureMode === 'pan' && ev.touches.length === 1) {
      if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
      var t = findTouchById(ev.touches, dragTouchId) || ev.touches[0];
      var dx = t.clientX - dragStartX;
      var dy = t.clientY - dragStartY;
      if (!dragMoved && Math.hypot(dx, dy) > MZ_TAP_MAX_MOVE_PX) {
        dragMoved = true;
        tapStart = null;
        suppressClickUntil = nowMs() + 400;
      }

      if (state.scale > 1.01) {
        if (ev.cancelable) ev.preventDefault();
        var metrics = measureMetrics();
        var clamped = mzClampPan(dragOriginTx + dx, dragOriginTy + dy, metrics.stageW, metrics.stageH, metrics.baseW, metrics.baseH, state.scale);
        state.tx = clamped.x;
        state.ty = clamped.y;
        recordVelocitySample(t.clientX, t.clientY);
        scheduleRender(false);
      } else if (dragMoved && ev.cancelable) {
        // Prevent background WebView scroll / overscroll while touching inside the viewer
        ev.preventDefault();
      }
    }
  }

  function onTouchEnd(ev) {
    if (destroyed) return;
    var remaining = ev.touches ? ev.touches.length : 0;

    // Seamless 2 -> 1 finger handoff without jumping
    if (gestureMode === 'pinch' && remaining === 1) {
      pinchStartState = null;
      initTouchPan(ev.touches[0], false);
      return;
    }

    if (remaining >= 2) {
      initPinch(ev.touches[0], ev.touches[1]);
      return;
    }

    var prevMode = gestureMode;
    gestureMode = 'none';
    pinchStartState = null;
    dragTouchId = null;

    var now = nowMs();
    lastTouchEndMs = now;

    if (prevMode === 'pan' && !dragMoved && tapStart) {
      var dt = now - tapStart.time;
      var changed = ev.changedTouches && ev.changedTouches[0];
      var endX = changed ? changed.clientX : tapStart.x;
      var endY = changed ? changed.clientY : tapStart.y;
      var moveDist = Math.hypot(endX - tapStart.x, endY - tapStart.y);
      var tappedTarget = tapStart.target;
      tapStart = null;

      if (dt <= MZ_TAP_MAX_DURATION_MS && moveDist <= MZ_TAP_MAX_MOVE_PX) {
        // Check double-tap!
        if (lastTap && (now - lastTap.time) <= MZ_DOUBLE_TAP_DELAY_MS &&
            Math.hypot(endX - lastTap.x, endY - lastTap.y) <= MZ_DOUBLE_TAP_MAX_DIST) {
          lastTap = null;
          suppressClickUntil = now + 500;
          if (ev.cancelable) ev.preventDefault();
          handleSmartDoubleTap(endX, endY);
          return;
        }
        // Only arm double-tap when tapping media or when not at Fit (tapping empty backdrop at 1x should dismiss immediately)
        if (tappedTarget !== stage || !mzIsAtFit(state)) {
          lastTap = { time: now, x: endX, y: endY };
        } else {
          lastTap = null;
        }
      }
      scheduleSettle();
      return;
    }

    tapStart = null;
    if (prevMode === 'pan' && dragMoved && state.scale > 1.01) {
      if ((now - lastMoveTime) > MZ_VELOCITY_STALE_MS) {
        velX = 0;
        velY = 0;
      }
      suppressClickUntil = now + 350;
      startInertiaLoop();
    } else {
      scheduleSettle();
    }
  }

  function onTouchCancel() {
    if (destroyed) return;
    gestureMode = 'none';
    pinchStartState = null;
    tapStart = null;
    dragTouchId = null;
    velX = 0;
    velY = 0;
    scheduleSettle();
  }

  function canStartMousePan(ev) {
    if (allowMousePanFn) return Boolean(allowMousePanFn(ev, state, spaceHeld));
    if (ev.button === 1) return true;
    return ev.button === 0 && state.scale > 1.01;
  }

  function onMouseDown(ev) {
    if (destroyed) return;
    if (!isEventInsideStage(ev)) return;
    if (isInteractiveInsideStage(ev.target)) return;
    if (!canStartMousePan(ev)) return;
    stopEventCompletely(ev);
    mouseDragging = true;
    dragStartX = ev.clientX;
    dragStartY = ev.clientY;
    dragOriginTx = state.tx;
    dragOriginTy = state.ty;
    dragMoved = false;
    velX = 0;
    velY = 0;
    lastMoveX = ev.clientX;
    lastMoveY = ev.clientY;
    lastMoveTime = nowMs();
    beginInteraction();
  }

  function onMouseMove(ev) {
    if (destroyed || !mouseDragging) return;
    var dx = ev.clientX - dragStartX;
    var dy = ev.clientY - dragStartY;
    if (!dragMoved && Math.hypot(dx, dy) > 4) {
      dragMoved = true;
      suppressClickUntil = nowMs() + 400;
    }
    var m = measureMetrics();
    var clamped = mzClampPan(dragOriginTx + dx, dragOriginTy + dy, m.stageW, m.stageH, m.baseW, m.baseH, state.scale);
    state.tx = clamped.x;
    state.ty = clamped.y;
    recordVelocitySample(ev.clientX, ev.clientY);
    scheduleRender(false);
  }

  function onMouseUp() {
    if (destroyed || !mouseDragging) return;
    mouseDragging = false;
    var now = nowMs();
    if (dragMoved) {
      suppressClickUntil = now + 350;
      if ((now - lastMoveTime) > MZ_VELOCITY_STALE_MS) {
        velX = 0;
        velY = 0;
      }
      startInertiaLoop();
    } else {
      scheduleSettle();
    }
  }

  function onDblClick(ev) {
    if (destroyed) return;
    if (!isEventInsideStage(ev)) return;
    if (isInteractiveInsideStage(ev.target)) return;
    stopEventCompletely(ev);
    if ((nowMs() - lastTouchEndMs) < MZ_SYNTH_DBLCLICK_SUPPRESS_MS) {
      return;
    }
    suppressClickUntil = nowMs() + 300;
    handleSmartDoubleTap(ev.clientX, ev.clientY);
  }

  function onWheel(ev) {
    if (destroyed) return;
    if (!isEventInsideStage(ev)) return;
    if (isInteractiveInsideStage(ev.target)) return;
    var isPinchCtrl = Boolean(ev.ctrlKey || ev.metaKey);
    if (wheelZoomWithoutCtrl || isPinchCtrl) {
      stopEventCompletely(ev);
      beginInteraction();
      var nextScale = mzComputeWheelScale(state.scale, ev.deltaY, ev.deltaMode, isPinchCtrl);
      var m = measureMetrics();
      var next = mzZoomAtPoint(state, nextScale, ev.clientX - m.centerX, ev.clientY - m.centerY, m);
      state.scale = next.scale;
      state.tx = next.tx;
      state.ty = next.ty;
      scheduleRender(false);
      scheduleSettle();
      return;
    }
    // Non-ctrl wheel in standalone file viewer tab: smooth clamped pan
    stopEventCompletely(ev);
    if (state.scale <= 1.01) return;
    beginInteraction();
    var metrics = measureMetrics();
    var clamped = mzClampPan(state.tx - (ev.deltaX || 0), state.ty - (ev.deltaY || 0), metrics.stageW, metrics.stageH, metrics.baseW, metrics.baseH, state.scale);
    state.tx = clamped.x;
    state.ty = clamped.y;
    scheduleRender(false);
    scheduleSettle();
  }

  function onStageClickCapture(ev) {
    if (destroyed) return;
    if (isInteractiveInsideStage(ev.target)) return;
    var now = nowMs();
    if (now < suppressClickUntil || !mzIsAtFit(state)) {
      // Prevent zoomed/panned/dragged interactions from accidentally dismissing the modal.
      if (ev.target === stage || (contentEl && (ev.target === contentEl || (typeof contentEl.contains === 'function' && contentEl.contains(ev.target))))) {
        ev.preventDefault();
        ev.stopPropagation();
      }
      return;
    }
    if (onBackdropTap && ev.target === stage) {
      ev.preventDefault();
      ev.stopPropagation();
      onBackdropTap();
    }
  }

  function isEditableTarget(el) {
    if (!el || !el.tagName) return false;
    var tag = el.tagName.toLowerCase();
    return tag === 'input' || tag === 'textarea' || tag === 'select' || Boolean(el.isContentEditable);
  }

  function onKeyDown(ev) {
    if (destroyed) return;
    if (isEditableTarget(ev.target)) return;
    if (ev.code === 'Space') {
      spaceHeld = true;
      return;
    }
    if (ev.metaKey || ev.ctrlKey || ev.altKey) return;

    var key = ev.key;
    if (key === '+' || key === '=') {
      ev.preventDefault();
      ev.stopPropagation();
      zoomByStep(1, true);
      return;
    }
    if (key === '-' || key === '_') {
      ev.preventDefault();
      ev.stopPropagation();
      zoomByStep(-1, true);
      return;
    }
    if (key === '0') {
      ev.preventDefault();
      ev.stopPropagation();
      resetToFit(true);
      return;
    }
    if (key === '1') {
      ev.preventDefault();
      ev.stopPropagation();
      toggleActualOrFit(true);
      return;
    }
    // Arrow keys pan when zoomed in; when at Fit (1x), leave ArrowLeft/ArrowRight to upstream gallery navigation.
    if (state.scale > 1.02 && (key === 'ArrowLeft' || key === 'ArrowRight' || key === 'ArrowUp' || key === 'ArrowDown')) {
      ev.preventDefault();
      ev.stopPropagation();
      var panStep = 72;
      var dX = key === 'ArrowLeft' ? panStep : (key === 'ArrowRight' ? -panStep : 0);
      var dY = key === 'ArrowUp' ? panStep : (key === 'ArrowDown' ? -panStep : 0);
      setState(state.scale, state.tx + dX, state.ty + dY, true);
    }
  }

  function onKeyUp(ev) {
    if (ev.code === 'Space') spaceHeld = false;
  }

  function onWindowBlur() {
    spaceHeld = false;
    if (mouseDragging) onMouseUp();
  }

  function onResize() {
    if (destroyed) return;
    cachedBaseW = 0;
    cachedBaseH = 0;
    var m = measureMetrics();
    var clamped = mzClampPan(state.tx, state.ty, m.stageW, m.stageH, m.baseW, m.baseH, state.scale);
    state.tx = clamped.x;
    state.ty = clamped.y;
    scheduleRender(true);
  }

  function onMediaLoad() {
    if (destroyed) return;
    cachedBaseW = 0;
    cachedBaseH = 0;
    onResize();
  }

  // Attach listeners:
  // Capture-phase contextmenu / mousedown / wheel / dblclick live on `doc`
  // (strictly above React #root, body portals, and stage) so upstream context
  // menus, AT_TARGET wheel listeners, and React #root capture handlers never
  // fire before we intercept. Capture-phase touchstart/touchmove on `stage`
  // blocks upstream Base UI ContextMenu.Trigger's 500ms touch long-press timer
  // without forcing non-passive touch listeners across the whole document.
  var captureRoot = (doc && typeof doc.addEventListener === 'function') ? doc : stage;
  stage.addEventListener('touchstart', onTouchStart, { passive: false, capture: true });
  stage.addEventListener('touchmove', onTouchMove, { passive: false, capture: true });
  stage.addEventListener('touchend', onTouchEnd, { passive: false });
  stage.addEventListener('touchcancel', onTouchCancel, { passive: true });
  stage.addEventListener('click', onStageClickCapture, true);
  captureRoot.addEventListener('contextmenu', onContextMenuCapture, true);
  captureRoot.addEventListener('mousedown', onMouseDown, true);
  captureRoot.addEventListener('dblclick', onDblClick, true);
  captureRoot.addEventListener('wheel', onWheel, { passive: false, capture: true });

  if (win && typeof win.addEventListener === 'function') {
    win.addEventListener('mousemove', onMouseMove);
    win.addEventListener('mouseup', onMouseUp);
    win.addEventListener('keyup', onKeyUp);
    win.addEventListener('blur', onWindowBlur);
    win.addEventListener('resize', onResize, { passive: true });
  }
  if (keyScopeEl && typeof keyScopeEl.addEventListener === 'function') {
    keyScopeEl.addEventListener('keydown', onKeyDown, true);
  }
  if (contentEl && typeof contentEl.addEventListener === 'function') {
    contentEl.addEventListener('load', onMediaLoad, true);
  }

  var resizeObserver = null;
  try {
    if (typeof ResizeObserver === 'function') {
      resizeObserver = new ResizeObserver(function () { onResize(); });
      resizeObserver.observe(stage);
    }
  } catch (_) {}

  // Initialize identity transform
  applyTransformNow();

  function destroy() {
    if (destroyed) return;
    destroyed = true;
    stopInertia();
    clearAnimation();
    if (renderRafId) {
      cancelRaf(renderRafId);
      renderRafId = 0;
    }
    if (settleTimerId) {
      clearTimeout(settleTimerId);
      settleTimerId = 0;
    }
    try {
      stage.removeEventListener('touchstart', onTouchStart, true);
      stage.removeEventListener('touchmove', onTouchMove, true);
      stage.removeEventListener('touchend', onTouchEnd);
      stage.removeEventListener('touchcancel', onTouchCancel);
      stage.removeEventListener('click', onStageClickCapture, true);
      captureRoot.removeEventListener('contextmenu', onContextMenuCapture, true);
      captureRoot.removeEventListener('mousedown', onMouseDown, true);
      captureRoot.removeEventListener('dblclick', onDblClick, true);
      captureRoot.removeEventListener('wheel', onWheel, true);
      if (stage.classList) {
        stage.classList.remove('agy-mz-interacting', 'agy-mz-animating', 'agy-mz-can-pan', 'agy-mz-dragging');
      }
    } catch (_) {}
    try {
      if (win && typeof win.removeEventListener === 'function') {
        win.removeEventListener('mousemove', onMouseMove);
        win.removeEventListener('mouseup', onMouseUp);
        win.removeEventListener('keyup', onKeyUp);
        win.removeEventListener('blur', onWindowBlur);
        win.removeEventListener('resize', onResize);
      }
    } catch (_) {}
    try {
      if (keyScopeEl && typeof keyScopeEl.removeEventListener === 'function') {
        keyScopeEl.removeEventListener('keydown', onKeyDown, true);
      }
      if (contentEl && typeof contentEl.removeEventListener === 'function') {
        contentEl.removeEventListener('load', onMediaLoad, true);
      }
    } catch (_) {}
    try {
      if (resizeObserver) resizeObserver.disconnect();
    } catch (_) {}
    try {
      if (transformEl && transformEl.style) {
        transformEl.style.transform = '';
      }
    } catch (_) {}
  }

  return {
    getState: function () { return { scale: state.scale, tx: state.tx, ty: state.ty, atFit: mzIsAtFit(state) }; },
    setState: setState,
    zoomTo: zoomTo,
    zoomByStep: zoomByStep,
    resetToFit: resetToFit,
    toggleActualOrFit: toggleActualOrFit,
    handleSmartDoubleTap: handleSmartDoubleTap,
    refreshMetrics: onResize,
    measureMetrics: measureMetrics,
    destroy: destroy
  };
}
