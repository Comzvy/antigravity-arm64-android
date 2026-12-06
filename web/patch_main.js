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
    const hookReV233 = /([A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==3;(?:var\s+)?[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==2;)(?=return\s+[A-Za-z0-9_$]+\.createElement\([^,]+,null,\s*[A-Za-z0-9_$]+\.createElement\([^,]+,\{title:"Appearance")/;
    const hookReV211 = /(var\s+[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==3,\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==2,\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+=>\s*[A-Za-z0-9_$]+=>\{[^}]{0,400}\};)/;
    hm = hookReV233.exec(win) || hookReV211.exec(win);
    tm = /([A-Za-z0-9_$]+)\.createElement\(([A-Za-z0-9_$]+),\{label:"Theme",.*?onSelect:[A-Za-z0-9_$]+\}\)/.exec(win);
    if (tm) reactId = tm[1];
  }
  if (!hm || !tm) {
    console.error(`[web-patch] appearance patterns not matched: hook=${Boolean(hm)}, theme=${Boolean(tm)}`);
    return [content, false];
  }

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
  content = (content.slice(0, hookAbsStart) + injHook + content.slice(hookAbsEnd)).replace(origTheme, () => injTheme);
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
  const micRepl = 'var h=g(await f(navigator.mediaDevices.enumerateDevices())).some(k=>k.kind==="audioinput");b(h||!!window.__agVoiceBridge?.hasMicrophone?.())}else b(!!window.__agVoiceBridge?.hasMicrophone?.())';
  if (content.includes(micOrig)) {
    content = content.replace(micOrig, () => micRepl);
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
    (_, fnHdr, fnBody) => {
      mod = true;
      return `${fnHdr}if(b&&typeof b==="object"&&b.createAudioContext&&window.__agVoiceBridge?.shouldUseNativeMic?.())return{ctx:null,stream:null,sampleRate:16E3,setDevice:()=>Promise.resolve(),reconnect:()=>Promise.resolve(),stop:()=>Promise.resolve()};${fnBody}`;
    }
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
  ];
  for (const [o, n] of pairs) {
    if (content.includes(o)) {
      content = content.replaceAll(o, () => n);
      mod = true;
    }
  }
  content = content.replace(
    /enableTerminalSandbox:!0,cascadeAutoExecutionPolicy:([A-Za-z0-9_$]+)\.CascadeCommandsAutoExecution\.(?:PROCEED_IN_SANDBOX|AUTO)/g,
    (_, ns) => {
      mod = true;
      return `enableTerminalSandbox:!1,cascadeAutoExecutionPolicy:${ns}.CascadeCommandsAutoExecution.EAGER`;
    }
  );
  content = content.replace(
    /sandboxMode:!0,(\s*)autoExecutionPolicy:([A-Za-z0-9_$]+)\.CascadeCommandsAutoExecution\.(?:PROCEED_IN_SANDBOX|AUTO)/g,
    (_, ws, ns) => {
      mod = true;
      return `sandboxMode:!1,${ws}autoExecutionPolicy:${ns}.CascadeCommandsAutoExecution.EAGER`;
    }
  );
  return [content, mod];
}

function patchMcpPluginsFallback(content) {
  if (content.includes('__agMcpPluginsFallback')) return [content, false];
  let mod = false;
  content = content.replace(
    /getAvailableCascadePlugins:async\s+([A-Za-z0-9_$]+)=>([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)=>\3\.getAvailableCascadePlugins\(([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+),\1\)\)\),\s*getBuildWithGooglePlugins:async\(\)=>\2\(([A-Za-z0-9_$]+)=>\6\.getBuildWithGooglePlugins\(\4\(([A-Za-z0-9_$]+),\s*\{\}\)\)\),\s*downloadBuildWithGooglePlugin:async\s+([A-Za-z0-9_$]+)=>\2\(async\s+([A-Za-z0-9_$]+)=>\s*\{var\s+([A-Za-z0-9_$]+)=\4\(([A-Za-z0-9_$]+)\);\10\.pluginId=\8\.uid;return\s+\9\.downloadBuildWithGooglePlugin\(\10\)\}\),\s*deletePlugin:async\s+([A-Za-z0-9_$]+)=>\2\(async\s+([A-Za-z0-9_$]+)=>\s*\{var\s+([A-Za-z0-9_$]+)=\4\(([A-Za-z0-9_$]+)\);\s*\14\.pluginId=\12\.pluginId;return\s+\13\.deletePlugin\(\14\)\}\)/,
    (_, u1, fn, v1, cfn, tAvail, u2, tBwg, u3, v3, w3, tDl, u4, v4, w4, tDel) => {
      mod = true;
      return (
        `getAvailableCascadePlugins:async ${u1}=>{try{var r=await ${fn}(${v1}=>${v1}.getAvailableCascadePlugins(${cfn}(${tAvail},${u1})));if(r&&r.plugins&&r.plugins.length>0)return r}catch(_){}return window.__agMcpPluginsFallback?window.__agMcpPluginsFallback.getAvailableCascadePlugins(${u1}):{plugins:[]}},` +
        `getBuildWithGooglePlugins:async()=>{try{var r=await ${fn}(${u2}=>${u2}.getBuildWithGooglePlugins(${cfn}(${tBwg},{})));if(r&&r.plugins&&r.plugins.length>0)return r}catch(_){}return window.__agMcpPluginsFallback?window.__agMcpPluginsFallback.getBuildWithGooglePlugins():{plugins:[]}},` +
        `downloadBuildWithGooglePlugin:async ${u3}=>{try{return await ${fn}(async ${v3}=>{var ${w3}=${cfn}(${tDl});${w3}.pluginId=${u3}.uid;return ${v3}.downloadBuildWithGooglePlugin(${w3})})}catch(e){if(window.__agMcpPluginsFallback)return window.__agMcpPluginsFallback.installPluginLocally(${u3}.uid);throw e}},` +
        `deletePlugin:async ${u4}=>{try{return await ${fn}(async ${v4}=>{var ${w4}=${cfn}(${tDel});${w4}.pluginId=${u4}.pluginId;return ${v4}.deletePlugin(${w4})})}catch(e){if(window.__agMcpPluginsFallback)return window.__agMcpPluginsFallback.removePluginLocally(${u4}.pluginId);throw e}}`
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

  const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, (ch) => '\\' + ch);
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

  // v2.34.0 fallback (kda) matching patch_main.py
  const kdaRe = new RegExp(
    '(async function [A-Za-z0-9_$]+\\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\\)\\{' +
    'var ([A-Za-z0-9_$]+)=e,([A-Za-z0-9_$]+)=e;try\\{let \\{initialStepsSlice:[^}]+\\}=[^,]+,([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\\(\\3\\),[A-Za-z0-9_$]+=[A-Za-z0-9_$]+,[A-Za-z0-9_$]+=0;' +
    'for\\(;!\\5\\.signal\\.aborted;\\)\\{if\\([A-Za-z0-9_$]+\\)\\{[^}]+\\}let [A-Za-z0-9_$]+=[A-Za-z0-9_$]+\\(\\);[A-Za-z0-9_$]+\\?\\.\\([A-Za-z0-9_$]+\\);)' +
    '(try\\{let ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\\([^.]+\\.StreamAgentStateUpdatesRequestSchema,\\{[^}]+\\}\\)),([A-Za-z0-9_$]+)=\\2\\(\\11,\\{signal:\\5\\.signal\\}\\);(for await\\(let [A-Za-z0-9_$]+ of \\7\\(\\12\\)\\)\\{\\8\\(\\);try\\{)' +
    '(.*?\\[consumeAgentStateStream\\] streamAgentStateUpdates error:.*?if\\(!([A-Za-z0-9_$]+)\\)break\\})' +
    '\\5\\.signal\\.aborted\\|\\|\\8\\(await \\7\\(new Promise\\(([A-Za-z0-9_$]+)=>setTimeout\\(\\16,1E3\\)\\)\\)\\);',
    's'
  );
  m = kdaRe.exec(win);
  if (!m) {
    console.error('[web-patch] WARNING: consumeAgentStateStream pattern did not match in main.js');
    return [content, false];
  }
  const [full, hdr, aArg, , , dArg, , gVar, hVar, zVar, reqTry, eVar, gStreamVar, forHdr, bodyToBreak, gFlag, timerArg] = m;
  const catchRe = new RegExp(`(.*?\\})(catch\\(([A-Za-z0-9_$]+)\\)\\{${esc(hVar)}\\(\\);if\\(${esc(dArg)}\\.signal\\.aborted\\)break;let ${esc(gFlag)}=!0;)(.*)(if\\(!${esc(gFlag)}\\)break\\})$`, 's');
  const mc = catchRe.exec(bodyToBreak);
  if (!mc) {
    console.error('[web-patch] WARNING: consumeAgentStateStream catch block did not match in main.js');
    return [content, false];
  }
  const [, tryTail, catchHdr, , catchBody, catchTail] = mc;
  const setup =
    `/*__agStreamResyncPatch*/var _ac=new AbortController(),_rs=!1,_lm=Date.now(),_wh=typeof document!=="undefined"&&document.hidden,_oa=()=>{_ac.abort(${dArg}.signal.reason)},_tr=()=>{if(!_rs&&!${dArg}.signal.aborted){_rs=!0;_ac.abort("agy_stream_resync")}},_ov=()=>{if(typeof document!=="undefined"){if(document.visibilityState==="hidden")_wh=!0;else if(_wh){_wh=!1;_tr()}}},_oh=()=>{if(_wh||Date.now()-_lm>3E3)_wh=!1,_tr()};${dArg}.signal.addEventListener("abort",_oa,{once:!0});if(typeof document!=="undefined")document.addEventListener("visibilitychange",_ov);if(typeof window!=="undefined"){window.addEventListener("agy:host-resume",_oh);window.addEventListener("online",_tr)}var _wd=setInterval(()=>{if(!_rs&&!${dArg}.signal.aborted&&(${zVar}.status===2||${zVar}.executableStatus===2||${zVar}.executorLoopStatus===2||${zVar}.fullyIdle===!1)&&Date.now()-_lm>2E4)_tr()},5E3);try{`;
  const cleanup =
    `}finally{clearInterval(_wd);${dArg}.signal.removeEventListener("abort",_oa);if(typeof document!=="undefined")document.removeEventListener("visibilitychange",_ov);if(typeof window!=="undefined"){window.removeEventListener("agy:host-resume",_oh);window.removeEventListener("online",_tr)}}${dArg}.signal.aborted||${hVar}(await ${gVar}(new Promise(${timerArg}=>setTimeout(${timerArg},_rs?50:1E3))));`;
  const repl = `${hdr}${setup}${reqTry},${gStreamVar}=${aArg}(${eVar},{signal:_ac.signal});${forHdr}_lm=Date.now();${tryTail}${catchHdr}if(!_rs){${catchBody}}${catchTail}${cleanup}`;
  const newWin = win.slice(0, m.index) + repl + win.slice(m.index + full.length);
  return [content.slice(0, ws) + newWin + content.slice(we), true];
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
  win = win.replace('"aria-label":"Add context"', () => '"type":"button","aria-label":"Add context"');
  return [content.slice(0, ws) + win + content.slice(we), true];
}

function patchDefaultProjectDir(content) {
  if (content.includes('__agDefaultProjectDirPatch')) return [content, false];
  let mod = false;

  const openRe = /(let ([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.showInteractiveFolderPicker,\s*([A-Za-z0-9_$]+)=\3\.recordError,\s*)([A-Za-z0-9_$]+)=b\?[^;]+:"\/"([,;])/;
  const mOpen = openRe.exec(content);
  if (mOpen) {
    const [full, prefix, , , , kVar, sep] = mOpen;
    const repl = `${prefix}/*__agDefaultProjectDirPatch*/${kVar}="/storage/emulated/0"${sep}`;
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
      () => `case "Project General":case "Project Folders":case "Project Agent":return ${reactId}.createElement(${ugcFn},null);case "Provide Feedback":`
    );
    mod = true;
  }

  const xecAnc = content.indexOf('isScreenVisible("Provide Feedback")');
  const xecWs = xecAnc !== -1 ? Math.max(0, xecAnc - 200) : 0;
  const xecWe = xecAnc !== -1 ? Math.min(content.length, xecAnc + 2400) : content.length;
  const xecWin = xecAnc !== -1 ? content.slice(xecWs, xecWe) : '';
  const xecHdrRe = /(var [A-Za-z0-9_$]+=\(\)=>\{var a=[A-Za-z0-9_$]+\(\),b=([A-Za-z0-9_$]+)\(\),c=([A-Za-z0-9_$]+)\(\)\.settings\.isScreenVisible\("Provide Feedback"\),\{sharedNavItems:d,globalScreens:f,workspaces:g,showWorkspacesSection:h\}=([A-Za-z0-9_$]+)\(\);c=\[\.\.\.d\.filter\(w=>w!=="Account"\),\.\.\.f,\.\.\.\(c\?\["Provide Feedback"\]:\[\]\)\];var k=([A-Za-z0-9_$]+)\(!0\),l=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),m=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),\[n,p\]=\(0,([A-Za-z0-9_$]+)\.useState\)\(void 0\),q=c\.includes\(l\)\|\|d\.includes\(l\);m===void 0&&n!==void 0\?p\(void 0\):m!==void 0&&m!==n&&q&&\(p\(m\),k\.path\[0\]!==l&&k\.replace\(\[l\]\)\);)l=k\.path\.length;q=l===0;var r=k\.path\[0\]\?\?k\.exiting\[0\],t=r\?\.startsWith\("workspace:"\),\s*v=\s*\(\)=>\{m!==void 0&&b\(([A-Za-z0-9_$]+)\(void 0\)\);k\.pop\(\)\};/;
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
  const lhcM = /[a-z]=([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\),[a-z]=([A-Za-z0-9_$]+)\([a-z]\.projectsStateProvider\),[a-z]=([A-Za-z0-9_$]+)\(\)/.exec(lhcWin);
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
  const target = 'avatarSpacer:{feature:!0},browserSubagentGlicHost:';
  const repl = '/*__agRemoteAvatarSpacerPatch*/avatarSpacer:{feature:!1},browserSubagentGlicHost:';
  if (!content.includes(target)) {
    console.error('[web-patch] WARNING: Remote Control avatarSpacer pattern did not match in main.js');
    return [content, false];
  }
  console.log('[web-patch] Successfully patched Remote Control avatarSpacer (__agRemoteAvatarSpacerPatch)');
  return [content.replace(target, () => repl), true];
}

function patchGoogleAccountsHooks(content) {
  if (content.includes('__agGoogleAccountsPatch')) return [content, false];
  let mod = false;

  const usTarget = 'var {userStatus:m}=l(await k(a.getUserStatus()));if(!f()){if(m){';
  const usIdx = content.indexOf(usTarget);
  if (usIdx !== -1) {
    const fnWin = content.slice(Math.max(0, usIdx - 350), usIdx);
    const fnM = /async function ([A-Za-z0-9_$]+)\(\{agentService:a,store:b,/.exec(fnWin);
    const syncFn = fnM ? fnM[1] : 'nkc';
    const resetWin = content.slice(usIdx, Math.min(content.length, usIdx + 3500));
    const rstM = /a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\),a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\)(?:,a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\))?/.exec(resetWin);
    const resetCalls = rstM
      ? rstM.slice(1).filter(Boolean).map(g => `b.dispatch(${g}.util.resetApiState());`).join('')
      : 'b.dispatch($E.util.resetApiState());b.dispatch(TD.util.resetApiState());b.dispatch(QE.util.resetApiState());';
    const usRepl =
      usTarget +
      '/*__agGoogleAccountsPatch*/' +
      'try{window.__agGoogleAccounts?.patchUserStatus?.(m)}catch(_){}' +
      `var _agRefreshUs=()=>{try{return ${syncFn}({agentService:a,store:b,geminiModelsOnly:c,onTelemetrySettingChanged:d,isDisposed:()=>!1,onStatusUnavailable:g,ifFetchFails:"keepStatus"})}catch(_){}};` +
      `var _agHelpers={resetCaches:()=>{try{${resetCalls}}catch(_){}}};` +
      'try{window.__agGoogleAccounts?.onUserStatus?.(m,b,a,_agRefreshUs,_agHelpers)}catch(_){}';
    content = content.slice(0, usIdx) + usRepl + content.slice(usIdx + usTarget.length);
    mod = true;
  }

  const h9aTarget = 'let {response:g}=f(await d(a(c)));return{groups:g?.groups??[],description:g?.description,isInitialized:!0}';
  const h9aRepl = 'let {response:g}=f(await d(a(c)));try{window.__agGoogleAccounts?.onQuotaSummary?.(g)}catch(_){}return{groups:g?.groups??[],description:g?.description,isInitialized:!0}';
  if (content.includes(h9aTarget)) {
    content = content.replace(h9aTarget, () => h9aRepl);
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
    'var bDd=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l}=rV(),' +
    '{scrollRef:m,overflow:n,onScroll:p}=HJ(),q=k?.isBestOfNEnabled??!1,r=a!==void 0&&!q,{available:t,locked:v}=F.useMemo(()=>r?ZCd(b):{available:b,locked:[]},[r,b]);' +
    'if(l)return F.createElement(UCd,{refreshModels:c});var w=b.some(x=>x.options.length>0);' +
    'a=F.createElement(F.Fragment,null,F.createElement("div",{"data-testid":"model-selector-header",\n' +
    'className:"text-sm px-2 pb-1 text-muted-foreground font-medium"},q?"Best of N Models":"Model"),' +
    'w?t.map(x=>x.options.length>0&&F.createElement(YCd,{key:x.groupName,group:x})):' +
    'F.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},F.createElement("span",{className:"text-sm opacity-50"},"No models available"),F.createElement(TCd,{refreshModels:c})),';
  const cmdRepl =
    'var bDd=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l}=rV(),' +
    '{scrollRef:m,overflow:n,onScroll:p}=HJ(),q=k?.isBestOfNEnabled??!1,r=a!==void 0&&!q,{available:t,locked:v}=F.useMemo(()=>r?ZCd(b):{available:b,locked:[]},[r,b]);' +
    'if(l)return F.createElement(UCd,{refreshModels:c});' +
    '/*__agHybridModelsPatch*/' +
    'var _isByok=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||(typeof o.value==="number"&&o.value>=2500&&o.value<=2649)));' +
    'var _gGroups=[],_byokOpts=[];' +
    't.forEach(x=>{var _go=[];(x.options||[]).forEach(o=>{if(_isByok(o)){_byokOpts.push(o)}else{_go.push(o)}});if(_go.length>0)_gGroups.push({...x,options:_go})});' +
    'var w=_gGroups.length>0||_byokOpts.length>0;' +
    'a=F.createElement(F.Fragment,null,' +
    'F.createElement("div",{"data-testid":"model-selector-header",className:"text-sm px-2 pb-1 text-muted-foreground font-medium"},q?"Best of N Models":(_byokOpts.length>0?"Google Account":"Model")),' +
    'w?(_gGroups.length>0?_gGroups.map(x=>F.createElement(YCd,{key:x.groupName,group:x})):null):' +
    'F.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},F.createElement("span",{className:"text-sm opacity-50"},"No models available"),F.createElement(TCd,{refreshModels:c})),' +
    '!q&&(_byokOpts.length>0||window.__agAiModels)&&F.createElement(F.Fragment,null,' +
    'F.createElement(CO,{className:"shrink-0 !mx-0"}),' +
    'F.createElement("div",{className:"flex items-center justify-between px-2 pt-1 pb-0.5 text-xs font-medium text-muted-foreground"},' +
    'F.createElement("span",null,"Custom API Key"),' +
    'F.createElement("button",{type:"button",className:"text-xs text-primary hover:underline cursor-pointer bg-transparent border-0 p-0",onClick:ev=>{ev.stopPropagation();window.__agOpenAiModelsModal?.()}},"Manage")),' +
    '_byokOpts.length>0?F.createElement(YCd,{key:"agy-byok-section",group:{groupName:"Custom API Key",options:_byokOpts}}):' +
    'F.createElement(yO,{onClick:()=>{window.__agOpenAiModelsModal?.()}},F.createElement("span",{className:"text-xs text-muted-foreground"},"+ Configure API Key models..."))),';
  if (content.includes(cmdTarget)) {
    content = content.replace(cmdTarget, () => cmdRepl);
    mod = true;
  }

  const lockedTarget =
    'function ZCd(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||jV(d)?!0:(b.push(d),!1))})),locked:b}}';
  const lockedRepl =
    'function ZCd(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||jV(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)||(typeof d.value==="number"&&d.value>=2500&&d.value<=2649)?!0:(b.push(d),!1))})),locked:b}}';
  if (content.includes(lockedTarget)) {
    content = content.replace(lockedTarget, () => lockedRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: $ld pattern did not match in main.js');
  }

  if (mod && content.includes('__agHybridModelsPatch')) {
    console.log('[web-patch] Successfully patched Hybrid Custom API Key section (__agHybridModelsPatch)');
  } else {
    console.error('[web-patch] WARNING: Hybrid Custom API Key pattern did not match in main.js');
  }
  return [content, mod];
}

function patchHybridOrchestrator(content) {
  if (content.includes('__agHybridOrchestratorPatch')) {
    console.log('[web-patch] Hybrid orchestrator patch already present in main.js');
    return [content, false];
  }
  let mod = false;

  const rbTarget = 'for(let [r,t]of d)c.byOption.set(t,{groupKey:b,effort:r})}cV.set(a,c);return a}}';
  const rbRepl =
    'for(let [r,t]of d)c.byOption.set(t,{groupKey:b,effort:r})}' +
    'var _eo=["none","minimal","low","medium","high","xhigh","max"],' +
    '_el={none:"Off",minimal:"Minimal",low:"Low",medium:"Medium",high:"High",xhigh:"Extra High",max:"Max"},' +
    '_bm=new Map;' +
    'for(let [mid,opt]of f){var _m=/^(agy-byok::.+?)::effort=(none|minimal|low|medium|high|xhigh|max)$/.exec(mid);if(!_m)continue;var _gk=_m[1],_ef=_m[2],_be=_bm.get(_gk);_be||(_be=new Map,_bm.set(_gk,_be));_be.has(_ef)||_be.set(_ef,[mid,opt])}' +
    'for(let [_gk,_be]of _bm){if(_be.size<2)continue;var _d=new Map,_l=[],_q=new Map;' +
    'for(let _ef of _eo){var _hit=_be.get(_ef);if(!_hit)continue;_d.set(_ef,_hit[1]);_l.push(_ef);_q.set(_ef,_el[_ef]||_ef)}' +
    'if(_d.size<2)continue;var _f0=_d.get(_l[0]),' +
    '_dn=(_f0?.label||_gk).replace(/\\s*\\((Off|None|Minimal|Low|Medium|High|Extra\\s*High|XHigh|Max)\\)\\s*$/i,"").trim()||_gk,' +
    '_de=_d.has("medium")?"medium":_d.has("high")?"high":(_l.find(e=>e!=="none")??_l[0]);' +
    'a.set(_gk,_d);Skc.set(_d,_l);c.groupsByKey.set(_gk,{displayName:_dn,byEffort:_d,labels:_q,defaultEffort:_de});' +
    'c.groupsByDisplayName.set(_dn,c.groupsByDisplayName.has(_dn)?null:_gk);' +
    'for(let [_ef,_hit]of _be){c.byModelId.has(_hit[0])||c.byModelId.set(_hit[0],{groupKey:_gk,effort:_ef});c.byOption.set(_hit[1],{groupKey:_gk,effort:_ef})}}' +
    'cV.set(a,c);return a}}';
  const sbTarget = 'var Vkc=(a,b)=>{if(a.length===0)return new Map;if(b&&Object.keys(b).length>0&&(b=Ukc(a,b)))return b;';
  const sbRepl = 'var Vkc=(a,b)=>{if(a.length===0)return new Map;if(((b&&Object.keys(b).length>0)||a.some(o=>o?.modelId?.includes("::effort=")))&&(b=Ukc(a,b||{})))return b;';
  if (content.includes(rbTarget) && content.includes(sbTarget)) {
    content = content.replace(rbTarget, () => rbRepl).replace(sbTarget, () => sbRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: r$b/s$b pattern did not match in main.js');
  }

  const visTarget = 'isVisible(a){var b=this.config[a];return b?gk(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}';
  const visRepl = 'isVisible(a){if(a==="orchestratorModel"||a==="orchestratorExecutorModel")return!0;var b=this.config[a];return b?gk(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}';
  if (content.includes(visTarget)) {
    content = content.replace(visTarget, () => visRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: isVisible pattern did not match in main.js');
  }

  const xwTarget =
    'function kV(a,b,c=lV){var d=f=>(f.modelId?dlc.exec(f.modelId)?.[1]:void 0)??bV(f)?.effort??"";for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(dlc,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>glc.indexOf(d(h))>glc.indexOf(d(g))?h:g)}';
  const xwRepl =
    'function kV(a,b,c=lV){var d=f=>(f.modelId?dlc.exec(f.modelId)?.[1]:void 0)??bV(f)?.effort??"",_pb=l=>l.find(g=>d(g)==="high")??l.find(g=>d(g)==="medium")??l.reduce((g,h)=>glc.indexOf(d(h))>glc.indexOf(d(g))?h:g);for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(dlc,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>glc.indexOf(d(h))>glc.indexOf(d(g))?h:g);var _go=a.filter(g=>g&&g.modelId&&g.modelId.indexOf("agy-byok::")!==0);return _go.length>0?_pb(_go):(a.length>0?_pb(a):void 0)}';
  const zwTarget =
    'function mV(a,b,c=lV){var d=new Set(b==="orchestrator"?c.orchestrators:c.executors);return a.filter(f=>!f.disabled&&!f.isCustom&&f.value!==H.Model.UNSPECIFIED&&!jV(f)&&f.modelId!==void 0&&d.has(f.modelId.replace(dlc,"")))}';
  const zwRepl =
    'function mV(a,b,c=lV){/*__agHybridOrchestratorPatch*/var d=new Set(b==="orchestrator"?c.orchestrators:c.executors),_isB=f=>f.modelId.indexOf("agy-byok::")===0,_ok=a.filter(f=>!f.disabled&&f.value!==H.Model.UNSPECIFIED&&!jV(f)&&f.modelId!==void 0&&(_isB(f)||!f.isCustom)),_gm=[],_ge=[],_bm=[];for(let f of _ok){if(_isB(f))_bm.push(f);else if(d.size===0||d.has(f.modelId.replace(dlc,"")))_gm.push(f);else _ge.push(f)}return[..._gm,..._ge,..._bm]}';
  if (content.includes(xwTarget) && content.includes(zwTarget)) {
    content = content.replace(xwTarget, () => xwRepl).replace(zwTarget, () => zwRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: XW/ZW pattern did not match in main.js');
  }

  const xbTarget =
    'var Slc=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l})=>{var m=rRb();(0,F.useContext)(Plc);var n=v=>{if(l!==void 0)a:switch(v){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${v}`);}},p=v=>v?eV(v,b)??fV(v,b)?.base:void 0,q=p(c),r=p(d),t=(0,F.useMemo)(()=>a.some(v=>v.kind==="model"?olc(v.option.iconDetails):!!pV(...Array.from(v.group.byEffort.values(),\n' +
    'w=>w.iconDetails))),[a]);return F.createElement(F.Fragment,null,g&&F.createElement(F.Fragment,null,F.createElement(yO,{"data-testid":"orchestrator-picker-default",selected:g.selected,className:t?"gap-1.5!":void 0,onClick:v=>{n("default",v.currentTarget);g.onPick();m()}},F.createElement(qV,{iconDetails:void 0,reserveSlot:t}),F.createElement("span",{className:"truncate"},"Default (Gemini Pro)")),a.length>0&&F.createElement(CO,null)),a.map(v=>{if(v.kind==="model"||k){var w=v.kind==="family"&&d!==void 0&&\n' +
    'r===v.groupKey;let B=v.kind==="family"?w?d:v.group.byEffort.get(Xkc(b,k?void 0:c,v.groupKey)??v.group.efforts[0])??v.group.byEffort.get(v.group.efforts[0]):v.option;if(!B)return null;w=v.kind==="family"?v.groupKey:v.option.value;var x=v.kind==="family"?v.group.base:k?elc(v.option,b,!0):v.option.label;let C=v.kind==="family"?q===v.groupKey:v.option.value===c?.value;v=v.kind==="family"?pV(C?c?.iconDetails:void 0,B.iconDetails,...Array.from(v.group.byEffort.values(),D=>D.iconDetails)):pV(v.option.iconDetails);\n' +
    'return F.createElement(yO,{key:w,"data-testid":"orchestrator-picker-row","data-model-label":x,selected:C,className:t?"gap-1.5!":void 0,onClick:D=>{n("model",D.currentTarget);f(B);m()}},F.createElement(qV,{iconDetails:v,reserveSlot:t}),F.createElement("span",{className:"truncate"},x))}var y=v.group;v=v.groupKey;w=q===v;var z=Xkc(b,c,v)??y.efforts[0];x=y.byEffort.get(z);x=pV(x?.iconDetails,...Array.from(y.byEffort.values(),B=>B.iconDetails));var A=B=>{var C=y.byEffort.get(B);return C?hV(B,b,C):B};return F.createElement(FO,\n' +
    '{key:v,title:y.base},F.createElement(GO,{selected:w,"data-testid":"orchestrator-picker-row","data-model-base":y.base,onDesktopClick:()=>{var B=y.byEffort.get(z);B&&(n("model"),f(B),m())}},F.createElement(qV,{iconDetails:x,reserveSlot:t}),F.createElement("span",{className:"truncate text-left"},y.base),F.createElement("span",{className:"shrink-0 opacity-70"},A(z))),F.createElement(xO,{side:"right",align:"start",collisionBoundary:h,className:"min-w-40"},F.createElement(AO,{value:w?z:"",onValueChange:B=>\n' +
    '{if(B=y.byEffort.get(B))n("effort_level"),f(B),m()}},y.efforts.map(B=>F.createElement(BO,{key:B,value:B},F.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":B},A(B)))))))}))};';
  const xbRepl =
    'var Slc=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>{var m=rRb();(0,F.useContext)(Plc);var n=v=>{if(l!==void 0)a:switch(v){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${v}`);}},p=v=>v?eV(v,b)??fV(v,b)?.base:void 0,q=p(c),r=p(d),t=(0,F.useMemo)(()=>a.some(v=>v.kind==="model"?olc(v.option.iconDetails):!!pV(...Array.from(v.group.byEffort.values(),w=>w.iconDetails))),[a]),' +
    '_hideByok=!!(_hm&&!_hm.enabled),_showHyb=!!(_hm&&_hm.enabled),' +
    '_hp=_showHyb?p(_hm.plannerOpt):void 0,_hpVal=_showHyb?_hm.plannerOpt?.value:void 0,' +
    '_he=_showHyb?(_hm.executorGroupKey??p(_hm.executorOpt)):void 0,_heVal=_showHyb?_hm.executorOpt?.value:void 0,' +
    '_roleTag=(isP,isE)=>isP||isE?F.createElement("span",{className:"shrink-0 text-[10px] font-semibold px-1.5 py-0.5 rounded-full "+(isP?"bg-blue-500/15 text-blue-600 dark:text-blue-400":"bg-emerald-500/15 text-emerald-600 dark:text-emerald-400")},isP&&isE?"Plan+Exec":(isP?"Planner":"Executor")):null,' +
    '_isB=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||(typeof o.value==="number"&&o.value>=2500&&o.value<=2649))),' +
    '_isBR=v=>v.kind==="model"?_isB(v.option):[...v.group.byEffort.values()].some(_isB),' +
    '_gR=[],_bR=[];a.forEach(v=>{(_isBR(v)?_bR:_gR).push(v)});var _showB=!(_hideByok&&_gR.length>0);' +
    'var _rr=v=>{if(v.kind==="model"||k){var w=v.kind==="family"&&d!==void 0&&r===v.groupKey;let B=v.kind==="family"?w?d:v.group.byEffort.get(Xkc(b,k?void 0:c,v.groupKey)??v.group.efforts[0])??v.group.byEffort.get(v.group.efforts[0]):v.option;if(!B)return null;w=v.kind==="family"?v.groupKey:v.option.value;var x=v.kind==="family"?v.group.base:k?elc(v.option,b,!0):v.option.label;let _isFam=v.kind==="family",C=_isFam?q===v.groupKey:v.option.value===c?.value;v=v.kind==="family"?pV(C?c?.iconDetails:void 0,B.iconDetails,...Array.from(v.group.byEffort.values(),D=>D.iconDetails)):pV(v.option.iconDetails);let _ib=_isB(B),_isP=_showHyb&&(_isFam?_hp===w:B.value===_hpVal),_isE=_showHyb&&(_isFam?_he===w:B.value===_heVal),_rt=_roleTag(_isP,_isE),_cn=[(t?"gap-1.5!":""),((_ib||_rt)?"justify-between gap-2":"")].filter(Boolean).join(" ")||void 0;return F.createElement(yO,{key:w,"data-testid":"orchestrator-picker-row","data-model-label":x,selected:C,className:_cn,onClick:D=>{n("model",D.currentTarget);f(B);m()}},F.createElement("span",{className:"flex items-center gap-1.5 min-w-0"},F.createElement(qV,{iconDetails:v,reserveSlot:t}),F.createElement("span",{className:"truncate"},x)),(_ib||_rt)&&F.createElement("span",{className:"shrink-0 inline-flex items-center gap-1"},_rt,_ib&&F.createElement("span",{className:"text-[10px] px-1 rounded border opacity-65"},"API Key")))}var y=v.group;v=v.groupKey;w=q===v;var z=Xkc(b,c,v)??y.efforts[0];x=y.byEffort.get(z);x=pV(x?.iconDetails,...Array.from(y.byEffort.values(),B=>B.iconDetails));var A=B=>{var C=y.byEffort.get(B);return C?hV(B,b,C):B},_isP=_showHyb&&_hp===v,_isE=_showHyb&&_he===v,_rt=_roleTag(_isP,_isE);return F.createElement(FO,{key:v,title:y.base},F.createElement(GO,{selected:w,"data-testid":"orchestrator-picker-row","data-model-base":y.base,onDesktopClick:()=>{var B=y.byEffort.get(z);B&&(n("model"),f(B),m())}},F.createElement(qV,{iconDetails:x,reserveSlot:t}),F.createElement("span",{className:"truncate text-left"},y.base),F.createElement("span",{className:"shrink-0 opacity-70"},A(z)),_rt),F.createElement(xO,{side:"right",align:"start",collisionBoundary:h,className:"min-w-40"},F.createElement(AO,{value:w?z:"",onValueChange:B=>{if(B=y.byEffort.get(B))n("effort_level"),f(B),m()}},y.efforts.map(B=>F.createElement(BO,{key:B,value:B},F.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":B},A(B)))))))};' +
    'return F.createElement(F.Fragment,null,' +
    '_showHyb&&F.createElement("div",{className:"mx-1.5 my-1 px-2 py-1.5 rounded-md border text-[11px] leading-tight bg-emerald-500/10 border-emerald-500/30"},F.createElement("div",{className:"flex items-center justify-between gap-2 font-semibold"},F.createElement("span",null,"Hybrid Orchestrator"),F.createElement("span",{className:"text-[10px] px-1.5 py-0.5 rounded-full bg-emerald-500/20 text-emerald-600 dark:text-emerald-400"},"ON")),F.createElement("div",{className:"opacity-80 truncate mt-0.5"},"Planner: ",_hm.plannerLabel),F.createElement("div",{className:"opacity-80 truncate"},"Executor: ",_hm.executorLabel)),' +
    'g&&F.createElement(F.Fragment,null,F.createElement(yO,{"data-testid":"orchestrator-picker-default",selected:g.selected,className:t?"gap-1.5!":void 0,onClick:v=>{n("default",v.currentTarget);g.onPick();m()}},F.createElement(qV,{iconDetails:void 0,reserveSlot:t}),F.createElement("span",{className:"truncate"},"Default (Gemini Pro)")),(_gR.length>0||(_showB&&_bR.length>0))&&F.createElement(CO,null)),' +
    '(_showB&&_bR.length>0)?F.createElement(F.Fragment,null,_gR.length>0&&F.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},"Google Account"),_gR.map(_rr),_gR.length>0&&F.createElement(CO,null),F.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},"Custom API Key"),_bR.map(_rr)):_gR.map(_rr))};';
  if (content.includes(xbTarget)) {
    content = content.replace(xbTarget, () => xbRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: X$b pattern did not match in main.js');
  }

  const wbTarget =
    'Rlc=a=>{var b=a.setSelectedModel,c=Kk(),d=c.get("inputComponent")?.showModelUsage===!0,f=c.get("models")?.hideThinkingEffort===!0;c=a.hidePlanAndUsage===!0;var g=a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}},h=g.isBestOfNEnabled,k=Elc(a.modelSorts),l=a.groupedModels??a.userStatus?.cascadeModelConfigData?.groupedModels,m=(0,F.useMemo)(()=>\n' +
    'Vkc(a.modelOptions,l),[a.modelOptions,l]),n=Glc(a.orchestratorPick),p=jlc(n),q=(0,F.useMemo)(()=>n?mV(a.modelOptions,"orchestrator",p):Mlc,[n,a.modelOptions,p]),r=(0,F.useMemo)(()=>n?mV(a.modelOptions,"executor",p):Mlc,[n,a.modelOptions,p]),t=q.length>0,v=(0,F.useMemo)(()=>kV(q,"orchestrator",p),[q,p]),w=(0,F.useMemo)(()=>q.length>0?Vkc(q,l):Llc,[q,l]),x=(0,F.useMemo)(()=>h?k:k.map(z=>{if(f)var A=alc(z.options,m);else{var B=z.options;A=cV.has(m);let C=new Set,D=[];for(let E of B){B=eV(E,m);let G=\n' +
    'B!==void 0?m.get(B):void 0;B===void 0||!G||G.size<2?D.push(E):C.has(B)||(C.add(B),D.push(A&&E.disabled?G.values().next().value??E:E))}A=D}return{...z,options:t?ilc(A):A}}),[k,m,f,t,h]),y=(0,F.useMemo)(()=>x.some(z=>z.options.some(A=>!!Jlc({model:A,selectedModel:a.selectedModel,effortIndex:m,hideThinkingEffort:f,isBestOfNEnabled:h,collapseOrchestrators:t}).iconDetails))||a.showCustomModelHeader===!0&&(a.customModels??[]).some(z=>olc(z.iconDetails)),[x,h,t,m,f,a.selectedModel,a.showCustomModelHeader,\n' +
    'a.customModels]);return F.createElement(Olc.Provider,{value:{...a,setSelectedModel:b,customModels:a.customModels??[],supportsCustomModels:a.supportsCustomModels??!1,showCustomModelHeader:a.showCustomModelHeader??!1,isModelListLoading:a.isModelListLoading??!1,hidePlanAndUsage:c,groups:x,effortIndex:m,hideThinkingEffort:f,orchestratorPlanners:q,orchestratorExecutors:r,orchestratorPlannerIndex:w,orchestratorDefaultPlanner:v,hasModelIcons:y,bestOfNConfig:g}},d&&!c&&F.createElement(Nlc,{open:a.open}),\n' +
    'a.children)};';
  const wbRepl =
    'Rlc=a=>{var b=a.setSelectedModel,c=Kk(),d=c.get("inputComponent")?.showModelUsage===!0,f=c.get("models")?.hideThinkingEffort===!0;c=a.hidePlanAndUsage===!0;var g=a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}},h=g.isBestOfNEnabled,k=Elc(a.modelSorts),l=a.groupedModels??a.userStatus?.cascadeModelConfigData?.groupedModels,m=(0,F.useMemo)(()=>\n' +
    'Vkc(a.modelOptions,l),[a.modelOptions,l]),n=Glc(a.orchestratorPick),p=jlc(n),q=(0,F.useMemo)(()=>n?mV(a.modelOptions,"orchestrator",p):Mlc,[n,a.modelOptions,p]),r=(0,F.useMemo)(()=>n?mV(a.modelOptions,"executor",p):Mlc,[n,a.modelOptions,p]),t=q.length>0,v=(0,F.useMemo)(()=>kV(q,"orchestrator",p),[q,p]),w=(0,F.useMemo)(()=>q.length>0?Vkc(q,l):Llc,[q,l]),' +
    '[_agHybTick,_setAgHybTick]=(0,F.useState)(0),' +
    '_agMl=(0,F.useContext)(gm),_agPVal=km("orchestratorModel",!0)??H.Model.UNSPECIFIED,_agEVal=km("orchestratorExecutorModel",!0)??H.Model.UNSPECIFIED,' +
    '_agPlanners=(q&&q.length>0)?q:(a.modelOptions||[]).filter(o=>!o.disabled&&o.value!==H.Model.UNSPECIFIED&&!jV(o)&&o.modelId),' +
    '_agExecutors=(r&&r.length>0)?r:_agPlanners,_agOrchOpt=flc(a.modelOptions||[]),' +
    '_agEffP=(_agPVal!==H.Model.UNSPECIFIED?_agPlanners.find(o=>o.value===_agPVal):void 0)||v||_agPlanners[0],' +
    '_agEffE=(_agEVal!==H.Model.UNSPECIFIED?_agExecutors.find(o=>o.value===_agEVal):void 0)||kV(_agExecutors,"executor",p)||_agExecutors[0],' +
    '_agHybCfg=(()=>{try{var _r=localStorage.getItem("agy_hybrid_orchestrator_v1");return _r?JSON.parse(_r):null}catch(_){return null}})(),' +
    '_agIsBOpt=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||(typeof o.value==="number"&&o.value>=2500&&o.value<=2649))),' +
    '_agHybOn=(_agHybCfg&&typeof _agHybCfg.enabled==="boolean")?_agHybCfg.enabled:((_agPVal!==H.Model.UNSPECIFIED&&_agIsBOpt(_agEffP))||(_agEVal!==H.Model.UNSPECIFIED&&_agIsBOpt(_agEffE))),' +
    'x=(0,F.useMemo)(()=>h?k:k.map(z=>{if(f)var A=alc(z.options,m);else{var B=z.options;A=cV.has(m);let C=new Set,D=[];for(let E of B){B=eV(E,m);let G=\n' +
    'B!==void 0?m.get(B):void 0;B===void 0||!G||G.size<2?D.push(E):C.has(B)||(C.add(B),D.push(A&&E.disabled?G.values().next().value??E:E))}A=D}return{...z,options:t?ilc(A):A}}),[k,m,f,t,h]),y=(0,F.useMemo)(()=>x.some(z=>z.options.some(A=>!!Jlc({model:A,selectedModel:a.selectedModel,effortIndex:m,hideThinkingEffort:f,isBestOfNEnabled:h,collapseOrchestrators:t}).iconDetails))||a.showCustomModelHeader===!0&&(a.customModels??[]).some(z=>olc(z.iconDetails)),[x,h,t,m,f,a.selectedModel,a.showCustomModelHeader,\n' +
    'a.customModels]);' +
    '(0,F.useEffect)(()=>{var _h=()=>_setAgHybTick(z=>z+1);window.addEventListener("agy:hybrid-orch-changed",_h);return()=>window.removeEventListener("agy:hybrid-orch-changed",_h)},[]);' +
    '(0,F.useEffect)(()=>{var _br={getState:()=>{var fmt=o=>{var _gk=eV(o,m)||"",_tw=fV(o,m),_vb=Ykc(o,m),_ef=_vb&&_vb.effort?_vb.effort:"",_efL=_ef?hV(_ef,m,o):"",_def=_gk?(Xkc(m,void 0,_gk)||""):"";return{value:o.value,modelId:o.modelId||"",label:o.label||o.modelId||String(o.value),isByok:!!(o.modelId&&o.modelId.indexOf("agy-byok::")===0),tagTitle:o.tagTitle||"",disabled:!!o.disabled,groupKey:_gk,baseName:_tw?_tw.base:(_vb?_vb.name:(o.label||o.modelId||String(o.value))),effort:_ef,effortLabel:_efL,defaultEffort:_def}};return{available:!!_agOrchOpt,isOrchestratorSelected:!!jV(a.selectedModel),hybridEnabled:!!_agHybOn,savedHybrid:_agHybCfg,selectedModelLabel:a.selectedModel?.label||"",orchestratorOption:_agOrchOpt?fmt(_agOrchOpt):null,plannerValue:_agPVal,executorValue:_agEVal,effectivePlanner:_agEffP?fmt(_agEffP):null,effectiveExecutor:_agEffE?fmt(_agEffE):null,planners:_agPlanners.map(fmt),executors:_agExecutors.map(fmt)}},' +
    'setModels:async(pv,ev)=>{var st=_agMl?.getState?.();if(!st)return!1;pv=typeof pv==="number"?pv:H.Model.UNSPECIFIED;ev=typeof ev==="number"?ev:H.Model.UNSPECIFIED;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:pv,orchestratorExecutorModel:ev});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",pv);await st.setPrefValue("orchestratorExecutorModel",ev);return!0}return!1},' +
    'setDefault:async()=>{var st=_agMl?.getState?.();if(!st)return!1;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:H.Model.UNSPECIFIED,orchestratorExecutorModel:H.Model.UNSPECIFIED});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",H.Model.UNSPECIFIED);await st.setPrefValue("orchestratorExecutorModel",H.Model.UNSPECIFIED);return!0}return!1},' +
    'selectOrchestrator:()=>{if(_agOrchOpt&&typeof b==="function"){b(_agOrchOpt);try{a.orchestratorPick?.select?.(H.Model.UNSPECIFIED)}catch(_){}return!0}return!1},' +
    'setHybridEnabled:async(en,pv,ev)=>{var cur=null;try{var r0=localStorage.getItem("agy_hybrid_orchestrator_v1");cur=r0?JSON.parse(r0):null}catch(_){}var ok=!1;if(en){var np=typeof pv==="number"?pv:(_agPVal!==H.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0));var ne=typeof ev==="number"?ev:(_agEVal!==H.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0));try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!0,plannerValue:np,executorValue:ne}))}catch(_){}ok=await _br.setModels(np,ne);_br.selectOrchestrator()}else{var sp=_agPVal!==H.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0);var se=_agEVal!==H.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0);try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!1,plannerValue:sp,executorValue:se}))}catch(_){}ok=await _br.setDefault();if(jV(a.selectedModel)&&(a.selectedModel.modelId==="gemini-pro-orchestrator-hybrid"||a.selectedModel.tagTitle==="Hybrid")&&typeof b==="function"){var _gf=_agPlanners.find(o=>!_agIsBOpt(o))||_agPlanners[0];if(_gf)b(_gf)}}try{window.dispatchEvent(new CustomEvent("agy:hybrid-orch-changed"))}catch(_){}return ok}};window.__agOrchestratorBridge=_br;try{window.dispatchEvent(new CustomEvent("agy:orchestrator-bridge-ready"))}catch(_){}return()=>{if(window.__agOrchestratorBridge===_br)delete window.__agOrchestratorBridge}},[a.selectedModel,_agOrchOpt,_agPVal,_agEVal,_agPlanners,_agExecutors,_agEffP,_agEffE,_agHybOn,v,p,_agMl,b,m,_agHybTick]);' +
    'return F.createElement(Olc.Provider,{value:{...a,setSelectedModel:b,customModels:a.customModels??[],supportsCustomModels:a.supportsCustomModels??!1,showCustomModelHeader:a.showCustomModelHeader??!1,isModelListLoading:a.isModelListLoading??!1,hidePlanAndUsage:c,groups:x,effortIndex:m,hideThinkingEffort:f,orchestratorPlanners:q,orchestratorExecutors:r,orchestratorPlannerIndex:w,orchestratorDefaultPlanner:v,orchestratorExecutorValue:_agEVal,orchestratorExecutorOpt:_agEffE,hybridOrchEnabled:!!_agHybOn,hasModelIcons:y,bestOfNConfig:g}},d&&!c&&F.createElement(Nlc,{open:a.open}),\n' +
    'a.children)};';
  if (content.includes(wbTarget)) {
    content = content.replace(wbTarget, () => wbRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: W$b pattern did not match in main.js');
  }

  const rldCtxTarget = 'var QCd=F.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {groups:g,selectedModel:h,bestOfNConfig:k,effortIndex:l,hideThinkingEffort:m,orchestratorPlanners:n,orchestratorExecutors:p,orchestratorPlannerIndex:q,orchestratorDefaultPlanner:r,orchestratorPick:t,contextWindow:v}=rV()';
  const rldCtxRepl = 'var QCd=F.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {groups:g,selectedModel:h,bestOfNConfig:k,effortIndex:l,hideThinkingEffort:m,orchestratorPlanners:n,orchestratorExecutors:p,orchestratorPlannerIndex:q,orchestratorDefaultPlanner:r,orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:t,contextWindow:v}=rV()';
  const rldMemoTarget = 'h&&(x?(Z="Orchestrator",fa=y?"Default (Gemini Pro)":(fa=n.find(da=>da.value===z)??r)?elc(fa,q,m):""):(ba=Ykc(h,l),Z=m?$kc(h,l):ba.name,ba.effort&&(aa=!0,m||(U=hV(ba.effort,l,h)))));return{label:Z,tooltipContent:Y,effortLabel:U,hasEffort:aa,plannerLabel:fa,triggerIconDetails:ca}},[g,h,k,l,m,w,x,n,q,r,y,z])';
  const rldMemoRepl = 'h&&(x?(Z=_agHybOn?"Hybrid":"Orchestrator",fa=_agHybOn?(y?r:(n.find(da=>da.value===z)??r)):void 0,fa=_agHybOn?((fa?elc(fa,q,m):"Default")+(_agExecOpt?(" \u2192 "+elc(_agExecOpt,l,m)):"")):(y?"Default (Gemini Pro)":(fa=n.find(da=>da.value===z)??r)?elc(fa,q,m):"")):(ba=Ykc(h,l),Z=m?$kc(h,l):ba.name,ba.effort&&(aa=!0,m||(U=hV(ba.effort,l,h)))));return{label:Z,tooltipContent:Y,effortLabel:U,hasEffort:aa,plannerLabel:fa,triggerIconDetails:ca}},[g,h,k,l,m,w,x,n,q,r,y,z,_agExecOpt,_agHybOn])';
  if (content.includes(rldCtxTarget) && content.includes(rldMemoTarget)) {
    content = content.replace(rldCtxTarget, () => rldCtxRepl).replace(rldMemoTarget, () => rldMemoRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: Rld pattern did not match in main.js');
  }

  const yldCtxTarget =
    '({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=rV()';
  const yldCtxRepl =
    '({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=rV()';
  const yldRowTarget =
    'if(v.kind==="orchestrator"&&D){N=v.orchestratorActive;let fa=v.keptRow,ba=h.find(ha=>ha.value===z)??m;L=B?void 0:h.find(ha=>ha.value===C)??ba;V=B?"Default (Gemini Pro)":L?elc(L,l,g):"The Orchestrator\'s own planner";Z=()=>{D(A?"default":H.Model.UNSPECIFIED);b(fa)};return F.createElement(FO,{title:"Orchestrator"},F.createElement(GO,{selected:N,disabled:S,\n' +
    '"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(fa)}},F.createElement(qV,{iconDetails:w,reserveSlot:p}),F.createElement("span",{ref:T,className:"shrink-0 text-sm text-left"},"Orchestrator"),F.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 truncate opacity-70 text-sm"},V),J&&F.createElement(VCd,{modelWarning:J}),F.createElement(C4,{option:S?a:WCd})),F.createElement(xO,{side:"right",align:"start",className:"min-w-56"},\n' +
    'F.createElement(Slc,{rows:E,index:l,selected:N?L:void 0,defaultOption:y?{selected:N&&B,onPick:Z}:void 0,defaultModelOption:ba,onPick:ha=>{ha=ha.value;D((y?A&&ha===ba?.value:ha===ba?.value)?H.Model.UNSPECIFIED:ha);b(fa)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"})))}';
  const yldRowRepl =
    'if(v.kind==="orchestrator"&&D){N=v.orchestratorActive;let fa=v.keptRow,ba=h.find(ha=>ha.value===z)??m;let _agSynth=fa.modelId==="gemini-pro-orchestrator-hybrid"||fa.tagTitle==="Hybrid";if(_agSynth&&!_agHybOn)return F.createElement(yO,{"data-testid":"model-selector-orchestrator","data-model-label":"Hybrid Orchestrator",className:"justify-between gap-2",onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},F.createElement("span",{className:"shrink-0 text-sm text-left"},"Hybrid Orchestrator"),F.createElement("span",{className:"min-w-0 truncate opacity-60 text-xs"},"Off \u2014 tap to enable"),F.createElement(C4,{option:{tagTitle:"Off",tagDescription:"Enable Hybrid Orchestrator to pair Google Account & Custom API Key models"}}));L=B?void 0:h.find(ha=>ha.value===C)??ba;let _agPlanOpt=L??ba;let _agExecShown=_agHybOn?((_agExecVal&&_agExecVal!==H.Model.UNSPECIFIED?k.find(ha=>ha.value===_agExecVal):void 0)||_agDefExecOpt):void 0;V=_agHybOn&&_agExecShown?((_agPlanOpt?elc(_agPlanOpt,l,g):"Default")+" \u2192 "+elc(_agExecShown,f,g)):(B?"Default (Gemini Pro)":L?elc(L,l,g):"The Orchestrator\'s own planner");let _agOrchBadge=S?a:(_agHybOn?{tagTitle:"Hybrid",tagDescription:"Hybrid Orchestrator pairing Google Account & Custom API Key"}:WCd);let _agHybMeta={enabled:!!_agHybOn,plannerOpt:_agPlanOpt,executorOpt:_agExecShown,plannerLabel:_agPlanOpt?elc(_agPlanOpt,l,g):"Default (Gemini Pro)",executorLabel:_agExecShown?elc(_agExecShown,f,g):"Auto",executorGroupKey:_agExecShown?(eV(_agExecShown,f)??fV(_agExecShown,f)?.base):void 0};Z=()=>{D(A?"default":H.Model.UNSPECIFIED);b(fa)};return F.createElement(FO,{title:_agHybOn?"Hybrid Orchestrator":"Orchestrator"},F.createElement(GO,{selected:N,disabled:S,\n' +
    '"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(fa)}},F.createElement(qV,{iconDetails:w,reserveSlot:p}),F.createElement("span",{ref:T,className:"shrink-0 text-sm text-left"},_agHybOn?"Hybrid":"Orchestrator"),F.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 truncate opacity-70 text-sm"},V),J&&F.createElement(VCd,{modelWarning:J}),F.createElement(C4,{option:_agOrchBadge})),F.createElement(xO,{side:"right",align:"start",className:"min-w-56"},\n' +
    'F.createElement(Slc,{rows:E,index:l,selected:N?L:void 0,defaultOption:y?{selected:N&&B,onPick:Z}:void 0,defaultModelOption:ba,hybridMeta:_agHybMeta,onPick:ha=>{ha=ha.value;D((y?A&&ha===ba?.value:ha===ba?.value)?H.Model.UNSPECIFIED:ha);b(fa)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"}),F.createElement(CO,null),F.createElement(yO,{onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},F.createElement("span",{className:"text-xs text-primary"},_agHybOn?"Configure / Disable Hybrid Orchestrator\u2026":"Enable Hybrid Orchestrator\u2026"))))}';
  if (content.includes(yldCtxTarget) && content.includes(yldRowTarget)) {
    content = content.replace(yldCtxTarget, () => yldCtxRepl).replace(yldRowTarget, () => yldRowRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: Yld pattern did not match in main.js');
  }

  if (mod && content.includes('__agHybridOrchestratorPatch')) {
    console.log('[web-patch] Successfully patched Hybrid Orchestrator (__agHybridOrchestratorPatch)');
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
    'applyFirst:[{runtimeGating:{host:[Aj.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}}],';
  const sbRepl =
    'sidebarComponent:{feature:{layout:"SIDEBAR",defaultCollapsed:!1,peekOnHover:!1,showWslLabel:!1},' +
    'applyFirst:[{runtimeGating:{host:[Aj.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}},' +
    '{runtimeGating:{host:[Aj.Web.Desktop]},feature:{/*__agDesktopPortraitPatch*/layout:"RESPONSIVE",hideSidebar:!1,' +
    'defaultCollapsed:typeof window!=="undefined"&&window.innerWidth<768}}],';
  if (content.includes(sbTarget)) {
    content = content.replace(sbTarget, () => sbRepl);
    mod = true;
  }

  const auxTarget =
    'auxPaneComponent:{feature:{location:"sidebar",redesignEnabled:!0,bottomTerminalPanelEnabled:!1,' +
    'overviewPanelMode:"full"},applyAll:[{runtimeGating:{host:[Aj.Extension]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},';
  const auxRepl =
    'auxPaneComponent:{feature:{location:"sidebar",redesignEnabled:!0,bottomTerminalPanelEnabled:!1,' +
    'overviewPanelMode:"full"},applyAll:[{runtimeGating:{host:[Aj.Extension]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},' +
    '{runtimeGating:{host:[Aj.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},';
  if (content.includes(auxTarget)) {
    content = content.replace(auxTarget, () => auxRepl);
    mod = true;
  }

  const touchTarget = 'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:bze},feature:{enabled:!0}}]}';
  const touchRepl =
    'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:bze},feature:{enabled:!0}},' +
    '{runtimeGating:{host:[Aj.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}]}';
  if (content.includes(touchTarget)) {
    content = content.replace(touchTarget, () => touchRepl);
    mod = true;
  }

  const ticTarget = 'p=cm(FF);g=g.get("settingsNavigation")?.modalFullScreen===!0;';
  const ticRepl = 'p=cm(FF);var _agNarrow=GZb()<1;g=g.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow;';
  if (content.includes(ticTarget)) {
    content = content.replace(ticTarget, () => ticRepl);
    mod = true;
  }

  const yicTarget = 'm=k.get("settingsNavigation")?.modalFullScreen===!0,';
  const yicRepl = '_agNarrow=GZb()<1,m=k.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow,';
  if (content.includes(yicTarget)) {
    content = content.replace(yicTarget, () => yicRepl);
    mod = true;
  }

  const uqTarget = 'function vO({children:a,open:b,onOpenChange:c,handle:d,ownsHighlight:f=!1,onHighlightExit:g,searchQuery:h,onSearchQueryChange:k}){var l=$N(),';
  const uqRepl = 'function vO({children:a,open:b,onOpenChange:c,handle:d,ownsHighlight:f=!1,onHighlightExit:g,searchQuery:h,onSearchQueryChange:k}){var _agNarrowMenu=GZb()<2,l=$N()||(_agNarrowMenu&&uM()),';
  if (content.includes(uqTarget)) {
    content = content.replace(uqTarget, () => uqRepl);
    mod = true;
  }

  const vqTarget = 'function wO({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(tO),k=$N();';
  const vqRepl = 'function wO({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(tO),_agNarrowMenu=GZb()<2,k=$N()||(_agNarrowMenu&&uM());';
  if (content.includes(vqTarget)) {
    content = content.replace(vqTarget, () => vqRepl);
    mod = true;
  }

  const mmdTarget = 'var gDd=({modelListFootnote:a,footerExtra:b})=>{var c=$N(),';
  const mmdRepl = 'var gDd=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=GZb()<2,c=$N()||(_agNarrowMenu&&uM()),';
  if (content.includes(mmdTarget)) {
    content = content.replace(mmdTarget, () => mmdRepl);
    mod = true;
  }

  const smdTarget = 'isModelListLoading:y,finalFocus:I?J:void 0,modelListFootnote:Ba,';
  const smdRepl = 'isModelListLoading:y,/*__agComposerMenusPatch*/finalFocus:!1,modelListFootnote:Ba,';
  if (content.includes(smdTarget)) {
    content = content.replace(smdTarget, () => smdRepl);
    mod = true;
  }

  const gkdTarget = 'F.createElement(xO,\n{side:b,align:"end",offset:6,"data-testid":"permissions-menu",';
  const gkdRepl = 'F.createElement(xO,\n{side:b,align:"end",offset:6,finalFocus:!1,"data-testid":"permissions-menu",';
  if (content.includes(gkdTarget)) {
    content = content.replace(gkdTarget, () => gkdRepl);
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

  const vucTarget = '[f]=(0,F.useState)(()=>new CIc(()=>p.current));MIc(f,b,g,c,void 0,k);';
  const vucRepl =
    '[f]=(0,F.useState)(()=>new CIc(()=>p.current));MIc(f,b,g,c,void 0,k);' +
    'var _agNav=Co();(0,F.useEffect)(()=>{var _api={/*__agCustomizationsStorePatch*/' +
    'getState:()=>f.state.getState(),' +
    'subscribe:fn=>{if(typeof fn!=="function")return()=>{};var d=f.state.onDidChange(fn);return()=>{try{d&&d.dispose&&d.dispose()}catch(_){}}},' +
    'refresh:async()=>{try{p.current?.onMutationSuccess?.()}catch(_){}try{await f.refresh()}catch(_){}try{await f.refreshSkills()}catch(_){}},' +
    'togglePlugin:(pl,en)=>f.togglePlugin(pl,en),' +
    'uninstallPlugin:id=>f.uninstallPlugin(id),' +
    'uninstallSkill:id=>f.uninstallSkill(id),' +
    'getPluginId:pl=>{try{return PV(pl)}catch(_){return pl?.name||""}},' +
    'getSkillId:sk=>{try{return dZ(sk)}catch(_){return""}},' +
    'navigateToInstalled:()=>{try{_agNav({to:"/customizations/installed"});return!0}catch(_){return!1}},' +
    'navigateToPlugin:id=>{try{if(!id)return!1;_agNav({to:"/customizations/plugins/$pluginId",params:{pluginId:String(id)}});return!0}catch(_){return!1}}};' +
    'window.__agCustomizationsStore=_api;try{window.dispatchEvent(new CustomEvent("agy:customizations-store-ready"))}catch(_){}' +
    'return()=>{if(window.__agCustomizationsStore===_api)delete window.__agCustomizationsStore}},[f,_agNav]);';

  if (!content.includes(vucTarget)) {
    console.error('[web-patch] WARNING: Customizations store bridge pattern did not match in main.js');
    return [content, false];
  }

  content = content.replace(vucTarget, () => vucRepl);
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
      'var Dad=({message:a,url:b,onDownload:c,fileUri:d,testId:f})=>{' +
      'd=d?.split("/").pop()??"file";' +
      'return F.createElement("div",{"data-testid":f,className:"flex h-full w-full flex-col items-center justify-center gap-2 opacity-80"},' +
      'F.createElement("span",null,a),' +
      'c?F.createElement(Cad,{onDownload:c,fileName:d}):' +
      'b?F.createElement("a",{href:b,download:d,className:"underline",target:"_blank",rel:"noreferrer",onClick:()=>{}},"Download ",d):' +
      'F.createElement("span",null,d))};';
    const repl =
      'var Dad=({message:a,url:b,onDownload:c,fileUri:d,testId:f})=>{' +
      '/*__agOpenExternalFilePatch*/' +
      'var _raw=d;d=d?.split("/").pop()??"file";try{d=decodeURIComponent(d)}catch(_){}' +
      'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _raw==="string"&&(_raw.startsWith("file://")||_raw.startsWith("/")),' +
      '_isApk=/\\.apk$/i.test(d);' +
      'return F.createElement("div",{"data-testid":f,className:"flex h-full w-full flex-col items-center justify-center gap-2"},' +
      'F.createElement("span",{className:"opacity-80"},a),' +
      '_canOpen?F.createElement("button",{type:"button",className:"px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_raw)}},_isApk?"Install "+d:"Open "+d+" with App"):null,' +
      'c?F.createElement(Cad,{onDownload:c,fileName:d}):' +
      'b?F.createElement("a",{href:b,download:d,className:"underline opacity-80",target:"_blank",rel:"noreferrer",onClick:()=>{}},"Download ",d):' +
      'F.createElement("span",{className:"opacity-80"},d))};';
    if (content.includes(target)) {
      content = content.replace(target, () => repl);
      mod = true;
    } else {
      console.error('[web-patch] WARNING: External file open pattern (Dad) did not match in main.js');
    }
  }

  if (!content.includes('__agOpenLargeFilePatch')) {
    const c1Target = 'F.createElement(vpd,{fileContents:q,\ncustomNotFoundView:d,onReveal:W?.reveal,revealLabel:W?.label,onResumeVm:()=>{z()},resumingVm:x})';
    const c1Repl = 'F.createElement(vpd,{fileContents:q,fileUri:a,\ncustomNotFoundView:d,onReveal:W?.reveal,revealLabel:W?.label,onResumeVm:()=>{z()},resumingVm:x})';
    const c2Target = 'F.createElement(vpd,{fileContents:{type:"error",error:l,vmNotRunning:m==="VmNotRunning"},onReveal:d,revealLabel:f,onResumeVm:n,resumingVm:k})';
    const c2Repl = 'F.createElement(vpd,{fileContents:{type:"error",error:l,vmNotRunning:m==="VmNotRunning"},fileUri:a,onReveal:d,revealLabel:f,onResumeVm:n,resumingVm:k})';
    const zSigTarget = 'var vpd=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1})=>{';
    const zSigRepl =
      'var vpd=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1,fileUri:_u})=>{' +
      '/*__agOpenLargeFilePatch*/' +
      'var _fn=_u?.split("/").pop()??"file";try{_fn=decodeURIComponent(_fn)}catch(_){}' +
      'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _u==="string"&&(_u.startsWith("file://")||_u.startsWith("/")),' +
      '_isApk=/\\.apk$/i.test(_fn);';
    const zBodyTarget = 'a.type==="error"&&a.error&&F.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},\na.error),c&&F.createElement(VI,{variant:"secondary",size:"sm",icon:F.createElement(tpd,{size:16}),onClick:c,className:"mt-4"},d)';
    const zBodyRepl =
      'a.type==="error"&&a.error&&F.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},\na.error),' +
      '_canOpen&&F.createElement("button",{type:"button",className:"mt-4 px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_u)}},_isApk?"Install "+_fn:"Open "+_fn+" with App"),' +
      'c&&F.createElement(VI,{variant:"secondary",size:"sm",icon:F.createElement(tpd,{size:16}),onClick:c,className:"mt-4"},d)';
    if (
      content.includes(zSigTarget) &&
      content.includes(zBodyTarget) &&
      content.includes(c1Target) &&
      content.includes(c2Target)
    ) {
      content = content.replace(zSigTarget, () => zSigRepl).replace(zBodyTarget, () => zBodyRepl);
      content = content.replace(c1Target, () => c1Repl);
      content = content.replace(c2Target, () => c2Repl);
      mod = true;
    } else {
      console.error(
        `[web-patch] WARNING: Large file open patterns (vpd) did not match in main.js ` +
        `(sig=${content.includes(zSigTarget)}, body=${content.includes(zBodyTarget)}, ` +
        `c1=${content.includes(c1Target)}, c2=${content.includes(c2Target)})`
      );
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

  const m = /if\(([A-Za-z0-9_$]+)\(h\)===9\)\{a\.onDataEmitter\.fire\("\\r\\n\\u001b\[33mThis chat's environment is paused\. Open a new terminal to resume it\.\\u001b\[0m\\r\\n"\);\na\.vmStopped=!0;a\.onVmStoppedEmitter\.fire\(\);a\.dispose\(\);break\}/.exec(content);
  if (!m) {
    console.error('[web-patch] WARNING: Terminal NOT_FOUND pattern did not match in main.js');
    return [content, false];
  }

  const fn = m[1];
  const repl =
    m[0] +
    `if(${fn}(h)===5&&f>=1){/*__agTerminalNotFoundPatch*/a.onDataEmitter.fire("\\r\\n\\u001b[33mTerminal session ended. Open a new terminal tab.\\u001b[0m\\r\\n");a.dispose();break}`;

  content = content.slice(0, m.index) + repl + content.slice(m.index + m[0].length);
  console.log('[web-patch] Successfully patched Terminal NOT_FOUND guard (__agTerminalNotFoundPatch)');
  return [content, true];
}

function patchSideQuestionInsert(content) {
  if (content.includes('__agSideQuestionInsertPatch')) {
    console.log('[web-patch] Side Question insert patch already present in main.js');
    return [content, false];
  }

  const target =
    'function Wid(){var a=Zp();return(0,F.useCallback)((b,c)=>{a:{if(b=o3.get(b)){b=Array.from(b);' +
    'for(var d=b.length-1;d>=0;d--){let f=b[d].current?.lexicalRef.current;if(f){b=f;break a}}}' +
    'b=void 0}if(!b)return a({tag:"side-question-composer-unavailable",' +
    'title:"The main conversation\'s input isn\'t available right now."}),!1;' +
    'd=b._rootElement;d=d!==null&&d.contains(document.activeElement);' +
    'H0a(b,c,{skipDomSelection:!d});return!0},[a])};';
  // Persist updated editor state into Redux inputDrafts before closing/unmaximizing so kzd.onReveal()
  // does not overwrite the inserted quote with a stale pre-occlusion draft.
  const repl =
    'function Wid(){/*__agSideQuestionInsertPatch*/var a=Zp(),_st=am(),_cl=SZ(),_ps=SP(),_pr=KOc();' +
    'return(0,F.useCallback)((b,c)=>{var _cid=b,_ref;a:{if(b=o3.get(b)){b=Array.from(b);' +
    'for(var d=b.length-1;d>=0;d--){let f=b[d].current?.lexicalRef.current;if(f){_ref=b[d].current;b=f;break a}}}' +
    'b=void 0}if(!b)return a({tag:"side-question-composer-unavailable",' +
    'title:"The main conversation\'s input isn\'t available right now."}),!1;' +
    'var _occ=_pr==="stacked"||_pr==="popover"||_pr==="maximized",' +
    '_prev=_occ?_st.getState()?.inputDrafts?.drafts?.[_cid]:void 0;' +
    'if(_occ){try{_prev?.editorStateJson?.root?.children?.length?' +
    'b.setEditorState(tw(b,_prev.editorStateJson),{tag:"input-draft-sync"}):' +
    'b.update(()=>{var _r=Cw();_r.setDirection(null);_r.clear()},' +
    '{discrete:!0,tag:["skip-dom-selection","input-draft-sync"]})}catch(_){}}' +
    'd=b._rootElement;d=d!==null&&d.contains(document.activeElement);' +
    'H0a(b,c,{skipDomSelection:!d});' +
    'if(_occ){try{var _json=hB(b.getEditorState().toJSON()),' +
    '_media=_prev?.media??jzd(_ref?.getMediaAttachments?.()??[]);' +
    '_st.dispatch(b1a({scope:_cid,draft:{editorStateJson:_json,media:_media}}))}catch(_){}}' +
    '_pr==="stacked"||_pr==="popover"?_ps&&_cl(_ps):_pr==="maximized"&&_st.dispatch(fu(!1));' +
    'return!0},[a,_st,_cl,_ps,_pr])};';

  if (!content.includes(target)) {
    console.error('[web-patch] WARNING: Side Question insert pattern (Wid) did not match in main.js');
    return [content, false];
  }

  content = content.replace(target, () => repl);
  console.log('[web-patch] Successfully patched Side Question insert (__agSideQuestionInsertPatch)');
  return [content, true];
}

function patchDesktopSwipe(content) {
  if (content.includes('__agDesktopSwipePatch')) {
    console.log('[web-patch] Desktop swipe patch already present in main.js');
    return [content, false];
  }

  const wzdTarget =
    'const UZd=1/3;function VZd(a,b){if(!(a<b.left+24||a>b.right-24)){var c=b.width*UZd;if(a<=b.left+c)return"left";if(a>=b.right-c)return"right"}}\n' +
    'function WZd(a){var b=Pk(a),c=(0,F.useRef)(null),d=(0,F.useRef)(null),f=(0,F.useCallback)(()=>{d.current!==null&&(clearTimeout(d.current),d.current=null)},[]),g=(0,F.useCallback)(()=>{f();c.current?.();c.current=null},[f]);(0,F.useEffect)(()=>()=>{g()},[g]);var h=(0,F.useCallback)(k=>{g();if(k.touches.length===1){var l=k.touches[0],m=k.currentTarget,n=l.target??k.target;if(n instanceof Element&&m.contains(n)&&(k=m.getBoundingClientRect(),!(k.width<=0))){var p=VZd(l.clientX,k);if(p&&(k=b.current[p])&&\n' +
    '!n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\')){var q=k.isOpen,r=q?p:p==="left"?"right":"left",t=r==="left"?-1:1,v=m.ownerDocument.defaultView??window,w=performance.now(),x=l.clientX,y=l.clientY,z=x,A=0,B=0,C=!1,D=!1,E=[{x,time:w}],G=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier&&T.target===l.target)return T}},I=()=>{var R=(z-x)*t;if(R>=64&&B-R<=24)return!0;if(A!==t)return!1;for(var S=performance.now();E.length>\n' +
    '1&&S-E[0].time>120;)E.shift();var T=E[0];S-=T.time;T=(z-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},J=()=>{var R=b.current[p];R&&R.isOpen===q&&R.setOpen(!q)},K=()=>{D=!0;d.current=null;J()},L=R=>{var S=performance.now(),T=R-z;T!==0&&(A=T>0?1:-1);z=R;E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();B=Math.max(B,(R-x)*t)},N=R=>{var S=R.touches.length===1?G(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();\n' +
    'else{if(!C){var T=S.clientX-x,V=S.clientY-y;if(Math.hypot(T,V)<11){performance.now()-w>450?g():T*t>0&&L(S.clientX);return}if(!(T=performance.now()-w>450||Math.abs(T)<=2*Math.abs(V)||(T<0?"left":"right")!==r||R.defaultPrevented))a:{for(T=n;T&&T!==m;T=T.parentElement){var W=window.getComputedStyle(T);if(W.touchAction!=="auto"&&W.touchAction!=="manipulation"&&!/pan-(x|left|right)/.test(W.touchAction)){T=!0;break a}if(T instanceof HTMLElement&&(W.overflowX==="auto"||W.overflowX==="scroll")){V=T.scrollWidth-\n' +
    'T.clientWidth;var X=W.direction==="rtl";W=X?-V:0;X=X?0:V;if(V>1&&(r==="left"?T.scrollLeft<X-1:T.scrollLeft>W+1)){T=!0;break a}}}T=!1}if(T){g();return}C=!0}R.cancelable&&R.preventDefault();L(S.clientX);R=(z-x)*t;R>=64&&B-R<=24?d.current===null&&(d.current=setTimeout(K,220)):f()}else g()},O=R=>{if(!G(R.touches)&&(g(),!D&&C)){var S=G(R.changedTouches);!S&&R.changedTouches.length>0||(S&&(S.clientX-z)*t>0&&L(S.clientX),I()&&J())}},P=R=>{G(R.touches)||g()},Q=()=>{D||g()};v.addEventListener("touchmove",\n' +
    'N,{passive:!1});v.addEventListener("touchend",O);v.addEventListener("touchcancel",P);v.addEventListener("contextmenu",Q,!0);c.current=()=>{v.removeEventListener("touchmove",N);v.removeEventListener("touchend",O);v.removeEventListener("touchcancel",P);v.removeEventListener("contextmenu",Q,!0)}}}}},[f,g,b]);return a.left||a.right?h:void 0};';

  // Resolve target side from swipe direction rather than edge thirds so swipes work from anywhere
  // across the screen interior while excluding the 24px outer strips to avoid Android system back.
  const wzdRepl =
    'const UZd=1/3;function VZd(a,b,c,d){var f=c.left&&(c.left.isOpen?d==="left":d==="right"),' +
    'g=c.right&&(c.right.isOpen?d==="right":d==="left");' +
    'return f&&g?a<b.left+b.width/2?"left":"right":f?"left":g?"right":void 0}\n' +
    'function WZd(a){/*__agDesktopSwipePatch*/var b=Pk(a),c=(0,F.useRef)(null),d=(0,F.useRef)(null),' +
    'f=(0,F.useCallback)(()=>{d.current!==null&&(clearTimeout(d.current),d.current=null)},[]),' +
    'g=(0,F.useCallback)(()=>{f();c.current?.();c.current=null},[f]);' +
    '(0,F.useEffect)(()=>()=>{g()},[g]);' +
    '(0,F.useEffect)(()=>{if(typeof window==="undefined"||typeof window.addEventListener!=="function")return;' +
    'var _om=k=>{if(k?.data?.type==="__ag_sidecar_swipe"&&k.data.direction==="right"&&' +
    'typeof k.origin==="string"&&/^https?:\\/\\/(localhost|127\\.0\\.0\\.1)(:\\d+)?$/i.test(k.origin)){' +
    'var _r=b.current.right;_r&&_r.isOpen&&_r.setOpen(!1)}};' +
    'window.addEventListener("message",_om);return()=>{window.removeEventListener("message",_om)}},[b]);' +
    'var h=(0,F.useCallback)(k=>{g();if(k.touches.length===1){var l=k.touches[0],m=k.currentTarget,n=l.target??k.target;' +
    'n instanceof Element||(n=n?.parentElement);' +
    'if(n instanceof Element&&m.contains(n)&&(k=m.getBoundingClientRect(),!(k.width<=0))){' +
    'var _doc=m.ownerDocument;' +
    'if(!(l.clientX<k.left+24||l.clientX>k.right-24)&&(b.current.left||b.current.right)&&' +
    '!n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\')&&' +
    '!(_doc&&_doc.querySelector(\'.agy-picker-backdrop,.agy-remote-backdrop,.agy-ga-backdrop,.agy-cat-backdrop,.agy-ai-backdrop,[role="dialog"][data-state="open"],[role="dialog"][data-open],[role="alertdialog"][data-state="open"],[role="alertdialog"][data-open],[role="menu"][data-open],[data-radix-popper-content-wrapper],[data-bottom-sheet-popup]\'))){' +
    'var p=void 0,q=!1,r="",t=0,_rc=k,v=_doc?.defaultView??window,w=performance.now(),' +
    'x=l.clientX,y=l.clientY,z=x,A=0,B=0,C=!1,D=!1,E=[{x,time:w}],' +
    'G=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier&&T.target===l.target)return T}},' +
    'I=()=>{var R=(z-x)*t;if(R>=64&&B-R<=24)return!0;if(A!==t)return!1;' +
    'for(var S=performance.now();E.length>1&&S-E[0].time>120;)E.shift();' +
    'var T=E[0];S-=T.time;T=(z-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},' +
    'J=()=>{var R=p?b.current[p]:void 0;R&&R.isOpen===q&&R.setOpen(!q)},' +
    'K=()=>{D=!0;d.current=null;J()},' +
    'L=R=>{var S=performance.now(),T=R-z;T!==0&&(A=T>0?1:-1);z=R;' +
    'E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));' +
    'for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();B=Math.max(B,(R-x)*t)},' +
    'N=R=>{var S=R.touches.length===1?G(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();' +
    'else{if(!C){var T=S.clientX-x,V=S.clientY-y;' +
    'if(Math.hypot(T,V)<11){performance.now()-w>450&&g();return}' +
    'var _dir=T<0?"left":"right",_side=VZd(x,_rc,b.current,_dir),_cfg=_side?b.current[_side]:void 0;' +
    'if(!_cfg||performance.now()-w>450||Math.abs(T)<=1.5*Math.abs(V)||R.defaultPrevented){g();return}' +
    'p=_side;q=_cfg.isOpen;r=_dir;t=r==="left"?-1:1;var _blk=!1;' +
    'a:{for(T=n;T&&T!==m;T=T.parentElement){var W=v.getComputedStyle(T);' +
    'if(W.touchAction!=="auto"&&W.touchAction!=="manipulation"&&!/pan-(x|left|right)/.test(W.touchAction)){_blk=!0;break a}' +
    'if(T instanceof HTMLElement&&(W.overflowX==="auto"||W.overflowX==="scroll")){V=T.scrollWidth-T.clientWidth;' +
    'var X=W.direction==="rtl";W=X?-V:0;X=X?0:V;' +
    'if(V>1&&(r==="left"?T.scrollLeft<X-1:T.scrollLeft>W+1)){_blk=!0;break a}}}}' +
    'if(_blk){g();return}C=!0}' +
    'R.cancelable&&R.preventDefault();L(S.clientX);R=(z-x)*t;' +
    'R>=64&&B-R<=24?d.current===null&&(d.current=setTimeout(K,220)):f()}else g()},' +
    'O=R=>{if(!G(R.touches)&&(g(),!D&&C)){var S=G(R.changedTouches);' +
    '!S&&R.changedTouches.length>0||(S&&(S.clientX-z)*t>0&&L(S.clientX),I()&&J())}},' +
    'P=R=>{G(R.touches)||g()},Q=()=>{D||g()};' +
    'v.addEventListener("touchmove",N,{passive:!1});v.addEventListener("touchend",O);' +
    'v.addEventListener("touchcancel",P);v.addEventListener("contextmenu",Q,!0);' +
    'c.current=()=>{v.removeEventListener("touchmove",N);v.removeEventListener("touchend",O);' +
    'v.removeEventListener("touchcancel",P);v.removeEventListener("contextmenu",Q,!0)}}}}},[f,g,b]);' +
    'return a.left||a.right?h:void 0};';

  const cdTarget = 'ob=WZd({left:!y||E||ca&&!k?void 0:{isOpen:k,setOpen:mb},right:!(y&&sa&&Kb)||jb||U&&k?void 0:{isOpen:ba,setOpen:Ya}})';
  const cdRepl = 'ob=WZd({left:!y||E||(ca||jb&&ba)&&!k?void 0:{isOpen:k,setOpen:mb},right:!(y&&sa&&Kb)||U&&k?void 0:{isOpen:ba,setOpen:Ya}})';

  const kdTarget =
    'F.createElement("div",{className:"absolute inset-0 bg-black/25 z-[5999] transition-opacity duration-300 motion-reduce:transition-none",' +
    'style:{opacity:c?0:1,pointerEvents:c?"none":"auto"},onClick:()=>{var g=f();g&&d(Mt({panelScope:g,isOpen:!1}))}})';
  const kdRepl =
    'F.createElement("div",{"data-testid":"side-panel-popover-backdrop",' +
    'className:"absolute inset-0 bg-black/25 z-[5999] transition-opacity duration-300 motion-reduce:transition-none",' +
    'style:{opacity:c?0:1,pointerEvents:c?"none":"auto"},onClick:()=>{var g=f();g&&d(Mt({panelScope:g,isOpen:!1}))}})';

  if (!content.includes(wzdTarget) || !content.includes(cdTarget) || !content.includes(kdTarget)) {
    console.error(`[web-patch] WARNING: Desktop swipe patterns did not match in main.js (wzd=${content.includes(wzdTarget)}, cd=${content.includes(cdTarget)}, kd=${content.includes(kdTarget)})`);
    return [content, false];
  }

  content = content.replace(wzdTarget, () => wzdRepl);
  content = content.replace(cdTarget, () => cdRepl);
  content = content.replace(kdTarget, () => kdRepl);
  console.log('[web-patch] Successfully patched Desktop Mode full-screen horizontal swipe (__agDesktopSwipePatch)');
  return [content, true];
}

function patchSettingsMenuSwipe(content) {
  if (content.includes('__agSettingsMenuSwipePatch')) {
    console.log('[web-patch] Settings menu swipe patch already present in main.js');
    return [content, false];
  }

  const dtcTarget =
    'function Dtc(){var a=cm(BF),b=cm(CF),c=cm(DF),d=cm(FF),f=JSON.stringify([a,b,c,d]),[g,h]=(0,F.useState)(null);' +
    'a=g===f;b=Hqc();return F.createElement(F.Fragment,null,' +
    'F.createElement("div",{className:"h-12 w-full bg-background flex items-center px-16 shrink-0 z-20"},' +
    'F.createElement("div",{className:"flex items-center gap-1.5 select-none"},' +
    'b.map((k,l,m)=>F.createElement(F.Fragment,{key:k},' +
    'F.createElement("span",{className:"text-sm font-medium text-muted-foreground"},k),' +
    'l<m.length-1&&F.createElement(dA,\n{name:"chevron_right",size:14,className:"text-muted-foreground/60 shrink-0"}))))),' +
    'F.createElement("button",{onClick:()=>{h(f)},className:"absolute top-2 left-4 z-30 p-1.5 rounded-md hover:bg-muted text-muted-foreground hover:text-foreground transition-colors","aria-label":"Open settings menu"},' +
    'F.createElement(dA,{name:"menu",size:20})),' +
    'a&&F.createElement(F.Fragment,null,' +
    'F.createElement("div",{className:"absolute inset-0 bg-black/45 z-40 transition-opacity animate-in fade-in",onClick:()=>{h(null)}}),\n' +
    'F.createElement("div",{className:"surface-opaque absolute left-0 top-0 bottom-0 w-[240px] bg-sidebar z-50 shadow-2xl flex flex-col animate-in slide-in-from-left duration-200"},' +
    'F.createElement("div",{className:"flex justify-end items-center px-4 py-2"},' +
    'F.createElement("button",{onClick:()=>{h(null)},className:"p-1 rounded hover:bg-muted text-muted-foreground hover:text-foreground"},' +
    'F.createElement(dA,{name:"close",size:16}))),' +
    'F.createElement("div",{className:"flex-1 overflow-hidden min-h-0"},F.createElement(Ctc,\nnull)))))};';

  const dtcRepl =
    'function Dtc(){/*__agSettingsMenuSwipePatch*/var a=cm(BF),b=cm(CF),c=cm(DF),d=cm(FF),f=JSON.stringify([a,b,c,d]),[g,h]=(0,F.useState)(null);' +
    'a=g===f;b=Hqc();' +
    'var _hr=(0,F.useRef)(null),_sr=(0,F.useRef)({open:a,key:f});_sr.current={open:a,key:f};' +
    '(0,F.useEffect)(()=>{var _root=_hr.current?.parentElement;if(!_root)return;' +
    'var _cl=null,_tm=null,' +
    '_ct=()=>{_tm!==null&&(clearTimeout(_tm),_tm=null)},' +
    '_rst=()=>{_ct();_cl?.();_cl=null},' +
    '_onS=k=>{_rst();if(!k.touches||k.touches.length!==1)return;' +
    'var l=k.touches[0],n=l.target??k.target;n instanceof Element||(n=n?.parentElement);' +
    'if(!(n instanceof Element&&_root.contains(n)))return;' +
    'var _rc=_root.getBoundingClientRect();if(_rc.width<=0)return;' +
    'var _onBtn=!!n.closest(\'[aria-label="Open settings menu"]\');' +
    'if(!_onBtn&&(l.clientX<_rc.left+24||l.clientX>_rc.right-24))return;' +
    'if(n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\'))return;' +
    'var _doc=_root.ownerDocument;' +
    'if(_doc&&_doc.querySelector(\'.agy-picker-backdrop,.agy-remote-backdrop,.agy-ga-backdrop,.agy-cat-backdrop,.agy-ai-backdrop,[role="alertdialog"][data-state="open"],[role="alertdialog"][data-open],[role="menu"][data-open],[data-radix-popper-content-wrapper],[data-bottom-sheet-popup]\'))return;' +
    'var q=_sr.current.open,r=q?"left":"right",t=q?-1:1,' +
    'v=_doc?.defaultView??window,w=performance.now(),' +
    'x=l.clientX,y=l.clientY,z=x,A=0,B=0,C=!1,D=!1,E=[{x,time:w}],' +
    'G=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier)return T}},' +
    'I=()=>{var R=(z-x)*t;if(R>=64&&B-R<=24)return!0;if(A!==t)return!1;' +
    'for(var S=performance.now();E.length>1&&S-E[0].time>120;)E.shift();' +
    'var T=E[0];S-=T.time;T=(z-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},' +
    'J=()=>{_sr.current.open===q&&h(q?null:_sr.current.key)},' +
    'K=()=>{D=!0;_tm=null;J()},' +
    'L=R=>{var S=performance.now(),T=R-z;T!==0&&(A=T>0?1:-1);z=R;' +
    'E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));' +
    'for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();B=Math.max(B,(R-x)*t)},' +
    'N=R=>{var S=R.touches.length===1?G(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();' +
    'else{if(!C){var T=S.clientX-x,V=S.clientY-y;' +
    'if(Math.hypot(T,V)<11){performance.now()-w>450&&_rst();return}' +
    'if(performance.now()-w>450||Math.abs(T)<=1.5*Math.abs(V)||(T<0?"left":"right")!==r||R.defaultPrevented){_rst();return}' +
    'var _blk=!1;' +
    'if(!_onBtn)a:{for(T=n;T&&T!==_root;T=T.parentElement){var W=v.getComputedStyle(T);' +
    'if(W.touchAction!=="auto"&&W.touchAction!=="manipulation"&&!/pan-(x|left|right)/.test(W.touchAction)){_blk=!0;break a}' +
    'if(T instanceof HTMLElement&&(W.overflowX==="auto"||W.overflowX==="scroll")){V=T.scrollWidth-T.clientWidth;' +
    'var X=W.direction==="rtl";W=X?-V:0;X=X?0:V;' +
    'if(V>1&&(r==="left"?T.scrollLeft<X-1:T.scrollLeft>W+1)){_blk=!0;break a}}}}' +
    'if(_blk){_rst();return}C=!0}' +
    'R.cancelable&&R.preventDefault();L(S.clientX);R=(z-x)*t;' +
    'R>=64&&B-R<=24?_tm===null&&(_tm=setTimeout(K,220)):_ct()}else _rst()},' +
    'O=R=>{if(!G(R.touches)&&(_rst(),!D&&C)){var S=G(R.changedTouches);' +
    '!S&&R.changedTouches.length>0||(S&&(S.clientX-z)*t>0&&L(S.clientX),I()&&J())}},' +
    'P=R=>{G(R.touches)||_rst()},Q=()=>{D||_rst()};' +
    'v.addEventListener("touchmove",N,{passive:!1});v.addEventListener("touchend",O);' +
    'v.addEventListener("touchcancel",P);v.addEventListener("contextmenu",Q,!0);' +
    '_cl=()=>{v.removeEventListener("touchmove",N);v.removeEventListener("touchend",O);' +
    'v.removeEventListener("touchcancel",P);v.removeEventListener("contextmenu",Q,!0)}};' +
    '_root.addEventListener("touchstart",_onS,{capture:!0,passive:!0});' +
    'return()=>{_rst();_root.removeEventListener("touchstart",_onS,{capture:!0})}},[]);' +
    'return F.createElement(F.Fragment,null,' +
    'F.createElement("div",{ref:_hr,className:"h-12 w-full bg-background flex items-center px-16 shrink-0 z-20"},' +
    'F.createElement("div",{className:"flex items-center gap-1.5 select-none"},' +
    'b.map((k,l,m)=>F.createElement(F.Fragment,{key:k},' +
    'F.createElement("span",{className:"text-sm font-medium text-muted-foreground"},k),' +
    'l<m.length-1&&F.createElement(dA,\n{name:"chevron_right",size:14,className:"text-muted-foreground/60 shrink-0"}))))),' +
    'F.createElement("button",{onClick:()=>{h(f)},className:"absolute top-2 left-4 z-30 p-1.5 rounded-md hover:bg-muted text-muted-foreground hover:text-foreground transition-colors","aria-label":"Open settings menu"},' +
    'F.createElement(dA,{name:"menu",size:20})),' +
    'a&&F.createElement(F.Fragment,null,' +
    'F.createElement("div",{"data-testid":"settings-menu-backdrop",className:"absolute inset-0 bg-black/45 z-40 transition-opacity animate-in fade-in",onClick:()=>{h(null)}}),\n' +
    'F.createElement("div",{"data-testid":"settings-menu-drawer",className:"surface-opaque absolute left-0 top-0 bottom-0 w-[240px] bg-sidebar z-50 shadow-2xl flex flex-col animate-in slide-in-from-left duration-200"},' +
    'F.createElement("div",{className:"flex justify-end items-center px-4 py-2"},' +
    'F.createElement("button",{onClick:()=>{h(null)},className:"p-1 rounded hover:bg-muted text-muted-foreground hover:text-foreground"},' +
    'F.createElement(dA,{name:"close",size:16}))),' +
    'F.createElement("div",{className:"flex-1 overflow-hidden min-h-0"},F.createElement(Ctc,\nnull)))))};';

  if (!content.includes(dtcTarget)) {
    console.error('[web-patch] WARNING: Settings menu pattern (Dtc) did not match in main.js');
    return [content, false];
  }

  content = content.replace(dtcTarget, () => dtcRepl);
  console.log('[web-patch] Successfully patched Settings menu drawer swipe (__agSettingsMenuSwipePatch)');
  return [content, true];
}

function verifyPatchedContent(content) {
  const checks = [
    // Appearance
    ['appearance:desktop_mode', content.includes('Desktop Mode') && content.includes('ag_desktop_mode')],
    ['appearance:no_legacy_ai_models', !content.includes('AI Models & API Keys')],
    ['appearance:no_legacy_catalogue', !content.includes('Skills & Plugins Catalogue')],
    // Voice input
    ['voice_input:has_microphone', content.includes('window.__agVoiceBridge?.hasMicrophone?.()')],
    ['voice_input:native_mic_bypass', content.includes('window.__agVoiceBridge?.shouldUseNativeMic?.()')],
    // Onboarding layout & mobile non-sandboxed terminal defaults
    [
      'onboarding:card_1',
      content.includes('className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-full max-w-[440px] box-border max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-center gap-4 mb-4"'),
    ],
    [
      'onboarding:card_2',
      content.includes('className:"w-full max-w-[440px] box-border min-h-0 max-h-full flex flex-col overflow-hidden p-6"'),
    ],
    ['onboarding:card_3', content.includes('className:"w-full max-w-[440px] box-border p-6"')],
    ['onboarding:no_enableTerminalSandbox_true', !content.includes('enableTerminalSandbox:!0')],
    ['onboarding:no_sandboxMode_true', !content.includes('sandboxMode:!0')],
    ['onboarding:enableTerminalSandbox_false', content.includes('enableTerminalSandbox:!1,cascadeAutoExecutionPolicy:')],
    ['onboarding:default_sandboxMode_false', content.includes('default:return{sandboxMode:!1,autoExecutionPolicy:')],
    // MCP & Plugins fallback
    ['mcp_plugins_fallback', content.includes('__agMcpPluginsFallback')],
    // Voice mode AudioWorklet
    ['voice_mode_worklet', content.includes('__agVoiceMicWorkletPatch')],
    // Remote projects startup (all required v2.38 sub-patches)
    ['remote_startup:ui_flag', content.includes('__agRemoteStartupPatch')],
    [
      'remote_startup:all_flags',
      content.includes('for(var _f of["enable-audio-transcription","enable-remote-ai","enable-github-decorator","enable-voice-relay"])'),
    ],
    ['remote_startup:mendel_retry', content.includes('__agMendelRetried')],
    // Agent state stream resync
    ['agent_stream_resync', content.includes('__agStreamResyncPatch')],
    // Composer '+' button IME conflict fix
    ['composer_plus:marker', content.includes('__agComposerPlusPatch')],
    ['composer_plus:button_type', content.includes('"type":"button","aria-label":"Add context"')],
    // Default project directory
    ['default_project_dir:open', content.includes('__agDefaultProjectDirPatch')],
    ['default_project_dir:picker_guard', content.includes('var _agInit=')],
    // Mobile Project Settings
    ['mobile_project_settings:tec', content.includes('__agMobileProjectSettingsPatch')],
    [
      'mobile_project_settings:switch',
      content.includes('case "Project General":case "Project Folders":case "Project Agent":'),
    ],
    ['mobile_project_settings:xec', content.includes('_agPid=')],
    // Remote avatar spacer
    ['remote_avatar_spacer', content.includes('__agRemoteAvatarSpacerPatch')],
    // Google accounts quota hooks
    ['google_accounts_hooks', content.includes('__agGoogleAccountsPatch')],
    // Desktop portrait UX (all 10 sub-patches)
    ['desktop_portrait:sb', content.includes('__agDesktopPortraitPatch')],
    [
      'desktop_portrait:aux',
      content.includes('{runtimeGating:{host:[Aj.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}}'),
    ],
    [
      'desktop_portrait:touch',
      content.includes('{runtimeGating:{host:[Aj.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}'),
    ],
    [
      'desktop_portrait:tic',
      content.includes('p=cm(FF);var _agNarrow=GZb()<1;g=g.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow;'),
    ],
    [
      'desktop_portrait:yic',
      content.includes('_agNarrow=GZb()<1,m=k.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow,'),
    ],
    [
      'desktop_portrait:vO',
      content.includes('function vO({children:a,open:b,onOpenChange:c,handle:d,ownsHighlight:f=!1,onHighlightExit:g,searchQuery:h,onSearchQueryChange:k}){var _agNarrowMenu=GZb()<2,l=$N()||(_agNarrowMenu&&uM()),'),
    ],
    [
      'desktop_portrait:wO',
      content.includes('function wO({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(tO),_agNarrowMenu=GZb()<2,k=$N()||(_agNarrowMenu&&uM());'),
    ],
    [
      'desktop_portrait:gDd',
      content.includes('var gDd=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=GZb()<2,c=$N()||(_agNarrowMenu&&uM()),'),
    ],
    ['desktop_portrait:smd', content.includes('__agComposerMenusPatch')],
    [
      'desktop_portrait:gkd',
      content.includes('F.createElement(xO,\n{side:b,align:"end",offset:6,finalFocus:!1,"data-testid":"permissions-menu",'),
    ],
    // Customizations store bridge
    ['customizations_store_bridge', content.includes('__agCustomizationsStorePatch')],
    // External & large file open (Dad, vpd sig, vpd body, c1, c2)
    ['external_file_open:Dad', content.includes('__agOpenExternalFilePatch')],
    ['external_file_open:vpd_sig', content.includes('__agOpenLargeFilePatch')],
    [
      'external_file_open:vpd_body',
      content.includes('_canOpen&&F.createElement("button",{type:"button",className:"mt-4 px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer"'),
    ],
    [
      'external_file_open:vpd_c1',
      content.includes('F.createElement(vpd,{fileContents:q,fileUri:a,\ncustomNotFoundView:d,'),
    ],
    [
      'external_file_open:vpd_c2',
      content.includes('F.createElement(vpd,{fileContents:{type:"error",error:l,vmNotRunning:m==="VmNotRunning"},fileUri:a,'),
    ],
    // Terminal NOT_FOUND guard
    ['terminal_not_found', content.includes('__agTerminalNotFoundPatch')],
    // Hybrid models (both cmd & locked ZCd)
    ['hybrid_models:cmd', content.includes('__agHybridModelsPatch')],
    [
      'hybrid_models:locked_ZCd',
      content.includes('function ZCd(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||jV(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)'),
    ],
    // Hybrid orchestrator (all 7 sub-patch groups / 11 targets)
    ['hybrid_orchestrator:rb', content.includes('var _eo=["none","minimal","low","medium","high","xhigh","max"],')],
    ['hybrid_orchestrator:sb', content.includes('a.some(o=>o?.modelId?.includes("::effort=")))&&(b=Ukc(a,b||{}))')],
    [
      'hybrid_orchestrator:isVisible',
      content.includes('isVisible(a){if(a==="orchestratorModel"||a==="orchestratorExecutorModel")return!0;'),
    ],
    [
      'hybrid_orchestrator:kV',
      content.includes('var _go=a.filter(g=>g&&g.modelId&&g.modelId.indexOf("agy-byok::")!==0);return _go.length>0?_pb(_go):(a.length>0?_pb(a):void 0)}'),
    ],
    ['hybrid_orchestrator:mV', content.includes('__agHybridOrchestratorPatch')],
    [
      'hybrid_orchestrator:Slc',
      content.includes('var Slc=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>'),
    ],
    ['hybrid_orchestrator:Rlc', content.includes('window.__agOrchestratorBridge=_br;')],
    [
      'hybrid_orchestrator:QCd_ctx',
      content.includes('orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:t,contextWindow:v}=rV()'),
    ],
    ['hybrid_orchestrator:QCd_memo', content.includes('Z=_agHybOn?"Hybrid":"Orchestrator",')],
    [
      'hybrid_orchestrator:XCd_ctx',
      content.includes('orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=rV()'),
    ],
    ['hybrid_orchestrator:XCd_row', content.includes('hybridMeta:_agHybMeta,')],
    // Side Question insert
    ['side_question_insert', content.includes('__agSideQuestionInsertPatch')],
    // Desktop swipe (wzd, cd, kd)
    ['desktop_swipe:wzd', content.includes('__agDesktopSwipePatch')],
    [
      'desktop_swipe:cd',
      content.includes('ob=WZd({left:!y||E||(ca||jb&&ba)&&!k?void 0:{isOpen:k,setOpen:mb},right:!(y&&sa&&Kb)||U&&k?void 0:{isOpen:ba,setOpen:Ya}})'),
    ],
    ['desktop_swipe:kd', content.includes('"data-testid":"side-panel-popover-backdrop"')],
    // Settings menu swipe
    ['settings_menu_swipe:marker', content.includes('__agSettingsMenuSwipePatch')],
    ['settings_menu_swipe:backdrop', content.includes('"data-testid":"settings-menu-backdrop"')],
    ['settings_menu_swipe:drawer', content.includes('"data-testid":"settings-menu-drawer"')],
    // Negative / regression guards
    ['guard:no_drag_folders', !content.includes('__agDragFoldersPatch')],
    ['guard:move_conversation_disabled', content.includes('moveConversationToProject:{feature:{enabled:!1}')],
  ];
  return checks.filter(([, ok]) => !ok).map(([name]) => name);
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
    patchHybridOrchestrator,
    patchSideQuestionInsert,
    patchDesktopSwipe,
    patchSettingsMenuSwipe,
  ]) {
    const [next, mod] = fn(content);
    content = next;
    if (mod) changed = true;
  }

  const failed = verifyPatchedContent(content);
  if (failed.length > 0) {
    throw new Error(`Verification failed for ${failed.length} check(s): ${failed.join(', ')}`);
  }

  if (changed) fs.writeFileSync(filePath, content, 'utf8');
  console.log('[web-patch] Successfully patched main.js via node');
}

const target = process.argv[2] || path.join(__dirname, 'main.js');
patchMain(target);
