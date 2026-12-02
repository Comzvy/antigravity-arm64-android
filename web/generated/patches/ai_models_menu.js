(function(){
/**
 * patches/ai_models_menu/config.js - State, default provider catalog, and bridge I/O.
 *
 * First fragment of patches/ai_models_menu.js: owns the guard and shared scope.
 */
'use strict';

if (window.__APP_CONFIG__ && window.__APP_CONFIG__.isRemoteControl) {
  return;
}
if (window.__agAiModels && window.__agAiModels.__installed) {
  return;
}

var STORAGE_KEY = 'agy_ai_models_config_v1';

var PROVIDER_ORDER = [
  'gemini',
  'openrouter',
  'openai',
  'anthropic',
  'custom_anthropic',
  'deepseek',
  'groq',
  'xai',
  'mistral',
  'custom'
];

var PROVIDER_META = {
  gemini: {
    id: 'gemini',
    shortName: 'Gemini API',
    badge: 'Google AI Studio',
    placeholderKey: 'AIzaSy...',
    helpText: 'Get a free or paid API key from aistudio.google.com/apikey'
  },
  openrouter: {
    id: 'openrouter',
    shortName: 'OpenRouter',
    badge: 'Multi-Model',
    placeholderKey: 'sk-or-v1-...',
    helpText: 'Use a single API key from openrouter.ai/keys for Claude, Gemini, GPT, DeepSeek, Llama, and Qwen'
  },
  openai: {
    id: 'openai',
    shortName: 'OpenAI',
    badge: 'GPT / o-series',
    placeholderKey: 'sk-proj-...',
    helpText: 'Get your API key from platform.openai.com/api-keys'
  },
  anthropic: {
    id: 'anthropic',
    shortName: 'Anthropic Claude',
    badge: 'Claude 4.5 / 4',
    placeholderKey: 'sk-ant-api03-...',
    helpText: 'Official Anthropic Claude API or custom Anthropic base URL using native /v1/messages protocol'
  },
  custom_anthropic: {
    id: 'custom_anthropic',
    shortName: 'Custom Anthropic',
    badge: 'Anthropic /v1/messages',
    placeholderKey: 'sk-ant-... or proxy token (optional)',
    helpText: 'Connect any Anthropic Messages API (/v1/messages) compatible endpoint, proxy, or relay (Claude Proxy, LiteLLM, Bedrock Gateway, Zhipu GLM, MiniMax, etc.)'
  },
  deepseek: {
    id: 'deepseek',
    shortName: 'DeepSeek',
    badge: 'V3 & R1',
    placeholderKey: 'sk-...',
    helpText: 'Get your API key from platform.deepseek.com/api_keys'
  },
  groq: {
    id: 'groq',
    shortName: 'Groq Cloud',
    badge: 'Fast LPU',
    placeholderKey: 'gsk_...',
    helpText: 'Get your API key from console.groq.com/keys'
  },
  xai: {
    id: 'xai',
    shortName: 'xAI (Grok)',
    badge: 'Grok 3',
    placeholderKey: 'xai-...',
    helpText: 'Get your API key from console.x.ai'
  },
  mistral: {
    id: 'mistral',
    shortName: 'Mistral / Codestral',
    badge: 'Coding',
    placeholderKey: '...',
    helpText: 'Get your API key from console.mistral.ai'
  },
  multi: {
    id: 'multi',
    shortName: 'Multi-Provider',
    badge: 'Combine All Keys',
    placeholderKey: '',
    helpText: 'Combines active models from all providers that have a configured API key into a single unified model selector.'
  },
  custom: {
    id: 'custom',
    shortName: 'Custom / Local',
    badge: 'OpenAI / Anthropic / GenAI',
    placeholderKey: 'sk-... (optional for local Ollama)',
    helpText: 'Connect any OpenAI-, Anthropic-, or Gemini-compatible server (Ollama, vLLM, LiteLLM, Together, Fireworks, etc.).'
  }
};

var ENDPOINT_PRESETS = {
  anthropic: [
    { label: 'Official Anthropic', baseUrl: 'https://api.anthropic.com/v1', wireProtocol: 'anthropic' },
    { label: 'Anthropic (OpenAI Compat)', baseUrl: 'https://api.anthropic.com/v1', wireProtocol: 'openai' }
  ],
  custom_anthropic: [
    { label: 'Anthropic Official', baseUrl: 'https://api.anthropic.com/v1', wireProtocol: 'anthropic' },
    { label: 'LiteLLM / Local Proxy', baseUrl: 'http://127.0.0.1:4000/v1', wireProtocol: 'anthropic' },
    { label: 'Zhipu GLM (Anthropic)', baseUrl: 'https://open.bigmodel.cn/api/anthropic/v1', wireProtocol: 'anthropic' },
    { label: 'MiniMax (Anthropic)', baseUrl: 'https://api.minimax.io/anthropic/v1', wireProtocol: 'anthropic' }
  ],
  custom: [
    { label: 'Ollama Local', baseUrl: 'http://127.0.0.1:11434/v1', wireProtocol: 'openai' },
    { label: 'LiteLLM Proxy', baseUrl: 'http://127.0.0.1:4000/v1', wireProtocol: 'openai' },
    { label: 'Custom Anthropic (/v1/messages)', baseUrl: 'https://api.anthropic.com/v1', wireProtocol: 'anthropic' },
    { label: 'Custom Gemini (/v1beta)', baseUrl: 'https://generativelanguage.googleapis.com', wireProtocol: 'genai' }
  ]
};

function resolveEndpointPreviewUrl(providerId, rawBaseUrl, wireProtocol) {
  var url = String(rawBaseUrl || '').trim().replace(/\/+$/, '');
  if (!url) return '(enter a Base URL above)';
  var proto = String(wireProtocol || 'openai').toLowerCase();
  if (proto === 'anthropic') {
    if (url.endsWith('/messages')) return 'POST ' + url;
    if (url.endsWith('/chat/completions')) url = url.slice(0, -'/chat/completions'.length);
    if (url.endsWith('/v1') || url.endsWith('/v1beta') || url.endsWith('/anthropic')) {
      return 'POST ' + url + '/messages';
    }
    return 'POST ' + url + '/v1/messages';
  }
  if (proto === 'genai') {
    var base = url.endsWith('/v1beta') ? url : url + '/v1beta';
    return 'POST ' + base + '/models/{model}:streamGenerateContent';
  }
  if (url.endsWith('/chat/completions')) return 'POST ' + url;
  if (url.endsWith('/messages')) url = url.slice(0, -'/messages'.length);
  if (url.endsWith('/v1') || url.endsWith('/openai') || url.endsWith('/v1beta')) {
    return 'POST ' + url + '/chat/completions';
  }
  return 'POST ' + url + '/v1/chat/completions';
}

function getDefaultConfig() {
  return {
    schemaVersion: 2,
    enabled: false,
    activeProvider: 'gemini',
    activeProfileId: '',
    autoFailover: true,
    failoverCooldownSeconds: 300,
    multiProviderMode: false,
    profiles: [],
    providers: {
      gemini: {
        name: 'Google Gemini API',
        description: 'Use an API key from Google AI Studio (aistudio.google.com)',
        apiKey: '',
        baseUrl: 'https://generativelanguage.googleapis.com',
        wireProtocol: 'genai',
        customHeaders: {},
        models: [
          { modelId: 'gemini-2.5-pro', displayName: 'Gemini 2.5 Pro', supportsThinking: true, enabled: true, maxTokens: 1048576, maxOutputTokens: 65536 },
          { modelId: 'gemini-2.5-flash', displayName: 'Gemini 2.5 Flash', supportsThinking: true, enabled: true, maxTokens: 1048576, maxOutputTokens: 65536 },
          { modelId: 'gemini-2.5-flash-lite-preview-06-17', displayName: 'Gemini 2.5 Flash-Lite', supportsThinking: true, enabled: true, maxTokens: 1048576, maxOutputTokens: 65536 },
          { modelId: 'gemini-2.0-flash', displayName: 'Gemini 2.0 Flash', supportsThinking: false, enabled: true, maxTokens: 1048576, maxOutputTokens: 8192 }
        ]
      },
      openrouter: {
        name: 'OpenRouter (All AI Models)',
        description: 'Access hundreds of AI models (Claude, Gemini, GPT, DeepSeek, Llama, Qwen) with a single API key',
        apiKey: '',
        baseUrl: 'https://openrouter.ai/api/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [
          { modelId: 'anthropic/claude-sonnet-4', displayName: 'Claude 4 Sonnet (OpenRouter)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 },
          { modelId: 'anthropic/claude-3.7-sonnet', displayName: 'Claude 3.7 Sonnet (OpenRouter)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 },
          { modelId: 'google/gemini-2.5-pro-preview', displayName: 'Gemini 2.5 Pro (OpenRouter)', supportsThinking: true, enabled: true, maxTokens: 1048576, maxOutputTokens: 65536 },
          { modelId: 'google/gemini-2.5-flash-preview', displayName: 'Gemini 2.5 Flash (OpenRouter)', supportsThinking: true, enabled: true, maxTokens: 1048576, maxOutputTokens: 65536 },
          { modelId: 'openai/gpt-4.1', displayName: 'GPT-4.1 (OpenRouter)', supportsThinking: false, enabled: true, maxTokens: 1047576, maxOutputTokens: 32768 },
          { modelId: 'deepseek/deepseek-r1', displayName: 'DeepSeek R1 (OpenRouter)', supportsThinking: true, enabled: true, maxTokens: 128000, maxOutputTokens: 32768 },
          { modelId: 'deepseek/deepseek-chat-v3-0324', displayName: 'DeepSeek V3 (OpenRouter)', supportsThinking: false, enabled: true, maxTokens: 128000, maxOutputTokens: 16384 },
          { modelId: 'qwen/qwq-32b', displayName: 'Qwen QwQ 32B (OpenRouter)', supportsThinking: true, enabled: true, maxTokens: 128000, maxOutputTokens: 16384 }
        ]
      },
      openai: {
        name: 'OpenAI',
        description: 'GPT-4.1, GPT-4o, o3, and o4-mini via OpenAI API Key',
        apiKey: '',
        baseUrl: 'https://api.openai.com/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [
          { modelId: 'gpt-4.1', displayName: 'GPT-4.1', supportsThinking: false, enabled: true, maxTokens: 1047576, maxOutputTokens: 32768 },
          { modelId: 'gpt-4.1-mini', displayName: 'GPT-4.1 Mini', supportsThinking: false, enabled: true, maxTokens: 1047576, maxOutputTokens: 32768 },
          { modelId: 'gpt-4o', displayName: 'GPT-4o', supportsThinking: false, enabled: true, maxTokens: 128000, maxOutputTokens: 16384 },
          { modelId: 'o4-mini', displayName: 'OpenAI o4-mini (Reasoning)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 100000 },
          { modelId: 'o3', displayName: 'OpenAI o3 (Reasoning)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 100000 }
        ]
      },
      anthropic: {
        name: 'Anthropic Claude',
        description: 'Claude 4.5 / 4 Sonnet, Opus 4 & Claude 3.7 via Anthropic Messages API (/v1/messages)',
        apiKey: '',
        baseUrl: 'https://api.anthropic.com/v1',
        wireProtocol: 'anthropic',
        customHeaders: {},
        models: [
          { modelId: 'claude-sonnet-4-5-20250929', displayName: 'Claude 4.5 Sonnet', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 },
          { modelId: 'claude-sonnet-4-20250514', displayName: 'Claude 4 Sonnet', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 },
          { modelId: 'claude-opus-4-20250514', displayName: 'Claude 4 Opus', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 32000 },
          { modelId: 'claude-3-7-sonnet-latest', displayName: 'Claude 3.7 Sonnet', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 },
          { modelId: 'claude-3-5-haiku-latest', displayName: 'Claude 3.5 Haiku', supportsThinking: false, enabled: true, maxTokens: 200000, maxOutputTokens: 8192 }
        ]
      },
      custom_anthropic: {
        name: 'Custom Anthropic Endpoint',
        description: 'Any Anthropic Messages API (/v1/messages) compatible endpoint, proxy, or relay',
        apiKey: '',
        baseUrl: 'https://api.anthropic.com/v1',
        wireProtocol: 'anthropic',
        customHeaders: {},
        models: [
          { modelId: 'claude-sonnet-4-5-20250929', displayName: 'Claude 4.5 Sonnet (Custom)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 },
          { modelId: 'claude-sonnet-4-20250514', displayName: 'Claude 4 Sonnet (Custom)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 },
          { modelId: 'claude-opus-4-20250514', displayName: 'Claude 4 Opus (Custom)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 32000 },
          { modelId: 'claude-3-7-sonnet-latest', displayName: 'Claude 3.7 Sonnet (Custom)', supportsThinking: true, enabled: true, maxTokens: 200000, maxOutputTokens: 64000 }
        ]
      },
      deepseek: {
        name: 'DeepSeek',
        description: 'Official DeepSeek V3 (Chat) & DeepSeek R1 (Reasoner)',
        apiKey: '',
        baseUrl: 'https://api.deepseek.com/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [
          { modelId: 'deepseek-chat', displayName: 'DeepSeek V3 (Chat)', supportsThinking: false, enabled: true, maxTokens: 64000, maxOutputTokens: 8192 },
          { modelId: 'deepseek-reasoner', displayName: 'DeepSeek R1 (Reasoner)', supportsThinking: true, enabled: true, maxTokens: 64000, maxOutputTokens: 8192 }
        ]
      },
      groq: {
        name: 'Groq Cloud',
        description: 'Ultra-fast LPU inference for Llama 3.3, DeepSeek R1 Distill, and Qwen QwQ',
        apiKey: '',
        baseUrl: 'https://api.groq.com/openai/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [
          { modelId: 'llama-3.3-70b-versatile', displayName: 'Llama 3.3 70B Versatile', supportsThinking: false, enabled: true, maxTokens: 128000, maxOutputTokens: 32768 },
          { modelId: 'deepseek-r1-distill-llama-70b', displayName: 'DeepSeek R1 Distill Llama 70B', supportsThinking: true, enabled: true, maxTokens: 128000, maxOutputTokens: 16384 },
          { modelId: 'qwen-qwq-32b', displayName: 'Qwen QwQ 32B', supportsThinking: true, enabled: true, maxTokens: 128000, maxOutputTokens: 16384 },
          { modelId: 'llama-3.1-8b-instant', displayName: 'Llama 3.1 8B Instant', supportsThinking: false, enabled: true, maxTokens: 128000, maxOutputTokens: 8192 }
        ]
      },
      xai: {
        name: 'xAI (Grok)',
        description: 'Grok 3 & Grok 3 Mini via xAI API Key',
        apiKey: '',
        baseUrl: 'https://api.x.ai/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [
          { modelId: 'grok-3-beta', displayName: 'Grok 3', supportsThinking: false, enabled: true, maxTokens: 131072, maxOutputTokens: 16384 },
          { modelId: 'grok-3-mini-beta', displayName: 'Grok 3 Mini (Reasoning)', supportsThinking: true, enabled: true, maxTokens: 131072, maxOutputTokens: 16384 }
        ]
      },
      mistral: {
        name: 'Mistral AI / Codestral',
        description: 'Codestral & Mistral Large via Mistral API Key',
        apiKey: '',
        baseUrl: 'https://api.mistral.ai/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [
          { modelId: 'codestral-latest', displayName: 'Codestral (Coding)', supportsThinking: false, enabled: true, maxTokens: 256000, maxOutputTokens: 16384 },
          { modelId: 'mistral-large-latest', displayName: 'Mistral Large', supportsThinking: false, enabled: true, maxTokens: 128000, maxOutputTokens: 16384 }
        ]
      },
      custom: {
        name: 'Custom Endpoint / Local LLM',
        description: 'OpenAI-, Anthropic-, or Gemini-compatible custom endpoint (Ollama, vLLM, LiteLLM, Together, etc.)',
        apiKey: '',
        baseUrl: 'http://127.0.0.1:11434/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [
          { modelId: 'qwen2.5-coder:7b', displayName: 'Qwen 2.5 Coder 7B (Local)', supportsThinking: false, enabled: true, maxTokens: 128000, maxOutputTokens: 8192 }
        ]
      }
    }
  };
}

function getBridgeToken() {
  return window.__AG_NATIVE_BRIDGE_TOKEN__ || '';
}

function isKeylessProviderId(pid) {
  return pid === 'custom' || pid === 'custom_anthropic';
}

function generateProfileId() {
  return 'prof_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7);
}

function createProfileFromProvider(providerId, existingProfiles, defaultsObj) {
  var defs = defaultsObj || getDefaultConfig();
  var pid = (providerId && defs.providers[providerId]) ? providerId : 'gemini';
  var tmpl = defs.providers[pid];
  var list = Array.isArray(existingProfiles) ? existingProfiles : [];
  var sameCount = 0;
  list.forEach(function (p) {
    if (p && p.providerId === pid) sameCount++;
  });
  var meta = PROVIDER_META[pid] || { shortName: pid };
  var label = meta.shortName + ' #' + (sameCount + 1);
  return {
    id: generateProfileId(),
    name: label,
    providerId: pid,
    apiKey: '',
    baseUrl: tmpl.baseUrl || '',
    wireProtocol: tmpl.wireProtocol || 'openai',
    customHeaders: {},
    models: JSON.parse(JSON.stringify(tmpl.models || [])),
    enabled: true,
    priority: list.length
  };
}

function cloneProfile(srcProfile, existingProfiles) {
  var list = Array.isArray(existingProfiles) ? existingProfiles : [];
  var copy = JSON.parse(JSON.stringify(srcProfile));
  copy.id = generateProfileId();
  copy.name = (srcProfile.name || 'Profile') + ' (Copy)';
  copy.priority = list.length;
  return copy;
}

function maskApiKey(key) {
  var k = String(key || '').trim();
  if (!k) return 'No API Key';
  if (k.length <= 8) return '••••' + k.slice(-2);
  return k.slice(0, 6) + '••••' + k.slice(-4);
}

function syncLegacyProvidersFromProfiles(cfg) {
  if (!cfg || typeof cfg !== 'object') return;
  var profiles = Array.isArray(cfg.profiles) ? cfg.profiles : [];
  var activeProf = null;
  for (var i = 0; i < profiles.length; i++) {
    if (profiles[i] && profiles[i].id === cfg.activeProfileId) {
      activeProf = profiles[i];
      break;
    }
  }
  if (!activeProf && profiles.length > 0) activeProf = profiles[0];
  if (cfg.multiProviderMode) {
    cfg.activeProvider = 'multi';
  } else if (activeProf && activeProf.providerId) {
    cfg.activeProvider = activeProf.providerId;
  }
  profiles.forEach(function (p) {
    if (!p || !p.providerId) return;
    var dst = cfg.providers[p.providerId];
    if (!dst) return;
    var isActive = (p === activeProf);
    if (isActive || !dst.apiKey) {
      dst.apiKey = p.apiKey || '';
      if (p.baseUrl) dst.baseUrl = p.baseUrl;
      if (p.wireProtocol) dst.wireProtocol = p.wireProtocol;
      dst.customHeaders = p.customHeaders || {};
      if (Array.isArray(p.models) && p.models.length > 0) {
        dst.models = JSON.parse(JSON.stringify(p.models));
      }
    }
  });
}

function mergeConfigs(defaults, loaded) {
  if (!loaded || typeof loaded !== 'object') return defaults;
  var out = JSON.parse(JSON.stringify(defaults));
  if (typeof loaded.enabled === 'boolean') out.enabled = loaded.enabled;
  if (typeof loaded.activeProvider === 'string' && loaded.activeProvider) {
    out.activeProvider = loaded.activeProvider;
  }
  out.multiProviderMode = typeof loaded.multiProviderMode === 'boolean'
    ? loaded.multiProviderMode
    : (out.activeProvider === 'multi');
  out.autoFailover = typeof loaded.autoFailover === 'boolean' ? loaded.autoFailover : true;
  var cd = Number(loaded.failoverCooldownSeconds || 300);
  if (!cd || isNaN(cd) || cd < 30) cd = 300;
  if (cd > 86400) cd = 86400;
  out.failoverCooldownSeconds = Math.round(cd);

  if (loaded.providers && typeof loaded.providers === 'object') {
    Object.keys(loaded.providers).forEach(function (pid) {
      var src = loaded.providers[pid];
      if (!src || typeof src !== 'object') return;
      if (!out.providers[pid]) {
        out.providers[pid] = src;
        return;
      }
      var dst = out.providers[pid];
      if (typeof src.apiKey === 'string') dst.apiKey = src.apiKey;
      if (typeof src.baseUrl === 'string' && src.baseUrl.trim()) dst.baseUrl = src.baseUrl.trim();
      if (typeof src.wireProtocol === 'string' && src.wireProtocol.trim()) {
        var proto = src.wireProtocol.trim();
        if (pid === 'anthropic' && proto === 'openai' && dst.baseUrl.indexOf('api.anthropic.com') !== -1) {
          proto = 'anthropic';
        }
        dst.wireProtocol = proto;
      }
      if (src.customHeaders && typeof src.customHeaders === 'object' && !Array.isArray(src.customHeaders)) {
        dst.customHeaders = src.customHeaders;
      }
      if (Array.isArray(src.models) && src.models.length > 0) {
        dst.models = src.models;
      }
    });
  }

  if (Array.isArray(loaded.profiles) && loaded.profiles.length > 0) {
    out.profiles = loaded.profiles.map(function (sp, idx) {
      var pid = (sp && sp.providerId && out.providers[sp.providerId]) ? sp.providerId : 'custom';
      var tmpl = out.providers[pid] || out.providers.custom;
      return {
        id: (sp && sp.id) ? String(sp.id) : ('prof_' + idx + '_' + pid),
        name: (sp && sp.name && String(sp.name).trim()) ? String(sp.name).trim() : (tmpl.name || pid),
        providerId: pid,
        apiKey: (sp && typeof sp.apiKey === 'string') ? sp.apiKey : '',
        baseUrl: (sp && sp.baseUrl && String(sp.baseUrl).trim()) ? String(sp.baseUrl).trim() : (tmpl.baseUrl || ''),
        wireProtocol: (sp && sp.wireProtocol && String(sp.wireProtocol).trim()) ? String(sp.wireProtocol).trim() : (tmpl.wireProtocol || 'openai'),
        customHeaders: (sp && sp.customHeaders && typeof sp.customHeaders === 'object' && !Array.isArray(sp.customHeaders)) ? sp.customHeaders : {},
        models: (sp && Array.isArray(sp.models) && sp.models.length > 0) ? sp.models : JSON.parse(JSON.stringify(tmpl.models || [])),
        enabled: (sp && typeof sp.enabled === 'boolean') ? sp.enabled : true,
        priority: idx
      };
    });
  } else {
    // Auto-migrate v1 providers into v2 profiles
    var migrated = [];
    var order = [];
    if (out.activeProvider && out.activeProvider !== 'multi' && out.providers[out.activeProvider]) {
      order.push(out.activeProvider);
    }
    PROVIDER_ORDER.forEach(function (pid) {
      if (order.indexOf(pid) === -1) order.push(pid);
    });
    order.forEach(function (pid) {
      var prov = out.providers[pid];
      if (!prov) return;
      var key = (prov.apiKey || '').trim();
      var hasCh = prov.customHeaders && Object.keys(prov.customHeaders).length > 0;
      var activeCustom = out.enabled && pid === out.activeProvider && isKeylessProviderId(pid) && (prov.baseUrl || '').trim();
      if (!key && !hasCh && !activeCustom) return;
      migrated.push({
        id: 'migrated_' + pid,
        name: prov.name || pid,
        providerId: pid,
        apiKey: key,
        baseUrl: prov.baseUrl || '',
        wireProtocol: prov.wireProtocol || 'openai',
        customHeaders: prov.customHeaders ? JSON.parse(JSON.stringify(prov.customHeaders)) : {},
        models: JSON.parse(JSON.stringify(prov.models || [])),
        enabled: true,
        priority: migrated.length
      });
    });
    out.profiles = migrated;
  }

  var activeId = typeof loaded.activeProfileId === 'string' ? loaded.activeProfileId : '';
  var foundActive = out.profiles.some(function (p) { return p && p.id === activeId; });
  if (!foundActive && out.profiles.length > 0) {
    var firstEnabled = out.profiles.find(function (p) { return p && p.enabled !== false; });
    activeId = firstEnabled ? firstEnabled.id : out.profiles[0].id;
  }
  out.activeProfileId = activeId;
  out.schemaVersion = 2;

  syncLegacyProvidersFromProfiles(out);
  return out;
}

function loadAiConfig() {
  var defaults = getDefaultConfig();
  try {
    if (window.Android && typeof window.Android.getAiConfig === 'function') {
      var raw = window.Android.getAiConfig(getBridgeToken());
      if (raw && raw !== '{}') {
        var parsed = JSON.parse(raw);
        var merged = mergeConfigs(defaults, parsed);
        try { localStorage.setItem(STORAGE_KEY, JSON.stringify(merged)); } catch (_) {}
        return merged;
      }
    }
  } catch (e) {
    console.warn('[AGY AI Models] Failed to read from AndroidBridge:', e);
  }
  try {
    var local = localStorage.getItem(STORAGE_KEY);
    if (local) {
      return mergeConfigs(defaults, JSON.parse(local));
    }
  } catch (_) {}
  return defaults;
}

function saveAiConfigToBridge(cfg) {
  var jsonStr = JSON.stringify(cfg);
  try {
    localStorage.setItem(STORAGE_KEY, jsonStr);
  } catch (_) {}
  try {
    if (window.Android && typeof window.Android.saveAiConfig === 'function') {
      return Boolean(window.Android.saveAiConfig(getBridgeToken(), jsonStr));
    }
    return true;
  } catch (e) {
    console.error('[AGY AI Models] saveAiConfig error:', e);
    return false;
  }
}

function fetchProviderModelsFromBridge(providerId, baseUrl, apiKey, wireProtocol) {
  return new Promise(function (resolve) {
    setTimeout(function () {
      try {
        if (window.Android && typeof window.Android.fetchAiModels === 'function') {
          var resStr = window.Android.fetchAiModels(
            getBridgeToken(),
            String(providerId || ''),
            String(baseUrl || ''),
            String(apiKey || ''),
            String(wireProtocol || 'openai')
          );
          resolve(JSON.parse(resStr || '{"ok":false,"error":"Empty response"}'));
          return;
        }
      } catch (e) {
        resolve({ ok: false, error: String(e && e.message ? e.message : e) });
        return;
      }
      resolve({ ok: false, error: 'Android bridge is not available in this environment.' });
    }, 30);
  });
}

function getAiProfileHealthFromBridge() {
  try {
    if (window.Android && typeof window.Android.getAiProfileHealth === 'function') {
      var raw = window.Android.getAiProfileHealth(getBridgeToken());
      if (raw) return JSON.parse(raw);
    }
  } catch (e) {
    console.warn('[AGY AI Models] getAiProfileHealth error:', e);
  }
  return { ok: true, profiles: {}, recentSwitches: [], activeProfileId: '' };
}

function resetAiProfileHealthViaBridge(profileId) {
  try {
    if (window.Android && typeof window.Android.resetAiProfileHealth === 'function') {
      return Boolean(window.Android.resetAiProfileHealth(getBridgeToken(), String(profileId || '')));
    }
  } catch (e) {
    console.warn('[AGY AI Models] resetAiProfileHealth error:', e);
  }
  return false;
}

var activeModalSwitchListener = null;

window.__onAgAiProfileSwitched = function (ev) {
  try {
    var cfg = loadAiConfig();
    if (ev && ev.toId) {
      cfg.activeProfileId = ev.toId;
      try { localStorage.setItem(STORAGE_KEY, JSON.stringify(cfg)); } catch (_) {}
    }
    var summaryEls = document.querySelectorAll('[data-agy-ai-summary="1"]');
    for (var i = 0; i < summaryEls.length; i++) {
      if (typeof getActiveSummaryText === 'function') {
        summaryEls[i].textContent = getActiveSummaryText();
      }
    }
    if (typeof activeModalSwitchListener === 'function') {
      activeModalSwitchListener(ev);
    }
  } catch (_) {}
};

function isHybridModeViaBridge() {
  try {
    if (window.Android && typeof window.Android.isHybridAiMode === 'function') {
      return Boolean(window.Android.isHybridAiMode(getBridgeToken()));
    }
  } catch (_) {}
  return false;
}

function waitForCoreRestart(maxWaitMs) {
  var start = Date.now();
  var limit = maxWaitMs || 12000;
  return new Promise(function (resolve) {
    // Wait 900ms first so supervisor begins stopping old process
    setTimeout(function poll() {
      if (Date.now() - start >= limit) {
        resolve(true);
        return;
      }
      try {
        if (window.Android && typeof window.Android.checkEngineReady === 'function') {
          if (window.Android.checkEngineReady(getBridgeToken())) {
            resolve(true);
            return;
          }
        } else {
          resolve(true);
          return;
        }
      } catch (_) {}
      setTimeout(poll, 350);
    }, 900);
  });
}

/**
 * patches/ai_models_menu/styles.js - Native Antigravity token-matched CSS
 * for the AI Models & API Keys UI.
 */

var STYLE_ID = 'agy-ai-models-styles';

function ensureStyles() {
  if (document.getElementById(STYLE_ID)) return;
  var style = document.createElement('style');
  style.id = STYLE_ID;
  style.textContent = [
    '.agy-ai-backdrop {',
    '  position: fixed; inset: 0; z-index: 99998;',
    '  background: rgba(0, 0, 0, 0.56);',
    '  backdrop-filter: blur(4px); -webkit-backdrop-filter: blur(4px);',
    '  display: flex; align-items: center; justify-content: center;',
    '  padding: 12px; box-sizing: border-box;',
    '}',
    '.agy-ai-modal {',
    '  width: 100%; max-width: 620px; max-height: min(calc(var(--agy-vvh, 100vh) - 20px), 740px);',
    '  background: var(--background, #101010); color: var(--foreground, #cccccc);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.25)));',
    '  border-radius: var(--radius-xl, 12px); box-shadow: 0 18px 44px rgba(0, 0, 0, 0.42);',
    '  display: flex; flex-direction: column; overflow: hidden;',
    '  font-family: inherit;',
    '}',
    '.agy-ai-drag-pill {',
    '  width: 36px; height: 4px; border-radius: 999px;',
    '  background: var(--border, rgba(128,128,128,0.35)); margin: 7px auto 0 auto; display: none; flex-shrink: 0;',
    '}',
    '@media (max-width: 640px) {',
    '  .agy-ai-backdrop { align-items: flex-end; padding: 0; }',
    '  .agy-ai-modal {',
    '    max-width: 100%; max-height: calc(var(--agy-vvh, 100vh) - 10px);',
    '    border-radius: var(--radius-2xl, 16px) var(--radius-2xl, 16px) 0 0; border-bottom: none;',
    '  }',
    '  .agy-ai-drag-pill { display: block; }',
    '}',
    '.agy-ai-header {',
    '  padding: 10px 14px; border-bottom: 1px solid var(--border, rgba(128,128,128,0.18));',
    '  display: flex; align-items: center; justify-content: space-between; gap: 10px;',
    '}',
    '.agy-ai-title { font-size: var(--text-base, 14px); font-weight: 600; line-height: 1.3; margin: 0; }',
    '.agy-ai-subtitle { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); margin-top: 2px; line-height: 1.35; }',
    '.agy-ai-body {',
    '  padding: 12px 14px; overflow-y: auto; -webkit-overflow-scrolling: touch;',
    '  flex: 1; display: flex; flex-direction: column; gap: 10px;',
    '}',
    '.agy-ai-footer {',
    '  padding: 10px 14px calc(10px + env(safe-area-inset-bottom, 0px)) 14px;',
    '  border-top: 1px solid var(--border, rgba(128,128,128,0.18));',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '}',
    '.agy-ai-mode-bar {',
    '  display: grid; grid-template-columns: 1fr 1fr; gap: 4px;',
    '  background: var(--secondary, rgba(128,128,128,0.12)); padding: 3px;',
    '  border-radius: var(--radius-lg, 10px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '}',
    '.agy-ai-mode-btn {',
    '  border: 1px solid transparent; background: transparent;',
    '  color: var(--muted-foreground, #8e8e93); font-family: inherit;',
    '  height: 30px; padding: 0 8px; border-radius: var(--radius-md, 7px);',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.25;',
    '  cursor: pointer; transition: all 0.14s ease; text-align: center;',
    '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; min-width: 0;',
    '}',
    '.agy-ai-mode-btn.active {',
    '  background: var(--primary, #007acc); color: var(--primary-foreground, #ffffff);',
    '}',
    '.agy-ai-providers-grid {',
    '  display: grid; grid-template-columns: repeat(auto-fill, minmax(125px, 1fr)); gap: 6px;',
    '}',
    '.agy-ai-prov-btn {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  background: var(--background, transparent); color: var(--foreground, inherit);',
    '  padding: 6px 8px; border-radius: var(--radius-md, 7px); cursor: pointer;',
    '  display: flex; flex-direction: column; align-items: flex-start; gap: 2px;',
    '  text-align: left; transition: all 0.14s ease; font-family: inherit; min-width: 0;',
    '}',
    '.agy-ai-prov-btn.active {',
    '  border-color: var(--primary, #007acc);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 12%, transparent);',
    '}',
    '.agy-ai-prov-name {',
    '  font-size: var(--text-xs, 11px); font-weight: 600; display: flex; align-items: center;',
    '  gap: 4px; width: 100%; justify-content: space-between; white-space: nowrap; overflow: hidden; text-overflow: ellipsis;',
    '}',
    '.agy-ai-prov-badge { font-size: var(--text-xs, 10px); color: var(--muted-foreground, #8e8e93); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 100%; }',
    '.agy-ai-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--success, #22c55e); display: inline-block; flex-shrink: 0; }',
    '.agy-ai-section {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  border-radius: var(--radius-lg, 9px); padding: 10px 12px; display: flex; flex-direction: column; gap: 8px;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '}',
    '.agy-ai-label { font-size: var(--text-sm, 12px); font-weight: 600; display: block; margin-bottom: 2px; line-height: 1.3; }',
    '.agy-ai-hint { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); line-height: 1.4; }',
    '.agy-ai-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; width: 100%; min-width: 0; }',
    '.agy-ai-input, .agy-ai-select {',
    '  flex: 1 1 160px; min-width: min(100%, 140px); height: 32px; padding: 0 9px; box-sizing: border-box;',
    '  border-radius: var(--radius-md, 7px); border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--background, transparent); color: var(--foreground, inherit);',
    '  font-size: var(--text-sm, 12px); font-family: inherit; outline: none;',
    '}',
    '.agy-ai-input:focus, .agy-ai-select:focus { border-color: var(--primary, #007acc); }',
    '.agy-ai-section > .agy-ai-input, .agy-ai-section > .agy-ai-select { flex: 0 0 auto; width: 100%; }',
    '.agy-ai-filter-input { flex: 0 0 auto; width: 100%; height: 28px; min-height: 28px; padding: 0 8px; font-size: var(--text-xs, 11.5px); }',
    '.agy-ai-btn {',
    '  height: 30px; padding: 0 10px; border-radius: var(--radius-md, 7px);',
    '  font-size: var(--text-sm, 12px); font-weight: 600; line-height: 1.25;',
    '  font-family: inherit; cursor: pointer; box-sizing: border-box; flex-shrink: 0;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--secondary, rgba(128,128,128,0.14)); color: var(--foreground, inherit);',
    '  display: inline-flex; align-items: center; justify-content: center; gap: 5px;',
    '  transition: all 0.14s ease; white-space: nowrap;',
    '}',
    '.agy-ai-btn:disabled { opacity: 0.48; cursor: not-allowed; }',
    '.agy-ai-btn-primary {',
    '  background: var(--primary, #007acc); color: var(--primary-foreground, #ffffff);',
    '  border-color: var(--primary, #007acc);',
    '}',
    '.agy-ai-btn-sm { height: 26px; padding: 0 8px; font-size: var(--text-xs, 11px); border-radius: var(--radius-sm, 6px); }',
    '.agy-ai-models-list { display: flex; flex-direction: column; gap: 5px; max-height: 210px; overflow-y: auto; }',
    '.agy-ai-model-item {',
    '  display: flex; align-items: center; justify-content: space-between; gap: 6px; flex-wrap: wrap;',
    '  padding: 7px 9px; border-radius: var(--radius-md, 7px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.18)));',
    '  background: var(--background, rgba(128,128,128,0.03));',
    '}',
    '.agy-ai-model-left { display: flex; align-items: center; gap: 7px; min-width: 0; flex: 1 1 190px; }',
    '.agy-ai-model-info { min-width: 0; flex: 1; }',
    '.agy-ai-model-name { font-size: var(--text-sm, 12px); font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }',
    '.agy-ai-model-id { font-size: var(--text-xs, 10.5px); color: var(--muted-foreground, #8e8e93); font-family: var(--font-mono, monospace); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }',
    '.agy-ai-tag {',
    '  font-size: var(--text-xs, 10.5px); padding: 2px 7px; border-radius: 999px; font-weight: 600;',
    '  cursor: pointer; user-select: none; white-space: nowrap;',
    '  border: 1px solid color-mix(in srgb, var(--primary, #007acc) 35%, transparent);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 12%, transparent);',
    '  color: var(--primary, #007acc);',
    '}',
    '.agy-ai-tag.off { opacity: 0.55; border-color: var(--border, rgba(128,128,128,0.3)); background: transparent; color: var(--muted-foreground, inherit); }',
    '.agy-ai-status { font-size: var(--text-xs, 11px); padding: 8px 10px; border-radius: var(--radius-md, 7px); display: none; line-height: 1.4; }',
    '.agy-ai-status.ok { display: block; background: color-mix(in srgb, var(--success, #22c55e) 14%, transparent); color: var(--success, #22c55e); border: 1px solid color-mix(in srgb, var(--success, #22c55e) 35%, transparent); }',
    '.agy-ai-status.err { display: block; background: color-mix(in srgb, var(--error, #ef4444) 14%, transparent); color: var(--error, #ef4444); border: 1px solid color-mix(in srgb, var(--error, #ef4444) 35%, transparent); }',
    '.agy-ai-inline-card {',
    '  width: 100%; box-sizing: border-box;',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  border-radius: var(--radius-lg, 10px); padding: 12px 14px;',
    '  background: var(--card, rgba(128,128,128,0.06));',
    '  display: flex; flex-direction: column; gap: 8px;',
    '}',
    '.agy-ai-presets-row { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }',
    '.agy-ai-preset-chip {',
    '  font-size: var(--text-xs, 11px); padding: 3px 8px; border-radius: 999px; font-weight: 600;',
    '  cursor: pointer; border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.25)));',
    '  background: var(--secondary, rgba(128,128,128,0.08)); color: var(--foreground, inherit); transition: all 0.14s ease;',
    '}',
    '.agy-ai-preset-chip.active {',
    '  border-color: var(--primary, #007acc);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 14%, transparent);',
    '  color: var(--primary, #007acc);',
    '}',
    '.agy-ai-endpoint-preview {',
    '  font-size: var(--text-xs, 10.5px); font-family: var(--font-mono, monospace); padding: 6px 9px;',
    '  border-radius: var(--radius-sm, 6px); color: var(--muted-foreground, #8e8e93);',
    '  background: var(--background, transparent); border: 1px dashed var(--border, rgba(128,128,128,0.25));',
    '  word-break: break-all; line-height: 1.35;',
    '}',
    '.agy-ai-textarea {',
    '  width: 100%; min-height: 58px; padding: 7px 9px; box-sizing: border-box;',
    '  border-radius: var(--radius-md, 7px); border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--background, transparent); color: var(--foreground, inherit); font-size: var(--text-xs, 11.5px);',
    '  font-family: var(--font-mono, monospace); outline: none; resize: vertical;',
    '}',
    '.agy-ai-textarea:focus { border-color: var(--primary, #007acc); }',
    '.agy-ai-failover-bar {',
    '  display: flex; align-items: center; gap: 6px; flex-wrap: wrap;',
    '  padding: 6px 8px; border-radius: var(--radius-md, 7px);',
    '  background: var(--background, rgba(128,128,128,0.05)); border: 1px solid var(--border, rgba(128,128,128,0.18));',
    '}',
    '.agy-ai-check-label { display: inline-flex; align-items: center; gap: 5px; font-size: var(--text-xs, 11.5px); font-weight: 600; cursor: pointer; white-space: nowrap; }',
    '.agy-ai-profiles-list { display: flex; flex-direction: column; gap: 6px; max-height: 230px; overflow-y: auto; }',
    '.agy-ai-profile-card {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  background: var(--background, rgba(128,128,128,0.03)); border-radius: var(--radius-md, 8px); padding: 8px 10px;',
    '  display: flex; flex-direction: column; gap: 6px; cursor: pointer; transition: all 0.14s ease;',
    '}',
    '.agy-ai-profile-card.editing { border-color: var(--primary, #007acc); background: color-mix(in srgb, var(--primary, #007acc) 8%, transparent); }',
    '.agy-ai-profile-card.active-prof { box-shadow: inset 3px 0 0 var(--success, #22c55e); }',
    '.agy-ai-profile-card.disabled-prof { opacity: 0.58; }',
    '.agy-ai-prof-top { display: flex; align-items: center; justify-content: space-between; gap: 6px; min-width: 0; }',
    '.agy-ai-prof-left { display: flex; align-items: center; gap: 6px; min-width: 0; flex: 1; }',
    '.agy-ai-prio {',
    '  font-size: var(--text-xs, 10px); font-weight: 700; padding: 1px 5px; border-radius: 4px;',
    '  background: var(--secondary, rgba(128,128,128,0.18)); flex-shrink: 0;',
    '}',
    '.agy-ai-prof-meta { min-width: 0; flex: 1; }',
    '.agy-ai-prof-name { font-size: var(--text-sm, 12px); font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }',
    '.agy-ai-prof-sub { font-size: var(--text-xs, 10.5px); color: var(--muted-foreground, #8e8e93); font-family: var(--font-mono, monospace); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }',
    '.agy-ai-prof-actions { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }',
    '.agy-ai-pill {',
    '  font-size: var(--text-xs, 10px); font-weight: 700; padding: 2px 6px; border-radius: 999px; white-space: nowrap; flex-shrink: 0;',
    '}',
    '.agy-ai-pill.active { background: color-mix(in srgb, var(--success, #22c55e) 16%, transparent); color: var(--success, #22c55e); border: 1px solid color-mix(in srgb, var(--success, #22c55e) 35%, transparent); }',
    '.agy-ai-pill.ok { background: color-mix(in srgb, var(--primary, #007acc) 14%, transparent); color: var(--primary, #007acc); border: 1px solid color-mix(in srgb, var(--primary, #007acc) 32%, transparent); }',
    '.agy-ai-pill.warn { background: color-mix(in srgb, var(--warning, #f59e0b) 16%, transparent); color: var(--warning, #f59e0b); border: 1px solid color-mix(in srgb, var(--warning, #f59e0b) 35%, transparent); }',
    '.agy-ai-pill.err { background: color-mix(in srgb, var(--error, #ef4444) 16%, transparent); color: var(--error, #ef4444); border: 1px solid color-mix(in srgb, var(--error, #ef4444) 35%, transparent); }',
    '.agy-ai-pill.off { background: var(--secondary, rgba(128,128,128,0.12)); color: var(--muted-foreground, inherit); border: 1px solid var(--border, rgba(128,128,128,0.25)); }',
    '.agy-ai-prof-err { font-size: var(--text-xs, 10.5px); color: var(--error, #ef4444); line-height: 1.3; word-break: break-word; }',
    '.agy-ai-switch-log {',
    '  font-size: var(--text-xs, 11px); padding: 7px 9px; border-radius: var(--radius-md, 7px);',
    '  background: color-mix(in srgb, var(--warning, #f59e0b) 10%, transparent);',
    '  border: 1px solid color-mix(in srgb, var(--warning, #f59e0b) 28%, transparent);',
    '  line-height: 1.4;',
    '}'
  ].join('\n');
  (document.head || document.documentElement).appendChild(style);
}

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
    return 'Mode: Default Google Account (OAuth) — Click to use your own API Keys with multi-profile auto-failover';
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

    // 2. Inject "Use API Key" button next to "To use the agent, please login here" or "Sign In" buttons
    var buttons = document.querySelectorAll('button, a');
    for (var j = 0; j < buttons.length; j++) {
      var btn = buttons[j];
      var txt = (btn.textContent || '').trim();
      if ((txt === 'Sign In' || txt === 'here' || txt === 'Sign in with Google') && btn.parentElement) {
        if (!btn.parentElement.querySelector('[' + LOGIN_BTN_MARKER + ']')) {
          ensureStyles();
          var apiBtn = document.createElement('button');
          apiBtn.type = 'button';
          apiBtn.setAttribute(LOGIN_BTN_MARKER, '1');
          apiBtn.className = 'agy-ai-btn agy-ai-btn-sm';
          apiBtn.style.marginLeft = '8px';
          apiBtn.textContent = 'Use API Key';
          apiBtn.addEventListener('click', function (ev) {
            ev.preventDefault();
            ev.stopPropagation();
            openAiModelsModal();
          });
          btn.parentElement.appendChild(apiBtn);
        }
      }
    }
  } catch (_) {}
}

function installAiModelsMenu() {
  var scheduled = false;
  var observer = new MutationObserver(function () {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(function () {
      scheduled = false;
      scanAndInjectAiMenu();
    });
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

/**
 * patches/ai_models_menu/mcp_plugins_fallback.js
 * Provides a built-in MCP Server Store catalog and Build With Google Plugins
 * fallback when running in Custom AI Key / Gateway mode (where language_server's
 * CodeAssistClient is inactive and returns empty or "Plugins not supported for this auth method").
 */

var FALLBACK_MCP_SERVERS = [
  {
    id: 'context7',
    title: 'Context7',
    description: 'Up-to-date code documentation and API references for any library or framework.',
    link: 'https://context7.com',
    trustLevel: 'verified',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@upstash/context7-mcp']
            },
            variables: []
          }
        }
      }
    }
  },
  {
    id: 'filesystem',
    title: 'Filesystem',
    description: 'Secure file operations with configurable directory access controls.',
    link: 'https://github.com/modelcontextprotocol/servers',
    trustLevel: 'official',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@modelcontextprotocol/server-filesystem', '${ALLOWED_DIR}']
            },
            variables: [
              { name: 'ALLOWED_DIR', description: 'Allowed directory path (e.g. /storage/emulated/0/Documents)', defaultValue: '/storage/emulated/0/Documents', required: true }
            ]
          }
        }
      }
    }
  },
  {
    id: 'sequential-thinking',
    title: 'Sequential Thinking',
    description: 'Dynamic and reflective problem-solving through structured thought sequences.',
    link: 'https://github.com/modelcontextprotocol/servers',
    trustLevel: 'official',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@modelcontextprotocol/server-sequential-thinking']
            },
            variables: []
          }
        }
      }
    }
  },
  {
    id: 'memory',
    title: 'Memory (Knowledge Graph)',
    description: 'Persistent memory using a local knowledge graph across conversations.',
    link: 'https://github.com/modelcontextprotocol/servers',
    trustLevel: 'official',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@modelcontextprotocol/server-memory']
            },
            variables: []
          }
        }
      }
    }
  },
  {
    id: 'github',
    title: 'GitHub',
    description: 'Repository management, file operations, issues, pull requests, and code search.',
    link: 'https://github.com/github/github-mcp-server',
    trustLevel: 'verified',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@modelcontextprotocol/server-github'],
              env: { GITHUB_PERSONAL_ACCESS_TOKEN: '${GITHUB_PERSONAL_ACCESS_TOKEN}' }
            },
            variables: [
              { name: 'GITHUB_PERSONAL_ACCESS_TOKEN', description: 'GitHub Personal Access Token', required: true, isSecret: true }
            ]
          }
        }
      }
    }
  },
  {
    id: 'fetch',
    title: 'Fetch',
    description: 'Web content fetching and conversion to markdown for efficient LLM usage.',
    link: 'https://github.com/modelcontextprotocol/servers',
    trustLevel: 'official',
    configuration: {
      case: 'local',
      value: {
        commands: {
          uvx: {
            template: {
              command: 'uvx',
              args: ['mcp-server-fetch']
            },
            variables: []
          }
        }
      }
    }
  },
  {
    id: 'playwright',
    title: 'Playwright',
    description: 'Browser automation and web scraping using Playwright accessibility snapshots.',
    link: 'https://github.com/microsoft/playwright-mcp',
    trustLevel: 'verified',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@playwright/mcp@latest']
            },
            variables: []
          }
        }
      }
    }
  },
  {
    id: 'sqlite',
    title: 'SQLite',
    description: 'Database interaction, schema inspection, and business intelligence on SQLite files.',
    link: 'https://github.com/modelcontextprotocol/servers',
    trustLevel: 'official',
    configuration: {
      case: 'local',
      value: {
        commands: {
          uvx: {
            template: {
              command: 'uvx',
              args: ['mcp-server-sqlite', '--db-path', '${DB_PATH}']
            },
            variables: [
              { name: 'DB_PATH', description: 'Path to SQLite database file', required: true }
            ]
          }
        }
      }
    }
  },
  {
    id: 'postgres',
    title: 'PostgreSQL',
    description: 'Read-only database access with schema inspection and SQL query execution.',
    link: 'https://github.com/modelcontextprotocol/servers',
    trustLevel: 'official',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@modelcontextprotocol/server-postgres', '${POSTGRES_URL}']
            },
            variables: [
              { name: 'POSTGRES_URL', description: 'PostgreSQL connection string (postgresql://...)', required: true, isSecret: true }
            ]
          }
        }
      }
    }
  },
  {
    id: 'firebase',
    title: 'Firebase',
    description: 'Manage Firebase projects, Firestore, Auth, Hosting, and Cloud Functions.',
    link: 'https://firebase.google.com/docs/cli/mcp-server',
    trustLevel: 'official',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', 'firebase-tools@latest', 'experimental:mcp']
            },
            variables: []
          }
        }
      }
    }
  },
  {
    id: 'supabase',
    title: 'Supabase',
    description: 'Connect to Supabase projects for database queries, migrations, and Edge Functions.',
    link: 'https://supabase.com/docs/guides/getting-started/mcp',
    trustLevel: 'verified',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@supabase/mcp-server-supabase@latest', '--access-token', '${SUPABASE_ACCESS_TOKEN}']
            },
            variables: [
              { name: 'SUPABASE_ACCESS_TOKEN', description: 'Supabase Personal Access Token', required: true, isSecret: true }
            ]
          }
        }
      }
    }
  },
  {
    id: 'brave-search',
    title: 'Brave Search',
    description: 'Web and local search using the Brave Search API.',
    link: 'https://github.com/modelcontextprotocol/servers',
    trustLevel: 'verified',
    configuration: {
      case: 'local',
      value: {
        commands: {
          npx: {
            template: {
              command: 'npx',
              args: ['-y', '@modelcontextprotocol/server-brave-search'],
              env: { BRAVE_API_KEY: '${BRAVE_API_KEY}' }
            },
            variables: [
              { name: 'BRAVE_API_KEY', description: 'Brave Search API Key', required: true, isSecret: true }
            ]
          }
        }
      }
    }
  },
  {
    id: 'notion',
    title: 'Notion',
    description: 'Search, read, and update Notion pages and databases.',
    link: 'https://developers.notion.com/docs/mcp',
    trustLevel: 'verified',
    configuration: {
      case: 'remote',
      value: {
        template: {
          serverUrl: 'https://mcp.notion.com/mcp'
        }
      }
    }
  },
  {
    id: 'linear',
    title: 'Linear',
    description: 'Create, search, and manage Linear issues, projects, and cycles.',
    link: 'https://linear.app/docs/mcp',
    trustLevel: 'verified',
    configuration: {
      case: 'remote',
      value: {
        template: {
          serverUrl: 'https://mcp.linear.app/mcp'
        }
      }
    }
  }
];

var FALLBACK_BWG_PLUGINS = [
  {
    plugin: {
      uid: 'gemini-api-dev',
      name: 'Gemini API & AI Studio',
      description: 'Best practices, SDK references, and structured output guides for Google Gemini APIs.'
    }
  },
  {
    plugin: {
      uid: 'android-developer',
      name: 'Android & Jetpack Compose',
      description: 'Android architecture, Gradle, Jetpack Compose, and ADB/Shizuku development skills.'
    }
  },
  {
    plugin: {
      uid: 'firebase-developer',
      name: 'Firebase Developer',
      description: 'Skills and guidelines for Firestore, Firebase Auth, Cloud Functions, and Hosting.'
    }
  },
  {
    plugin: {
      uid: 'google-cloud-run',
      name: 'Google Cloud Run',
      description: 'Containerize, deploy, and troubleshoot services on Google Cloud Run.'
    }
  },
  {
    plugin: {
      uid: 'flutter-developer',
      name: 'Flutter Developer',
      description: 'Cross-platform mobile UI and state management best practices for Flutter.'
    }
  }
];

window.__agMcpPluginsFallback = {
  getAvailableCascadePlugins: function (req) {
    var q = (req && req.searchQuery ? String(req.searchQuery) : '').trim().toLowerCase();
    var filtered = !q
      ? FALLBACK_MCP_SERVERS
      : FALLBACK_MCP_SERVERS.filter(function (item) {
          return (
            item.title.toLowerCase().indexOf(q) !== -1 ||
            item.id.toLowerCase().indexOf(q) !== -1 ||
            item.description.toLowerCase().indexOf(q) !== -1
          );
        });
    return { plugins: filtered };
  },
  getBuildWithGooglePlugins: function () {
    return { plugins: FALLBACK_BWG_PLUGINS };
  },
  installPluginLocally: function (uid) {
    var match = null;
    for (var i = 0; i < FALLBACK_BWG_PLUGINS.length; i++) {
      if (FALLBACK_BWG_PLUGINS[i].plugin.uid === uid) {
        match = FALLBACK_BWG_PLUGINS[i].plugin;
        break;
      }
    }
    var name = match ? match.name : uid;
    var desc = match ? match.description : '';
    if (window.Android && typeof window.Android.installLocalPlugin === 'function') {
      var resStr = window.Android.installLocalPlugin(getBridgeToken(), uid, name, desc);
      var res = JSON.parse(resStr || '{}');
      if (!res.ok) {
        throw new Error(res.error || 'Failed to install local plugin');
      }
      return {};
    }
    throw new Error('Android local plugin bridge unavailable');
  },
  removePluginLocally: function (uid) {
    if (window.Android && typeof window.Android.removeLocalPlugin === 'function') {
      var resStr = window.Android.removeLocalPlugin(getBridgeToken(), uid);
      var res = JSON.parse(resStr || '{}');
      if (!res.ok) {
        throw new Error(res.error || 'Failed to remove local plugin');
      }
      return {};
    }
    throw new Error('Android local plugin bridge unavailable');
  }
};

/**
 * patches/ai_models_menu/public-api.js - Public API for opening the AI Models & API Key menu.
 */

window.__agAiModels = {
  __installed: true,
  openModal: openAiModelsModal,
  closeModal: closeAiModelsModal,
  getConfig: loadAiConfig,
  saveConfig: saveAiConfigToBridge,
  getHealth: getAiProfileHealthFromBridge,
  resetHealth: resetAiProfileHealthViaBridge
};

window.__agOpenAiModelsModal = openAiModelsModal;


})();
