/**
 * patches/ai_models_menu/inject.js - Injects inline cards & quick access buttons into Settings and Login prompts.
 */

var CARD_MARKER = 'data-agy-ai-models-card';
var LOGIN_BTN_MARKER = 'data-agy-ai-login-btn';

function getActiveSummaryText() {
  var cfg = loadAiConfig();
  var hybrid = typeof isHybridModeViaBridge === 'function' && isHybridModeViaBridge();
  if (!cfg.enabled) {
    if (hybrid) {
      return 'Google Account active — Enable Custom API Key models to use both side-by-side';
    }
    return 'No-Login BYOK Mode — Tap Manage Keys to add your API key (no Google login required)';
  }
  var profiles = Array.isArray(cfg.profiles) ? cfg.profiles : [];
  var enabledCount = profiles.filter(function (p) { return p && p.enabled !== false; }).length;
  var activeProf = null;
  for (var i = 0; i < profiles.length; i++) {
    if (profiles[i] && profiles[i].id === cfg.activeProfileId) {
      activeProf = profiles[i];
      break;
    }
  }
  if (!activeProf && profiles.length > 0) activeProf = profiles[0];
  var activeName = activeProf ? activeProf.name : (cfg.activeProvider || 'BYOK');
  var prefix = hybrid ? 'Hybrid (Google + API Key): ' : 'Active: ';
  return prefix + activeName + ' (' + enabledCount + ' profile(s))';
}

function createInlineSettingsCard() {
  ensureStyles();
  var card = document.createElement('div');
  card.className = 'agy-ai-inline-card';
  card.setAttribute(CARD_MARKER, '1');

  var top = document.createElement('div');
  top.className = 'agy-ai-row';
  top.style.justifyContent = 'space-between';
  top.style.gap = '10px';

  var info = document.createElement('div');
  info.style.flex = '1 1 220px';
  info.style.minWidth = '0';

  var title = document.createElement('div');
  title.style.fontSize = 'var(--text-sm, 12px)';
  title.style.fontWeight = '600';
  title.textContent = 'AI Models & API Keys';

  var desc = document.createElement('div');
  desc.className = 'agy-ai-hint';
  desc.style.marginTop = '2px';
  desc.setAttribute('data-agy-ai-summary', '1');
  desc.textContent = getActiveSummaryText();

  info.appendChild(title);
  info.appendChild(desc);

  var openBtn = document.createElement('button');
  openBtn.type = 'button';
  openBtn.className = 'agy-ai-btn agy-ai-btn-primary';
  openBtn.textContent = 'Manage Keys';
  openBtn.addEventListener('click', function () {
    openAiModelsModal();
  });

  top.appendChild(info);
  top.appendChild(openBtn);
  card.appendChild(top);
  return card;
}

function findSettingsContentColumn(el) {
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

function scanAndInjectAiMenu() {
  try {
    // 1. Inject inline card cleanly into the Settings page vertical stack ("Models & Usage" or "Account")
    var descriptions = document.querySelectorAll('div, p, span');
    for (var i = 0; i < descriptions.length; i++) {
      var el = descriptions[i];
      if (el.children.length > 0) continue;
      var text = (el.textContent || '').trim();
      if (text === 'Manage your model quota and credits.' ||
          text === 'Manage your plan, credentials, and general preferences.') {
        var pageCol = findSettingsContentColumn(el);
        if (pageCol) {
          // Look for the inner sections container (.flex.flex-col.gap-8.w-full) or use pageCol
          var sectionsStack = pageCol.querySelector('.gap-8') || pageCol;
          if (!pageCol.querySelector('[' + CARD_MARKER + ']')) {
            var card = createInlineSettingsCard();
            if (sectionsStack.firstChild) {
              sectionsStack.insertBefore(card, sectionsStack.firstChild);
            } else {
              sectionsStack.appendChild(card);
            }
          }
        }
      }
    }

    // 2. Inject "Without Account" next to the Welcome "Continue with Google" button and "Use API Key" next to inline "Sign In" links
    var buttons = document.querySelectorAll('button, a');
    for (var j = 0; j < buttons.length; j++) {
      var btn = buttons[j];
      var txt = (btn.textContent || '').trim();
      var isWelcomeGoogle = txt === 'Continue with Google';
      var isInlineSignIn = txt === 'Sign In' || txt === 'here' || txt === 'Sign in with Google';
      if ((isWelcomeGoogle || isInlineSignIn) && btn.parentElement) {
        if (!btn.parentElement.querySelector('[' + LOGIN_BTN_MARKER + ']')) {
          ensureStyles();
          var apiBtn = document.createElement('button');
          apiBtn.type = 'button';
          apiBtn.setAttribute(LOGIN_BTN_MARKER, '1');
          if (isWelcomeGoogle) {
            apiBtn.className = 'agy-ai-btn';
            apiBtn.style.width = '100%';
            apiBtn.style.marginTop = '8px';
            apiBtn.style.padding = '10px 14px';
            apiBtn.style.justifyContent = 'center';
            apiBtn.textContent = 'Without Account';
            apiBtn.addEventListener('click', function (ev) {
              ev.preventDefault();
              ev.stopPropagation();
              var b = ev.currentTarget;
              b.disabled = true;
              b.textContent = 'Starting without account...';
              enterLocalByokModeViaBridge();
              waitForCoreRestart(12000).then(function () {
                window.location.reload();
              });
            });
          } else {
            apiBtn.className = 'agy-ai-btn agy-ai-btn-sm';
            apiBtn.style.marginLeft = '8px';
            apiBtn.textContent = 'Use API Key';
            apiBtn.addEventListener('click', function (ev) {
              ev.preventDefault();
              ev.stopPropagation();
              openAiModelsModal();
            });
          }
          btn.parentElement.appendChild(apiBtn);
        }
      }
    }
  } catch (_) {}
}

function installAiModelsMenu() {
  var DEBOUNCE_MS = 100;
  var MAX_WAIT_MS = 500;
  var debounceTimer = 0;
  var burstStartedAt = 0;
  var observer = new MutationObserver(function () {
    var now = Date.now();
    if (!burstStartedAt) burstStartedAt = now;
    if (debounceTimer) {
      clearTimeout(debounceTimer);
      debounceTimer = 0;
    }
    var elapsed = now - burstStartedAt;
    var delay = elapsed >= MAX_WAIT_MS ? 0 : Math.min(DEBOUNCE_MS, MAX_WAIT_MS - elapsed);
    debounceTimer = setTimeout(function () {
      debounceTimer = 0;
      burstStartedAt = 0;
      scanAndInjectAiMenu();
    }, delay);
  });

  function start() {
    if (!document.body) return;
    scanAndInjectAiMenu();
    observer.observe(document.body, { childList: true, subtree: true });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  } else {
    start();
  }
}

installAiModelsMenu();
