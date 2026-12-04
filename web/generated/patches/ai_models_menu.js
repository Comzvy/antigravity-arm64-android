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

function formatDurationHuman(ms) {
  var totalSec = Math.max(1, Math.ceil(Number(ms || 0) / 1000));
  if (totalSec >= 3600) {
    var hours = Math.floor(totalSec / 3600);
    var mins = Math.floor((totalSec % 3600) / 60);
    return mins > 0 ? (hours + 'h ' + mins + 'm') : (hours + 'h');
  }
  if (totalSec >= 60) {
    var m = Math.floor(totalSec / 60);
    var s = totalSec % 60;
    return s > 0 ? (m + 'm ' + s + 's') : (m + 'm');
  }
  return totalSec + 's';
}

var pendingProfileTests = {};
var profileTestSeq = 0;

window.__onAgAiProfileTestResult = function (requestId, res) {
  var key = String(requestId || '');
  var entry = pendingProfileTests[key];
  if (!entry) return;
  delete pendingProfileTests[key];
  if (entry.timer) clearTimeout(entry.timer);
  try {
    var parsed = (typeof res === 'string') ? JSON.parse(res) : (res || { ok: false, error: 'Empty response' });
    entry.resolve(parsed);
  } catch (e) {
    entry.resolve({ ok: false, error: String(e && e.message ? e.message : e) });
  }
};

function testAiProfileAsyncViaBridge(profileId, providerId, baseUrl, apiKey, wireProtocol) {
  return new Promise(function (resolve) {
    try {
      if (window.Android && typeof window.Android.testAiProfileAsync === 'function') {
        var reqId = 'pt_' + (++profileTestSeq) + '_' + Date.now();
        var timer = setTimeout(function () {
          if (pendingProfileTests[reqId]) {
            delete pendingProfileTests[reqId];
            resolve({ ok: false, error: 'Profile test timed out after 30s.' });
          }
        }, 30000);
        pendingProfileTests[reqId] = { resolve: resolve, timer: timer };
        window.Android.testAiProfileAsync(
          getBridgeToken(),
          reqId,
          String(profileId || ''),
          String(providerId || ''),
          String(baseUrl || ''),
          String(apiKey || ''),
          String(wireProtocol || 'openai')
        );
        return;
      }
      if (window.Android && typeof window.Android.testAiProfile === 'function') {
        setTimeout(function () {
          try {
            var syncRes = window.Android.testAiProfile(
              getBridgeToken(),
              String(profileId || ''),
              String(providerId || ''),
              String(baseUrl || ''),
              String(apiKey || ''),
              String(wireProtocol || 'openai')
            );
            resolve(JSON.parse(syncRes || '{"ok":false,"error":"Empty response"}'));
          } catch (e) {
            resolve({ ok: false, error: String(e && e.message ? e.message : e) });
          }
        }, 20);
        return;
      }
    } catch (e) {
      resolve({ ok: false, error: String(e && e.message ? e.message : e) });
      return;
    }
    fetchProviderModelsFromBridge(providerId, baseUrl, apiKey, wireProtocol).then(resolve);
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

function beginGoogleSignInViaBridge() {
  try {
    if (window.Android && typeof window.Android.beginAddGoogleAccount === 'function') {
      window.Android.beginAddGoogleAccount(getBridgeToken());
      return true;
    }
  } catch (_) {}
  return false;
}

function enterLocalByokModeViaBridge() {
  try {
    if (window.Android && typeof window.Android.enterLocalByokMode === 'function') {
      return Boolean(window.Android.enterLocalByokMode(getBridgeToken()));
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
    '  width: 100%; max-width: 620px; max-height: min(calc(var(--agy-vvh, 100vh) - 20px), 760px);',
    '  background: var(--background, #101010); color: var(--foreground, #cccccc);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.25)));',
    '  border-radius: var(--radius-xl, 12px); box-shadow: 0 18px 44px rgba(0, 0, 0, 0.42);',
    '  display: flex; flex-direction: column; overflow: hidden;',
    '  font-family: inherit;',
    '}',
    '.agy-ai-shell { display: flex; flex-direction: column; flex: 1; min-height: 0; overflow: hidden; }',
    '@media (max-width: 640px) {',
    '  .agy-ai-backdrop { align-items: flex-end; padding: 0; }',
    '  .agy-ai-modal {',
    '    max-width: 100%; max-height: calc(var(--agy-vvh, 100vh) - 10px);',
    '    border-radius: var(--radius-2xl, 16px) var(--radius-2xl, 16px) 0 0; border-bottom: none;',
    '  }',
    '}',
    '.agy-ai-header {',
    '  padding: 6px 14px 10px 14px; border-bottom: 1px solid var(--border, rgba(128,128,128,0.18));',
    '  display: flex; flex-direction: column; gap: 8px;',
    '}',
    '.agy-ai-tabs {',
    '  display: grid; grid-template-columns: repeat(3, 1fr); gap: 4px;',
    '  background: var(--secondary, rgba(128,128,128,0.12)); padding: 3px;',
    '  border-radius: var(--radius-lg, 10px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.18)));',
    '}',
    '.agy-ai-tab {',
    '  border: 1px solid transparent; background: transparent;',
    '  color: var(--muted-foreground, #8e8e93); font-family: inherit;',
    '  height: 29px; padding: 0 6px; border-radius: var(--radius-md, 7px);',
    '  font-size: var(--text-xs, 11.5px); font-weight: 600; line-height: 1.2;',
    '  cursor: pointer; transition: all 0.14s ease; text-align: center;',
    '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; min-width: 0;',
    '}',
    '.agy-ai-tab.active {',
    '  background: var(--background, #181818); color: var(--foreground, #ffffff);',
    '  border-color: var(--card-border, var(--border, rgba(128,128,128,0.28)));',
    '  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.22);',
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
    '.agy-ai-profiles-list { display: flex; flex-direction: column; gap: 6px; }',
    '.agy-ai-profile-card {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  background: var(--background, rgba(128,128,128,0.03)); border-radius: var(--radius-md, 8px); padding: 8px 10px;',
    '  display: flex; flex-direction: column; gap: 6px; cursor: pointer; transition: all 0.14s ease;',
    '}',
    '.agy-ai-profile-card.editing { border-color: var(--primary, #007acc); background: color-mix(in srgb, var(--primary, #007acc) 8%, transparent); }',
    '.agy-ai-profile-card.active-prof { box-shadow: inset 3px 0 0 var(--success, #22c55e); }',
    '.agy-ai-profile-card.disabled-prof { opacity: 0.58; }',
    '.agy-ai-prof-card-exhausted {',
    '  border-color: color-mix(in srgb, var(--error, #ef4444) 42%, transparent);',
    '  background: color-mix(in srgb, var(--error, #ef4444) 5%, transparent);',
    '}',
    '.agy-ai-prof-summary {',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;',
    '  padding: 7px 10px; border-radius: var(--radius-md, 7px);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  background: var(--background, rgba(128,128,128,0.04));',
    '}',
    '.agy-orch-card {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  border-radius: var(--radius-lg, 10px); padding: 12px; display: flex; flex-direction: column; gap: 10px;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '}',
    '.agy-orch-flow { display: flex; flex-direction: column; gap: 8px; }',
    '.agy-orch-slot {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.2)));',
    '  border-radius: var(--radius-md, 8px); padding: 9px 10px; display: flex; flex-direction: column; gap: 6px;',
    '  background: var(--background, rgba(128,128,128,0.03));',
    '}',
    '.agy-orch-slot-head { display: flex; align-items: center; justify-content: space-between; gap: 6px; flex-wrap: wrap; }',
    '.agy-orch-src-badge {',
    '  font-size: var(--text-xs, 10px); font-weight: 700; padding: 2px 7px; border-radius: 999px; white-space: nowrap;',
    '  border: 1px solid var(--border, rgba(128,128,128,0.28)); color: var(--muted-foreground, #8e8e93);',
    '}',
    '.agy-orch-src-badge.google {',
    '  color: var(--primary, #007acc);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 12%, transparent);',
    '  border-color: color-mix(in srgb, var(--primary, #007acc) 35%, transparent);',
    '}',
    '.agy-orch-src-badge.byok {',
    '  color: var(--success, #22c55e);',
    '  background: color-mix(in srgb, var(--success, #22c55e) 12%, transparent);',
    '  border-color: color-mix(in srgb, var(--success, #22c55e) 35%, transparent);',
    '}',
    '.agy-orch-swap-row { display: flex; align-items: center; justify-content: center; gap: 8px; }',
    '.agy-orch-presets { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }',
    '.agy-orch-summary {',
    '  display: flex; flex-direction: column; gap: 6px; padding: 9px 10px;',
    '  border-radius: var(--radius-md, 8px);',
    '  border: 1px solid color-mix(in srgb, var(--success, #22c55e) 32%, transparent);',
    '  background: color-mix(in srgb, var(--success, #22c55e) 7%, transparent);',
    '}',
    '.agy-orch-summary-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; min-width: 0; }',
    '.agy-orch-summary-role {',
    '  font-size: var(--text-xs, 11px); font-weight: 700; color: var(--muted-foreground, #8e8e93);',
    '  min-width: 58px; flex-shrink: 0;',
    '}',
    '.agy-orch-summary-val {',
    '  font-size: var(--text-xs, 11.5px); font-weight: 600; flex: 1; min-width: 0;',
    '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;',
    '}',
    '.agy-orch-not-chat {',
    '  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;',
    '  padding: 8px 10px; border-radius: var(--radius-md, 8px);',
    '  border: 1px solid color-mix(in srgb, var(--warning, #f59e0b) 35%, transparent);',
    '  background: color-mix(in srgb, var(--warning, #f59e0b) 10%, transparent);',
    '  font-size: var(--text-xs, 11.5px); line-height: 1.35;',
    '}',
    '.agy-orch-disabled-note {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.22)));',
    '  border-radius: var(--radius-lg, 10px); padding: 12px; display: flex; flex-direction: column; gap: 10px;',
    '  background: var(--card, rgba(128,128,128,0.04));',
    '}',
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
    '}',
    '.agy-ai-picker-btn {',
    '  flex: 1 1 160px; min-width: min(100%, 140px); height: 32px; padding: 0 10px; box-sizing: border-box;',
    '  border-radius: var(--radius-md, 7px); border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.26)));',
    '  background: var(--background, transparent); color: var(--foreground, inherit);',
    '  font-size: var(--text-sm, 12px); font-weight: 500; font-family: inherit;',
    '  display: inline-flex; align-items: center; justify-content: space-between; gap: 8px;',
    '  cursor: pointer; text-align: left; transition: border-color 0.14s ease, background 0.14s ease;',
    '}',
    '.agy-ai-picker-btn:hover, .agy-ai-picker-btn:focus-visible { border-color: var(--primary, #007acc); outline: none; }',
    '.agy-ai-picker-btn.sm { height: 28px; padding: 0 8px; font-size: var(--text-xs, 11px); min-width: 105px; }',
    '.agy-ai-picker-btn.full { width: 100%; flex: 0 0 auto; }',
    '.agy-ai-picker-val { flex: 1; min-width: 0; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }',
    '.agy-ai-picker-chev { flex-shrink: 0; opacity: 0.65; display: inline-flex; align-items: center; }',
    '.agy-proto-seg {',
    '  display: grid; grid-template-columns: repeat(3, 1fr); gap: 5px; width: 100%;',
    '}',
    '.agy-proto-opt {',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.24)));',
    '  background: var(--background, rgba(128,128,128,0.03)); color: var(--foreground, inherit);',
    '  border-radius: var(--radius-md, 7px); padding: 6px 6px; cursor: pointer; font-family: inherit;',
    '  display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 1px;',
    '  text-align: center; transition: all 0.14s ease; min-width: 0;',
    '}',
    '.agy-proto-opt.active {',
    '  border-color: var(--primary, #007acc);',
    '  background: color-mix(in srgb, var(--primary, #007acc) 12%, transparent);',
    '}',
    '.agy-proto-name { font-size: var(--text-xs, 11.5px); font-weight: 600; line-height: 1.25; }',
    '.agy-proto-opt.active .agy-proto-name { color: var(--primary, #007acc); }',
    '.agy-proto-path { font-size: var(--text-xs, 10px); color: var(--muted-foreground, #8e8e93); font-family: var(--font-mono, monospace); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 100%; }',
    '.agy-picker-backdrop {',
    '  position: fixed; inset: 0; z-index: 100005; background: rgba(0, 0, 0, 0.45);',
    '  backdrop-filter: blur(3px); -webkit-backdrop-filter: blur(3px);',
    '  display: flex; align-items: flex-end; justify-content: center; padding: 0; box-sizing: border-box;',
    '}',
    '.agy-picker-sheet {',
    '  width: 100%; max-width: 460px; max-height: min(calc(var(--agy-vvh, 100vh) - 24px), 600px);',
    '  background: var(--background, #101010); color: var(--foreground, #cccccc);',
    '  border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.24)));',
    '  border-radius: var(--radius-2xl, 18px) var(--radius-2xl, 18px) 0 0; border-bottom: none;',
    '  box-shadow: 0 18px 48px rgba(0, 0, 0, 0.42);',
    '  display: flex; flex-direction: column; overflow: hidden; font-family: inherit;',
    '}',
    '@media (min-width: 641px) {',
    '  .agy-picker-backdrop { align-items: center; padding: 16px; }',
    '  .agy-picker-sheet { border-radius: var(--radius-xl, 14px); border-bottom: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.24))); }',
    '}',
    '.agy-picker-head {',
    '  padding: 4px 16px 10px 16px; border-bottom: 1px solid var(--border, rgba(128,128,128,0.16));',
    '  display: flex; flex-direction: column; gap: 6px;',
    '}',
    '.agy-picker-title { font-size: var(--text-base, 14px); font-weight: 600; line-height: 1.3; }',
    '.agy-picker-sub { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); line-height: 1.35; }',
    '.agy-picker-search {',
    '  width: 100%; height: 32px; padding: 0 10px; box-sizing: border-box;',
    '  border-radius: var(--radius-md, 8px); border: 1px solid var(--card-border, var(--border, rgba(128,128,128,0.24)));',
    '  background: var(--card, rgba(128,128,128,0.06)); color: var(--foreground, inherit);',
    '  font-size: var(--text-sm, 12px); font-family: inherit; outline: none;',
    '}',
    '.agy-picker-search:focus { border-color: var(--primary, #007acc); }',
    '.agy-picker-list {',
    '  flex: 1; overflow-y: auto; -webkit-overflow-scrolling: touch;',
    '  padding: 6px 8px calc(12px + env(safe-area-inset-bottom, 0px)) 8px;',
    '  display: flex; flex-direction: column; gap: 2px;',
    '}',
    '.agy-picker-group {',
    '  padding: 8px 10px 4px 10px; font-size: var(--text-xs, 11px); font-weight: 600;',
    '  color: var(--muted-foreground, #8e8e93); letter-spacing: 0.01em;',
    '}',
    '.agy-picker-sep { height: 1px; background: var(--border, rgba(128,128,128,0.16)); margin: 6px 8px; }',
    '.agy-picker-item {',
    '  width: 100%; border: 1px solid transparent; background: transparent;',
    '  color: var(--foreground, inherit); font-family: inherit; padding: 9px 10px;',
    '  border-radius: var(--radius-md, 9px); cursor: pointer;',
    '  display: flex; align-items: center; justify-content: space-between; gap: 10px;',
    '  text-align: left; transition: background 0.12s ease; box-sizing: border-box;',
    '}',
    '.agy-picker-item:hover { background: var(--secondary, rgba(128,128,128,0.1)); }',
    '.agy-picker-item.selected {',
    '  background: color-mix(in srgb, var(--primary, #007acc) 12%, transparent);',
    '  border-color: color-mix(in srgb, var(--primary, #007acc) 28%, transparent);',
    '}',
    '.agy-picker-item-main { min-width: 0; flex: 1; display: flex; flex-direction: column; gap: 2px; }',
    '.agy-picker-item-label { font-size: var(--text-sm, 13px); font-weight: 500; line-height: 1.3; word-break: break-word; }',
    '.agy-picker-item-sub { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); line-height: 1.3; word-break: break-word; }',
    '.agy-picker-item-right { display: inline-flex; align-items: center; gap: 6px; flex-shrink: 0; }',
    '.agy-picker-check { color: var(--primary, #007acc); font-weight: 700; font-size: 14px; line-height: 1; }',
    '.agy-picker-effort-hint { font-size: var(--text-xs, 11px); color: var(--muted-foreground, #8e8e93); font-weight: 500; white-space: nowrap; }',
    '.agy-picker-arrow { font-size: 15px; color: var(--muted-foreground, #8e8e93); line-height: 1; font-weight: 600; }',
    '.agy-picker-back-row { display: flex; align-items: center; gap: 6px; width: 100%; min-width: 0; }',
    '.agy-picker-back-btn {',
    '  border: none; background: transparent; color: var(--foreground, inherit); font-family: inherit;',
    '  padding: 4px 8px 4px 2px; border-radius: var(--radius-md, 7px); cursor: pointer;',
    '  display: inline-flex; align-items: center; gap: 8px; font-size: var(--text-base, 14px);',
    '  font-weight: 600; min-width: 0; flex: 1; text-align: left;',
    '}',
    '.agy-picker-back-btn:hover { background: var(--secondary, rgba(128,128,128,0.1)); }',
    '.agy-picker-effort-item { padding: 12px 14px; }',
    '.agy-picker-effort-item .agy-picker-item-label { font-size: var(--text-base, 14px); }',
    '.agy-picker-empty { text-align: center; padding: 20px 12px; font-size: var(--text-sm, 12px); color: var(--muted-foreground, #8e8e93); }'
  ].join('\n');
  (document.head || document.documentElement).appendChild(style);
}

/**
 * patches/ai_models_menu/modal.js - Multi-Profile AI Models, Auto-Failover & Hybrid Orchestrator Sheet.
 */

var activeModalEl = null;
var activeModalCleanup = null;
var activePickerCleanup = null;

function closeOptionPicker() {
  if (typeof activePickerCleanup === 'function') {
    try { activePickerCleanup(); } catch (_) {}
    activePickerCleanup = null;
  }
}

window.__agCloseOptionPicker = closeOptionPicker;

function createPickerButton(opts) {
  var btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'agy-ai-picker-btn'
    + (opts.compact ? ' sm' : '')
    + (opts.fullWidth ? ' full' : '');
  if (opts.title) btn.title = opts.title;

  var valSpan = document.createElement('span');
  valSpan.className = 'agy-ai-picker-val';
  valSpan.textContent = opts.label || '';
  btn.appendChild(valSpan);

  if (opts.badge) {
    var bSpan = document.createElement('span');
    bSpan.className = opts.badgeCls || 'agy-orch-src-badge';
    bSpan.textContent = opts.badge;
    btn.appendChild(bSpan);
  }

  var chev = document.createElement('span');
  chev.className = 'agy-ai-picker-chev';
  chev.innerHTML = '<svg width="12" height="12" viewBox="0 0 12 12" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="M3 4.5L6 7.5L9 4.5"/></svg>';
  btn.appendChild(chev);

  if (typeof opts.onClick === 'function') {
    btn.addEventListener('click', opts.onClick);
  }
  return btn;
}

function openOptionSheet(config) {
  ensureStyles();
  closeOptionPicker();

  var pBackdrop = document.createElement('div');
  pBackdrop.className = 'agy-picker-backdrop';

  var pSheet = document.createElement('div');
  pSheet.className = 'agy-picker-sheet';
  pSheet.setAttribute('role', 'dialog');
  pSheet.setAttribute('aria-label', config.title || 'Select option');

  var pHandle = document.createElement('div');
  pHandle.className = 'agy-sheet-handle';
  pHandle.setAttribute('aria-label', 'Swipe down to dismiss');
  var pPill = document.createElement('div');
  pPill.className = 'agy-sheet-handle-pill';
  pHandle.appendChild(pPill);
  pSheet.appendChild(pHandle);

  var pHead = document.createElement('div');
  pHead.className = 'agy-picker-head';
  var pTitle = document.createElement('div');
  pTitle.className = 'agy-picker-title';
  pTitle.textContent = config.title || 'Select option';

  var groups = Array.isArray(config.groups) ? config.groups : [];
  var totalItems = 0;
  groups.forEach(function (g) {
    if (g && Array.isArray(g.items)) totalItems += g.items.length;
  });

  var activeDrill = null;
  var query = '';
  var sInput = null;
  if (config.searchable || totalItems >= 8) {
    sInput = document.createElement('input');
    sInput.type = 'text';
    sInput.className = 'agy-picker-search';
    sInput.placeholder = config.searchPlaceholder || 'Filter options...';
    sInput.addEventListener('input', function (e) {
      query = (e.target.value || '').trim().toLowerCase();
      renderList();
    });
  }

  function renderHeader() {
    pHead.innerHTML = '';
    if (activeDrill) {
      var backRow = document.createElement('div');
      backRow.className = 'agy-picker-back-row';

      var backBtn = document.createElement('button');
      backBtn.type = 'button';
      backBtn.className = 'agy-picker-back-btn';
      backBtn.innerHTML = '<svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M10 3.5L5.5 8L10 12.5"/></svg>';
      var backTxt = document.createElement('span');
      backTxt.style.overflow = 'hidden';
      backTxt.style.textOverflow = 'ellipsis';
      backTxt.style.whiteSpace = 'nowrap';
      backTxt.textContent = activeDrill.childTitle || activeDrill.label || 'Options';
      backBtn.appendChild(backTxt);
      backBtn.addEventListener('click', function () {
        activeDrill = null;
        renderSheet();
      });
      backRow.appendChild(backBtn);

      if (activeDrill.badge) {
        var hdrBadge = document.createElement('span');
        hdrBadge.className = activeDrill.badgeCls || 'agy-orch-src-badge';
        hdrBadge.textContent = activeDrill.badge;
        backRow.appendChild(hdrBadge);
      }
      pHead.appendChild(backRow);
      return;
    }

    pHead.appendChild(pTitle);
    if (config.subtitle) {
      var pSub = document.createElement('div');
      pSub.className = 'agy-picker-sub';
      pSub.textContent = config.subtitle;
      pHead.appendChild(pSub);
    }
    if (sInput) {
      pHead.appendChild(sInput);
    }
  }
  pSheet.appendChild(pHead);

  var pList = document.createElement('div');
  pList.className = 'agy-picker-list';
  pSheet.appendChild(pList);

  pBackdrop.appendChild(pSheet);

  var pSwipe = null;
  var closed = false;
  function finishClose() {
    if (closed) return;
    closed = true;
    if (pSwipe && typeof pSwipe.destroy === 'function') {
      try { pSwipe.destroy(); } catch (_) {}
    }
    if (pBackdrop.parentNode) {
      pBackdrop.parentNode.removeChild(pBackdrop);
    }
    if (activePickerCleanup === handlePickerClose) {
      activePickerCleanup = null;
    }
  }

  function dismissPicker() {
    if (closed) return;
    if (pSwipe && typeof pSwipe.dismissAnimated === 'function') {
      pSwipe.dismissAnimated();
    } else {
      finishClose();
    }
  }

  function handlePickerClose() {
    if (activeDrill && !closed) {
      activeDrill = null;
      renderSheet();
      return;
    }
    finishClose();
  }

  activePickerCleanup = handlePickerClose;
  pSwipe = (typeof window.__agAttachSwipeDismiss === 'function')
    ? window.__agAttachSwipeDismiss(pBackdrop, pSheet, finishClose, {
        scrollSelector: '.agy-picker-list',
        headerSelector: '.agy-picker-head',
        handleEl: pHandle
      })
    : null;

  pBackdrop.addEventListener('click', function (ev) {
    if (ev.target === pBackdrop) {
      dismissPicker();
    }
  });

  var curStr = config.value !== undefined && config.value !== null ? String(config.value) : '';

  function renderList() {
    pList.innerHTML = '';
    if (activeDrill && Array.isArray(activeDrill.children)) {
      activeDrill.children.forEach(function (ch) {
        var isChildSel = String(ch.value) === curStr;
        var cBtn = document.createElement('button');
        cBtn.type = 'button';
        cBtn.className = 'agy-picker-item agy-picker-effort-item' + (isChildSel ? ' selected' : '');

        var main = document.createElement('div');
        main.className = 'agy-picker-item-main';
        var lbl = document.createElement('div');
        lbl.className = 'agy-picker-item-label';
        lbl.textContent = ch.label || '';
        main.appendChild(lbl);
        if (ch.sub) {
          var subEl = document.createElement('div');
          subEl.className = 'agy-picker-item-sub';
          subEl.textContent = ch.sub;
          main.appendChild(subEl);
        }
        cBtn.appendChild(main);

        if (isChildSel) {
          var chk = document.createElement('span');
          chk.className = 'agy-picker-check';
          chk.textContent = '✓';
          cBtn.appendChild(chk);
        }

        cBtn.addEventListener('click', function () {
          dismissPicker();
          if (typeof config.onSelect === 'function') {
            config.onSelect(ch.value, ch);
          }
        });
        pList.appendChild(cBtn);
      });
      return;
    }

    var renderedGroups = 0;
    groups.forEach(function (g) {
      if (!g || !Array.isArray(g.items)) return;
      var filtered = !query
        ? g.items
        : g.items.filter(function (it) {
            var childHay = Array.isArray(it.children)
              ? it.children.map(function (c) { return c.label || ''; }).join(' ')
              : '';
            var hay = ((it.label || '') + ' ' + (it.sub || '') + ' ' + childHay).toLowerCase();
            return hay.indexOf(query) !== -1;
          });
      if (filtered.length === 0) return;

      if (renderedGroups > 0) {
        var sep = document.createElement('div');
        sep.className = 'agy-picker-sep';
        pList.appendChild(sep);
      }
      renderedGroups++;

      if (g.label) {
        var gHdr = document.createElement('div');
        gHdr.className = 'agy-picker-group';
        gHdr.textContent = g.label;
        pList.appendChild(gHdr);
      }

      filtered.forEach(function (it) {
        var hasChildren = Array.isArray(it.children) && it.children.length >= 2;
        var matchedChild = hasChildren
          ? it.children.find(function (c) { return String(c.value) === curStr; })
          : null;
        var isSel = hasChildren ? Boolean(matchedChild) : (String(it.value) === curStr);

        var rowBtn = document.createElement('button');
        rowBtn.type = 'button';
        rowBtn.className = 'agy-picker-item' + (isSel ? ' selected' : '');

        var main = document.createElement('div');
        main.className = 'agy-picker-item-main';
        var lbl = document.createElement('div');
        lbl.className = 'agy-picker-item-label';
        lbl.textContent = it.label || '';
        main.appendChild(lbl);
        if (it.sub) {
          var subEl = document.createElement('div');
          subEl.className = 'agy-picker-item-sub';
          subEl.textContent = it.sub;
          main.appendChild(subEl);
        }
        rowBtn.appendChild(main);

        var rightHint = hasChildren ? ((matchedChild && matchedChild.label) || it.effortHint || '') : '';
        if (rightHint || it.badge || isSel || hasChildren) {
          var rWrap = document.createElement('div');
          rWrap.className = 'agy-picker-item-right';
          if (rightHint) {
            var eSpan = document.createElement('span');
            eSpan.className = 'agy-picker-effort-hint';
            eSpan.textContent = rightHint;
            rWrap.appendChild(eSpan);
          }
          if (it.badge) {
            var bdg = document.createElement('span');
            bdg.className = it.badgeCls || 'agy-orch-src-badge';
            bdg.textContent = it.badge;
            rWrap.appendChild(bdg);
          }
          if (hasChildren) {
            var arr = document.createElement('span');
            arr.className = 'agy-picker-arrow';
            arr.textContent = '›';
            rWrap.appendChild(arr);
          } else if (isSel) {
            var chk = document.createElement('span');
            chk.className = 'agy-picker-check';
            chk.textContent = '✓';
            rWrap.appendChild(chk);
          }
          rowBtn.appendChild(rWrap);
        }

        rowBtn.addEventListener('click', function () {
          if (hasChildren) {
            activeDrill = it;
            renderSheet();
            return;
          }
          dismissPicker();
          if (typeof config.onSelect === 'function') {
            config.onSelect(it.value, it);
          }
        });
        pList.appendChild(rowBtn);
      });
    });

    if (renderedGroups === 0) {
      var emptyEl = document.createElement('div');
      emptyEl.className = 'agy-picker-empty';
      emptyEl.textContent = 'No matching options';
      pList.appendChild(emptyEl);
    }
  }

  function renderSheet() {
    renderHeader();
    renderList();
    pList.scrollTop = 0;
  }

  renderSheet();
  document.body.appendChild(pBackdrop);
}

function closeAiModelsModal() {
  closeOptionPicker();
  activeModalSwitchListener = null;
  if (typeof activeModalCleanup === 'function') {
    try { activeModalCleanup(); } catch (_) {}
    activeModalCleanup = null;
  }
  if (activeModalEl && activeModalEl.parentNode) {
    activeModalEl.parentNode.removeChild(activeModalEl);
  }
  activeModalEl = null;
}

function openAiModelsModal(initialProvider, initialTab) {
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

  if (!hybridMode && !cfg.enabled) {
    // No-Login BYOK: go straight to key setup instead of a misleading "Google Account" state.
    cfg.enabled = true;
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

  var activeTab = 'profiles';
  if (initialTab === 'orchestrator') {
    activeTab = 'orchestrator';
  } else if (initialTab === 'edit' || (initialProvider && PROVIDER_META[initialProvider])) {
    activeTab = 'edit';
  }

  var showKey = false;
  var showCustomHeaders = false;
  var showProviderPicker = false;
  var modelFilterQuery = '';
  var statusMsg = '';
  var statusType = '';
  var isSaving = false;
  var isFetching = false;
  var isTestingAll = false;
  var isApplyingOrch = false;
  var profilesDirty = false;
  var orchDraft = { initialized: false, plannerVal: 0, executorVal: 0 };

  var backdrop = document.createElement('div');
  backdrop.className = 'agy-ai-backdrop';

  var modal = document.createElement('div');
  modal.className = 'agy-ai-modal';
  modal.setAttribute('role', 'dialog');
  modal.setAttribute('aria-label', 'AI Models & API Keys');

  var handle = document.createElement('div');
  handle.className = 'agy-sheet-handle';
  handle.setAttribute('aria-label', 'Swipe down to dismiss');
  var handlePill = document.createElement('div');
  handlePill.className = 'agy-sheet-handle-pill';
  handle.appendChild(handlePill);
  modal.appendChild(handle);

  var shell = document.createElement('div');
  shell.className = 'agy-ai-shell';
  modal.appendChild(shell);

  backdrop.appendChild(modal);
  activeModalEl = backdrop;

  var swipeCtrl = (typeof window.__agAttachSwipeDismiss === 'function')
    ? window.__agAttachSwipeDismiss(backdrop, modal, closeAiModelsModal, {
        canDismiss: function () { return !isSaving; },
        scrollSelector: '.agy-ai-body',
        headerSelector: '.agy-ai-header',
        handleEl: handle
      })
    : null;

  function dismissSheet() {
    if (isSaving) return;
    if (swipeCtrl) {
      swipeCtrl.dismissAnimated();
    } else {
      closeAiModelsModal();
    }
  }

  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop) {
      dismissSheet();
    }
  });

  function onOrchBridgeReady() {
    if (activeTab === 'orchestrator') {
      render();
    }
  }
  window.addEventListener('agy:orchestrator-bridge-ready', onOrchBridgeReady);
  window.addEventListener('agy:hybrid-orch-changed', onOrchBridgeReady);

  var cdTimer = setInterval(function () {
    if (!activeModalEl || !document.body.contains(backdrop)) return;
    var els = shell.querySelectorAll('[data-agy-cd-until]');
    if (!els || els.length === 0) return;
    var now = Date.now();
    var needsRefresh = false;
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      var until = Number(el.getAttribute('data-agy-cd-until') || 0);
      if (!until || until <= 0) continue;
      var rem = until - now;
      if (rem <= 0) {
        needsRefresh = true;
        break;
      }
      var prefix = el.getAttribute('data-agy-cd-prefix') || '';
      el.textContent = (prefix === 'EXHAUSTED')
        ? ('EXHAUSTED (' + formatDurationHuman(rem) + ')')
        : ('COOLDOWN ' + formatDurationHuman(rem));
    }
    if (needsRefresh) {
      health = getAiProfileHealthFromBridge();
      render();
    }
  }, 1000);

  activeModalCleanup = function () {
    clearInterval(cdTimer);
    window.removeEventListener('agy:orchestrator-bridge-ready', onOrchBridgeReady);
    window.removeEventListener('agy:hybrid-orch-changed', onOrchBridgeReady);
    if (swipeCtrl && typeof swipeCtrl.destroy === 'function') {
      swipeCtrl.destroy();
    }
  };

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
      return { cls: 'off', label: 'DISABLED', err: '', hardBlocked: false, untilMs: 0, prefix: '' };
    }
    var st = (health && health.profiles && health.profiles[p.id]) ? health.profiles[p.id] : null;
    if (st && st.status === 'exhausted') {
      var exPermanent = Boolean(st.permanent);
      var exRem = Number(st.cooldownRemainingMs || 0);
      var exLabel = exPermanent || exRem <= 0
        ? 'EXHAUSTED'
        : ('EXHAUSTED (' + formatDurationHuman(exRem) + ')');
      return {
        cls: 'err',
        label: exLabel,
        err: st.lastError || '',
        hardBlocked: true,
        untilMs: (!exPermanent && exRem > 0) ? (Date.now() + exRem) : 0,
        prefix: 'EXHAUSTED'
      };
    }
    if (st && st.status === 'auth_error') {
      return {
        cls: 'err',
        label: 'AUTH ERR',
        err: st.lastError || '',
        hardBlocked: true,
        untilMs: 0,
        prefix: ''
      };
    }
    if (st && st.inCooldown && Number(st.cooldownRemainingMs || 0) > 0) {
      var rem = Number(st.cooldownRemainingMs || 0);
      return {
        cls: 'warn',
        label: 'COOLDOWN ' + formatDurationHuman(rem),
        err: st.lastError || '',
        hardBlocked: false,
        untilMs: Date.now() + rem,
        prefix: 'COOLDOWN'
      };
    }
    if (p.id === cfg.activeProfileId) {
      return { cls: 'active', label: 'ACTIVE', err: '', hardBlocked: false, untilMs: 0, prefix: '' };
    }
    if (!isProfileUsable(p)) {
      return { cls: 'off', label: 'NO KEY', err: '', hardBlocked: false, untilMs: 0, prefix: '' };
    }
    return { cls: 'ok', label: 'READY', err: '', hardBlocked: false, untilMs: 0, prefix: '' };
  }

  function hasAnyCooldownOrError() {
    if (!health || !health.profiles) return false;
    var keys = Object.keys(health.profiles);
    for (var i = 0; i < keys.length; i++) {
      var st = health.profiles[keys[i]];
      if (st && (st.inCooldown || st.consecutiveFailures > 0 || st.status === 'exhausted' || st.status === 'auth_error')) {
        return true;
      }
    }
    return Boolean(health.recentSwitches && health.recentSwitches.length > 0);
  }

  function formatEffortLabelJs(ef) {
    var s = String(ef || '').trim().toLowerCase();
    if (s === 'none' || s === 'off') return 'Off';
    if (s === 'minimal') return 'Minimal';
    if (s === 'low') return 'Low';
    if (s === 'medium') return 'Medium';
    if (s === 'high') return 'High';
    if (s === 'xhigh' || s === 'extra high' || s === 'extra') return 'Extra High';
    if (s === 'max') return 'Max';
    return ef ? String(ef) : '';
  }

  function applyTestResultToProfile(targetProf, res) {
    if (!targetProf || !res || !res.ok) return 0;
    var existingMap = {};
    (targetProf.models || []).forEach(function (m) {
      if (m && m.modelId) existingMap[m.modelId] = m;
    });
    var added = 0;
    var fetchedList = Array.isArray(res.models) ? res.models : [];
    fetchedList.forEach(function (m) {
      if (!m || !m.modelId) return;
      var ex = existingMap[m.modelId];
      if (!ex) {
        targetProf.models = targetProf.models || [];
        targetProf.models.push(m);
        existingMap[m.modelId] = m;
        added++;
      } else {
        if (Array.isArray(m.supportedEfforts)) {
          ex.supportedEfforts = m.supportedEfforts;
          profilesDirty = true;
        }
        if (m.defaultEffort) ex.defaultEffort = m.defaultEffort;
        if (typeof m.supportsThinking === 'boolean') ex.supportsThinking = m.supportsThinking;
        if (m.maxTokens > 0) ex.maxTokens = m.maxTokens;
        if (m.maxOutputTokens > 0) ex.maxOutputTokens = m.maxOutputTokens;
      }
    });
    if (added > 0) profilesDirty = true;
    return added;
  }

  function saveProfilesConfig() {
    if (isSaving) return;

    var validProfiles = cfg.profiles.filter(isProfileUsable);
    if (cfg.enabled && validProfiles.length === 0) {
      setStatus('err', 'Configure at least 1 profile with an API Key (or Base URL for Custom endpoints) first.');
      return;
    }
    if (validProfiles.length > 0 && validProfiles.length < cfg.profiles.length) {
      cfg.profiles = cfg.profiles.filter(function (p) { return isProfileUsable(p); });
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
    profilesDirty = false;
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
      dismissSheet();
    } else {
      waitForCoreRestart(12000).then(function () {
        window.location.reload();
      });
    }
  }

  function renderHeaderAndTabs() {
    var header = document.createElement('div');
    header.className = 'agy-ai-header';

    var titleRow = document.createElement('div');
    titleRow.className = 'agy-ai-row';
    titleRow.style.justifyContent = 'space-between';

    var titleWrap = document.createElement('div');
    titleWrap.style.minWidth = '0';
    titleWrap.style.flex = '1';
    var h2 = document.createElement('h2');
    h2.className = 'agy-ai-title';
    h2.textContent = 'AI Models & API Keys';
    var sub = document.createElement('div');
    sub.className = 'agy-ai-subtitle';
    sub.textContent = 'Multi-profile BYOK, auto-failover & Hybrid Orchestrator';
    titleWrap.appendChild(h2);
    titleWrap.appendChild(sub);

    var byokReady = cfg.enabled && cfg.profiles.some(function (p) {
      return p && p.enabled !== false && isProfileUsable(p);
    });
    var coexPill = document.createElement('span');
    coexPill.className = 'agy-ai-pill ' + ((hybridMode ? cfg.enabled : byokReady) ? 'active' : 'off');
    coexPill.textContent = hybridMode
      ? (cfg.enabled ? 'BYOK ON' : 'GOOGLE ONLY')
      : (byokReady ? 'BYOK READY' : 'BYOK SETUP');

    titleRow.appendChild(titleWrap);
    titleRow.appendChild(coexPill);
    header.appendChild(titleRow);

    var tabs = document.createElement('div');
    tabs.className = 'agy-ai-tabs';

    var tabDefs = [
      { id: 'profiles', label: 'Profiles (' + cfg.profiles.length + ')' },
      { id: 'edit', label: 'Edit Profile' },
      { id: 'orchestrator', label: 'Orchestrator' }
    ];

    tabDefs.forEach(function (td) {
      var btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'agy-ai-tab' + (activeTab === td.id ? ' active' : '');
      btn.textContent = td.label;
      btn.addEventListener('click', function () {
        if (activeTab === td.id) return;
        activeTab = td.id;
        statusMsg = '';
        if (td.id === 'edit' && cfg.profiles.length === 0) {
          ensureAtLeastOneProfile();
          profilesDirty = true;
        }
        render();
      });
      tabs.appendChild(btn);
    });

    header.appendChild(tabs);
    shell.appendChild(header);
  }

  function renderModeBanner(body) {
    if (hybridMode) {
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
      coexHint.textContent = 'Custom API Key models appear in their own Model Picker section while Google Account stays active.';
      coexInfo.appendChild(coexTitle);
      coexInfo.appendChild(coexHint);

      var coexCheckLabel = document.createElement('label');
      coexCheckLabel.className = 'agy-ai-check-label';
      var coexCheck = document.createElement('input');
      coexCheck.type = 'checkbox';
      coexCheck.checked = !!cfg.enabled;
      coexCheck.addEventListener('change', function (e) {
        cfg.enabled = e.target.checked;
        profilesDirty = true;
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
      return;
    }

    var byokSec = document.createElement('div');
    byokSec.className = 'agy-ai-section';
    var byokRow = document.createElement('div');
    byokRow.className = 'agy-ai-row';
    byokRow.style.justifyContent = 'space-between';

    var byokInfo = document.createElement('div');
    byokInfo.style.flex = '1 1 200px';
    var byokTitle = document.createElement('div');
    byokTitle.style.fontWeight = '600';
    byokTitle.style.fontSize = 'var(--text-sm, 12px)';
    byokTitle.textContent = 'No-Login BYOK Mode';
    var byokHint = document.createElement('div');
    byokHint.className = 'agy-ai-hint';
    byokHint.textContent = 'Using your own API keys without a Google account.';
    byokInfo.appendChild(byokTitle);
    byokInfo.appendChild(byokHint);

    var googleBtn = document.createElement('button');
    googleBtn.type = 'button';
    googleBtn.className = 'agy-ai-btn agy-ai-btn-sm';
    googleBtn.textContent = 'Sign in with Google';
    googleBtn.addEventListener('click', function () {
      beginGoogleSignInViaBridge();
      dismissSheet();
    });

    byokRow.appendChild(byokInfo);
    byokRow.appendChild(googleBtn);
    byokSec.appendChild(byokRow);
    body.appendChild(byokSec);
  }

  function renderProfilesTab(body) {
    renderModeBanner(body);

    if (!cfg.enabled) {
      var infoSec = document.createElement('div');
      infoSec.className = 'agy-ai-section';
      var infoText = document.createElement('div');
      infoText.className = 'agy-ai-hint';
      infoText.style.fontSize = 'var(--text-sm, 12px)';
      var savedCount = cfg.profiles.filter(isProfileUsable).length;
      infoText.innerHTML = hybridMode
        ? ('<b>Google Account (OAuth)</b> is active.<br><br>'
          + 'Enable <b>"Coexist with Google Account"</b> above to show Custom API Key models alongside Google models ('
          + savedCount + ' saved profile(s) ready).')
        : ('<b>Default Google Account (OAuth)</b> mode is currently active.<br><br>'
          + 'Switch to <b>"Custom API Key"</b> above to configure multiple API profiles with automatic credit/error failover ('
          + savedCount + ' saved profile(s) ready).');
      infoSec.appendChild(infoText);
      body.appendChild(infoSec);
      return;
    }

    ensureAtLeastOneProfile();
    var curProf = getEditedProfile();

    var profSec = document.createElement('div');
    profSec.className = 'agy-ai-section';

    var profHeader = document.createElement('div');
    profHeader.className = 'agy-ai-row';
    profHeader.style.justifyContent = 'space-between';

    var profLabel = document.createElement('label');
    profLabel.className = 'agy-ai-label';
    profLabel.style.margin = '0';
    profLabel.style.flex = '1 1 150px';
    var enabledProfCount = cfg.profiles.filter(function (p) { return p && p.enabled !== false; }).length;
    profLabel.textContent = 'Saved API Profiles (' + enabledProfCount + '/' + cfg.profiles.length + ' enabled)';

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
      profilesDirty = true;
      showKey = false;
      showCustomHeaders = false;
      showProviderPicker = true;
      modelFilterQuery = '';
      activeTab = 'edit';
      setStatus('ok', 'Added profile "' + np.name + '". Enter its API key & test below.');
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
              setStatus('ok', 'All ' + okCount + ' enabled profile(s) responded cleanly.');
            } else {
              setStatus('err', okCount + ' passed, ' + failMsgs.length + ' failed: ' + failMsgs.join(' | '));
            }
            return;
          }
          var tp = targets[idx++];
          testAiProfileAsyncViaBridge(tp.id, tp.providerId, tp.baseUrl, tp.apiKey, tp.wireProtocol).then(function (res) {
            if (res && res.ok) {
              okCount++;
              applyTestResultToProfile(tp, res);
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
      resetHealthBtn.title = 'Clear exhaustion, cooldowns, and failover history';
      resetHealthBtn.addEventListener('click', function () {
        resetAiProfileHealthViaBridge('');
        health = getAiProfileHealthFromBridge();
        setStatus('ok', 'Cleared all profile cooldowns, exhaustion flags, and error states.');
      });
      profHdrBtns.appendChild(resetHealthBtn);
    }

    profHeader.appendChild(profLabel);
    profHeader.appendChild(profHdrBtns);
    profSec.appendChild(profHeader);

    var failoverBar = document.createElement('div');
    failoverBar.className = 'agy-ai-failover-bar';

    var foCheckLabel = document.createElement('label');
    foCheckLabel.className = 'agy-ai-check-label';
    var foCheck = document.createElement('input');
    foCheck.type = 'checkbox';
    foCheck.checked = cfg.autoFailover !== false;
    foCheck.addEventListener('change', function (e) {
      cfg.autoFailover = e.target.checked;
      profilesDirty = true;
      render();
    });
    var foSpan = document.createElement('span');
    foSpan.textContent = 'Auto-Failover';
    foCheckLabel.appendChild(foCheck);
    foCheckLabel.appendChild(foSpan);
    failoverBar.appendChild(foCheckLabel);

    var cdOptions = [
      { sec: 60, label: 'Cooldown: 1m', sub: 'Retry transient 429/5xx errors after 1 minute' },
      { sec: 300, label: 'Cooldown: 5m', sub: 'Balanced 5-minute pause for transient errors' },
      { sec: 900, label: 'Cooldown: 15m', sub: 'Wait 15 minutes before retrying throttled key' },
      { sec: 1800, label: 'Cooldown: 30m', sub: 'Wait 30 minutes before retrying' },
      { sec: 3600, label: 'Cooldown: 1h', sub: 'Long 1-hour backoff for repeatedly throttled keys' }
    ];
    var curCdSec = Number(cfg.failoverCooldownSeconds || 300);
    var curCdObj = cdOptions.find(function (o) { return o.sec === curCdSec; }) || cdOptions[1];
    var cdBtn = createPickerButton({
      label: curCdObj.label,
      title: 'Fallback cooldown duration for transient errors without Retry-After',
      compact: true,
      onClick: function () {
        openOptionSheet({
          title: 'Failover Cooldown',
          subtitle: 'Fallback cooldown duration for transient errors without a Retry-After header',
          value: curCdSec,
          groups: [{
            items: cdOptions.map(function (o) {
              return { value: o.sec, label: o.label, sub: o.sub };
            })
          }],
          onSelect: function (val) {
            cfg.failoverCooldownSeconds = Number(val) || 300;
            profilesDirty = true;
            render();
          }
        });
      }
    });
    failoverBar.appendChild(cdBtn);

    var scopeBtn = createPickerButton({
      label: cfg.multiProviderMode ? 'Models: Combine All' : 'Models: Active Pool',
      compact: true,
      onClick: function () {
        openOptionSheet({
          title: 'Model Picker Scope',
          subtitle: 'Choose how enabled API profiles appear in the Model Picker',
          value: cfg.multiProviderMode ? 'multi' : 'single',
          groups: [{
            items: [
              { value: 'single', label: 'Models: Active Pool', sub: 'Clean unified list using auto-failover across healthy keys' },
              { value: 'multi', label: 'Models: Combine All', sub: 'Show models from every enabled profile with profile tags' }
            ]
          }],
          onSelect: function (val) {
            cfg.multiProviderMode = (val === 'multi');
            profilesDirty = true;
            render();
          }
        });
      }
    });
    failoverBar.appendChild(scopeBtn);

    profSec.appendChild(failoverBar);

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
        + (isActive && !pill.hardBlocked ? ' active-prof' : '')
        + (pill.hardBlocked ? ' agy-ai-prof-card-exhausted' : '')
        + (p.enabled === false ? ' disabled-prof' : '');
      card.addEventListener('click', function () {
        editingProfileId = p.id;
        showKey = false;
        showCustomHeaders = false;
        showProviderPicker = false;
        modelFilterQuery = '';
        activeTab = 'edit';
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
        profilesDirty = true;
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
      if (pill.untilMs > 0) {
        pillSpan.setAttribute('data-agy-cd-until', String(pill.untilMs));
        pillSpan.setAttribute('data-agy-cd-prefix', pill.prefix);
      }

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
        if (pill.hardBlocked) {
          setActBtn.disabled = true;
          setActBtn.title = 'Key is exhausted or invalid — click Reset Status after topping up';
        }
        setActBtn.addEventListener('click', function (ev) {
          ev.stopPropagation();
          if (pill.hardBlocked) return;
          cfg.activeProfileId = p.id;
          editingProfileId = p.id;
          profilesDirty = true;
          render();
        });
        right.appendChild(setActBtn);
      }

      var editBtn = document.createElement('button');
      editBtn.type = 'button';
      editBtn.className = 'agy-ai-btn agy-ai-btn-sm';
      editBtn.textContent = 'Edit';
      editBtn.addEventListener('click', function (ev) {
        ev.stopPropagation();
        editingProfileId = p.id;
        showKey = false;
        showCustomHeaders = false;
        showProviderPicker = false;
        modelFilterQuery = '';
        activeTab = 'edit';
        render();
      });
      right.appendChild(editBtn);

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
          profilesDirty = true;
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
          profilesDirty = true;
          render();
        });
        right.appendChild(dnBtn);
      }

      var copyBtn = document.createElement('button');
      copyBtn.type = 'button';
      copyBtn.className = 'agy-ai-btn agy-ai-btn-sm';
      copyBtn.textContent = 'Copy';
      copyBtn.title = 'Duplicate profile';
      copyBtn.addEventListener('click', function (ev) {
        ev.stopPropagation();
        var cloned = cloneProfile(p, cfg.profiles);
        cfg.profiles.push(cloned);
        editingProfileId = cloned.id;
        profilesDirty = true;
        activeTab = 'edit';
        render();
      });
      right.appendChild(copyBtn);

      if (cfg.profiles.length > 1) {
        var delProfBtn = document.createElement('button');
        delProfBtn.type = 'button';
        delProfBtn.className = 'agy-ai-btn agy-ai-btn-sm';
        delProfBtn.textContent = 'Delete';
        delProfBtn.title = 'Delete profile';
        delProfBtn.addEventListener('click', function (ev) {
          ev.stopPropagation();
          cfg.profiles.splice(idx, 1);
          profilesDirty = true;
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
  }

  function renderEditProfileTab(body) {
    ensureAtLeastOneProfile();
    var curProf = getEditedProfile();
    if (!curProf) return;

    var selectedProv = curProf.providerId || 'gemini';
    if (!PROVIDER_META[selectedProv]) selectedProv = 'custom';
    var curMeta = PROVIDER_META[selectedProv] || PROVIDER_META.gemini;

    // Profile Switcher Bar
    var switcherRow = document.createElement('div');
    switcherRow.className = 'agy-ai-row';

    var curIdx = cfg.profiles.indexOf(curProf);
    var profPickBtn = createPickerButton({
      label: '#' + (curIdx + 1) + ' ' + (curProf.name || curMeta.shortName),
      badge: curMeta.shortName,
      badgeCls: 'agy-orch-src-badge',
      onClick: function () {
        openOptionSheet({
          title: 'Switch API Profile',
          subtitle: 'Select an API profile to edit or configure models',
          value: curProf.id,
          groups: [{
            items: cfg.profiles.filter(Boolean).map(function (p, idx) {
              var pm = PROVIDER_META[p.providerId] || { shortName: p.providerId };
              var pPill = getProfilePillInfo(p);
              return {
                value: p.id,
                label: '#' + (idx + 1) + ' ' + (p.name || pm.shortName),
                sub: pm.shortName + ' • ' + maskApiKey(p.apiKey),
                badge: pPill.label,
                badgeCls: 'agy-ai-pill ' + pPill.cls
              };
            })
          }],
          onSelect: function (val) {
            editingProfileId = String(val || '');
            showKey = false;
            showCustomHeaders = false;
            showProviderPicker = false;
            modelFilterQuery = '';
            statusMsg = '';
            render();
          }
        });
      }
    });

    var newProfBtn = document.createElement('button');
    newProfBtn.type = 'button';
    newProfBtn.className = 'agy-ai-btn agy-ai-btn-primary';
    newProfBtn.textContent = '+ New';
    newProfBtn.addEventListener('click', function () {
      var np = createProfileFromProvider(selectedProv, cfg.profiles, defaults);
      cfg.profiles.push(np);
      editingProfileId = np.id;
      profilesDirty = true;
      showKey = false;
      showCustomHeaders = false;
      showProviderPicker = true;
      modelFilterQuery = '';
      setStatus('ok', 'Created "' + np.name + '".');
    });

    switcherRow.appendChild(profPickBtn);
    switcherRow.appendChild(newProfBtn);
    body.appendChild(switcherRow);

    // Credentials & Endpoint Section
    var keySec = document.createElement('div');
    keySec.className = 'agy-ai-section';

    var keyLabel = document.createElement('label');
    keyLabel.className = 'agy-ai-label';
    keyLabel.textContent = 'Profile Settings — ' + (curProf.name || curMeta.shortName);
    keySec.appendChild(keyLabel);

    var nameInput = document.createElement('input');
    nameInput.type = 'text';
    nameInput.className = 'agy-ai-input';
    nameInput.placeholder = 'Profile Name (e.g. Gemini Key 1, OpenRouter Backup)';
    nameInput.value = curProf.name || '';
    nameInput.addEventListener('input', function (e) {
      curProf.name = e.target.value;
      profilesDirty = true;
      keyLabel.textContent = 'Profile Settings — ' + (curProf.name || curMeta.shortName);
    });
    keySec.appendChild(nameInput);

    // Compact Provider Summary + Collapsible Grid
    var provSummary = document.createElement('div');
    provSummary.className = 'agy-ai-prof-summary';
    var provSummaryLeft = document.createElement('div');
    provSummaryLeft.style.minWidth = '0';
    provSummaryLeft.style.flex = '1';
    var provSummaryName = document.createElement('div');
    provSummaryName.style.fontSize = 'var(--text-sm, 12px)';
    provSummaryName.style.fontWeight = '600';
    provSummaryName.textContent = 'Provider: ' + curMeta.shortName + ' (' + curMeta.badge + ')';
    var provSummaryHelp = document.createElement('div');
    provSummaryHelp.className = 'agy-ai-hint';
    provSummaryHelp.textContent = curMeta.helpText;
    provSummaryLeft.appendChild(provSummaryName);
    provSummaryLeft.appendChild(provSummaryHelp);

    var provToggleBtn = document.createElement('button');
    provToggleBtn.type = 'button';
    provToggleBtn.className = 'agy-ai-btn agy-ai-btn-sm';
    provToggleBtn.textContent = showProviderPicker ? 'Hide Providers' : 'Change Provider';
    provToggleBtn.addEventListener('click', function () {
      showProviderPicker = !showProviderPicker;
      render();
    });
    provSummary.appendChild(provSummaryLeft);
    provSummary.appendChild(provToggleBtn);
    keySec.appendChild(provSummary);

    if (showProviderPicker) {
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
          profilesDirty = true;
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
          showProviderPicker = false;
          modelFilterQuery = '';
          statusMsg = '';
          render();
        });

        var topR = document.createElement('div');
        topR.className = 'agy-ai-prov-name';
        var nSpan = document.createElement('span');
        nSpan.textContent = meta.shortName;
        topR.appendChild(nSpan);
        var bSpan = document.createElement('div');
        bSpan.className = 'agy-ai-prov-badge';
        bSpan.textContent = meta.badge;
        pBtn.appendChild(topR);
        pBtn.appendChild(bSpan);
        provGrid.appendChild(pBtn);
      });
      keySec.appendChild(provGrid);
    }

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
          profilesDirty = true;
          render();
        });
        presetsRow.appendChild(chip);
      });
      keySec.appendChild(presetsRow);
    }

    // API Key Row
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
      profilesDirty = true;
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
      profilesDirty = true;
      render();
    });

    keyRow.appendChild(keyInput);
    keyRow.appendChild(toggleShowBtn);
    if (curProf.apiKey) {
      keyRow.appendChild(clearKeyBtn);
    }
    keySec.appendChild(keyRow);

    // Endpoint URL & Wire Protocol
    var urlRow = document.createElement('div');
    urlRow.className = 'agy-ai-row';

    var urlInput = document.createElement('input');
    urlInput.type = 'text';
    urlInput.className = 'agy-ai-input';
    urlInput.placeholder = 'Base URL (https://...)';
    urlInput.value = curProf.baseUrl || '';

    var activeProto = curProf.wireProtocol || 'openai';
    if (activeProto !== 'genai' && activeProto !== 'anthropic') activeProto = 'openai';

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
      profilesDirty = true;
      updateEndpointPreview();
    });

    var protoSeg = document.createElement('div');
    protoSeg.className = 'agy-proto-seg';
    [
      { v: 'openai', name: 'OpenAI', path: '/v1/chat' },
      { v: 'anthropic', name: 'Anthropic', path: '/v1/messages' },
      { v: 'genai', name: 'Gemini', path: '/v1beta' }
    ].forEach(function (po) {
      var optBtn = document.createElement('button');
      optBtn.type = 'button';
      optBtn.className = 'agy-proto-opt' + (activeProto === po.v ? ' active' : '');
      var nEl = document.createElement('span');
      nEl.className = 'agy-proto-name';
      nEl.textContent = po.name;
      var pEl = document.createElement('span');
      pEl.className = 'agy-proto-path';
      pEl.textContent = po.path;
      optBtn.appendChild(nEl);
      optBtn.appendChild(pEl);
      optBtn.addEventListener('click', function () {
        if (curProf.wireProtocol === po.v) return;
        curProf.wireProtocol = po.v;
        profilesDirty = true;
        updateEndpointPreview();
        render();
      });
      protoSeg.appendChild(optBtn);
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
      testAiProfileAsyncViaBridge(
        curProf.id,
        selectedProv,
        curProf.baseUrl,
        curProf.apiKey,
        curProf.wireProtocol
      ).then(function (res) {
        isFetching = false;
        health = getAiProfileHealthFromBridge();
        if (res && res.ok) {
          var added = applyTestResultToProfile(curProf, res);
          var fetchedCount = Array.isArray(res.models) ? res.models.length : 0;
          if (res.verifiedViaProbe) {
            setStatus('ok', 'Endpoint & API Key verified via live probe! (' + (curProf.models || []).length + ' model(s) ready).');
          } else {
            setStatus('ok', 'API Key verified! Found ' + fetchedCount + ' model(s) (' + added + ' new added).');
          }
        } else {
          setStatus('err', 'Failed to verify endpoint: ' + (res && res.error ? res.error : 'Please verify your API Key and Base URL'));
        }
      });
    });

    urlRow.appendChild(urlInput);
    urlRow.appendChild(testBtn);
    keySec.appendChild(urlRow);
    keySec.appendChild(protoSeg);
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
        profilesDirty = true;
      });
      keySec.appendChild(headersArea);
    }

    body.appendChild(keySec);

    // Models Catalog Section
    var modSec = document.createElement('div');
    modSec.className = 'agy-ai-section';

    var modHeaderRow = document.createElement('div');
    modHeaderRow.className = 'agy-ai-row';
    modHeaderRow.style.justifyContent = 'space-between';

    var modLabel = document.createElement('label');
    modLabel.className = 'agy-ai-label';
    modLabel.style.margin = '0';
    modLabel.style.flex = '1 1 150px';
    var allModels = curProf.models || [];
    var activeCount = allModels.filter(function (m) { return m && m.enabled !== false; }).length;
    modLabel.textContent = 'AI Models (' + activeCount + ' / ' + allModels.length + ' enabled)';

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
        profilesDirty = true;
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
        profilesDirty = true;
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
      filterInput.placeholder = 'Filter models by name or ID...';
      filterInput.value = modelFilterQuery;
      filterInput.setAttribute('data-agy-model-filter', '1');
      filterInput.addEventListener('input', function (e) {
        modelFilterQuery = e.target.value || '';
        render();
        var refocused = shell.querySelector('[data-agy-model-filter]');
        if (refocused) {
          refocused.focus();
          try { refocused.setSelectionRange(modelFilterQuery.length, modelFilterQuery.length); } catch (_) {}
        }
      });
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
        profilesDirty = true;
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
      var effortsText = (Array.isArray(m.supportedEfforts) && m.supportedEfforts.length > 0)
        ? ('Efforts: ' + m.supportedEfforts.map(formatEffortLabelJs).join(', '))
        : '';
      mId.textContent = m.modelId
        + (ctxLabel ? ' • ' + ctxLabel : '')
        + (effortsText ? ' • ' + effortsText : '');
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
        profilesDirty = true;
        render();
      });

      var delBtn = document.createElement('button');
      delBtn.type = 'button';
      delBtn.className = 'agy-ai-btn agy-ai-btn-sm';
      delBtn.textContent = 'Remove';
      delBtn.addEventListener('click', function () {
        curProf.models.splice(idx, 1);
        profilesDirty = true;
        render();
      });

      right.appendChild(thinkTag);
      right.appendChild(delBtn);

      item.appendChild(left);
      item.appendChild(right);
      modList.appendChild(item);
    });
    modSec.appendChild(modList);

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
      profilesDirty = true;
      setStatus('ok', 'Model "' + nameVal + '" added to list.');
    });

    addRow.appendChild(newIdInput);
    addRow.appendChild(newNameInput);
    addRow.appendChild(addBtn);
    modSec.appendChild(addRow);

    body.appendChild(modSec);
  }

  function extractOrchFamilyMeta(o) {
    if (!o) return { groupKey: '', baseName: '', effortKey: '', effortLabel: '', defaultEffort: '' };
    var efKey = String(o.effort || '').toLowerCase();
    var efLabel = o.effortLabel ? formatEffortLabelJs(o.effortLabel) : formatEffortLabelJs(efKey);
    var base = o.baseName || '';
    var gk = o.groupKey || '';
    if (!efLabel && o.label) {
      var m = /^(.*?)\s*\((Off|None|Minimal|Low|Medium|High|Extra\s*High|Extra|XHigh|Max)(?:\s+thinking)?\)\s*$/i.exec(o.label);
      if (m) {
        base = m[1].trim();
        var rawE = m[2].toLowerCase().replace(/\s+/g, '');
        efKey = rawE === 'extra' || rawE === 'extrahigh' ? 'xhigh' : (rawE === 'off' ? 'none' : rawE);
        efLabel = formatEffortLabelJs(efKey);
      }
    }
    if (!base) base = o.label || o.modelId || String(o.value);
    if (!gk && efLabel) gk = (o.isByok ? 'byok:' : 'g:') + base;
    return {
      groupKey: gk,
      baseName: base,
      effortKey: efKey,
      effortLabel: efLabel,
      defaultEffort: String(o.defaultEffort || '').toLowerCase()
    };
  }

  function getOrchSelectedLabel(selectedVal, list, defaultOpt) {
    var chosen = (selectedVal && selectedVal !== 0)
      ? list.find(function (o) { return o && o.value === selectedVal; })
      : null;
    if (chosen) {
      var meta = extractOrchFamilyMeta(chosen);
      return meta.effortLabel ? (meta.baseName + ' (' + meta.effortLabel + ')') : chosen.label;
    }
    if (defaultOpt) {
      var dMeta = extractOrchFamilyMeta(defaultOpt);
      var dText = dMeta.effortLabel ? (dMeta.baseName + ' (' + dMeta.effortLabel + ')') : (defaultOpt.label || 'Auto');
      return 'Default (Auto — ' + dText + ')';
    }
    return 'Default (Auto)';
  }

  function groupOrchOptionsToSheetItems(optList, badgeText, badgeCls) {
    var EFFORT_ORDER = ['none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max'];
    var out = [];
    var famByKey = {};
    optList.forEach(function (o) {
      if (!o) return;
      var meta = extractOrchFamilyMeta(o);
      if (!meta.groupKey || !meta.effortLabel) {
        out.push({ kind: 'single', opt: o, meta: meta });
        return;
      }
      var fam = famByKey[meta.groupKey];
      if (!fam) {
        fam = {
          kind: 'family',
          groupKey: meta.groupKey,
          baseName: meta.baseName,
          defaultEffort: meta.defaultEffort,
          entries: []
        };
        famByKey[meta.groupKey] = fam;
        out.push(fam);
      }
      fam.entries.push({ opt: o, meta: meta });
    });

    return out.map(function (node) {
      if (node.kind === 'single' || node.entries.length < 2) {
        var entry = node.kind === 'single' ? node : node.entries[0];
        return {
          value: entry.opt.value,
          label: entry.opt.label,
          badge: badgeText,
          badgeCls: badgeCls
        };
      }
      var sorted = node.entries.slice().sort(function (a, b) {
        var ia = EFFORT_ORDER.indexOf(a.meta.effortKey);
        var ib = EFFORT_ORDER.indexOf(b.meta.effortKey);
        if (ia === -1) ia = 99;
        if (ib === -1) ib = 99;
        return ia - ib;
      });
      var defLabel = formatEffortLabelJs(node.defaultEffort);
      return {
        value: sorted[0].opt.value,
        label: node.baseName,
        childTitle: node.baseName,
        effortHint: defLabel || sorted[0].meta.effortLabel,
        badge: badgeText,
        badgeCls: badgeCls,
        children: sorted.map(function (e) {
          var isDef = node.defaultEffort && e.meta.effortKey === node.defaultEffort;
          return {
            value: e.opt.value,
            label: e.meta.effortLabel,
            sub: isDef ? 'Default' : ''
          };
        })
      };
    });
  }

  function openOrchModelSheet(title, subtitle, list, selectedVal, defaultOpt, onSelectVal) {
    var gList = list.filter(function (o) { return o && !o.isByok; });
    var bList = list.filter(function (o) { return o && o.isByok; });
    var defMeta = defaultOpt ? extractOrchFamilyMeta(defaultOpt) : null;
    var defText = defaultOpt
      ? ('Default (Auto — ' + (defMeta && defMeta.effortLabel ? (defMeta.baseName + ' (' + defMeta.effortLabel + ')') : defaultOpt.label) + ')')
      : 'Default (Auto)';
    var sheetGroups = [{
      label: 'Default',
      items: [{
        value: 0,
        label: defText,
        sub: 'Automatically select Antigravity recommended model'
      }]
    }];
    if (gList.length > 0) {
      sheetGroups.push({
        label: 'Google Account',
        items: groupOrchOptionsToSheetItems(gList, 'Google', 'agy-orch-src-badge google')
      });
    }
    if (bList.length > 0) {
      sheetGroups.push({
        label: 'Custom API Key',
        items: groupOrchOptionsToSheetItems(bList, 'API Key', 'agy-orch-src-badge byok')
      });
    }
    var hasExact = selectedVal && list.some(function (o) { return o && o.value === selectedVal; });
    openOptionSheet({
      title: title,
      subtitle: subtitle,
      value: hasExact ? selectedVal : 0,
      searchable: true,
      searchPlaceholder: 'Search Google or API Key models...',
      groups: sheetGroups,
      onSelect: function (val) {
        onSelectVal(Number(val || 0));
      }
    });
  }

  function getOrchSourceBadge(val, list, fallbackOpt) {
    var chosen = (val && val !== 0)
      ? list.find(function (o) { return o && o.value === val; })
      : fallbackOpt;
    if (!chosen) return { text: 'Auto', cls: '' };
    return chosen.isByok
      ? { text: 'Custom API Key', cls: 'byok' }
      : { text: 'Google Account', cls: 'google' };
  }

  function renderOrchestratorTab(body) {
    var bridge = window.__agOrchestratorBridge;
    var oState = (bridge && typeof bridge.getState === 'function') ? bridge.getState() : null;

    if (!oState || !oState.available || (!oState.planners.length && !oState.executors.length)) {
      var emptyCard = document.createElement('div');
      emptyCard.className = 'agy-orch-card';

      var emptyTitle = document.createElement('div');
      emptyTitle.style.fontWeight = '600';
      emptyTitle.style.fontSize = 'var(--text-sm, 12px)';
      emptyTitle.textContent = 'Hybrid Orchestrator Setup';

      var emptyHint = document.createElement('div');
      emptyHint.className = 'agy-ai-hint';
      emptyHint.textContent = !oState
        ? 'Open a chat conversation composer first so Orchestrator model options can be loaded from Antigravity.'
        : 'Enable Coexist with Google Account (or sign into Google + add an active API key profile) and tap Save & Apply so Orchestrator models appear.';

      var goBtnRow = document.createElement('div');
      goBtnRow.className = 'agy-ai-row';
      var goProfBtn = document.createElement('button');
      goProfBtn.type = 'button';
      goProfBtn.className = 'agy-ai-btn agy-ai-btn-primary';
      goProfBtn.textContent = 'Go to Profiles';
      goProfBtn.addEventListener('click', function () {
        activeTab = 'profiles';
        render();
      });
      goBtnRow.appendChild(goProfBtn);

      emptyCard.appendChild(emptyTitle);
      emptyCard.appendChild(emptyHint);
      emptyCard.appendChild(goBtnRow);
      body.appendChild(emptyCard);
      return;
    }

    var hybridEnabled = !!oState.hybridEnabled;
    var savedHyb = oState.savedHybrid || null;

    function isValidOrchVal(val, list) {
      return !val || val === 0 || list.some(function (o) { return o && o.value === val; });
    }

    if (!orchDraft.initialized) {
      var seedP = hybridEnabled
        ? Number(oState.plannerValue || 0)
        : Number((savedHyb && savedHyb.plannerValue) || 0);
      var seedE = hybridEnabled
        ? Number(oState.executorValue || 0)
        : Number((savedHyb && savedHyb.executorValue) || 0);
      orchDraft.plannerVal = isValidOrchVal(seedP, oState.planners) ? seedP : 0;
      orchDraft.executorVal = isValidOrchVal(seedE, oState.executors) ? seedE : 0;
      orchDraft.initialized = true;
    }

    function pickPreferredOrchOption(list, wantByok) {
      var cand = list.filter(function (o) { return o && (!!o.isByok === wantByok); });
      if (cand.length === 0) return null;
      return cand.find(function (o) { return o.effort && o.defaultEffort && o.effort === o.defaultEffort; })
        || cand.find(function (o) { return o.effort === 'high'; })
        || cand.find(function (o) { return o.effort === 'medium'; })
        || cand.find(function (o) { return o.effort && o.effort !== 'none'; })
        || cand[0];
    }

    var firstGooglePlanner = pickPreferredOrchOption(oState.planners, false);
    var firstByokExecutor = pickPreferredOrchOption(oState.executors, true);
    var firstByokPlanner = pickPreferredOrchOption(oState.planners, true);
    var firstGoogleExecutor = pickPreferredOrchOption(oState.executors, false);

    function resolveEnablePair() {
      var dp = isValidOrchVal(orchDraft.plannerVal, oState.planners) ? Number(orchDraft.plannerVal || 0) : 0;
      var de = isValidOrchVal(orchDraft.executorVal, oState.executors) ? Number(orchDraft.executorVal || 0) : 0;
      if (dp !== 0 || de !== 0) return { pv: dp, ev: de };
      if (savedHyb) {
        var sp = Number(savedHyb.plannerValue || 0);
        var se = Number(savedHyb.executorValue || 0);
        sp = isValidOrchVal(sp, oState.planners) ? sp : 0;
        se = isValidOrchVal(se, oState.executors) ? se : 0;
        if (sp !== 0 || se !== 0) return { pv: sp, ev: se };
      }
      return { pv: 0, ev: firstByokExecutor ? firstByokExecutor.value : 0 };
    }

    function toggleHybrid(enable) {
      if (isApplyingOrch || typeof bridge.setHybridEnabled !== 'function') return;
      isApplyingOrch = true;
      render();
      var pair = enable ? resolveEnablePair() : null;
      var op = enable ? bridge.setHybridEnabled(true, pair.pv, pair.ev) : bridge.setHybridEnabled(false);
      Promise.resolve(op).then(function (ok) {
        isApplyingOrch = false;
        if (!ok) {
          setStatus('err', 'Unable to update Hybrid Orchestrator preference. Try opening a chat first.');
          return;
        }
        if (enable && pair) {
          orchDraft.plannerVal = pair.pv;
          orchDraft.executorVal = pair.ev;
          setStatus('ok', 'Hybrid Orchestrator enabled and selected in chat.');
        } else {
          setStatus('ok', 'Hybrid Orchestrator turned OFF. Standard Google Orchestrator is now used.');
        }
      }, function (err) {
        isApplyingOrch = false;
        setStatus('err', String(err && err.message ? err.message : err));
      });
    }

    // Master ON / OFF Toggle Card
    var toggleSec = document.createElement('div');
    toggleSec.className = 'agy-ai-section';
    var toggleRow = document.createElement('div');
    toggleRow.className = 'agy-ai-row';
    toggleRow.style.justifyContent = 'space-between';

    var toggleInfo = document.createElement('div');
    toggleInfo.style.flex = '1 1 180px';
    toggleInfo.style.minWidth = '0';
    var toggleTitle = document.createElement('div');
    toggleTitle.style.fontWeight = '600';
    toggleTitle.style.fontSize = 'var(--text-sm, 12px)';
    toggleTitle.textContent = 'Hybrid Orchestrator';
    var toggleHint = document.createElement('div');
    toggleHint.className = 'agy-ai-hint';
    toggleHint.textContent = hybridEnabled
      ? 'Pairs a Planner and Executor across Google Account and Custom API Key pools.'
      : 'Disabled — standard Google Orchestrator / single-model selection is active.';
    toggleInfo.appendChild(toggleTitle);
    toggleInfo.appendChild(toggleHint);

    var toggleRight = document.createElement('div');
    toggleRight.className = 'agy-ai-row';
    toggleRight.style.width = 'auto';

    var statePill = document.createElement('span');
    statePill.className = 'agy-ai-pill ' + (!hybridEnabled ? 'off' : (oState.isOrchestratorSelected ? 'active' : 'ok'));
    statePill.textContent = !hybridEnabled ? 'OFF' : (oState.isOrchestratorSelected ? 'HYBRID ACTIVE' : 'HYBRID ON');

    var hybCheckLabel = document.createElement('label');
    hybCheckLabel.className = 'agy-ai-check-label';
    var hybCheck = document.createElement('input');
    hybCheck.type = 'checkbox';
    hybCheck.checked = hybridEnabled;
    hybCheck.disabled = isApplyingOrch;
    hybCheck.addEventListener('change', function (e) {
      toggleHybrid(!!e.target.checked);
    });
    var hybSpan = document.createElement('span');
    hybSpan.textContent = hybridEnabled ? 'ON' : 'OFF';
    hybCheckLabel.appendChild(hybCheck);
    hybCheckLabel.appendChild(hybSpan);

    toggleRight.appendChild(statePill);
    toggleRight.appendChild(hybCheckLabel);
    toggleRow.appendChild(toggleInfo);
    toggleRow.appendChild(toggleRight);
    toggleSec.appendChild(toggleRow);
    body.appendChild(toggleSec);

    if (!hybridEnabled) {
      var offCard = document.createElement('div');
      offCard.className = 'agy-orch-disabled-note';
      var offText = document.createElement('div');
      offText.className = 'agy-ai-hint';
      offText.style.fontSize = 'var(--text-sm, 12px)';
      offText.textContent = 'Hybrid Orchestrator is OFF. Custom API Key models are hidden from the Orchestrator menu and native Google Orchestrator defaults are used.';
      offCard.appendChild(offText);

      if (savedHyb && ((savedHyb.plannerValue && savedHyb.plannerValue !== 0) || (savedHyb.executorValue && savedHyb.executorValue !== 0))) {
        var spVal = Number(savedHyb.plannerValue || 0);
        var seVal = Number(savedHyb.executorValue || 0);
        var spText = getOrchSelectedLabel(spVal, oState.planners, oState.effectivePlanner);
        var seText = getOrchSelectedLabel(seVal, oState.executors, oState.effectiveExecutor);
        var savedHint = document.createElement('div');
        savedHint.className = 'agy-ai-hint';
        savedHint.textContent = 'Saved pair: ' + spText + ' → ' + seText;
        offCard.appendChild(savedHint);
      }

      var offBtnRow = document.createElement('div');
      offBtnRow.className = 'agy-ai-row';
      var enableBtn = document.createElement('button');
      enableBtn.type = 'button';
      enableBtn.className = 'agy-ai-btn agy-ai-btn-primary';
      enableBtn.disabled = isApplyingOrch;
      enableBtn.textContent = isApplyingOrch ? 'Enabling...' : 'Enable Hybrid Orchestrator';
      enableBtn.addEventListener('click', function () {
        toggleHybrid(true);
      });
      offBtnRow.appendChild(enableBtn);
      offCard.appendChild(offBtnRow);
      body.appendChild(offCard);
      return;
    }

    if (!oState.isOrchestratorSelected) {
      var notChatBar = document.createElement('div');
      notChatBar.className = 'agy-orch-not-chat';
      var notChatTxt = document.createElement('span');
      notChatTxt.style.flex = '1 1 180px';
      notChatTxt.textContent = 'Hybrid Orchestrator is ON, but chat is currently using "' + (oState.selectedModelLabel || 'another model') + '".';
      var useChatBtn = document.createElement('button');
      useChatBtn.type = 'button';
      useChatBtn.className = 'agy-ai-btn agy-ai-btn-sm agy-ai-btn-primary';
      useChatBtn.textContent = 'Use Hybrid in Chat';
      useChatBtn.addEventListener('click', function () {
        if (typeof bridge.selectOrchestrator === 'function' && bridge.selectOrchestrator()) {
          setStatus('ok', 'Switched active chat model to Hybrid Orchestrator.');
        } else {
          setStatus('err', 'Unable to switch chat model.');
        }
      });
      notChatBar.appendChild(notChatTxt);
      notChatBar.appendChild(useChatBtn);
      body.appendChild(notChatBar);
    }

    var card = document.createElement('div');
    card.className = 'agy-orch-card';

    // Active Pair Summary Box showing both Planner & Executor unambiguously
    var sumBox = document.createElement('div');
    sumBox.className = 'agy-orch-summary';
    function appendSummaryRow(roleName, effOpt) {
      var sRow = document.createElement('div');
      sRow.className = 'agy-orch-summary-row';
      var sRole = document.createElement('span');
      sRole.className = 'agy-orch-summary-role';
      sRole.textContent = roleName;
      var sMeta = effOpt ? extractOrchFamilyMeta(effOpt) : null;
      var sVal = document.createElement('span');
      sVal.className = 'agy-orch-summary-val';
      sVal.textContent = effOpt
        ? (sMeta && sMeta.effortLabel ? (sMeta.baseName + ' (' + sMeta.effortLabel + ')') : effOpt.label)
        : 'Auto';
      var sBadge = document.createElement('span');
      sBadge.className = 'agy-orch-src-badge ' + (effOpt ? (effOpt.isByok ? 'byok' : 'google') : '');
      sBadge.textContent = effOpt ? (effOpt.isByok ? 'Custom API Key' : 'Google Account') : 'Auto';
      sRow.appendChild(sRole);
      sRow.appendChild(sVal);
      sRow.appendChild(sBadge);
      sumBox.appendChild(sRow);
    }
    appendSummaryRow('Planner', oState.effectivePlanner);
    appendSummaryRow('Executor', oState.effectiveExecutor);
    card.appendChild(sumBox);

    var flow = document.createElement('div');
    flow.className = 'agy-orch-flow';

    // Slot 1: Planner
    var pSlot = document.createElement('div');
    pSlot.className = 'agy-orch-slot';
    var pHead = document.createElement('div');
    pHead.className = 'agy-orch-slot-head';
    var pTitle = document.createElement('span');
    pTitle.className = 'agy-ai-label';
    pTitle.style.margin = '0';
    pTitle.textContent = 'Planner — Thinking & Planning';
    var pBadgeInfo = getOrchSourceBadge(orchDraft.plannerVal, oState.planners, oState.effectivePlanner);
    var pBadge = document.createElement('span');
    pBadge.className = 'agy-orch-src-badge' + (pBadgeInfo.cls ? (' ' + pBadgeInfo.cls) : '');
    pBadge.textContent = pBadgeInfo.text;
    pHead.appendChild(pTitle);
    pHead.appendChild(pBadge);

    var pPickBtn = createPickerButton({
      label: getOrchSelectedLabel(orchDraft.plannerVal, oState.planners, oState.effectivePlanner),
      fullWidth: true,
      onClick: function () {
        openOrchModelSheet(
          'Select Planner Model',
          'Handles deep reasoning, architecture & planning',
          oState.planners,
          orchDraft.plannerVal,
          oState.effectivePlanner,
          function (val) {
            orchDraft.plannerVal = val;
            statusMsg = '';
            render();
          }
        );
      }
    });
    pSlot.appendChild(pHead);
    pSlot.appendChild(pPickBtn);
    flow.appendChild(pSlot);

    // Swap Row
    var swapRow = document.createElement('div');
    swapRow.className = 'agy-orch-swap-row';
    var swapBtn = document.createElement('button');
    swapBtn.type = 'button';
    swapBtn.className = 'agy-ai-btn agy-ai-btn-sm';
    swapBtn.textContent = '⇄ Swap Planner & Executor';
    swapBtn.addEventListener('click', function () {
      var prevP = orchDraft.plannerVal;
      var prevE = orchDraft.executorVal;
      var nextP = (prevE === 0 || oState.planners.some(function (o) { return o && o.value === prevE; })) ? prevE : prevP;
      var nextE = (prevP === 0 || oState.executors.some(function (o) { return o && o.value === prevP; })) ? prevP : prevE;
      orchDraft.plannerVal = nextP;
      orchDraft.executorVal = nextE;
      setStatus('ok', 'Swapped roles. Tap "Apply & Use Orchestrator" to activate.');
    });
    swapRow.appendChild(swapBtn);
    flow.appendChild(swapRow);

    // Slot 2: Executor
    var eSlot = document.createElement('div');
    eSlot.className = 'agy-orch-slot';
    var eHead = document.createElement('div');
    eHead.className = 'agy-orch-slot-head';
    var eTitle = document.createElement('span');
    eTitle.className = 'agy-ai-label';
    eTitle.style.margin = '0';
    eTitle.textContent = 'Executor — Fast Execution';
    var eBadgeInfo = getOrchSourceBadge(orchDraft.executorVal, oState.executors, oState.effectiveExecutor);
    var eBadge = document.createElement('span');
    eBadge.className = 'agy-orch-src-badge' + (eBadgeInfo.cls ? (' ' + eBadgeInfo.cls) : '');
    eBadge.textContent = eBadgeInfo.text;
    eHead.appendChild(eTitle);
    eHead.appendChild(eBadge);

    var ePickBtn = createPickerButton({
      label: getOrchSelectedLabel(orchDraft.executorVal, oState.executors, oState.effectiveExecutor),
      fullWidth: true,
      onClick: function () {
        openOrchModelSheet(
          'Select Executor Model',
          'Runs fast edits, tool steps & execution tasks',
          oState.executors,
          orchDraft.executorVal,
          oState.effectiveExecutor,
          function (val) {
            orchDraft.executorVal = val;
            statusMsg = '';
            render();
          }
        );
      }
    });
    eSlot.appendChild(eHead);
    eSlot.appendChild(ePickBtn);
    flow.appendChild(eSlot);

    card.appendChild(flow);

    // Quick Pair Presets
    var presetsWrap = document.createElement('div');
    presetsWrap.className = 'agy-orch-presets';
    var preLabel = document.createElement('span');
    preLabel.className = 'agy-ai-hint';
    preLabel.style.fontWeight = '600';
    preLabel.textContent = 'Quick Pair:';
    presetsWrap.appendChild(preLabel);

    var p1Chip = document.createElement('button');
    p1Chip.type = 'button';
    p1Chip.className = 'agy-ai-preset-chip';
    p1Chip.textContent = 'Google → API Key';
    p1Chip.addEventListener('click', function () {
      if (!firstGooglePlanner || !firstByokExecutor) {
        setStatus('err', 'Need both a Google Account model and an active Custom API Key model for this preset.');
        return;
      }
      orchDraft.plannerVal = firstGooglePlanner.value;
      orchDraft.executorVal = firstByokExecutor.value;
      setStatus('ok', 'Preset selected: ' + firstGooglePlanner.label + ' → ' + firstByokExecutor.label);
    });
    presetsWrap.appendChild(p1Chip);

    var p2Chip = document.createElement('button');
    p2Chip.type = 'button';
    p2Chip.className = 'agy-ai-preset-chip';
    p2Chip.textContent = 'API Key → Google';
    p2Chip.addEventListener('click', function () {
      if (!firstByokPlanner || !firstGoogleExecutor) {
        setStatus('err', 'Need both an active Custom API Key model and a Google Account model for this preset.');
        return;
      }
      orchDraft.plannerVal = firstByokPlanner.value;
      orchDraft.executorVal = firstGoogleExecutor.value;
      setStatus('ok', 'Preset selected: ' + firstByokPlanner.label + ' → ' + firstGoogleExecutor.label);
    });
    presetsWrap.appendChild(p2Chip);

    var pDefChip = document.createElement('button');
    pDefChip.type = 'button';
    pDefChip.className = 'agy-ai-preset-chip';
    pDefChip.textContent = 'Default (Gemini Pro)';
    pDefChip.addEventListener('click', function () {
      orchDraft.plannerVal = 0;
      orchDraft.executorVal = 0;
      setStatus('ok', 'Reset pair to Default (Gemini Pro). Tap "Apply & Use Orchestrator" to save.');
    });
    presetsWrap.appendChild(pDefChip);

    card.appendChild(presetsWrap);

    var applyRow = document.createElement('div');
    applyRow.className = 'agy-ai-row';
    applyRow.style.justifyContent = 'flex-end';

    var applyBtn = document.createElement('button');
    applyBtn.type = 'button';
    applyBtn.className = 'agy-ai-btn agy-ai-btn-primary';
    applyBtn.disabled = isApplyingOrch;
    applyBtn.textContent = isApplyingOrch ? 'Applying...' : 'Apply & Use Orchestrator';
    applyBtn.addEventListener('click', function () {
      if (isApplyingOrch) return;
      isApplyingOrch = true;
      render();
      var pv = Number(orchDraft.plannerVal || 0);
      var ev = Number(orchDraft.executorVal || 0);
      var op = (typeof bridge.setHybridEnabled === 'function')
        ? bridge.setHybridEnabled(true, pv, ev)
        : ((pv === 0 && ev === 0 && typeof bridge.setDefault === 'function')
            ? bridge.setDefault()
            : bridge.setModels(pv, ev));
      Promise.resolve(op).then(function (ok) {
        isApplyingOrch = false;
        if (!ok) {
          setStatus('err', 'Unable to save Orchestrator preference. Try opening a chat first.');
          return;
        }
        if (typeof bridge.setHybridEnabled !== 'function' && typeof bridge.selectOrchestrator === 'function') {
          bridge.selectOrchestrator();
        }
        setStatus('ok', 'Hybrid Orchestrator applied and selected as active chat model!');
      }, function (err) {
        isApplyingOrch = false;
        setStatus('err', String(err && err.message ? err.message : err));
      });
    });

    applyRow.appendChild(applyBtn);
    card.appendChild(applyRow);
    body.appendChild(card);
  }

  function renderFooter() {
    var footer = document.createElement('div');
    footer.className = 'agy-ai-footer';

    var activeProfFooter = cfg.profiles.find(function (p) { return p && p.id === cfg.activeProfileId; }) || cfg.profiles[0];
    var footerHint = document.createElement('div');
    footerHint.className = 'agy-ai-hint';

    if (activeTab === 'orchestrator') {
      var bridge = window.__agOrchestratorBridge;
      var oState = (bridge && typeof bridge.getState === 'function') ? bridge.getState() : null;
      if (!oState) {
        footerHint.textContent = 'Swipe down to dismiss';
      } else if (!oState.hybridEnabled) {
        footerHint.textContent = 'Hybrid Orchestrator: OFF';
      } else if (oState.effectivePlanner && oState.effectiveExecutor) {
        footerHint.textContent = 'Hybrid ON: ' + oState.effectivePlanner.label + ' → ' + oState.effectiveExecutor.label;
      } else {
        footerHint.textContent = 'Hybrid Orchestrator: ON';
      }
    } else {
      footerHint.textContent = isSaving
        ? 'Saving & restarting Core Engine...'
        : (!hybridMode && !(activeProfFooter && isProfileUsable(activeProfFooter))
            ? 'No-Login BYOK Mode — Add an API key and tap Save & Apply'
            : (cfg.enabled
                ? 'Active: ' + (activeProfFooter ? activeProfFooter.name : 'BYOK')
                  + (cfg.autoFailover !== false ? ' (Auto-Failover ON)' : '')
                : 'Mode: Default Google Account'));
    }

    footer.appendChild(footerHint);

    if (activeTab !== 'orchestrator' || profilesDirty) {
      var footerBtns = document.createElement('div');
      footerBtns.className = 'agy-ai-row';
      footerBtns.style.width = 'auto';

      var saveBtn = document.createElement('button');
      saveBtn.type = 'button';
      saveBtn.className = 'agy-ai-btn agy-ai-btn-primary';
      saveBtn.disabled = isSaving;
      saveBtn.textContent = isSaving
        ? 'Applying...'
        : (activeTab === 'orchestrator' ? 'Save Profiles' : 'Save & Apply');
      saveBtn.addEventListener('click', saveProfilesConfig);

      footerBtns.appendChild(saveBtn);
      footer.appendChild(footerBtns);
    }

    shell.appendChild(footer);
  }

  function render() {
    var prevBodyEl = shell.querySelector('.agy-ai-body');
    var prevListEl = shell.querySelector('.agy-ai-models-list');
    var prevBodyScroll = prevBodyEl ? prevBodyEl.scrollTop : 0;
    var prevListScroll = prevListEl ? prevListEl.scrollTop : 0;

    shell.innerHTML = '';
    renderHeaderAndTabs();

    var body = document.createElement('div');
    body.className = 'agy-ai-body';

    if (activeTab === 'profiles') {
      renderProfilesTab(body);
    } else if (activeTab === 'edit') {
      renderEditProfileTab(body);
    } else {
      renderOrchestratorTab(body);
    }

    if (statusMsg) {
      var st = document.createElement('div');
      st.className = 'agy-ai-status ' + (statusType === 'err' ? 'err' : 'ok');
      st.textContent = statusMsg;
      body.appendChild(st);
    }

    shell.appendChild(body);
    renderFooter();

    if (prevBodyScroll > 0) {
      body.scrollTop = prevBodyScroll;
    }
    var newListEl = shell.querySelector('.agy-ai-models-list');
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

    // 2. Inject "Use API Key" next to the Welcome "Continue with Google" button and inline "Sign In" links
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
            apiBtn.className = 'agy-ai-btn agy-ai-btn-primary';
            apiBtn.style.width = '100%';
            apiBtn.style.marginTop = '8px';
            apiBtn.style.padding = '10px 14px';
            apiBtn.style.justifyContent = 'center';
            apiBtn.textContent = 'Use API Key (No Google Login)';
          } else {
            apiBtn.className = 'agy-ai-btn agy-ai-btn-sm';
            apiBtn.style.marginLeft = '8px';
            apiBtn.textContent = 'Use API Key';
          }
          apiBtn.addEventListener('click', function (ev) {
            ev.preventDefault();
            ev.stopPropagation();
            openAiModelsModal();
          });
          btn.parentElement.appendChild(apiBtn);

          if (isWelcomeGoogle && !isHybridModeViaBridge()) {
            var skipBtn = document.createElement('button');
            skipBtn.type = 'button';
            skipBtn.setAttribute('data-agy-ai-skip-btn', '1');
            skipBtn.className = 'agy-ai-btn';
            skipBtn.style.width = '100%';
            skipBtn.style.marginTop = '6px';
            skipBtn.style.padding = '8px 14px';
            skipBtn.style.justifyContent = 'center';
            skipBtn.style.opacity = '0.8';
            skipBtn.textContent = 'Skip Login (BYOK Mode)';
            skipBtn.addEventListener('click', function (ev) {
              ev.preventDefault();
              ev.stopPropagation();
              var b = ev.currentTarget;
              b.disabled = true;
              b.textContent = 'Starting BYOK Mode...';
              enterLocalByokModeViaBridge();
              waitForCoreRestart(12000).then(function () {
                window.location.reload();
              });
            });
            btn.parentElement.appendChild(skipBtn);
          }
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
