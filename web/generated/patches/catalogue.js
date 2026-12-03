(function(){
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

/**
 * patches/catalogue/styles.js - Native Antigravity token-matched CSS
 * for the Skills & Plugins Catalogue UI.
 */

var CATALOGUE_STYLE_ID = 'agy-catalogue-styles';

function ensureCatalogueStyles() {
  if (document.getElementById(CATALOGUE_STYLE_ID)) return;
  var style = document.createElement('style');
  style.id = CATALOGUE_STYLE_ID;
  style.textContent = [
    '.agy-cat-backdrop {',
    '  position: fixed; inset: 0; z-index: 99999;',
    '  background: rgba(0, 0, 0, 0.56);',
    '  backdrop-filter: blur(4px); -webkit-backdrop-filter: blur(4px);',
    '  display: flex; align-items: center; justify-content: center;',
    '  padding: 12px; box-sizing: border-box;',
    '}',
    '.agy-cat-modal {',
    '  width: 100%; max-width: 660px; max-height: min(calc(var(--agy-vvh, 100vh) - 20px), 760px);',
    '  background: var(--background, #101010); color: var(--foreground, #cccccc);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.25)));',
    '  border-radius: var(--radius-xl, 12px); box-shadow: 0 18px 44px rgba(0, 0, 0, 0.42);',
    '  display: flex; flex-direction: column; overflow: hidden; font-family: inherit;',
    '}',
    '.agy-cat-shell {',
    '  display: flex; flex-direction: column; flex: 1; min-height: 0; overflow: hidden;',
    '}',
    '@media (max-width: 640px) {',
    '  .agy-cat-backdrop { align-items: flex-end; padding: 0; }',
    '  .agy-cat-modal {',
    '    max-width: 100%; max-height: calc(var(--agy-vvh, 100vh) - 10px);',
    '    border-radius: var(--radius-2xl, 16px) var(--radius-2xl, 16px) 0 0; border-bottom: none;',
    '  }',
    '}',
    '.agy-cat-header {',
    '  padding: 10px 14px; border-bottom: 1px solid var(--border, rgba(128,128,128,0.18));',
    '  display: flex; align-items: center; justify-content: space-between; gap: 10px;',
    '}',
    '.agy-cat-title { font-size: var(--text-base, 14px); font-weight: 600; line-height: 1.3; margin: 0; }',
    '.agy-cat-subtitle { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); margin-top: 2px; line-height: 1.35; }',
    '.agy-cat-body {',
    '  padding: 12px 14px; overflow-y: auto; -webkit-overflow-scrolling: touch;',
    '  flex: 1; display: flex; flex-direction: column; gap: 10px;',
    '}',
    '.agy-cat-footer {',
    '  padding: 10px 14px calc(10px + env(safe-area-inset-bottom, 0px)) 14px;',
    '  border-top: 1px solid var(--border, rgba(128,128,128,0.18));',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '}',
    '.agy-cat-tabs {',
    '  display: grid; grid-template-columns: repeat(3, 1fr); gap: 4px;',
    '  background: var(--secondary, rgba(128,128,128,0.12)); padding: 3px;',
    '  border-radius: var(--radius-lg, 10px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '}',
    '.agy-cat-tab {',
    '  border: 1px solid transparent; background: transparent;',
    '  color: var(--muted-foreground, #8e8e93); font-family: inherit;',
    '  height: 30px; padding: 0 8px; border-radius: var(--radius-md, 7px);',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.25;',
    '  cursor: pointer; transition: all 0.14s ease; text-align: center;',
    '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; min-width: 0;',
    '}',
    '.agy-cat-tab.active {',
    '  background: var(--primary, #007acc); color: var(--primary-foreground, #ffffff);',
    '}',
    '.agy-cat-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; min-width: 0; }',
    '.agy-cat-input {',
    '  flex: 1; min-width: 0; width: 100%; height: 32px; padding: 0 9px; box-sizing: border-box;',
    '  border-radius: var(--radius-md, 7px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--card, transparent); color: var(--foreground, inherit);',
    '  font-size: var(--text-sm, 12px); font-family: inherit; outline: none;',
    '}',
    '.agy-cat-input:focus { border-color: var(--primary, #007acc); }',
    '.agy-cat-chips { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }',
    '.agy-cat-chip {',
    '  font-size: var(--text-xs, 11px); padding: 3px 9px; border-radius: 999px; font-weight: 600;',
    '  cursor: pointer; border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.24)));',
    '  background: var(--secondary, rgba(128,128,128,0.08)); color: var(--foreground, inherit);',
    '  font-family: inherit; transition: all 0.14s ease;',
    '}',
    '.agy-cat-chip.active {',
    '  border-color: var(--primary, #007acc);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 14%, transparent);',
    '  color: var(--primary, #007acc);',
    '}',
    '.agy-cat-list { display: flex; flex-direction: column; gap: 7px; }',
    '.agy-cat-card {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  border-radius: var(--radius-lg, 9px); padding: 10px 11px;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '  display: flex; flex-direction: column; gap: 6px; box-sizing: border-box;',
    '}',
    '.agy-cat-card-top {',
    '  display: flex; align-items: flex-start; justify-content: space-between;',
    '  gap: 8px; flex-wrap: wrap; min-width: 0;',
    '}',
    '.agy-cat-name-row { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; min-width: 0; }',
    '.agy-cat-name { font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.3; word-break: break-word; }',
    '.agy-cat-pill {',
    '  font-size: var(--text-xs, 10px); padding: 2px 6px; border-radius: 999px; font-weight: 600;',
    '  border: 1px solid var(--border, rgba(128,128,128,0.26)); color: var(--muted-foreground, #8e8e93);',
    '  white-space: nowrap;',
    '}',
    '.agy-cat-pill.installed {',
    '  border-color: color-mix(in srgb, var(--success, #22c55e) 40%, transparent);',
    '  background: color-mix(in srgb, var(--success, #22c55e) 14%, transparent);',
    '  color: var(--success, #22c55e);',
    '}',
    '.agy-cat-pill.disabled {',
    '  border-color: color-mix(in srgb, var(--warning, #f59e0b) 40%, transparent);',
    '  background: color-mix(in srgb, var(--warning, #f59e0b) 14%, transparent);',
    '  color: var(--warning, #f59e0b);',
    '}',
    '.agy-cat-pill.plugin-link {',
    '  border-color: color-mix(in srgb, var(--primary, #007acc) 38%, transparent);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 12%, transparent);',
    '  color: var(--primary, #007acc);',
    '  cursor: pointer;',
    '}',
    '.agy-cat-section-label {',
    '  font-size: var(--text-xs, 11px); font-weight: 700; text-transform: uppercase;',
    '  letter-spacing: 0.04em; color: var(--muted-foreground, #8e8e93);',
    '  margin-top: 4px; padding: 0 2px;',
    '}',
    '.agy-cat-desc { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); line-height: 1.4; }',
    '.agy-cat-meta { font-size: var(--text-xs, 10.5px); color: var(--muted-foreground, #8e8e93); font-family: var(--font-mono, monospace); word-break: break-all; }',
    '.agy-cat-btn {',
    '  height: 30px; padding: 0 10px; border-radius: var(--radius-md, 7px);',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.25;',
    '  font-family: inherit; cursor: pointer; box-sizing: border-box; flex-shrink: 0;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--secondary, rgba(128,128,128,0.12)); color: var(--foreground, inherit); white-space: nowrap;',
    '}',
    '.agy-cat-btn:disabled { opacity: 0.5; cursor: not-allowed; }',
    '.agy-cat-btn-primary {',
    '  background: var(--primary, #007acc); color: var(--primary-foreground, #ffffff);',
    '  border-color: var(--primary, #007acc);',
    '}',
    '.agy-cat-btn-danger {',
    '  border-color: color-mix(in srgb, var(--error, #ef4444) 38%, transparent);',
    '  color: var(--error, #ef4444);',
    '  background: color-mix(in srgb, var(--error, #ef4444) 12%, transparent);',
    '}',
    '.agy-cat-status { font-size: var(--text-xs, 11px); padding: 8px 10px; border-radius: var(--radius-md, 7px); line-height: 1.4; }',
    '.agy-cat-status.ok { background: color-mix(in srgb, var(--success, #22c55e) 14%, transparent); color: var(--success, #22c55e); border: 1px solid color-mix(in srgb, var(--success, #22c55e) 35%, transparent); }',
    '.agy-cat-status.err { background: color-mix(in srgb, var(--error, #ef4444) 14%, transparent); color: var(--error, #ef4444); border: 1px solid color-mix(in srgb, var(--error, #ef4444) 35%, transparent); }',
    '.agy-cat-status.info { background: color-mix(in srgb, var(--primary, #007acc) 12%, transparent); color: var(--primary, #007acc); border: 1px solid color-mix(in srgb, var(--primary, #007acc) 32%, transparent); }',
    '.agy-cat-inline-card {',
    '  width: 100%; box-sizing: border-box;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  border-radius: var(--radius-lg, 10px); padding: 12px 14px;',
    '  background: var(--card, rgba(128,128,128,0.06));',
    '  display: flex; flex-direction: column; gap: 8px;',
    '}',
    '.agy-cat-inline-actions {',
    '  display: grid;',
    '  grid-template-columns: repeat(3, minmax(0, 1fr));',
    '  gap: 6px;',
    '  width: 100%;',
    '  min-width: 0;',
    '}',
    '.agy-cat-inline-actions .agy-cat-btn {',
    '  width: 100%;',
    '  min-width: 0;',
    '  padding: 0 6px;',
    '  font-size: var(--text-xs, 11px);',
    '  text-align: center;',
    '  white-space: nowrap;',
    '  overflow: hidden;',
    '  text-overflow: ellipsis;',
    '}'
  ].join('\n');
  (document.head || document.documentElement).appendChild(style);
}

/**
 * patches/catalogue/modal.js - Interactive Skills & Plugins Catalogue modal UI.
 */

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
        var u = customRepoUrl.trim();
        if (!u) {
          catalogueStatus = { type: 'err', message: 'Enter a GitHub repository URL first.' };
          render();
          return;
        }
        var tail = u.replace(/\/+$/, '').replace(/\.git$/i, '').split('/').pop() || 'custom-item';
        var cleanId = tail.toLowerCase().replace(/[^a-z0-9._-]/g, '-');
        var res = installCatalogueItemViaBridge({
          id: cleanId,
          name: tail,
          description: 'Custom ' + (activeTab === 'plugins' ? 'plugin' : 'skill') + ' from ' + u,
          category: 'Custom',
          isPlugin: activeTab === 'plugins',
          repoUrl: u,
          subPath: ''
        });
        if (!res.ok) {
          catalogueStatus = { type: 'err', message: res.error || 'Failed starting installation' };
          render();
        } else {
          customRepoUrl = '';
          catalogueJobsInFlight[(activeTab === 'plugins' ? 'plugin:' : 'skill:') + cleanId] = true;
          catalogueStatus = { type: 'info', message: 'Installing ' + tail + '...' };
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

/**
 * patches/catalogue/inject.js - Injects Skills & Plugins Catalogue entry into Settings & Customizations UI.
 */

var CATALOGUE_CARD_MARKER = 'data-agy-catalogue-card';
var CATALOGUE_NAV_MARKER = 'data-agy-catalogue-nav';

function findCatalogueHostColumn(el) {
  var cur = el;
  while (cur && cur !== document.body) {
    var cls = typeof cur.className === 'string' ? cur.className : '';
    if (cls.indexOf('space-y-6') !== -1 || (cls.indexOf('flex-col') !== -1 && (cls.indexOf('gap-8') !== -1 || cls.indexOf('max-w-') !== -1))) {
      return cur;
    }
    cur = cur.parentElement;
  }
  return null;
}

function createCatalogueInlineCard() {
  ensureCatalogueStyles();
  var card = document.createElement('div');
  card.className = 'agy-cat-inline-card';
  card.setAttribute(CATALOGUE_CARD_MARKER, '1');

  var info = document.createElement('div');
  info.style.minWidth = '0';

  var title = document.createElement('div');
  title.style.fontSize = 'var(--text-sm, 12px)';
  title.style.fontWeight = '600';
  title.textContent = 'Skills & Plugins Catalogue';

  var desc = document.createElement('div');
  desc.className = 'agy-cat-desc';
  desc.style.marginTop = '2px';

  info.appendChild(title);
  info.appendChild(desc);

  var btns = document.createElement('div');
  btns.className = 'agy-cat-inline-actions';

  var instBtn = document.createElement('button');
  instBtn.type = 'button';
  instBtn.className = 'agy-cat-btn agy-cat-btn-primary';
  instBtn.textContent = 'Installed';
  instBtn.addEventListener('click', function () {
    openCatalogueModal('installed');
  });

  var plugBtn = document.createElement('button');
  plugBtn.type = 'button';
  plugBtn.className = 'agy-cat-btn';
  plugBtn.textContent = 'Browse Plugins';
  plugBtn.addEventListener('click', function () {
    openCatalogueModal('plugins');
  });

  var skillBtn = document.createElement('button');
  skillBtn.type = 'button';
  skillBtn.className = 'agy-cat-btn';
  skillBtn.textContent = 'Browse Skills';
  skillBtn.addEventListener('click', function () {
    openCatalogueModal('skills');
  });

  btns.appendChild(instBtn);
  btns.appendChild(plugBtn);
  btns.appendChild(skillBtn);

  function updateCounts(force) {
    if (!force && !card.isConnected && card.parentNode === null) return;
    try {
      var s = buildSyncedCatalogueState();
      desc.textContent = s.counts.installedPlugins + ' plugins · ' + s.counts.installedSkills + ' skills installed — synced with Installed tab.';
      instBtn.textContent = 'Installed (' + s.counts.totalInstalled + ')';
    } catch (_) {
      desc.textContent = CATALOGUE_PLUGINS.length + ' plugins · ' + CATALOGUE_SKILLS.length + ' skills — RTK, Anti-Slop, Superpowers, Impeccable, Context Mode, and more.';
      instBtn.textContent = 'Installed';
    }
  }
  updateCounts(true);
  card.__agyUpdateCounts = updateCounts;

  card.appendChild(info);
  card.appendChild(btns);
  return card;
}

var catalogueCardsRefreshHooked = false;
function refreshAllCatalogueInlineCards() {
  var cards = document.querySelectorAll('[' + CATALOGUE_CARD_MARKER + ']');
  for (var i = 0; i < cards.length; i++) {
    if (typeof cards[i].__agyUpdateCounts === 'function') {
      cards[i].__agyUpdateCounts();
    }
  }
}
function ensureCatalogueInlineCardSync() {
  if (catalogueCardsRefreshHooked) return;
  catalogueCardsRefreshHooked = true;
  window.addEventListener('agy:catalogue-updated', refreshAllCatalogueInlineCards);
  function bindStore() {
    var st = getCustomizationsStore();
    if (st && typeof st.subscribe === 'function') {
      st.subscribe(refreshAllCatalogueInlineCards);
    }
    refreshAllCatalogueInlineCards();
  }
  window.addEventListener('agy:customizations-store-ready', bindStore);
  bindStore();
}

function injectSettingsNavItems() {
  var anchors = document.querySelectorAll(
    '[data-testid="settings-nav-item-Models"], [data-testid="settings-nav-item-Appearance"], [data-testid="settings-nav-item-General"]'
  );
  var processedHosts = [];

  for (var i = 0; i < anchors.length; i++) {
    var anchor = anchors[i];
    var sidebar = typeof anchor.closest === 'function' ? anchor.closest('[data-testid="settings-sidebar"]') : null;

    if (sidebar) {
      if (processedHosts.indexOf(sidebar) !== -1) continue;
      processedHosts.push(sidebar);
      if (sidebar.querySelector('[' + CATALOGUE_NAV_MARKER + ']')) continue;

      var sideTarget =
        sidebar.querySelector('[data-testid="settings-nav-item-Models"]') ||
        sidebar.querySelector('[data-testid="settings-nav-item-Appearance"]') ||
        sidebar.querySelector('[data-testid="settings-nav-item-General"]') ||
        anchor;
      var anchorRow = sideTarget.parentElement;
      if (!anchorRow || !anchorRow.parentElement) continue;

      var clonedRow = anchorRow.cloneNode(true);
      clonedRow.setAttribute(CATALOGUE_NAV_MARKER, '1');

      var sideBtn = clonedRow.querySelector('button');
      if (!sideBtn) continue;

      var kids = Array.prototype.slice.call(clonedRow.children || []);
      for (var k = 0; k < kids.length; k++) {
        if (kids[k] !== sideBtn && kids[k].parentNode === clonedRow) {
          clonedRow.removeChild(kids[k]);
        }
      }

      sideBtn.setAttribute('data-testid', 'settings-nav-item-SkillsPlugins');
      if (sideBtn.classList) {
        sideBtn.classList.remove('bg-sidebar-secondary');
        sideBtn.classList.add('hover:bg-sidebar-muted');
      }

      var sideSpan = sideBtn.querySelector('span');
      if (sideSpan) {
        sideSpan.textContent = 'Skills & Plugins';
        if (sideSpan.classList) {
          sideSpan.classList.remove('text-foreground');
          sideSpan.classList.add('text-secondary-foreground');
        }
      } else {
        sideBtn.textContent = 'Skills & Plugins';
      }

      sideBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        ev.stopPropagation();
        openCatalogueModal('plugins');
      });

      anchorRow.parentElement.insertBefore(clonedRow, anchorRow.nextSibling);
    } else {
      var container = anchor.parentElement;
      if (!container) continue;
      if (processedHosts.indexOf(container) !== -1) continue;
      processedHosts.push(container);
      if (container.querySelector('[' + CATALOGUE_NAV_MARKER + ']')) continue;

      var mobTarget =
        container.querySelector('[data-testid="settings-nav-item-Models"]') ||
        container.querySelector('[data-testid="settings-nav-item-Appearance"]') ||
        container.querySelector('[data-testid="settings-nav-item-General"]') ||
        anchor;

      var clonedBtn = mobTarget.cloneNode(true);
      clonedBtn.setAttribute(CATALOGUE_NAV_MARKER, '1');
      clonedBtn.setAttribute('data-testid', 'settings-nav-item-SkillsPlugins');

      var mobSpan = clonedBtn.querySelector('span');
      if (mobSpan) {
        mobSpan.textContent = 'Skills & Plugins';
      } else {
        clonedBtn.textContent = 'Skills & Plugins';
      }

      clonedBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        ev.stopPropagation();
        openCatalogueModal('plugins');
      });

      container.insertBefore(clonedBtn, mobTarget.nextSibling);
    }
  }
}

function findMaxW4xlAncestor(el) {
  var cur = el;
  while (cur && cur !== document.body) {
    var cls = typeof cur.className === 'string' ? cur.className : '';
    if (cls.indexOf('max-w-4xl') !== -1) {
      return cur;
    }
    cur = cur.parentElement;
  }
  return null;
}

function injectPluginsPageCard() {
  var triggers = [];
  var tabs = document.querySelectorAll('[data-testid="plugins-tabs"]');
  for (var t = 0; t < tabs.length; t++) {
    triggers.push(tabs[t]);
  }
  var headings = document.querySelectorAll('h1');
  for (var h = 0; h < headings.length; h++) {
    if ((headings[h].textContent || '').trim() === 'Customizations') {
      triggers.push(headings[h]);
    }
  }

  for (var i = 0; i < triggers.length; i++) {
    var headerBox = findMaxW4xlAncestor(triggers[i]);
    if (!headerBox) continue;
    var stickyHeader = headerBox.parentElement;
    var targetBox = (stickyHeader && stickyHeader.nextElementSibling) ? stickyHeader.nextElementSibling : headerBox;
    if (!targetBox || targetBox.querySelector('[' + CATALOGUE_CARD_MARKER + ']')) continue;

    var card = createCatalogueInlineCard();
    card.style.marginBottom = '16px';
    if (targetBox.firstChild) {
      targetBox.insertBefore(card, targetBox.firstChild);
    } else {
      targetBox.appendChild(card);
    }
  }
}

function scanAndInjectCatalogueCard() {
  try {
    injectSettingsNavItems();
    injectPluginsPageCard();

    var nodes = document.querySelectorAll('div, p, span');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var text = (el.textContent || '').trim();
      if (text === 'Browse and enable plugins from the Build With Google catalog.' ||
          text === 'When enabled, the agent will include default customizations, including default skills.' ||
          text.indexOf('Plugins are packaged collections of skills and MCPs') === 0 ||
          text.indexOf('Configure default behaviors, skills, and MCP servers.') === 0) {
        var hostCol = findCatalogueHostColumn(el);
        if (hostCol && !hostCol.querySelector('[' + CATALOGUE_CARD_MARKER + ']')) {
          var card = createCatalogueInlineCard();
          if (hostCol.firstChild) {
            hostCol.insertBefore(card, hostCol.firstChild);
          } else {
            hostCol.appendChild(card);
          }
        }
      }
    }
  } catch (_) {}
}

function installCatalogueInjector() {
  var scheduled = false;
  var observer = new MutationObserver(function () {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(function () {
      scheduled = false;
      scanAndInjectCatalogueCard();
    });
  });

  function start() {
    if (!document.body) return;
    ensureCatalogueInlineCardSync();
    scanAndInjectCatalogueCard();
    observer.observe(document.body, { childList: true, subtree: true });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  } else {
    start();
  }
}

installCatalogueInjector();

/**
 * patches/catalogue/public-api.js - Public API for opening the Skills & Plugins Catalogue.
 */

window.__agCatalogue = {
  __installed: true,
  openModal: openCatalogueModal,
  closeModal: closeCatalogueModal,
  syncInstalled: syncCustomizationsStore,
  getSyncedState: buildSyncedCatalogueState,
  PLUGINS: CATALOGUE_PLUGINS,
  SKILLS: CATALOGUE_SKILLS
};

window.__agOpenCatalogueModal = openCatalogueModal;


})();
