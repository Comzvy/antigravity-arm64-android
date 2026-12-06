/**
 * patches/catalogue/modal.js - Interactive Skills & Plugins Catalogue modal UI.
 */

function validateCatalogueSubPath(rawSubPath) {
  if (rawSubPath === undefined || rawSubPath === null || rawSubPath === '') {
    return { ok: true, subPath: '' };
  }
  var sp = String(rawSubPath).trim();
  if (!sp) return { ok: true, subPath: '' };
  if (sp.length > 512 || /[\u0000-\u001f\u007f]/.test(sp) || sp.indexOf('\\') !== -1) {
    return { ok: false, error: 'Subpath contains invalid characters.' };
  }
  if (sp.charAt(0) === '/' || sp.indexOf('..') !== -1 || /%2e%2e/i.test(sp)) {
    return { ok: false, error: 'Subpath must not contain path traversal.' };
  }
  var parts = sp.split('/');
  for (var i = 0; i < parts.length; i++) {
    var seg = parts[i];
    if (!seg || seg === '.' || seg === '..' || seg.indexOf('..') !== -1) {
      return { ok: false, error: 'Subpath contains an invalid path segment.' };
    }
  }
  return { ok: true, subPath: sp };
}

function validateCatalogueRepoUrl(rawUrl, rawSubPath) {
  if (typeof rawUrl !== 'string') {
    return { ok: false, error: 'Enter a valid HTTPS repository or ZIP URL.' };
  }
  var u = rawUrl.trim();
  if (!u) {
    return { ok: false, error: 'Enter a GitHub repository URL first.' };
  }
  if (u.length > 2048 || /[\u0000-\u001f\u007f\s]/.test(u) || u.indexOf('\\') !== -1) {
    return { ok: false, error: 'Repository URL contains invalid or control characters.' };
  }
  var schemeMatch = u.match(/^([a-zA-Z][a-zA-Z0-9+.-]*):\/\/([^/?#]*)([^?#]*)/);
  if (!schemeMatch) {
    return { ok: false, error: 'Invalid repository URL format.' };
  }
  if (schemeMatch[1].toLowerCase() !== 'https') {
    return { ok: false, error: 'Only HTTPS repository or archive URLs are allowed.' };
  }
  var rawPath = schemeMatch[3] || '';
  if (rawPath.indexOf('..') !== -1 || /%2e%2e|\.%2e|%2e\./i.test(rawPath) || /(?:^|\/)\.(?:\/|$)/.test(rawPath)) {
    return { ok: false, error: 'Repository URL must not contain path traversal.' };
  }

  var parsed;
  try {
    parsed = new URL(u);
  } catch (_) {
    return { ok: false, error: 'Invalid repository URL.' };
  }
  if (parsed.protocol !== 'https:') {
    return { ok: false, error: 'Only HTTPS repository or archive URLs are allowed.' };
  }
  if (parsed.username || parsed.password) {
    return { ok: false, error: 'Repository URL must not include embedded credentials.' };
  }
  var host = String(parsed.hostname || '').toLowerCase();
  if (!host || host.length > 253 || host.indexOf('..') !== -1
      || !/^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*\.[a-z]{2,63}$/.test(host)) {
    return { ok: false, error: 'Repository URL must use a valid public hostname.' };
  }
  if (parsed.port) {
    if (!/^[1-9][0-9]{0,4}$/.test(parsed.port)) {
      return { ok: false, error: 'Repository URL has an invalid port.' };
    }
    var portNum = Number(parsed.port);
    if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) {
      return { ok: false, error: 'Repository URL port out of range.' };
    }
  }

  var rawSegments = parsed.pathname.split('/').filter(Boolean);
  var decodedSegments = [];
  for (var i = 0; i < rawSegments.length; i++) {
    var dec;
    try {
      dec = decodeURIComponent(rawSegments[i]);
    } catch (_) {
      return { ok: false, error: 'Repository URL has malformed path encoding.' };
    }
    if (!dec || dec === '.' || dec === '..' || dec.indexOf('..') !== -1
        || dec.indexOf('/') !== -1 || dec.indexOf('\\') !== -1 || /[\u0000-\u001f\u007f]/.test(dec)) {
      return { ok: false, error: 'Repository URL path contains unsafe segments.' };
    }
    decodedSegments.push(dec);
  }

  if (host === 'github.com' && decodedSegments.length < 2) {
    return { ok: false, error: 'GitHub URL must include owner and repository name.' };
  }
  if (decodedSegments.length === 0) {
    return { ok: false, error: 'Repository URL must include a repository or archive path.' };
  }

  var subCheck = validateCatalogueSubPath(rawSubPath);
  if (!subCheck.ok) {
    return subCheck;
  }

  var tail;
  if (host === 'github.com' && decodedSegments.length >= 2) {
    tail = decodedSegments[1].replace(/\.git$/i, '');
  } else {
    tail = decodedSegments[decodedSegments.length - 1].replace(/\.(?:git|zip)$/i, '');
  }
  var cleanId = tail.toLowerCase().replace(/[^a-z0-9._-]/g, '-').replace(/^\.+/, '');
  if (!cleanId || cleanId === '.' || cleanId === '..' || cleanId.indexOf('..') !== -1
      || !/^[a-z0-9][a-z0-9._-]{0,63}$/.test(cleanId)) {
    return { ok: false, error: 'Derived package identifier is invalid.' };
  }

  return {
    ok: true,
    url: parsed.toString(),
    id: cleanId,
    name: tail,
    subPath: subCheck.subPath
  };
}

var activeCatalogueBackdrop = null;
var activeCatalogueRender = null;
var activeCatalogueCleanup = null;
var catalogueJobsInFlight = {};
var catalogueChangesMade = false;
var catalogueStatus = { type: '', message: '' };

function installCatalogueEventListener() {
  if (window.__agCatalogueEventHooked) return;
  window.__agCatalogueEventHooked = true;
  var prev = window.__onAgCatalogueEvent;
  window.__onAgCatalogueEvent = function (ev) {
    if (typeof prev === 'function') {
      try { prev(ev); } catch (_) {}
    }
    if (!ev || !ev.id) return;
    var key = (ev.isPlugin ? 'plugin:' : 'skill:') + ev.id;
    if (ev.done) {
      delete catalogueJobsInFlight[key];
      if (ev.ok) {
        catalogueChangesMade = true;
        catalogueStatus = { type: 'ok', message: ev.message || (ev.id + ' installed successfully.') };
        syncCustomizationsStore();
      } else {
        catalogueStatus = { type: 'err', message: ev.message || ('Failed installing ' + ev.id) };
      }
    } else {
      catalogueJobsInFlight[key] = true;
      catalogueStatus = { type: 'info', message: ev.message || ('Installing ' + ev.id + '...') };
    }
    if (typeof activeCatalogueRender === 'function') {
      activeCatalogueRender();
    }
  };
}

function closeCatalogueModal() {
  if (typeof activeCatalogueCleanup === 'function') {
    try { activeCatalogueCleanup(); } catch (_) {}
  }
  activeCatalogueCleanup = null;
  if (activeCatalogueBackdrop && activeCatalogueBackdrop.parentNode) {
    activeCatalogueBackdrop.parentNode.removeChild(activeCatalogueBackdrop);
  }
  activeCatalogueBackdrop = null;
  activeCatalogueRender = null;
}

function openCatalogueModal(initialTab) {
  ensureCatalogueStyles();
  installCatalogueEventListener();
  closeCatalogueModal();

  var activeTab = initialTab === 'skills' ? 'skills' : (initialTab === 'installed' ? 'installed' : 'plugins');
  var selectedCategory = 'All';
  var searchQuery = '';
  var customRepoUrl = '';

  var swipeCtrl = null;
  var backdrop = document.createElement('div');
  backdrop.className = 'agy-cat-backdrop';
  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop) {
      if (swipeCtrl) swipeCtrl.dismissAnimated();
      else closeCatalogueModal();
    }
  });

  var modal = document.createElement('div');
  modal.className = 'agy-cat-modal';
  modal.setAttribute('role', 'dialog');
  modal.setAttribute('aria-label', 'Skills & Plugins Catalogue');

  var handle = document.createElement('div');
  handle.className = 'agy-sheet-handle';
  handle.title = 'Swipe down to dismiss';
  var handlePill = document.createElement('div');
  handlePill.className = 'agy-sheet-handle-pill';
  handle.appendChild(handlePill);
  modal.appendChild(handle);

  var shell = document.createElement('div');
  shell.className = 'agy-cat-shell';
  modal.appendChild(shell);

  backdrop.appendChild(modal);
  activeCatalogueBackdrop = backdrop;

  if (typeof window.__agAttachSwipeDismiss === 'function') {
    swipeCtrl = window.__agAttachSwipeDismiss(backdrop, modal, closeCatalogueModal, {
      scrollSelector: '.agy-cat-body',
      headerSelector: '.agy-cat-header',
      handleEl: handle
    });
  }

  var storeUnsub = null;
  function attachStoreSubscription() {
    if (storeUnsub) {
      try { storeUnsub(); } catch (_) {}
      storeUnsub = null;
    }
    var st = getCustomizationsStore();
    if (st && typeof st.subscribe === 'function') {
      storeUnsub = st.subscribe(function () {
        if (typeof activeCatalogueRender === 'function') {
          activeCatalogueRender();
        }
      });
    }
  }
  function onStoreReady() {
    attachStoreSubscription();
    if (typeof activeCatalogueRender === 'function') {
      activeCatalogueRender();
    }
  }
  window.addEventListener('agy:customizations-store-ready', onStoreReady);
  attachStoreSubscription();
  activeCatalogueCleanup = function () {
    if (swipeCtrl) {
      try { swipeCtrl.destroy(); } catch (_) {}
      swipeCtrl = null;
    }
    window.removeEventListener('agy:customizations-store-ready', onStoreReady);
    if (storeUnsub) {
      try { storeUnsub(); } catch (_) {}
      storeUnsub = null;
    }
  };

  var initialStore = getCustomizationsStore();
  if (initialStore && typeof initialStore.refresh === 'function') {
    try { initialStore.refresh(); } catch (_) {}
  }

  function renderItemCard(item, store) {
    var key = (item.isPlugin ? 'plugin:' : 'skill:') + item.id;
    var isBusy = Boolean(catalogueJobsInFlight[key]);
    var isInstalled = Boolean(item.isInstalled);

    var card = document.createElement('div');
    card.className = 'agy-cat-card';

    var top = document.createElement('div');
    top.className = 'agy-cat-card-top';

    var info = document.createElement('div');
    info.style.flex = '1 1 200px';
    info.style.minWidth = '0';

    var nameRow = document.createElement('div');
    nameRow.className = 'agy-cat-name-row';
    var nameEl = document.createElement('span');
    nameEl.className = 'agy-cat-name';
    nameEl.textContent = item.displayName || item.name;
    nameRow.appendChild(nameEl);

    if (item.category) {
      var catPill = document.createElement('span');
      catPill.className = 'agy-cat-pill';
      catPill.textContent = item.category;
      nameRow.appendChild(catPill);
    }

    if (item.isPlugin) {
      if (isInstalled) {
        var instPill = document.createElement('span');
        instPill.className = 'agy-cat-pill ' + (item.disabled ? 'disabled' : 'installed');
        instPill.textContent = item.forceDisabled ? 'Blocked' : (item.disabled ? 'Disabled' : (item.isBuiltin ? 'Built In' : 'Installed'));
        nameRow.appendChild(instPill);
      }
    } else {
      if (item.viaPlugin) {
        var viaBtn = document.createElement('button');
        viaBtn.type = 'button';
        viaBtn.className = 'agy-cat-pill plugin-link';
        viaBtn.textContent = 'Via plugin: ' + item.viaPlugin;
        viaBtn.addEventListener('click', function () {
          if (store && item.viaPluginId && typeof store.navigateToPlugin === 'function') {
            closeCatalogueModal();
            store.navigateToPlugin(item.viaPluginId);
          } else {
            activeTab = 'plugins';
            selectedCategory = 'All';
            searchQuery = item.viaPluginId || item.viaPlugin;
            render();
          }
        });
        nameRow.appendChild(viaBtn);
      } else if (isInstalled) {
        var sPill = document.createElement('span');
        sPill.className = 'agy-cat-pill installed';
        sPill.textContent = item.isBuiltin ? 'Built In' : 'Installed';
        nameRow.appendChild(sPill);
      }
    }

    info.appendChild(nameRow);

    var actions = document.createElement('div');
    actions.className = 'agy-cat-row';
    actions.style.flexWrap = 'nowrap';

    if (item.isPlugin) {
      if (isInstalled && item.livePlugin && store && !item.forceDisabled && typeof store.togglePlugin === 'function') {
        var toggleBtn = document.createElement('button');
        toggleBtn.type = 'button';
        toggleBtn.className = 'agy-cat-btn';
        toggleBtn.disabled = isBusy;
        toggleBtn.textContent = item.disabled ? 'Enable' : 'Disable';
        toggleBtn.addEventListener('click', function () {
          Promise.resolve(store.togglePlugin(item.livePlugin, Boolean(item.disabled))).then(function (res) {
            if (res && res.ok === false) {
              catalogueStatus = { type: 'err', message: res.error || ('Failed to toggle ' + (item.displayName || item.name)) };
            } else {
              catalogueStatus = { type: 'ok', message: (item.displayName || item.name) + (item.disabled ? ' enabled.' : ' disabled.') };
            }
            render();
          });
        });
        actions.appendChild(toggleBtn);
      }

      if (isInstalled && item.livePlugin && store && typeof store.navigateToPlugin === 'function') {
        var openBtn = document.createElement('button');
        openBtn.type = 'button';
        openBtn.className = 'agy-cat-btn';
        openBtn.textContent = 'Open';
        openBtn.addEventListener('click', function () {
          closeCatalogueModal();
          store.navigateToPlugin(item.pluginId);
        });
        actions.appendChild(openBtn);
      }

      if (item.isInCatalogue) {
        var pInstBtn = document.createElement('button');
        pInstBtn.type = 'button';
        pInstBtn.className = 'agy-cat-btn ' + (isInstalled ? '' : 'agy-cat-btn-primary');
        pInstBtn.disabled = isBusy;
        pInstBtn.textContent = isBusy ? 'Installing...' : (isInstalled ? 'Reinstall' : 'Install');
        pInstBtn.addEventListener('click', function () {
          catalogueJobsInFlight[key] = true;
          catalogueStatus = { type: 'info', message: 'Starting installation of ' + item.name + '...' };
          var res = installCatalogueItemViaBridge(item);
          if (!res.ok) {
            delete catalogueJobsInFlight[key];
            catalogueStatus = { type: 'err', message: res.error || 'Failed to start installation' };
          }
          render();
        });
        actions.appendChild(pInstBtn);
      }

      if (isInstalled && !item.isBuiltin && !isBusy) {
        var pUninstBtn = document.createElement('button');
        pUninstBtn.type = 'button';
        pUninstBtn.className = 'agy-cat-btn agy-cat-btn-danger';
        pUninstBtn.textContent = 'Remove';
        pUninstBtn.addEventListener('click', function () {
          var removeViaStore = (item.livePlugin && store && typeof store.uninstallPlugin === 'function')
            ? Promise.resolve(store.uninstallPlugin(item.pluginId))
            : Promise.resolve({ ok: false });
          removeViaStore.then(function (sRes) {
            var diskRes = uninstallCatalogueItemViaBridge(item.id, true);
            if ((sRes && sRes.ok) || diskRes.ok) {
              catalogueChangesMade = true;
              catalogueStatus = { type: 'ok', message: 'Removed ' + (item.displayName || item.name) + '.' };
              syncCustomizationsStore();
            } else {
              catalogueStatus = { type: 'err', message: (sRes && sRes.error) || diskRes.error || ('Failed to remove ' + item.name) };
            }
            render();
          });
        });
        actions.appendChild(pUninstBtn);
      }
    } else {
      if (item.isInCatalogue && (!item.viaPlugin || item.isStandalone)) {
        var sInstBtn = document.createElement('button');
        sInstBtn.type = 'button';
        sInstBtn.className = 'agy-cat-btn ' + (isInstalled ? '' : 'agy-cat-btn-primary');
        sInstBtn.disabled = isBusy;
        sInstBtn.textContent = isBusy ? 'Installing...' : (item.isStandalone ? 'Reinstall' : 'Install');
        sInstBtn.addEventListener('click', function () {
          catalogueJobsInFlight[key] = true;
          catalogueStatus = { type: 'info', message: 'Starting installation of ' + item.name + '...' };
          var res = installCatalogueItemViaBridge(item);
          if (!res.ok) {
            delete catalogueJobsInFlight[key];
            catalogueStatus = { type: 'err', message: res.error || 'Failed to start installation' };
          }
          render();
        });
        actions.appendChild(sInstBtn);
      } else if (item.viaPlugin && !item.isStandalone) {
        var activePill = document.createElement('span');
        activePill.className = 'agy-cat-pill installed';
        activePill.textContent = 'Active via plugin';
        actions.appendChild(activePill);
      }

      if (item.isStandalone && !item.isBuiltin && !isBusy) {
        var sUninstBtn = document.createElement('button');
        sUninstBtn.type = 'button';
        sUninstBtn.className = 'agy-cat-btn agy-cat-btn-danger';
        sUninstBtn.textContent = 'Remove';
        sUninstBtn.addEventListener('click', function () {
          var removeViaStore = (item.liveSkillId && store && typeof store.uninstallSkill === 'function')
            ? Promise.resolve(store.uninstallSkill(item.liveSkillId))
            : Promise.resolve({ ok: false });
          removeViaStore.then(function (sRes) {
            var diskRes = uninstallCatalogueItemViaBridge(item.id, false);
            if ((sRes && sRes.ok) || diskRes.ok) {
              catalogueChangesMade = true;
              catalogueStatus = { type: 'ok', message: 'Removed ' + item.name + '.' };
              syncCustomizationsStore();
            } else {
              catalogueStatus = { type: 'err', message: (sRes && sRes.error) || diskRes.error || ('Failed to remove ' + item.name) };
            }
            render();
          });
        });
        actions.appendChild(sUninstBtn);
      }
    }

    top.appendChild(info);
    top.appendChild(actions);
    card.appendChild(top);

    if (item.description) {
      var desc = document.createElement('div');
      desc.className = 'agy-cat-desc';
      desc.textContent = item.description;
      card.appendChild(desc);
    }

    if (item.isPlugin && item.providedSkills && item.providedSkills.length > 0) {
      var skMeta = document.createElement('div');
      skMeta.className = 'agy-cat-meta';
      var preview = item.providedSkills.slice(0, 6).join(', ');
      if (item.providedSkills.length > 6) {
        preview += ' +' + (item.providedSkills.length - 6) + ' more';
      }
      skMeta.textContent = 'Provides ' + item.providedSkills.length + ' skill(s): ' + preview;
      card.appendChild(skMeta);
    }

    if (item.repoUrl || item.subPath) {
      var meta = document.createElement('div');
      meta.className = 'agy-cat-meta';
      meta.textContent = item.repoUrl + (item.subPath ? ' (' + item.subPath + ')' : '');
      card.appendChild(meta);
    } else if (!item.isPlugin && item.isBuiltin) {
      var builtMeta = document.createElement('div');
      builtMeta.className = 'agy-cat-meta';
      builtMeta.textContent = 'Built-in Antigravity system skill';
      card.appendChild(builtMeta);
    }

    return card;
  }

  function render() {
    var bodyEl = modal.querySelector('.agy-cat-body');
    var prevScroll = bodyEl ? bodyEl.scrollTop : 0;

    var store = getCustomizationsStore();
    var synced = buildSyncedCatalogueState();
    var items;
    if (activeTab === 'installed') {
      items = synced.installedPlugins.concat(synced.installedSkills);
    } else if (activeTab === 'plugins') {
      items = synced.plugins;
    } else {
      items = synced.skills;
    }

    var categories = ['All'];
    var catMap = { All: true };
    if (activeTab === 'installed') {
      ['Plugins', 'Skills', 'Plugin Skills', 'Built-in'].forEach(function (c) {
        catMap[c] = true;
        categories.push(c);
      });
    } else {
      catMap.Installed = true;
      categories.push('Installed');
      if (activeTab === 'skills') {
        catMap['Plugin Skills'] = true;
        categories.push('Plugin Skills');
      }
      items.forEach(function (it) {
        if (it.category && !catMap[it.category]) {
          catMap[it.category] = true;
          categories.push(it.category);
        }
      });
    }
    if (!catMap[selectedCategory]) {
      selectedCategory = 'All';
    }

    var qLower = searchQuery.trim().toLowerCase();
    var filtered = items.filter(function (it) {
      if (selectedCategory === 'Installed' && !it.isInstalled) return false;
      else if (selectedCategory === 'Plugins' && !it.isPlugin) return false;
      else if (selectedCategory === 'Skills' && it.isPlugin) return false;
      else if (selectedCategory === 'Plugin Skills' && (it.isPlugin || !it.viaPlugin)) return false;
      else if (selectedCategory === 'Built-in' && !it.isBuiltin) return false;
      else if (selectedCategory !== 'All' && selectedCategory !== 'Installed' && selectedCategory !== 'Plugins' && selectedCategory !== 'Skills' && selectedCategory !== 'Plugin Skills' && selectedCategory !== 'Built-in' && it.category !== selectedCategory) {
        return false;
      }
      if (qLower) {
        var hay = ((it.displayName || '') + ' ' + it.name + ' ' + it.id + ' ' + (it.category || '') + ' ' + (it.viaPlugin || '') + ' ' + (it.description || '')).toLowerCase();
        if (hay.indexOf(qLower) === -1) return false;
      }
      return true;
    });

    shell.innerHTML = '';

    // Header
    var header = document.createElement('div');
    header.className = 'agy-cat-header';
    var titleWrap = document.createElement('div');
    titleWrap.style.minWidth = '0';
    titleWrap.style.flex = '1';
    var h2 = document.createElement('h2');
    h2.className = 'agy-cat-title';
    h2.textContent = 'Skills & Plugins Catalogue';
    var sub = document.createElement('div');
    sub.className = 'agy-cat-subtitle';
    sub.textContent = synced.hasLiveStore
      ? 'Synced with Customizations -> Installed (' + synced.counts.installedPlugins + ' plugins, ' + synced.counts.installedSkills + ' skills)'
      : 'Install community plugins, quality filters, and agent skills directly into ~/.gemini/config';
    titleWrap.appendChild(h2);
    titleWrap.appendChild(sub);

    header.appendChild(titleWrap);
    shell.appendChild(header);

    // Body
    var body = document.createElement('div');
    body.className = 'agy-cat-body';

    // Tabs
    var tabs = document.createElement('div');
    tabs.className = 'agy-cat-tabs';

    var tabInstalled = document.createElement('button');
    tabInstalled.type = 'button';
    tabInstalled.className = 'agy-cat-tab' + (activeTab === 'installed' ? ' active' : '');
    tabInstalled.textContent = 'Installed (' + synced.counts.totalInstalled + ')';
    tabInstalled.addEventListener('click', function () {
      activeTab = 'installed';
      selectedCategory = 'All';
      render();
    });

    var tabPlugins = document.createElement('button');
    tabPlugins.type = 'button';
    tabPlugins.className = 'agy-cat-tab' + (activeTab === 'plugins' ? ' active' : '');
    tabPlugins.textContent = 'Plugins (' + synced.plugins.length + ')';
    tabPlugins.addEventListener('click', function () {
      activeTab = 'plugins';
      selectedCategory = 'All';
      render();
    });

    var tabSkills = document.createElement('button');
    tabSkills.type = 'button';
    tabSkills.className = 'agy-cat-tab' + (activeTab === 'skills' ? ' active' : '');
    tabSkills.textContent = 'Skills (' + synced.skills.length + ')';
    tabSkills.addEventListener('click', function () {
      activeTab = 'skills';
      selectedCategory = 'All';
      render();
    });

    tabs.appendChild(tabInstalled);
    tabs.appendChild(tabPlugins);
    tabs.appendChild(tabSkills);
    body.appendChild(tabs);

    if (catalogueStatus.message) {
      var st = document.createElement('div');
      st.className = 'agy-cat-status ' + (catalogueStatus.type || 'info');
      st.textContent = catalogueStatus.message;
      body.appendChild(st);
    }

    // Search bar
    var searchRow = document.createElement('div');
    searchRow.className = 'agy-cat-row';
    var searchInput = document.createElement('input');
    searchInput.type = 'text';
    searchInput.className = 'agy-cat-input';
    searchInput.placeholder = 'Search ' + activeTab + ' by name, plugin, category, or description...';
    searchInput.value = searchQuery;
    searchInput.setAttribute('data-agy-cat-search', '1');
    searchInput.addEventListener('input', function (e) {
      searchQuery = e.target.value || '';
      render();
      var refocused = modal.querySelector('[data-agy-cat-search]');
      if (refocused) {
        refocused.focus();
        try { refocused.setSelectionRange(searchQuery.length, searchQuery.length); } catch (_) {}
      }
    });
    searchRow.appendChild(searchInput);
    body.appendChild(searchRow);

    if (activeTab !== 'installed') {
      // Custom GitHub URL install row
      var customRow = document.createElement('div');
      customRow.className = 'agy-cat-row';
      customRow.style.flexWrap = 'nowrap';
      var urlInput = document.createElement('input');
      urlInput.type = 'text';
      urlInput.className = 'agy-cat-input';
      urlInput.placeholder = 'GitHub repo URL...';
      urlInput.value = customRepoUrl;
      urlInput.addEventListener('input', function (e) {
        customRepoUrl = e.target.value || '';
      });
      var urlBtn = document.createElement('button');
      urlBtn.type = 'button';
      urlBtn.className = 'agy-cat-btn agy-cat-btn-primary';
      urlBtn.textContent = 'Install URL';
      urlBtn.addEventListener('click', function () {
        var check = validateCatalogueRepoUrl(customRepoUrl, '');
        if (!check.ok) {
          catalogueStatus = { type: 'err', message: check.error || 'Invalid repository URL.' };
          render();
          return;
        }
        var res = installCatalogueItemViaBridge({
          id: check.id,
          name: check.name,
          description: 'Custom ' + (activeTab === 'plugins' ? 'plugin' : 'skill') + ' from ' + check.url,
          category: 'Custom',
          isPlugin: activeTab === 'plugins',
          repoUrl: check.url,
          subPath: check.subPath
        });
        if (!res.ok) {
          catalogueStatus = { type: 'err', message: res.error || 'Failed starting installation' };
          render();
        } else {
          customRepoUrl = '';
          catalogueJobsInFlight[(activeTab === 'plugins' ? 'plugin:' : 'skill:') + check.id] = true;
          catalogueStatus = { type: 'info', message: 'Installing ' + check.name + '...' };
          render();
        }
      });
      customRow.appendChild(urlInput);
      customRow.appendChild(urlBtn);
      body.appendChild(customRow);
    }

    // Category filter chips
    var chips = document.createElement('div');
    chips.className = 'agy-cat-chips';
    categories.forEach(function (cat) {
      var chip = document.createElement('button');
      chip.type = 'button';
      chip.className = 'agy-cat-chip' + (selectedCategory === cat ? ' active' : '');
      chip.textContent = cat;
      chip.addEventListener('click', function () {
        selectedCategory = cat;
        render();
      });
      chips.appendChild(chip);
    });
    body.appendChild(chips);

    // Cards list
    var list = document.createElement('div');
    list.className = 'agy-cat-list';
    if (filtered.length === 0) {
      var empty = document.createElement('div');
      empty.className = 'agy-cat-desc';
      empty.style.padding = '16px 0';
      empty.style.textAlign = 'center';
      empty.textContent = activeTab === 'installed'
        ? 'No installed plugins or skills match your filter.'
        : 'No ' + activeTab + ' match your search.';
      list.appendChild(empty);
    } else if (activeTab === 'installed') {
      var instPlugins = filtered.filter(function (it) { return it.isPlugin; });
      var instSkills = filtered.filter(function (it) { return !it.isPlugin; });
      if (instPlugins.length > 0) {
        var pHdr = document.createElement('div');
        pHdr.className = 'agy-cat-section-label';
        pHdr.textContent = 'Plugins (' + instPlugins.length + ')';
        list.appendChild(pHdr);
        instPlugins.forEach(function (it) { list.appendChild(renderItemCard(it, store)); });
      }
      if (instSkills.length > 0) {
        var sHdr = document.createElement('div');
        sHdr.className = 'agy-cat-section-label';
        sHdr.textContent = 'Skills (' + instSkills.length + ')';
        list.appendChild(sHdr);
        instSkills.forEach(function (it) { list.appendChild(renderItemCard(it, store)); });
      }
    } else {
      filtered.forEach(function (item) {
        list.appendChild(renderItemCard(item, store));
      });
    }
    body.appendChild(list);
    shell.appendChild(body);
    if (prevScroll > 0) {
      body.scrollTop = prevScroll;
    }

    // Footer
    var footer = document.createElement('div');
    footer.className = 'agy-cat-footer';

    var countHint = document.createElement('div');
    countHint.className = 'agy-cat-subtitle';
    countHint.textContent = 'Synced: ' + synced.counts.installedPlugins + ' plugin(s), ' + synced.counts.installedSkills + ' skill(s)';

    var footerBtns = document.createElement('div');
    footerBtns.className = 'agy-cat-row';

    if (store && typeof store.navigateToInstalled === 'function') {
      var openInstBtn = document.createElement('button');
      openInstBtn.type = 'button';
      openInstBtn.className = 'agy-cat-btn';
      openInstBtn.textContent = 'Open Installed Tab';
      openInstBtn.addEventListener('click', function () {
        closeCatalogueModal();
        store.navigateToInstalled();
      });
      footerBtns.appendChild(openInstBtn);
    }

    if (catalogueChangesMade) {
      var reloadBtn = document.createElement('button');
      reloadBtn.type = 'button';
      reloadBtn.className = 'agy-cat-btn agy-cat-btn-primary';
      reloadBtn.textContent = 'Reload Core';
      reloadBtn.addEventListener('click', function () {
        if (restartCoreViaBridge()) {
          catalogueChangesMade = false;
          catalogueStatus = { type: 'ok', message: 'Core Engine restarting to index updated skills & plugins...' };
          render();
        }
      });
      footerBtns.appendChild(reloadBtn);
    }

    footer.appendChild(countHint);
    footer.appendChild(footerBtns);
    shell.appendChild(footer);
  }

  activeCatalogueRender = render;
  document.body.appendChild(backdrop);
  render();
}
