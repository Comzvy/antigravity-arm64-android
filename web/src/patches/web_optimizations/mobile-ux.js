/**
 * patches/web_optimizations/mobile-ux.js - Android mobile UX enhancements:
 * Smart Android Hardware Back Handler (`window.__agHandleAndroidBack`) to close
 * open modals/dialogs cleanly before exiting or minimizing the app.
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

function installAndroidBackHandler(global, doc) {
  global.__agHandleAndroidBack = function () {
    try {
      // 1. Close Remote Desktop, Skills & Plugins Catalogue, or AI Models modal if open
      var remoteBackdrop = doc.querySelector('.agy-remote-backdrop');
      if (remoteBackdrop) {
        if (global.__agRemoteDesktop && typeof global.__agRemoteDesktop.closeModal === 'function') {
          global.__agRemoteDesktop.closeModal();
          return true;
        }
        remoteBackdrop.remove();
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

      // 2. Close open responsive sidebar drawer if open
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

      // 3. Blur active input if focused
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
    installAndroidBackHandler(global, doc);
  } catch (e) {}
}

