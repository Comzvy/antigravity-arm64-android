/**
 * patches/ai_models_menu/modal.js - Multi-Profile AI Models & API Key Manager Modal.
 */

var activeModalEl = null;

function closeAiModelsModal() {
  activeModalSwitchListener = null;
  if (activeModalEl && activeModalEl.parentNode) {
    activeModalEl.parentNode.removeChild(activeModalEl);
  }
  activeModalEl = null;
}

function openAiModelsModal(initialProvider) {
  ensureStyles();
  closeAiModelsModal();

  var cfg = loadAiConfig();
  var health = getAiProfileHealthFromBridge();
  var defaults = getDefaultConfig();
  var hybridMode = isHybridModeViaBridge();

  if (!Array.isArray(cfg.profiles)) {
    cfg.profiles = [];
  }

  function ensureAtLeastOneProfile() {
    if (cfg.profiles.length === 0) {
      var seedPid = (initialProvider && PROVIDER_META[initialProvider]) ? initialProvider : 'gemini';
      var draft = createProfileFromProvider(seedPid, cfg.profiles, defaults);
      cfg.profiles.push(draft);
      cfg.activeProfileId = draft.id;
    }
  }

  if (cfg.enabled) {
    ensureAtLeastOneProfile();
  }

  var editingProfileId = cfg.activeProfileId || (cfg.profiles[0] ? cfg.profiles[0].id : '');
  if (initialProvider && PROVIDER_META[initialProvider]) {
    var matchInitial = cfg.profiles.find(function (p) { return p && p.providerId === initialProvider; });
    if (matchInitial) {
      editingProfileId = matchInitial.id;
    } else if (cfg.enabled) {
      var addedInit = createProfileFromProvider(initialProvider, cfg.profiles, defaults);
      cfg.profiles.push(addedInit);
      editingProfileId = addedInit.id;
    }
  }

  var showKey = false;
  var showCustomHeaders = false;
  var modelFilterQuery = '';
  var statusMsg = '';
  var statusType = '';
  var isSaving = false;
  var isFetching = false;
  var isTestingAll = false;

  var backdrop = document.createElement('div');
  backdrop.className = 'agy-ai-backdrop';
  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop && !isSaving) {
      closeAiModelsModal();
    }
  });

  var modal = document.createElement('div');
  modal.className = 'agy-ai-modal';
  modal.setAttribute('role', 'dialog');
  modal.setAttribute('aria-label', 'AI Models & API Keys');
  backdrop.appendChild(modal);
  activeModalEl = backdrop;

  activeModalSwitchListener = function (ev) {
    if (ev && ev.toId) {
      cfg.activeProfileId = ev.toId;
    }
    health = getAiProfileHealthFromBridge();
    render();
  };

  function setStatus(type, msg) {
    statusType = type;
    statusMsg = msg;
    render();
  }

  function isProfileUsable(p) {
    if (!p) return false;
    var hasKey = Boolean(p.apiKey && p.apiKey.trim());
    var hasCh = hasCustomHeadersConfigured(p);
    if (hasKey || hasCh) return true;
    return isKeylessProviderId(p.providerId) && Boolean(p.baseUrl && p.baseUrl.trim());
  }

  function hasCustomHeadersConfigured(p) {
    return Boolean(p && p.customHeaders && typeof p.customHeaders === 'object' && Object.keys(p.customHeaders).length > 0);
  }

  function formatCustomHeadersText(headersObj) {
    if (!headersObj || typeof headersObj !== 'object') return '';
    return Object.keys(headersObj).map(function (k) {
      return k + ': ' + headersObj[k];
    }).join('\n');
  }

  function parseCustomHeadersText(rawText) {
    var trimmed = String(rawText || '').trim();
    if (!trimmed) return {};
    if (trimmed.charAt(0) === '{') {
      try {
        var parsed = JSON.parse(trimmed);
        if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
          var clean = {};
          Object.keys(parsed).forEach(function (k) {
            if (k && parsed[k] !== undefined && parsed[k] !== null) {
              clean[String(k).trim()] = String(parsed[k]).trim();
            }
          });
          return clean;
        }
      } catch (_) {}
    }
    var out = {};
    trimmed.split(/\r?\n/).forEach(function (line) {
      var idx = line.indexOf(':');
      if (idx > 0) {
        var k = line.slice(0, idx).trim();
        var v = line.slice(idx + 1).trim();
        if (k && v) out[k] = v;
      }
    });
    return out;
  }

  function formatTokenCount(tokens) {
    var n = Number(tokens || 0);
    if (!n || n <= 0) return '';
    if (n >= 1000000) return (n / 1048576 >= 1 ? Math.round(n / 1048576) : (n / 1000000).toFixed(1)) + 'M ctx';
    if (n >= 1000) return Math.round(n / 1000) + 'K ctx';
    return n + ' ctx';
  }

  function formatCooldownRemaining(ms) {
    var totalSec = Math.max(1, Math.ceil(Number(ms || 0) / 1000));
    var min = Math.floor(totalSec / 60);
    var sec = totalSec % 60;
    if (min > 0) return min + 'm ' + sec + 's';
    return sec + 's';
  }

  function getEditedProfile() {
    for (var i = 0; i < cfg.profiles.length; i++) {
      if (cfg.profiles[i] && cfg.profiles[i].id === editingProfileId) {
        return cfg.profiles[i];
      }
    }
    if (cfg.profiles.length > 0) {
      editingProfileId = cfg.profiles[0].id;
      return cfg.profiles[0];
    }
    return null;
  }

  function getProfilePillInfo(p) {
    if (!p || p.enabled === false) {
      return { cls: 'off', label: 'DISABLED', err: '' };
    }
    var st = (health && health.profiles && health.profiles[p.id]) ? health.profiles[p.id] : null;
    if (st && st.inCooldown) {
      var cdText = formatCooldownRemaining(st.cooldownRemainingMs);
      if (st.status === 'exhausted') {
        return { cls: 'err', label: 'EXHAUSTED (' + cdText + ')', err: st.lastError || '' };
      }
      if (st.status === 'auth_error') {
        return { cls: 'err', label: 'AUTH ERR (' + cdText + ')', err: st.lastError || '' };
      }
      return { cls: 'warn', label: 'COOLDOWN ' + cdText, err: st.lastError || '' };
    }
    if (p.id === cfg.activeProfileId) {
      return { cls: 'active', label: 'ACTIVE', err: '' };
    }
    if (!isProfileUsable(p)) {
      return { cls: 'off', label: 'NO KEY', err: '' };
    }
    return { cls: 'ok', label: 'READY', err: '' };
  }

  function hasAnyCooldownOrError() {
    if (!health || !health.profiles) return false;
    var keys = Object.keys(health.profiles);
    for (var i = 0; i < keys.length; i++) {
      var st = health.profiles[keys[i]];
      if (st && (st.inCooldown || st.consecutiveFailures > 0)) return true;
    }
    return Boolean(health.recentSwitches && health.recentSwitches.length > 0);
  }

  function render() {
    var prevBodyEl = modal.querySelector('.agy-ai-body');
    var prevListEl = modal.querySelector('.agy-ai-models-list');
    var prevProfListEl = modal.querySelector('.agy-ai-profiles-list');
    var prevBodyScroll = prevBodyEl ? prevBodyEl.scrollTop : 0;
    var prevListScroll = prevListEl ? prevListEl.scrollTop : 0;
    var prevProfScroll = prevProfListEl ? prevProfListEl.scrollTop : 0;

    modal.innerHTML = '';

    var dragPill = document.createElement('div');
    dragPill.className = 'agy-ai-drag-pill';
    modal.appendChild(dragPill);

    // 1. Header
    var header = document.createElement('div');
    header.className = 'agy-ai-header';
    var titleWrap = document.createElement('div');
    titleWrap.style.minWidth = '0';
    titleWrap.style.flex = '1';
    var h2 = document.createElement('h2');
    h2.className = 'agy-ai-title';
    h2.textContent = 'AI Models & API Keys';
    var sub = document.createElement('div');
    sub.className = 'agy-ai-subtitle';
    sub.textContent = 'Multi-profile BYOK with automatic failover';
    titleWrap.appendChild(h2);
    titleWrap.appendChild(sub);

    var closeBtn = document.createElement('button');
    closeBtn.className = 'agy-ai-btn agy-ai-btn-sm';
    closeBtn.textContent = '✕';
    closeBtn.disabled = isSaving;
    closeBtn.addEventListener('click', closeAiModelsModal);

    header.appendChild(titleWrap);
    header.appendChild(closeBtn);
    modal.appendChild(header);

    // 2. Body
    var body = document.createElement('div');
    body.className = 'agy-ai-body';

    if (hybridMode) {
      // Coexistence Mode Toggle Banner
      var coexSec = document.createElement('div');
      coexSec.className = 'agy-ai-section';
      var coexRow = document.createElement('div');
      coexRow.className = 'agy-ai-row';
      coexRow.style.justifyContent = 'space-between';

      var coexInfo = document.createElement('div');
      coexInfo.style.flex = '1 1 200px';
      var coexTitle = document.createElement('div');
      coexTitle.style.fontWeight = '600';
      coexTitle.style.fontSize = 'var(--text-sm, 12px)';
      coexTitle.textContent = 'Coexist with Google Account';
      var coexHint = document.createElement('div');
      coexHint.className = 'agy-ai-hint';
      coexHint.textContent = 'Custom API Key models appear in their own section of the Model Picker while Google Account stays active.';
      coexInfo.appendChild(coexTitle);
      coexInfo.appendChild(coexHint);

      var coexCheckLabel = document.createElement('label');
      coexCheckLabel.className = 'agy-ai-check-label';
      var coexCheck = document.createElement('input');
      coexCheck.type = 'checkbox';
      coexCheck.checked = !!cfg.enabled;
      coexCheck.addEventListener('change', function (e) {
        cfg.enabled = e.target.checked;
        if (cfg.enabled) {
          ensureAtLeastOneProfile();
          if (!editingProfileId && cfg.profiles[0]) editingProfileId = cfg.profiles[0].id;
        }
        statusMsg = '';
        render();
      });
      var coexSpan = document.createElement('span');
      coexSpan.textContent = cfg.enabled ? 'Enabled' : 'Disabled';
      coexCheckLabel.appendChild(coexCheck);
      coexCheckLabel.appendChild(coexSpan);

      coexRow.appendChild(coexInfo);
      coexRow.appendChild(coexCheckLabel);
      coexSec.appendChild(coexRow);
      body.appendChild(coexSec);
    } else {
      // Standalone Mode Selector Bar (no Google Account signed in)
      var modeBar = document.createElement('div');
      modeBar.className = 'agy-ai-mode-bar';

      var btnDefault = document.createElement('button');
      btnDefault.type = 'button';
      btnDefault.className = 'agy-ai-mode-btn' + (!cfg.enabled ? ' active' : '');
      btnDefault.textContent = 'Google Account';
      btnDefault.addEventListener('click', function () {
        cfg.enabled = false;
        statusMsg = '';
        render();
      });

      var btnCustom = document.createElement('button');
      btnCustom.type = 'button';
      btnCustom.className = 'agy-ai-mode-btn' + (cfg.enabled ? ' active' : '');
      btnCustom.textContent = 'Custom API Key';
      btnCustom.addEventListener('click', function () {
        cfg.enabled = true;
        ensureAtLeastOneProfile();
        if (!editingProfileId && cfg.profiles[0]) {
          editingProfileId = cfg.profiles[0].id;
        }
        statusMsg = '';
        render();
      });

      modeBar.appendChild(btnDefault);
      modeBar.appendChild(btnCustom);
      body.appendChild(modeBar);
    }

    if (!cfg.enabled) {
      var infoSec = document.createElement('div');
      infoSec.className = 'agy-ai-section';
      var infoText = document.createElement('div');
      infoText.className = 'agy-ai-hint';
      infoText.style.fontSize = 'var(--text-sm, 12px)';
      var savedCount = cfg.profiles.filter(isProfileUsable).length;
      infoText.innerHTML = hybridMode
        ? ('<b>Google Account (OAuth)</b> is active.<br><br>'
          + 'Enable <b>"Coexist with Google Account"</b> above to show Custom API Key models (Gemini, OpenRouter, OpenAI, Claude, DeepSeek, Groq, etc.) alongside Google models in a separate section ('
          + savedCount + ' saved profile(s) ready).')
        : ('<b>Default Google Account (OAuth)</b> mode is currently active.<br><br>'
          + 'Switch to <b>"Custom API Key"</b> above to configure multiple API profiles (Gemini, OpenRouter, OpenAI, Claude, Custom Anthropic, DeepSeek, Groq, etc.) with automatic credit/error failover ('
          + savedCount + ' saved profile(s) ready).');
      infoSec.appendChild(infoText);
      body.appendChild(infoSec);
    } else {
      ensureAtLeastOneProfile();
      var curProf = getEditedProfile();

      // SECTION 1: Saved API Profiles & Auto-Failover
      var profSec = document.createElement('div');
      profSec.className = 'agy-ai-section';

      var profHeader = document.createElement('div');
      profHeader.className = 'agy-ai-row';
      profHeader.style.justifyContent = 'space-between';

      var profLabel = document.createElement('label');
      profLabel.className = 'agy-ai-label';
      profLabel.style.margin = '0';
      profLabel.style.flex = '1 1 160px';
      var enabledProfCount = cfg.profiles.filter(function (p) { return p && p.enabled !== false; }).length;
      profLabel.textContent = '1. Saved API Profiles (' + enabledProfCount + '/' + cfg.profiles.length + ' enabled)';

      var profHdrBtns = document.createElement('div');
      profHdrBtns.className = 'agy-ai-row';
      profHdrBtns.style.width = 'auto';

      var addProfBtn = document.createElement('button');
      addProfBtn.type = 'button';
      addProfBtn.className = 'agy-ai-btn agy-ai-btn-sm agy-ai-btn-primary';
      addProfBtn.textContent = '+ Add Profile';
      addProfBtn.addEventListener('click', function () {
        var nextPid = curProf ? curProf.providerId : 'gemini';
        var np = createProfileFromProvider(nextPid, cfg.profiles, defaults);
        cfg.profiles.push(np);
        editingProfileId = np.id;
        showKey = false;
        showCustomHeaders = false;
        modelFilterQuery = '';
        setStatus('ok', 'Added new profile "' + np.name + '". Enter its API key below.');
      });
      profHdrBtns.appendChild(addProfBtn);

      if (cfg.profiles.length > 0) {
        var testAllBtn = document.createElement('button');
        testAllBtn.type = 'button';
        testAllBtn.className = 'agy-ai-btn agy-ai-btn-sm';
        testAllBtn.disabled = isTestingAll || isFetching;
        testAllBtn.textContent = isTestingAll ? 'Testing...' : 'Test All';
        testAllBtn.addEventListener('click', function () {
          if (isTestingAll) return;
          var targets = cfg.profiles.filter(function (p) { return p && p.enabled !== false && isProfileUsable(p); });
          if (targets.length === 0) {
            setStatus('err', 'No enabled profiles with an API key or Base URL to test.');
            return;
          }
          isTestingAll = true;
          setStatus('ok', 'Testing ' + targets.length + ' enabled profile(s)...');
          var okCount = 0;
          var failMsgs = [];
          var idx = 0;
          function runNext() {
            if (idx >= targets.length) {
              isTestingAll = false;
              health = getAiProfileHealthFromBridge();
              if (failMsgs.length === 0) {
                setStatus('ok', 'All ' + okCount + ' profile(s) verified successfully!');
              } else {
                setStatus('err', okCount + ' passed, ' + failMsgs.length + ' failed: ' + failMsgs.join(' | '));
              }
              return;
            }
            var tp = targets[idx++];
            fetchProviderModelsFromBridge(tp.providerId, tp.baseUrl, tp.apiKey, tp.wireProtocol).then(function (res) {
              if (res && res.ok) {
                okCount++;
                resetAiProfileHealthViaBridge(tp.id);
              } else {
                failMsgs.push(tp.name + ': ' + (res && res.error ? res.error : 'Failed'));
              }
              runNext();
            });
          }
          runNext();
        });
        profHdrBtns.appendChild(testAllBtn);
      }

      if (hasAnyCooldownOrError()) {
        var resetHealthBtn = document.createElement('button');
        resetHealthBtn.type = 'button';
        resetHealthBtn.className = 'agy-ai-btn agy-ai-btn-sm';
        resetHealthBtn.textContent = 'Reset Status';
        resetHealthBtn.title = 'Clear cooldowns and failover history';
        resetHealthBtn.addEventListener('click', function () {
          resetAiProfileHealthViaBridge('');
          health = getAiProfileHealthFromBridge();
          setStatus('ok', 'Cleared all profile cooldowns and error states.');
        });
        profHdrBtns.appendChild(resetHealthBtn);
      }

      profHeader.appendChild(profLabel);
      profHeader.appendChild(profHdrBtns);
      profSec.appendChild(profHeader);

      // Failover controls bar
      var failoverBar = document.createElement('div');
      failoverBar.className = 'agy-ai-failover-bar';

      var foCheckLabel = document.createElement('label');
      foCheckLabel.className = 'agy-ai-check-label';
      var foCheck = document.createElement('input');
      foCheck.type = 'checkbox';
      foCheck.checked = cfg.autoFailover !== false;
      foCheck.addEventListener('change', function (e) {
        cfg.autoFailover = e.target.checked;
        render();
      });
      var foSpan = document.createElement('span');
      foSpan.textContent = 'Auto-Failover';
      foCheckLabel.appendChild(foCheck);
      foCheckLabel.appendChild(foSpan);
      failoverBar.appendChild(foCheckLabel);

      var cdSelect = document.createElement('select');
      cdSelect.className = 'agy-ai-select';
      cdSelect.style.height = '28px';
      cdSelect.style.fontSize = 'var(--text-xs, 11px)';
      cdSelect.style.minWidth = '105px';
      cdSelect.title = 'Cooldown duration after a profile fails';
      [
        { sec: 60, label: 'Cooldown: 1m' },
        { sec: 300, label: 'Cooldown: 5m' },
        { sec: 900, label: 'Cooldown: 15m' },
        { sec: 1800, label: 'Cooldown: 30m' },
        { sec: 3600, label: 'Cooldown: 1h' }
      ].forEach(function (opt) {
        var o = document.createElement('option');
        o.value = String(opt.sec);
        o.textContent = opt.label;
        cdSelect.appendChild(o);
      });
      cdSelect.value = String(cfg.failoverCooldownSeconds || 300);
      cdSelect.addEventListener('change', function (e) {
        cfg.failoverCooldownSeconds = Number(e.target.value) || 300;
      });
      failoverBar.appendChild(cdSelect);

      var scopeSelect = document.createElement('select');
      scopeSelect.className = 'agy-ai-select';
      scopeSelect.style.height = '28px';
      scopeSelect.style.fontSize = 'var(--text-xs, 11px)';
      scopeSelect.style.minWidth = '125px';
      var scSingle = document.createElement('option');
      scSingle.value = 'single';
      scSingle.textContent = 'Models: Active Profile';
      var scMulti = document.createElement('option');
      scMulti.value = 'multi';
      scMulti.textContent = 'Models: Combine All';
      scopeSelect.appendChild(scSingle);
      scopeSelect.appendChild(scMulti);
      scopeSelect.value = cfg.multiProviderMode ? 'multi' : 'single';
      scopeSelect.addEventListener('change', function (e) {
        cfg.multiProviderMode = (e.target.value === 'multi');
      });
      failoverBar.appendChild(scopeSelect);

      profSec.appendChild(failoverBar);

      // Profile Cards List
      var profList = document.createElement('div');
      profList.className = 'agy-ai-profiles-list';

      cfg.profiles.forEach(function (p, idx) {
        if (!p) return;
        var pill = getProfilePillInfo(p);
        var isEditing = curProf && curProf.id === p.id;
        var isActive = cfg.activeProfileId === p.id;

        var card = document.createElement('div');
        card.className = 'agy-ai-profile-card'
          + (isEditing ? ' editing' : '')
          + (isActive ? ' active-prof' : '')
          + (p.enabled === false ? ' disabled-prof' : '');
        card.addEventListener('click', function () {
          editingProfileId = p.id;
          showKey = false;
          showCustomHeaders = false;
          modelFilterQuery = '';
          render();
        });

        var topRow = document.createElement('div');
        topRow.className = 'agy-ai-prof-top';

        var left = document.createElement('div');
        left.className = 'agy-ai-prof-left';

        var enCb = document.createElement('input');
        enCb.type = 'checkbox';
        enCb.checked = p.enabled !== false;
        enCb.title = 'Include in auto-failover pool';
        enCb.addEventListener('click', function (ev) { ev.stopPropagation(); });
        enCb.addEventListener('change', function (ev) {
          p.enabled = ev.target.checked;
          if (!p.enabled && cfg.activeProfileId === p.id) {
            var nextEn = cfg.profiles.find(function (x) { return x && x.enabled !== false; });
            if (nextEn) cfg.activeProfileId = nextEn.id;
          }
          render();
        });

        var prio = document.createElement('span');
        prio.className = 'agy-ai-prio';
        prio.textContent = '#' + (idx + 1);

        var metaBox = document.createElement('div');
        metaBox.className = 'agy-ai-prof-meta';

        var nameEl = document.createElement('div');
        nameEl.className = 'agy-ai-prof-name';
        nameEl.setAttribute('data-agy-prof-name', p.id);
        nameEl.textContent = p.name || p.providerId;

        var provMeta = PROVIDER_META[p.providerId] || { shortName: p.providerId };
        var subEl = document.createElement('div');
        subEl.className = 'agy-ai-prof-sub';
        subEl.textContent = provMeta.shortName + ' • ' + maskApiKey(p.apiKey);

        metaBox.appendChild(nameEl);
        metaBox.appendChild(subEl);

        left.appendChild(enCb);
        left.appendChild(prio);
        left.appendChild(metaBox);

        var pillSpan = document.createElement('span');
        pillSpan.className = 'agy-ai-pill ' + pill.cls;
        pillSpan.textContent = pill.label;

        topRow.appendChild(left);
        topRow.appendChild(pillSpan);
        card.appendChild(topRow);

        var right = document.createElement('div');
        right.className = 'agy-ai-prof-actions';

        if (!isActive && p.enabled !== false) {
          var setActBtn = document.createElement('button');
          setActBtn.type = 'button';
          setActBtn.className = 'agy-ai-btn agy-ai-btn-sm';
          setActBtn.textContent = 'Set Active';
          setActBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            cfg.activeProfileId = p.id;
            editingProfileId = p.id;
            resetAiProfileHealthViaBridge(p.id);
            health = getAiProfileHealthFromBridge();
            render();
          });
          right.appendChild(setActBtn);
        }

        if (idx > 0) {
          var upBtn = document.createElement('button');
          upBtn.type = 'button';
          upBtn.className = 'agy-ai-btn agy-ai-btn-sm';
          upBtn.textContent = '↑';
          upBtn.title = 'Move priority up';
          upBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            var tmp = cfg.profiles[idx - 1];
            cfg.profiles[idx - 1] = cfg.profiles[idx];
            cfg.profiles[idx] = tmp;
            render();
          });
          right.appendChild(upBtn);
        }

        if (idx < cfg.profiles.length - 1) {
          var dnBtn = document.createElement('button');
          dnBtn.type = 'button';
          dnBtn.className = 'agy-ai-btn agy-ai-btn-sm';
          dnBtn.textContent = '↓';
          dnBtn.title = 'Move priority down';
          dnBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            var tmp = cfg.profiles[idx + 1];
            cfg.profiles[idx + 1] = cfg.profiles[idx];
            cfg.profiles[idx] = tmp;
            render();
          });
          right.appendChild(dnBtn);
        }

        var copyBtn = document.createElement('button');
        copyBtn.type = 'button';
        copyBtn.className = 'agy-ai-btn agy-ai-btn-sm';
        copyBtn.textContent = 'Copy';
        copyBtn.title = 'Duplicate profile (e.g. for another API key)';
        copyBtn.addEventListener('click', function (ev) {
          ev.stopPropagation();
          var cloned = cloneProfile(p, cfg.profiles);
          cfg.profiles.push(cloned);
          editingProfileId = cloned.id;
          render();
        });
        right.appendChild(copyBtn);

        if (cfg.profiles.length > 1) {
          var delProfBtn = document.createElement('button');
          delProfBtn.type = 'button';
          delProfBtn.className = 'agy-ai-btn agy-ai-btn-sm';
          delProfBtn.textContent = '✕';
          delProfBtn.title = 'Delete profile';
          delProfBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            cfg.profiles.splice(idx, 1);
            if (cfg.activeProfileId === p.id) {
              var nextEn = cfg.profiles.find(function (x) { return x && x.enabled !== false; }) || cfg.profiles[0];
              cfg.activeProfileId = nextEn ? nextEn.id : '';
            }
            if (editingProfileId === p.id) {
              editingProfileId = cfg.profiles[0] ? cfg.profiles[0].id : '';
            }
            render();
          });
          right.appendChild(delProfBtn);
        }

        card.appendChild(right);

        if (pill.err) {
          var errLine = document.createElement('div');
          errLine.className = 'agy-ai-prof-err';
          errLine.textContent = pill.err;
          card.appendChild(errLine);
        }

        profList.appendChild(card);
      });

      profSec.appendChild(profList);

      // Recent Failover Switch Log (if any)
      if (health && Array.isArray(health.recentSwitches) && health.recentSwitches.length > 0) {
        var latestSw = health.recentSwitches[0];
        var swLog = document.createElement('div');
        swLog.className = 'agy-ai-switch-log';
        swLog.textContent = 'Last Auto-Failover: '
          + (latestSw.fromName || '?') + ' → ' + (latestSw.toName || '?')
          + (latestSw.reason ? ' (' + latestSw.reason + ')' : '');
        profSec.appendChild(swLog);
      }

      body.appendChild(profSec);

      // SECTION 2: Edit Selected Profile
      if (curProf) {
        var selectedProv = curProf.providerId || 'gemini';
        if (!PROVIDER_META[selectedProv]) selectedProv = 'custom';
        var curMeta = PROVIDER_META[selectedProv] || PROVIDER_META.gemini;

        var keySec = document.createElement('div');
        keySec.className = 'agy-ai-section';

        var keyLabel = document.createElement('label');
        keyLabel.className = 'agy-ai-label';
        keyLabel.textContent = '2. Profile Settings — ' + (curProf.name || curMeta.shortName);
        keySec.appendChild(keyLabel);

        // Profile Name input
        var nameRow = document.createElement('div');
        nameRow.className = 'agy-ai-row';
        var nameInput = document.createElement('input');
        nameInput.type = 'text';
        nameInput.className = 'agy-ai-input';
        nameInput.placeholder = 'Profile Name (e.g. Gemini Key 1, OpenRouter Backup)';
        nameInput.value = curProf.name || '';
        nameInput.addEventListener('input', function (e) {
          curProf.name = e.target.value;
          var cardTitle = modal.querySelector('[data-agy-prof-name="' + curProf.id + '"]');
          if (cardTitle) {
            cardTitle.textContent = curProf.name || curProf.providerId;
          }
          keyLabel.textContent = '2. Profile Settings — ' + (curProf.name || curMeta.shortName);
        });
        nameRow.appendChild(nameInput);
        keySec.appendChild(nameRow);

        // Provider Selector Grid for this profile
        var provGrid = document.createElement('div');
        provGrid.className = 'agy-ai-providers-grid';

        PROVIDER_ORDER.forEach(function (pid) {
          var meta = PROVIDER_META[pid];
          var pBtn = document.createElement('button');
          pBtn.type = 'button';
          pBtn.className = 'agy-ai-prov-btn' + (selectedProv === pid ? ' active' : '');
          pBtn.addEventListener('click', function () {
            var oldMeta = PROVIDER_META[curProf.providerId] || { shortName: curProf.providerId };
            var tmpl = defaults.providers[pid];
            curProf.providerId = pid;
            if (tmpl) {
              curProf.baseUrl = tmpl.baseUrl;
              curProf.wireProtocol = tmpl.wireProtocol;
              curProf.models = JSON.parse(JSON.stringify(tmpl.models || []));
            }
            if (!curProf.name || curProf.name.indexOf(oldMeta.shortName) === 0) {
              var sameCount = 0;
              cfg.profiles.forEach(function (x) {
                if (x && x !== curProf && x.providerId === pid) sameCount++;
              });
              curProf.name = meta.shortName + ' #' + (sameCount + 1);
            }
            modelFilterQuery = '';
            statusMsg = '';
            render();
          });

          var topRow = document.createElement('div');
          topRow.className = 'agy-ai-prov-name';
          var nameSpan = document.createElement('span');
          nameSpan.textContent = meta.shortName;
          topRow.appendChild(nameSpan);

          var badgeSpan = document.createElement('div');
          badgeSpan.className = 'agy-ai-prov-badge';
          badgeSpan.textContent = meta.badge;

          pBtn.appendChild(topRow);
          pBtn.appendChild(badgeSpan);
          provGrid.appendChild(pBtn);
        });
        keySec.appendChild(provGrid);

        var keyHint = document.createElement('div');
        keyHint.className = 'agy-ai-hint';
        keyHint.textContent = curMeta.helpText;
        keySec.appendChild(keyHint);

        // Quick Endpoint Presets
        var presets = ENDPOINT_PRESETS[selectedProv];
        if (Array.isArray(presets) && presets.length > 0) {
          var presetsRow = document.createElement('div');
          presetsRow.className = 'agy-ai-presets-row';
          var presetTitle = document.createElement('span');
          presetTitle.className = 'agy-ai-hint';
          presetTitle.style.fontWeight = '600';
          presetTitle.textContent = 'Presets:';
          presetsRow.appendChild(presetTitle);

          presets.forEach(function (pr) {
            var chip = document.createElement('button');
            chip.type = 'button';
            var isCur = (curProf.baseUrl || '').replace(/\/+$/, '') === pr.baseUrl.replace(/\/+$/, '')
              && (curProf.wireProtocol || 'openai') === pr.wireProtocol;
            chip.className = 'agy-ai-preset-chip' + (isCur ? ' active' : '');
            chip.textContent = pr.label;
            chip.addEventListener('click', function () {
              curProf.baseUrl = pr.baseUrl;
              curProf.wireProtocol = pr.wireProtocol;
              render();
            });
            presetsRow.appendChild(chip);
          });
          keySec.appendChild(presetsRow);
        }

        // API Key row
        var keyRow = document.createElement('div');
        keyRow.className = 'agy-ai-row';

        var keyInput = document.createElement('input');
        keyInput.type = showKey ? 'text' : 'password';
        keyInput.className = 'agy-ai-input';
        keyInput.placeholder = curMeta.placeholderKey || 'Enter API Key...';
        keyInput.value = curProf.apiKey || '';
        keyInput.autocomplete = 'off';
        keyInput.spellcheck = false;
        keyInput.addEventListener('input', function (e) {
          curProf.apiKey = e.target.value;
        });

        var toggleShowBtn = document.createElement('button');
        toggleShowBtn.type = 'button';
        toggleShowBtn.className = 'agy-ai-btn';
        toggleShowBtn.textContent = showKey ? 'Hide' : 'Show';
        toggleShowBtn.addEventListener('click', function () {
          showKey = !showKey;
          render();
        });

        var clearKeyBtn = document.createElement('button');
        clearKeyBtn.type = 'button';
        clearKeyBtn.className = 'agy-ai-btn';
        clearKeyBtn.textContent = 'Clear';
        clearKeyBtn.addEventListener('click', function () {
          curProf.apiKey = '';
          render();
        });

        keyRow.appendChild(keyInput);
        keyRow.appendChild(toggleShowBtn);
        if (curProf.apiKey) {
          keyRow.appendChild(clearKeyBtn);
        }
        keySec.appendChild(keyRow);

        // Endpoint URL & Wire Protocol row
        var urlRow = document.createElement('div');
        urlRow.className = 'agy-ai-row';

        var urlInput = document.createElement('input');
        urlInput.type = 'text';
        urlInput.className = 'agy-ai-input';
        urlInput.placeholder = 'Base URL (https://...)';
        urlInput.value = curProf.baseUrl || '';

        var protoSelect = document.createElement('select');
        protoSelect.className = 'agy-ai-select';
        protoSelect.style.maxWidth = '100%';
        var optOpenAi = document.createElement('option');
        optOpenAi.value = 'openai';
        optOpenAi.textContent = 'Protocol: OpenAI (/v1/chat)';
        var optAnthropic = document.createElement('option');
        optAnthropic.value = 'anthropic';
        optAnthropic.textContent = 'Protocol: Anthropic (/v1/messages)';
        var optGenAi = document.createElement('option');
        optGenAi.value = 'genai';
        optGenAi.textContent = 'Protocol: Gemini (/v1beta)';
        protoSelect.appendChild(optOpenAi);
        protoSelect.appendChild(optAnthropic);
        protoSelect.appendChild(optGenAi);
        var activeProto = curProf.wireProtocol || 'openai';
        if (activeProto !== 'genai' && activeProto !== 'anthropic') {
          activeProto = 'openai';
        }
        protoSelect.value = activeProto;

        var endpointPreview = document.createElement('div');
        endpointPreview.className = 'agy-ai-endpoint-preview';
        function updateEndpointPreview() {
          endpointPreview.textContent = 'Target Endpoint: ' + resolveEndpointPreviewUrl(
            selectedProv,
            curProf.baseUrl,
            curProf.wireProtocol
          );
        }
        updateEndpointPreview();

        urlInput.addEventListener('input', function (e) {
          curProf.baseUrl = e.target.value;
          updateEndpointPreview();
        });

        protoSelect.addEventListener('change', function (e) {
          curProf.wireProtocol = e.target.value;
          updateEndpointPreview();
        });

        var testBtn = document.createElement('button');
        testBtn.type = 'button';
        testBtn.className = 'agy-ai-btn';
        testBtn.disabled = isFetching || isTestingAll;
        testBtn.textContent = isFetching ? 'Testing...' : 'Test Key & Fetch Models';
        testBtn.addEventListener('click', function () {
          if (isFetching) return;
          isFetching = true;
          setStatus('', '');
          fetchProviderModelsFromBridge(
            selectedProv,
            curProf.baseUrl,
            curProf.apiKey,
            curProf.wireProtocol
          ).then(function (res) {
            isFetching = false;
            if (res && res.ok) {
              resetAiProfileHealthViaBridge(curProf.id);
              health = getAiProfileHealthFromBridge();
              var existingMap = {};
              (curProf.models || []).forEach(function (m) {
                if (m && m.modelId) existingMap[m.modelId] = m;
              });
              var added = 0;
              var fetchedList = Array.isArray(res.models) ? res.models : [];
              fetchedList.forEach(function (m) {
                if (!m || !m.modelId) return;
                if (!existingMap[m.modelId]) {
                  curProf.models.push(m);
                  existingMap[m.modelId] = m;
                  added++;
                }
              });
              if (res.verifiedViaProbe) {
                setStatus('ok', 'Endpoint & API Key verified via live probe! (' + (curProf.models || []).length + ' model(s) ready).');
              } else {
                setStatus('ok', 'API Key verified! Found ' + fetchedList.length + ' model(s) (' + added + ' new added).');
              }
            } else {
              setStatus('err', 'Failed to verify endpoint: ' + (res && res.error ? res.error : 'Please verify your API Key and Base URL'));
            }
          });
        });

        urlRow.appendChild(urlInput);
        urlRow.appendChild(protoSelect);
        urlRow.appendChild(testBtn);
        keySec.appendChild(urlRow);
        keySec.appendChild(endpointPreview);

        // Custom HTTP Headers
        var headersToggleRow = document.createElement('div');
        headersToggleRow.className = 'agy-ai-row';
        headersToggleRow.style.justifyContent = 'space-between';

        var hdrCount = curProf.customHeaders ? Object.keys(curProf.customHeaders).length : 0;
        var headersBtn = document.createElement('button');
        headersBtn.type = 'button';
        headersBtn.className = 'agy-ai-btn agy-ai-btn-sm';
        headersBtn.textContent = (showCustomHeaders ? '▾ Hide Custom Headers' : '▸ Custom HTTP Headers')
          + (hdrCount > 0 ? ' (' + hdrCount + ' active)' : ' (Optional)');
        headersBtn.addEventListener('click', function () {
          showCustomHeaders = !showCustomHeaders;
          render();
        });
        headersToggleRow.appendChild(headersBtn);
        keySec.appendChild(headersToggleRow);

        if (showCustomHeaders) {
          var headersArea = document.createElement('textarea');
          headersArea.className = 'agy-ai-textarea';
          headersArea.placeholder = 'Optional custom HTTP headers (one per line "Header-Name: value" or JSON):\nanthropic-beta: output-128k-2025-02-19\nX-Custom-Proxy-Token: secret';
          headersArea.value = formatCustomHeadersText(curProf.customHeaders);
          headersArea.spellcheck = false;
          headersArea.addEventListener('input', function (e) {
            curProf.customHeaders = parseCustomHeadersText(e.target.value);
          });
          keySec.appendChild(headersArea);
        }

        body.appendChild(keySec);

        // SECTION 3: AI Models Catalog for this profile
        var modSec = document.createElement('div');
        modSec.className = 'agy-ai-section';

        var modHeaderRow = document.createElement('div');
        modHeaderRow.className = 'agy-ai-row';
        modHeaderRow.style.justifyContent = 'space-between';

        var modLabel = document.createElement('label');
        modLabel.className = 'agy-ai-label';
        modLabel.style.margin = '0';
        modLabel.style.flex = '1 1 160px';
        var allModels = curProf.models || [];
        var activeCount = allModels.filter(function (m) { return m && m.enabled !== false; }).length;
        modLabel.textContent = '3. AI Models (' + activeCount + ' / ' + allModels.length + ' enabled)';

        var headerActions = document.createElement('div');
        headerActions.className = 'agy-ai-row';
        headerActions.style.width = 'auto';

        if (allModels.length > 2) {
          var toggleAllBtn = document.createElement('button');
          toggleAllBtn.type = 'button';
          toggleAllBtn.className = 'agy-ai-btn agy-ai-btn-sm';
          var allEnabled = activeCount === allModels.length;
          toggleAllBtn.textContent = allEnabled ? 'Disable All' : 'Enable All';
          toggleAllBtn.addEventListener('click', function () {
            var nextState = !allEnabled;
            (curProf.models || []).forEach(function (m) {
              if (m) m.enabled = nextState;
            });
            render();
          });
          headerActions.appendChild(toggleAllBtn);
        }

        var resetDefaultBtn = document.createElement('button');
        resetDefaultBtn.type = 'button';
        resetDefaultBtn.className = 'agy-ai-btn agy-ai-btn-sm';
        resetDefaultBtn.textContent = 'Reset Defaults';
        resetDefaultBtn.addEventListener('click', function () {
          if (defaults.providers[selectedProv]) {
            curProf.models = JSON.parse(JSON.stringify(defaults.providers[selectedProv].models));
            curProf.baseUrl = defaults.providers[selectedProv].baseUrl;
            curProf.wireProtocol = defaults.providers[selectedProv].wireProtocol;
            curProf.customHeaders = {};
            render();
          }
        });
        headerActions.appendChild(resetDefaultBtn);

        modHeaderRow.appendChild(modLabel);
        modHeaderRow.appendChild(headerActions);
        modSec.appendChild(modHeaderRow);

        if (allModels.length > 5) {
          var filterInput = document.createElement('input');
          filterInput.type = 'text';
          filterInput.className = 'agy-ai-input agy-ai-filter-input';
          filterInput.style.height = '28px';
          filterInput.style.fontSize = 'var(--text-xs, 11.5px)';
          filterInput.placeholder = 'Filter models by name or ID...';
          filterInput.value = modelFilterQuery;
          filterInput.addEventListener('input', function (e) {
            modelFilterQuery = e.target.value || '';
            render();
            var refocused = modal.querySelector('[data-agy-model-filter]');
            if (refocused) {
              refocused.focus();
              try {
                refocused.setSelectionRange(modelFilterQuery.length, modelFilterQuery.length);
              } catch (_) {}
            }
          });
          filterInput.setAttribute('data-agy-model-filter', '1');
          modSec.appendChild(filterInput);
        }

        var modList = document.createElement('div');
        modList.className = 'agy-ai-models-list';

        var qLower = (modelFilterQuery || '').trim().toLowerCase();

        allModels.forEach(function (m, idx) {
          if (!m) return;
          if (qLower) {
            var hay = ((m.displayName || '') + ' ' + (m.modelId || '')).toLowerCase();
            if (hay.indexOf(qLower) === -1) return;
          }
          var item = document.createElement('div');
          item.className = 'agy-ai-model-item';

          var left = document.createElement('div');
          left.className = 'agy-ai-model-left';

          var cb = document.createElement('input');
          cb.type = 'checkbox';
          cb.checked = m.enabled !== false;
          cb.addEventListener('change', function (e) {
            m.enabled = e.target.checked;
            render();
          });

          var info = document.createElement('div');
          info.className = 'agy-ai-model-info';
          var mName = document.createElement('div');
          mName.className = 'agy-ai-model-name';
          mName.textContent = m.displayName || m.modelId;
          var mId = document.createElement('div');
          mId.className = 'agy-ai-model-id';
          var ctxLabel = formatTokenCount(m.maxTokens);
          mId.textContent = m.modelId + (ctxLabel ? ' • ' + ctxLabel : '');
          info.appendChild(mName);
          info.appendChild(mId);

          left.appendChild(cb);
          left.appendChild(info);

          var right = document.createElement('div');
          right.className = 'agy-ai-row';
          right.style.flexWrap = 'nowrap';
          right.style.width = 'auto';

          var thinkTag = document.createElement('span');
          thinkTag.className = 'agy-ai-tag' + (m.supportsThinking ? '' : ' off');
          thinkTag.textContent = 'Thinking';
          thinkTag.title = 'Click to toggle Thinking/Reasoning support for this model';
          thinkTag.addEventListener('click', function () {
            m.supportsThinking = !m.supportsThinking;
            render();
          });

          var delBtn = document.createElement('button');
          delBtn.type = 'button';
          delBtn.className = 'agy-ai-btn agy-ai-btn-sm';
          delBtn.textContent = 'Remove';
          delBtn.addEventListener('click', function () {
            curProf.models.splice(idx, 1);
            render();
          });

          right.appendChild(thinkTag);
          right.appendChild(delBtn);

          item.appendChild(left);
          item.appendChild(right);
          modList.appendChild(item);
        });

        modSec.appendChild(modList);

        // Add Custom Model Form
        var addRow = document.createElement('div');
        addRow.className = 'agy-ai-row';
        addRow.style.marginTop = '4px';

        var newIdInput = document.createElement('input');
        newIdInput.type = 'text';
        newIdInput.className = 'agy-ai-input';
        newIdInput.placeholder = (curProf.wireProtocol === 'anthropic' || selectedProv === 'anthropic' || selectedProv === 'custom_anthropic')
          ? 'New Model ID (e.g. claude-sonnet-4-5-20250929 / glm-4.5)'
          : 'New Model ID (e.g. gpt-4.1-nano / gemini-2.5-pro)';

        var newNameInput = document.createElement('input');
        newNameInput.type = 'text';
        newNameInput.className = 'agy-ai-input';
        newNameInput.placeholder = 'Display Name (optional)';

        var addBtn = document.createElement('button');
        addBtn.type = 'button';
        addBtn.className = 'agy-ai-btn';
        addBtn.textContent = '+ Add Model';
        addBtn.addEventListener('click', function () {
          var idVal = (newIdInput.value || '').trim();
          if (!idVal) {
            setStatus('err', 'Please enter a Model ID first.');
            return;
          }
          var nameVal = (newNameInput.value || '').trim() || idVal;
          var isThink = idVal.indexOf('2.5') !== -1 || idVal.indexOf('o1') !== -1
            || idVal.indexOf('o3') !== -1 || idVal.indexOf('o4') !== -1
            || idVal.indexOf('reasoner') !== -1 || idVal.indexOf('r1') !== -1
            || idVal.indexOf('thinking') !== -1 || idVal.indexOf('claude-3-7') !== -1
            || idVal.indexOf('claude-sonnet-4') !== -1 || idVal.indexOf('claude-opus-4') !== -1
            || idVal.indexOf('claude-4') !== -1;
          var isClaude = idVal.indexOf('claude') !== -1 || curProf.wireProtocol === 'anthropic';
          curProf.models = curProf.models || [];
          curProf.models.unshift({
            modelId: idVal,
            displayName: nameVal,
            supportsThinking: isThink,
            enabled: true,
            maxTokens: isClaude ? 200000 : 128000,
            maxOutputTokens: isClaude ? 64000 : 16384
          });
          setStatus('ok', 'Model "' + nameVal + '" added to list.');
        });

        addRow.appendChild(newIdInput);
        addRow.appendChild(newNameInput);
        addRow.appendChild(addBtn);
        modSec.appendChild(addRow);

        body.appendChild(modSec);
      }
    }

    // Status Banner
    if (statusMsg) {
      var st = document.createElement('div');
      st.className = 'agy-ai-status ' + (statusType === 'err' ? 'err' : 'ok');
      st.textContent = statusMsg;
      body.appendChild(st);
    }

    modal.appendChild(body);

    // 3. Footer
    var footer = document.createElement('div');
    footer.className = 'agy-ai-footer';

    var activeProfFooter = cfg.profiles.find(function (p) { return p && p.id === cfg.activeProfileId; }) || cfg.profiles[0];
    var footerHint = document.createElement('div');
    footerHint.className = 'agy-ai-hint';
    footerHint.textContent = isSaving
      ? 'Saving & restarting Core Engine...'
      : (cfg.enabled
          ? 'Active: ' + (activeProfFooter ? activeProfFooter.name : 'BYOK')
            + (cfg.autoFailover !== false ? ' (Auto-Failover ON)' : '')
          : 'Mode: Default Google Account');

    var footerBtns = document.createElement('div');
    footerBtns.className = 'agy-ai-row';
    footerBtns.style.width = 'auto';

    var cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'agy-ai-btn';
    cancelBtn.disabled = isSaving;
    cancelBtn.textContent = 'Close';
    cancelBtn.addEventListener('click', closeAiModelsModal);

    var saveBtn = document.createElement('button');
    saveBtn.type = 'button';
    saveBtn.className = 'agy-ai-btn agy-ai-btn-primary';
    saveBtn.disabled = isSaving;
    saveBtn.textContent = isSaving ? 'Applying...' : 'Save & Apply';
    saveBtn.addEventListener('click', function () {
      if (isSaving) return;

      // Remove empty draft profiles if other valid profiles exist
      var validProfiles = cfg.profiles.filter(isProfileUsable);
      if (cfg.enabled && validProfiles.length === 0) {
        setStatus('err', 'Configure at least 1 profile with an API Key (or Base URL for Custom endpoints) first.');
        return;
      }
      if (validProfiles.length > 0 && validProfiles.length < cfg.profiles.length) {
        cfg.profiles = cfg.profiles.filter(function (p) {
          return isProfileUsable(p);
        });
      }
      cfg.profiles.forEach(function (p, i) {
        if (p) p.priority = i;
      });

      var enabledValid = cfg.profiles.filter(function (p) {
        return p && p.enabled !== false && isProfileUsable(p);
      });
      if (cfg.enabled && enabledValid.length === 0) {
        setStatus('err', 'Enable at least 1 configured API profile before saving.');
        return;
      }

      var activeOk = enabledValid.some(function (p) { return p.id === cfg.activeProfileId; });
      if (!activeOk && enabledValid.length > 0) {
        cfg.activeProfileId = enabledValid[0].id;
      }

      syncLegacyProvidersFromProfiles(cfg);

      isSaving = true;
      setStatus('ok', hybridMode ? 'Saving & refreshing models seamlessly...' : 'Saving API Profiles & reloading AI models...');
      var ok = saveAiConfigToBridge(cfg);
      if (!ok) {
        isSaving = false;
        setStatus('err', 'Failed to save configuration to Android Bridge.');
        return;
      }
      if (hybridMode) {
        isSaving = false;
        try {
          var summaryEls = document.querySelectorAll('[data-agy-ai-summary="1"]');
          for (var si = 0; si < summaryEls.length; si++) {
            if (typeof getActiveSummaryText === 'function') {
              summaryEls[si].textContent = getActiveSummaryText();
            }
          }
          if (window.__agGoogleAccounts && typeof window.__agGoogleAccounts.refreshCatalog === 'function') {
            window.__agGoogleAccounts.refreshCatalog();
          }
        } catch (_) {}
        closeAiModelsModal();
      } else {
        waitForCoreRestart(12000).then(function () {
          window.location.reload();
        });
      }
    });

    footerBtns.appendChild(cancelBtn);
    footerBtns.appendChild(saveBtn);
    footer.appendChild(footerHint);
    footer.appendChild(footerBtns);
    modal.appendChild(footer);

    if (prevBodyScroll > 0) {
      body.scrollTop = prevBodyScroll;
    }
    var newProfListEl = modal.querySelector('.agy-ai-profiles-list');
    if (newProfListEl && prevProfScroll > 0) {
      newProfListEl.scrollTop = prevProfScroll;
    }
    var newListEl = modal.querySelector('.agy-ai-models-list');
    if (newListEl && prevListScroll > 0) {
      newListEl.scrollTop = prevListScroll;
    }
  }

  render();
  document.body.appendChild(backdrop);
}

function escapeHtml(str) {
  return String(str || '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}
