#!/usr/bin/env node
/**
 * web/patch_main.js - Node.js equivalent of web/patch_main.py for Windows/offline builds.
 */
'use strict';

const fs = require('fs');
const path = require('path');

function patchAppearance(content) {
  if (content.includes('Desktop Mode') || content.includes('ag_desktop_mode')) {
    console.log('[web-patch] Desktop Mode toggle already present in main.js');
    return [content, false];
  }
  const tIdx = content.indexOf('{label:"Theme"');
  let hm = null, tm = null, reactId = 'D', winStart = 0;
  if (tIdx !== -1) {
    winStart = Math.max(0, tIdx - 600);
    const win = content.slice(winStart, Math.min(content.length, tIdx + 500));
    const hookReV233 = /([A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==3;(?:var\s+)?[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==2;)(?=return\s+[A-Za-z0-9_$]+\.createElement\([^,]+,null,[A-Za-z0-9_$]+\.createElement\([^,]+,\{title:"Appearance")/;
    const hookReV211 = /(var\s+[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==3,\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==2,\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+=>\s*[A-Za-z0-9_$]+=>\{[^}]{0,400}\};)/;
    hm = hookReV233.exec(win) || hookReV211.exec(win);
    tm = /([A-Za-z0-9_$]+)\.createElement\(([A-Za-z0-9_$]+),\{label:"Theme",.*?onSelect:[A-Za-z0-9_$]+\}\)/.exec(win);
    if (tm) reactId = tm[1];
  }
  if (!hm || !tm) throw new Error('appearance patterns not matched');

  const origHook = hm[1];
  const injHook =
    `var [isDesktop,setIsDesktop]=(0,${reactId}.useState)(()=>{try{if(window.Android&&typeof window.Android.isDesktopMode==='function')return window.Android.isDesktopMode();var s=localStorage.getItem('ag_desktop_mode');return s===null?!1:s==='true'}catch(_){return !1}});` +
    `var onDesktopToggle=(0,${reactId}.useCallback)(v=>{setIsDesktop(v);try{localStorage.setItem('ag_desktop_mode',String(v));if(window.Android&&typeof window.Android.setDesktopMode==='function')window.Android.setDesktopMode(v)}catch(_){}},[]);` +
    origHook;

  let itemComp = 'bT', switchComp = 'eT';
  for (const m of content.matchAll(/rightElement:/g)) {
    const rw = content.slice(Math.max(0, m.index - 180), Math.min(content.length, m.index + 180));
    const sw = /([A-Za-z0-9_$]+)\.createElement\(([A-Za-z0-9_$]+),\{label:[^}]+,rightElement:[A-Za-z0-9_$]+\.createElement\(([A-Za-z0-9_$]+),\{checked:/.exec(rw);
    if (sw) { itemComp = sw[2]; switchComp = sw[3]; break; }
  }
  const origTheme = tm[0];
  const injTheme = origTheme +
    `,${reactId}.createElement(${itemComp},{label:"Desktop Mode",description:"Use desktop viewport and user agent for the workspace",rightElement:${reactId}.createElement(${switchComp},{checked:isDesktop,onCheckedChange:onDesktopToggle})})`;

  const hookAbsStart = winStart + hm.index;
  const hookAbsEnd = hookAbsStart + origHook.length;
  content = (content.slice(0, hookAbsStart) + injHook + content.slice(hookAbsEnd)).replace(origTheme, injTheme);
  return [content, true];
}

function patchVoiceInput(content) {
  if (content.includes('__agVoiceBridge')) return [content, false];
  let mod = false;
  content = content.replace(
    /c\|\|\(c=([A-Za-z0-9_$]+)\(a\.stateProvider,([A-Za-z0-9_$]+)=>\(\2=\2\[b\]\)\?!\2\.disabled:!1\),a\.experimentEnabledProviders\.set\(b,c\)\)/,
    (_, fnId, argId) => {
      mod = true;
      return `c||(c=${fnId}(a.stateProvider,${argId}=>(${argId}=${argId}[b])?!${argId}.disabled:(b==="enable-audio-transcription"||b==="enable-remote-ai"||b==="enable-github-decorator"||b==="enable-voice-relay")),a.experimentEnabledProviders.set(b,c))`;
    }
  );
  const micOrig = 'var h=g(await f(navigator.mediaDevices.enumerateDevices())).some(k=>k.kind==="audioinput");b(h)}else b(!1)';
  if (content.includes(micOrig)) {
    content = content.replace(micOrig, 'var h=g(await f(navigator.mediaDevices.enumerateDevices())).some(k=>k.kind==="audioinput");b(h||!!window.__agVoiceBridge?.hasMicrophone?.())}else b(!!window.__agVoiceBridge?.hasMicrophone?.())');
    mod = true;
  }
  content = content.replace(
    /streamAudioTranscription:\(\.\.\.([A-Za-z0-9_$]+)\)=>\s*f\(([A-Za-z0-9_$]+)=>\2\.streamAudioTranscription\(\.\.\.\1\)\),sendAudioChunk:async\s+([A-Za-z0-9_$]+)=>f\(async\s+([A-Za-z0-9_$]+)=>\4\.sendAudioChunk\(\3\)\),endAudioSession:async\s+([A-Za-z0-9_$]+)=>f\(async\s+([A-Za-z0-9_$]+)=>\6\.endAudioSession\(\5\)\),/,
    (_, u1, v1, u2, v2, u3, v3) => {
      mod = true;
      return (
        `streamAudioTranscription:(...${u1})=>window.__agVoiceBridge?window.__agVoiceBridge.streamAudioTranscription(${u1}[0],${u1}[1],()=>f(${v1}=>${v1}.streamAudioTranscription(...${u1}))):f(${v1}=>${v1}.streamAudioTranscription(...${u1})),` +
        `sendAudioChunk:async ${u2}=>window.__agVoiceBridge?window.__agVoiceBridge.sendAudioChunk(${u2},()=>f(async ${v2}=>${v2}.sendAudioChunk(${u2}))):f(async ${v2}=>${v2}.sendAudioChunk(${u2})),` +
        `endAudioSession:async ${u3}=>window.__agVoiceBridge?window.__agVoiceBridge.endAudioSession(${u3},()=>f(async ${v3}=>${v3}.endAudioSession(${u3}))):f(async ${v3}=>${v3}.endAudioSession(${u3})),`
      );
    }
  );
  content = content.replace(
    /(async function [A-Za-z0-9_$]+\(a,b\)\{)(var c=e,d=e;try\{let f=typeof b==="string"\|\|b===void 0\?\{deviceId:b,autoGainControl:!1\}:b)/,
    '$1if(b&&typeof b==="object"&&b.createAudioContext&&window.__agVoiceBridge?.shouldUseNativeMic?.())return{ctx:null,stream:null,sampleRate:16E3,setDevice:()=>Promise.resolve(),reconnect:()=>Promise.resolve(),stop:()=>Promise.resolve()};$2'
  );
  return [content, mod];
}

function patchOnboardingLayout(content) {
  let mod = false;
  const pairs = [
    ['className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-[480px] max-w-full max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-center gap-4 mb-4"',
     'className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-full max-w-[440px] box-border max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-center gap-4 mb-4"'],
    ['className:"w-[480px] max-w-full min-h-0 max-h-full flex flex-col overflow-hidden p-6"',
     'className:"w-full max-w-[440px] box-border min-h-0 max-h-full flex flex-col overflow-hidden p-6"'],
    ['className:"w-[480px] max-w-full p-6"',
     'className:"w-full max-w-[440px] box-border p-6"'],
    ['enableTerminalSandbox:!0,cascadeAutoExecutionPolicy:F.CascadeCommandsAutoExecution.PROCEED_IN_SANDBOX',
     'enableTerminalSandbox:!1,cascadeAutoExecutionPolicy:F.CascadeCommandsAutoExecution.EAGER'],
    ['enableTerminalSandbox:!0,cascadeAutoExecutionPolicy:F.CascadeCommandsAutoExecution.AUTO',
     'enableTerminalSandbox:!1,cascadeAutoExecutionPolicy:F.CascadeCommandsAutoExecution.EAGER'],
    ['default:return{sandboxMode:!0,autoExecutionPolicy:F.CascadeCommandsAutoExecution.PROCEED_IN_SANDBOX',
     'default:return{sandboxMode:!1,autoExecutionPolicy:F.CascadeCommandsAutoExecution.EAGER'],
    ['sandboxMode:!0,autoExecutionPolicy:I.CascadeCommandsAutoExecution.PROCEED_IN_SANDBOX',
     'sandboxMode:!1,autoExecutionPolicy:I.CascadeCommandsAutoExecution.EAGER'],
  ];
  for (const [o, n] of pairs) {
    if (content.includes(o)) {
      content = content.replaceAll(o, n);
      mod = true;
    }
  }
  return [content, mod];
}

function patchMcpPluginsFallback(content) {
  if (content.includes('__agMcpPluginsFallback')) return [content, false];
  let mod = false;
  content = content.replace(
    /getAvailableCascadePlugins:async\s+([A-Za-z0-9_$]+)=>f\(([A-Za-z0-9_$]+)=>\2\.getAvailableCascadePlugins\(([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+),\1\)\)\),\s*getBuildWithGooglePlugins:async\(\)=>f\(([A-Za-z0-9_$]+)=>\5\.getBuildWithGooglePlugins\(\3\(([A-Za-z0-9_$]+),\s*\{\}\)\)\),\s*downloadBuildWithGooglePlugin:async\s+([A-Za-z0-9_$]+)=>f\(async\s+([A-Za-z0-9_$]+)=>\{var\s+([A-Za-z0-9_$]+)=\3\(([A-Za-z0-9_$]+)\);\9\.pluginId=\7\.uid;return\s+\8\.downloadBuildWithGooglePlugin\(\9\)\}\),\s*deletePlugin:async\s+([A-Za-z0-9_$]+)=>f\(async\s+([A-Za-z0-9_$]+)=>\{var\s+([A-Za-z0-9_$]+)=\3\(([A-Za-z0-9_$]+)\);\s*\13\.pluginId=\11\.pluginId;return\s+\12\.deletePlugin\(\13\)\}\)/,
    (_, u1, v1, cfn, tAvail, u2, tBwg, u3, v3, w3, tDl, u4, v4, w4, tDel) => {
      mod = true;
      return (
        `getAvailableCascadePlugins:async ${u1}=>{try{var r=await f(${v1}=>${v1}.getAvailableCascadePlugins(${cfn}(${tAvail},${u1})));if(r&&r.plugins&&r.plugins.length>0)return r}catch(_){}return window.__agMcpPluginsFallback?window.__agMcpPluginsFallback.getAvailableCascadePlugins(${u1}):{plugins:[]}},` +
        `getBuildWithGooglePlugins:async()=>{try{var r=await f(${u2}=>${u2}.getBuildWithGooglePlugins(${cfn}(${tBwg},{})));if(r&&r.plugins&&r.plugins.length>0)return r}catch(_){}return window.__agMcpPluginsFallback?window.__agMcpPluginsFallback.getBuildWithGooglePlugins():{plugins:[]}},` +
        `downloadBuildWithGooglePlugin:async ${u3}=>{try{return await f(async ${v3}=>{var ${w3}=${cfn}(${tDl});${w3}.pluginId=${u3}.uid;return ${v3}.downloadBuildWithGooglePlugin(${w3})})}catch(e){if(window.__agMcpPluginsFallback)return window.__agMcpPluginsFallback.installPluginLocally(${u3}.uid);throw e}},` +
        `deletePlugin:async ${u4}=>{try{return await f(async ${v4}=>{var ${w4}=${cfn}(${tDel});${w4}.pluginId=${u4}.pluginId;return ${v4}.deletePlugin(${w4})})}catch(e){if(window.__agMcpPluginsFallback)return window.__agMcpPluginsFallback.removePluginLocally(${u4}.pluginId);throw e}}`
      );
    }
  );
  return [content, mod];
}

function patchVoiceModeWorklet(content) {
  if (content.includes('__agVoiceMicWorkletPatch')) return [content, false];
  let mod = false;
  const wAnc = content.indexOf('.audioWorklet.addModule("data:application/javascript;base64,"+btoa(');
  if (wAnc !== -1) {
    const ws = Math.max(0, wAnc - 40), we = Math.min(content.length, wAnc + 160);
    const wWin = content.slice(ws, we);
    const mW = /([A-Za-z0-9_$]+)\.audioWorklet\.addModule\("data:application\/javascript;base64,"\+btoa\(([A-Za-z0-9_$]+)\)\)/.exec(wWin);
    if (mW) {
      const [full, ctxVar, srcVar] = mW;
      const repl =
        `(/*__agVoiceMicWorkletPatch*/async()=>{try{return await ${ctxVar}.audioWorklet.addModule("./audio_processor.js")}catch(_a){try{var _b=URL.createObjectURL(new Blob([${srcVar}],{type:"application/javascript"}));try{return await ${ctxVar}.audioWorklet.addModule(_b)}finally{URL.revokeObjectURL(_b)}}catch(_c){return ${ctxVar}.audioWorklet.addModule("data:application/javascript;base64,"+btoa(${srcVar}))}}})()`;
      content = content.slice(0, ws + mW.index) + repl + content.slice(ws + mW.index + full.length);
      mod = true;
    }
  }
  const gAnc = content.indexOf('return navigator.mediaDevices.getUserMedia({audio:');
  if (gAnc !== -1) {
    const gs = Math.max(0, gAnc - 220), ge = Math.min(content.length, gAnc + 80);
    const gWin = content.slice(gs, ge);
    const mG = /(async function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{var ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+,([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+;try\{)(let ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\(\3\);)if\(!\8\)return navigator\.mediaDevices\.getUserMedia\(\{audio:\2\}\);/.exec(gWin);
    if (mG) {
      const [full, hdr, aArg, , cArg, dVar, fVar, letG, gVar] = mG;
      const repl =
        `${hdr}try{window.Android?.cancelVoiceRecognition?.(window.__AG_NATIVE_BRIDGE_TOKEN__||"","")}catch(_){}${letG}if(!${gVar}){try{return ${fVar}(await ${dVar}(navigator.mediaDevices.getUserMedia({audio:${aArg}})))}catch(_e1){${fVar}();var _n1=_e1?.name;if(${cArg}?.()||_n1==="NotAllowedError"||_n1==="SecurityError")throw _e1;${fVar}(await ${dVar}(new Promise(_r=>{window.setTimeout(_r,150)})));if(${cArg}?.())throw _e1;try{return ${fVar}(await ${dVar}(navigator.mediaDevices.getUserMedia({audio:{echoCancellation:!0,noiseSuppression:!0}})))}catch(_e2){${fVar}();var _n2=_e2?.name;if(${cArg}?.()||_n2==="NotAllowedError"||_n2==="SecurityError")throw _e2;return navigator.mediaDevices.getUserMedia({audio:!0})}}}`;
      content = content.slice(0, gs + mG.index) + repl + content.slice(gs + mG.index + full.length);
      mod = true;
    }
  }
  return [content, mod];
}

function patchRemoteProjectsStartup(content) {
  if (content.includes('__agRemoteStartupPatch')) return [content, false];
  let mod = false;

  const ui = content.indexOf('.experiments[');
  if (ui !== -1) {
    const us = Math.max(0, ui - 80), ue = Math.min(content.length, ui + 80);
    const uw = content.slice(us, ue);
    const m = /(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{)return\(\2=\2\.experiments\[\3\]\)\?!\2\.disabled:!1\}/.exec(uw);
    if (m) {
      const [full, hdr, aVar, bVar] = m;
      const repl = `${hdr}/*__agRemoteStartupPatch*/var _x=${aVar}.experiments[${bVar}];return _x?!_x.disabled:(${bVar}==="enable-audio-transcription"||${bVar}==="enable-remote-ai"||${bVar}==="enable-github-decorator"||${bVar}==="enable-voice-relay")}`;
      content = content.slice(0, us + m.index) + repl + content.slice(us + m.index + full.length);
      mod = true;
    }
  }

  const af = content.indexOf('.experiments;return Object.keys(');
  if (af !== -1) {
    const as = Math.max(0, af - 80), ae = Math.min(content.length, af + 120);
    const aw = content.slice(as, ae);
    const m = /(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\)\{var ([A-Za-z0-9_$]+)=\2\.experiments;)return Object\.keys\(\3\)\.filter\(([A-Za-z0-9_$]+)=>!\3\[\4\]\?\.disabled\)\}/.exec(aw);
    if (m) {
      const [full, hdr, , bVar, cVar] = m;
      const repl = `${hdr}var _k=Object.keys(${bVar}).filter(${cVar}=>!${bVar}[${cVar}]?.disabled);for(var _f of["enable-audio-transcription","enable-remote-ai","enable-github-decorator","enable-voice-relay"])!${bVar}[_f]&&!_k.includes(_f)&&_k.push(_f);return _k}`;
      content = content.slice(0, as + m.index) + repl + content.slice(as + m.index + full.length);
      mod = true;
    }
  }

  const mr = content.indexOf('flagOverrideSync.retry()');
  if (mr !== -1) {
    const ms = Math.max(0, mr - 260), me = Math.min(content.length, mr + 200);
    const mw = content.slice(ms, me);
    const m = /(async function ([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\)\{[^}]{0,260}?if\(([A-Za-z0-9_$]+)!==void 0\)\{var [A-Za-z0-9_$]+=\3\.loaded;\3\.loaded=!0;\3\.flagOverrideSync\.retry\(\);[A-Za-z0-9_$]+&&[A-Za-z0-9_$]+\(\3\.experiments,\4\)\|\|\3\.stateProvider\.setState\(\4\))(\}(?:\}(?:finally\{[A-Za-z0-9_$]+\(\)\})?\})?)/.exec(mw);
    if (m) {
      const [full, hdr, xlaFn, aVar, fVar, tail] = m;
      const repl = `${hdr};Object.keys(${fVar}).length===0&&!${aVar}.__agMendelRetried&&(${aVar}.__agMendelRetried=!0,setTimeout(()=>{${xlaFn}(${aVar})},1500),setTimeout(()=>{${xlaFn}(${aVar})},3500))${tail}`;
      content = content.slice(0, ms + m.index) + repl + content.slice(ms + m.index + full.length);
      mod = true;
    }
  }

  const cs = content.indexOf('projectUpdatesStream({backend:2}');
  if (cs !== -1) {
    const cstart = Math.max(0, cs - 120), cend = Math.min(content.length, cs + 480);
    const cw = content.slice(cstart, cend);
    const m = /(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{)([A-Za-z0-9_$]+\(\{abort:\3,createStream:[A-Za-z0-9_$]+=>\2\.lsClient\.projectUpdatesStream\(\{backend:2\},\{signal:[A-Za-z0-9_$]+\}\),onMessage:[A-Za-z0-9_$]+=>\{[A-Za-z0-9_$]+\.update\.case==="projectList"\?\(\2\.cloudProjectIds=[A-Za-z0-9_$]+\.update\.value\.projectIds,([A-Za-z0-9_$]+)\(\2\)\):[A-Za-z0-9_$]+\.update\.case==="projectUpdatedId"&&[A-Za-z0-9_$]+\(\2,[A-Za-z0-9_$]+\.update\.value\)\},onError:[A-Za-z0-9_$]+=>\{console\.warn\("\[ProjectUpdates\] Cloud stream error:",[A-Za-z0-9_$]+\)\},onDisconnect:\(\)=>\{console\.warn\("\[ProjectUpdates\] Cloud disconnected"\)\}\}\))(\})/.exec(cw);
    if (m) {
      const [full, hdr, aVar, bVar, body, u7Fn, tail] = m;
      const repl = `${hdr}${body};(async()=>{for(var _i=0;_i<5&&!${bVar}.signal.aborted;_i++){try{var _r=await ${aVar}.lsClient.listProjects({backend:2},{signal:${bVar}.signal});if(${bVar}.signal.aborted)break;if(_r?.projectIds?.length>0){if(JSON.stringify(_r.projectIds)!==JSON.stringify(${aVar}.cloudProjectIds)){${aVar}.cloudProjectIds=_r.projectIds;${u7Fn}(${aVar})}break}}catch(_){}await new Promise(_w=>setTimeout(_w,1200))}})()${tail}`;
      content = content.slice(0, cstart + m.index) + repl + content.slice(cstart + m.index + full.length);
      mod = true;
    }
  }

  const gh = content.indexOf('("github/repo").then(');
  if (gh !== -1) {
    const gs = Math.max(0, gh - 40), ge = Math.min(content.length, gh + 180);
    const gw = content.slice(gs, ge);
    const m = /(([A-Za-z0-9_$]+)\("github\/repo"\)\.then\([A-Za-z0-9_$]+=>\{([A-Za-z0-9_$]+)\.current=!0;[^}]+\}\)\.catch\(\(\)=>\{)\3\.current=!0;/.exec(gw);
    if (m) {
      const [full, hdr, , refVar] = m;
      content = content.slice(0, gs + m.index) + `${hdr}${refVar}.current=!1;` + content.slice(gs + m.index + full.length);
      mod = true;
    }
  }
  return [content, mod];
}

function patchAgentStreamResync(content) {
  if (content.includes('__agStreamResyncPatch')) return [content, false];
  const anchor = content.indexOf('"[consumeAgentStateStream] streamAgentStateUpdates error:"');
  if (anchor === -1) return [content, false];
  const ws = Math.max(0, anchor - 2500), we = Math.min(content.length, anchor + 600);
  const win = content.slice(ws, we);

  const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const v235Re = new RegExp(
    '(async function [A-Za-z0-9_$]+\\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\\)\\{' +
    'var ([A-Za-z0-9_$]+)=e,([A-Za-z0-9_$]+)=e;try\\{let \\{initialStepsSlice:[^}]+\\}=[^,]+,([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\\(\\3\\),[^;]+;' +
    'for\\(;!\\5\\.signal\\.aborted;\\)\\{if\\([A-Za-z0-9_$]+\\)\\{[^}]+\\}let [A-Za-z0-9_$]+=[A-Za-z0-9_$]+\\(\\);[A-Za-z0-9_$]+\\?\\.\\([A-Za-z0-9_$]+\\);let ([A-Za-z0-9_$]+)=1E3;)' +
    '(try\\{let ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\\([^.]+\\.StreamAgentStateUpdatesRequestSchema,\\s*\\{[^}]+\\}\\)),([A-Za-z0-9_$]+)=\\2\\(\\12,\\{signal:\\5\\.signal\\}\\);var ([A-Za-z0-9_$]+)=!1;(for await\\(let [A-Za-z0-9_$]+ of \\7\\(\\13\\)\\)\\{\\8\\(\\);try\\{)' +
    '(.*?\\[consumeAgentStateStream\\] streamAgentStateUpdates error:.*?if\\(!\\14\\)break\\})' +
    '\\5\\.signal\\.aborted\\|\\|\\8\\(await \\7\\(([A-Za-z0-9_$]+)\\(\\10,\\5\\.signal\\)\\)\\);',
    's'
  );
  let m = v235Re.exec(win);
  if (m) {
    const [full, hdr, aArg, , , dArg, , gVar, hVar, aState, iVar, reqTry, jVar, lStreamVar, kFlag, forHdr, bodyToBreak, mdaFn] = m;
    const resetM = new RegExp(`${esc(kFlag)}=!0,([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)=0`).exec(bodyToBreak);
    const elseClause = resetM ? `else{${resetM[1]}=0;${resetM[2]}=0;${resetM[3]}=0}` : '';
    const catchRe = new RegExp(`(.*?\\})(catch\\(([A-Za-z0-9_$]+)\\)\\{${esc(hVar)}\\(\\);if\\(${esc(dArg)}\\.signal\\.aborted\\)break;${esc(kFlag)}=!0;)(.*)(if\\(!${esc(kFlag)}\\)break\\})$`, 's');
    const mc = catchRe.exec(bodyToBreak);
    if (mc) {
      const [, tryTail, catchHdr, , catchBody, catchTail] = mc;
      const setup =
        `/*__agStreamResyncPatch*/var _ac=new AbortController(),_rs=!1,_lm=Date.now(),_wh=typeof document!=="undefined"&&document.hidden,_oa=()=>{_ac.abort(${dArg}.signal.reason)},_tr=()=>{if(!_rs&&!${dArg}.signal.aborted){_rs=!0;_ac.abort("agy_stream_resync")}},_ov=()=>{if(typeof document!=="undefined"){if(document.visibilityState==="hidden")_wh=!0;else if(_wh){_wh=!1;_tr()}}},_oh=()=>{if(_wh||Date.now()-_lm>3E3)_wh=!1,_tr()};${dArg}.signal.addEventListener("abort",_oa,{once:!0});if(typeof document!=="undefined")document.addEventListener("visibilitychange",_ov);if(typeof window!=="undefined"){window.addEventListener("agy:host-resume",_oh);window.addEventListener("online",_tr)}var _wd=setInterval(()=>{if(!_rs&&!${dArg}.signal.aborted&&(${aState}.status===2||${aState}.executableStatus===2||${aState}.executorLoopStatus===2||${aState}.fullyIdle===!1)&&Date.now()-_lm>2E4)_tr()},5E3);try{`;
      const cleanup =
        `}finally{clearInterval(_wd);${dArg}.signal.removeEventListener("abort",_oa);if(typeof document!=="undefined")document.removeEventListener("visibilitychange",_ov);if(typeof window!=="undefined"){window.removeEventListener("agy:host-resume",_oh);window.removeEventListener("online",_tr)}}${dArg}.signal.aborted||${hVar}(await ${gVar}(${mdaFn}(_rs?50:${iVar},${dArg}.signal)));`;
      const repl = `${hdr}${setup}${reqTry},${lStreamVar}=${aArg}(${jVar},{signal:_ac.signal});var ${kFlag}=!1;${forHdr}_lm=Date.now();${tryTail}${catchHdr}if(!_rs){${catchBody}}${elseClause}${catchTail}${cleanup}`;
      const newWin = win.slice(0, m.index) + repl + win.slice(m.index + full.length);
      return [content.slice(0, ws) + newWin + content.slice(we), true];
    }
  }
  return [content, false];
}

function patchComposerPlusButton(content) {
  if (content.includes('__agComposerPlusPatch')) return [content, false];
  const anchor = content.indexOf('"aria-label":"Add context"');
  if (anchor === -1) return [content, false];
  const ws = Math.max(0, anchor - 300), we = Math.min(content.length, anchor + 600);
  let win = content.slice(ws, we);
  const re = /("aria-label":"Add context",\s*"data-tooltip-id":[^}]+?\},\s*[A-Za-z0-9_$]+\.createElement\([^}]+\}\)\)\),\s*[A-Za-z0-9_$]+\.createElement\([A-Za-z0-9_$]+,\{side:[^,]+,align:[^,]+,)(finalFocus:[A-Za-z0-9_$]+\?[A-Za-z0-9_$]+:void 0)(,className:)/;
  const m = re.exec(win);
  if (!m) return [content, false];
  win = win.slice(0, m.index) + `${m[1]}/*__agComposerPlusPatch*/finalFocus:!1${m[3]}` + win.slice(m.index + m[0].length);
  win = win.replace('"aria-label":"Add context"', '"type":"button","aria-label":"Add context"');
  return [content.slice(0, ws) + win + content.slice(we), true];
}

function patchDefaultProjectDir(content) {
  if (content.includes('__agDefaultProjectDirPatch')) return [content, false];
  let mod = false;

  const openRe = /(let ([A-Za-z0-9_$]+)=c\.showInteractiveFolderPicker,\s*([A-Za-z0-9_$]+)=c\.recordError,\s*)([A-Za-z0-9_$]+)=b\?[A-Za-z0-9_$]+\(b\):"\/",/;
  const mOpen = openRe.exec(content);
  if (mOpen) {
    const [full, prefix, , , kVar] = mOpen;
    const repl = `${prefix}/*__agDefaultProjectDirPatch*/${kVar}="/storage/emulated/0",`;
    content = content.slice(0, mOpen.index) + repl + content.slice(mOpen.index + full.length);
    mod = true;
  }

  const pickerRe = /(\(\{isOpen:a,initialPath:b,onSelectFolder:c,onClose:d,fetchDirectoryContents:f,statPath:g,createDirectory:h\}\)=>\{)var \[k,l\]=\(0,([A-Za-z0-9_$]+)\.useState\)\(b\),\[m,n\]=\(0,\2\.useState\)\(([A-Za-z0-9_$]+)\(b\)\),/;
  const mPick = pickerRe.exec(content);
  if (mPick) {
    const [full, hdr, reactId, fmtFn] = mPick;
    const repl =
      `${hdr}var _agInit=(!b||b==="/"||/^\\/data\\/(data|user\\/\\d+)\\//.test(b))?"/storage/emulated/0":b;` +
      `var [k,l]=(0,${reactId}.useState)(_agInit),[m,n]=(0,${reactId}.useState)(${fmtFn}(_agInit)),`;
    content = content.slice(0, mPick.index) + repl + content.slice(mPick.index + full.length);
    mod = true;
  }

  return [content, mod];
}

function patchMobileProjectSettings(content) {
  if (content.includes('__agMobileProjectSettingsPatch')) return [content, false];
  let mod = false;

  const tecRe = /(function [A-Za-z0-9_$]+\(a,b=!0\)\{)(if\([A-Za-z0-9_$]+\.includes\(a\)\)return ([A-Za-z0-9_$]+)\.createElement\([A-Za-z0-9_$]+,\{screen:a\}\);switch\(a\)\{case "Account":)/;
  const mTec = tecRe.exec(content);
  const ugcM = /function ([A-Za-z0-9_$]+)\(\)\{var a=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),b=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),c=[A-Za-z0-9_$]+\(\),d=[A-Za-z0-9_$]+\(\),\{logEvent:f\}=[A-Za-z0-9_$]+\(\),\[g,h\]=[A-Za-z0-9_$]+\("main"\)/.exec(content);
  if (mTec && ugcM) {
    const [full, tecHdr, tecBody, reactId] = mTec;
    const ugcFn = ugcM[1];
    const tecRepl = `${tecHdr}/*__agMobileProjectSettingsPatch*/if(typeof a==="string"&&a.startsWith("project:"))return ${reactId}.createElement(${ugcFn},null);${tecBody}`;
    content = content.slice(0, mTec.index) + tecRepl + content.slice(mTec.index + full.length);
    content = content.replace(
      'case "Provide Feedback":',
      `case "Project General":case "Project Folders":case "Project Agent":return ${reactId}.createElement(${ugcFn},null);case "Provide Feedback":`
    );
    mod = true;
  }

  const xecAnc = content.indexOf('isScreenVisible("Provide Feedback")');
  const xecWs = xecAnc !== -1 ? Math.max(0, xecAnc - 200) : 0;
  const xecWe = xecAnc !== -1 ? Math.min(content.length, xecAnc + 2400) : content.length;
  const xecWin = xecAnc !== -1 ? content.slice(xecWs, xecWe) : '';
  const xecHdrRe = /(var [A-Za-z0-9_$]+=\(\)=>\{var a=[A-Za-z0-9_$]+\(\),b=([A-Za-z0-9_$]+)\(\),c=([A-Za-z0-9_$]+)\(\)\.settings\.isScreenVisible\("Provide Feedback"\),\{sharedNavItems:d,globalScreens:f,workspaces:g,showWorkspacesSection:h\}=([A-Za-z0-9_$]+)\(\);c=\[\.\.\.d\.filter\(w=>w!=="Account"\),\.\.\.f,\.\.\.\(c\?\["Provide Feedback"\]:\[\]\)\];var k=([A-Za-z0-9_$]+)\(!0\),l=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),m=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),\[n,p\]=\(0,([A-Za-z0-9_$]+)\.useState\)\(void 0\),q=c\.includes\(l\)\|\|d\.includes\(l\);m===void 0&&n!==void 0\?p\(void 0\):m!==void 0&&m!==n&&q&&\(p\(m\),k\.path\[0\]!==l&&k\.replace\(\[l\]\)\);)l=k\.path\.length;q=l===0;var r=k\.path\[0\]\?\?k\.exiting\[0\],t=r\?\.startsWith\("workspace:"\),v=\s*\(\)=>\{m!==void 0&&b\(([A-Za-z0-9_$]+)\(void 0\)\);k\.pop\(\)\};/;
  const xecWsRe = /h&&([A-Za-z0-9_$]+)\.createElement\(\1\.Fragment,null,\1\.createElement\(([A-Za-z0-9_$]+),\{text:"Workspaces"\}\)/;
  const mXecHdr = xecWin ? xecHdrRe.exec(xecWin) : null;
  const mXecWs = xecWin ? xecWsRe.exec(xecWin) : null;
  const sgAnc = content.indexOf('a=>a.settingsScreen.selectedProjectId');
  const sgWin = sgAnc !== -1 ? content.slice(Math.max(0, sgAnc - 400), sgAnc + 120) : '';
  const sgM = /var ([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.setActiveScreen,[^;]+,([A-Za-z0-9_$]+)=\2\.navigateToProjectScreen,([A-Za-z0-9_$]+)=\2\.setContextProjectId,[^;]+,([A-Za-z0-9_$]+)=a=>a\.settingsScreen\.selectedProjectId,([A-Za-z0-9_$]+)=a=>a\.settingsScreen\.contextProjectId/.exec(sgWin);
  const poWin = ugcM ? content.slice(ugcM.index, ugcM.index + 600) : '';
  const poM = /([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\(\),\{owningSidecar:[^;]+?([A-Za-z0-9_$]+)\(\1\.projectsStateProvider\)/.exec(poWin);
  const uecAnc = content.indexOf('`settings-nav-item-${a}`');
  const uecWin = uecAnc !== -1 ? content.slice(Math.max(0, uecAnc - 140), uecAnc + 40) : '';
  const uecM = /function ([A-Za-z0-9_$]+)\(\{text:a,label:b,onClick:c\}\)\{return [A-Za-z0-9_$]+\.createElement\("button",\{type:"button","data-testid":`settings-nav-item-\$\{a\}`/.exec(uecWin);
  const lhcAnc = content.indexOf('"data-testid":"settings-sidebar"');
  const lhcWin = lhcAnc !== -1 ? content.slice(Math.max(0, lhcAnc - 1800), lhcAnc) : '';
  const lhcM = /p=([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\),q=([A-Za-z0-9_$]+)\(h\.projectsStateProvider\),r=([A-Za-z0-9_$]+)\(\)/.exec(lhcWin);
  const ehcAnc = content.indexOf('f.project.sidecar&&d.add(f.project.id)');
  const ehcWin = ehcAnc !== -1 ? content.slice(Math.max(0, ehcAnc - 220), ehcAnc + 60) : '';
  const ehcM = /function ([A-Za-z0-9_$]+)\(\)\{var a=[A-Za-z0-9_$]+\(\),b=[A-Za-z0-9_$]+\(a\.projectsStateProvider\)/.exec(ehcWin);
  if (mXecHdr && mXecWs && sgM && poM && uecM && lhcM && ehcM) {
    const [, xecP1, , lkFn, , , , , reactId, ogFn] = mXecHdr;
    const vecFn = mXecWs[2];
    const [, mgFn, , pgFn, gbbFn, sgSel, tgSel] = sgM;
    const poFn = poM[2];
    const elFn = poM[3];
    const uecFn = uecM[1];
    const [, blFn, apSel, , ghcFn] = lhcM;
    const ehcFn = ehcM[1];

    const projHook =
      `var _agCtxPid=${blFn}(${tgSel});` +
      `var _agSelPid=${blFn}(${sgSel});` +
      `var _agPid=_agCtxPid||_agSelPid;` +
      `var _agHideProjs=!!${lkFn}().get("settings")?.hideProjects;` +
      `var _agApIds=${blFn}(${apSel});` +
      `var _agProjRaw=${elFn}(${poFn}().projectsStateProvider);` +
      `var _agArchived=${ghcFn}();` +
      `var _agSidecars=${ehcFn}();` +
      `var [_agShowAll,_agSetShowAll]=(0,${reactId}.useState)(!1);` +
      `var _agProjMap=(0,${reactId}.useMemo)(function(){var _m=new Map();for(var _i=0,_arr=_agProjRaw||[];_i<_arr.length;_i++){var _it=_arr[_i];if(_it&&_it.project&&_it.project.id)_m.set(_it.project.id,_it.project)}return _m},[_agProjRaw]);` +
      `var _agProjs=(0,${reactId}.useMemo)(function(){var _ids=_agApIds||[],_out=[];for(var _i=0;_i<_ids.length;_i++){var _id=_ids[_i];if(!_id||_id==="outside-of-project")continue;if(_agArchived&&_agArchived.has(_id))continue;if(_id!==_agPid&&_agSidecars&&_agSidecars.has(_id))continue;var _pr=_agProjMap.get(_id);if(_pr&&(_pr.isWorkspaceOnly||_pr.archived||(_id!==_agPid&&_pr.sidecar)))continue;_out.push({id:_id,name:(_pr&&_pr.name)||_id})}return _out},[_agApIds,_agArchived,_agSidecars,_agProjMap,_agPid]);` +
      `var _agVisProjs=_agShowAll||_agProjs.length<=3?_agProjs:_agProjs.slice(0,3);` +
      `var _agIsProjScreen=l==="Project General"||l==="Project Folders"||l==="Project Agent";` +
      `(0,${reactId}.useEffect)(function(){if(_agPid&&_agIsProjScreen){var _pk="project:"+_agPid;if(k.path[0]!==_pk)k.replace([_pk])}},[_agPid,_agIsProjScreen]);`;
    const vNew =
      `l=k.path.length;q=l===0;var r=k.path[0]??k.exiting[0],t=r?.startsWith("workspace:"),` +
      `v=()=>{m!==void 0&&b(${ogFn}(void 0));if(r&&r.startsWith("project:"))b(${mgFn}("General"));k.pop()};`;
    const projSection =
      `!_agHideProjs&&_agProjs.length>0&&${reactId}.createElement(${reactId}.Fragment,null,` +
      `${reactId}.createElement(${vecFn},{text:"Projects"}),` +
      `_agVisProjs.map(function(x){var pid=x.id,pname=x.name;` +
      `return ${reactId}.createElement(${uecFn},{key:pid,text:"project-"+pid,label:pname,` +
      `onClick:function(){b(${gbbFn}(pid));b(${pgFn}({projectId:pid}));k.push("project:"+pid)}})}),` +
      `_agProjs.length>3&&${reactId}.createElement("button",{type:"button",` +
      `className:"mx-1 px-3 py-2 text-sm font-medium text-muted-foreground hover:text-foreground border-none bg-transparent text-left cursor-pointer outline-none select-none",` +
      `onClick:function(){_agSetShowAll(function(s){return !s})}},_agShowAll?"Show Less":"Show All ("+_agProjs.length+")")),`;
    const newWin =
      xecWin.slice(0, mXecHdr.index) +
      xecP1 + projHook + vNew +
      xecWin.slice(mXecHdr.index + mXecHdr[0].length, mXecWs.index) +
      projSection + xecWin.slice(mXecWs.index);
    content = content.slice(0, xecWs) + newWin + content.slice(xecWe);
    mod = true;
  }

  return [content, mod];
}

function patchRemoteAvatarSpacer(content) {
  if (content.includes('__agRemoteAvatarSpacerPatch')) return [content, false];
  const target = 'extensibility:{feature:null},avatarSpacer:{feature:!0},browserSubagentGlicHost:';
  const repl = 'extensibility:{feature:null},/*__agRemoteAvatarSpacerPatch*/avatarSpacer:{feature:!1},browserSubagentGlicHost:';
  if (!content.includes(target)) {
    console.error('[web-patch] WARNING: Remote Control avatarSpacer pattern did not match in main.js');
    return [content, false];
  }
  console.log('[web-patch] Successfully patched Remote Control avatarSpacer (__agRemoteAvatarSpacerPatch)');
  return [content.replace(target, repl), true];
}

function patchGoogleAccountsHooks(content) {
  if (content.includes('__agGoogleAccountsPatch')) return [content, false];
  let mod = false;

  const usTarget = 'var {userStatus:m}=l(await k(a.getUserStatus()));if(!f()){if(m){';
  const usRepl =
    usTarget +
    '/*__agGoogleAccountsPatch*/' +
    'try{window.__agGoogleAccounts?.patchUserStatus?.(m)}catch(_){}' +
    'var _agRefreshUs=()=>{try{return $ic({agentService:a,store:b,geminiModelsOnly:c,onTelemetrySettingChanged:d,isDisposed:()=>!1,onStatusUnavailable:g,ifFetchFails:"keepStatus"})}catch(_){}};' +
    'var _agHelpers={resetCaches:()=>{try{b.dispatch(MF.util.resetApiState());b.dispatch($D.util.resetApiState())}catch(_){}}};' +
    'try{window.__agGoogleAccounts?.onUserStatus?.(m,b,a,_agRefreshUs,_agHelpers)}catch(_){}';
  if (content.includes(usTarget)) {
    content = content.replace(usTarget, usRepl);
    mod = true;
  }

  const h9aTarget = 'let {response:g}=f(await d(a(c)));return{groups:g?.groups??[],description:g?.description,isInitialized:!0}';
  const h9aRepl = 'let {response:g}=f(await d(a(c)));try{window.__agGoogleAccounts?.onQuotaSummary?.(g)}catch(_){}return{groups:g?.groups??[],description:g?.description,isInitialized:!0}';
  if (content.includes(h9aTarget)) {
    content = content.replace(h9aTarget, h9aRepl);
    mod = true;
  }

  if (mod && content.includes('__agGoogleAccountsPatch')) {
    console.log('[web-patch] Successfully patched Google Accounts quota hooks (__agGoogleAccountsPatch)');
  } else {
    console.error('[web-patch] WARNING: Google Accounts quota hooks did not match in main.js');
  }
  return [content, mod];
}

function patchHybridModels(content) {
  if (content.includes('__agHybridModelsPatch')) return [content, false];
  let mod = false;

  const cmdTarget =
    'var cmd=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l}=aX(),' +
    '{scrollRef:m,overflow:n,onScroll:p}=JL(),q=k?.isBestOfNEnabled??!1,r=a!==void 0&&!q,{available:t,locked:v}=F.useMemo(()=>r?$ld(b):{available:b,locked:[]},[r,b]);' +
    'if(l)return F.createElement(Vld,{refreshModels:c});var w=b.some(x=>x.options.length>0);' +
    'a=F.createElement(F.Fragment,null,F.createElement("div",{"data-testid":"model-selector-header",\n' +
    'className:"text-sm px-2 pb-1 text-muted-foreground font-medium"},q?"Best of N Models":"Model"),' +
    'w?t.map(x=>x.options.length>0&&F.createElement(Zld,{key:x.groupName,group:x})):' +
    'F.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},F.createElement("span",{className:"text-sm opacity-50"},"No models available"),F.createElement(Uld,{refreshModels:c})),';
  const cmdRepl =
    'var cmd=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l}=aX(),' +
    '{scrollRef:m,overflow:n,onScroll:p}=JL(),q=k?.isBestOfNEnabled??!1,r=a!==void 0&&!q,{available:t,locked:v}=F.useMemo(()=>r?$ld(b):{available:b,locked:[]},[r,b]);' +
    'if(l)return F.createElement(Vld,{refreshModels:c});' +
    '/*__agHybridModelsPatch*/' +
    'var _isByok=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||(typeof o.value==="number"&&o.value>=2500&&o.value<=2650)));' +
    'var _gGroups=[],_byokOpts=[];' +
    't.forEach(x=>{var _go=[];(x.options||[]).forEach(o=>{if(_isByok(o)){_byokOpts.push(o)}else{_go.push(o)}});if(_go.length>0)_gGroups.push({...x,options:_go})});' +
    'var w=_gGroups.length>0||_byokOpts.length>0;' +
    'a=F.createElement(F.Fragment,null,' +
    'F.createElement("div",{"data-testid":"model-selector-header",className:"text-sm px-2 pb-1 text-muted-foreground font-medium"},q?"Best of N Models":(_byokOpts.length>0?"Google Account":"Model")),' +
    'w?(_gGroups.length>0?_gGroups.map(x=>F.createElement(Zld,{key:x.groupName,group:x})):null):' +
    'F.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},F.createElement("span",{className:"text-sm opacity-50"},"No models available"),F.createElement(Uld,{refreshModels:c})),' +
    '!q&&(_byokOpts.length>0||window.__agAiModels)&&F.createElement(F.Fragment,null,' +
    'F.createElement(BQ,{className:"shrink-0 !mx-0"}),' +
    'F.createElement("div",{className:"flex items-center justify-between px-2 pt-1 pb-0.5 text-xs font-medium text-muted-foreground"},' +
    'F.createElement("span",null,"Custom API Key"),' +
    'F.createElement("button",{type:"button",className:"text-xs text-primary hover:underline cursor-pointer bg-transparent border-0 p-0",onClick:ev=>{ev.stopPropagation();window.__agOpenAiModelsModal?.()}},"Manage")),' +
    '_byokOpts.length>0?F.createElement(Zld,{key:"agy-byok-section",group:{groupName:"Custom API Key",options:_byokOpts}}):' +
    'F.createElement(xQ,{onClick:()=>{window.__agOpenAiModelsModal?.()}},F.createElement("span",{className:"text-xs text-muted-foreground"},"+ Configure API Key models..."))),';
  if (content.includes(cmdTarget)) {
    content = content.replace(cmdTarget, cmdRepl);
    mod = true;
  }

  if (mod && content.includes('__agHybridModelsPatch')) {
    console.log('[web-patch] Successfully patched Hybrid Custom API Key section (__agHybridModelsPatch)');
  } else {
    console.error('[web-patch] WARNING: Hybrid Custom API Key pattern did not match in main.js');
  }
  return [content, mod];
}

function patchDesktopPortraitUx(content) {
  if (content.includes('__agDesktopPortraitPatch')) {
    console.log('[web-patch] Desktop portrait UX patch already present in main.js');
    return [content, false];
  }

  let mod = false;

  const sbTarget =
    'sidebarComponent:{feature:{layout:"SIDEBAR",defaultCollapsed:!1,peekOnHover:!1,showWslLabel:!1},' +
    'applyFirst:[{runtimeGating:{host:[nj.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}}],';
  const sbRepl =
    'sidebarComponent:{feature:{layout:"SIDEBAR",defaultCollapsed:!1,peekOnHover:!1,showWslLabel:!1},' +
    'applyFirst:[{runtimeGating:{host:[nj.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}},' +
    '{runtimeGating:{host:[nj.Web.Desktop]},feature:{/*__agDesktopPortraitPatch*/layout:"RESPONSIVE",hideSidebar:!1,' +
    'defaultCollapsed:typeof window!=="undefined"&&window.innerWidth<768}}],';
  if (content.includes(sbTarget)) {
    content = content.replace(sbTarget, sbRepl);
    mod = true;
  }

  const auxTarget =
    'auxPaneComponent:{feature:{location:"sidebar",redesignEnabled:!0,bottomTerminalPanelEnabled:!1,\n' +
    'overviewPanelMode:"full"},applyAll:[{runtimeGating:{host:[nj.Extension]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},';
  const auxRepl =
    'auxPaneComponent:{feature:{location:"sidebar",redesignEnabled:!0,bottomTerminalPanelEnabled:!1,\n' +
    'overviewPanelMode:"full"},applyAll:[{runtimeGating:{host:[nj.Extension]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},' +
    '{runtimeGating:{host:[nj.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},';
  if (content.includes(auxTarget)) {
    content = content.replace(auxTarget, auxRepl);
    mod = true;
  }

  const touchTarget = 'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:bde},feature:{enabled:!0}}]}';
  const touchRepl =
    'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:bde},feature:{enabled:!0}},' +
    '{runtimeGating:{host:[nj.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}]}';
  if (content.includes(touchTarget)) {
    content = content.replace(touchTarget, touchRepl);
    mod = true;
  }

  const ticTarget = 'n=Il(AG);g=g.get("settingsNavigation")?.modalFullScreen===!0;';
  const ticRepl = 'n=Il(AG);var _agNarrow=uPb()<1;g=g.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow;';
  if (content.includes(ticTarget)) {
    content = content.replace(ticTarget, ticRepl);
    mod = true;
  }

  const yicTarget = 'h=f.get("settingsNavigation")?.modalFullScreen===!0;';
  const yicRepl = '_agNarrow=uPb()<1,h=f.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow;';
  if (content.includes(yicTarget)) {
    content = content.replace(yicTarget, yicRepl);
    mod = true;
  }

  const uqTarget = 'function uQ({children:a,open:b,onOpenChange:c,handle:d,ownsHighlight:f=!1,onHighlightExit:g,searchQuery:h,onSearchQueryChange:k}){var l=ZP(),';
  const uqRepl = 'function uQ({children:a,open:b,onOpenChange:c,handle:d,ownsHighlight:f=!1,onHighlightExit:g,searchQuery:h,onSearchQueryChange:k}){var _agNarrowMenu=uPb()<2,l=ZP()||(_agNarrowMenu&&rO()),';
  if (content.includes(uqTarget)) {
    content = content.replace(uqTarget, uqRepl);
    mod = true;
  }

  const vqTarget = 'function vQ({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(sQ),k=ZP();';
  const vqRepl = 'function vQ({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(sQ),_agNarrowMenu=uPb()<2,k=ZP()||(_agNarrowMenu&&rO());';
  if (content.includes(vqTarget)) {
    content = content.replace(vqTarget, vqRepl);
    mod = true;
  }

  const mmdTarget = 'var mmd=({footerExtra:a})=>{var b=ZP(),';
  const mmdRepl = 'var mmd=({footerExtra:a})=>{var _agNarrowMenu=uPb()<2,b=ZP()||(_agNarrowMenu&&rO()),';
  if (content.includes(mmdTarget)) {
    content = content.replace(mmdTarget, mmdRepl);
    mod = true;
  }

  const smdTarget = 'isModelListLoading:t,finalFocus:D?E:void 0,footerExtra:h,';
  const smdRepl = 'isModelListLoading:t,/*__agComposerMenusPatch*/finalFocus:!1,footerExtra:h,';
  if (content.includes(smdTarget)) {
    content = content.replace(smdTarget, smdRepl);
    mod = true;
  }

  const gkdTarget = 'F.createElement(wQ,{side:b,align:"end",offset:6,"data-testid":"permissions-menu",';
  const gkdRepl = 'F.createElement(wQ,{side:b,align:"end",offset:6,finalFocus:!1,"data-testid":"permissions-menu",';
  if (content.includes(gkdTarget)) {
    content = content.replace(gkdTarget, gkdRepl);
    mod = true;
  }

  if (mod && content.includes('__agDesktopPortraitPatch') && content.includes('__agComposerMenusPatch')) {
    console.log('[web-patch] Successfully patched Desktop portrait UX (__agDesktopPortraitPatch)');
  } else {
    console.error('[web-patch] WARNING: Desktop portrait UX patterns did not match in main.js');
  }
  return [content, mod];
}

function patchCustomizationsStoreBridge(content) {
  if (content.includes('__agCustomizationsStorePatch')) {
    console.log('[web-patch] Customizations store bridge already present in main.js');
    return [content, false];
  }

  const vucTarget = 'var [n]=(0,F.useState)(()=>new Ruc(()=>m.current)),p=(0,F.useRef)(!1),[q,r]=(0,F.useState)(!1),t=g&&!!c&&!q;';
  const vucRepl =
    'var [n]=(0,F.useState)(()=>new Ruc(()=>m.current)),p=(0,F.useRef)(!1),[q,r]=(0,F.useState)(!1),t=g&&!!c&&!q;' +
    'var _agRouter=$l();(0,F.useEffect)(()=>{var _api={/*__agCustomizationsStorePatch*/' +
    'getState:()=>n.state.getState(),' +
    'subscribe:fn=>{if(typeof fn!=="function")return()=>{};var d=n.state.onDidChange(fn);return()=>{try{d&&d.dispose&&d.dispose()}catch(_){}}},' +
    'refresh:async()=>{try{m.current?.onMutationSuccess?.()}catch(_){}try{await n.refresh()}catch(_){}try{await n.refreshSkills()}catch(_){}},' +
    'togglePlugin:(pl,en)=>n.togglePlugin(pl,en),' +
    'uninstallPlugin:id=>n.uninstallPlugin(id),' +
    'uninstallSkill:id=>n.uninstallSkill(id),' +
    'getPluginId:pl=>{try{return GX(pl)}catch(_){return pl?.name||""}},' +
    'getSkillId:sk=>{try{return I_(sk)}catch(_){return""}},' +
    'navigateToInstalled:()=>{try{_agRouter?.navigate?.({to:"/customizations/installed"});return!0}catch(_){return!1}},' +
    'navigateToPlugin:id=>{try{if(!id)return!1;_agRouter?.navigate?.({to:"/customizations/plugins/$pluginId",params:{pluginId:String(id)}});return!0}catch(_){return!1}}};' +
    'window.__agCustomizationsStore=_api;try{window.dispatchEvent(new CustomEvent("agy:customizations-store-ready"))}catch(_){}' +
    'return()=>{if(window.__agCustomizationsStore===_api)delete window.__agCustomizationsStore}},[n,_agRouter]);';

  if (!content.includes(vucTarget)) {
    console.error('[web-patch] WARNING: Customizations store bridge pattern did not match in main.js');
    return [content, false];
  }

  content = content.replace(vucTarget, vucRepl);
  console.log('[web-patch] Successfully patched Customizations store bridge (__agCustomizationsStorePatch)');
  return [content, true];
}

function patchExternalFileOpen(content) {
  if (content.includes('__agOpenExternalFilePatch') && content.includes('__agOpenLargeFilePatch')) {
    console.log('[web-patch] External file open patch already present in main.js');
    return [content, false];
  }

  let mod = false;

  if (!content.includes('__agOpenExternalFilePatch')) {
    const target =
      'var XXc=({message:a,url:b,onDownload:c,fileUri:d,testId:f})=>{' +
      'd=d?.split("/").pop()??"file";' +
      'return F.createElement("div",{"data-testid":f,className:"flex h-full w-full flex-col items-center justify-center gap-2 opacity-80"},' +
      'F.createElement("span",null,a),' +
      'c?F.createElement(WXc,{onDownload:c,fileName:d}):' +
      'b?F.createElement("a",{href:b,download:d,className:"underline",target:"_blank",rel:"noreferrer",onClick:()=>{}},"Download ",d):' +
      'F.createElement("span",null,d))};';
    const repl =
      'var XXc=({message:a,url:b,onDownload:c,fileUri:d,testId:f})=>{' +
      '/*__agOpenExternalFilePatch*/' +
      'var _raw=d;d=d?.split("/").pop()??"file";try{d=decodeURIComponent(d)}catch(_){}' +
      'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _raw==="string"&&(_raw.startsWith("file://")||_raw.startsWith("/")),' +
      '_isApk=/\\.apk$/i.test(d);' +
      'return F.createElement("div",{"data-testid":f,className:"flex h-full w-full flex-col items-center justify-center gap-2"},' +
      'F.createElement("span",{className:"opacity-80"},a),' +
      '_canOpen?F.createElement("button",{type:"button",className:"px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_raw)}},_isApk?"Install "+d:"Open "+d+" with App"):null,' +
      'c?F.createElement(WXc,{onDownload:c,fileName:d}):' +
      'b?F.createElement("a",{href:b,download:d,className:"underline opacity-80",target:"_blank",rel:"noreferrer",onClick:()=>{}},"Download ",d):' +
      'F.createElement("span",{className:"opacity-80"},d))};';
    if (content.includes(target)) {
      content = content.replace(target, repl);
      mod = true;
    } else {
      console.error('[web-patch] WARNING: External file open pattern (XXc) did not match in main.js');
    }
  }

  if (!content.includes('__agOpenLargeFilePatch')) {
    const c1Target = 'F.createElement(Z9c,\n{fileContents:q,customNotFoundView:d,onReveal:W?.reveal,revealLabel:W?.label,onResumeVm:()=>{z()},resumingVm:x})';
    const c1Repl = 'F.createElement(Z9c,\n{fileContents:q,fileUri:a,customNotFoundView:d,onReveal:W?.reveal,revealLabel:W?.label,onResumeVm:()=>{z()},resumingVm:x})';
    const c2Target = 'F.createElement(Z9c,{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},onReveal:d,revealLabel:f,onResumeVm:p,resumingVm:l})';
    const c2Repl = 'F.createElement(Z9c,{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},fileUri:a,onReveal:d,revealLabel:f,onResumeVm:p,resumingVm:l})';
    const zSigTarget = 'var Z9c=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1})=>{';
    const zSigRepl =
      'var Z9c=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1,fileUri:_u})=>{' +
      '/*__agOpenLargeFilePatch*/' +
      'var _fn=_u?.split("/").pop()??"file";try{_fn=decodeURIComponent(_fn)}catch(_){}' +
      'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _u==="string"&&(_u.startsWith("file://")||_u.startsWith("/")),' +
      '_isApk=/\\.apk$/i.test(_fn);';
    const zBodyTarget = 'a.type==="error"&&a.error&&F.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},\na.error),c&&F.createElement(fL,{variant:"secondary",size:"sm",icon:F.createElement(X9c,{size:16}),onClick:c,className:"mt-4"},d)';
    const zBodyRepl =
      'a.type==="error"&&a.error&&F.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},\na.error),' +
      '_canOpen&&F.createElement("button",{type:"button",className:"mt-4 px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_u)}},_isApk?"Install "+_fn:"Open "+_fn+" with App"),' +
      'c&&F.createElement(fL,{variant:"secondary",size:"sm",icon:F.createElement(X9c,{size:16}),onClick:c,className:"mt-4"},d)';
    if (content.includes(zSigTarget) && content.includes(zBodyTarget)) {
      content = content.replace(zSigTarget, zSigRepl).replace(zBodyTarget, zBodyRepl);
      if (content.includes(c1Target)) content = content.replace(c1Target, c1Repl);
      if (content.includes(c2Target)) content = content.replace(c2Target, c2Repl);
      mod = true;
    } else {
      console.error('[web-patch] WARNING: Large file open pattern (Z9c) did not match in main.js');
    }
  }

  if (mod) {
    console.log('[web-patch] Successfully patched External/Large file open (__agOpenExternalFilePatch / __agOpenLargeFilePatch)');
  }
  return [content, mod];
}

function patchTerminalNotFound(content) {
  if (content.includes('__agTerminalNotFoundPatch')) {
    console.log('[web-patch] Terminal NOT_FOUND guard already present in main.js');
    return [content, false];
  }

  const target =
    'if(vwc(h)===9){a.onDataEmitter.fire("\\r\\n\\u001b[33mThis chat\'s environment is paused. Open a new terminal to resume it.\\u001b[0m\\r\\n");\n' +
    'a.vmStopped=!0;a.onVmStoppedEmitter.fire();a.dispose();break}';
  const repl =
    target +
    'if(vwc(h)===5&&f>=1){/*__agTerminalNotFoundPatch*/a.onDataEmitter.fire("\\r\\n\\u001b[33mTerminal session ended. Open a new terminal tab.\\u001b[0m\\r\\n");a.dispose();break}';

  if (!content.includes(target)) {
    console.error('[web-patch] WARNING: Terminal NOT_FOUND pattern did not match in main.js');
    return [content, false];
  }

  content = content.replace(target, repl);
  console.log('[web-patch] Successfully patched Terminal NOT_FOUND guard (__agTerminalNotFoundPatch)');
  return [content, true];
}

function patchMain(filePath) {
  let content = fs.readFileSync(filePath, 'utf8');
  let changed = false;
  for (const fn of [
    patchAppearance,
    patchVoiceInput,
    patchOnboardingLayout,
    patchMcpPluginsFallback,
    patchVoiceModeWorklet,
    patchRemoteProjectsStartup,
    patchAgentStreamResync,
    patchComposerPlusButton,
    patchDefaultProjectDir,
    patchMobileProjectSettings,
    patchRemoteAvatarSpacer,
    patchGoogleAccountsHooks,
    patchDesktopPortraitUx,
    patchCustomizationsStoreBridge,
    patchExternalFileOpen,
    patchTerminalNotFound,
    patchHybridModels,
  ]) {
    const [next, mod] = fn(content);
    content = next;
    if (mod) changed = true;
  }
  if (changed) fs.writeFileSync(filePath, content, 'utf8');

  const ok =
    content.includes('Desktop Mode') &&
    !content.includes('AI Models & API Keys') &&
    !content.includes('Skills & Plugins Catalogue') &&
    content.includes('__agVoiceBridge') &&
    content.includes('__agMcpPluginsFallback') &&
    content.includes('__agVoiceMicWorkletPatch') &&
    content.includes('__agRemoteStartupPatch') &&
    content.includes('__agStreamResyncPatch') &&
    content.includes('__agComposerPlusPatch') &&
    content.includes('__agDefaultProjectDirPatch') &&
    content.includes('__agMobileProjectSettingsPatch') &&
    content.includes('__agRemoteAvatarSpacerPatch') &&
    content.includes('__agGoogleAccountsPatch') &&
    content.includes('__agDesktopPortraitPatch') &&
    content.includes('__agComposerMenusPatch') &&
    content.includes('__agCustomizationsStorePatch') &&
    content.includes('__agOpenExternalFilePatch') &&
    content.includes('__agOpenLargeFilePatch') &&
    content.includes('__agTerminalNotFoundPatch') &&
    content.includes('__agHybridModelsPatch') &&
    content.includes('_agPid=') &&
    !content.includes('__agDragFoldersPatch') &&
    content.includes('moveConversationToProject:{feature:{enabled:!1}');
  if (!ok) {
    throw new Error('Verification failed: missing expected markers or unwanted entries in patched main.js');
  }
  console.log('[web-patch] Successfully patched main.js via node');
}

const target = process.argv[2] || path.join(__dirname, 'main.js');
patchMain(target);
