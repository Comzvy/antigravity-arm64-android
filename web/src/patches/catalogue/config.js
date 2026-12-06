/**
 * patches/catalogue/config.js - Catalogue metadata (10 plugins, 23 skills) & bridge I/O.
 *
 * First fragment of patches/catalogue.js: owns the guard and shared scope.
 */
'use strict';

if (window.__APP_CONFIG__ && window.__APP_CONFIG__.isRemoteControl) {
  return;
}
if (window.__agCatalogue && window.__agCatalogue.__installed) {
  return;
}

var CATALOGUE_PLUGINS = [
  {
    id: 'rtk',
    name: 'rtk',
    category: 'Optimization',
    isPlugin: true,
    repoUrl: 'https://github.com/rtk-ai/rtk.git',
    subPath: '',
    description: 'Runtime Tool Kit: condensates command output, saving context window tokens on terminal operations.'
  },
  {
    id: 'antislop',
    name: 'antislop',
    category: 'Quality & Filter',
    isPlugin: true,
    repoUrl: 'https://github.com/miqdadbadjuber/anti-slop.git',
    subPath: '',
    description: 'Global anti-slop enforcement plugin applying core quality filters across all agents and models.'
  },
  {
    id: 'superpowers',
    name: 'superpowers',
    category: 'Developer Tools',
    isPlugin: true,
    repoUrl: 'https://github.com/obra/superpowers.git',
    subPath: '',
    description: 'Superpowers developer framework: TDD, systematic debugging, plan-driven execution, and parallel subagents.'
  },
  {
    id: 'impeccable',
    name: 'impeccable',
    category: 'UI & Visual',
    isPlugin: true,
    repoUrl: 'https://github.com/pbakaus/impeccable.git',
    subPath: '',
    description: 'Design engineering plugin enforcing rigorous frontend craft, typography scale, and layout hygiene.'
  },
  {
    id: 'context-mode',
    name: 'context-mode',
    category: 'Optimization',
    isPlugin: true,
    repoUrl: 'https://github.com/mksglu/context-mode.git',
    subPath: '',
    description: 'Local sandbox plugin keeping tool output out of context window using SQLite FTS5 search (99% fewer bytes).'
  },
  {
    id: 'agents-suite',
    name: 'agents-suite',
    category: 'Developer Tools',
    isPlugin: true,
    repoUrl: 'https://github.com/wshobson/agents.git',
    subPath: '',
    description: 'Curated multi-agent behaviors, commands, and validation suite adapted specifically for Antigravity CLI.'
  },
  {
    id: 'planning-with-files',
    name: 'planning-with-files',
    category: 'Productivity',
    isPlugin: true,
    repoUrl: 'https://github.com/OthmanAdi/planning-with-files.git',
    subPath: '',
    description: 'Persistent file-based planning preventing context rot and compaction loss in long coding sessions.'
  },
  {
    id: 'sepia',
    name: 'sepia',
    category: 'Quality & Filter',
    isPlugin: true,
    repoUrl: 'https://github.com/Nanako0129/sepia.git',
    subPath: '',
    description: 'De-AI narrative and prose quality repair plugin with native architecture repair for Antigravity.'
  },
  {
    id: 'gemini-agent-skills',
    name: 'gemini-agent-skills',
    category: 'Developer Tools',
    isPlugin: true,
    repoUrl: 'https://github.com/saeed-vayghan/gemini-agent-skills.git',
    subPath: '',
    description: 'Curated multi-agent tools and skills library designed for Google Gemini agents.'
  },
  {
    id: 'antigravity-skills-manager',
    name: 'antigravity-skills-manager',
    category: 'System',
    isPlugin: true,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: '',
    description: 'Manager and updater for 300+ Antigravity community agent skills.'
  }
];

var CATALOGUE_SKILLS = [
  {
    id: 'antislop',
    name: 'antislop',
    category: 'Quality & Filter',
    isPlugin: false,
    repoUrl: 'https://github.com/miqdadbadjuber/anti-slop.git',
    subPath: 'skills/antislop',
    description: 'Core quality filter that stops generic AI slop across UI, copywriting, and code generation.'
  },
  {
    id: 'antislop-ui',
    name: 'antislop-ui',
    category: 'UI & Visual',
    isPlugin: false,
    repoUrl: 'https://github.com/miqdadbadjuber/anti-slop.git',
    subPath: 'skills/antislop-ui',
    description: 'Visual design standards: prevents default AI gradients, excessive glassmorphism, and unbranded interfaces.'
  },
  {
    id: 'antislop-copywriting',
    name: 'antislop-copywriting',
    category: 'Copywriting',
    isPlugin: false,
    repoUrl: 'https://github.com/miqdadbadjuber/anti-slop.git',
    subPath: 'skills/antislop-copywriting',
    description: 'Natural copy and human tone: eliminates robotic phrasing, generic marketing jargon, and AI clichés.'
  },
  {
    id: 'antislop-human',
    name: 'antislop-human',
    category: 'Accessibility',
    isPlugin: false,
    repoUrl: 'https://github.com/miqdadbadjuber/anti-slop.git',
    subPath: 'skills/antislop-human',
    description: 'Accessibility and ergonomics: contrast checks, tap targets, focus states, and keyboard navigation.'
  },
  {
    id: 'antislop-layoutmobile',
    name: 'antislop-layoutmobile',
    category: 'UI & Visual',
    isPlugin: false,
    repoUrl: 'https://github.com/miqdadbadjuber/anti-slop.git',
    subPath: 'skills/antislop-layoutmobile',
    description: 'Mobile and responsive layout constraints: screen reflow, bottom sheets, and responsive grids.'
  },
  {
    id: 'antislop-code',
    name: 'antislop-code',
    category: 'Development',
    isPlugin: false,
    repoUrl: 'https://github.com/miqdadbadjuber/anti-slop.git',
    subPath: 'skills/antislop-code',
    description: 'Code comment hygiene: removes obvious restatements, keeps high-value architectural comments.'
  },
  {
    id: 'antigravity-guide',
    name: 'antigravity-guide',
    category: 'System Guide',
    isPlugin: false,
    repoUrl: '',
    subPath: '',
    description: 'Comprehensive guide and sitemap for Google Antigravity, AGY CLI, and runtime architecture.'
  },
  {
    id: 'agy-customizations',
    name: 'agy-customizations',
    category: 'System Guide',
    isPlugin: false,
    repoUrl: '',
    subPath: '',
    description: 'Complete guide for authoring custom skills, rules, hooks, and MCP servers in Antigravity.'
  },
  {
    id: 'generative_ui',
    name: 'generative_ui',
    category: 'UI & Visual',
    isPlugin: false,
    repoUrl: '',
    subPath: '',
    description: 'Interactive inline HTML widgets, diagrams, controls, and rich visual components.'
  },
  {
    id: 'api-design-principles',
    name: 'api-design-principles',
    category: 'Architecture',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/api-design-principles',
    description: 'RESTful and RPC API design standards, OpenAPI specs, URL schema conventions, and error handling protocols.'
  },
  {
    id: 'architect-review',
    name: 'architect-review',
    category: 'Architecture',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/architect-review',
    description: 'System architecture review, component decoupling, scalability bottlenecks, and architectural decision records.'
  },
  {
    id: 'async-python-patterns',
    name: 'async-python-patterns',
    category: 'Development',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/async-python-patterns',
    description: 'AsyncIO concurrency patterns, task pools, event loops, non-blocking I/O, and race condition prevention.'
  },
  {
    id: 'fastapi-pro',
    name: 'fastapi-pro',
    category: 'Development',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/fastapi-pro',
    description: 'FastAPI best practices, dependency injection, Pydantic v2 schemas, async routing, and OAuth2 integration.'
  },
  {
    id: 'git-advanced-workflows',
    name: 'git-advanced-workflows',
    category: 'Development',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/git-advanced-workflows',
    description: 'Interactive git rebasing, submodules, bisect debugging, patch workflows, and branch lifecycle management.'
  },
  {
    id: 'code-review-excellence',
    name: 'code-review-excellence',
    category: 'Quality & Filter',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/code-review-excellence',
    description: 'Automated rigorous code reviews, identifying logical flaws, memory leaks, and anti-patterns.'
  },
  {
    id: 'backend-security-coder',
    name: 'backend-security-coder',
    category: 'Security',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/backend-security-coder',
    description: 'Backend security hardening, SQL injection prevention, cryptographically secure tokens, and sanitization.'
  },
  {
    id: 'database-architect',
    name: 'database-architect',
    category: 'Data',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/database-architect',
    description: 'Relational database schema modeling, indexing strategy, foreign key constraints, and query plan optimization.'
  },
  {
    id: 'database-migration',
    name: 'database-migration',
    category: 'Data',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/database-migration',
    description: 'Zero-downtime database schema migrations, rollback strategies, and data integrity validation.'
  },
  {
    id: 'performance-engineer',
    name: 'performance-engineer',
    category: 'Performance',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/performance-engineer',
    description: 'High-performance profiling, memory profiling, CPU bottleneck analysis, and caching architectures.'
  },
  {
    id: 'e2e-testing-patterns',
    name: 'e2e-testing-patterns',
    category: 'Testing',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: 'skills/e2e-testing-patterns',
    description: 'End-to-end testing frameworks, hermetic test environments, mock servers, and automated assertions.'
  },
  {
    id: 'superpowers',
    name: 'superpowers',
    category: 'Engineering',
    isPlugin: false,
    repoUrl: 'https://github.com/obra/superpowers.git',
    subPath: '',
    description: 'Complete vault of 15 core engineering skills: TDD, systematic debugging, code reviews, plans, and parallel subagents.'
  },
  {
    id: 'impeccable',
    name: 'impeccable',
    category: 'UI & Visual',
    isPlugin: false,
    repoUrl: 'https://github.com/pbakaus/impeccable.git',
    subPath: '.gemini/skills/impeccable',
    description: 'World-class frontend craft, design systems, visual hierarchy, typography, and responsive micro-interactions.'
  },
  {
    id: 'antigravity-skills-manager',
    name: 'antigravity-skills-manager',
    category: 'Developer Tools',
    isPlugin: false,
    repoUrl: 'https://github.com/rmyndharis/antigravity-skills.git',
    subPath: '',
    description: 'Complete vault containing 300+ Antigravity community agent skills.'
  }
];

function getCatalogueBridgeToken() {
  return window.__AG_NATIVE_BRIDGE_TOKEN__ || '';
}

function listInstalledFromBridge() {
  try {
    if (window.Android && typeof window.Android.listInstalledCatalogue === 'function') {
      var raw = window.Android.listInstalledCatalogue(getCatalogueBridgeToken());
      var parsed = JSON.parse(raw || '{}');
      if (parsed && parsed.ok) {
        return {
          plugins: Array.isArray(parsed.plugins) ? parsed.plugins : [],
          skills: Array.isArray(parsed.skills) ? parsed.skills : [],
          builtinSkills: Array.isArray(parsed.builtinSkills) ? parsed.builtinSkills : [],
          pluginDetails: Array.isArray(parsed.pluginDetails) ? parsed.pluginDetails : [],
          skillDetails: Array.isArray(parsed.skillDetails) ? parsed.skillDetails : []
        };
      }
    }
  } catch (e) {
    console.warn('[AGY Catalogue] listInstalledCatalogue error:', e);
  }
  return { plugins: [], skills: [], builtinSkills: [], pluginDetails: [], skillDetails: [] };
}

function getCustomizationsStore() {
  return window.__agCustomizationsStore || null;
}

function syncCustomizationsStore() {
  try {
    window.dispatchEvent(new CustomEvent('agy:catalogue-updated'));
  } catch (_) {}
  var store = getCustomizationsStore();
  if (store && typeof store.refresh === 'function') {
    try { store.refresh(); } catch (_) {}
    setTimeout(function () {
      var latest = getCustomizationsStore();
      if (latest && typeof latest.refresh === 'function') {
        try { latest.refresh(); } catch (_) {}
      }
    }, 450);
  }
}

function normalizeCatalogueId(raw) {
  return String(raw || '').trim().toLowerCase();
}

function extractDirFromPath(pathStr, segment) {
  var s = String(pathStr || '').replace(/\\/g, '/');
  var idx = s.lastIndexOf(segment);
  if (idx === -1) return '';
  var rest = s.slice(idx + segment.length);
  return rest.split('/')[0] || '';
}

function buildSyncedCatalogueState() {
  var disk = listInstalledFromBridge();
  var store = getCustomizationsStore();
  var liveState = (store && typeof store.getState === 'function') ? (store.getState() || {}) : {};
  var livePlugins = Array.isArray(liveState.installedPlugins) ? liveState.installedPlugins : [];
  var liveSkills = Array.isArray(liveState.installedSkills) ? liveState.installedSkills : [];
  var processingIds = liveState.processingIds;

  var diskPluginMap = {};
  disk.plugins.forEach(function (id) {
    diskPluginMap[normalizeCatalogueId(id)] = id;
  });

  var diskPluginDetailsMap = {};
  disk.pluginDetails.forEach(function (d) {
    if (!d || !d.id) return;
    diskPluginDetailsMap[normalizeCatalogueId(d.id)] = d;
    if (d.name) diskPluginDetailsMap[normalizeCatalogueId(d.name)] = d;
  });

  var livePluginMap = {};
  livePlugins.forEach(function (p) {
    if (!p) return;
    var pid = (store && typeof store.getPluginId === 'function') ? store.getPluginId(p) : extractDirFromPath(p.path, '/plugins/');
    if (pid) livePluginMap[normalizeCatalogueId(pid)] = p;
    if (p.name) livePluginMap[normalizeCatalogueId(p.name)] = p;
    if (p.installedFrom && p.installedFrom.id) {
      livePluginMap[normalizeCatalogueId(p.installedFrom.id)] = p;
    }
  });

  var skillsByPlugin = {};
  function addPluginSkill(pluginKey, skillName) {
    var k = normalizeCatalogueId(pluginKey);
    var sn = String(skillName || '').trim();
    if (!k || !sn) return;
    if (!skillsByPlugin[k]) skillsByPlugin[k] = [];
    var snNorm = normalizeCatalogueId(sn);
    for (var i = 0; i < skillsByPlugin[k].length; i++) {
      if (normalizeCatalogueId(skillsByPlugin[k][i]) === snNorm) return;
    }
    skillsByPlugin[k].push(sn);
  }

  disk.pluginDetails.forEach(function (d) {
    if (!d || !Array.isArray(d.skills)) return;
    d.skills.forEach(function (sn) {
      addPluginSkill(d.id, sn);
      if (d.name) addPluginSkill(d.name, sn);
    });
  });

  liveSkills.forEach(function (s) {
    if (s && s.pluginName) {
      var sid = extractDirFromPath(s.path, '/skills/') || s.name;
      addPluginSkill(s.pluginName, sid);
    }
  });

  var mergedPlugins = [];
  var seenPlugins = {};

  function resolvePluginEntry(base, isCurated) {
    var normId = normalizeCatalogueId(base.id);
    var normName = normalizeCatalogueId(base.name);
    var detail = diskPluginDetailsMap[normId] || diskPluginDetailsMap[normName] || null;
    var live = livePluginMap[normId] || livePluginMap[normName] || (detail && livePluginMap[normalizeCatalogueId(detail.id)]) || null;
    var livePid = live ? ((store && typeof store.getPluginId === 'function') ? store.getPluginId(live) : extractDirFromPath(live.path, '/plugins/')) : '';
    var diskId = diskPluginMap[normId] || (detail && detail.id) || '';
    var effectiveId = diskId || livePid || base.id;
    var effectiveNorm = normalizeCatalogueId(effectiveId);

    if (seenPlugins[effectiveNorm] || seenPlugins[normId]) return null;
    seenPlugins[effectiveNorm] = true;
    seenPlugins[normId] = true;
    if (live && live.name) seenPlugins[normalizeCatalogueId(live.name)] = true;

    var isDiskInstalled = Boolean(diskId);
    var isLiveInstalled = Boolean(live);
    var isInstalled = isDiskInstalled || isLiveInstalled;
    var isBuiltin = Boolean(live && live.isBuiltin);
    var disabled = Boolean(live && live.disabled);
    var forceDisabled = Boolean(live && live.forceDisabled);
    var provided = (skillsByPlugin[effectiveNorm] || skillsByPlugin[normId] || (live && live.name ? skillsByPlugin[normalizeCatalogueId(live.name)] : null) || []).slice();

    return {
      id: effectiveId,
      pluginId: livePid || diskId || base.id,
      name: base.name || (detail && (detail.displayName || detail.name)) || (live && (live.displayName || live.name)) || effectiveId,
      displayName: (live && live.displayName) || (detail && detail.displayName) || base.name || effectiveId,
      category: base.category || (isBuiltin ? 'Built-in' : 'Installed'),
      isPlugin: true,
      repoUrl: base.repoUrl || '',
      subPath: base.subPath || '',
      description: base.description || (live && live.description) || (detail && detail.description) || '',
      isInCatalogue: isCurated,
      isInstalled: isInstalled,
      isBuiltin: isBuiltin,
      disabled: disabled,
      forceDisabled: forceDisabled,
      livePlugin: live,
      providedSkills: provided
    };
  }

  CATALOGUE_PLUGINS.forEach(function (item) {
    var entry = resolvePluginEntry(item, true);
    if (entry) mergedPlugins.push(entry);
  });

  livePlugins.forEach(function (p) {
    if (!p) return;
    var pid = (store && typeof store.getPluginId === 'function') ? store.getPluginId(p) : extractDirFromPath(p.path, '/plugins/');
    var id = pid || p.name;
    if (!id) return;
    var entry = resolvePluginEntry({
      id: id,
      name: p.displayName || p.name || id,
      description: p.description || '',
      category: p.isBuiltin ? 'Built-in' : 'Installed'
    }, false);
    if (entry) mergedPlugins.push(entry);
  });

  disk.plugins.forEach(function (id) {
    var d = diskPluginDetailsMap[normalizeCatalogueId(id)];
    var entry = resolvePluginEntry({
      id: id,
      name: (d && (d.displayName || d.name)) || id,
      description: (d && d.description) || '',
      category: 'Installed'
    }, false);
    if (entry) mergedPlugins.push(entry);
  });

  var diskSkillSet = {};
  disk.skills.forEach(function (id) { diskSkillSet[normalizeCatalogueId(id)] = id; });
  var builtinSkillSet = {};
  disk.builtinSkills.forEach(function (id) { builtinSkillSet[normalizeCatalogueId(id)] = id; });

  var diskSkillDetailsMap = {};
  disk.skillDetails.forEach(function (d) {
    if (!d || !d.id) return;
    diskSkillDetailsMap[normalizeCatalogueId(d.id)] = d;
  });

  var liveSkillByKey = {};
  var livePluginSkillMap = {};
  liveSkills.forEach(function (s) {
    if (!s) return;
    var dirId = extractDirFromPath(s.path, '/skills/');
    var key = normalizeCatalogueId(dirId || s.name);
    if (!key) return;
    if (s.pluginName) {
      if (!livePluginSkillMap[key]) livePluginSkillMap[key] = s;
    } else {
      if (!liveSkillByKey[key]) liveSkillByKey[key] = s;
    }
  });

  // Map every skill folder/name exposed by an installed plugin
  var pluginProviderBySkill = {};
  mergedPlugins.forEach(function (pl) {
    if (!pl.isInstalled || pl.disabled) return;
    var pLabel = pl.displayName || pl.name || pl.id;
    (pl.providedSkills || []).forEach(function (skName) {
      var k = normalizeCatalogueId(skName);
      if (k && !pluginProviderBySkill[k]) {
        pluginProviderBySkill[k] = { pluginName: pLabel, pluginId: pl.pluginId };
      }
    });
    // Also map plugin-named skills (e.g. impeccable, superpowers, antislop)
    var pNorm = normalizeCatalogueId(pl.id);
    if (pNorm && !pluginProviderBySkill[pNorm]) {
      pluginProviderBySkill[pNorm] = { pluginName: pLabel, pluginId: pl.pluginId };
    }
  });

  var mergedSkills = [];
  var seenSkills = {};

  function resolveSkillEntry(base, isCurated) {
    var normId = normalizeCatalogueId(base.id);
    var normName = normalizeCatalogueId(base.name);
    var diskId = diskSkillSet[normId] || diskSkillSet[normName] || '';
    var builtinId = builtinSkillSet[normId] || builtinSkillSet[normName] || '';
    var liveStandalone = liveSkillByKey[normId] || liveSkillByKey[normName] || null;
    var liveFromPlugin = livePluginSkillMap[normId] || livePluginSkillMap[normName] || null;
    var provider = pluginProviderBySkill[normId] || pluginProviderBySkill[normName] || null;
    var detail = diskSkillDetailsMap[normId] || diskSkillDetailsMap[normName] || null;

    var effectiveId = diskId || builtinId || base.id;
    var effectiveNorm = normalizeCatalogueId(effectiveId);
    if (seenSkills[effectiveNorm] || seenSkills[normId]) return null;
    seenSkills[effectiveNorm] = true;
    seenSkills[normId] = true;

    var isStandalone = Boolean(diskId || liveStandalone);
    var isBuiltin = Boolean(builtinId || (!isStandalone && !base.repoUrl && !liveFromPlugin && !provider && isCurated));
    var viaPlugin = (liveFromPlugin && liveFromPlugin.pluginName) || (provider && provider.pluginName) || '';
    var viaPluginId = (provider && provider.pluginId) || '';
    var isInstalled = isStandalone || isBuiltin || Boolean(viaPlugin);
    var liveSkill = liveStandalone || liveFromPlugin || null;
    var liveSkillId = liveStandalone ? ((store && typeof store.getSkillId === 'function') ? store.getSkillId(liveStandalone) : (diskId || effectiveId)) : '';

    return {
      id: effectiveId,
      name: base.name || (liveSkill && liveSkill.name) || (detail && detail.name) || effectiveId,
      category: base.category || (isBuiltin ? 'Built-in' : (viaPlugin ? 'Plugin Skill' : 'Custom')),
      isPlugin: false,
      repoUrl: base.repoUrl || '',
      subPath: base.subPath || '',
      description: base.description || (liveSkill && liveSkill.description) || (detail && detail.description) || '',
      isInCatalogue: isCurated,
      isInstalled: isInstalled,
      isStandalone: isStandalone,
      isBuiltin: isBuiltin,
      viaPlugin: viaPlugin,
      viaPluginId: viaPluginId,
      liveSkill: liveSkill,
      liveSkillId: liveSkillId
    };
  }

  CATALOGUE_SKILLS.forEach(function (item) {
    var entry = resolveSkillEntry(item, true);
    if (entry) mergedSkills.push(entry);
  });

  liveSkills.forEach(function (s) {
    if (!s) return;
    var dirId = extractDirFromPath(s.path, '/skills/');
    var id = dirId || s.name;
    if (!id) return;
    var entry = resolveSkillEntry({
      id: id,
      name: s.name || id,
      description: s.description || '',
      category: s.pluginName ? 'Plugin Skill' : 'Custom'
    }, false);
    if (entry) mergedSkills.push(entry);
  });

  disk.skills.forEach(function (id) {
    var d = diskSkillDetailsMap[normalizeCatalogueId(id)];
    var entry = resolveSkillEntry({
      id: id,
      name: (d && d.name) || id,
      description: (d && d.description) || '',
      category: 'Custom'
    }, false);
    if (entry) mergedSkills.push(entry);
  });

  disk.builtinSkills.forEach(function (id) {
    var d = diskSkillDetailsMap[normalizeCatalogueId(id)];
    var entry = resolveSkillEntry({
      id: id,
      name: (d && d.name) || id,
      description: (d && d.description) || '',
      category: 'Built-in'
    }, false);
    if (entry) mergedSkills.push(entry);
  });

  var installedPlugins = mergedPlugins.filter(function (p) { return p.isInstalled; });
  var installedSkills = mergedSkills.filter(function (s) { return s.isInstalled; });

  return {
    plugins: mergedPlugins,
    skills: mergedSkills,
    installedPlugins: installedPlugins,
    installedSkills: installedSkills,
    processingIds: processingIds,
    hasLiveStore: Boolean(store),
    counts: {
      installedPlugins: installedPlugins.length,
      installedSkills: installedSkills.length,
      totalInstalled: installedPlugins.length + installedSkills.length
    }
  };
}

function installCatalogueItemViaBridge(item) {
  try {
    if (!item || typeof item !== 'object') {
      return { ok: false, error: 'Invalid catalogue item.' };
    }
    var itemId = String(item.id || '').trim();
    if (!itemId || itemId === '.' || itemId === '..' || itemId.indexOf('..') !== -1
        || /[\u0000-\u001f\u007f/\\]/.test(itemId) || !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/.test(itemId)) {
      return { ok: false, error: 'Invalid catalogue item identifier.' };
    }
    if (item.repoUrl) {
      var check = validateCatalogueRepoUrl(String(item.repoUrl), item.subPath || '');
      if (!check.ok) {
        return { ok: false, error: check.error || 'Invalid catalogue repository URL.' };
      }
    } else if (item.subPath) {
      var subCheck = validateCatalogueSubPath(item.subPath);
      if (!subCheck.ok) {
        return { ok: false, error: subCheck.error || 'Invalid catalogue subpath.' };
      }
    }
    if (window.Android && typeof window.Android.installCatalogueItem === 'function') {
      var raw = window.Android.installCatalogueItem(getCatalogueBridgeToken(), JSON.stringify(item));
      return JSON.parse(raw || '{}');
    }
    return { ok: false, error: 'Android Catalogue bridge is unavailable' };
  } catch (e) {
    return { ok: false, error: String(e && e.message ? e.message : e) };
  }
}

function uninstallCatalogueItemViaBridge(id, isPlugin) {
  try {
    if (window.Android && typeof window.Android.uninstallCatalogueItem === 'function') {
      var raw = window.Android.uninstallCatalogueItem(getCatalogueBridgeToken(), String(id || ''), Boolean(isPlugin));
      return JSON.parse(raw || '{}');
    }
    return { ok: false, error: 'Android Catalogue bridge is unavailable' };
  } catch (e) {
    return { ok: false, error: String(e && e.message ? e.message : e) };
  }
}

function restartCoreViaBridge() {
  try {
    if (window.Android && typeof window.Android.restartCoreForCatalogue === 'function') {
      return Boolean(window.Android.restartCoreForCatalogue(getCatalogueBridgeToken()));
    }
  } catch (_) {}
  return false;
}
