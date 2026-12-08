/**
 * Translates between CloudCode / Gemini GenerateContentRequest / GenerateContentResponse
 * payloads and OpenAI `/v1/chat/completions`, Anthropic `/v1/messages`, and native GenAI.
 *
 * Parity port of Android's GeminiWireTranslator.java.
 */

import { StringDecoder } from 'node:string_decoder';
import { normalizeEffortValue } from './profile-store.mjs';

function isPlainObject(v) {
  return Boolean(v && typeof v === 'object' && !Array.isArray(v));
}

export function normalizeJsonSchemaType(rawType) {
  if (typeof rawType !== 'string') return '';
  const t = rawType.trim();
  if (!t) return '';
  switch (t.toUpperCase()) {
    case 'OBJECT':
      return 'object';
    case 'STRING':
      return 'string';
    case 'NUMBER':
      return 'number';
    case 'INTEGER':
      return 'integer';
    case 'BOOLEAN':
      return 'boolean';
    case 'ARRAY':
      return 'array';
    case 'NULL':
      return 'null';
    case 'TYPE_UNSPECIFIED':
      return 'string';
    default:
      return t.toLowerCase();
  }
}

export function normalizeSchemaTypes(node) {
  if (Array.isArray(node)) {
    return node.map((item) => normalizeSchemaTypes(item));
  }
  if (isPlainObject(node)) {
    const dst = {};
    for (const [k, v] of Object.entries(node)) {
      if (k === 'type' && typeof v === 'string') {
        dst[k] = normalizeJsonSchemaType(v);
      } else if (k === 'nullable') {
        // Omit Gemini-specific nullable flag when forwarding to strict OpenAI/Anthropic schemas
        continue;
      } else {
        dst[k] = normalizeSchemaTypes(v);
      }
    }
    return dst;
  }
  return node;
}

function extractPartsText(parts) {
  if (!Array.isArray(parts)) return '';
  const pieces = [];
  for (const p of parts) {
    if (!isPlainObject(p)) continue;
    if (p.thought === true) continue;
    const txt = typeof p.text === 'string' ? p.text : '';
    if (txt) pieces.push(txt);
  }
  return pieces.join('\n');
}

function sanitizeToolCallId(rawId, fallbackPrefix, seq) {
  const id = typeof rawId === 'string' ? rawId.trim() : '';
  if (!id) return `${fallbackPrefix}_${seq}`;
  const cleaned = id.replace(/[^a-zA-Z0-9_-]/g, '_');
  return cleaned || `${fallbackPrefix}_${seq}`;
}

function stringifyToolResponse(respObj) {
  if (respObj == null) return '{}';
  if (typeof respObj === 'string') return respObj;
  try {
    return JSON.stringify(respObj);
  } catch {
    return '{}';
  }
}

function safeParseJsonObject(rawStr) {
  if (typeof rawStr !== 'string' || !rawStr.trim()) return {};
  try {
    const parsed = JSON.parse(rawStr);
    return isPlainObject(parsed) ? parsed : {};
  } catch {
    return {};
  }
}

export function mapEffortToAnthropicBudget(effort, maxTokens) {
  const norm = normalizeEffortValue(effort);
  if (!norm || norm === 'none') return 0;
  let budget;
  switch (norm) {
    case 'minimal':
      budget = 1024;
      break;
    case 'low':
      budget = 2048;
      break;
    case 'medium':
      budget = 8192;
      break;
    case 'high':
      budget = 16384;
      break;
    case 'xhigh':
      budget = 24576;
      break;
    case 'max':
      budget = 32768;
      break;
    default:
      return 0;
  }
  if (Number.isFinite(maxTokens) && maxTokens > 0) {
    const cap = Math.max(1024, Math.trunc(maxTokens) - 1024);
    if (budget > cap) budget = cap;
  }
  return budget;
}

export function mapEffortToGeminiLevel(effort) {
  const norm = normalizeEffortValue(effort);
  if (norm === 'minimal' || norm === 'low') return 'LOW';
  if (norm === 'medium') return 'MEDIUM';
  if (norm === 'high' || norm === 'xhigh' || norm === 'max') return 'HIGH';
  return '';
}

export function openAiUsageToGemini(usage) {
  if (!isPlainObject(usage)) return null;
  const prompt = Number(usage.prompt_tokens ?? usage.input_tokens ?? 0) || 0;
  const comp = Number(usage.completion_tokens ?? usage.output_tokens ?? 0) || 0;
  const total = Number(usage.total_tokens ?? prompt + comp) || prompt + comp;
  return {
    promptTokenCount: prompt,
    candidatesTokenCount: comp,
    totalTokenCount: total,
  };
}

export function mapOpenAiFinishReason(reason) {
  if (reason === 'length') return 'MAX_TOKENS';
  if (reason === 'content_filter') return 'SAFETY';
  return 'STOP';
}

export function mapAnthropicStopReason(reason) {
  if (reason === 'max_tokens') return 'MAX_TOKENS';
  return 'STOP';
}

export function buildCloudCodeResponseObject(parts, finishReason, usage) {
  const cand = {
    index: 0,
    content: {
      role: 'model',
      parts: Array.isArray(parts) ? parts : [],
    },
  };
  if (finishReason) {
    cand.finishReason = finishReason;
  }
  const resp = {
    candidates: [cand],
  };
  if (isPlainObject(usage)) {
    resp.usageMetadata = openAiUsageToGemini(usage);
  }
  return resp;
}

// ---------------------------------------------------------------------------
// Gemini -> OpenAI
// ---------------------------------------------------------------------------

export function geminiToOpenAiRequest(
  geminiReq,
  actualModelId,
  stream,
  reasoningEffort = '',
  providerId = '',
) {
  const req = isPlainObject(geminiReq) ? geminiReq : {};
  const out = {
    model: actualModelId,
    stream: Boolean(stream),
  };
  if (stream) {
    out.stream_options = { include_usage: true };
  }

  const normEffort = normalizeEffortValue(reasoningEffort);
  if (normEffort) {
    if (String(providerId || '').toLowerCase() === 'openrouter') {
      out.reasoning = { effort: normEffort };
    } else {
      out.reasoning_effort = normEffort;
    }
  }

  const messages = [];
  const sysInst = isPlainObject(req.systemInstruction)
    ? req.systemInstruction
    : isPlainObject(req.system_instruction)
      ? req.system_instruction
      : null;
  if (sysInst) {
    const sysText = extractPartsText(sysInst.parts);
    if (sysText) {
      messages.push({ role: 'system', content: sysText });
    }
  }

  const contents = Array.isArray(req.contents) ? req.contents : [];
  const lastCallIdByName = new Map();
  let toolSeq = 0;

  for (const turn of contents) {
    if (!isPlainObject(turn) || !Array.isArray(turn.parts)) continue;
    const role = String(turn.role || 'user').trim().toLowerCase();

    if (role === 'model' || role === 'assistant') {
      let textBuf = '';
      const toolCalls = [];
      const toolResponses = [];
      for (const p of turn.parts) {
        if (!isPlainObject(p)) continue;
        if (p.thought === true) continue;
        if (typeof p.text === 'string') {
          textBuf += p.text;
        }
        // Preserve CloudCode tool-result turns even when labeled role:"model"
        const fr = isPlainObject(p.functionResponse)
          ? p.functionResponse
          : isPlainObject(p.function_response)
            ? p.function_response
            : null;
        if (fr) {
          const frName = typeof fr.name === 'string' ? fr.name.trim() : '';
          let frCallId = typeof fr.id === 'string' ? fr.id.trim() : '';
          if (!frCallId) frCallId = lastCallIdByName.get(frName) || '';
          frCallId = sanitizeToolCallId(frCallId, `call_${frName}`, ++toolSeq);
          toolResponses.push({
            role: 'tool',
            tool_call_id: frCallId,
            content: stringifyToolResponse(fr.response),
          });
          continue;
        }
        const fc = isPlainObject(p.functionCall)
          ? p.functionCall
          : isPlainObject(p.function_call)
            ? p.function_call
            : null;
        if (fc) {
          const name = typeof fc.name === 'string' ? fc.name.trim() : '';
          if (!name) continue;
          const callId = sanitizeToolCallId(fc.id || '', `call_${name}`, ++toolSeq);
          lastCallIdByName.set(name, callId);
          const argsObj = isPlainObject(fc.args) ? fc.args : {};
          toolCalls.push({
            id: callId,
            type: 'function',
            function: {
              name,
              arguments: JSON.stringify(argsObj),
            },
          });
        }
      }
      if (textBuf.length > 0 || toolCalls.length > 0) {
        const asst = {
          role: 'assistant',
          content: textBuf.length > 0 ? textBuf : null,
        };
        if (toolCalls.length > 0) asst.tool_calls = toolCalls;
        messages.push(asst);
      }
      for (const tr of toolResponses) {
        messages.push(tr);
      }
    } else {
      const contentBlocks = [];
      const toolResponses = [];
      let hasMedia = false;
      let plainText = '';

      for (const p of turn.parts) {
        if (!isPlainObject(p)) continue;
        const fr = isPlainObject(p.functionResponse)
          ? p.functionResponse
          : isPlainObject(p.function_response)
            ? p.function_response
            : null;
        if (fr) {
          const name = typeof fr.name === 'string' ? fr.name.trim() : '';
          let callId = typeof fr.id === 'string' ? fr.id.trim() : '';
          if (!callId) callId = lastCallIdByName.get(name) || '';
          callId = sanitizeToolCallId(callId, `call_${name}`, ++toolSeq);
          toolResponses.push({
            role: 'tool',
            tool_call_id: callId,
            content: stringifyToolResponse(fr.response),
          });
          continue;
        }
        const inline = isPlainObject(p.inlineData)
          ? p.inlineData
          : isPlainObject(p.inline_data)
            ? p.inline_data
            : null;
        if (inline) {
          const mime = inline.mimeType || inline.mime_type || 'image/png';
          const data = typeof inline.data === 'string' ? inline.data : '';
          if (data) {
            hasMedia = true;
            contentBlocks.push({
              type: 'image_url',
              image_url: { url: `data:${mime};base64,${data}` },
            });
          }
          continue;
        }
        const txt = typeof p.text === 'string' ? p.text : '';
        if (txt) {
          plainText += txt;
          contentBlocks.push({ type: 'text', text: txt });
        }
      }

      for (const tr of toolResponses) {
        messages.push(tr);
      }
      if (hasMedia) {
        messages.push({ role: 'user', content: contentBlocks });
      } else if (plainText.length > 0) {
        messages.push({ role: 'user', content: plainText });
      }
    }
  }
  out.messages = messages;

  // Tools
  if (Array.isArray(req.tools)) {
    const openAiTools = [];
    for (const gt of req.tools) {
      if (!isPlainObject(gt)) continue;
      const decls = Array.isArray(gt.functionDeclarations)
        ? gt.functionDeclarations
        : Array.isArray(gt.function_declarations)
          ? gt.function_declarations
          : null;
      if (!decls) continue;
      for (const fd of decls) {
        if (!isPlainObject(fd)) continue;
        const fnName = typeof fd.name === 'string' ? fd.name.trim() : '';
        if (!fnName) continue;
        const fnObj = { name: fnName };
        if (typeof fd.description === 'string' && fd.description) {
          fnObj.description = fd.description;
        }
        const params = isPlainObject(fd.parameters)
          ? fd.parameters
          : isPlainObject(fd.parametersJsonSchema)
            ? fd.parametersJsonSchema
            : null;
        fnObj.parameters = params ? normalizeSchemaTypes(params) : { type: 'object', properties: {} };
        openAiTools.push({ type: 'function', function: fnObj });
      }
    }
    if (openAiTools.length > 0) {
      out.tools = openAiTools;
    }
  }

  // GenerationConfig
  const genCfg = isPlainObject(req.generationConfig)
    ? req.generationConfig
    : isPlainObject(req.generation_config)
      ? req.generation_config
      : null;
  if (genCfg) {
    if (typeof genCfg.temperature === 'number') out.temperature = genCfg.temperature;
    if (typeof genCfg.topP === 'number') out.top_p = genCfg.topP;
    if (typeof genCfg.maxOutputTokens === 'number' && genCfg.maxOutputTokens > 0) {
      out.max_tokens = Math.trunc(genCfg.maxOutputTokens);
    }
    if (Array.isArray(genCfg.stopSequences) && genCfg.stopSequences.length > 0) {
      out.stop = genCfg.stopSequences;
    }
  }

  return out;
}

export function convertOpenAiJsonToCloudCode(openAiResp) {
  const resp = isPlainObject(openAiResp) ? openAiResp : {};
  const parts = [];
  let finishReason = 'STOP';
  const choices = Array.isArray(resp.choices) ? resp.choices : [];
  if (choices.length > 0 && isPlainObject(choices[0])) {
    const ch = choices[0];
    finishReason = mapOpenAiFinishReason(ch.finish_reason || 'stop');
    const msg = isPlainObject(ch.message) ? ch.message : null;
    if (msg) {
      const reasoning =
        typeof msg.reasoning_content === 'string'
          ? msg.reasoning_content
          : typeof msg.reasoning === 'string'
            ? msg.reasoning
            : '';
      if (reasoning) {
        parts.push({ text: reasoning, thought: true });
      }
      if (typeof msg.content === 'string' && msg.content) {
        parts.push({ text: msg.content });
      }
      if (Array.isArray(msg.tool_calls)) {
        for (let i = 0; i < msg.tool_calls.length; i++) {
          const tc = msg.tool_calls[i];
          if (!isPlainObject(tc) || !isPlainObject(tc.function)) continue;
          const fn = tc.function;
          const name = typeof fn.name === 'string' ? fn.name : '';
          const argsObj = safeParseJsonObject(typeof fn.arguments === 'string' ? fn.arguments : '{}');
          parts.push({
            functionCall: {
              id: typeof tc.id === 'string' && tc.id ? tc.id : `call_${i}`,
              name,
              args: argsObj,
            },
          });
        }
      }
    }
  }
  const inner = buildCloudCodeResponseObject(parts, finishReason, resp.usage);
  return { response: inner };
}

/**
 * Incrementally parses SSE lines from a Node Readable stream and invokes `onLine(line)`.
 */
async function readSseLines(readable, onLine) {
  const decoder = new StringDecoder('utf8');
  let buffer = '';
  for await (const chunk of readable) {
    buffer += typeof chunk === 'string' ? chunk : decoder.write(chunk);
    let idx;
    while ((idx = buffer.indexOf('\n')) >= 0) {
      let line = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 1);
      if (line.endsWith('\r')) line = line.slice(0, -1);
      const stop = onLine(line);
      if (stop === true) return;
    }
  }
  buffer += decoder.end();
  if (buffer.length > 0) {
    const line = buffer.endsWith('\r') ? buffer.slice(0, -1) : buffer;
    onLine(line);
  }
}

export async function streamOpenAiSseToCloudCode(upstreamReadable, emitEvent) {
  const tcIds = new Map();
  const tcNames = new Map();
  const tcArgs = new Map();
  let toolCallsFlushed = false;

  const flushPendingToolCalls = (finishReason, usage) => {
    const parts = [];
    for (const [idx, name] of tcNames.entries()) {
      const id = tcIds.has(idx) ? tcIds.get(idx) : `call_${idx}`;
      const rawArgs = tcArgs.has(idx) ? tcArgs.get(idx) : '{}';
      parts.push({
        functionCall: {
          id,
          name,
          args: safeParseJsonObject(rawArgs),
        },
      });
    }
    emitEvent({ response: buildCloudCodeResponseObject(parts, finishReason, usage) });
  };

  await readSseLines(upstreamReadable, (line) => {
    if (!line.startsWith('data:')) return false;
    const data = line.slice(5).trim();
    if (!data) return false;
    if (data === '[DONE]') {
      if (!toolCallsFlushed && tcNames.size > 0) {
        flushPendingToolCalls('STOP', null);
        toolCallsFlushed = true;
      }
      return true;
    }
    let chunk;
    try {
      chunk = JSON.parse(data);
    } catch {
      return false;
    }
    if (!isPlainObject(chunk)) return false;

    const usage = isPlainObject(chunk.usage) ? chunk.usage : null;
    const choices = Array.isArray(chunk.choices) ? chunk.choices : [];
    if (choices.length === 0) {
      if (usage) {
        emitEvent({ response: { usageMetadata: openAiUsageToGemini(usage) } });
      }
      return false;
    }
    const ch = choices[0];
    if (!isPlainObject(ch)) return false;
    const delta = isPlainObject(ch.delta) ? ch.delta : null;
    const finishReason = typeof ch.finish_reason === 'string' ? ch.finish_reason : '';

    if (delta) {
      const reasoning =
        typeof delta.reasoning_content === 'string'
          ? delta.reasoning_content
          : typeof delta.reasoning === 'string'
            ? delta.reasoning
            : '';
      if (reasoning) {
        emitEvent({
          response: buildCloudCodeResponseObject([{ text: reasoning, thought: true }], null, usage),
        });
      }
      const text = typeof delta.content === 'string' ? delta.content : '';
      if (text) {
        emitEvent({
          response: buildCloudCodeResponseObject([{ text }], null, usage),
        });
      }
      if (Array.isArray(delta.tool_calls)) {
        for (let i = 0; i < delta.tool_calls.length; i++) {
          const tc = delta.tool_calls[i];
          if (!isPlainObject(tc)) continue;
          const idx = Number.isInteger(tc.index) ? tc.index : i;
          if (typeof tc.id === 'string' && tc.id) tcIds.set(idx, tc.id);
          if (isPlainObject(tc.function)) {
            if (typeof tc.function.name === 'string' && tc.function.name) {
              tcNames.set(idx, tc.function.name);
            }
            if (typeof tc.function.arguments === 'string' && tc.function.arguments) {
              tcArgs.set(idx, (tcArgs.get(idx) || '') + tc.function.arguments);
            }
          }
        }
      }
    }

    if (finishReason && finishReason !== 'null') {
      const gFinish = mapOpenAiFinishReason(finishReason);
      if (tcNames.size > 0 && !toolCallsFlushed) {
        flushPendingToolCalls(gFinish, usage);
        toolCallsFlushed = true;
      } else {
        emitEvent({
          response: buildCloudCodeResponseObject([], gFinish, usage),
        });
      }
    }
    return false;
  });

  if (!toolCallsFlushed && tcNames.size > 0) {
    flushPendingToolCalls('STOP', null);
  }
}

// ---------------------------------------------------------------------------
// Gemini -> Anthropic
// ---------------------------------------------------------------------------

function appendAnthropicMessage(messages, role, newBlocks) {
  if (messages.length > 0) {
    const prev = messages[messages.length - 1];
    if (prev && prev.role === role && Array.isArray(prev.content)) {
      prev.content.push(...newBlocks);
      return;
    }
  }
  messages.push({ role, content: newBlocks });
}

export function geminiToAnthropicRequest(
  geminiReq,
  actualModelId,
  profileJson,
  stream,
  reasoningEffort = '',
) {
  const req = isPlainObject(geminiReq) ? geminiReq : {};
  const out = {
    model: actualModelId,
    stream: Boolean(stream),
  };

  let maxTokens = 0;
  const genCfg = isPlainObject(req.generationConfig)
    ? req.generationConfig
    : isPlainObject(req.generation_config)
      ? req.generation_config
      : null;
  if (genCfg) {
    if (typeof genCfg.maxOutputTokens === 'number' && genCfg.maxOutputTokens > 0) {
      maxTokens = Math.trunc(genCfg.maxOutputTokens);
    }
    if (typeof genCfg.temperature === 'number') out.temperature = genCfg.temperature;
    if (typeof genCfg.topP === 'number') out.top_p = genCfg.topP;
    if (Array.isArray(genCfg.stopSequences) && genCfg.stopSequences.length > 0) {
      out.stop_sequences = genCfg.stopSequences;
    }
  }

  if (maxTokens <= 0 && isPlainObject(profileJson) && Array.isArray(profileJson.models)) {
    for (const m of profileJson.models) {
      if (isPlainObject(m) && m.modelId === actualModelId) {
        maxTokens = Number(m.maxOutputTokens) || 16384;
        break;
      }
    }
  }
  if (maxTokens <= 0) maxTokens = 16384;

  const normEffort = normalizeEffortValue(reasoningEffort);
  if (normEffort && normEffort !== 'none') {
    const budget = mapEffortToAnthropicBudget(normEffort, maxTokens);
    if (budget > 0) {
      if (maxTokens <= budget) {
        maxTokens = budget + 4096;
      }
      out.thinking = {
        type: 'enabled',
        budget_tokens: budget,
      };
      delete out.temperature;
    }
  }
  out.max_tokens = maxTokens;

  const sysInst = isPlainObject(req.systemInstruction)
    ? req.systemInstruction
    : isPlainObject(req.system_instruction)
      ? req.system_instruction
      : null;
  if (sysInst) {
    const sysText = extractPartsText(sysInst.parts);
    if (sysText) out.system = sysText;
  }

  const contents = Array.isArray(req.contents) ? req.contents : [];
  const anthMessages = [];
  const lastCallIdByName = new Map();
  let toolSeq = 0;

  for (const turn of contents) {
    if (!isPlainObject(turn) || !Array.isArray(turn.parts)) continue;
    const rawRole = String(turn.role || 'user').trim().toLowerCase();
    let anthRole = rawRole === 'model' || rawRole === 'assistant' ? 'assistant' : 'user';
    const blocks = [];

    for (const p of turn.parts) {
      if (!isPlainObject(p)) continue;
      if (p.thought === true) continue;

      const fc = isPlainObject(p.functionCall)
        ? p.functionCall
        : isPlainObject(p.function_call)
          ? p.function_call
          : null;
      if (fc) {
        const name = typeof fc.name === 'string' ? fc.name.trim() : '';
        if (!name) continue;
        const callId = sanitizeToolCallId(fc.id || '', `toolu_${name}`, ++toolSeq);
        lastCallIdByName.set(name, callId);
        blocks.push({
          type: 'tool_use',
          id: callId,
          name,
          input: isPlainObject(fc.args) ? fc.args : {},
        });
        continue;
      }

      const fr = isPlainObject(p.functionResponse)
        ? p.functionResponse
        : isPlainObject(p.function_response)
          ? p.function_response
          : null;
      if (fr) {
        const name = typeof fr.name === 'string' ? fr.name.trim() : '';
        let callId = typeof fr.id === 'string' ? fr.id.trim() : '';
        if (!callId) callId = lastCallIdByName.get(name) || '';
        callId = sanitizeToolCallId(callId, `toolu_${name}`, ++toolSeq);
        blocks.push({
          type: 'tool_result',
          tool_use_id: callId,
          content: stringifyToolResponse(fr.response),
        });
        anthRole = 'user';
        continue;
      }

      const inline = isPlainObject(p.inlineData)
        ? p.inlineData
        : isPlainObject(p.inline_data)
          ? p.inline_data
          : null;
      if (inline) {
        const mime = inline.mimeType || inline.mime_type || 'image/png';
        const data = typeof inline.data === 'string' ? inline.data : '';
        if (data) {
          blocks.push({
            type: 'image',
            source: {
              type: 'base64',
              media_type: mime,
              data,
            },
          });
        }
        continue;
      }

      const txt = typeof p.text === 'string' ? p.text : '';
      if (txt) {
        blocks.push({ type: 'text', text: txt });
      }
    }

    if (blocks.length > 0) {
      appendAnthropicMessage(anthMessages, anthRole, blocks);
    }
  }
  out.messages = anthMessages;

  // Tools
  if (Array.isArray(req.tools)) {
    const anthTools = [];
    for (const gt of req.tools) {
      if (!isPlainObject(gt)) continue;
      const decls = Array.isArray(gt.functionDeclarations)
        ? gt.functionDeclarations
        : Array.isArray(gt.function_declarations)
          ? gt.function_declarations
          : null;
      if (!decls) continue;
      for (const fd of decls) {
        if (!isPlainObject(fd)) continue;
        const fnName = typeof fd.name === 'string' ? fd.name.trim() : '';
        if (!fnName) continue;
        const toolObj = { name: fnName };
        if (typeof fd.description === 'string' && fd.description) {
          toolObj.description = fd.description;
        }
        const params = isPlainObject(fd.parameters)
          ? fd.parameters
          : isPlainObject(fd.parametersJsonSchema)
            ? fd.parametersJsonSchema
            : null;
        toolObj.input_schema = params ? normalizeSchemaTypes(params) : { type: 'object', properties: {} };
        anthTools.push(toolObj);
      }
    }
    if (anthTools.length > 0) {
      out.tools = anthTools;
    }
  }

  return out;
}

export function convertAnthropicJsonToCloudCode(anthResp) {
  const resp = isPlainObject(anthResp) ? anthResp : {};
  const parts = [];
  if (Array.isArray(resp.content)) {
    for (let i = 0; i < resp.content.length; i++) {
      const b = resp.content[i];
      if (!isPlainObject(b)) continue;
      if (b.type === 'thinking' && typeof b.thinking === 'string' && b.thinking) {
        parts.push({ text: b.thinking, thought: true });
      } else if (b.type === 'text' && typeof b.text === 'string' && b.text) {
        parts.push({ text: b.text });
      } else if (b.type === 'tool_use') {
        parts.push({
          functionCall: {
            id: typeof b.id === 'string' && b.id ? b.id : `toolu_${i}`,
            name: typeof b.name === 'string' ? b.name : '',
            args: isPlainObject(b.input) ? b.input : {},
          },
        });
      }
    }
  }

  let normUsage = null;
  if (isPlainObject(resp.usage)) {
    const inTok = Number(resp.usage.input_tokens || 0) || 0;
    const outTok = Number(resp.usage.output_tokens || 0) || 0;
    normUsage = {
      prompt_tokens: inTok,
      completion_tokens: outTok,
      total_tokens: inTok + outTok,
    };
  }
  const finish = mapAnthropicStopReason(resp.stop_reason || 'end_turn');
  return { response: buildCloudCodeResponseObject(parts, finish, normUsage) };
}

export async function streamAnthropicSseToCloudCode(upstreamReadable, emitEvent) {
  const toolIds = new Map();
  const toolNames = new Map();
  const toolInputJson = new Map();
  let inputTokens = 0;
  let outputTokens = 0;

  await readSseLines(upstreamReadable, (line) => {
    if (!line.startsWith('data:')) return false;
    const data = line.slice(5).trim();
    if (!data || data === '[DONE]') return false;
    let ev;
    try {
      ev = JSON.parse(data);
    } catch {
      return false;
    }
    if (!isPlainObject(ev)) return false;

    const type = typeof ev.type === 'string' ? ev.type : '';
    if (type === 'message_start') {
      if (isPlainObject(ev.message) && isPlainObject(ev.message.usage)) {
        inputTokens = Number(ev.message.usage.input_tokens || 0) || 0;
      }
    } else if (type === 'content_block_start') {
      const idx = Number.isInteger(ev.index) ? ev.index : 0;
      const cb = isPlainObject(ev.content_block) ? ev.content_block : null;
      if (cb && cb.type === 'tool_use') {
        toolIds.set(idx, typeof cb.id === 'string' && cb.id ? cb.id : `toolu_${idx}`);
        toolNames.set(idx, typeof cb.name === 'string' ? cb.name : '');
        toolInputJson.set(idx, '');
      }
    } else if (type === 'content_block_delta') {
      const idx = Number.isInteger(ev.index) ? ev.index : 0;
      const delta = isPlainObject(ev.delta) ? ev.delta : null;
      if (!delta) return false;
      if (delta.type === 'thinking_delta' && typeof delta.thinking === 'string' && delta.thinking) {
        emitEvent({
          response: buildCloudCodeResponseObject([{ text: delta.thinking, thought: true }], null, null),
        });
      } else if (delta.type === 'text_delta' && typeof delta.text === 'string' && delta.text) {
        emitEvent({
          response: buildCloudCodeResponseObject([{ text: delta.text }], null, null),
        });
      } else if (delta.type === 'input_json_delta' && typeof delta.partial_json === 'string' && delta.partial_json) {
        if (toolInputJson.has(idx)) {
          toolInputJson.set(idx, toolInputJson.get(idx) + delta.partial_json);
        }
      }
    } else if (type === 'content_block_stop') {
      const idx = Number.isInteger(ev.index) ? ev.index : 0;
      if (toolNames.has(idx)) {
        const name = toolNames.get(idx);
        const id = toolIds.get(idx);
        const rawJson = toolInputJson.get(idx) || '{}';
        toolNames.delete(idx);
        toolIds.delete(idx);
        toolInputJson.delete(idx);
        emitEvent({
          response: buildCloudCodeResponseObject(
            [
              {
                functionCall: {
                  id,
                  name,
                  args: safeParseJsonObject(rawJson),
                },
              },
            ],
            null,
            null,
          ),
        });
      }
    } else if (type === 'message_delta') {
      const delta = isPlainObject(ev.delta) ? ev.delta : null;
      const usage = isPlainObject(ev.usage) ? ev.usage : null;
      if (usage && usage.output_tokens != null) {
        outputTokens = Number(usage.output_tokens) || outputTokens;
      }
      const stopReason = delta && typeof delta.stop_reason === 'string' ? delta.stop_reason : '';
      if (stopReason && stopReason !== 'null') {
        emitEvent({
          response: buildCloudCodeResponseObject([], mapAnthropicStopReason(stopReason), {
            prompt_tokens: inputTokens,
            completion_tokens: outputTokens,
            total_tokens: inputTokens + outputTokens,
          }),
        });
      }
    }
    return false;
  });
}

// ---------------------------------------------------------------------------
// Native GenAI Helpers
// ---------------------------------------------------------------------------

export function applyGenAiThinkingEffort(innerGeminiReq, effectiveEffort) {
  if (!effectiveEffort) return innerGeminiReq;
  const genReq = JSON.parse(JSON.stringify(isPlainObject(innerGeminiReq) ? innerGeminiReq : {}));
  const cfgKey =
    Object.prototype.hasOwnProperty.call(genReq, 'generation_config') &&
    !Object.prototype.hasOwnProperty.call(genReq, 'generationConfig')
      ? 'generation_config'
      : 'generationConfig';
  if (!isPlainObject(genReq[cfgKey])) genReq[cfgKey] = {};
  if (!isPlainObject(genReq[cfgKey].thinkingConfig)) genReq[cfgKey].thinkingConfig = {};
  if (effectiveEffort === 'none') {
    genReq[cfgKey].thinkingConfig.thinkingBudget = 0;
  } else {
    const budget = mapEffortToAnthropicBudget(effectiveEffort, 65536);
    if (budget > 0) {
      genReq[cfgKey].thinkingConfig.thinkingBudget = budget;
    }
  }
  return genReq;
}

export async function wrapGenAiSseToCloudCode(upstreamReadable, emitEvent) {
  await readSseLines(upstreamReadable, (line) => {
    if (!line.startsWith('data:')) return false;
    const data = line.slice(5).trim();
    if (!data || data === '[DONE]') return false;
    let genResp;
    try {
      genResp = JSON.parse(data);
    } catch {
      return false;
    }
    emitEvent({ response: genResp });
    return false;
  });
}
