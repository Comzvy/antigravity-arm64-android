/**
 * patches/google_accounts/inject.js - Injects Google Accounts card into Settings -> Account,
 * Saved Accounts button on Login/Welcome screen, and compact floating Add/Switching banner.
 */

var GA_CARD_MARKER = 'data-agy-google-accounts-card';
var GA_LOGIN_BTN_MARKER = 'data-agy-google-accounts-login-btn';
var GA_BANNER_ID = 'agy-google-accounts-banner';
var switchingToastText = '';

function getSummaryText(data) {
  var accounts = Array.isArray(data.accounts) ? data.accounts : [];
  if (accounts.length === 0) {
    return 'Sign in with multiple Google accounts to auto-switch when Claude quota runs out.';
  }
  var active = null;
  var readyCount = 0;
  for (var i = 0; i < accounts.length; i++) {
    if (accounts[i].active) active = accounts[i];
    if (accounts[i].enabled !== false && !accounts[i].inCooldown && !accounts[i].allModelsExhausted) readyCount++;
  }
  var activeLabel = active ? (active.email || active.id) : 'None';
  var autoLabel = data.autoSwitchEnabled !== false ? 'Auto-Switch ON' : 'Auto-Switch OFF';
  return 'Active: ' + activeLabel + ' (' + readyCount + '/' + accounts.length + ' ready) • ' + autoLabel;
}

function createInlineGoogleAccountsCard() {
  ensureGaStyles();
  var data = fetchAccountsState();
  var card = document.createElement('div');
  card.className = 'agy-ga-inline-card';
  card.setAttribute(GA_CARD_MARKER, '1');

  var top = document.createElement('div');
  top.className = 'agy-ga-row';
  top.style.gap = '10px';

  var info = document.createElement('div');
  info.style.flex = '1 1 220px';
  info.style.minWidth = '0';

  var title = document.createElement('div');
  title.style.fontSize = 'var(--text-sm, 12px)';
  title.style.fontWeight = '600';
  title.textContent = 'Google Accounts (Auto-Switch)';

  var desc = document.createElement('div');
  desc.className = 'agy-ga-hint';
  desc.style.marginTop = '2px';
  desc.setAttribute('data-agy-ga-summary', '1');
  desc.textContent = getSummaryText(data);

  info.appendChild(title);
  info.appendChild(desc);

  var btnWrap = document.createElement('div');
  btnWrap.className = 'agy-ga-actions';

  var addBtn = document.createElement('button');
  addBtn.type = 'button';
  addBtn.className = 'agy-ga-btn agy-ga-btn-sm';
  addBtn.textContent = '+ Add Account';
  addBtn.addEventListener('click', function () {
    callBridge('beginAddGoogleAccount');
  });

  var manageBtn = document.createElement('button');
  manageBtn.type = 'button';
  manageBtn.className = 'agy-ga-btn agy-ga-btn-primary agy-ga-btn-sm';
  manageBtn.textContent = 'Manage';
  manageBtn.addEventListener('click', function () {
    openGoogleAccountsModal();
  });

  btnWrap.appendChild(addBtn);
  btnWrap.appendChild(manageBtn);

  top.appendChild(info);
  top.appendChild(btnWrap);
  card.appendChild(top);
  return card;
}

function findSettingsStack(el) {
  var cur = el;
  while (cur && cur !== document.body) {
    var cls = typeof cur.className === 'string' ? cur.className : '';
    if (cls.indexOf('flex-col') !== -1 && (cls.indexOf('gap-8') !== -1 || cls.indexOf('max-w-2xl') !== -1)) {
      return cur;
    }
    cur = cur.parentElement;
  }
  return null;
}

function updateFloatingBanner(data) {
  var existing = document.getElementById(GA_BANNER_ID);
  var showPending = !!(data && data.pendingAddAccount);
  var showSwitching = !!switchingToastText;

  if (!showPending && !showSwitching) {
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
    return;
  }

  ensureGaStyles();
  if (!existing) {
    existing = document.createElement('div');
    existing.id = GA_BANNER_ID;
    existing.className = 'agy-ga-banner';
    document.body.appendChild(existing);
  }
  existing.innerHTML = '';

  var left = document.createElement('div');
  left.className = 'agy-ga-banner-left';

  var dot = document.createElement('span');
  dot.className = 'agy-ga-banner-dot';

  var txt = document.createElement('span');
  txt.className = 'agy-ga-banner-text';
  txt.textContent = showSwitching ? switchingToastText : 'Adding account';

  left.appendChild(dot);
  left.appendChild(txt);
  existing.appendChild(left);

  if (showPending && !showSwitching) {
    var cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    cancelBtn.textContent = 'Cancel & Restore';
    cancelBtn.addEventListener('click', function () {
      callBridge('cancelAddGoogleAccount');
    });
    existing.appendChild(cancelBtn);
  }
}

function showSwitchingBanner(msg) {
  switchingToastText = msg || 'Switching Google account...';
  updateFloatingBanner(fetchAccountsState());
  setTimeout(function () {
    switchingToastText = '';
    updateFloatingBanner(fetchAccountsState());
  }, 4500);
}

function refreshGoogleAccountsUi() {
  try {
    var data = fetchAccountsState();
    var summaryEls = document.querySelectorAll('[data-agy-ga-summary]');
    var text = getSummaryText(data);
    for (var i = 0; i < summaryEls.length; i++) {
      summaryEls[i].textContent = text;
    }
    updateFloatingBanner(data);
    if (modalState.isOpen) {
      var modalEl = document.getElementById(MODAL_ID);
      if (modalEl) {
        var b = modalEl.querySelector('.agy-ga-body');
        var f = modalEl.querySelector('.agy-ga-footer');
        if (b && f) renderModalContent(b, f);
      }
    }
  } catch (_) {}
}

function scanAndInjectGoogleAccounts() {
  try {
    var data = fetchAccountsState();
    updateFloatingBanner(data);

    // 1. Inject inline card into Settings -> Account
    var descriptions = document.querySelectorAll('div, p, span');
    for (var i = 0; i < descriptions.length; i++) {
      var el = descriptions[i];
      if (el.children.length > 0) continue;
      var text = (el.textContent || '').trim();
      if (text === 'Manage your plan, credentials, and general preferences.') {
        var pageCol = findSettingsStack(el);
        if (pageCol && !pageCol.querySelector('[' + GA_CARD_MARKER + ']')) {
          var sectionsStack = pageCol.querySelector('.gap-8') || pageCol;
          var card = createInlineGoogleAccountsCard();
          if (sectionsStack.firstChild) {
            sectionsStack.insertBefore(card, sectionsStack.firstChild);
          } else {
            sectionsStack.appendChild(card);
          }
        }
      }
    }

    // 2. Inject "Saved Accounts (N)" button on Login / Welcome screen (hidden while pendingAddAccount)
    var savedCount = Array.isArray(data.accounts) ? data.accounts.length : 0;
    if (savedCount > 0 && !data.pendingAddAccount) {
      var buttons = document.querySelectorAll('button, a');
      for (var j = 0; j < buttons.length; j++) {
        var btn = buttons[j];
        var txt = (btn.textContent || '').trim();
        var isWelcomeGoogle = txt === 'Continue with Google';
        var isInlineSignIn = txt === 'Sign In' || txt === 'Sign in with Google';
        if ((isWelcomeGoogle || isInlineSignIn) && btn.parentElement) {
          if (!btn.parentElement.querySelector('[' + GA_LOGIN_BTN_MARKER + ']')) {
            ensureGaStyles();
            var acctBtn = document.createElement('button');
            acctBtn.type = 'button';
            acctBtn.setAttribute(GA_LOGIN_BTN_MARKER, '1');
            if (isWelcomeGoogle) {
              acctBtn.className = 'agy-ga-btn agy-ga-login-btn-full';
            } else {
              acctBtn.className = 'agy-ga-btn agy-ga-btn-sm';
              acctBtn.style.marginLeft = '8px';
            }
            acctBtn.textContent = 'Saved Accounts (' + savedCount + ')';
            acctBtn.addEventListener('click', function (ev) {
              ev.preventDefault();
              ev.stopPropagation();
              openGoogleAccountsModal();
            });
            btn.parentElement.appendChild(acctBtn);
          }
        }
      }
    }
  } catch (_) {}
}

function installGoogleAccountsMenu() {
  var scheduled = false;
  var observer = new MutationObserver(function () {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(function () {
      scheduled = false;
      scanAndInjectGoogleAccounts();
    });
  });

  function start() {
    if (!document.body) return;
    scanAndInjectGoogleAccounts();
    observer.observe(document.body, { childList: true, subtree: true });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  } else {
    start();
  }
}

installGoogleAccountsMenu();
