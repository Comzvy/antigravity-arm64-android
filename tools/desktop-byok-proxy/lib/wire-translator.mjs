/**
 * Translates between CloudCode / Gemini GenerateContentRequest / GenerateContentResponse
 * payloads and OpenAI `/v1/chat/completions`, Anthropic `/v1/messages`, and native GenAI.
 *
 * Parity port of Android's GeminiWireTranslator.java.
 */

import { StringDecoder } from 'node:string_decoder';
import { isDangerousPropKey, normalizeEffortValue } from './profile-store.mjs';

export const MAX_SSE_LINE_BYTES = 16 * 1024 * 1024;
const VISION_IMAGE_FLAT_TOKENS = 258;

function isPlainObject(v) {
  return Boolean(v && typeof v === 'object' && !Array.isArray(v));
}

function createToolCallIdTracker() {
  const queues = new Map();
  const latest = new Map();
  return {
    recordCall(name, callId) {
      if (!name || !callId) return;
      let q = queues.get(name);
      if (!q) {
        q = [];
        queues.set(name, q);
      }
      q.push(callId);
      latest.set(name, callId);
    },
    resolveResponseId(name, explicitId) {
      if (explicitId) {
        const q = queues.get(name);
        if (q && q.length > 0) {
          const idx = q.indexOf(explicitId);
          if (idx >= 0) q.splice(idx, 1);
        }
        return explicitId;
      }
      const q = queues.get(name);
      if (q && q.length > 0) {
        return q.shift();
      }
      return latest.get(name) || '';
    },
  };
}

/**
 * Estimates prompt tokens for fallback usage synthesis and countTokens,
 * excluding raw base64 image payloads (charging ~258 vision tokens per image).
 */
export function estimateApproxPromptTokens(payload) {
  if (payload == null) return 0;
  let textChars = 0;
  let imageTokens = 0;

  const walk = (node, depth) => {
    if (node == null || depth > 64) return;
    if (typeof node === 'string') {
      if (node.startsWith('data:image/') && node.includes(';base64,')) {
        imageTokens += VISION_IMAGE_FLAT_TOKENS;
      } else {
        textChars += node.length;
      }
      return;
    }
    if (typeof node === 'number' || typeof node === 'boolean') {
      textChars += String(node).length;
      return;
    }
    if (Array.isArray(node)) {
      for (const item of node) walk(item, depth + 1);
      return;
    }
    if (typeof node === 'object') {
      // Gemini inlineData / inline_data base64 blob
      if (
        (typeof node.mimeType === 'string' || typeof node.mime_type === 'string') &&
        typeof node.data === 'string' &&
        node.data.length > 0
      ) {
        imageTokens += VISION_IMAGE_FLAT_TOKENS;
        return;
      }
      // Anthropic base64 image source
      if (node.type === 'base64' && typeof node.data === 'string' && node.data.length > 0) {
        imageTokens += VISION_IMAGE_FLAT_TOKENS;
        return;
      }
      // OpenAI image_url with data: base64 URI
      if (node.type === 'image_url' && isPlainObject(node.image_url) && typeof node.image_url.url === 'string') {
        if (node.image_url.url.startsWith('data:')) {
          imageTokens += VISION_IMAGE_FLAT_TOKENS;
          return;
        }
      }
      for (const [k, v] of Object.entries(node)) {
        if (k === 'inlineData' || k === 'inline_data') {
          if (isPlainObject(v) && typeof v.data === 'string' && v.data.length > 0) {
            imageTokens += VISION_IMAGE_FLAT_TOKENS;
            continue;
          }
        }
        walk(v, depth + 1);
      }
    }
  };

  walk(payload, 0);
  if (textChars === 0 && imageTokens === 0) return 1;
  return Math.max(1, Math.floor((textChars + 3) / 4) + imageTokens);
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

export const MAX_SCHEMA_NESTING_DEPTH = 32;

export function normalizeSchemaTypes(node, depth = 0) {
  if (depth > MAX_SCHEMA_NESTING_DEPTH) {
    // Bail out gracefully on adversarial/recursive tool schemas instead of blowing the stack
    // or recursing without bound on a self-referential object graph.
    throw new Error(`Tool schema nesting depth exceeded ${MAX_SCHEMA_NESTING_DEPTH}`);
  }
  if (Array.isArray(node)) {
    return node.map((item) => normalizeSchemaTypes(item, depth + 1));
  }
  if (isPlainObject(node)) {
    const dst = {};
    for (const [k, v] of Object.entries(node)) {
      // Never copy prototype-polluting keys out of an upstream/client schema.
      if (isDangerousPropKey(k)) continue;
      if (k === 'type' && typeof v === 'string') {
        dst[k] = normalizeJsonSchemaType(v);
      } else if (k === 'nullable') {
        // Omit Gemini-specific nullable flag when forwarding to strict OpenAI/Anthropic schemas
        continue;
      } else {
        dst[k] = normalizeSchemaTypes(v, depth + 1);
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
  const out = {
    promptTokenCount: prompt,
    candidatesTokenCount: comp,
    totalTokenCount: total,
  };
  let cached = Number(usage.cached_content_tokens ?? 0) || 0;
  if (cached <= 0 && isPlainObject(usage.prompt_tokens_details)) {
    cached = Number(usage.prompt_tokens_details.cached_tokens ?? 0) || 0;
  }
  if (cached <= 0) {
    cached = Number(usage.cached_tokens ?? usage.cache_read_input_tokens ?? 0) || 0;
  }
  if (cached > 0) {
    out.cachedContentTokenCount = cached;
  }
  return out;
}

function hasPositiveUsage(usage) {
  const um = openAiUsageToGemini(usage);
  return Boolean(um && (um.promptTokenCount > 0 || um.candidatesTokenCount > 0));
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
  const callIdTracker = createToolCallIdTracker();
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
          let frCallId = callIdTracker.resolveResponseId(
            frName,
            typeof fr.id === 'string' ? fr.id.trim() : '',
          );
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
          callIdTracker.recordCall(name, callId);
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
          let callId = callIdTracker.resolveResponseId(
            name,
            typeof fr.id === 'string' ? fr.id.trim() : '',
          );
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

export function convertOpenAiJsonToCloudCode(openAiResp, approxPromptTokens = 0) {
  const resp = isPlainObject(openAiResp) ? openAiResp : {};
  const parts = [];
  let finishReason = 'STOP';
  let approxOutputChars = 0;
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
        approxOutputChars += reasoning.length;
        parts.push({ text: reasoning, thought: true });
      }
      if (typeof msg.content === 'string' && msg.content) {
        approxOutputChars += msg.content.length;
        parts.push({ text: msg.content });
      }
      if (Array.isArray(msg.tool_calls)) {
        for (let i = 0; i < msg.tool_calls.length; i++) {
          const tc = msg.tool_calls[i];
          if (!isPlainObject(tc) || !isPlainObject(tc.function)) continue;
          const fn = tc.function;
          const name = typeof fn.name === 'string' ? fn.name : '';
          const rawArgs = typeof fn.arguments === 'string' ? fn.arguments : '{}';
          approxOutputChars += rawArgs.length;
          const argsObj = safeParseJsonObject(rawArgs);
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
  let usage = isPlainObject(resp.usage) ? resp.usage : null;
  if ((!usage || !hasPositiveUsage(usage)) && approxPromptTokens > 0) {
    const estComp = approxOutputChars > 0 ? Math.max(1, Math.floor((approxOutputChars + 3) / 4)) : 0;
    usage = {
      prompt_tokens: approxPromptTokens,
      completion_tokens: estComp,
      total_tokens: approxPromptTokens + estComp,
    };
  }
  const inner = buildCloudCodeResponseObject(parts, finishReason, usage);
  return { response: inner };
}

/**
 * Incrementally parses SSE lines from a Node Readable stream and invokes `await onLine(line)`,
 * enforcing a per-line byte/char cap to prevent unbounded memory DoS.
 */
async function readSseLines(readable, onLine, { maxLineBytes = MAX_SSE_LINE_BYTES } = {}) {
  const decoder = new StringDecoder('utf8');
  let buffer = '';
  for await (const chunk of readable) {
    buffer += typeof chunk === 'string' ? chunk : decoder.write(chunk);
    let idx;
    while ((idx = buffer.indexOf('\n')) >= 0) {
      let line = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 1);
      if (line.endsWith('\r')) line = line.slice(0, -1);
      if (Buffer.byteLength(line, 'utf8') > maxLineBytes) {
        if (typeof readable.destroy === 'function' && !readable.destroyed) {
          readable.destroy();
        }
        throw new Error(`SSE line exceeds maximum allowed size (${maxLineBytes} bytes)`);
      }
      const stop = await onLine(line);
      if (stop === true) return;
    }
    if (Buffer.byteLength(buffer, 'utf8') > maxLineBytes) {
      if (typeof readable.destroy === 'function' && !readable.destroyed) {
        readable.destroy();
      }
      throw new Error(`SSE line exceeds maximum allowed size (${maxLineBytes} bytes)`);
    }
  }
  buffer += decoder.end();
  if (buffer.length > 0) {
    const line = buffer.endsWith('\r') ? buffer.slice(0, -1) : buffer;
    if (Buffer.byteLength(line, 'utf8') > maxLineBytes) {
      throw new Error(`SSE line exceeds maximum allowed size (${maxLineBytes} bytes)`);
    }
    await onLine(line);
  }
}

function parseStreamOptions(optionsOrApproxPromptTokens) {
  if (typeof optionsOrApproxPromptTokens === 'number') {
    return {
      approxPromptTokens: Number.isFinite(optionsOrApproxPromptTokens) ? Math.max(0, Math.trunc(optionsOrApproxPromptTokens)) : 0,
      maxLineBytes: MAX_SSE_LINE_BYTES,
    };
  }
  const opts = isPlainObject(optionsOrApproxPromptTokens) ? optionsOrApproxPromptTokens : {};
  return {
    approxPromptTokens: Number.isFinite(opts.approxPromptTokens) ? Math.max(0, Math.trunc(opts.approxPromptTokens)) : 0,
    maxLineBytes: Number.isFinite(opts.maxLineBytes) && opts.maxLineBytes > 0 ? Math.trunc(opts.maxLineBytes) : MAX_SSE_LINE_BYTES,
  };
}

export async function streamOpenAiSseToCloudCode(upstreamReadable, emitEvent, optionsOrApproxPromptTokens = 0) {
  const { approxPromptTokens, maxLineBytes } = parseStreamOptions(optionsOrApproxPromptTokens);
  const tcIds = new Map();
  const tcNames = new Map();
  const tcArgs = new Map();
  let toolCallsFlushed = false;
  let emittedUsage = false;
  let approxOutputChars = 0;

  const flushPendingToolCalls = async (finishReason, usage) => {
    const parts = [];
    const sortedIndices = Array.from(tcNames.keys()).sort((a, b) => a - b);
    for (const idx of sortedIndices) {
      const name = tcNames.get(idx);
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
    await emitEvent({ response: buildCloudCodeResponseObject(parts, finishReason, usage) });
  };

  await readSseLines(
    upstreamReadable,
    async (line) => {
      if (!line.startsWith('data:')) return false;
      const data = line.slice(5).trim();
      if (!data) return false;
      if (data === '[DONE]') {
        if (!toolCallsFlushed && tcNames.size > 0) {
          await flushPendingToolCalls('STOP', null);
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

      let usage = isPlainObject(chunk.usage) ? chunk.usage : null;
      const choices = Array.isArray(chunk.choices) ? chunk.choices : [];
      if (choices.length === 0) {
        if (usage) {
          await emitEvent({ response: { usageMetadata: openAiUsageToGemini(usage) } });
          if (hasPositiveUsage(usage)) emittedUsage = true;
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
          approxOutputChars += reasoning.length;
          await emitEvent({
            response: buildCloudCodeResponseObject([{ text: reasoning, thought: true }], null, usage),
          });
          if (usage) {
            if (hasPositiveUsage(usage)) emittedUsage = true;
            usage = null;
          }
        }
        const text = typeof delta.content === 'string' ? delta.content : '';
        if (text) {
          approxOutputChars += text.length;
          await emitEvent({
            response: buildCloudCodeResponseObject([{ text }], null, usage),
          });
          if (usage) {
            if (hasPositiveUsage(usage)) emittedUsage = true;
            usage = null;
          }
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
                approxOutputChars += tc.function.arguments.length;
                tcArgs.set(idx, (tcArgs.get(idx) || '') + tc.function.arguments);
              }
            }
          }
        }
      }

      if (finishReason && finishReason !== 'null') {
        const gFinish = mapOpenAiFinishReason(finishReason);
        if (tcNames.size > 0 && !toolCallsFlushed) {
          await flushPendingToolCalls(gFinish, usage);
          toolCallsFlushed = true;
        } else {
          await emitEvent({
            response: buildCloudCodeResponseObject([], gFinish, usage),
          });
        }
        if (usage) {
          if (hasPositiveUsage(usage)) emittedUsage = true;
          usage = null;
        }
      } else if (usage) {
        await emitEvent({ response: { usageMetadata: openAiUsageToGemini(usage) } });
        if (hasPositiveUsage(usage)) emittedUsage = true;
        usage = null;
      }
      return false;
    },
    { maxLineBytes },
  );

  if (!toolCallsFlushed && tcNames.size > 0) {
    await flushPendingToolCalls('STOP', null);
    toolCallsFlushed = true;
  }

  if (!emittedUsage && approxPromptTokens > 0) {
    const estComp = approxOutputChars > 0 ? Math.max(1, Math.floor((approxOutputChars + 3) / 4)) : 0;
    await emitEvent({
      response: {
        usageMetadata: openAiUsageToGemini({
          prompt_tokens: approxPromptTokens,
          completion_tokens: estComp,
          total_tokens: approxPromptTokens + estComp,
        }),
      },
    });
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
      delete out.top_p;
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
  const callIdTracker = createToolCallIdTracker();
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
        callIdTracker.recordCall(name, callId);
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
        let callId = callIdTracker.resolveResponseId(
          name,
          typeof fr.id === 'string' ? fr.id.trim() : '',
        );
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

export function convertAnthropicJsonToCloudCode(anthResp, approxPromptTokens = 0) {
  const resp = isPlainObject(anthResp) ? anthResp : {};
  const parts = [];
  let approxOutputChars = 0;
  if (Array.isArray(resp.content)) {
    for (let i = 0; i < resp.content.length; i++) {
      const b = resp.content[i];
      if (!isPlainObject(b)) continue;
      if (b.type === 'thinking' && typeof b.thinking === 'string' && b.thinking) {
        approxOutputChars += b.thinking.length;
        parts.push({ text: b.thinking, thought: true });
      } else if (b.type === 'text' && typeof b.text === 'string' && b.text) {
        approxOutputChars += b.text.length;
        parts.push({ text: b.text });
      } else if (b.type === 'tool_use') {
        const inputObj = isPlainObject(b.input) ? b.input : {};
        try {
          approxOutputChars += JSON.stringify(inputObj).length;
        } catch {
          // ignore
        }
        parts.push({
          functionCall: {
            id: typeof b.id === 'string' && b.id ? b.id : `toolu_${i}`,
            name: typeof b.name === 'string' ? b.name : '',
            args: inputObj,
          },
        });
      }
    }
  }

  let normUsage = null;
  if (isPlainObject(resp.usage)) {
    const baseIn = Number(resp.usage.input_tokens || 0) || 0;
    const cacheCreate = Number(resp.usage.cache_creation_input_tokens || 0) || 0;
    const cacheRead = Number(resp.usage.cache_read_input_tokens || 0) || 0;
    let inTok = baseIn + cacheCreate + cacheRead;
    if (inTok <= 0 && approxPromptTokens > 0) {
      inTok = approxPromptTokens;
    }
    let outTok = Number(resp.usage.output_tokens || 0) || 0;
    if (outTok <= 0 && approxOutputChars > 0 && approxPromptTokens > 0 && inTok === approxPromptTokens) {
      outTok = Math.max(1, Math.floor((approxOutputChars + 3) / 4));
    }
    normUsage = {
      prompt_tokens: inTok,
      completion_tokens: outTok,
      total_tokens: inTok + outTok,
    };
    if (cacheRead > 0) {
      normUsage.cached_content_tokens = cacheRead;
    }
  } else if (approxPromptTokens > 0) {
    const estOut = approxOutputChars > 0 ? Math.max(1, Math.floor((approxOutputChars + 3) / 4)) : 0;
    normUsage = {
      prompt_tokens: approxPromptTokens,
      completion_tokens: estOut,
      total_tokens: approxPromptTokens + estOut,
    };
  }
  const finish = mapAnthropicStopReason(resp.stop_reason || 'end_turn');
  return { response: buildCloudCodeResponseObject(parts, finish, normUsage) };
}

export async function streamAnthropicSseToCloudCode(upstreamReadable, emitEvent, optionsOrApproxPromptTokens = 0) {
  const { approxPromptTokens, maxLineBytes } = parseStreamOptions(optionsOrApproxPromptTokens);
  const toolIds = new Map();
  const toolNames = new Map();
  const toolInputJson = new Map();
  let inputTokens = 0;
  let cacheReadTokens = 0;
  let outputTokens = 0;
  let approxOutputChars = 0;
  let emittedUsage = false;

  const flushPendingToolBlocks = async () => {
    if (toolNames.size === 0) return;
    const sortedIndices = Array.from(toolNames.keys()).sort((a, b) => a - b);
    for (const idx of sortedIndices) {
      const name = toolNames.get(idx);
      const id = toolIds.get(idx);
      const rawJson = toolInputJson.get(idx) || '{}';
      toolNames.delete(idx);
      toolIds.delete(idx);
      toolInputJson.delete(idx);
      await emitEvent({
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
  };

  await readSseLines(
    upstreamReadable,
    async (line) => {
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
      if (type === 'error') {
        const msg =
          isPlainObject(ev.error) && typeof ev.error.message === 'string' && ev.error.message
            ? ev.error.message
            : typeof ev.message === 'string' && ev.message
              ? ev.message
              : 'Anthropic SSE stream error';
        throw new Error(msg);
      }
      if (type === 'message_start') {
        if (isPlainObject(ev.message) && isPlainObject(ev.message.usage)) {
          const u = ev.message.usage;
          const baseIn = Number(u.input_tokens || 0) || 0;
          const cacheCreate = Number(u.cache_creation_input_tokens || 0) || 0;
          const cacheRead = Number(u.cache_read_input_tokens || 0) || 0;
          inputTokens = baseIn + cacheCreate + cacheRead;
          cacheReadTokens = cacheRead;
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
          approxOutputChars += delta.thinking.length;
          await emitEvent({
            response: buildCloudCodeResponseObject([{ text: delta.thinking, thought: true }], null, null),
          });
        } else if (delta.type === 'text_delta' && typeof delta.text === 'string' && delta.text) {
          approxOutputChars += delta.text.length;
          await emitEvent({
            response: buildCloudCodeResponseObject([{ text: delta.text }], null, null),
          });
        } else if (delta.type === 'input_json_delta' && typeof delta.partial_json === 'string' && delta.partial_json) {
          if (toolInputJson.has(idx)) {
            approxOutputChars += delta.partial_json.length;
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
          await emitEvent({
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
        if (usage) {
          if (
            usage.input_tokens != null ||
            usage.cache_creation_input_tokens != null ||
            usage.cache_read_input_tokens != null
          ) {
            const deltaIn =
              (Number(usage.input_tokens || 0) || 0) +
              (Number(usage.cache_creation_input_tokens || 0) || 0) +
              (Number(usage.cache_read_input_tokens || 0) || 0);
            if (deltaIn > inputTokens) {
              inputTokens = deltaIn;
            }
            const deltaCacheRead = Number(usage.cache_read_input_tokens || 0) || 0;
            if (deltaCacheRead > cacheReadTokens) {
              cacheReadTokens = deltaCacheRead;
            }
          }
          if (usage.output_tokens != null) {
            outputTokens = Number(usage.output_tokens) || outputTokens;
          }
        }
        const stopReason = delta && typeof delta.stop_reason === 'string' ? delta.stop_reason : '';
        if (stopReason && stopReason !== 'null') {
          await flushPendingToolBlocks();
          const effIn = inputTokens > 0 ? inputTokens : approxPromptTokens;
          const effOut =
            outputTokens > 0
              ? outputTokens
              : approxOutputChars > 0
                ? Math.max(1, Math.floor((approxOutputChars + 3) / 4))
                : 0;
          let uObj = null;
          if (effIn > 0 || effOut > 0) {
            uObj = {
              prompt_tokens: effIn,
              completion_tokens: effOut,
              total_tokens: effIn + effOut,
            };
            if (cacheReadTokens > 0) {
              uObj.cached_content_tokens = cacheReadTokens;
            }
            emittedUsage = true;
          }
          await emitEvent({
            response: buildCloudCodeResponseObject([], mapAnthropicStopReason(stopReason), uObj),
          });
        }
      }
      return false;
    },
    { maxLineBytes },
  );

  // Flush any pending Anthropic tool_use blocks if stream reached EOF before content_block_stop
  await flushPendingToolBlocks();

  if (!emittedUsage && (inputTokens > 0 || approxPromptTokens > 0)) {
    const effIn = inputTokens > 0 ? inputTokens : approxPromptTokens;
    const effOut =
      outputTokens > 0
        ? outputTokens
        : approxOutputChars > 0
          ? Math.max(1, Math.floor((approxOutputChars + 3) / 4))
          : 0;
    const uObj = {
      prompt_tokens: effIn,
      completion_tokens: effOut,
      total_tokens: effIn + effOut,
    };
    if (cacheReadTokens > 0) {
      uObj.cached_content_tokens = cacheReadTokens;
    }
    await emitEvent({
      response: {
        usageMetadata: openAiUsageToGemini(uObj),
      },
    });
  }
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

export async function wrapGenAiSseToCloudCode(upstreamReadable, emitEvent, options = {}) {
  const { maxLineBytes } = parseStreamOptions(options);
  await readSseLines(
    upstreamReadable,
    async (line) => {
      if (!line.startsWith('data:')) return false;
      const data = line.slice(5).trim();
      if (!data || data === '[DONE]') return false;
      let genResp;
      try {
        genResp = JSON.parse(data);
      } catch {
        return false;
      }
      await emitEvent({ response: genResp });
      return false;
    },
    { maxLineBytes },
  );
}
