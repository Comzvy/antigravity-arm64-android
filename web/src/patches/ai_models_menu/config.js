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
var devSessionConfig = null;

function hasNativeAiConfigReader() {
  return !!(window.Android && typeof window.Android.getAiConfig === 'function');
}

function hasNativeAiConfigWriter() {
  return !!(window.Android && typeof window.Android.saveAiConfig === 'function');
}

function purgeLegacyLocalStorage() {
  try {
    if (typeof localStorage !== 'undefined' && localStorage && typeof localStorage.removeItem === 'function') {
      localStorage.removeItem(STORAGE_KEY);
    }
  } catch (_) {}
}

function stripSecretsFromConfig(cfg) {
  if (!cfg || typeof cfg !== 'object') return getDefaultConfig();
  var copy = JSON.parse(JSON.stringify(cfg));
  if (typeof copy.apiKey === 'string') copy.apiKey = '';
  if (copy.customHeaders && typeof copy.customHeaders === 'object') copy.customHeaders = {};
  if (Array.isArray(copy.profiles)) {
    copy.profiles.forEach(function (p) {
      if (!p || typeof p !== 'object') return;
      p.apiKey = '';
      p.customHeaders = {};
    });
  }
  if (copy.providers && typeof copy.providers === 'object') {
    Object.keys(copy.providers).forEach(function (pid) {
      var prov = copy.providers[pid];
      if (!prov || typeof prov !== 'object') return;
      prov.apiKey = '';
      prov.customHeaders = {};
    });
  }
  return copy;
}

function hasPlaintextSecrets(cfg) {
  if (!cfg || typeof cfg !== 'object') return false;
  if (typeof cfg.apiKey === 'string' && cfg.apiKey.trim()) return true;
  if (cfg.customHeaders && typeof cfg.customHeaders === 'object' && Object.keys(cfg.customHeaders).length > 0) return true;
  if (Array.isArray(cfg.profiles)) {
    for (var i = 0; i < cfg.profiles.length; i++) {
      var p = cfg.profiles[i];
      if (!p || typeof p !== 'object') continue;
      if (typeof p.apiKey === 'string' && p.apiKey.trim()) return true;
      if (p.customHeaders && typeof p.customHeaders === 'object' && Object.keys(p.customHeaders).length > 0) return true;
    }
  }
  if (cfg.providers && typeof cfg.providers === 'object') {
    var keys = Object.keys(cfg.providers);
    for (var j = 0; j < keys.length; j++) {
      var prov = cfg.providers[keys[j]];
      if (!prov || typeof prov !== 'object') continue;
      if (typeof prov.apiKey === 'string' && prov.apiKey.trim()) return true;
      if (prov.customHeaders && typeof prov.customHeaders === 'object' && Object.keys(prov.customHeaders).length > 0) return true;
    }
  }
  return false;
}

function saveSanitizedLocalCache(cfg) {
  try {
    if (typeof localStorage !== 'undefined' && localStorage && typeof localStorage.setItem === 'function') {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(stripSecretsFromConfig(cfg)));
    }
  } catch (_) {}
}

function scrubLegacyLocalStorageOnInit() {
  if (hasNativeAiConfigReader() || hasNativeAiConfigWriter()) {
    // AndroidBridge SharedPreferences is the single source of truth for BYOK secrets.
    purgeLegacyLocalStorage();
    return;
  }
  try {
    if (typeof localStorage !== 'undefined' && localStorage && typeof localStorage.getItem === 'function') {
      var raw = localStorage.getItem(STORAGE_KEY);
      if (raw) {
        var parsed = JSON.parse(raw);
        if (hasPlaintextSecrets(parsed)) {
          saveSanitizedLocalCache(parsed);
        }
      }
    }
  } catch (_) {
    purgeLegacyLocalStorage();
  }
}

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
  if (hasNativeAiConfigReader()) {
    purgeLegacyLocalStorage();
    try {
      var raw = window.Android.getAiConfig(getBridgeToken());
      if (raw && raw !== '{}') {
        var parsed = JSON.parse(raw);
        return mergeConfigs(defaults, parsed);
      }
    } catch (e) {
      console.warn('[AGY AI Models] Failed to read from AndroidBridge:', e);
    }
    return defaults;
  }
  if (devSessionConfig) {
    return mergeConfigs(defaults, JSON.parse(JSON.stringify(devSessionConfig)));
  }
  try {
    var local = localStorage.getItem(STORAGE_KEY);
    if (local) {
      var parsedLocal = JSON.parse(local);
      if (hasPlaintextSecrets(parsedLocal)) {
        saveSanitizedLocalCache(parsedLocal);
      }
      return mergeConfigs(defaults, stripSecretsFromConfig(parsedLocal));
    }
  } catch (_) {}
  return defaults;
}

function saveAiConfigToBridge(cfg) {
  if (hasNativeAiConfigWriter()) {
    purgeLegacyLocalStorage();
    try {
      var jsonStr = JSON.stringify(cfg);
      var ok = Boolean(window.Android.saveAiConfig(getBridgeToken(), jsonStr));
      if (window.__agGoogleAccounts && typeof window.__agGoogleAccounts.invalidateCache === 'function') {
        window.__agGoogleAccounts.invalidateCache();
      }
      return ok;
    } catch (e) {
      console.error('[AGY AI Models] saveAiConfig error:', e);
      return false;
    }
  }
  // Standalone browser dev fallback: keep full config only in closure memory;
  // never persist plaintext apiKey or customHeaders into localStorage.
  try {
    devSessionConfig = JSON.parse(JSON.stringify(cfg));
  } catch (_) {}
  saveSanitizedLocalCache(cfg);
  return true;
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
    if (hasNativeAiConfigReader() || hasNativeAiConfigWriter()) {
      purgeLegacyLocalStorage();
    } else if (ev && ev.toId) {
      var cfg = loadAiConfig();
      cfg.activeProfileId = ev.toId;
      devSessionConfig = JSON.parse(JSON.stringify(cfg));
      saveSanitizedLocalCache(cfg);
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

scrubLegacyLocalStorageOnInit();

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
      if (window.__agGoogleAccounts && typeof window.__agGoogleAccounts.invalidateCache === 'function') {
        window.__agGoogleAccounts.invalidateCache();
      }
      window.Android.beginAddGoogleAccount(getBridgeToken());
      return true;
    }
  } catch (_) {}
  return false;
}

function enterLocalByokModeViaBridge() {
  try {
    if (window.Android && typeof window.Android.enterLocalByokMode === 'function') {
      if (window.__agGoogleAccounts && typeof window.__agGoogleAccounts.invalidateCache === 'function') {
        window.__agGoogleAccounts.invalidateCache();
      }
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
