/**
 * patches/touch_model_menu/open.js - open a desktop `[role="menuitem"]` submenu on touch.
 */
function openSubmenu(row) {
  if (!row || row.isConnected === false || isRowDisabled(row) || isRowSubmenuOpen(row)) return;

  var now = Date.now();
  if (now - state.lastOpenAt < CONFIG.reopenGuardMs) return;
  state.lastOpenAt = now;
  state.opens++;

  var baseUi = isBaseUiSubmenuTrigger(row);
  if (baseUi) {
    dispatchTouchPressSequence(row);
  } else {
    focusQuietly(row);
    dispatchPointerSequence(row);
  }

  setTimeout(function () {
    if (!row || row.isConnected === false || isRowDisabled(row) || isRowSubmenuOpen(row)) return;
    focusQuietly(row);
    if (baseUi) {
      dispatchPointerSequence(row);
    }
    arrowRight(row);
  }, CONFIG.fallbackDelayMs);

  setTimeout(function () {
    if (!row || row.isConnected === false || isRowDisabled(row) || isRowSubmenuOpen(row)) return;
    focusQuietly(row);
    arrowRight(row);
  }, CONFIG.retryDelayMs);
}
