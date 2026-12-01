/**
 * patches/google_accounts/modal.js - Google Accounts & Auto-Switch management modal
 * with clean View-Usage-style per-model remaining quota breakdown.
 */

var MODAL_ID = 'agy-google-accounts-modal';

function closeGoogleAccountsModal() {
  modalState.isOpen = false;
  var existing = document.getElementById(MODAL_ID);
  if (existing && existing.parentNode) {
    existing.parentNode.removeChild(existing);
  }
}

function openGoogleAccountsModal() {
  ensureGaStyles();
  closeGoogleAccountsModal();
  modalState.isOpen = true;
  modalState.statusMsg = '';
  modalState.statusKind = '';

  var backdrop = document.createElement('div');
  backdrop.id = MODAL_ID;
  backdrop.className = 'agy-ga-backdrop';
  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop) closeGoogleAccountsModal();
  });

  var modal = document.createElement('div');
  modal.className = 'agy-ga-modal';

  var pill = document.createElement('div');
  pill.className = 'agy-ga-drag-pill';
  modal.appendChild(pill);

  var header = document.createElement('div');
  header.className = 'agy-ga-header';

  var titleWrap = document.createElement('div');
  var title = document.createElement('div');
  title.className = 'agy-ga-title';
  title.textContent = 'Google Accounts & Auto-Switch';
  var sub = document.createElement('div');
  sub.className = 'agy-ga-subtitle';
  sub.textContent = 'Automatically switches account when quota is exhausted.';
  titleWrap.appendChild(title);
  titleWrap.appendChild(sub);

  var closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'agy-ga-btn agy-ga-btn-sm';
  closeBtn.textContent = 'Close';
  closeBtn.addEventListener('click', closeGoogleAccountsModal);

  header.appendChild(titleWrap);
  header.appendChild(closeBtn);
  modal.appendChild(header);

  var body = document.createElement('div');
  body.className = 'agy-ga-body';
  modal.appendChild(body);

  var footer = document.createElement('div');
  footer.className = 'agy-ga-footer';
  modal.appendChild(footer);

  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);

  renderModalContent(body, footer);
  refreshLiveQuota(true);
}

function renderModalContent(body, footer) {
  if (!body || !footer) return;
  var data = fetchAccountsState();
  var accounts = Array.isArray(data.accounts) ? data.accounts : [];

  body.innerHTML = '';
  footer.innerHTML = '';

  if (modalState.statusMsg) {
    var st = document.createElement('div');
    st.className = 'agy-ga-status ' + (modalState.statusKind || 'ok');
    st.textContent = modalState.statusMsg;
    body.appendChild(st);
  }

  if (data.byokEnabled) {
    var byokNote = document.createElement('div');
    byokNote.className = 'agy-ga-notice';
    byokNote.textContent = 'BYOK API Key mode is currently enabled. Google account auto-switch is paused while using custom API keys.';
    body.appendChild(byokNote);
  }

  if (data.pendingAddAccount) {
    var pend = document.createElement('div');
    pend.className = 'agy-ga-notice';
    var pendRow = document.createElement('div');
    pendRow.className = 'agy-ga-row';
    pendRow.style.flexWrap = 'nowrap';
    var pendTxt = document.createElement('span');
    pendTxt.textContent = 'Adding new Google account...';
    var cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    cancelBtn.textContent = 'Cancel & Restore';
    cancelBtn.addEventListener('click', function () {
      callBridge('cancelAddGoogleAccount');
      closeGoogleAccountsModal();
    });
    pendRow.appendChild(pendTxt);
    pendRow.appendChild(cancelBtn);
    pend.appendChild(pendRow);
    body.appendChild(pend);
  }

  // Settings bar
  var settingsSec = document.createElement('div');
  settingsSec.className = 'agy-ga-section';

  var settingsRow = document.createElement('div');
  settingsRow.className = 'agy-ga-row';

  var checkLbl = document.createElement('label');
  checkLbl.className = 'agy-ga-check';
  var check = document.createElement('input');
  check.type = 'checkbox';
  check.checked = data.autoSwitchEnabled !== false;
  var checkTxt = document.createElement('span');
  checkTxt.textContent = 'Auto-switch on quota limit';
  checkLbl.appendChild(check);
  checkLbl.appendChild(checkTxt);

  check.addEventListener('change', function () {
    callBridge('saveGoogleAccountSettings', !!check.checked, Number(data.defaultCooldownSeconds || 1800));
    modalState.statusMsg = 'Auto-switch settings saved.';
    modalState.statusKind = 'ok';
    renderModalContent(body, footer);
  });

  settingsRow.appendChild(checkLbl);
  settingsSec.appendChild(settingsRow);
  body.appendChild(settingsSec);

  // Accounts list
  var list = document.createElement('div');
  list.className = 'agy-ga-list';

  if (accounts.length === 0) {
    var empty = document.createElement('div');
    empty.className = 'agy-ga-section agy-ga-hint';
    empty.textContent = 'No Google accounts saved yet. Sign in with a Google account or click "+ Add Google Account" below.';
    list.appendChild(empty);
  } else {
    for (var i = 0; i < accounts.length; i++) {
      list.appendChild(buildAccountCard(accounts[i], i, accounts.length, body, footer));
    }
  }
  body.appendChild(list);

  // Footer
  var footerLeft = document.createElement('div');
  footerLeft.className = 'agy-ga-actions';

  var addBtn = document.createElement('button');
  addBtn.type = 'button';
  addBtn.className = 'agy-ga-btn agy-ga-btn-primary';
  addBtn.textContent = '+ Add Account';
  addBtn.disabled = !!data.pendingAddAccount;
  addBtn.addEventListener('click', function () {
    callBridge('beginAddGoogleAccount');
    closeGoogleAccountsModal();
  });

  footerLeft.appendChild(addBtn);

  var footerRight = document.createElement('div');
  footerRight.className = 'agy-ga-hint';
  footerRight.textContent = accounts.length === 1 ? '1 account' : (accounts.length + ' accounts');

  footer.appendChild(footerLeft);
  footer.appendChild(footerRight);
}

function buildQuotaBreakdown(acct) {
  var rawModels = Array.isArray(acct.quotaModels) ? acct.quotaModels : [];
  var models = collapseModelsForDisplay(rawModels);
  if (models.length === 0) {
    var hint = document.createElement('div');
    hint.className = 'agy-ga-hint';
    hint.textContent = 'Switch to this account once to sync model quota details.';
    return hint;
  }

  var now = Date.now();
  var box = document.createElement('div');
  box.className = 'agy-ga-quota-box';
  for (var i = 0; i < models.length; i++) {
    var m = models[i];
    if (!m || !m.label) continue;
    var row = document.createElement('div');
    row.className = 'agy-ga-quota-row';

    var name = document.createElement('span');
    name.className = 'agy-ga-quota-name';
    name.textContent = formatQuotaLabel(m.label);

    var pct = typeof m.remainingPercent === 'number' ? m.remainingPercent : -1;
    var bar = document.createElement('div');
    bar.className = 'agy-ga-quota-bar';
    var fill = document.createElement('div');
    fill.className = 'agy-ga-quota-fill ' + (m.disabled ? 'low' : (pct >= 50 ? 'high' : (pct > 0 ? 'mid' : 'low')));
    fill.style.width = (m.disabled ? 0 : (pct >= 0 ? pct : 0)) + '%';
    bar.appendChild(fill);

    var remMs = (m.resetTimeMs && m.resetTimeMs > now) ? (m.resetTimeMs - now) : 0;
    var val = document.createElement('span');
    val.className = 'agy-ga-quota-val';
    if (m.disabled) {
      val.textContent = 'Unavailable';
    } else if (pct === 0 && remMs > 0) {
      val.textContent = '0% • ' + formatDurationMs(remMs);
    } else if (pct >= 0) {
      val.textContent = pct + '%';
    } else {
      val.textContent = 'Ready';
    }

    row.appendChild(name);
    row.appendChild(bar);
    row.appendChild(val);
    box.appendChild(row);
  }
  return box;
}

function buildAccountCard(acct, idx, total, body, footer) {
  var card = document.createElement('div');
  card.className = 'agy-ga-card'
    + (acct.active ? ' active-acct' : '')
    + (acct.enabled === false ? ' disabled-acct' : '');

  var top = document.createElement('div');
  top.className = 'agy-ga-row';

  var left = document.createElement('div');
  left.style.display = 'flex';
  left.style.alignItems = 'center';
  left.style.gap = '7px';
  left.style.minWidth = '0';
  left.style.flex = '1 1 200px';

  var prio = document.createElement('span');
  prio.className = 'agy-ga-prio';
  prio.textContent = '#' + (idx + 1);

  var info = document.createElement('div');
  info.style.minWidth = '0';
  var emailEl = document.createElement('div');
  emailEl.className = 'agy-ga-email';
  emailEl.textContent = acct.email || acct.displayName || acct.id;
  var metaEl = document.createElement('div');
  metaEl.className = 'agy-ga-meta';
  var parts = [];
  if (acct.planName) parts.push(acct.planName);
  if (acct.quotaSummary) parts.push(acct.quotaSummary);
  metaEl.textContent = parts.join(' • ') || 'OAuth token saved';

  info.appendChild(emailEl);
  info.appendChild(metaEl);
  left.appendChild(prio);
  left.appendChild(info);

  var pills = document.createElement('div');
  pills.className = 'agy-ga-pills';

  var pill = document.createElement('span');
  if (acct.enabled === false) {
    pill.className = 'agy-ga-pill off';
    pill.textContent = 'Disabled';
  } else if (acct.allModelsExhausted || acct.inCooldown) {
    pill.className = 'agy-ga-pill err';
    pill.textContent = 'Exhausted';
  } else if (acct.active) {
    pill.className = 'agy-ga-pill active';
    pill.textContent = 'Active';
  } else {
    pill.className = 'agy-ga-pill ok';
    pill.textContent = 'Ready';
  }
  pills.appendChild(pill);

  top.appendChild(left);
  top.appendChild(pills);
  card.appendChild(top);

  card.appendChild(buildQuotaBreakdown(acct));

  var actions = document.createElement('div');
  actions.className = 'agy-ga-actions';

  if (!acct.active) {
    var useBtn = document.createElement('button');
    useBtn.type = 'button';
    useBtn.className = 'agy-ga-btn agy-ga-btn-sm agy-ga-btn-primary';
    useBtn.textContent = 'Use Now';
    useBtn.addEventListener('click', function () {
      callBridge('switchGoogleAccount', acct.id);
      closeGoogleAccountsModal();
    });
    actions.appendChild(useBtn);
  }

  if (idx > 0) {
    var upBtn = document.createElement('button');
    upBtn.type = 'button';
    upBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    upBtn.textContent = 'Up';
    upBtn.addEventListener('click', function () {
      callBridge('moveGoogleAccountPriority', acct.id, -1);
      renderModalContent(body, footer);
    });
    actions.appendChild(upBtn);
  }

  if (idx < total - 1) {
    var dnBtn = document.createElement('button');
    dnBtn.type = 'button';
    dnBtn.className = 'agy-ga-btn agy-ga-btn-sm';
    dnBtn.textContent = 'Down';
    dnBtn.addEventListener('click', function () {
      callBridge('moveGoogleAccountPriority', acct.id, 1);
      renderModalContent(body, footer);
    });
    actions.appendChild(dnBtn);
  }

  var toggleBtn = document.createElement('button');
  toggleBtn.type = 'button';
  toggleBtn.className = 'agy-ga-btn agy-ga-btn-sm';
  toggleBtn.textContent = acct.enabled === false ? 'Enable' : 'Disable';
  toggleBtn.addEventListener('click', function () {
    callBridge('setGoogleAccountEnabled', acct.id, acct.enabled === false);
    renderModalContent(body, footer);
  });
  actions.appendChild(toggleBtn);

  var rmBtn = document.createElement('button');
  rmBtn.type = 'button';
  rmBtn.className = 'agy-ga-btn agy-ga-btn-sm agy-ga-btn-danger';
  rmBtn.textContent = 'Remove';
  rmBtn.addEventListener('click', function () {
    callBridge('removeGoogleAccount', acct.id);
    modalState.statusMsg = 'Removed account ' + (acct.email || acct.id);
    modalState.statusKind = 'ok';
    renderModalContent(body, footer);
  });
  actions.appendChild(rmBtn);

  card.appendChild(actions);
  return card;
}
