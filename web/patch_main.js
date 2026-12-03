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
    'var _isByok=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||(typeof o.value==="number"&&o.value>=2500&&o.value<=2649)));' +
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

  const lockedTarget =
    'function $ld(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||WW(d)?!0:(b.push(d),!1))})),locked:b}}';
  const lockedRepl =
    'function $ld(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||WW(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)||(typeof d.value==="number"&&d.value>=2500&&d.value<=2649)?!0:(b.push(d),!1))})),locked:b}}';
  if (content.includes(lockedTarget)) {
    content = content.replace(lockedTarget, lockedRepl);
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

  const rbTarget = 'for(let [r,t]of d)c.byOption.set(t,{groupKey:b,effort:r})}QW.set(a,c);return a}}';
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
    'a.set(_gk,_d);p$b.set(_d,_l);c.groupsByKey.set(_gk,{displayName:_dn,byEffort:_d,labels:_q,defaultEffort:_de});' +
    'c.groupsByDisplayName.set(_dn,c.groupsByDisplayName.has(_dn)?null:_gk);' +
    'for(let [_ef,_hit]of _be){c.byModelId.has(_hit[0])||c.byModelId.set(_hit[0],{groupKey:_gk,effort:_ef});c.byOption.set(_hit[1],{groupKey:_gk,effort:_ef})}}' +
    'QW.set(a,c);return a}}';
  const sbTarget = 'var s$b=(a,b)=>{if(a.length===0)return new Map;if(b&&Object.keys(b).length>0&&(b=r$b(a,b)))return b;';
  const sbRepl = 'var s$b=(a,b)=>{if(a.length===0)return new Map;if(((b&&Object.keys(b).length>0)||a.some(o=>o?.modelId?.includes("::effort=")))&&(b=r$b(a,b||{})))return b;';
  if (content.includes(rbTarget) && content.includes(sbTarget)) {
    content = content.replace(rbTarget, rbRepl).replace(sbTarget, sbRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: r$b/s$b pattern did not match in main.js');
  }

  const visTarget = 'isVisible(a){var b=this.config[a];return b?Rj(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}';
  const visRepl = 'isVisible(a){if(a==="orchestratorModel"||a==="orchestratorExecutorModel")return!0;var b=this.config[a];return b?Rj(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}';
  if (content.includes(visTarget)) {
    content = content.replace(visTarget, visRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: isVisible pattern did not match in main.js');
  }

  const xwTarget =
    'function XW(a,b,c=YW){var d=f=>(f.modelId?C$b.exec(f.modelId)?.[1]:void 0)??PW(f)?.effort??"";for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(C$b,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>F$b.indexOf(d(h))>F$b.indexOf(d(g))?h:g)}';
  const xwRepl =
    'function XW(a,b,c=YW){var d=f=>(f.modelId?C$b.exec(f.modelId)?.[1]:void 0)??PW(f)?.effort??"",_pb=l=>l.find(g=>d(g)==="high")??l.find(g=>d(g)==="medium")??l.reduce((g,h)=>F$b.indexOf(d(h))>F$b.indexOf(d(g))?h:g);for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(C$b,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>F$b.indexOf(d(h))>F$b.indexOf(d(g))?h:g);var _go=a.filter(g=>g&&g.modelId&&g.modelId.indexOf("agy-byok::")!==0);return _go.length>0?_pb(_go):(a.length>0?_pb(a):void 0)}';
  const zwTarget =
    'function ZW(a,b,c=YW){var d=new Set(b==="orchestrator"?c.orchestrators:c.executors);return a.filter(f=>!f.disabled&&!f.isCustom&&f.value!==G.Model.UNSPECIFIED&&!WW(f)&&f.modelId!==void 0&&d.has(f.modelId.replace(C$b,"")))}';
  const zwRepl =
    'function ZW(a,b,c=YW){/*__agHybridOrchestratorPatch*/var d=new Set(b==="orchestrator"?c.orchestrators:c.executors),_isB=f=>f.modelId.indexOf("agy-byok::")===0,_ok=a.filter(f=>!f.disabled&&f.value!==G.Model.UNSPECIFIED&&!WW(f)&&f.modelId!==void 0&&(_isB(f)||!f.isCustom)),_gm=[],_ge=[],_bm=[];for(let f of _ok){if(_isB(f))_bm.push(f);else if(d.size===0||d.has(f.modelId.replace(C$b,"")))_gm.push(f);else _ge.push(f)}return[..._gm,..._ge,..._bm]}';
  if (content.includes(xwTarget) && content.includes(zwTarget)) {
    content = content.replace(xwTarget, xwRepl).replace(zwTarget, zwRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: XW/ZW pattern did not match in main.js');
  }

  const xbTarget =
    'var X$b=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l})=>{var m=mHb();(0,F.useContext)(U$b);var n=t=>{if(l!==void 0)a:switch(t){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${t}`);}},p=t=>t?SW(t,b)??TW(t,b)?.base:void 0,q=p(c),r=p(d);return F.createElement(F.Fragment,null,g&&F.createElement(F.Fragment,null,F.createElement(xQ,{"data-testid":"orchestrator-picker-default",\n' +
    'selected:g.selected,onClick:t=>{n("default",t.currentTarget);g.onPick();m()}},F.createElement("span",{className:"truncate"},"Default (Gemini Pro)")),a.length>0&&F.createElement(BQ,null)),a.map(t=>{if(t.kind==="model"||k){var v=t.kind==="family"&&d!==void 0&&r===t.groupKey;let z=t.kind==="family"?v?d:t.group.byEffort.get(u$b(b,k?void 0:c,t.groupKey)??t.group.efforts[0])??t.group.byEffort.get(t.group.efforts[0]):t.option;if(!z)return null;v=t.kind==="family"?t.groupKey:t.option.value;let A=t.kind===\n' +
    '"family"?t.group.base:k?D$b(t.option,b,!0):t.option.label;return F.createElement(xQ,{key:v,"data-testid":"orchestrator-picker-row","data-model-label":A,selected:t.kind==="family"?q===t.groupKey:t.option.value===c?.value,onClick:B=>{n("model",B.currentTarget);f(z);m()}},F.createElement("span",{className:"truncate"},A))}var w=t.group;t=t.groupKey;v=q===t;var x=u$b(b,c,t)??w.efforts[0],y=z=>{var A=w.byEffort.get(z);return A?UW(z,b,A):z};return F.createElement(EQ,{key:t,title:w.base},F.createElement(FQ,\n' +
    '{selected:v,"data-testid":"orchestrator-picker-row","data-model-base":w.base,onDesktopClick:()=>{var z=w.byEffort.get(x);z&&(n("model"),f(z),m())}},F.createElement("span",{className:"truncate text-left"},w.base),F.createElement("span",{className:"shrink-0 opacity-70"},y(x))),F.createElement(wQ,{side:"right",align:"start",collisionBoundary:h,className:"min-w-40"},F.createElement(zQ,{value:v?x:"",onValueChange:z=>{if(z=w.byEffort.get(z))n("effort_level"),f(z),m()}},w.efforts.map(z=>F.createElement(AQ,\n' +
    '{key:z,value:z},F.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":z},y(z)))))))}))};';
  const xbRepl =
    'var X$b=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>{var m=mHb();(0,F.useContext)(U$b);var n=t=>{if(l!==void 0)a:switch(t){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${t}`);}},p=t=>t?SW(t,b)??TW(t,b)?.base:void 0,q=p(c),r=p(d),' +
    '_hideByok=!!(_hm&&!_hm.enabled),_showHyb=!!(_hm&&_hm.enabled),' +
    '_hp=_showHyb?p(_hm.plannerOpt):void 0,_hpVal=_showHyb?_hm.plannerOpt?.value:void 0,' +
    '_he=_showHyb?(_hm.executorGroupKey??p(_hm.executorOpt)):void 0,_heVal=_showHyb?_hm.executorOpt?.value:void 0,' +
    '_roleTag=(isP,isE)=>isP||isE?F.createElement("span",{className:"shrink-0 text-[10px] font-semibold px-1.5 py-0.5 rounded-full "+(isP?"bg-blue-500/15 text-blue-600 dark:text-blue-400":"bg-emerald-500/15 text-emerald-600 dark:text-emerald-400")},isP&&isE?"Plan+Exec":(isP?"Planner":"Executor")):null,' +
    '_isB=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||(typeof o.value==="number"&&o.value>=2500&&o.value<=2649))),' +
    '_isBR=t=>t.kind==="model"?_isB(t.option):[...t.group.byEffort.values()].some(_isB),' +
    '_gR=[],_bR=[];a.forEach(t=>{(_isBR(t)?_bR:_gR).push(t)});' +
    'var _rr=t=>{if(t.kind==="model"||k){var v=t.kind==="family"&&d!==void 0&&r===t.groupKey;let z=t.kind==="family"?v?d:t.group.byEffort.get(u$b(b,k?void 0:c,t.groupKey)??t.group.efforts[0])??t.group.byEffort.get(t.group.efforts[0]):t.option;if(!z)return null;v=t.kind==="family"?t.groupKey:t.option.value;let A=t.kind==="family"?t.group.base:k?D$b(t.option,b,!0):t.option.label;let _ib=_isB(z),_isP=_showHyb&&(t.kind==="family"?_hp===t.groupKey:t.option.value===_hpVal),_isE=_showHyb&&(t.kind==="family"?_he===t.groupKey:t.option.value===_heVal),_rt=_roleTag(_isP,_isE);return F.createElement(xQ,{key:v,"data-testid":"orchestrator-picker-row","data-model-label":A,className:(_ib||_rt)?"justify-between gap-2":void 0,selected:t.kind==="family"?q===t.groupKey:t.option.value===c?.value,onClick:B=>{n("model",B.currentTarget);f(z);m()}},F.createElement("span",{className:"truncate"},A),(_ib||_rt)&&F.createElement("span",{className:"shrink-0 inline-flex items-center gap-1"},_rt,_ib&&F.createElement("span",{className:"text-[10px] px-1 rounded border opacity-65"},"API Key")))}var w=t.group;t=t.groupKey;v=q===t;var x=u$b(b,c,t)??w.efforts[0],y=z=>{var A=w.byEffort.get(z);return A?UW(z,b,A):z},_isP=_showHyb&&_hp===t,_isE=_showHyb&&_he===t,_rt=_roleTag(_isP,_isE);return F.createElement(EQ,{key:t,title:w.base},F.createElement(FQ,{selected:v,"data-testid":"orchestrator-picker-row","data-model-base":w.base,onDesktopClick:()=>{var z=w.byEffort.get(x);z&&(n("model"),f(z),m())}},F.createElement("span",{className:"truncate text-left"},w.base),F.createElement("span",{className:"shrink-0 opacity-70"},y(x)),_rt),F.createElement(wQ,{side:"right",align:"start",collisionBoundary:h,className:"min-w-40"},F.createElement(zQ,{value:v?x:"",onValueChange:z=>{if(z=w.byEffort.get(z))n("effort_level"),f(z),m()}},w.efforts.map(z=>F.createElement(AQ,{key:z,value:z},F.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":z},y(z)))))))};' +
    'return F.createElement(F.Fragment,null,' +
    '_showHyb&&F.createElement("div",{className:"mx-1.5 my-1 px-2 py-1.5 rounded-md border text-[11px] leading-tight bg-emerald-500/10 border-emerald-500/30"},F.createElement("div",{className:"flex items-center justify-between gap-2 font-semibold"},F.createElement("span",null,"Hybrid Orchestrator"),F.createElement("span",{className:"text-[10px] px-1.5 py-0.5 rounded-full bg-emerald-500/20 text-emerald-600 dark:text-emerald-400"},"ON")),F.createElement("div",{className:"opacity-80 truncate mt-0.5"},"Planner: ",_hm.plannerLabel),F.createElement("div",{className:"opacity-80 truncate"},"Executor: ",_hm.executorLabel)),' +
    'g&&F.createElement(F.Fragment,null,F.createElement(xQ,{"data-testid":"orchestrator-picker-default",selected:g.selected,onClick:t=>{n("default",t.currentTarget);g.onPick();m()}},F.createElement("span",{className:"truncate"},"Default (Gemini Pro)")),(_gR.length>0||(!_hideByok&&_bR.length>0))&&F.createElement(BQ,null)),' +
    '(!_hideByok&&_bR.length>0)?F.createElement(F.Fragment,null,_gR.length>0&&F.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},"Google Account"),_gR.map(_rr),_gR.length>0&&F.createElement(BQ,null),F.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},"Custom API Key"),_bR.map(_rr)):_gR.map(_rr))};';
  if (content.includes(xbTarget)) {
    content = content.replace(xbTarget, xbRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: X$b pattern did not match in main.js');
  }

  const wbTarget =
    'W$b=a=>{var b=a.setSelectedModel,c=rk(),d=c.get("inputComponent")?.showModelUsage===!0,f=c.get("models")?.hideThinkingEffort===!0;c=a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}};var g=c.isBestOfNEnabled,h=L$b(a.modelSorts),k=a.userStatus?.cascadeModelConfigData?.groupedModels,l=(0,F.useMemo)(()=>s$b(a.modelOptions,k),[a.modelOptions,\n' +
    'k]),m=N$b(a.orchestratorPick),n=J$b(m),p=(0,F.useMemo)(()=>m?ZW(a.modelOptions,"orchestrator",n):R$b,[m,a.modelOptions,n]),q=(0,F.useMemo)(()=>m?ZW(a.modelOptions,"executor",n):R$b,[m,a.modelOptions,n]),r=p.length>0,t=(0,F.useMemo)(()=>XW(p,"orchestrator",n),[p,n]),v=(0,F.useMemo)(()=>p.length>0?s$b(p,k):Q$b,[p,k]),w=(0,F.useMemo)(()=>g?h:h.map(x=>{if(f)var y=z$b(x.options,l);else{var z=x.options;y=QW.has(l);let A=new Set,B=[];for(let C of z){z=SW(C,l);let D=z!==void 0?l.get(z):void 0;z===void 0||\n' +
    '!D||D.size<2?B.push(C):A.has(z)||(A.add(z),B.push(y&&C.disabled?D.values().next().value??C:C))}y=B}return{...x,options:r?I$b(y):y}}),[h,l,f,r,g]);return F.createElement(T$b.Provider,{value:{...a,setSelectedModel:b,customModels:a.customModels??[],supportsCustomModels:a.supportsCustomModels??!1,showCustomModelHeader:a.showCustomModelHeader??!1,isModelListLoading:a.isModelListLoading??!1,groups:w,effortIndex:l,hideThinkingEffort:f,orchestratorPlanners:p,orchestratorExecutors:q,orchestratorPlannerIndex:v,\n' +
    'orchestratorDefaultPlanner:t,bestOfNConfig:c}},d&&F.createElement(S$b,{open:a.open}),a.children)};';
  const wbRepl =
    'W$b=a=>{var b=a.setSelectedModel,c=rk(),d=c.get("inputComponent")?.showModelUsage===!0,f=c.get("models")?.hideThinkingEffort===!0;c=a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}};var g=c.isBestOfNEnabled,h=L$b(a.modelSorts),k=a.userStatus?.cascadeModelConfigData?.groupedModels,l=(0,F.useMemo)(()=>s$b(a.modelOptions,k),[a.modelOptions,\n' +
    'k]),m=N$b(a.orchestratorPick),n=J$b(m),p=(0,F.useMemo)(()=>m?ZW(a.modelOptions,"orchestrator",n):R$b,[m,a.modelOptions,n]),q=(0,F.useMemo)(()=>m?ZW(a.modelOptions,"executor",n):R$b,[m,a.modelOptions,n]),r=p.length>0,t=(0,F.useMemo)(()=>XW(p,"orchestrator",n),[p,n]),v=(0,F.useMemo)(()=>p.length>0?s$b(p,k):Q$b,[p,k]),' +
    '[_agHybTick,_setAgHybTick]=(0,F.useState)(0),' +
    '_agMl=(0,F.useContext)(Ml),_agPVal=Ul("orchestratorModel",!0)??G.Model.UNSPECIFIED,_agEVal=Ul("orchestratorExecutorModel",!0)??G.Model.UNSPECIFIED,' +
    '_agPlanners=(p&&p.length>0)?p:(a.modelOptions||[]).filter(o=>!o.disabled&&o.value!==G.Model.UNSPECIFIED&&!WW(o)&&o.modelId),' +
    '_agExecutors=(q&&q.length>0)?q:_agPlanners,_agOrchOpt=E$b(a.modelOptions||[]),' +
    '_agEffP=(_agPVal!==G.Model.UNSPECIFIED?_agPlanners.find(o=>o.value===_agPVal):void 0)||t||_agPlanners[0],' +
    '_agEffE=(_agEVal!==G.Model.UNSPECIFIED?_agExecutors.find(o=>o.value===_agEVal):void 0)||XW(_agExecutors,"executor",n)||_agExecutors[0],' +
    '_agHybCfg=(()=>{try{var _r=localStorage.getItem("agy_hybrid_orchestrator_v1");return _r?JSON.parse(_r):null}catch(_){return null}})(),' +
    '_agIsBOpt=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||(typeof o.value==="number"&&o.value>=2500&&o.value<=2649))),' +
    '_agHybOn=(_agHybCfg&&typeof _agHybCfg.enabled==="boolean")?_agHybCfg.enabled:((_agPVal!==G.Model.UNSPECIFIED&&_agIsBOpt(_agEffP))||(_agEVal!==G.Model.UNSPECIFIED&&_agIsBOpt(_agEffE))),' +
    'w=(0,F.useMemo)(()=>g?h:h.map(x=>{if(f)var y=z$b(x.options,l);else{var z=x.options;y=QW.has(l);let A=new Set,B=[];for(let C of z){z=SW(C,l);let D=z!==void 0?l.get(z):void 0;z===void 0||\n' +
    '!D||D.size<2?B.push(C):A.has(z)||(A.add(z),B.push(y&&C.disabled?D.values().next().value??C:C))}y=B}return{...x,options:r?I$b(y):y}}),[h,l,f,r,g]);' +
    '(0,F.useEffect)(()=>{var _h=()=>_setAgHybTick(x=>x+1);window.addEventListener("agy:hybrid-orch-changed",_h);return()=>window.removeEventListener("agy:hybrid-orch-changed",_h)},[]);' +
    '(0,F.useEffect)(()=>{var _br={getState:()=>{var fmt=o=>{var _gk=SW(o,l)||"",_tw=TW(o,l),_vb=v$b(o,l),_ef=_vb&&_vb.effort?_vb.effort:"",_efL=_ef?UW(_ef,l,o):"",_def=_gk?(u$b(l,void 0,_gk)||""):"";return{value:o.value,modelId:o.modelId||"",label:o.label||o.modelId||String(o.value),isByok:!!(o.modelId&&o.modelId.indexOf("agy-byok::")===0),tagTitle:o.tagTitle||"",disabled:!!o.disabled,groupKey:_gk,baseName:_tw?_tw.base:(_vb?_vb.name:(o.label||o.modelId||String(o.value))),effort:_ef,effortLabel:_efL,defaultEffort:_def}};return{available:!!_agOrchOpt,isOrchestratorSelected:!!WW(a.selectedModel),hybridEnabled:!!_agHybOn,savedHybrid:_agHybCfg,selectedModelLabel:a.selectedModel?.label||"",orchestratorOption:_agOrchOpt?fmt(_agOrchOpt):null,plannerValue:_agPVal,executorValue:_agEVal,effectivePlanner:_agEffP?fmt(_agEffP):null,effectiveExecutor:_agEffE?fmt(_agEffE):null,planners:_agPlanners.map(fmt),executors:_agExecutors.map(fmt)}},' +
    'setModels:async(pv,ev)=>{var st=_agMl?.getState?.();if(!st)return!1;pv=typeof pv==="number"?pv:G.Model.UNSPECIFIED;ev=typeof ev==="number"?ev:G.Model.UNSPECIFIED;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:pv,orchestratorExecutorModel:ev});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",pv);await st.setPrefValue("orchestratorExecutorModel",ev);return!0}return!1},' +
    'setDefault:async()=>{var st=_agMl?.getState?.();if(!st)return!1;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:G.Model.UNSPECIFIED,orchestratorExecutorModel:G.Model.UNSPECIFIED});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",G.Model.UNSPECIFIED);await st.setPrefValue("orchestratorExecutorModel",G.Model.UNSPECIFIED);return!0}return!1},' +
    'selectOrchestrator:()=>{if(_agOrchOpt&&typeof b==="function"){b(_agOrchOpt);try{a.orchestratorPick?.select?.(G.Model.UNSPECIFIED)}catch(_){}return!0}return!1},' +
    'setHybridEnabled:async(en,pv,ev)=>{var cur=null;try{var r0=localStorage.getItem("agy_hybrid_orchestrator_v1");cur=r0?JSON.parse(r0):null}catch(_){}var ok=!1;if(en){var np=typeof pv==="number"?pv:(_agPVal!==G.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0));var ne=typeof ev==="number"?ev:(_agEVal!==G.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0));try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!0,plannerValue:np,executorValue:ne}))}catch(_){}ok=await _br.setModels(np,ne);_br.selectOrchestrator()}else{var sp=_agPVal!==G.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0);var se=_agEVal!==G.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0);try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!1,plannerValue:sp,executorValue:se}))}catch(_){}ok=await _br.setDefault();if(WW(a.selectedModel)&&(a.selectedModel.modelId==="gemini-pro-orchestrator-hybrid"||a.selectedModel.tagTitle==="Hybrid")&&typeof b==="function"){var _gf=_agPlanners.find(o=>!_agIsBOpt(o))||_agPlanners[0];if(_gf)b(_gf)}}try{window.dispatchEvent(new CustomEvent("agy:hybrid-orch-changed"))}catch(_){}return ok}};window.__agOrchestratorBridge=_br;try{window.dispatchEvent(new CustomEvent("agy:orchestrator-bridge-ready"))}catch(_){}return()=>{if(window.__agOrchestratorBridge===_br)delete window.__agOrchestratorBridge}},[a.selectedModel,_agOrchOpt,_agPVal,_agEVal,_agPlanners,_agExecutors,_agEffP,_agEffE,_agHybOn,t,n,_agMl,b,l,_agHybTick]);' +
    'return F.createElement(T$b.Provider,{value:{...a,setSelectedModel:b,customModels:a.customModels??[],supportsCustomModels:a.supportsCustomModels??!1,showCustomModelHeader:a.showCustomModelHeader??!1,isModelListLoading:a.isModelListLoading??!1,groups:w,effortIndex:l,hideThinkingEffort:f,orchestratorPlanners:p,orchestratorExecutors:q,orchestratorPlannerIndex:v,\n' +
    'orchestratorDefaultPlanner:t,orchestratorExecutorValue:_agEVal,orchestratorExecutorOpt:_agEffE,hybridOrchEnabled:!!_agHybOn,bestOfNConfig:c}},d&&F.createElement(S$b,{open:a.open}),a.children)};';
  if (content.includes(wbTarget)) {
    content = content.replace(wbTarget, wbRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: W$b pattern did not match in main.js');
  }

  const rldCtxTarget = 'var Rld=F.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {selectedModel:g,bestOfNConfig:h,effortIndex:k,hideThinkingEffort:l,orchestratorPlanners:m,orchestratorExecutors:n,orchestratorPlannerIndex:p,orchestratorDefaultPlanner:q,orchestratorPick:r,contextWindow:t}=aX()';
  const rldCtxRepl = 'var Rld=F.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {selectedModel:g,bestOfNConfig:h,effortIndex:k,hideThinkingEffort:l,orchestratorPlanners:m,orchestratorExecutors:n,orchestratorPlannerIndex:p,orchestratorDefaultPlanner:q,orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:r,contextWindow:t}=aX()';
  const rldMemoTarget = 'g&&(v?(V="Orchestrator",aa=w?"Default (Gemini Pro)":(aa=m.find(T=>T.value===x)??q)?D$b(aa,p,l):""):(X=v$b(g,k),V=l?y$b(g,k):X.name,X.effort&&(Y=!0,l||(Z=UW(X.effort,k,g)))));return{label:V,tooltipContent:W,effortLabel:Z,hasEffort:Y,plannerLabel:aa}},[g,h,k,l,v,m,p,q,w,x])';
  const rldMemoRepl = 'g&&(v?(V=_agHybOn?"Hybrid":"Orchestrator",aa=_agHybOn?(w?q:(m.find(T=>T.value===x)??q)):void 0,aa=_agHybOn?((aa?D$b(aa,p,l):"Default")+(_agExecOpt?(" \u2192 "+D$b(_agExecOpt,k,l)):"")):(w?"Default (Gemini Pro)":(aa=m.find(T=>T.value===x)??q)?D$b(aa,p,l):"")):(X=v$b(g,k),V=l?y$b(g,k):X.name,X.effort&&(Y=!0,l||(Z=UW(X.effort,k,g)))));return{label:V,tooltipContent:W,effortLabel:Z,hasEffort:Y,plannerLabel:aa}},[g,h,k,l,v,m,p,q,w,x,_agExecOpt,_agHybOn])';
  if (content.includes(rldCtxTarget) && content.includes(rldMemoTarget)) {
    content = content.replace(rldCtxTarget, rldCtxRepl).replace(rldMemoTarget, rldMemoRepl);
    mod = true;
  } else {
    console.error('[web-patch] WARNING: Rld pattern did not match in main.js');
  }

  const yldCtxTarget =
    'var Yld=({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorPick:n,contextWindow:p}=aX()';
  const yldCtxRepl =
    'var Yld=({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:n,contextWindow:p}=aX()';
  const yldRowTarget =
    'if(q&&A){let da=h.find(ia=>ia.value===w)??m;J=y?void 0:h.find(ia=>ia.value===z)??da;I=y?"Default (Gemini Pro)":J?D$b(J,l,g):"The Orchestrator\'s own planner";K=()=>{A(x?"default":G.Model.UNSPECIFIED);b(t)};return F.createElement(EQ,{title:"Orchestrator"},F.createElement(FQ,{selected:r,\n' +
    'disabled:Q,"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(t)}},F.createElement("span",{ref:R,className:"shrink-0 text-sm text-left"},"Orchestrator"),F.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 truncate opacity-70 text-sm"},I),E&&F.createElement(Wld,{modelWarning:E}),F.createElement(C5,{option:Q?a:Xld})),F.createElement(wQ,{side:"right",align:"start",className:"min-w-56"},F.createElement(X$b,{rows:B,\n' +
    'index:l,selected:r?J:void 0,defaultOption:v?{selected:r&&y,onPick:K}:void 0,defaultModelOption:da,onPick:ia=>{ia=ia.value;A((v?x&&ia===da?.value:ia===da?.value)?G.Model.UNSPECIFIED:ia);b(t)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"})))}';
  const yldRowRepl =
    'if(q&&A){let da=h.find(ia=>ia.value===w)??m;let _agSynth=t.modelId==="gemini-pro-orchestrator-hybrid"||t.tagTitle==="Hybrid";if(_agSynth&&!_agHybOn)return F.createElement(xQ,{"data-testid":"model-selector-orchestrator","data-model-label":"Hybrid Orchestrator",className:"justify-between gap-2",onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},F.createElement("span",{className:"shrink-0 text-sm text-left"},"Hybrid Orchestrator"),F.createElement("span",{className:"min-w-0 truncate opacity-60 text-xs"},"Off \u2014 tap to enable"),F.createElement(C5,{option:{tagTitle:"Off",tagDescription:"Enable Hybrid Orchestrator to pair Google Account & Custom API Key models"}}));J=y?void 0:h.find(ia=>ia.value===z)??da;let _agPlanOpt=J??da;let _agExecShown=_agHybOn?((_agExecVal&&_agExecVal!==G.Model.UNSPECIFIED?k.find(ia=>ia.value===_agExecVal):void 0)||_agDefExecOpt):void 0;I=_agHybOn&&_agExecShown?((_agPlanOpt?D$b(_agPlanOpt,l,g):"Default")+" \u2192 "+D$b(_agExecShown,f,g)):(y?"Default (Gemini Pro)":J?D$b(J,l,g):"The Orchestrator\'s own planner");let _agOrchBadge=Q?a:(_agHybOn?{tagTitle:"Hybrid",tagDescription:"Hybrid Orchestrator pairing Google Account & Custom API Key"}:Xld);let _agHybMeta={enabled:!!_agHybOn,plannerOpt:_agPlanOpt,executorOpt:_agExecShown,plannerLabel:_agPlanOpt?D$b(_agPlanOpt,l,g):"Default (Gemini Pro)",executorLabel:_agExecShown?D$b(_agExecShown,f,g):"Auto",executorGroupKey:_agExecShown?(SW(_agExecShown,f)??TW(_agExecShown,f)?.base):void 0};K=()=>{A(x?"default":G.Model.UNSPECIFIED);b(t)};return F.createElement(EQ,{title:_agHybOn?"Hybrid Orchestrator":"Orchestrator"},F.createElement(FQ,{selected:r,\n' +
    'disabled:Q,"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(t)}},F.createElement("span",{ref:R,className:"shrink-0 text-sm text-left"},_agHybOn?"Hybrid":"Orchestrator"),F.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 truncate opacity-70 text-sm"},I),E&&F.createElement(Wld,{modelWarning:E}),F.createElement(C5,{option:_agOrchBadge})),F.createElement(wQ,{side:"right",align:"start",className:"min-w-56"},F.createElement(X$b,{rows:B,\n' +
    'index:l,selected:r?J:void 0,defaultOption:v?{selected:r&&y,onPick:K}:void 0,defaultModelOption:da,hybridMeta:_agHybMeta,onPick:ia=>{ia=ia.value;A((v?x&&ia===da?.value:ia===da?.value)?G.Model.UNSPECIFIED:ia);b(t)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"}),F.createElement(BQ,null),F.createElement(xQ,{onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},F.createElement("span",{className:"text-xs text-primary"},_agHybOn?"Configure / Disable Hybrid Orchestrator\u2026":"Enable Hybrid Orchestrator\u2026"))))}';
  if (content.includes(yldCtxTarget) && content.includes(yldRowTarget)) {
    content = content.replace(yldCtxTarget, yldCtxRepl).replace(yldRowTarget, yldRowRepl);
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
    patchHybridOrchestrator,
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
    content.includes('__agHybridOrchestratorPatch') &&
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
