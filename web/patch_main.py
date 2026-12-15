#!/usr/bin/env python3
"""
web/patch_main.py - Dynamic patcher for web/main.js (supports v2.40.0, v2.39.0, v2.38.0, v2.37.0, v2.36.0, v2.35.0, v2.34.0, and v2.33.0).

Locates and patches:
1. Appearance settings: Desktop Mode toggle (leaving AI Models & Catalogue in Settings nav / Customizations).
2. Voice input: default experiment flags & Android Voice-to-Text (__agVoiceBridge) hooks.
3. Onboarding layout: responsive cards & non-sandboxed mobile terminal defaults.
4. MCP & Plugins fallback (__agMcpPluginsFallback).
5. Voice mode AudioWorklet & getUserMedia mic contention fixes (__agVoiceMicWorkletPatch).
6. Remote project loading & default feature flags (__agRemoteStartupPatch).
7. Agent state stream resync on resume/online/stall (__agStreamResyncPatch).
8. Composer '+' Add context bottom sheet IME focus conflict fix (__agComposerPlusPatch).
9. Default new project folder picker directory to /storage/emulated/0 (__agDefaultProjectDirPatch).
10. Mobile Project Settings routing & touch-hold Project Settings support (__agMobileProjectSettingsPatch).
"""

import sys
import os
import re


# BYOK custom-API-key models occupy the numeric placeholder range 2500..2649
# (`PLACEHOLDER_M1500`..`PLACEHOLDER_M1649`). `2650` (`PLACEHOLDER_M1650`) is the
# synthetic Hybrid Orchestrator row, which is NOT a BYOK model and is matched by
# modelId instead (see the `_agOrchOpt.value===2650` Cloud Remote guard).
#
# Emitted JS snippets must all derive their range from this single predicate, so a
# future widening/narrowing cannot drift between call sites (audit V20).
#
# DELIBERATE EXCEPTION: the `_agIsByokOpt` predicate in `patch_hybrid_models` uses
# `2500..2650` on purpose. It feeds the Cloud Remote auto-seed guard, which must
# also cover the synthetic Hybrid Orchestrator enum value 2650; the 2500..2649
# range is used by the picker/filter predicates, which must NOT treat the
# orchestrator row as a BYOK profile. `web/tests/test_context_quota_byok.sh:296`
# locks both behaviours, so do not collapse them.
BYOK_VALUE_MIN = 2500
BYOK_VALUE_MAX = 2649


def _byok_value_range_js(expr):
    """JS expression: true when `expr.value` is a BYOK placeholder id (2500..2649)."""
    return (
        f'(typeof {expr}.value==="number"&&{expr}.value>={BYOK_VALUE_MIN}'
        f'&&{expr}.value<={BYOK_VALUE_MAX})'
    )


def patch_appearance(content):
    if "Desktop Mode" in content or "ag_desktop_mode" in content:
        print("[web-patch] Desktop Mode toggle already present in main.js")
        return content, False

    hook_pattern_v211 = re.compile(
        r'(var\s+[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==3,\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==2,\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+=>\s*[A-Za-z0-9_$]+=>\{[^}]{0,400}\};)'
    )
    hook_pattern_v233 = re.compile(
        r'([A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==3;(?:var\s+)?[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==2;)(?=return\s+[A-Za-z0-9_$]+\.createElement\([^,]+,null,\s*[A-Za-z0-9_$]+\.createElement\([^,]+,\{title:"Appearance")'
    )

    theme_idx = content.find('{label:"Theme"')
    hook_match = None
    theme_match = None
    react_id = "D"
    win_start = 0
    if theme_idx != -1:
        win_start = max(0, theme_idx - 600)
        win_end = min(len(content), theme_idx + 500)
        window_text = content[win_start:win_end]
        hook_match = hook_pattern_v233.search(window_text) or hook_pattern_v211.search(window_text)
        theme_pattern = re.compile(
            r'([A-Za-z0-9_$]+)\.createElement\(([A-Za-z0-9_$]+),\{label:"Theme",.*?onSelect:[A-Za-z0-9_$]+\}\)',
            re.DOTALL,
        )
        theme_match = theme_pattern.search(window_text)
        if theme_match:
            react_id = theme_match.group(1)

    if not hook_match or not theme_match:
        print(f"[web-patch] appearance patterns not matched: hook={bool(hook_match)}, theme={bool(theme_match)}", file=sys.stderr)
        return content, False

    orig_hook = hook_match.group(1)
    injected_hook = (
        f"var [isDesktop,setIsDesktop]=(0,{react_id}.useState)(()=>{{"
        "try{if(window.Android&&typeof window.Android.isDesktopMode==='function')return window.Android.isDesktopMode();"
        "var s=localStorage.getItem('ag_desktop_mode');return s===null?!1:s==='true'}catch(_){return !1}});"
        f"var onDesktopToggle=(0,{react_id}.useCallback)(v=>{{"
        "setIsDesktop(v);try{localStorage.setItem('ag_desktop_mode',String(v));"
        "if(window.Android&&typeof window.Android.setDesktopMode==='function')window.Android.setDesktopMode(window.__AG_NATIVE_BRIDGE_TOKEN__||'',v)}catch(_){}},[]);"
        + orig_hook
    )

    item_comp = "bT"
    switch_comp = "eT"
    re_idx = content.find('rightElement:')
    if re_idx != -1:
        for m in re.finditer(r'rightElement:', content):
            re_window = content[max(0, m.start() - 180):min(len(content), m.start() + 180)]
            sw_pair = re.search(
                r'([A-Za-z0-9_$]+)\.createElement\(([A-Za-z0-9_$]+),\{label:[^}]+,rightElement:[A-Za-z0-9_$]+\.createElement\(([A-Za-z0-9_$]+),\{checked:',
                re_window,
            )
            if sw_pair:
                item_comp = sw_pair.group(2)
                switch_comp = sw_pair.group(3)
                break

    orig_theme = theme_match.group(0)
    injected_theme = (
        orig_theme
        + f',{react_id}.createElement({item_comp},{{label:"Desktop Mode",description:"Use desktop viewport and user agent for the workspace",'
        + f'rightElement:{react_id}.createElement({switch_comp},{{checked:isDesktop,onCheckedChange:onDesktopToggle}})}})'
    )

    hook_abs_start = win_start + hook_match.start(1)
    hook_abs_end = win_start + hook_match.end(1)
    content = content[:hook_abs_start] + injected_hook + content[hook_abs_end:]
    content = content.replace(orig_theme, injected_theme, 1)
    print(f"[web-patch] Successfully patched Desktop Mode into Appearance (react={react_id}, item={item_comp}, switch={switch_comp})")
    return content, True


def patch_voice_input(content):
    if "__agVoiceBridge" in content:
        print("[web-patch] Android Voice-to-Text (__agVoiceBridge) already present in main.js")
        return content, False

    modified = False

    exp_anc = content.find('this.experimentEnabledProviders.set(')
    if exp_anc != -1:
        exp_ws = max(0, exp_anc - 220)
        exp_we = min(len(content), exp_anc + 80)
        exp_win = content[exp_ws:exp_we]
        exp_re_v239 = re.compile(
            r'([A-Za-z0-9_$]+)\|\|\(\1=([A-Za-z0-9_$]+)\(this\.stateProvider,([A-Za-z0-9_$]+)=>\(\3=\3\[([A-Za-z0-9_$]+)\]\)\?!\3\.disabled:!1\),this\.experimentEnabledProviders\.set\(\4,\1\)\)'
        )
        m_exp_239 = exp_re_v239.search(exp_win)
        if m_exp_239:
            var_id, fn_id, arg_id, key_id = m_exp_239.groups()
            repl = (
                f'{var_id}||({var_id}={fn_id}(this.stateProvider,{arg_id}=>({arg_id}={arg_id}[{key_id}])?!{arg_id}.disabled:'
                f'({key_id}==="enable-audio-transcription"||{key_id}==="enable-remote-ai"||{key_id}==="enable-github-decorator"||{key_id}==="enable-voice-relay")),'
                f'this.experimentEnabledProviders.set({key_id},{var_id}))'
            )
            content = content[:exp_ws + m_exp_239.start()] + repl + content[exp_ws + m_exp_239.end():]
            modified = True
    else:
        exp_anc2 = content.find('a.experimentEnabledProviders.set(')
        if exp_anc2 != -1:
            exp_ws = max(0, exp_anc2 - 220)
            exp_we = min(len(content), exp_anc2 + 80)
            exp_win = content[exp_ws:exp_we]
            exp_re = re.compile(
                r'c\|\|\(c=([A-Za-z0-9_$]+)\(a\.stateProvider,([A-Za-z0-9_$]+)=>\(\2=\2\[b\]\)\?!\2\.disabled:!1\),a\.experimentEnabledProviders\.set\(b,c\)\)'
            )
            m_exp = exp_re.search(exp_win)
            if m_exp:
                fn_id, arg_id = m_exp.group(1), m_exp.group(2)
                repl = (
                    f'c||(c={fn_id}(a.stateProvider,{arg_id}=>({arg_id}={arg_id}[b])?!{arg_id}.disabled:'
                    '(b==="enable-audio-transcription"||b==="enable-remote-ai"||b==="enable-github-decorator"||b==="enable-voice-relay")),'
                    'a.experimentEnabledProviders.set(b,c))'
                )
                content = content[:exp_ws + m_exp.start()] + repl + content[exp_ws + m_exp.end():]
                modified = True

    mic_anc = content.find('Error checking microphone availability:')
    if mic_anc != -1:
        mic_ws = max(0, mic_anc - 260)
        mic_we = min(len(content), mic_anc + 260)
        mic_win = content[mic_ws:mic_we]
        mic_v239_re = re.compile(
            r'(var ([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.length===0\|\|\3\.some\(([A-Za-z0-9_$]+)=>\4\.kind==="audioinput"\);)b\(\2\)(.*?\[c,g,d\]\);)return c&&f&&\(!g\|\|a\)\};',
            re.DOTALL,
        )
        m_mic = mic_v239_re.search(mic_win)
        if m_mic:
            mic_decl, p_var, _r_var, _t_var, mic_mid = m_mic.groups()
            repl = (
                f'{mic_decl}b({p_var}||!!window.__agVoiceBridge?.hasMicrophone?.()){mic_mid}'
                'return c&&((f&&(!g||a))||!!window.__agVoiceBridge?.hasMicrophone?.())};'
            )
            content = content[:mic_ws + m_mic.start()] + repl + content[mic_ws + m_mic.end():]
            modified = True
    else:
        mic_orig = 'var h=g(await f(navigator.mediaDevices.enumerateDevices())).some(k=>k.kind==="audioinput");b(h)}else b(!1)'
        mic_repl = 'var h=g(await f(navigator.mediaDevices.enumerateDevices())).some(k=>k.kind==="audioinput");b(h||!!window.__agVoiceBridge?.hasMicrophone?.())}else b(!!window.__agVoiceBridge?.hasMicrophone?.())'
        if mic_orig in content:
            content = content.replace(mic_orig, mic_repl, 1)
            modified = True

    rpc_anc = content.find('streamAudioTranscription:(')
    if rpc_anc != -1:
        rpc_ws = max(0, rpc_anc - 20)
        rpc_we = min(len(content), rpc_anc + 320)
        rpc_win = content[rpc_ws:rpc_we]
        rpc_re_v233 = re.compile(
            r'streamAudioTranscription:\(\.\.\.([A-Za-z0-9_$]+)\)=>\s*([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)=>\3\.streamAudioTranscription\(\.\.\.\1\)\),\s*'
            r'sendAudioChunk:async\s+([A-Za-z0-9_$]+)=>\2\(async\s+([A-Za-z0-9_$]+)=>\5\.sendAudioChunk\(\4\)\),\s*'
            r'endAudioSession:async\s+([A-Za-z0-9_$]+)=>\2\(async\s+([A-Za-z0-9_$]+)=>\7\.endAudioSession\(\6\)\),',
        )
        m_rpc = rpc_re_v233.search(rpc_win)
        if m_rpc:
            u1, wrap_fn, v1, u2, v2, u3, v3 = m_rpc.groups()
            repl = (
                f'streamAudioTranscription:(...{u1})=>window.__agVoiceBridge?window.__agVoiceBridge.streamAudioTranscription({u1}[0],{u1}[1],()=>{wrap_fn}({v1}=>{v1}.streamAudioTranscription(...{u1}))):{wrap_fn}({v1}=>{v1}.streamAudioTranscription(...{u1})),'
                f'sendAudioChunk:async {u2}=>window.__agVoiceBridge?window.__agVoiceBridge.sendAudioChunk({u2},()=>{wrap_fn}(async {v2}=>{v2}.sendAudioChunk({u2}))):{wrap_fn}(async {v2}=>{v2}.sendAudioChunk({u2})),'
                f'endAudioSession:async {u3}=>window.__agVoiceBridge?window.__agVoiceBridge.endAudioSession({u3},()=>{wrap_fn}(async {v3}=>{v3}.endAudioSession({u3}))):{wrap_fn}(async {v3}=>{v3}.endAudioSession({u3})),'
            )
            content = content[:rpc_ws + m_rpc.start()] + repl + content[rpc_ws + m_rpc.end():]
            modified = True

    ctrl_anc = content.find('autoGainControl:!1')
    if ctrl_anc != -1:
        ctrl_ws = max(0, ctrl_anc - 140)
        ctrl_we = min(len(content), ctrl_anc + 60)
        ctrl_win = content[ctrl_ws:ctrl_we]
        mic_ctrl_re = re.compile(
            r'(async function [A-Za-z0-9_$]+\(a,b\)\{)(var c=e,d=e;try\{let f=typeof b==="string"\|\|b===void 0\?\{deviceId:b,autoGainControl:!1\}:b)'
        )
        m_ctrl = mic_ctrl_re.search(ctrl_win)
        if m_ctrl:
            fn_hdr, fn_body = m_ctrl.groups()
            bypass = (
                'if(b&&typeof b==="object"&&b.createAudioContext&&window.__agVoiceBridge?.shouldUseNativeMic?.())'
                'return{ctx:null,stream:null,sampleRate:16E3,setDevice:()=>Promise.resolve(),reconnect:()=>Promise.resolve(),stop:()=>Promise.resolve()};'
            )
            content = content[:ctrl_ws + m_ctrl.start()] + fn_hdr + bypass + fn_body + content[ctrl_ws + m_ctrl.end():]
            modified = True

    if modified:
        print("[web-patch] Successfully patched Android Voice-to-Text (__agVoiceBridge) into main.js")
    else:
        print("[web-patch] WARNING: voice input patterns did not match in main.js", file=sys.stderr)
    return content, modified


def patch_onboarding_layout(content):
    modified = False

    # Upstream ships TWO onboarding card variants that differ only in the flex
    # alignment of their children (`items-center` for the SSO card, `items-stretch`
    # for the sign-in card). Both are 480px wide and both must be rewritten, or the
    # card that is skipped still overflows a 360-430px portrait viewport.
    for old_cls, new_cls in [
        ('className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-[480px] max-w-full max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-center gap-4 mb-4"',
         'className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-full max-w-[440px] box-border max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-center gap-4 mb-4"'),
        ('className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-[480px] max-w-full max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-stretch gap-4 mb-4"',
         'className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-full max-w-[440px] box-border max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-stretch gap-4 mb-4"'),
        ('className:"w-[480px] max-w-full min-h-0 max-h-full flex flex-col overflow-hidden p-6"',
         'className:"w-full max-w-[440px] box-border min-h-0 max-h-full flex flex-col overflow-hidden p-6"'),
        ('className:"w-[480px] max-w-full p-6"',
         'className:"w-full max-w-[440px] box-border p-6"'),
    ]:
        if old_cls in content:
            content = content.replace(old_cls, new_cls)
            modified = True

    term_sandbox_v240_re = re.compile(
        r'(\[[A-Za-z0-9_$]+\.ENABLE_TERMINAL_SANDBOX\]):!0,(\s*)(\[[A-Za-z0-9_$]+\.CASCADE_AUTO_EXECUTION_POLICY\]):([A-Za-z0-9_$]+)\.CascadeCommandsAutoExecution\.(?:PROCEED_IN_SANDBOX|AUTO)'
    )
    content, n_term_240 = term_sandbox_v240_re.subn(
        r'\1:!1,\2\3:\4.CascadeCommandsAutoExecution.EAGER',
        content,
    )
    if n_term_240 > 0:
        modified = True

    term_sandbox_re = re.compile(
        r'enableTerminalSandbox:!0,(\s*)cascadeAutoExecutionPolicy:([A-Za-z0-9_$]+)\.CascadeCommandsAutoExecution\.(?:PROCEED_IN_SANDBOX|AUTO)'
    )
    content, n_term = term_sandbox_re.subn(
        r'enableTerminalSandbox:!1,\1cascadeAutoExecutionPolicy:\2.CascadeCommandsAutoExecution.EAGER',
        content,
    )
    if n_term > 0:
        modified = True

    sandbox_mode_re = re.compile(
        r'sandboxMode:!0,(\s*)autoExecutionPolicy:([A-Za-z0-9_$]+)\.CascadeCommandsAutoExecution\.(?:PROCEED_IN_SANDBOX|AUTO)'
    )
    content, n_sm = sandbox_mode_re.subn(
        r'sandboxMode:!1,\1autoExecutionPolicy:\2.CascadeCommandsAutoExecution.EAGER',
        content,
    )
    if n_sm > 0:
        modified = True

    if modified:
        print("[web-patch] Successfully patched responsive login & onboarding layout in main.js")
    else:
        print("[web-patch] Responsive login & onboarding layout already present in main.js")
    return content, modified


def patch_mcp_plugins_fallback(content):
    if "__agMcpPluginsFallback" in content:
        print("[web-patch] MCP & Plugins fallback already present in main.js")
        return content, False

    plug_re = re.compile(
        r'getAvailableCascadePlugins:async\s+([A-Za-z0-9_$]+)=>([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)=>\3\.getAvailableCascadePlugins\(([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+),\1\)\)\),\s*'
        r'getBuildWithGooglePlugins:async\(\)=>\2\(([A-Za-z0-9_$]+)=>\6\.getBuildWithGooglePlugins\(\4\(([A-Za-z0-9_$]+),\s*\{\}\)\)\),\s*'
        r'downloadBuildWithGooglePlugin:async\s+([A-Za-z0-9_$]+)=>\2\(async\s+([A-Za-z0-9_$]+)=>\s*\{var\s+([A-Za-z0-9_$]+)=\4\(([A-Za-z0-9_$]+)\);\10\.pluginId=\8\.uid;return\s+\9\.downloadBuildWithGooglePlugin\(\10\)\}\),\s*'
        r'deletePlugin:async\s+([A-Za-z0-9_$]+)=>\2\(async\s+([A-Za-z0-9_$]+)=>\s*\{var\s+([A-Za-z0-9_$]+)=\4\(([A-Za-z0-9_$]+)\);\s*\14\.pluginId=\12\.pluginId;return\s+\13\.deletePlugin\(\14\)\}\)'
    )
    m = plug_re.search(content)
    if not m:
        print("[web-patch] WARNING: MCP & Plugins RPC patterns did not match in main.js", file=sys.stderr)
        return content, False

    u1, fn, v1, create_fn, t_avail, u2, t_bwg, u3, v3, w3, t_dl, u4, v4, w4, t_del = m.groups()
    repl = (
        f'getAvailableCascadePlugins:async {u1}=>{{try{{var r=await {fn}({v1}=>{v1}.getAvailableCascadePlugins({create_fn}({t_avail},{u1})));if(r&&r.plugins&&r.plugins.length>0)return r}}catch(_){{}}return window.__agMcpPluginsFallback?window.__agMcpPluginsFallback.getAvailableCascadePlugins({u1}):{{plugins:[]}}}},'
        f'getBuildWithGooglePlugins:async()=>{{try{{var r=await {fn}({u2}=>{u2}.getBuildWithGooglePlugins({create_fn}({t_bwg},{{}})));if(r&&r.plugins&&r.plugins.length>0)return r}}catch(_){{}}return window.__agMcpPluginsFallback?window.__agMcpPluginsFallback.getBuildWithGooglePlugins():{{plugins:[]}}}},'
        f'downloadBuildWithGooglePlugin:async {u3}=>{{try{{return await {fn}(async {v3}=>{{var {w3}={create_fn}({t_dl});{w3}.pluginId={u3}.uid;return {v3}.downloadBuildWithGooglePlugin({w3})}})}}catch(e){{if(window.__agMcpPluginsFallback)return window.__agMcpPluginsFallback.installPluginLocally({u3}.uid);throw e}}}},'
        f'deletePlugin:async {u4}=>{{try{{return await {fn}(async {v4}=>{{var {w4}={create_fn}({t_del});{w4}.pluginId={u4}.pluginId;return {v4}.deletePlugin({w4})}})}}catch(e){{if(window.__agMcpPluginsFallback)return window.__agMcpPluginsFallback.removePluginLocally({u4}.pluginId);throw e}}}}'
    )
    content = content[:m.start()] + repl + content[m.end():]
    print("[web-patch] Successfully patched MCP Store & Plugins fallback into main.js")
    return content, True


def patch_voice_mode_worklet(content):
    """Fix Voice Mode AudioWorklet CSP failure and Android getUserMedia mic contention."""
    if "__agVoiceMicWorkletPatch" in content:
        print("[web-patch] Voice Mode AudioWorklet & mic fallback already present in main.js")
        return content, False

    modified = False

    w_anchor = content.find('.audioWorklet.addModule("data:application/javascript;base64,"+btoa(')
    if w_anchor != -1:
        w_start = max(0, w_anchor - 40)
        w_end = min(len(content), w_anchor + 160)
        w_win = content[w_start:w_end]
        worklet_re = re.compile(
            r'([A-Za-z0-9_$]+)\.audioWorklet\.addModule\("data:application/javascript;base64,"\+btoa\(([A-Za-z0-9_$]+)\)\)'
        )
        m_w = worklet_re.search(w_win)
        if m_w:
            ctx_var, src_var = m_w.groups()
            repl = (
                f'(/*__agVoiceMicWorkletPatch*/async()=>{{'
                f'try{{return await {ctx_var}.audioWorklet.addModule("./audio_processor.js")}}catch(_a){{'
                f'try{{var _b=URL.createObjectURL(new Blob([{src_var}],{{type:"application/javascript"}}));'
                f'try{{return await {ctx_var}.audioWorklet.addModule(_b)}}finally{{URL.revokeObjectURL(_b)}}}}'
                f'catch(_c){{return {ctx_var}.audioWorklet.addModule("data:application/javascript;base64,"+btoa({src_var}))}}'
                f'}}}})()'
            )
            content = content[:w_start + m_w.start()] + repl + content[w_start + m_w.end():]
            modified = True

    g_anchor = content.find('return navigator.mediaDevices.getUserMedia({audio:')
    if g_anchor != -1:
        g_start = max(0, g_anchor - 260)
        g_end = min(len(content), g_anchor + 360)
        g_win = content[g_start:g_end]
        gum_re_v239 = re.compile(
            r'(async function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{var ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+,([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+;try\{)'
            r'(var ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\(\3\);)'
            r'if\(!\8\)\{\8=\{\.\.\.\2,deviceId:\{exact:"default"\}\};try\{return await \5\(navigator\.mediaDevices\.getUserMedia\(\{audio:\8\}\)\)\}catch\([A-Za-z0-9_$]+\)\{\6\(\);var [A-Za-z0-9_$]+=([A-Za-z0-9_$]+)\([A-Za-z0-9_$]+\);if\(\4\?\.\(\)\)throw [A-Za-z0-9_$]+;if\([A-Za-z0-9_$]+==="OverconstrainedError"\|\|[A-Za-z0-9_$]+==="NotFoundError"\)return navigator\.mediaDevices\.getUserMedia\(\{audio:\2\}\);if\([A-Za-z0-9_$]+!=="NotReadableError"&&[A-Za-z0-9_$]+!=="AbortError"\)throw [A-Za-z0-9_$]+;\6\(await \5\(new Promise\([A-Za-z0-9_$]+=>\{window\.setTimeout\([A-Za-z0-9_$]+,150\)\}\)\)\);if\(\4\?\.\(\)\)throw [A-Za-z0-9_$]+;return navigator\.mediaDevices\.getUserMedia\(\{audio:\8\}\)\}\}'
        )
        m_g239 = gum_re_v239.search(g_win)
        if m_g239:
            hdr, a_arg, _b_arg, c_arg, d_var, f_var, var_g, g_var, err_name_fn = m_g239.groups()
            repl = (
                f'{hdr}try{{window.Android?.cancelVoiceRecognition?.(window.__AG_NATIVE_BRIDGE_TOKEN__||"","")}}catch(_){{}}'
                f'{var_g}if(!{g_var}){{'
                f'try{{return {f_var}(await {d_var}(navigator.mediaDevices.getUserMedia({{audio:{a_arg}}})))}}catch(_e1){{'
                f'{f_var}();var _n1={err_name_fn}(_e1);if({c_arg}?.()||_n1==="NotAllowedError"||_n1==="SecurityError")throw _e1;'
                f'{f_var}(await {d_var}(new Promise(_r=>{{window.setTimeout(_r,150)}})));if({c_arg}?.())throw _e1;'
                f'try{{return {f_var}(await {d_var}(navigator.mediaDevices.getUserMedia({{audio:{{echoCancellation:!0,noiseSuppression:!0}}}})))}}catch(_e2){{'
                f'{f_var}();var _n2={err_name_fn}(_e2);if({c_arg}?.()||_n2==="NotAllowedError"||_n2==="SecurityError")throw _e2;'
                f'return navigator.mediaDevices.getUserMedia({{audio:!0}})}}}}}}'
            )
            content = content[:g_start + m_g239.start()] + repl + content[g_start + m_g239.end():]
            modified = True
        else:
            gum_re = re.compile(
                r'(async function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{var ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+,([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+;try\{)'
                r'(let ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\(\3\);)'
                r'if\(!\8\)return navigator\.mediaDevices\.getUserMedia\(\{audio:\2\}\);'
            )
            m_g = gum_re.search(g_win)
            if m_g:
                hdr, a_arg, _b_arg, c_arg, d_var, f_var, let_g, g_var = m_g.groups()
                repl = (
                    f'{hdr}try{{window.Android?.cancelVoiceRecognition?.(window.__AG_NATIVE_BRIDGE_TOKEN__||"","")}}catch(_){{}}'
                    f'{let_g}if(!{g_var}){{'
                    f'try{{return {f_var}(await {d_var}(navigator.mediaDevices.getUserMedia({{audio:{a_arg}}})))}}catch(_e1){{'
                    f'{f_var}();var _n1=_e1?.name;if({c_arg}?.()||_n1==="NotAllowedError"||_n1==="SecurityError")throw _e1;'
                    f'{f_var}(await {d_var}(new Promise(_r=>{{window.setTimeout(_r,150)}})));if({c_arg}?.())throw _e1;'
                    f'try{{return {f_var}(await {d_var}(navigator.mediaDevices.getUserMedia({{audio:{{echoCancellation:!0,noiseSuppression:!0}}}})))}}catch(_e2){{'
                    f'{f_var}();var _n2=_e2?.name;if({c_arg}?.()||_n2==="NotAllowedError"||_n2==="SecurityError")throw _e2;'
                    f'return navigator.mediaDevices.getUserMedia({{audio:!0}})}}}}}}'
                )
                content = content[:g_start + m_g.start()] + repl + content[g_start + m_g.end():]
                modified = True

    if modified:
        print("[web-patch] Successfully patched Voice Mode AudioWorklet & mic fallback into main.js")
    else:
        print("[web-patch] WARNING: Voice Mode AudioWorklet/mic patterns did not match in main.js", file=sys.stderr)
    return content, modified


def patch_remote_projects_startup(content):
    """Ensure remote/GitHub projects and folder-move config load immediately at startup."""
    if "__agRemoteStartupPatch" in content:
        print("[web-patch] Remote projects startup patch already present in main.js")
        return content, False

    modified = False

    ui_anchor = content.find('.experiments[')
    if ui_anchor != -1:
        ui_start = max(0, ui_anchor - 80)
        ui_end = min(len(content), ui_anchor + 80)
        ui_win = content[ui_start:ui_end]
        ui_re = re.compile(
            r'(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{)return\(\2=\2\.experiments\[\3\]\)\?!\2\.disabled:!1\}'
        )
        m_ui = ui_re.search(ui_win)
        if m_ui:
            hdr, a_var, b_var = m_ui.groups()
            repl = (
                f'{hdr}/*__agRemoteStartupPatch*/var _x={a_var}.experiments[{b_var}];return _x?!_x.disabled:'
                f'({b_var}==="enable-audio-transcription"||{b_var}==="enable-remote-ai"||{b_var}==="enable-github-decorator"||{b_var}==="enable-voice-relay")}}'
            )
            content = content[:ui_start + m_ui.start()] + repl + content[ui_start + m_ui.end():]
            modified = True

    af_anchor = content.find('.experiments;return Object.keys(')
    if af_anchor != -1:
        af_start = max(0, af_anchor - 80)
        af_end = min(len(content), af_anchor + 120)
        af_win = content[af_start:af_end]
        all_flags_re = re.compile(
            r'(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\)\{var ([A-Za-z0-9_$]+)=\2\.experiments;)return Object\.keys\(\3\)\.filter\(([A-Za-z0-9_$]+)=>!\3\[\4\]\?\.disabled\)\}'
        )
        m_af = all_flags_re.search(af_win)
        if m_af:
            hdr, _a_var, b_var, c_var = m_af.groups()
            repl = (
                f'{hdr}var _k=Object.keys({b_var}).filter({c_var}=>!{b_var}[{c_var}]?.disabled);'
                f'for(var _f of["enable-audio-transcription","enable-remote-ai","enable-github-decorator","enable-voice-relay"])'
                f'!{b_var}[_f]&&!_k.includes(_f)&&_k.push(_f);return _k}}'
            )
            content = content[:af_start + m_af.start()] + repl + content[af_start + m_af.end():]
            modified = True

    mr_anchor = content.find('flagOverrideSync.retry()')
    if mr_anchor != -1:
        mr_start = max(0, mr_anchor - 300)
        mr_end = min(len(content), mr_anchor + 220)
        mr_win = content[mr_start:mr_end]
        mendel_retry_v240_re = re.compile(
            r'(async function ([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\)\{[^}]{0,260}?if\(!\(([A-Za-z0-9_$]+)===void 0\|\|[A-Za-z0-9_$]+<\3\.appliedFetchSeq\)\)\{\3\.appliedFetchSeq=[A-Za-z0-9_$]+;var [A-Za-z0-9_$]+=\3\.loaded;\3\.loaded=!0;\3\.flagOverrideSync\.retry\(\);[A-Za-z0-9_$]+===!0&&[A-Za-z0-9_$]+\(\3\.experiments,\4\)\|\|\3\.stateProvider\.setState\(\4\))(\}(?:\}(?:finally\{[A-Za-z0-9_$]+\(\)\})?\})?)'
        )
        mendel_retry_re = re.compile(
            r'(async function ([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\)\{[^}]{0,260}?if\(([A-Za-z0-9_$]+)!==void 0\)\{var [A-Za-z0-9_$]+=\3\.loaded;\3\.loaded=!0;\3\.flagOverrideSync\.retry\(\);[A-Za-z0-9_$]+&&[A-Za-z0-9_$]+\(\3\.experiments,\4\)\|\|\3\.stateProvider\.setState\(\4\))(\}(?:\}(?:finally\{[A-Za-z0-9_$]+\(\)\})?\})?)'
        )
        m_mr = mendel_retry_v240_re.search(mr_win) or mendel_retry_re.search(mr_win)
        if m_mr:
            hdr, xla_fn, a_var, f_var, tail = m_mr.groups()
            repl = (
                f'{hdr};Object.keys({f_var}).length===0&&!{a_var}.__agMendelRetried&&'
                f'({a_var}.__agMendelRetried=!0,setTimeout(()=>{{{xla_fn}({a_var})}},1500),setTimeout(()=>{{{xla_fn}({a_var})}},3500)){tail}'
            )
            content = content[:mr_start + m_mr.start()] + repl + content[mr_start + m_mr.end():]
            modified = True

    cs_anchor = content.find('projectUpdatesStream({backend:c}')
    if cs_anchor != -1:
        cs_start = max(0, cs_anchor - 120)
        cs_end = min(len(content), cs_anchor + 480)
        cs_win = content[cs_start:cs_end]
        cloud_stream_v239_re = re.compile(
            r'(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{)'
            r'([A-Za-z0-9_$]+\(\{abort:\3,createStream:[A-Za-z0-9_$]+=>\2\.lsClient\.projectUpdatesStream\(\{backend:\4\},\{signal:[A-Za-z0-9_$]+\}\),onMessage:[A-Za-z0-9_$]+=>\{[A-Za-z0-9_$]+\.update\.case==="projectList"\?\(\6\([A-Za-z0-9_$]+\.update\.value\.projectIds\),([A-Za-z0-9_$]+)\(\2\)\):[A-Za-z0-9_$]+\.update\.case==="projectUpdatedId"&&\7&&\7\([A-Za-z0-9_$]+\.update\.value\)\},onError:[A-Za-z0-9_$]+=>\{console\.warn\(`\[ProjectUpdates\] \$\{\5\} stream error:`,[A-Za-z0-9_$]+\)\},onDisconnect:\(\)=>\{console\.warn\(`\[ProjectUpdates\] \$\{\5\} disconnected`\)\}\}\))(\})'
        )
        m_cs = cloud_stream_v239_re.search(cs_win)
        if m_cs:
            hdr, a_var, b_var, c_var, _d_var, f_var, _g_var, body, n6_fn, tail = m_cs.groups()
            repl = (
                f'{hdr}{body};if({c_var}===2)(async()=>{{for(var _i=0;_i<5&&!{b_var}.signal.aborted;_i++){{'
                f'try{{var _r=await {a_var}.lsClient.listProjects({{backend:2}},{{signal:{b_var}.signal}});'
                f'if({b_var}.signal.aborted)break;if(_r?.projectIds?.length>0){{'
                f'if(JSON.stringify(_r.projectIds)!==JSON.stringify({a_var}.cloudProjectIds)){{{f_var}(_r.projectIds);{n6_fn}({a_var})}}break}}}}catch(_){{}}'
                f'await new Promise(_w=>setTimeout(_w,1200))}}}})(){tail}'
            )
            content = content[:cs_start + m_cs.start()] + repl + content[cs_start + m_cs.end():]
            modified = True
    else:
        cs_anchor = content.find('projectUpdatesStream({backend:2}')
        if cs_anchor != -1:
            cs_start = max(0, cs_anchor - 120)
            cs_end = min(len(content), cs_anchor + 480)
            cs_win = content[cs_start:cs_end]
            cloud_stream_re = re.compile(
                r'(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{)([A-Za-z0-9_$]+\(\{abort:\3,createStream:[A-Za-z0-9_$]+=>\2\.lsClient\.projectUpdatesStream\(\{backend:2\},\{signal:[A-Za-z0-9_$]+\}\),onMessage:[A-Za-z0-9_$]+=>\{[A-Za-z0-9_$]+\.update\.case==="projectList"\?\(\2\.cloudProjectIds=[A-Za-z0-9_$]+\.update\.value\.projectIds,([A-Za-z0-9_$]+)\(\2\)\):[A-Za-z0-9_$]+\.update\.case==="projectUpdatedId"&&[A-Za-z0-9_$]+\(\2,[A-Za-z0-9_$]+\.update\.value\)\},onError:[A-Za-z0-9_$]+=>\{console\.warn\("\[ProjectUpdates\] Cloud stream error:",[A-Za-z0-9_$]+\)\},onDisconnect:\(\)=>\{console\.warn\("\[ProjectUpdates\] Cloud disconnected"\)\}\}\))(\})'
            )
            m_cs = cloud_stream_re.search(cs_win)
            if m_cs:
                hdr, a_var, b_var, body, u7_fn, tail = m_cs.groups()
                repl = (
                    f'{hdr}{body};(async()=>{{for(var _i=0;_i<5&&!{b_var}.signal.aborted;_i++){{'
                    f'try{{var _r=await {a_var}.lsClient.listProjects({{backend:2}},{{signal:{b_var}.signal}});'
                    f'if({b_var}.signal.aborted)break;if(_r?.projectIds?.length>0){{'
                    f'if(JSON.stringify(_r.projectIds)!==JSON.stringify({a_var}.cloudProjectIds)){{{a_var}.cloudProjectIds=_r.projectIds;{u7_fn}({a_var})}}break}}}}catch(_){{}}'
                    f'await new Promise(_w=>setTimeout(_w,1200))}}}})(){tail}'
                )
                content = content[:cs_start + m_cs.start()] + repl + content[cs_start + m_cs.end():]
                modified = True

    gh_anchor = content.find('("github/repo").then(')
    if gh_anchor != -1:
        gh_start = max(0, gh_anchor - 40)
        gh_end = min(len(content), gh_anchor + 220)
        gh_win = content[gh_start:gh_end]
        gh_repo_re = re.compile(
            r'(([A-Za-z0-9_$]+)\("github/repo"\)\.then\([A-Za-z0-9_$]+=>\{([A-Za-z0-9_$]+)\.current=!0;[^}]+\}\)\.catch\(\(\)=>\s*\{)\3\.current=!0;'
        )
        m_gh = gh_repo_re.search(gh_win)
        if m_gh:
            hdr, _fn_var, ref_var = m_gh.groups()
            content = content[:gh_start + m_gh.start()] + f'{hdr}{ref_var}.current=!1;' + content[gh_start + m_gh.end():]
            modified = True

    if modified:
        print("[web-patch] Successfully patched remote projects startup in main.js")
    else:
        print("[web-patch] WARNING: remote projects startup patterns did not match in main.js", file=sys.stderr)
    return content, modified


def patch_agent_stream_resync(content):
    """Add resume/visibility/stall recovery to consumeAgentStateStream (v2.35 pda & v2.34 kda)."""
    if "__agStreamResyncPatch" in content:
        print("[web-patch] Agent stream resync patch already present in main.js")
        return content, False

    anchor = content.find('"[consumeAgentStateStream] streamAgentStateUpdates error:"')
    if anchor == -1:
        print("[web-patch] WARNING: consumeAgentStateStream anchor not found in main.js", file=sys.stderr)
        return content, False

    win_start = max(0, anchor - 2500)
    win_end = min(len(content), anchor + 600)
    window = content[win_start:win_end]

    # v2.35.0 layout (pda(a,b,c,d,f))
    v235_re = re.compile(
        r'(async function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{'
        r'var ([A-Za-z0-9_$]+)=e,([A-Za-z0-9_$]+)=e;try\{let \{initialStepsSlice:[^}]+\}=[^,]+,([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\(\3\),[^;]+;'
        r'for\(;!\5\.signal\.aborted;\)\{if\([A-Za-z0-9_$]+\)\{[^}]+\}let [A-Za-z0-9_$]+=[A-Za-z0-9_$]+\(\);[A-Za-z0-9_$]+\?\.\([A-Za-z0-9_$]+\);let ([A-Za-z0-9_$]+)=1E3;)'
        r'(try\{let ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\([^.]+\.StreamAgentStateUpdatesRequestSchema,\s*\{[^}]+\}\)),([A-Za-z0-9_$]+)=\2\(\12,\{signal:\5\.signal\}\);var ([A-Za-z0-9_$]+)=!1;(for await\(let [A-Za-z0-9_$]+ of \7\(\13\)\)\{\8\(\);try\{)'
        r'(.*?\[consumeAgentStateStream\] streamAgentStateUpdates error:.*?if\(!\14\)break\})'
        r'\5\.signal\.aborted\|\|\8\(await \7\(([A-Za-z0-9_$]+)\(\10,\5\.signal\)\)\);',
        re.DOTALL,
    )
    m = v235_re.search(window)
    if m:
        (
            hdr, a_arg, _b_arg, _c_arg, d_arg, _f_arg,
            g_var, h_var, a_state, i_var,
            req_try, j_var, l_stream_var, k_flag, for_hdr,
            body_to_break, mda_fn,
        ) = m.groups()
        reset_m = re.search(rf'{re.escape(k_flag)}=!0,([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)=0', body_to_break)
        reset_stmt = f'{reset_m.group(1)}=0;{reset_m.group(2)}=0;{reset_m.group(3)}=0' if reset_m else ''
        catch_re = re.compile(
            rf'(.*?\}})(catch\(([A-Za-z0-9_$]+)\)\{{{re.escape(h_var)}\(\);if\({re.escape(d_arg)}\.signal\.aborted\)break;{re.escape(k_flag)}=!0;)(.*)(if\(!{re.escape(k_flag)}\)break\}})$',
            re.DOTALL,
        )
        mc = catch_re.match(body_to_break)
        if mc:
            try_tail, catch_hdr, _err_var, catch_body, catch_tail = mc.groups()
            setup = (
                f'/*__agStreamResyncPatch*/'
                f'var _ac=new AbortController(),_rs=!1,_lm=Date.now(),'
                f'_wh=typeof document!=="undefined"&&document.hidden,'
                f'_oa=()=>{{_ac.abort({d_arg}.signal.reason)}},'
                f'_tr=()=>{{if(!_rs&&!{d_arg}.signal.aborted){{_rs=!0;_ac.abort("agy_stream_resync")}}}},'
                f'_ov=()=>{{if(typeof document!=="undefined"){{if(document.visibilityState==="hidden")_wh=!0;else if(_wh){{_wh=!1;_tr()}}}}}},'
                f'_oh=()=>{{if(_wh||Date.now()-_lm>3E3)_wh=!1,_tr()}},'
                f'_isLoc=()=>{{try{{var _m=(typeof window!=="undefined"&&((window.__agConvModelIds&&window.__agConvModelIds[{_b_arg}])||window.__agActiveModelId))||"";return typeof _m==="string"&&_m.indexOf("agy-byok::local-huggingface::")===0}}catch(_){{return!1}}}};'
                f'{d_arg}.signal.addEventListener("abort",_oa,{{once:!0}});'
                f'if(typeof document!=="undefined")document.addEventListener("visibilitychange",_ov);'
                f'if(typeof window!=="undefined"){{window.addEventListener("agy:host-resume",_oh);window.addEventListener("online",_tr)}}'
                f'var _wd=setInterval(()=>{{if(!_rs&&!{d_arg}.signal.aborted&&({a_state}.status===2||{a_state}.executableStatus===2||{a_state}.executorLoopStatus===2||{a_state}.fullyIdle===!1)&&Date.now()-_lm>(_isLoc()?12E4:2E4))_tr()}},5E3);'
                f'try{{'
            )
            cleanup = (
                f'}}finally{{clearInterval(_wd);{d_arg}.signal.removeEventListener("abort",_oa);'
                f'if(typeof document!=="undefined")document.removeEventListener("visibilitychange",_ov);'
                f'if(typeof window!=="undefined"){{window.removeEventListener("agy:host-resume",_oh);window.removeEventListener("online",_tr)}}}}'
                f'{d_arg}.signal.aborted||{h_var}(await {g_var}({mda_fn}(_rs?50:{i_var},{d_arg}.signal)));'
            )
            else_clause = f'else{{{reset_stmt}}}' if reset_stmt else ''
            repl = (
                f'{hdr}{setup}'
                f'{req_try},{l_stream_var}={a_arg}({j_var},{{signal:_ac.signal}});var {k_flag}=!1;{for_hdr}_lm=Date.now();'
                f'{try_tail}{catch_hdr}if(!_rs){{{catch_body}}}{else_clause}{catch_tail}'
                f'{cleanup}'
            )
            new_window = window[:m.start()] + repl + window[m.end():]
            content = content[:win_start] + new_window + content[win_end:]
            print("[web-patch] Successfully patched v2.35 consumeAgentStateStream (__agStreamResyncPatch)")
            return content, True

    # v2.34.0 fallback (kda)
    kda_re = re.compile(
        r'(async function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)\)\{'
        r'var ([A-Za-z0-9_$]+)=e,([A-Za-z0-9_$]+)=e;try\{let \{initialStepsSlice:[^}]+\}=[^,]+,([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\(\3\),[A-Za-z0-9_$]+=[A-Za-z0-9_$]+,[A-Za-z0-9_$]+=0;'
        r'for\(;!\5\.signal\.aborted;\)\{if\([A-Za-z0-9_$]+\)\{[^}]+\}let [A-Za-z0-9_$]+=[A-Za-z0-9_$]+\(\);[A-Za-z0-9_$]+\?\.\([A-Za-z0-9_$]+\);)'
        r'(try\{let ([A-Za-z0-9_$]+)=[A-Za-z0-9_$]+\([^.]+\.StreamAgentStateUpdatesRequestSchema,\{[^}]+\}\)),([A-Za-z0-9_$]+)=\2\(\11,\{signal:\5\.signal\}\);(for await\(let [A-Za-z0-9_$]+ of \7\(\12\)\)\{\8\(\);try\{)'
        r'(.*?\[consumeAgentStateStream\] streamAgentStateUpdates error:.*?if\(!([A-Za-z0-9_$]+)\)break\})'
        r'\5\.signal\.aborted\|\|\8\(await \7\(new Promise\(([A-Za-z0-9_$]+)=>setTimeout\(\16,1E3\)\)\)\);',
        re.DOTALL,
    )
    m = kda_re.search(window)
    if not m:
        print("[web-patch] WARNING: consumeAgentStateStream pattern did not match in main.js", file=sys.stderr)
        return content, False

    (
        hdr, a_arg, _b_arg, _c_arg, d_arg, _f_arg,
        g_var, h_var, z_var,
        req_try, e_var, g_stream_var, for_hdr,
        body_to_break, g_flag, timer_arg,
    ) = m.groups()
    catch_re = re.compile(
        rf'(.*?\}})(catch\(([A-Za-z0-9_$]+)\)\{{{re.escape(h_var)}\(\);if\({re.escape(d_arg)}\.signal\.aborted\)break;let {re.escape(g_flag)}=!0;)(.*)(if\(!{re.escape(g_flag)}\)break\}})$',
        re.DOTALL,
    )
    mc = catch_re.match(body_to_break)
    if not mc:
        print("[web-patch] WARNING: consumeAgentStateStream catch block did not match in main.js", file=sys.stderr)
        return content, False

    try_tail, catch_hdr, _err_var, catch_body, catch_tail = mc.groups()

    setup = (
        f'/*__agStreamResyncPatch*/'
        f'var _ac=new AbortController(),_rs=!1,_lm=Date.now(),'
        f'_wh=typeof document!=="undefined"&&document.hidden,'
        f'_oa=()=>{{_ac.abort({d_arg}.signal.reason)}},'
        f'_tr=()=>{{if(!_rs&&!{d_arg}.signal.aborted){{_rs=!0;_ac.abort("agy_stream_resync")}}}},'
        f'_ov=()=>{{if(typeof document!=="undefined"){{if(document.visibilityState==="hidden")_wh=!0;else if(_wh){{_wh=!1;_tr()}}}}}},'
        f'_oh=()=>{{if(_wh||Date.now()-_lm>3E3)_wh=!1,_tr()}},'
        f'_isLoc=()=>{{try{{var _m=(typeof window!=="undefined"&&((window.__agConvModelIds&&window.__agConvModelIds[{_b_arg}])||window.__agActiveModelId))||"";return typeof _m==="string"&&_m.indexOf("agy-byok::local-huggingface::")===0}}catch(_){{return!1}}}};'
        f'{d_arg}.signal.addEventListener("abort",_oa,{{once:!0}});'
        f'if(typeof document!=="undefined")document.addEventListener("visibilitychange",_ov);'
        f'if(typeof window!=="undefined"){{window.addEventListener("agy:host-resume",_oh);window.addEventListener("online",_tr)}}'
        f'var _wd=setInterval(()=>{{if(!_rs&&!{d_arg}.signal.aborted&&({z_var}.status===2||{z_var}.executableStatus===2||{z_var}.executorLoopStatus===2||{z_var}.fullyIdle===!1)&&Date.now()-_lm>(_isLoc()?12E4:2E4))_tr()}},5E3);'
        f'try{{'
    )
    cleanup = (
        f'}}finally{{clearInterval(_wd);{d_arg}.signal.removeEventListener("abort",_oa);'
        f'if(typeof document!=="undefined")document.removeEventListener("visibilitychange",_ov);'
        f'if(typeof window!=="undefined"){{window.removeEventListener("agy:host-resume",_oh);window.removeEventListener("online",_tr)}}}}'
        f'{d_arg}.signal.aborted||{h_var}(await {g_var}(new Promise({timer_arg}=>setTimeout({timer_arg},_rs?50:1E3))));'
    )
    repl = (
        f'{hdr}{setup}'
        f'{req_try},{g_stream_var}={a_arg}({e_var},{{signal:_ac.signal}});{for_hdr}_lm=Date.now();'
        f'{try_tail}{catch_hdr}if(!_rs){{{catch_body}}}{catch_tail}'
        f'{cleanup}'
    )
    new_window = window[:m.start()] + repl + window[m.end():]
    content = content[:win_start] + new_window + content[win_end:]
    print("[web-patch] Successfully patched consumeAgentStateStream (__agStreamResyncPatch) into main.js")
    return content, True


def patch_composer_plus_button(content):
    """Fix Issue #1: prevent '+' Add context sheet dismissal from auto-focusing IME input."""
    if "__agComposerPlusPatch" in content:
        print("[web-patch] Composer '+' IME conflict patch already present in main.js")
        return content, False

    anchor = content.find('"aria-label":"Add context"')
    if anchor == -1:
        print("[web-patch] WARNING: Add context button anchor not found in main.js", file=sys.stderr)
        return content, False

    win_start = max(0, anchor - 300)
    win_end = min(len(content), anchor + 600)
    win = content[win_start:win_end]

    plus_re = re.compile(
        r'("aria-label":"Add context".*?[A-Za-z0-9_$]+\.createElement\([A-Za-z0-9_$]+,\{side:[^,]+,align:[^,]+,)(finalFocus:[A-Za-z0-9_$]+\?[A-Za-z0-9_$]+:void 0)(,className:)',
        re.DOTALL,
    )
    m = plus_re.search(win)
    if not m:
        print("[web-patch] WARNING: Composer '+' finalFocus pattern did not match in main.js", file=sys.stderr)
        return content, False

    new_win = win[:m.start()] + f'{m.group(1)}/*__agComposerPlusPatch*/finalFocus:!1{m.group(3)}' + win[m.end():]
    # Also ensure explicit button type so Android WebView never misinterprets button activation
    if 'type:"button","aria-label":"Add context"' not in new_win and '"type":"button","aria-label":"Add context"' not in new_win:
        new_win = new_win.replace('"aria-label":"Add context"', '"type":"button","aria-label":"Add context"', 1)
    content = content[:win_start] + new_win + content[win_end:]
    print("[web-patch] Successfully patched composer '+' menu IME conflict (__agComposerPlusPatch)")
    return content, True


def patch_default_project_dir(content):
    """Default new project folder picker to /storage/emulated/0."""
    if "__agDefaultProjectDirPatch" in content:
        print("[web-patch] Default project directory patch already present in main.js")
        return content, False

    modified = False

    # 1. Override Open Folder (Interactive) initialPath calculation to /storage/emulated/0
    open_re = re.compile(
        r'(let ([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.showInteractiveFolderPicker,\s*([A-Za-z0-9_$]+)=\3\.recordError,\s*)([A-Za-z0-9_$]+)=b\?[^;]+:"/"([,;])'
    )
    m_open = open_re.search(content)
    if m_open:
        prefix, _g_var, _ctx_var, _h_var, k_var, sep = m_open.groups()
        repl = f'{prefix}/*__agDefaultProjectDirPatch*/{k_var}="/storage/emulated/0"{sep}'
        content = content[:m_open.start()] + repl + content[m_open.end():]
        modified = True

    # 2. Guard inside interactive folder picker component so "/" or app-private paths default to /storage/emulated/0
    picker_re = re.compile(
        r'(\(\{isOpen:a,initialPath:b,onSelectFolder:c,onClose:d,fetchDirectoryContents:f,statPath:g,createDirectory:h\}\)=>\{)'
        r'var \[k,l\]=\(0,([A-Za-z0-9_$]+)\.useState\)\(b\),\[m,n\]=\(0,\2\.useState\)\(([A-Za-z0-9_$]+)\(b\)\),'
    )
    m_pick = picker_re.search(content)
    if m_pick:
        hdr, react_id, fmt_fn = m_pick.groups()
        repl = (
            f'{hdr}var _agInit=(!b||b==="/"||/^\\/data\\/(data|user\\/\\d+)\\//.test(b))?"/storage/emulated/0":b;'
            f'var [k,l]=(0,{react_id}.useState)(_agInit),[m,n]=(0,{react_id}.useState)({fmt_fn}(_agInit)),'
        )
        content = content[:m_pick.start()] + repl + content[m_pick.end():]
        modified = True

    if modified:
        print("[web-patch] Successfully patched default project directory to /storage/emulated/0 (__agDefaultProjectDirPatch)")
    else:
        print("[web-patch] WARNING: default project directory patterns did not match in main.js", file=sys.stderr)
    return content, modified


MOBILE_PROJECT_SETTINGS_MARKER = "/*__agMobileProjectSettingsPatch*/"
MOBILE_PROJECT_SETTINGS_CASES = 'case "Project General":case "Project Folders":case "Project Agent":'
MOBILE_PROJECT_SETTINGS_SWITCH_RE = re.compile(
    r'case "Project General":case "Project Folders":case "Project Agent":'
    r'return [A-Za-z0-9_$]+\.createElement\([A-Za-z0-9_$]+,null\);'
    r'case "Provide Feedback":return [A-Za-z0-9_$]+\.createElement\('
)


def _new_function_between(content, start, end):
    """True when a top-level `function X(` declaration starts between start and end."""
    return bool(re.search(r"(?:^|[\n;}])function [A-Za-z0-9_$]+\(", content[start:end]))


def _mobile_project_settings_switch_anchor(content):
    """Locate the injected mobile Project Settings cases inside the settings screen switcher.

    Returns (cases_offset, provide_feedback_offset) or (-1, -1). The cases are valid only
    when they sit inside the same function as the injected
    `/*__agMobileProjectSettingsPatch*/` marker (i.e. the `$Fc` renderer) and are followed
    immediately by that function's own `case "Provide Feedback":return <react_id>.createElement(`.
    """
    marker_at = content.find(MOBILE_PROJECT_SETTINGS_MARKER)
    if marker_at == -1:
        return -1, -1
    m = MOBILE_PROJECT_SETTINGS_SWITCH_RE.search(content, marker_at)
    if not m or _new_function_between(content, marker_at, m.start()):
        return -1, -1
    case_at = content.find('case "Provide Feedback":', m.start())
    return m.start(), case_at


def patch_mobile_project_settings(content):
    """Make Project Settings work on mobile Settings and via touch-hold on project folders."""
    if "__agMobileProjectSettingsPatch" in content:
        print("[web-patch] Mobile Project Settings patch already present in main.js")
        return content, False

    modified = False

    # 1. Add Project General / Folders / Agent / project:<id> handling to mobile settings screen switcher (tec)
    tec_re = re.compile(
        r'(function [A-Za-z0-9_$]+\(a,b=!0\)\{)(if\([A-Za-z0-9_$]+\.includes\(a\)\)return ([A-Za-z0-9_$]+)\.createElement\([A-Za-z0-9_$]+,\{screen:a\}\);switch\(a\)\{case "Account":)'
    )
    m_tec = tec_re.search(content)
    # Find Ugc (Project Settings component) right after tG/uG selector
    ugc_m = re.search(
        r'function ([A-Za-z0-9_$]+)\(\)\{var a=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),b=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),c=[A-Za-z0-9_$]+\(\),d=[A-Za-z0-9_$]+\(\),\{logEvent:f\}=[A-Za-z0-9_$]+\(\),\[g,h\]=[A-Za-z0-9_$]+\("main"\)',
        content,
    )
    if m_tec and ugc_m:
        tec_hdr, tec_body, react_id = m_tec.groups()
        ugc_fn, tg_sel, _ug_sel = ugc_m.groups()
        tec_repl = (
            f'{tec_hdr}{MOBILE_PROJECT_SETTINGS_MARKER}'
            f'if(typeof a==="string"&&a.startsWith("project:"))return {react_id}.createElement({ugc_fn},null);'
            f'{tec_body}'
        )
        content = content[:m_tec.start()] + tec_repl + content[m_tec.end():]
        # Also handle "Project General" / "Project Folders" / "Project Agent" inside the
        # *same* switch. This must be scoped to the settings screen switcher: main.js also
        # contains earlier `case "Provide Feedback":` occurrences in unrelated functions
        # (e.g. the screen-id -> display-title mapper DU), and patching one of those turns
        # the return value into a React element and leaves $Fc with `default:return null`
        # (blank Project General / Folders / Agent screens).
        marker_at = content.find(MOBILE_PROJECT_SETTINGS_MARKER)
        sw_target = f'case "Provide Feedback":return {react_id}.createElement('
        sw_anchor = content.find(sw_target, marker_at) if marker_at != -1 else -1
        if marker_at != -1 and sw_anchor != -1 and not _new_function_between(content, marker_at, sw_anchor):
            content = (
                content[:sw_anchor]
                + MOBILE_PROJECT_SETTINGS_CASES
                + f'return {react_id}.createElement({ugc_fn},null);'
                + content[sw_anchor:]
            )
            modified = True
        else:
            print(
                "[web-patch] WARNING: mobile Project Settings switch case anchor not found inside "
                "the settings screen switcher",
                file=sys.stderr,
            )
        modified = True

    # 2. Wire selectedProjectId / contextProjectId & Projects list into mobile settings container (xec)
    xec_anchor = content.find('isScreenVisible("Provide Feedback")')
    m_xec_hdr = None
    m_xec_ws = None
    xec_ws = 0
    xec_we = len(content)
    xec_hdr_re = re.compile(
        r'(var [A-Za-z0-9_$]+=\(\)=>\{var a=[A-Za-z0-9_$]+\(\),b=([A-Za-z0-9_$]+)\(\),c=([A-Za-z0-9_$]+)\(\)\.settings\.isScreenVisible\("Provide Feedback"\),\{sharedNavItems:d,globalScreens:f,workspaces:g,showWorkspacesSection:h\}=([A-Za-z0-9_$]+)\(\);'
        r'c=\[\.\.\.d\.filter\(([A-Za-z0-9_$]+)=>\5!=="Account"\),\.\.\.f,\.\.\.\(c\?\["Provide Feedback"\]:\[\]\)\];'
        r'var k=([A-Za-z0-9_$]+)\(!0\),l=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),m=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),\[n,p\]=\(0,([A-Za-z0-9_$]+)\.useState\)\(void 0\),q=c\.includes\(l\)\|\|d\.includes\(l\);'
        r'm===void 0&&n!==void 0\?p\(void 0\):m!==void 0&&m!==n&&q&&\(p\(m\),k\.path\[0\]!==l&&k\.replace\(\[l\]\)\);)'
        r'l=k\.path\.length;q=l===0;var r=k\.path\[0\]\?\?k\.exiting\[0\],t=r\?\.startsWith\("workspace:"\),\s*v=\s*\(\)=>\{m!==void 0&&b\(([A-Za-z0-9_$]+)\(void 0\)\);k\.pop\(\)\};'
    )
    xec_ws_re = re.compile(
        r'h&&([A-Za-z0-9_$]+)\.createElement\(\1\.Fragment,null,\1\.createElement\(([A-Za-z0-9_$]+),\{text:"Workspaces"\}\)'
    )
    if xec_anchor != -1:
        xec_ws = max(0, xec_anchor - 200)
        xec_we = min(len(content), xec_anchor + 2400)
        xec_win = content[xec_ws:xec_we]
        m_xec_hdr = xec_hdr_re.search(xec_win)
        m_xec_ws = xec_ws_re.search(xec_win)
    # Find sG, gbb, pG, mG, po, El, uec using anchored windows
    sg_anc = content.find('a=>a.settingsScreen.selectedProjectId')
    sg_win = content[max(0, sg_anc - 600):sg_anc + 120] if sg_anc != -1 else ''
    sg_m = re.search(r'(?:var |,)\s*([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.setActiveScreen,[^;]+,\s*([A-Za-z0-9_$]+)=\2\.navigateToProjectScreen,\s*([A-Za-z0-9_$]+)=\2\.setContextProjectId,[^;]+,\s*([A-Za-z0-9_$]+)=a=>a\.settingsScreen\.selectedProjectId,\s*([A-Za-z0-9_$]+)=a=>a\.settingsScreen\.contextProjectId', sg_win)
    po_win = content[ugc_m.start():ugc_m.start() + 600] if ugc_m else ''
    po_m = re.search(r'([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\(\),\{owningSidecar:[^;]+?([A-Za-z0-9_$]+)\(\1\.projectsStateProvider\)', po_win)
    uec_anc = content.find('`settings-nav-item-${a}`')
    uec_win = content[max(0, uec_anc - 140):uec_anc + 40] if uec_anc != -1 else ''
    uec_m = re.search(r'function ([A-Za-z0-9_$]+)\(\{text:a,label:b,onClick:c\}\)\{return [A-Za-z0-9_$]+\.createElement\("button",\{type:"button","data-testid":`settings-nav-item-\$\{a\}`', uec_win)
    lhc_anc = content.find('"data-testid":"settings-sidebar"')
    lhc_win = content[max(0, lhc_anc - 1800):lhc_anc] if lhc_anc != -1 else ''
    lhc_m = re.search(r'[a-z]=([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\),[a-z]=([A-Za-z0-9_$]+)\([a-z]\.projectsStateProvider\),[a-z]=([A-Za-z0-9_$]+)\(\)', lhc_win)
    ehc_anc = content.find('f.project.sidecar&&d.add(f.project.id)')
    ehc_win = content[max(0, ehc_anc - 220):ehc_anc + 60] if ehc_anc != -1 else ''
    ehc_m = re.search(r'function ([A-Za-z0-9_$]+)\(\)\{var a=[A-Za-z0-9_$]+\(\),b=[A-Za-z0-9_$]+\(a\.projectsStateProvider\)', ehc_win)
    if m_xec_hdr and m_xec_ws and sg_m and po_m and uec_m and lhc_m and ehc_m:
        xec_p1, _b_fn, lk_fn, _pec_fn, _filter_arg, _tfb_fn, _qg_sel, _vg_sel, react_id, og_fn = m_xec_hdr.groups()
        _r2, vec_fn = m_xec_ws.groups()
        mg_fn, _lg_obj, pg_fn, gbb_fn, sg_sel, tg_sel = sg_m.groups()
        _m_var, po_fn, el_fn = po_m.groups()
        uec_fn = uec_m.group(1)
        bl_fn, ap_sel, _el2, ghc_fn = lhc_m.groups()
        ehc_fn = ehc_m.group(1)

        proj_hook = (
            f'var _agCtxPid={bl_fn}({tg_sel});'
            f'var _agSelPid={bl_fn}({sg_sel});'
            f'var _agPid=_agCtxPid||_agSelPid;'
            f'var _agHideProjs=!!{lk_fn}().get("settings")?.hideProjects;'
            f'var _agApIds={bl_fn}({ap_sel});'
            f'var _agProjRaw={el_fn}({po_fn}().projectsStateProvider);'
            f'var _agArchived={ghc_fn}();'
            f'var _agSidecars={ehc_fn}();'
            f'var [_agShowAll,_agSetShowAll]=(0,{react_id}.useState)(!1);'
            f'var _agProjMap=(0,{react_id}.useMemo)(function(){{var _m=new Map();for(var _i=0,_arr=_agProjRaw||[];_i<_arr.length;_i++){{var _it=_arr[_i];if(_it&&_it.project&&_it.project.id)_m.set(_it.project.id,_it.project)}}return _m}},[_agProjRaw]);'
            f'var _agProjs=(0,{react_id}.useMemo)(function(){{var _ids=_agApIds||[],_out=[];for(var _i=0;_i<_ids.length;_i++){{var _id=_ids[_i];if(!_id||_id==="outside-of-project")continue;if(_agArchived&&_agArchived.has(_id))continue;if(_id!==_agPid&&_agSidecars&&_agSidecars.has(_id))continue;var _pr=_agProjMap.get(_id);if(_pr&&(_pr.isWorkspaceOnly||_pr.archived||(_id!==_agPid&&_pr.sidecar)))continue;_out.push({{id:_id,name:(_pr&&_pr.name)||_id}})}}return _out}},[_agApIds,_agArchived,_agSidecars,_agProjMap,_agPid]);'
            f'var _agVisProjs=_agShowAll||_agProjs.length<=3?_agProjs:_agProjs.slice(0,3);'
            f'var _agIsProjScreen=l==="Project General"||l==="Project Folders"||l==="Project Agent";'
            f'(0,{react_id}.useEffect)(function(){{if(_agPid&&_agIsProjScreen){{var _pk="project:"+_agPid;if(k.path[0]!==_pk)k.replace([_pk])}}}},[_agPid,_agIsProjScreen]);'
        )
        v_new = (
            f'l=k.path.length;q=l===0;var r=k.path[0]??k.exiting[0],t=r?.startsWith("workspace:"),'
            f'v=()=>{{m!==void 0&&b({og_fn}(void 0));if(r&&r.startsWith("project:"))b({mg_fn}("General"));k.pop()}};'
        )
        proj_section = (
            f'!_agHideProjs&&_agProjs.length>0&&{react_id}.createElement({react_id}.Fragment,null,'
            f'{react_id}.createElement({vec_fn},{{text:"Projects"}}),'
            f'_agVisProjs.map(function(x){{var pid=x.id,pname=x.name;'
            f'return {react_id}.createElement({uec_fn},{{key:pid,text:"project-"+pid,label:pname,'
            f'onClick:function(){{b({gbb_fn}(pid));b({pg_fn}({{projectId:pid}}));k.push("project:"+pid)}}}})}}),'
            f'_agProjs.length>3&&{react_id}.createElement("button",{{type:"button",'
            f'className:"mx-1 px-3 py-2 text-sm font-medium text-muted-foreground hover:text-foreground border-none bg-transparent text-left cursor-pointer outline-none select-none",'
            f'onClick:function(){{_agSetShowAll(function(s){{return !s}})}}}},_agShowAll?"Show Less":"Show All ("+_agProjs.length+")")),'
        )
        new_win = (
            xec_win[:m_xec_hdr.start()]
            + xec_p1 + proj_hook + v_new
            + xec_win[m_xec_hdr.end():m_xec_ws.start()]
            + proj_section + xec_win[m_xec_ws.start():]
        )
        content = content[:xec_ws] + new_win + content[xec_we:]
        modified = True

    if modified:
        print("[web-patch] Successfully patched mobile Project Settings (__agMobileProjectSettingsPatch)")
    else:
        print("[web-patch] WARNING: mobile Project Settings patterns did not match in main.js", file=sys.stderr)
    return content, modified


def patch_remote_avatar_spacer(content):
    """Remove empty right-side avatarSpacer gap on Remote Control top bars."""
    if "__agRemoteAvatarSpacerPatch" in content:
        print("[web-patch] Remote Control avatarSpacer patch already present in main.js")
        return content, False

    target = "avatarSpacer:{feature:!0},browserSubagentGlicHost:"
    repl = "/*__agRemoteAvatarSpacerPatch*/avatarSpacer:{feature:!1},browserSubagentGlicHost:"
    if target not in content:
        print("[web-patch] WARNING: Remote Control avatarSpacer pattern did not match in main.js", file=sys.stderr)
        return content, False

    content = content.replace(target, repl, 1)
    print("[web-patch] Successfully patched Remote Control avatarSpacer (__agRemoteAvatarSpacerPatch)")
    return content, True


def patch_google_accounts_hooks(content):
    """Hook userStatus sync and quota summary for Google Accounts display and seamless refresh."""
    if "__agGoogleAccountsPatch" in content:
        print("[web-patch] Google Accounts quota hooks already present in main.js")
        return content, False

    modified = False

    us_target = "let {userStatus:p}=l(await k(a.getUserStatus()));if(!f()){if(p){"
    us_idx = content.find(us_target)
    if us_idx != -1:
        fn_win = content[max(0, us_idx - 350):us_idx]
        fn_m = re.search(r'async function ([A-Za-z0-9_$]+)\(\{agentService:a,store:b,', fn_win)
        sync_fn = fn_m.group(1) if fn_m else "bzc"
        reset_win = content[us_idx:min(len(content), us_idx + 3500)]
        rst_m = re.search(
            r'a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\),a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\)(?:,a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\))?',
            reset_win,
        )
        reset_calls = ""
        if rst_m:
            reset_calls = "".join(f"b.dispatch({g}.util.resetApiState());" for g in rst_m.groups() if g)
        else:
            reset_calls = "b.dispatch(gD.util.resetApiState());b.dispatch(aC.util.resetApiState());b.dispatch(XC.util.resetApiState());"
        us_repl = (
            us_target
            + "/*__agGoogleAccountsPatch*/"
            + "try{window.__agGoogleAccounts?.patchUserStatus?.(p)}catch(_){}"
            + f"var _agRefreshUs=()=>{{try{{return {sync_fn}({{agentService:a,store:b,geminiModelsOnly:c,onTelemetrySettingChanged:d,isDisposed:()=>!1,onStatusUnavailable:g,ifFetchFails:\"keepStatus\"}})}}catch(_){{}}}};"
            + f"var _agHelpers={{resetCaches:()=>{{try{{{reset_calls}}}catch(_){{}}}}}};"
            + "window.__agUserStatusRefresh=()=>{try{_agHelpers.resetCaches();return _agRefreshUs()}catch(_){}};"
            + "try{window.__agGoogleAccounts?.onUserStatus?.(p,b,a,_agRefreshUs,_agHelpers)}catch(_){}"
        )
        content = content[:us_idx] + us_repl + content[us_idx + len(us_target):]
        modified = True

    # Hook ezc() cloudCodeService.retrieveUserQuotaSummary so refreshLiveQuota works immediately in v2.40.0+
    puc_target = 'function ezc(){var a=qm(),b=pm(),c=(0,F.useContext)(Nz),d=rm(mm),f=Ld()?.core.authService,'
    puc_repl = (
        'function ezc(){var a=qm(),b=pm(),c=(0,F.useContext)(Nz),d=rm(mm),f=Ld()?.core.authService,'
        '_agCc=Ld()?.core.cloudCodeService;'
        '(0,F.useEffect)(()=>{if(_agCc&&typeof _agCc.retrieveUserQuotaSummary==="function")'
        'try{window.__agGoogleAccounts?.setQuotaFetcher?.(_agCc.retrieveUserQuotaSummary.bind(_agCc))}catch(_){}},[_agCc]);'
        'var '
    )
    if puc_target in content:
        content = content.replace(puc_target, puc_repl, 1)
        modified = True

    ifb_target = 'if(!a)return fD;try{let {response:h}=g(await f(d===void 0?a(c):a(c,d)));return Xhb(h)}'
    ifb_repl = (
        'if(!a)return fD;'
        'if(d===void 0)try{window.__agGoogleAccounts?.setQuotaFetcher?.(a)}catch(_){}'
        'try{let {response:h}=g(await f(d===void 0?a(c):a(c,d)));'
        'if(d===void 0)try{window.__agGoogleAccounts?.onQuotaSummary?.(h)}catch(_){}'
        'return Xhb(h)}'
    )
    h9a_target = "let {response:g}=f(await d(a(c)));return{groups:g?.groups??[],description:g?.description,isInitialized:!0}"
    h9a_repl = "let {response:g}=f(await d(a(c)));try{window.__agGoogleAccounts?.onQuotaSummary?.(g)}catch(_){}return{groups:g?.groups??[],description:g?.description,isInitialized:!0}"
    if ifb_target in content:
        content = content.replace(ifb_target, ifb_repl, 1)
        modified = True
    elif h9a_target in content:
        content = content.replace(h9a_target, h9a_repl, 1)
        modified = True

    if modified and "__agGoogleAccountsPatch" in content:
        print("[web-patch] Successfully patched Google Accounts quota hooks (__agGoogleAccountsPatch)")
    else:
        print("[web-patch] WARNING: Google Accounts quota hooks did not match in main.js", file=sys.stderr)
    return content, modified


def patch_hybrid_models(content):
    """Separate Custom API Key models into their own Model Picker section and disable BYOK on Cloud Remote."""
    if "__agHybridModelsPatch" in content and "__agCloudRemoteByokFilterPatch" in content:
        print("[web-patch] Hybrid models & Cloud Remote BYOK filter patch already present in main.js")
        return content, False

    modified = False

    # 1. Detect Cloud Remote (BACKEND_TYPE_REMOTE_AICODE = 2/3 or remote-agent) in ERd while keeping
    #    Local (1) and Paired Remote Desktop (BACKEND_TYPE_REMOTE_CONTROL = 4 / q !== void 0) enabled.
    mdd_top_target = (
        'function ERd({placement:a,conversationId:b,fallbackConversationId:c,isSideQuestion:d=!1,canStartSideQuestion:f=!d,bestOfNConfig:g,footerExtra:h,orchestratorPickable:k=!0}){'
        'var l=GJ(),{cascadeContext:m}=JI(),n=m.state?.agentStateProvider,p=qm(),q=jV(b,c),r=kV(b,c),'
    )
    mdd_top_repl = (
        'function ERd({placement:a,conversationId:b,fallbackConversationId:c,isSideQuestion:d=!1,canStartSideQuestion:f=!d,bestOfNConfig:g,footerExtra:h,orchestratorPickable:k=!0}){'
        '/*__agCloudRemoteByokFilterPatch*/'
        'var l=GJ(),{cascadeContext:m}=JI(),n=m.state?.agentStateProvider,p=qm(),q=jV(b,c),r=kV(b,c),'
        '_agIsByokOpt=ia=>!!(ia&&((typeof ia.modelId==="string"&&(ia.modelId.indexOf("agy-byok::")===0||ia.modelId==="gemini-pro-orchestrator-hybrid"))||ia.tagTitle==="Hybrid"||(typeof ia.value==="number"&&ia.value>=2500&&ia.value<=2650))),'
        '_agCid=c??b,'
        '_agCidRes=rm(ia=>_agCid!==void 0&&Ro(ia,_agCid)===void 0?gV(ia,_agCid):void 0)??_agCid,'
        '_agBt=FM(_agCidRes,void 0,!1),'
        '_agDp=uO(),_agDok=jZ(),_agDpid=_agDp&&_agDok?_agDp:void 0,_agPms=Ld()?.core.projectManagementService,'
        '_agDps=um((0,F.useMemo)(()=>_agDpid&&_agPms?_agPms.getProjectStateProvider(_agDpid):void 0,[_agDpid,_agPms])),'
        '_agClEn=um(_agPms?.cloudEnabledProvider)??!0,'
        '_agDenv=rm(ia=>_agDpid?ia.newConvoResourceSelector?.selectedEnvironmentByProject?.[_agDpid]:void 0),'
        '_agDbt=_agDps?.project?.backendType,'
        '_agDraftCloud=_agDok&&(IY(_agDbt,_agDenv,_agClEn)||_agDbt===2||_agDbt===3),'
        '_agIsCloudRemote=q===void 0&&(r==="remote-agent"||(_agCidRes!==void 0?(_agBt===2||_agBt===3):_agDraftCloud)),'
    )
    mdd_seed_target = '(0,F.useEffect)(()=>{b===void 0||B||y||!R||p(Obb({conversationId:b,model:R.value,customLabel:R.isCustom?R.label:void 0,...(r!==void 0&&{scope:r})}))},[b,B,y,R,p,r]);'
    mdd_seed_repl = (
        '(0,F.useEffect)(()=>{b===void 0||B||y||!R||(_agIsCloudRemote&&_agIsByokOpt(R))||p(Obb({conversationId:b,model:R.value,customLabel:R.isCustom?R.label:void 0,...(r!==void 0&&{scope:r})}))},[b,B,y,R,p,r,_agIsCloudRemote]);'
        '(0,F.useEffect)(()=>{if(typeof window!=="undefined"&&R&&typeof R.modelId==="string"){window.__agActiveModelId=R.modelId;if(b)(window.__agConvModelIds=window.__agConvModelIds||{})[b]=R.modelId}},[b,R]);'
        '(0,F.useEffect)(()=>{if(_agIsCloudRemote&&!M&&!y&&R&&_agIsByokOpt(R)&&(b!==void 0||r==="remote-agent")){var _gf=(u||[]).find(ia=>ia&&!ia.disabled&&!_agIsByokOpt(ia)&&!PU(ia)&&ia.value!==H.Model.UNSPECIFIED);_gf&&p(Mbb({conversationId:b,...(c!==void 0&&{fallbackConversationId:c}),model:_gf.value,...(r!==void 0&&{scope:r})}))}},[_agIsCloudRemote,M,y,R,u,b,c,r,p]);'
    )
    mdd_w_target = (
        'V=(0,F.useCallback)((wa,ma)=>{if(!M){l(Bh.MODEL_CHANGED,"model_selector_button",{extra:{name:wa.label,...(ma&&{context_window:ma})}});'
        'var na=wa.isCustom?wa:CRd(u,t,wa.label);if(na){wa=n?.getState();let va=wa?.trajectorySlice;p(Mbb({conversationId:b,...(c!==void 0&&{fallbackConversationId:c}),model:na.value,customLabel:na.isCustom?na.label:void 0,contextWindow:ma,pick:{atStep:va?.totalStepsLength||\n'
        'va?.stepsInSlice.length||0,queuedMessageIds:k_c(wa)},...(r!==void 0&&{scope:r})}));Z(na)}else console.error(`[Model Select] Invalid model label: ${wa.label}`);S()?.focus()}},[M,p,u,t,b,c,S,l,n,Z,r])'
    )
    mdd_w_repl = (
        'V=(0,F.useCallback)((wa,ma)=>{if(!M&&!(_agIsCloudRemote&&_agIsByokOpt(wa))){l(Bh.MODEL_CHANGED,"model_selector_button",{extra:{name:wa.label,...(ma&&{context_window:ma})}});'
        'var na=wa.isCustom?wa:CRd(u,t,wa.label);if(na&&!(_agIsCloudRemote&&_agIsByokOpt(na))){wa=n?.getState();let va=wa?.trajectorySlice;p(Mbb({conversationId:b,...(c!==void 0&&{fallbackConversationId:c}),model:na.value,customLabel:na.isCustom?na.label:void 0,contextWindow:ma,pick:{atStep:va?.totalStepsLength||\n'
        'va?.stepsInSlice.length||0,queuedMessageIds:k_c(wa)},...(r!==void 0&&{scope:r})}));Z(na)}else if(!na)console.error(`[Model Select] Invalid model label: ${wa.label}`);S()?.focus()}},[M,p,u,t,b,c,S,l,n,Z,r,_agIsCloudRemote])'
    )
    mdd_idd_target = 'F.createElement(ARd,{placement:a,selectedModel:k,setSelectedModel:V,'
    mdd_idd_repl = 'F.createElement(ARd,{placement:a,selectedModel:k,setSelectedModel:V,isCloudRemote:_agIsCloudRemote,'
    if mdd_top_target in content and mdd_seed_target in content and mdd_w_target in content and mdd_idd_target in content:
        content = (
            content.replace(mdd_top_target, mdd_top_repl, 1)
            .replace(mdd_seed_target, mdd_seed_repl, 1)
            .replace(mdd_w_target, mdd_w_repl, 1)
            .replace(mdd_idd_target, mdd_idd_repl, 1)
        )
        modified = True
    else:
        print(
            f"[web-patch] WARNING: ERd Cloud Remote BYOK filter patterns did not match "
            f"(top={mdd_top_target in content}, seed={mdd_seed_target in content}, "
            f"w={mdd_w_target in content}, idd={mdd_idd_target in content})",
            file=sys.stderr,
        )

    # 2. Model Picker dropdown (sRd): separate Google Account and Custom API Key sections,
    #    disabling BYOK rows with clear "Local / Desktop only" badge on Cloud Remote.
    cmd_target = (
        'var sRd=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l,emptyMessage:m}=ZU(),'
        'n=k?.isBestOfNEnabled??!1,p=a!==void 0&&!n,{available:q,locked:r}=F.useMemo(()=>p?pRd(b):{available:b,locked:[]},[p,b]);'
        'if(l)return F.createElement(SQd,{refreshModels:c});var t=b.some(v=>v.options.length>0);'
        'a=F.createElement(F.Fragment,null,F.createElement("div",{"data-testid":"model-selector-header",className:"text-sm px-2 pb-1 text-muted-foreground font-medium"},\n'
        'n?"Best of N Models":"Model"),'
        't?q.map(v=>v.options.length>0&&F.createElement(oRd,{key:v.groupName,group:v})):'
        'F.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},F.createElement("span",{className:"text-sm opacity-50 text-center"},m??"No models available"),F.createElement(RQd,{refreshModels:c})),'
    )
    cmd_repl = (
        'var sRd=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l,emptyMessage:m,isCloudRemote:_agCloud}=ZU(),'
        'n=k?.isBestOfNEnabled??!1,p=a!==void 0&&!n,{available:q,locked:r}=F.useMemo(()=>p?pRd(b):{available:b,locked:[]},[p,b]);'
        'if(l)return F.createElement(SQd,{refreshModels:c});'
        '/*__agHybridModelsPatch*/'
        'var _isLocalHf=o=>!!(o&&typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::local-huggingface::")===0);'
        'var _isByok=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("o")
        + '));'
        'var _gGroups=[],_byokOpts=[],_localHfOpts=[];'
        'q.forEach(x=>{var _go=[];(x.options||[]).forEach(o=>{if(_isLocalHf(o)){_localHfOpts.push(_agCloud?{...o,disabled:!0,tagTitle:"Local / Desktop only",tagDescription:"Local HF models run offline on Android and are unavailable on Cloud Remote."}:o)}else if(_isByok(o)){_byokOpts.push(_agCloud?{...o,disabled:!0,tagTitle:"Local / Desktop only",tagDescription:"Custom API Key (BYOK) models run locally on Android or via Paired Remote Desktop and are unavailable on Cloud Remote."}:o)}else{_go.push(o)}});if(_go.length>0)_gGroups.push({...x,options:_go})});'
        'var _agRemote=!!window.__APP_CONFIG__?.isRemoteControl;'
        'var _agCanRemoteByok=_agRemote&&!_agCloud&&typeof window.__agRemoteDesktop?.openByokSettings==="function";'
        'var t=_gGroups.length>0||_byokOpts.length>0||_localHfOpts.length>0;'
        'a=F.createElement(F.Fragment,null,'
        'F.createElement("div",{"data-testid":"model-selector-header",className:"text-sm px-2 pb-1 text-muted-foreground font-medium"},n?"Best of N Models":((_byokOpts.length>0||_localHfOpts.length>0)?"Google Account":"Model")),'
        't?(_gGroups.length>0?_gGroups.map(v=>F.createElement(oRd,{key:v.groupName,group:v})):null):'
        'F.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},F.createElement("span",{className:"text-sm opacity-50 text-center"},m??"No models available"),F.createElement(RQd,{refreshModels:c})),'
        '!n&&_localHfOpts.length>0&&F.createElement(F.Fragment,null,'
        'F.createElement(XK,{className:"shrink-0 !mx-0"}),'
        'F.createElement("div",{"data-testid":"local-hf-section-header",className:"flex items-center justify-between gap-2 px-2 pt-1 pb-0.5 text-xs font-medium text-muted-foreground"},'
        'F.createElement("span",{className:"inline-flex items-center gap-1.5 min-w-0"},"Local HF",_agCloud&&F.createElement("span",{"data-testid":"local-hf-cloud-disabled-badge",className:"text-[10px] font-medium px-1.5 py-0.5 rounded-full bg-secondary text-muted-foreground"},"Local / Desktop only")),'
        'F.createElement("button",{type:"button","data-testid":"local-hf-manage-btn",className:"text-xs text-primary hover:underline cursor-pointer bg-transparent border-0 p-0 shrink-0",onClick:ev=>{ev.stopPropagation();window.__agOpenAiModelsModal?.(null,"local")}},"Manage")),'
        'F.createElement(oRd,{key:"agy-local-hf-section",group:{groupName:"Local HF",options:_localHfOpts}})),'
        '!n&&(_byokOpts.length>0||window.__agAiModels||_agCanRemoteByok)&&F.createElement(F.Fragment,null,'
        'F.createElement(XK,{className:"shrink-0 !mx-0"}),'
        'F.createElement("div",{"data-testid":"byok-section-header",className:"flex items-center justify-between gap-2 px-2 pt-1 pb-0.5 text-xs font-medium text-muted-foreground"},'
        'F.createElement("span",{className:"inline-flex items-center gap-1.5 min-w-0"},"Custom API Key",_agCloud&&F.createElement("span",{"data-testid":"byok-cloud-disabled-badge",className:"text-[10px] font-medium px-1.5 py-0.5 rounded-full bg-secondary text-muted-foreground"},"Local / Desktop only")),'
        'F.createElement("button",{type:"button","data-testid":_agRemote?"byok-remote-manage-btn":"byok-local-manage-btn",className:"text-xs text-primary hover:underline cursor-pointer bg-transparent border-0 p-0 shrink-0",onClick:ev=>{ev.stopPropagation();(_agRemote?window.__agRemoteDesktop?.openByokSettings:window.__agOpenAiModelsModal)?.()}},_agRemote?"Android Keys":"Manage")),'
        '_byokOpts.length>0?F.createElement(oRd,{key:"agy-byok-section",group:{groupName:"Custom API Key",options:_byokOpts}}):'
        '(_agCloud?F.createElement("div",{"data-testid":"byok-cloud-disabled-note",className:"px-2 py-1.5 text-xs text-muted-foreground opacity-75"},"Local / Desktop only \u2014 unavailable on Cloud Remote"):'
        '(_agRemote?F.createElement(TK,{"data-testid":"byok-remote-enable-row",onClick:()=>{window.__agRemoteDesktop?.openByokSettings?.()}},F.createElement("span",{className:"text-xs text-muted-foreground"},"+ Use Android API Keys on Desktop...")):'
        'F.createElement(TK,{onClick:()=>{window.__agOpenAiModelsModal?.()}},F.createElement("span",{className:"text-xs text-muted-foreground"},"+ Configure API Key models..."))))),'
    )
    if cmd_target in content:
        content = content.replace(cmd_target, cmd_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: cmd pattern did not match in main.js", file=sys.stderr)

    locked_target = 'function pRd(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||PU(d)?!0:(b.push(d),!1))})),locked:b}}'
    locked_repl = ('function pRd(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||PU(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("d")
        + '?!0:(b.push(d),!1))})),locked:b}}')
    if locked_target in content:
        content = content.replace(locked_target, locked_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: pRd locked pattern did not match in main.js", file=sys.stderr)

    # 3. Model picker row label (nRd): readable 2-line clamp, strip internal "prof_<id>::" prefix,
    #    full text kept in title. Replaces the single-line ellipsis clipping.
    row_label_target = (
        'F.createElement("span",{"data-testid":"model-selector-row-label-text",className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] text-sm text-left"},Y)'
    )
    row_label_repl = (
        'F.createElement("span",{"data-testid":"model-selector-row-label-text",className:"min-w-0 flex-1 text-sm text-left",title:Y,style:{display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2",overflow:"hidden",overflowWrap:"anywhere"}},String(Y==null?"":Y).replace(/^prof_[A-Za-z0-9_-]+::/,""))'
    )
    if row_label_target in content:
        content = content.replace(row_label_target, row_label_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: nRd row label pattern did not match in main.js", file=sys.stderr)

    if modified and "__agHybridModelsPatch" in content and "__agCloudRemoteByokFilterPatch" in content:
        print("[web-patch] Successfully patched Hybrid Custom API Key section & Cloud Remote BYOK filter (__agHybridModelsPatch / __agCloudRemoteByokFilterPatch)")
    return content, modified


def patch_hybrid_orchestrator(content):
    """Enable Google <-> Custom API Key pairing in Orchestrator and expose __agOrchestratorBridge."""
    if "__agHybridOrchestratorPatch" in content:
        print("[web-patch] Hybrid orchestrator patch already present in main.js")
        return content, False

    modified = False

    # 0. Group BYOK ::effort= variants cleanly inside Lzc / Mzc (matching Google effort submenus)
    rb_target = 'for(let [r,t]of d)c.byOption.set(t,{groupKey:b,effort:r})}GU.set(a,c);return a}}'
    rb_repl = (
        'for(let [r,t]of d)c.byOption.set(t,{groupKey:b,effort:r})}'
        'var _eo=["none","minimal","low","medium","high","xhigh","max"],'
        '_el={none:"Off",minimal:"Minimal",low:"Low",medium:"Medium",high:"High",xhigh:"Extra High",max:"Max"},'
        '_bm=new Map;'
        'for(let [mid,opt]of f){var _m=/^(agy-byok::.+?)::effort=(none|minimal|low|medium|high|xhigh|max)$/.exec(mid);if(!_m)continue;var _gk=_m[1],_ef=_m[2],_be=_bm.get(_gk);_be||(_be=new Map,_bm.set(_gk,_be));_be.has(_ef)||_be.set(_ef,[mid,opt])}'
        'for(let [_gk,_be]of _bm){if(_be.size<2)continue;var _d=new Map,_l=[],_q=new Map;'
        'for(let _ef of _eo){var _hit=_be.get(_ef);if(!_hit)continue;_d.set(_ef,_hit[1]);_l.push(_ef);_q.set(_ef,_el[_ef]||_ef)}'
        'if(_d.size<2)continue;var _f0=_d.get(_l[0]),'
        '_dn=(_f0?.label||_gk).replace(/\\s*\\((Off|None|Minimal|Low|Medium|High|Extra\\s*High|XHigh|Max)\\)\\s*$/i,"").trim()||_gk,'
        '_de=_d.has("medium")?"medium":_d.has("high")?"high":(_l.find(e=>e!=="none")??_l[0]);'
        'a.set(_gk,_d);Jzc.set(_d,_l);c.groupsByKey.set(_gk,{displayName:_dn,byEffort:_d,labels:_q,defaultEffort:_de});'
        'c.groupsByDisplayName.set(_dn,c.groupsByDisplayName.has(_dn)?null:_gk);'
        'for(let [_ef,_hit]of _be){c.byModelId.has(_hit[0])||c.byModelId.set(_hit[0],{groupKey:_gk,effort:_ef});c.byOption.set(_hit[1],{groupKey:_gk,effort:_ef})}}'
        'GU.set(a,c);return a}}'
    )
    sb_target = 'var Mzc=(a,b)=>{if(a.length===0)return new Map;if(b&&Object.keys(b).length>0&&(b=Lzc(a,b)))return b;'
    sb_repl = 'var Mzc=(a,b)=>{if(a.length===0)return new Map;if(((b&&Object.keys(b).length>0)||a.some(o=>o?.modelId?.includes("::effort=")))&&(b=Lzc(a,b||{})))return b;'
    if rb_target in content and sb_target in content:
        content = content.replace(rb_target, rb_repl, 1).replace(sb_target, sb_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: Lzc/Mzc pattern did not match in main.js", file=sys.stderr)

    # 1. Unlock orchestrator visibility + include all unlocked Google & BYOK models in SU/QU
    vis_target = 'isVisible(a){var b=this.config[a];return b?Ik(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}'
    vis_repl = 'isVisible(a){if(a==="orchestratorModel"||a==="orchestratorExecutorModel")return!0;var b=this.config[a];return b?Ik(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}'
    if vis_target in content:
        content = content.replace(vis_target, vis_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: isVisible pattern did not match in main.js", file=sys.stderr)

    xw_target = (
        'function QU(a,b,c=RU){var d=f=>(f.modelId?Tzc.exec(f.modelId)?.[1]:void 0)??FU(f)?.effort??"";for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(Tzc,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>Wzc.indexOf(d(h))>Wzc.indexOf(d(g))?h:g)}'
    )
    xw_repl = (
        'function QU(a,b,c=RU){var d=f=>(f.modelId?Tzc.exec(f.modelId)?.[1]:void 0)??FU(f)?.effort??"",_pb=l=>l.find(g=>d(g)==="high")??l.find(g=>d(g)==="medium")??l.reduce((g,h)=>Wzc.indexOf(d(h))>Wzc.indexOf(d(g))?h:g);for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(Tzc,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>Wzc.indexOf(d(h))>Wzc.indexOf(d(g))?h:g);var _go=a.filter(g=>g&&g.modelId&&g.modelId.indexOf("agy-byok::")!==0);return _go.length>0?_pb(_go):(a.length>0?_pb(a):void 0)}'
    )
    zw_target = (
        'function SU(a,b,c=RU){var d=new Set(b==="orchestrator"?c.orchestrators:c.executors);return a.filter(f=>!f.disabled&&!f.isCustom&&f.value!==H.Model.UNSPECIFIED&&!PU(f)&&f.modelId!==void 0&&d.has(f.modelId.replace(Tzc,"")))}'
    )
    zw_repl = (
        'function SU(a,b,c=RU){/*__agHybridOrchestratorPatch*/var d=new Set(b==="orchestrator"?c.orchestrators:c.executors),_isB=f=>f.modelId.indexOf("agy-byok::")===0,_ok=a.filter(f=>!f.disabled&&f.value!==H.Model.UNSPECIFIED&&!PU(f)&&f.modelId!==void 0&&(_isB(f)||!f.isCustom)),_gm=[],_ge=[],_bm=[];for(let f of _ok){if(_isB(f))_bm.push(f);else if(d.size===0||d.has(f.modelId.replace(Tzc,"")))_gm.push(f);else _ge.push(f)}return[..._gm,..._ge,..._bm]}'
    )
    if xw_target in content and zw_target in content:
        content = content.replace(xw_target, xw_repl, 1).replace(zw_target, zw_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: QU/SU pattern did not match in main.js", file=sys.stderr)

    # 2. Separate Google Account vs Custom API Key rows in bBc (Orchestrator submenus + Settings)
    xb_target = (
        'var bBc=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l})=>{var m=LJb();(0,F.useContext)(YAc);var n=v=>{if(l!==void 0)a:switch(v){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${v}`);}},p=v=>v?IU(v,b)??JU(v,b)?.base:void 0,q=p(c),r=p(d),t=(0,F.useMemo)(()=>a.some(v=>v.kind==="model"?fAc(v.option.iconDetails):!!VU(...Array.from(v.group.byEffort.values(),\n'
        'u=>u.iconDetails))),[a]);return F.createElement(F.Fragment,null,g&&F.createElement(F.Fragment,null,F.createElement(TK,{"data-testid":"orchestrator-picker-default",selected:g.selected,className:t?"gap-1.5!":void 0,onClick:v=>{n("default",v.currentTarget);g.onPick();m()}},F.createElement(WU,{iconDetails:void 0,reserveSlot:t}),F.createElement("span",{className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},\n'
        '"Default (Gemini Pro)")),a.length>0&&F.createElement(XK,null)),a.map(v=>{if(v.kind==="model"||k){var u=v.kind==="family"&&d!==void 0&&r===v.groupKey;let B=v.kind==="family"?u?d:v.group.byEffort.get(KU(b,k?void 0:c,v.groupKey)??v.group.efforts[0])??v.group.byEffort.get(v.group.efforts[0]):v.option;if(!B)return null;u=v.kind==="family"?v.groupKey:v.option.value;var x=v.kind==="family"?v.group.base:k?Uzc(v.option,b,!0):v.option.label;let C=v.kind==="family"?q===v.groupKey:v.option.value===c?.value;v=\n'
        'v.kind==="family"?VU(C?c?.iconDetails:void 0,B.iconDetails,...Array.from(v.group.byEffort.values(),D=>D.iconDetails)):VU(v.option.iconDetails);return F.createElement(TK,{key:u,"data-testid":"orchestrator-picker-row","data-model-label":x,selected:C,className:t?"gap-1.5!":void 0,onClick:D=>{n("model",D.currentTarget);f(B);m()}},F.createElement(WU,{iconDetails:v,reserveSlot:t}),F.createElement("span",{className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},\n'
        'x))}var y=v.group;v=v.groupKey;u=q===v;var z=KU(b,c,v)??y.efforts[0];x=y.byEffort.get(z);x=VU(x?.iconDetails,...Array.from(y.byEffort.values(),B=>B.iconDetails));var A=B=>{var C=y.byEffort.get(B);return C?NU(B,b,C):B};return F.createElement($K,{key:v,title:y.base},F.createElement(aL,{selected:u,"data-testid":"orchestrator-picker-row","data-model-base":y.base,onDesktopClick:()=>{var B=y.byEffort.get(z);B&&(n("model"),f(B),m())}},F.createElement(WU,{iconDetails:x,reserveSlot:t}),F.createElement("span",\n'
        '{className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] text-left"},y.base),F.createElement("span",{className:"shrink-0 opacity-70 supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},A(z))),F.createElement(SK,{side:"right",\n'
        'align:"start",collisionBoundary:h,className:"min-w-40"},F.createElement(VK,{value:u?z:"",onValueChange:B=>{if(B=y.byEffort.get(B))n("effort_level"),f(B),m()}},y.efforts.map(B=>F.createElement(WK,{key:B,value:B},F.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":B},A(B)))))))}))};'
    )
    xb_repl = (
        'var bBc=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>{var m=LJb();(0,F.useContext)(YAc);var n=v=>{if(l!==void 0)a:switch(v){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${v}`);}},p=v=>v?IU(v,b)??JU(v,b)?.base:void 0,q=p(c),r=p(d),t=(0,F.useMemo)(()=>a.some(v=>v.kind==="model"?fAc(v.option.iconDetails):!!VU(...Array.from(v.group.byEffort.values(),u=>u.iconDetails))),[a]),'
        '_agDl=o=>{var s=o==null?"":String(o),_r=s.replace(/^prof_[A-Za-z0-9_-]+::/,"");return _r||s},'
        '_agCl={display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2",overflow:"hidden",overflowWrap:"anywhere"},'
        '_hideByok=!!(_hm&&!_hm.enabled),_showHyb=!!(_hm&&_hm.enabled),_cloudBlk=!!(_hm&&_hm.isCloudRemote),'
        '_hp=_showHyb?p(_hm.plannerOpt):void 0,_hpVal=_showHyb?_hm.plannerOpt?.value:void 0,'
        '_he=_showHyb?(_hm.executorGroupKey??p(_hm.executorOpt)):void 0,_heVal=_showHyb?_hm.executorOpt?.value:void 0,'
        '_roleTag=(isP,isE)=>isP||isE?F.createElement("span",{className:"shrink-0 text-[10px] font-semibold px-1.5 py-0.5 rounded-full "+(isP?"bg-blue-500/15 text-blue-600 dark:text-blue-400":"bg-emerald-500/15 text-emerald-600 dark:text-emerald-400")},isP&&isE?"Plan+Exec":(isP?"Planner":"Executor")):null,'
        '_isB=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("o")
        + ')),'
        '_isBR=v=>v.kind==="model"?_isB(v.option):[...v.group.byEffort.values()].some(_isB),'
        '_gR=[],_bR=[];a.forEach(v=>{(_isBR(v)?_bR:_gR).push(v)});var _showB=!(_hideByok&&_gR.length>0);'
        'var _rr=v=>{if(v.kind==="model"||k){var u=v.kind==="family"&&d!==void 0&&r===v.groupKey;let B=v.kind==="family"?u?d:v.group.byEffort.get(KU(b,k?void 0:c,v.groupKey)??v.group.efforts[0])??v.group.byEffort.get(v.group.efforts[0]):v.option;if(!B)return null;u=v.kind==="family"?v.groupKey:v.option.value;var x=v.kind==="family"?v.group.base:k?Uzc(v.option,b,!0):v.option.label;let _isFam=v.kind==="family",C=_isFam?q===v.groupKey:v.option.value===c?.value;v=v.kind==="family"?VU(C?c?.iconDetails:void 0,B.iconDetails,...Array.from(v.group.byEffort.values(),D=>D.iconDetails)):VU(v.option.iconDetails);let _ib=_isB(B),_cb=_cloudBlk&&_ib,_isP=_showHyb&&(_isFam?_hp===u:B.value===_hpVal),_isE=_showHyb&&(_isFam?_he===u:B.value===_heVal),_rt=_roleTag(_isP,_isE),_cn=[(t?"gap-1.5!":""),((_ib||_rt)?"justify-between gap-2":"")].filter(Boolean).join(" ")||void 0;return F.createElement(TK,{key:u,"data-testid":"orchestrator-picker-row","data-model-label":x,selected:C,disabled:_cb,className:_cn,onClick:D=>{if(_cb)return;n("model",D.currentTarget);f(B);m()}},F.createElement("span",{className:"flex items-center gap-1.5 min-w-0 flex-1"},F.createElement(WU,{iconDetails:v,reserveSlot:t}),F.createElement("span",{className:"min-w-0 flex-1",style:_agCl,title:x},_agDl(x))),(_ib||_rt)&&F.createElement("span",{className:"shrink-0 inline-flex items-center gap-1"},_rt,_ib&&F.createElement("span",{className:"text-[10px] px-1 rounded border opacity-65"},_cb?"Local / Desktop only":"API Key")))}var y=v.group,_cbFam=_cloudBlk&&_isBR(v);v=v.groupKey;u=q===v;var z=KU(b,c,v)??y.efforts[0];x=y.byEffort.get(z);x=VU(x?.iconDetails,...Array.from(y.byEffort.values(),B=>B.iconDetails));var A=B=>{var C=y.byEffort.get(B);return C?NU(B,b,C):B},_isP=_showHyb&&_hp===v,_isE=_showHyb&&_he===v,_rt=_roleTag(_isP,_isE);return F.createElement($K,{key:v,title:y.base},F.createElement(aL,{selected:u,disabled:_cbFam,"data-testid":"orchestrator-picker-row","data-model-base":y.base,onDesktopClick:()=>{if(_cbFam)return;var B=y.byEffort.get(z);B&&(n("model"),f(B),m())}},F.createElement(WU,{iconDetails:x,reserveSlot:t}),F.createElement("span",{className:"min-w-0 flex-1 text-left",style:_agCl,title:y.base},_agDl(y.base)),F.createElement("span",{className:"shrink-0 whitespace-nowrap opacity-70"},_cbFam?"Local / Desktop only":A(z)),_rt),F.createElement(SK,{side:"right",align:"start",collisionBoundary:h,className:"min-w-40"},F.createElement(VK,{value:u?z:"",onValueChange:B=>{if(_cbFam)return;if(B=y.byEffort.get(B))n("effort_level"),f(B),m()}},y.efforts.map(B=>F.createElement(WK,{key:B,value:B},F.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":B},A(B)))))))};'
        'return F.createElement(F.Fragment,null,'
        '_showHyb&&F.createElement("div",{className:"mx-1.5 my-1 px-2 py-1.5 rounded-md border text-[11px] leading-tight bg-emerald-500/10 border-emerald-500/30"},F.createElement("div",{className:"flex items-center justify-between gap-2 font-semibold"},F.createElement("span",null,"Hybrid Orchestrator"),F.createElement("span",{className:"text-[10px] px-1.5 py-0.5 rounded-full bg-emerald-500/20 text-emerald-600 dark:text-emerald-400"},"ON")),F.createElement("div",{className:"opacity-80 truncate mt-0.5"},"Planner: ",_hm.plannerLabel),F.createElement("div",{className:"opacity-80 truncate"},"Executor: ",_hm.executorLabel)),'
        'g&&F.createElement(F.Fragment,null,F.createElement(TK,{"data-testid":"orchestrator-picker-default",selected:g.selected,className:t?"gap-1.5!":void 0,onClick:v=>{n("default",v.currentTarget);g.onPick();m()}},F.createElement(WU,{iconDetails:void 0,reserveSlot:t}),F.createElement("span",{className:"truncate"},"Default (Gemini Pro)")),(_gR.length>0||(_showB&&_bR.length>0))&&F.createElement(XK,null)),'
        '(_showB&&_bR.length>0)?F.createElement(F.Fragment,null,_gR.length>0&&F.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},"Google Account"),_gR.map(_rr),_gR.length>0&&F.createElement(XK,null),F.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},_cloudBlk?"Custom API Key (Local / Desktop only)":"Custom API Key"),_bR.map(_rr)):_gR.map(_rr))};'
    )
    if xb_target in content:
        content = content.replace(xb_target, xb_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: bBc pattern did not match in main.js", file=sys.stderr)

    # 3. Expose live window.__agOrchestratorBridge from aBc + forward orchestratorExecutorValue & hybridOrchEnabled
    wb_target = (
        'aBc=a=>{var b=a.setSelectedModel,c=pl(),d=c.get("inputComponent");c=c.get("models");var f=a.hidePlanAndUsage===\n'
        '!0,g=!f&&d?.showModelUsage===!0,h=c?.hideThinkingEffort===!0;d=c?.enableModelModePresets===!0;var k=(0,F.useMemo)(()=>a.customModels??[],[a.customModels]),l=(0,F.useMemo)(()=>a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}},[a.bestOfNConfig]),m=l.isBestOfNEnabled,{serverConfig:n,isModePresetsActive:p}=HAc({enableModelModePresets:d,disableModePresets:a.disableModePresets===!0,isBestOfNEnabled:m,userStatus:a.userStatus}),q=PAc(a.modelSorts),\n'
        'r=a.groupedModels??a.userStatus?.cascadeModelConfigData?.groupedModels,t=(0,F.useMemo)(()=>Mzc(a.modelOptions,r),[a.modelOptions,r]),v=RAc(a.orchestratorPick),u=aAc(v),x=(0,F.useMemo)(()=>v?SU(a.modelOptions,"orchestrator",u):WAc,[v,a.modelOptions,u]),y=(0,F.useMemo)(()=>v?SU(a.modelOptions,"executor",u):WAc,[v,a.modelOptions,u]),z=!p&&x.length>0,A=(0,F.useMemo)(()=>QU(x,"orchestrator",u),[x,u]),B=(0,F.useMemo)(()=>x.length>0?Mzc(x,r):VAc,[x,r]),C=(0,F.useMemo)(()=>m?q:q.map(K=>{if(h)var J=Qzc(K.options,\n'
        't);else{var M=K.options;J=GU.has(t);let N=new Set,O=[];for(let Q of M){M=IU(Q,t);let P=M!==void 0?t.get(M):void 0;M===void 0||!P||P.size<2?O.push(Q):N.has(M)||(N.add(M),O.push(J&&Q.disabled?P.values().next().value??Q:Q))}J=O}return{...K,options:z?Yzc(J):J}}),[q,t,h,z,m]),D=a.supportsCustomModels??!1,E=a.showCustomModelHeader??!1,G=(0,F.useMemo)(()=>C.some(K=>K.options.some(J=>!!YU({model:J,selectedModel:a.selectedModel,effortIndex:t,hideThinkingEffort:h,isBestOfNEnabled:m,collapseOrchestrators:z}).iconDetails))||\n'
        'E&&k.some(K=>fAc(K.iconDetails)),[C,m,z,t,h,a.selectedModel,E,k]),I=a.isModelListLoading??!1;d=(0,F.useMemo)(()=>({groups:C,modelOptions:a.modelOptions,selectedModel:a.selectedModel,setSelectedModel:b,effortIndex:t,hideThinkingEffort:h,orchestratorPlanners:x,orchestratorExecutors:y,orchestratorPlannerIndex:B,orchestratorDefaultPlanner:A,orchestratorPick:a.orchestratorPick,hasModelIcons:G,contextWindow:a.contextWindow,open:a.open,setIsOpen:a.setIsOpen,refreshModels:a.refreshModels,userStatus:a.userStatus,\n'
        'customModels:k,onAddCustomModel:a.onAddCustomModel,onEditCustomModel:a.onEditCustomModel,supportsCustomModels:D,showCustomModelHeader:E,isModelListLoading:I,emptyMessage:a.emptyMessage,hidePlanAndUsage:f,bestOfNConfig:l,showModelQuota:g,isModePresetsActive:p}),[C,a.modelOptions,a.selectedModel,b,t,h,x,y,B,A,a.orchestratorPick,G,a.contextWindow,a.open,a.setIsOpen,a.refreshModels,a.userStatus,k,a.onAddCustomModel,a.onEditCustomModel,D,E,I,a.emptyMessage,f,l,g,p]);return F.createElement(NAc,{isModePresetsActive:p,\n'
        'showModelQuota:g,open:a.open,isModelListLoading:I,serverConfig:n,selectedModel:a.selectedModel,modelOptions:a.modelOptions,customModels:k,groups:C,effortIndex:t,setSelectedModel:b},F.createElement(XAc.Provider,{value:d},a.children))};'
    )
    wb_repl = (
        'aBc=a=>{var b=a.setSelectedModel,c=pl(),d=c.get("inputComponent");c=c.get("models");var f=a.hidePlanAndUsage===\n'
        '!0,g=!f&&d?.showModelUsage===!0,h=c?.hideThinkingEffort===!0;d=c?.enableModelModePresets===!0;var k=(0,F.useMemo)(()=>a.customModels??[],[a.customModels]),l=(0,F.useMemo)(()=>a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}},[a.bestOfNConfig]),m=l.isBestOfNEnabled,{serverConfig:n,isModePresetsActive:p}=HAc({enableModelModePresets:d,disableModePresets:a.disableModePresets===!0,isBestOfNEnabled:m,userStatus:a.userStatus}),q=PAc(a.modelSorts),\n'
        'r=a.groupedModels??a.userStatus?.cascadeModelConfigData?.groupedModels,t=(0,F.useMemo)(()=>Mzc(a.modelOptions,r),[a.modelOptions,r]),v=RAc(a.orchestratorPick),u=aAc(v),x=(0,F.useMemo)(()=>v?SU(a.modelOptions,"orchestrator",u):WAc,[v,a.modelOptions,u]),y=(0,F.useMemo)(()=>v?SU(a.modelOptions,"executor",u):WAc,[v,a.modelOptions,u]),z=!p&&x.length>0,A=(0,F.useMemo)(()=>QU(x,"orchestrator",u),[x,u]),B=(0,F.useMemo)(()=>x.length>0?Mzc(x,r):VAc,[x,r]),'
        '[_agHybTick,_setAgHybTick]=(0,F.useState)(0),'
        '_agMl=(0,F.useContext)(vm),_agPVal=ym("orchestratorModel",!0)??H.Model.UNSPECIFIED,_agEVal=ym("orchestratorExecutorModel",!0)??H.Model.UNSPECIFIED,'
        '_agPlanners=(x&&x.length>0)?x:(a.modelOptions||[]).filter(o=>!o.disabled&&o.value!==H.Model.UNSPECIFIED&&!PU(o)&&o.modelId),'
        '_agExecutors=(y&&y.length>0)?y:_agPlanners,_agOrchOpt=Vzc(a.modelOptions||[]),'
        '_agEffP=(_agPVal!==H.Model.UNSPECIFIED?_agPlanners.find(o=>o.value===_agPVal):void 0)||A||_agPlanners[0],'
        '_agEffE=(_agEVal!==H.Model.UNSPECIFIED?_agExecutors.find(o=>o.value===_agEVal):void 0)||QU(_agExecutors,"executor",u)||_agExecutors[0],'
        '_agHybCfg=(()=>{try{var _r=localStorage.getItem("agy_hybrid_orchestrator_v1");return _r?JSON.parse(_r):null}catch(_){return null}})(),'
        '_agIsBOpt=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("o")
        + ')),'
        '_agHybOn=(_agHybCfg&&typeof _agHybCfg.enabled==="boolean")?_agHybCfg.enabled:((_agPVal!==H.Model.UNSPECIFIED&&_agIsBOpt(_agEffP))||(_agEVal!==H.Model.UNSPECIFIED&&_agIsBOpt(_agEffE))),'
        '_agOrchOpt=(function(){if(_agHybOn){var _ho=(a.modelOptions||[]).find(o=>!o.disabled&&PU(o)&&(o.modelId==="gemini-pro-orchestrator-hybrid"||o.tagTitle==="Hybrid"||o.value===2650));if(_ho&&!(a.isCloudRemote&&(_ho.modelId==="gemini-pro-orchestrator-hybrid"||_ho.tagTitle==="Hybrid"||_ho.value===2650)))return _ho}return _agOrchOpt})(),'
        'C=(0,F.useMemo)(()=>m?q:q.map(K=>{if(h)var J=Qzc(K.options,\n'
        't);else{var M=K.options;J=GU.has(t);let N=new Set,O=[];for(let Q of M){M=IU(Q,t);let P=M!==void 0?t.get(M):void 0;M===void 0||!P||P.size<2?O.push(Q):N.has(M)||(N.add(M),O.push(J&&Q.disabled?P.values().next().value??Q:Q))}J=O}return{...K,options:z?Yzc(J):J}}),[q,t,h,z,m]),D=a.supportsCustomModels??!1,E=a.showCustomModelHeader??!1,G=(0,F.useMemo)(()=>C.some(K=>K.options.some(J=>!!YU({model:J,selectedModel:a.selectedModel,effortIndex:t,hideThinkingEffort:h,isBestOfNEnabled:m,collapseOrchestrators:z}).iconDetails))||\n'
        'E&&k.some(K=>fAc(K.iconDetails)),[C,m,z,t,h,a.selectedModel,E,k]),I=a.isModelListLoading??!1;'
        '(0,F.useEffect)(()=>{var _h=()=>_setAgHybTick(K=>K+1);window.addEventListener("agy:hybrid-orch-changed",_h);return()=>window.removeEventListener("agy:hybrid-orch-changed",_h)},[]);'
        '(0,F.useEffect)(()=>{var _br={getState:()=>{var fmt=o=>{var _gk=IU(o,t)||"",_tw=JU(o,t),_vb=Ozc(o,t),_ef=_vb&&_vb.effort?_vb.effort:"",_efL=_ef?NU(_ef,t,o):"",_def=_gk?(KU(t,void 0,_gk)||""):"";return{value:o.value,modelId:o.modelId||"",label:o.label||o.modelId||String(o.value),isByok:!!(o.modelId&&o.modelId.indexOf("agy-byok::")===0),tagTitle:o.tagTitle||"",disabled:!!o.disabled,groupKey:_gk,baseName:_tw?_tw.base:(_vb?_vb.name:(o.label||o.modelId||String(o.value))),effort:_ef,effortLabel:_efL,defaultEffort:_def}};return{available:!!_agOrchOpt,isCloudRemote:!!a.isCloudRemote,isOrchestratorSelected:!!PU(a.selectedModel),hybridEnabled:!!_agHybOn,savedHybrid:_agHybCfg,selectedModelLabel:a.selectedModel?.label||"",selectedModelId:a.selectedModel?.modelId||"",orchestratorOption:_agOrchOpt?fmt(_agOrchOpt):null,plannerValue:_agPVal,executorValue:_agEVal,effectivePlanner:_agEffP?fmt(_agEffP):null,effectiveExecutor:_agEffE?fmt(_agEffE):null,planners:_agPlanners.map(fmt),executors:_agExecutors.map(fmt)}},'
        'setModels:async(pv,ev)=>{var st=_agMl?.getState?.();if(!st)return!1;pv=typeof pv==="number"?pv:H.Model.UNSPECIFIED;ev=typeof ev==="number"?ev:H.Model.UNSPECIFIED;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:pv,orchestratorExecutorModel:ev});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",pv);await st.setPrefValue("orchestratorExecutorModel",ev);return!0}return!1},'
        'setDefault:async()=>{var st=_agMl?.getState?.();if(!st)return!1;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:H.Model.UNSPECIFIED,orchestratorExecutorModel:H.Model.UNSPECIFIED});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",H.Model.UNSPECIFIED);await st.setPrefValue("orchestratorExecutorModel",H.Model.UNSPECIFIED);return!0}return!1},'
        'selectOrchestrator:()=>{if(_agOrchOpt&&!(a.isCloudRemote&&(_agOrchOpt.modelId==="gemini-pro-orchestrator-hybrid"||_agOrchOpt.tagTitle==="Hybrid"||_agOrchOpt.value===2650))&&typeof b==="function"){b(_agOrchOpt);try{a.orchestratorPick?.select?.(H.Model.UNSPECIFIED)}catch(_){}return!0}return!1},'
        'setHybridEnabled:async(en,pv,ev)=>{var cur=null;try{var r0=localStorage.getItem("agy_hybrid_orchestrator_v1");cur=r0?JSON.parse(r0):null}catch(_){}var ok=!1;if(en){var np=typeof pv==="number"?pv:(_agPVal!==H.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0));var ne=typeof ev==="number"?ev:(_agEVal!==H.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0));try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!0,plannerValue:np,executorValue:ne}))}catch(_){}ok=await _br.setModels(np,ne);_br.selectOrchestrator()}else{var sp=_agPVal!==H.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0);var se=_agEVal!==H.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0);try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!1,plannerValue:sp,executorValue:se}))}catch(_){}ok=await _br.setDefault();if(PU(a.selectedModel)&&(a.selectedModel.modelId==="gemini-pro-orchestrator-hybrid"||a.selectedModel.tagTitle==="Hybrid")&&typeof b==="function"){var _gf=_agPlanners.find(o=>!_agIsBOpt(o))||_agPlanners[0];if(_gf)b(_gf)}}try{window.dispatchEvent(new CustomEvent("agy:hybrid-orch-changed"))}catch(_){}return ok}};window.__agOrchestratorBridge=_br;'
        'try{if(!window.__agHybReplayDone){var _pc0=localStorage.getItem("agy_hybrid_orchestrator_v1"),_pc=_pc0?JSON.parse(_pc0):null;if(_pc&&_pc.enabled===!0&&_agPVal===H.Model.UNSPECIFIED&&_agEVal===H.Model.UNSPECIFIED){var _pp=typeof _pc.plannerValue==="number"?_pc.plannerValue:0,_pe=typeof _pc.executorValue==="number"?_pc.executorValue:0;if(_pp||_pe){window.__agHybReplayDone=!0;Promise.resolve(_br.setModels(_pp,_pe)).then(function(_ok){if(!_ok)return;try{window.dispatchEvent(new CustomEvent("agy:hybrid-orch-changed"))}catch(_){}},function(){})}}}}catch(_){}'
        'try{window.dispatchEvent(new CustomEvent("agy:orchestrator-bridge-ready"))}catch(_){}return()=>{if(window.__agOrchestratorBridge===_br)delete window.__agOrchestratorBridge}},[a.selectedModel,a.isCloudRemote,_agOrchOpt,_agPVal,_agEVal,_agPlanners,_agExecutors,_agEffP,_agEffE,_agHybOn,A,u,_agMl,b,t,_agHybTick]);'
        'd=(0,F.useMemo)(()=>({isCloudRemote:!!a.isCloudRemote,groups:C,modelOptions:a.modelOptions,selectedModel:a.selectedModel,setSelectedModel:b,effortIndex:t,hideThinkingEffort:h,orchestratorPlanners:x,orchestratorExecutors:y,orchestratorPlannerIndex:B,orchestratorDefaultPlanner:A,orchestratorExecutorValue:_agEVal,orchestratorExecutorOpt:_agEffE,hybridOrchEnabled:!!_agHybOn,orchestratorPick:a.orchestratorPick,hasModelIcons:G,contextWindow:a.contextWindow,open:a.open,setIsOpen:a.setIsOpen,refreshModels:a.refreshModels,userStatus:a.userStatus,\n'
        'customModels:k,onAddCustomModel:a.onAddCustomModel,onEditCustomModel:a.onEditCustomModel,supportsCustomModels:D,showCustomModelHeader:E,isModelListLoading:I,emptyMessage:a.emptyMessage,hidePlanAndUsage:f,bestOfNConfig:l,showModelQuota:g,isModePresetsActive:p}),[a.isCloudRemote,C,a.modelOptions,a.selectedModel,b,t,h,x,y,B,A,_agEVal,_agEffE,_agHybOn,a.orchestratorPick,G,a.contextWindow,a.open,a.setIsOpen,a.refreshModels,a.userStatus,k,a.onAddCustomModel,a.onEditCustomModel,D,E,I,a.emptyMessage,f,l,g,p]);return F.createElement(NAc,{isModePresetsActive:p,\n'
        'showModelQuota:g,open:a.open,isModelListLoading:I,serverConfig:n,selectedModel:a.selectedModel,modelOptions:a.modelOptions,customModels:k,groups:C,effortIndex:t,setSelectedModel:b},F.createElement(XAc.Provider,{value:d},a.children))};'
    )
    if wb_target in content:
        content = content.replace(wb_target, wb_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: aBc pattern did not match in main.js", file=sys.stderr)

    # 3a2. QQd quota indicator must use effective Hybrid planner/executor options, not an
    #      exhausted native Orchestrator row, when Hybrid Orchestrator is ON.
    qqd_quota_target = (
        'T=!u&&(!y||x),W=y&&T?OQd(S,S?MU(S,l):void 0,B):void 0,'
        'Z=T?y?W&&W.remainingFraction<=0?yN(S,I?.useAICredits??!1,I?.availableCredits,'
        'I?.minimumCreditAmountForUsage,K,W):void 0:yN(S,I?.useAICredits??!1,I?.availableCredits,'
        'I?.minimumCreditAmountForUsage,K):void 0,'
        'V=T&&(y?W!==void 0&&W.remainingFraction<=0:!!Z);Z=\n'
        'V?Z:void 0;T=T&&(y?!V&&W!==void 0&&W.remainingFraction<.25:'
        'S?.quotaInfo!=void 0&&S.quotaInfo.remainingFraction>0&&S.quotaInfo.remainingFraction<.2);'
    )
    qqd_quota_repl = (
        '_agQS=S;if(_agHybOn&&D){var _agIsB=o=>!!(o&&((typeof o.modelId===\"string\"&&o.modelId.indexOf(\"agy-byok::\")===0)'
        '||(typeof o.value===\"number\"&&o.value>=2500&&o.value<=2650))),'
        '_agP=n.find(ra=>ra.value===G)??r,_agQ=[_agP,_agExecOpt].filter(Boolean);'
        'if(_agQ.length){var _agG=_agQ.find(o=>!_agIsB(o));_agQS=_agG||_agQ[0]||S}}'
        'var T=!u&&(!y||x),W=y&&T?OQd(_agQS,_agQS?MU(_agQS,l):void 0,B):void 0,'
        'Z=T?y?W&&W.remainingFraction<=0?yN(_agQS,I?.useAICredits??!1,I?.availableCredits,'
        'I?.minimumCreditAmountForUsage,K,W):void 0:yN(_agQS,I?.useAICredits??!1,I?.availableCredits,'
        'I?.minimumCreditAmountForUsage,K):void 0,'
        'V=T&&(y?W!==void 0&&W.remainingFraction<=0:!!Z);Z=\n'
        'V?Z:void 0;T=T&&(y?!V&&W!==void 0&&W.remainingFraction<.25:'
        '_agQS?.quotaInfo!=void 0&&_agQS.quotaInfo.remainingFraction>0&&_agQS.quotaInfo.remainingFraction<.2);'
    )
    if qqd_quota_target in content:
        content = content.replace(qqd_quota_target, qqd_quota_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: QQd hybrid quota pattern did not match (target={qqd_quota_target[:80]!r})", file=sys.stderr)

    # 3a3. Composer send-guard (pWd Wke) must not inherit the exhausted native Orchestrator's
    #      Google quota when Hybrid Orchestrator is ON with BYOK planner+executor.
    pwd_pref_target = 'Da=zm(dk.USE_AI_CREDITS),Ba=J.get("currentWorkspace")?.workspaceUri,'
    pwd_pref_repl = (
        'Da=zm(dk.USE_AI_CREDITS),'
        '_agPm=ym(dk.ORCHESTRATOR_MODEL,!0)??0,_agEm=ym(dk.ORCHESTRATOR_EXECUTOR_MODEL,!0)??0,'
        'Ba=J.get("currentWorkspace")?.workspaceUri,'
    )
    pwd_wke_target = (
        'Wke=(0,F.useMemo)(()=>q&&(be||r)?!0:!(ma?G0b(ma,na===void 0?za.useAICredits:Da,'
        'za.availableCredits,za.minimumCreditAmountForUsage):void 0)?.code,'
        '[q,be,r,ma,na,Da,za.useAICredits,za.availableCredits,za.minimumCreditAmountForUsage])'
    )
    pwd_wke_repl = (
        'Wke=(0,F.useMemo)(()=>{if(q&&(be||r))return!0;try{var _hc=null;'
        'try{var _r=localStorage.getItem("agy_hybrid_orchestrator_v1");_hc=_r?JSON.parse(_r):null}catch(_){}'
        'var _isB=v=>typeof v==="number"&&v>=2500&&v<=2650,'
        '_hv=(_hc&&typeof _hc.enabled==="boolean")?_hc.enabled:((_agPm!==0&&_isB(_agPm))||(_agEm!==0&&_isB(_agEm))),'
        '_pm=(Fb&&typeof Fb.planModel==="number")?Fb.planModel:_agPm,'
        '_em=(Fb&&typeof Fb.executionModel==="number")?Fb.executionModel:((Fb&&typeof Fb.planModel==="number")?Fb.planModel:_agEm);'
        'if(_hv&&PU(ma)&&((ma&&(ma.modelId==="gemini-pro-orchestrator-hybrid"||ma.tagTitle==="Hybrid"))||(_isB(_pm)&&_isB(_em))))return!0'
        '}catch(_){}return!(ma?G0b(ma,na===void 0?za.useAICredits:Da,za.availableCredits,za.minimumCreditAmountForUsage):void 0)?.code},'
        '[q,be,r,ma,na,Da,za.useAICredits,za.availableCredits,za.minimumCreditAmountForUsage,Fb,_agPm,_agEm])'
    )
    if pwd_pref_target in content and pwd_wke_target in content:
        content = content.replace(pwd_pref_target, pwd_pref_repl, 1).replace(pwd_wke_target, pwd_wke_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: pWd hybrid send-guard pattern did not match (pref={pwd_pref_target in content}, wke={pwd_wke_target in content})", file=sys.stderr)

    # 3b. Patch QQd composer model pill to show Hybrid Planner -> Executor when active
    rld_ctx_target = 'var QQd=F.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {groups:g,selectedModel:h,bestOfNConfig:k,effortIndex:l,hideThinkingEffort:m,orchestratorPlanners:n,orchestratorExecutors:p,orchestratorPlannerIndex:q,orchestratorDefaultPlanner:r,orchestratorPick:t,contextWindow:v,hidePlanAndUsage:u,showModelQuota:x,isModePresetsActive:y}=ZU()'
    rld_ctx_repl = 'var QQd=F.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {groups:g,selectedModel:h,bestOfNConfig:k,effortIndex:l,hideThinkingEffort:m,orchestratorPlanners:n,orchestratorExecutors:p,orchestratorPlannerIndex:q,orchestratorDefaultPlanner:r,orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:t,contextWindow:v,hidePlanAndUsage:u,showModelQuota:x,isModePresetsActive:y}=ZU()'
    rld_memo_target = 'else h&&(D?(ka="Orchestrator",ta=E?"Default (Gemini Pro)":(ta=n.find(ra=>ra.value===G)??r)?Uzc(ta,q,m):""):(ya=Ozc(h,l),ka=m?MU(h,l):ya.name,ya.effort&&\n(sa=!0,m||(oa=NU(ya.effort,l,h)))));return{label:ka,tooltipContent:ia,effortLabel:oa,hasEffort:sa,plannerLabel:ta,triggerIconDetails:za}},[g,S,h,k,P,R,z.activeModeDefinition,l,m,C,D,n,q,r,E,G])'
    rld_memo_repl = 'else h&&(D?(ka=_agHybOn?"Hybrid":"Orchestrator",ta=_agHybOn?(E?r:(n.find(ra=>ra.value===G)??r)):void 0,ta=_agHybOn?((ta?Uzc(ta,q,m):"Default")+(_agExecOpt?(" \u2192 "+Uzc(_agExecOpt,l,m)):"")):(E?"Default (Gemini Pro)":(ta=n.find(ra=>ra.value===G)??r)?Uzc(ta,q,m):"")):(ya=Ozc(h,l),ka=m?MU(h,l):ya.name,ya.effort&&\n(sa=!0,m||(oa=NU(ya.effort,l,h)))));return{label:ka,tooltipContent:ia,effortLabel:oa,hasEffort:sa,plannerLabel:ta,triggerIconDetails:za}},[g,S,h,k,P,R,z.activeModeDefinition,l,m,C,D,n,q,r,E,G,_agExecOpt,_agHybOn])'
    if rld_ctx_target in content and rld_memo_target in content:
        content = content.replace(rld_ctx_target, rld_ctx_repl, 1).replace(rld_memo_target, rld_memo_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: QQd pattern did not match in main.js (ctx={rld_ctx_target in content}, memo={rld_memo_target in content})", file=sys.stderr)

    # 4. Update nRd Orchestrator row to reflect Hybrid ON/OFF and pass hybridMeta to bBc
    yld_ctx_target = '({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=ZU()'
    yld_ctx_repl = '({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,isCloudRemote:_agIsCloud,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=ZU()'
    yld_row_target = (
        'if(v.kind==="orchestrator"&&D){M=v.orchestratorActive;let aa=v.keptRow,ba=h.find(ca=>ca.value===z)??m;T=B?void 0:h.find(ca=>\n'
        'ca.value===C)??ba;V=B?"Default (Gemini Pro)":T?Uzc(T,l,g):"The Orchestrator\'s own planner";Y=()=>{D(A?"default":H.Model.UNSPECIFIED);b(aa)};return F.createElement($K,{title:"Orchestrator"},F.createElement(aL,{selected:M,disabled:R,"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(aa)}},F.createElement(WU,{iconDetails:u,reserveSlot:p}),F.createElement("span",{ref:S,className:"shrink-0 text-sm text-left supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},\n'
        '"Orchestrator"),F.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] opacity-70 text-sm"},V),K&&F.createElement($Qd,{modelWarning:K}),F.createElement(D4,{option:R?a:{tagTitle:"New",tagDescription:"Offloads routine steps to a faster executor. Same quality, fewer tokens used."}})),\n'
        'F.createElement(SK,{side:"right",align:"start",className:"min-w-56"},F.createElement(bBc,{rows:E,index:l,selected:M?T:void 0,defaultOption:y?{selected:M&&B,onPick:Y}:void 0,defaultModelOption:ba,onPick:ca=>{ca=ca.value;D((y?A&&ca===ba?.value:ca===ba?.value)?H.Model.UNSPECIFIED:ca);b(aa)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"})))}'
    )
    yld_row_repl = (
        'if(v.kind==="orchestrator"&&D){M=v.orchestratorActive;let aa=v.keptRow,ba=h.find(ca=>ca.value===z)??m;let _agSynth=aa.modelId==="gemini-pro-orchestrator-hybrid"||aa.tagTitle==="Hybrid";if(_agSynth&&_agIsCloud)return F.createElement(TK,{"data-testid":"model-selector-orchestrator","data-model-label":"Hybrid Orchestrator",disabled:!0,className:"justify-between gap-2"},F.createElement("span",{className:"flex-1 min-w-0 text-sm text-left"},"Hybrid Orchestrator"),F.createElement("span",{className:"shrink-0 whitespace-nowrap"},F.createElement(D4,{option:{tagTitle:"Local / Desktop only",tagDescription:"Hybrid Orchestrator using Custom API Key models is unavailable on Cloud Remote."}})));if(_agSynth&&!_agHybOn)return F.createElement(TK,{"data-testid":"model-selector-orchestrator","data-model-label":"Hybrid Orchestrator",className:"justify-between gap-2",onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},F.createElement("span",{className:"flex-1 min-w-0 text-sm text-left"},"Hybrid Orchestrator"),F.createElement("span",{className:"shrink-0 whitespace-nowrap opacity-60 text-xs"},"Off \u2014 tap to enable"),F.createElement("span",{className:"shrink-0 whitespace-nowrap"},F.createElement(D4,{option:{tagTitle:"Off",tagDescription:"Enable Hybrid Orchestrator to pair Google Account & Custom API Key models"}})));T=B?void 0:h.find(ca=>ca.value===C)??ba;let _agPlanOpt=T??ba;let _agExecShown=_agHybOn?((_agExecVal&&_agExecVal!==H.Model.UNSPECIFIED?k.find(ca=>ca.value===_agExecVal):void 0)||_agDefExecOpt):void 0;V=_agHybOn&&_agExecShown?((_agPlanOpt?Uzc(_agPlanOpt,l,g):"Default")+" \u2192 "+Uzc(_agExecShown,f,g)):(B?"Default (Gemini Pro)":T?Uzc(T,l,g):"The Orchestrator\'s own planner");let _agOrchBadge=R?a:(_agHybOn?{tagTitle:"Hybrid",tagDescription:"Hybrid Orchestrator pairing Google Account & Custom API Key"}:{tagTitle:"New",tagDescription:"Offloads routine steps to a faster executor. Same quality, fewer tokens used."});let _agHybMeta={enabled:!!_agHybOn,isCloudRemote:!!_agIsCloud,plannerOpt:_agPlanOpt,executorOpt:_agExecShown,plannerLabel:_agPlanOpt?Uzc(_agPlanOpt,l,g):"Default (Gemini Pro)",executorLabel:_agExecShown?Uzc(_agExecShown,f,g):"Auto",executorGroupKey:_agExecShown?(IU(_agExecShown,f)??JU(_agExecShown,f)?.base):void 0};Y=()=>{D(A?"default":H.Model.UNSPECIFIED);b(aa)};return F.createElement($K,{title:_agHybOn?"Hybrid Orchestrator":"Orchestrator"},F.createElement(aL,{selected:M,disabled:R,\n'
        '"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(aa)}},F.createElement(WU,{iconDetails:u,reserveSlot:p}),F.createElement("span",{ref:S,className:"shrink-0 text-sm text-left"},_agHybOn?"Hybrid":"Orchestrator"),F.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 flex-1 opacity-70 text-sm",title:V,style:{display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2",overflow:"hidden",overflowWrap:"anywhere"}},String(V==null?"":V).replace(/^prof_[A-Za-z0-9_-]+::/,"")),K&&F.createElement($Qd,{modelWarning:K}),F.createElement(D4,{option:_agOrchBadge})),\n'
        'F.createElement(SK,{side:"right",align:"start",className:"min-w-56"},F.createElement(bBc,{rows:E,index:l,selected:M?T:void 0,defaultOption:y?{selected:M&&B,onPick:Y}:void 0,defaultModelOption:ba,hybridMeta:_agHybMeta,onPick:ca=>{ca=ca.value;D((y?A&&ca===ba?.value:ca===ba?.value)?H.Model.UNSPECIFIED:ca);b(aa)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"}),F.createElement(XK,null),F.createElement(TK,{onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},F.createElement("span",{className:"text-xs text-primary"},_agHybOn?"Configure / Disable Hybrid Orchestrator\u2026":"Enable Hybrid Orchestrator\u2026"))))}'
    )
    if yld_ctx_target in content and yld_row_target in content:
        content = content.replace(yld_ctx_target, yld_ctx_repl, 1).replace(yld_row_target, yld_row_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: nRd pattern did not match in main.js (ctx={yld_ctx_target in content}, row={yld_row_target in content})", file=sys.stderr)

    if modified and "__agHybridOrchestratorPatch" in content:
        print("[web-patch] Successfully patched Hybrid Orchestrator (__agHybridOrchestratorPatch)")
    return content, modified


def patch_desktop_portrait_ux(content):
    """Make Desktop Mode responsive & touch-friendly in portrait orientation."""
    if "__agDesktopPortraitPatch" in content:
        print("[web-patch] Desktop portrait UX patch already present in main.js")
        return content, False

    modified = False

    sb_target = (
        'sidebarComponent:{feature:{layout:"SIDEBAR",defaultCollapsed:!1,peekOnHover:!1,showWslLabel:!1},'
        'applyFirst:[{runtimeGating:{host:[Xj.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}}],'
    )
    sb_repl = (
        'sidebarComponent:{feature:{layout:"SIDEBAR",defaultCollapsed:!1,peekOnHover:!1,showWslLabel:!1},'
        'applyFirst:[{runtimeGating:{host:[Xj.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}},'
        '{runtimeGating:{host:[Xj.Web.Desktop]},feature:{/*__agDesktopPortraitPatch*/layout:"RESPONSIVE",hideSidebar:!1,'
        'defaultCollapsed:typeof window!=="undefined"&&window.innerWidth<768}}],'
    )
    if sb_target in content:
        content = content.replace(sb_target, sb_repl, 1)
        modified = True

    aux_target = (
        'auxPaneComponent:{feature:{location:"sidebar",bottomTerminalPanelEnabled:!1,'
        'overviewPanelMode:"full"},applyAll:[{runtimeGating:{host:[Xj.Extension]},\nfeature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},'
    )
    aux_repl = (
        'auxPaneComponent:{feature:{location:"sidebar",bottomTerminalPanelEnabled:!1,'
        'overviewPanelMode:"full"},applyAll:[{runtimeGating:{host:[Xj.Extension]},\nfeature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},'
        '{runtimeGating:{host:[Xj.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},'
    )
    if aux_target in content:
        content = content.replace(aux_target, aux_repl, 1)
        modified = True

    touch_target = 'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:pSe},feature:{enabled:!0}}]}'
    touch_repl = (
        'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:pSe},feature:{enabled:!0}},'
        '{runtimeGating:{host:[Xj.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}]}'
    )
    if touch_target in content:
        content = content.replace(touch_target, touch_repl, 1)
        modified = True

    tic_target = 'v=rm(LD);h=h.get("settingsNavigation")?.modalFullScreen===!0;'
    tic_repl = 'v=rm(LD);var _agNarrow=u7b()<1;h=h.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow;'
    if tic_target in content:
        content = content.replace(tic_target, tic_repl, 1)
        modified = True

    yic_target = 'm=k.get("settingsNavigation")?.modalFullScreen===!0,'
    yic_repl = '_agNarrow=u7b()<1,m=k.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow,'
    if yic_target in content:
        content = content.replace(yic_target, yic_repl, 1)
        modified = True

    uq_target = 'function QK({children:a,open:b,onOpenChange:c,onOpenChangeComplete:d,handle:f,ownsHighlight:g=!1,onHighlightExit:h,searchQuery:k,onSearchQueryChange:l}){var m=DK(),'
    uq_repl = 'function QK({children:a,open:b,onOpenChange:c,onOpenChangeComplete:d,handle:f,ownsHighlight:g=!1,onHighlightExit:h,searchQuery:k,onSearchQueryChange:l}){var _agNarrowMenu=u7b()<2,m=DK()||(_agNarrowMenu&&CK()),'
    if uq_target in content:
        content = content.replace(uq_target, uq_repl, 1)
        modified = True

    vq_target = 'function RK({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(OK),k=DK();'
    vq_repl = 'function RK({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(OK),_agNarrowMenu=u7b()<2,k=DK()||(_agNarrowMenu&&CK());'
    if vq_target in content:
        content = content.replace(vq_target, vq_repl, 1)
        modified = True

    mmd_target = 'var wRd=["impression"],xRd=({modelListFootnote:a,footerExtra:b})=>{var c=DK(),'
    mmd_repl = 'var wRd=["impression"],xRd=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=u7b()<2,c=DK()||(_agNarrowMenu&&CK()),'
    if mmd_target in content:
        content = content.replace(mmd_target, mmd_repl, 1)
        modified = True

    smd_target = 'isModelListLoading:y,finalFocus:N?I:void 0,modelListFootnote:ya,'
    smd_repl = 'isModelListLoading:y,/*__agComposerMenusPatch*/finalFocus:!1,modelListFootnote:ya,'
    if smd_target in content:
        content = content.replace(smd_target, smd_repl, 1)
        modified = True

    gkd_target = 'F.createElement(SK,{side:b,align:"end",offset:6,"data-testid":"permissions-menu",'
    gkd_repl = 'F.createElement(SK,{side:b,align:"end",offset:6,finalFocus:!1,"data-testid":"permissions-menu",'
    if gkd_target in content:
        content = content.replace(gkd_target, gkd_repl, 1)
        modified = True

    if modified and "__agDesktopPortraitPatch" in content and "__agComposerMenusPatch" in content:
        print("[web-patch] Successfully patched Desktop portrait UX (__agDesktopPortraitPatch)")
    else:
        print("[web-patch] WARNING: Desktop portrait UX patterns did not match in main.js", file=sys.stderr)
    return content, modified


def patch_customizations_store_bridge(content):
    """Expose live CustomizationsStore (DXc) on window.__agCustomizationsStore for Catalogue sync."""
    if "__agCustomizationsStorePatch" in content:
        print("[web-patch] Customizations store bridge already present in main.js")
        return content, False

    vuc_target = '[f]=(0,F.useState)(()=>new DXc(()=>p.current));\nNXc(f,b,g,c,void 0,k);'
    vuc_repl = (
        '[f]=(0,F.useState)(()=>new DXc(()=>p.current));\nNXc(f,b,g,c,void 0,k);'
        'var _agNav=eo();(0,F.useEffect)(()=>{var _api={/*__agCustomizationsStorePatch*/'
        'getState:()=>f.state.getState(),'
        'subscribe:fn=>{if(typeof fn!=="function")return()=>{};var d=f.state.onDidChange(fn);return()=>{try{d&&d.dispose&&d.dispose()}catch(_){}}},'
        'refresh:async()=>{try{p.current?.onMutationSuccess?.()}catch(_){}try{await f.refresh()}catch(_){}try{await f.refreshSkills()}catch(_){}},'
        'togglePlugin:(pl,en)=>f.togglePlugin(pl,en),'
        'uninstallPlugin:id=>f.uninstallPlugin(id),'
        'uninstallSkill:id=>f.uninstallSkill(id),'
        'getPluginId:pl=>{try{return BV(pl)}catch(_){return pl?.name||""}},'
        'getSkillId:sk=>{try{return pZ(sk)}catch(_){return""}},'
        'navigateToInstalled:()=>{try{_agNav({to:"/customizations/installed"});return!0}catch(_){return!1}},'
        'navigateToPlugin:id=>{try{if(!id)return!1;_agNav({to:"/customizations/plugins/$pluginId",params:{pluginId:String(id)}});return!0}catch(_){return!1}}};'
        'window.__agCustomizationsStore=_api;try{window.dispatchEvent(new CustomEvent("agy:customizations-store-ready"))}catch(_){}'
        'return()=>{if(window.__agCustomizationsStore===_api)delete window.__agCustomizationsStore}},[f,_agNav]);'
    )
    if vuc_target not in content:
        print("[web-patch] WARNING: Customizations store bridge pattern did not match in main.js", file=sys.stderr)
        return content, False

    content = content.replace(vuc_target, vuc_repl, 1)
    print("[web-patch] Successfully patched Customizations store bridge (__agCustomizationsStorePatch)")
    return content, True


def patch_external_file_open(content):
    """Add native Android 'Install .apk' / 'Open with App' button to unpreviewable and >20MB file views (Epd, EFd)."""
    if "__agOpenExternalFilePatch" in content and "__agOpenLargeFilePatch" in content:
        print("[web-patch] External file open patch already present in main.js")
        return content, False

    modified = False

    if "__agOpenExternalFilePatch" not in content:
        target = (
            'var Epd=({message:a,url:b,onDownload:c,fileUri:d,testId:f})=>{'
            'd=d?.split("/").pop()??"file";'
            'return F.createElement("div",{"data-testid":f,className:"flex h-full w-full flex-col items-center justify-center gap-2 opacity-80"},'
            'F.createElement("span",null,a),'
            'c?F.createElement(Dpd,{onDownload:c,fileName:d}):'
            'b?F.createElement("a",{href:b,download:d,className:"underline",target:"_blank",rel:"noreferrer",onClick:()=>{}},"Download "+d):'
            'F.createElement("span",null,d))}'
        )
        repl = (
            'var Epd=({message:a,url:b,onDownload:c,fileUri:d,testId:f})=>{'
            '/*__agOpenExternalFilePatch*/'
            'var _raw=d;d=d?.split("/").pop()??"file";try{d=decodeURIComponent(d)}catch(_){}'
            'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _raw==="string"&&(_raw.startsWith("file://")||_raw.startsWith("/")),'
            '_isApk=/\\.apk$/i.test(d);'
            'return F.createElement("div",{"data-testid":f,className:"flex h-full w-full flex-col items-center justify-center gap-2"},'
            'F.createElement("span",{className:"opacity-80"},a),'
            '_canOpen?F.createElement("button",{type:"button",className:"px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_raw)}},_isApk?"Install "+d:"Open "+d+" with App"):null,'
            'c?F.createElement(Dpd,{onDownload:c,fileName:d}):'
            'b?F.createElement("a",{href:b,download:d,className:"underline opacity-80",target:"_blank",rel:"noreferrer",onClick:()=>{}},"Download "+d):'
            'F.createElement("span",{className:"opacity-80"},d))}'
        )
        if target in content:
            content = content.replace(target, repl, 1)
            modified = True
        else:
            print("[web-patch] WARNING: External file open pattern (Epd) did not match in main.js", file=sys.stderr)

    if "__agOpenLargeFilePatch" not in content:
        c1_target = 'F.createElement(EFd,{fileContents:r,customNotFoundView:d,onReveal:V?.reveal,revealLabel:V?.label,onResumeVm:()=>{A()},resumingVm:y})'
        c1_repl = 'F.createElement(EFd,{fileContents:r,fileUri:a,customNotFoundView:d,onReveal:V?.reveal,revealLabel:V?.label,onResumeVm:()=>{A()},resumingVm:y})'
        c2_target = 'F.createElement(EFd,\n{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},onReveal:f,revealLabel:g,onResumeVm:p,resumingVm:l})'
        c2_repl = 'F.createElement(EFd,\n{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},fileUri:a,onReveal:f,revealLabel:g,onResumeVm:p,resumingVm:l})'
        z_sig_target = 'var EFd=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1})=>{'
        z_sig_repl = (
            'var EFd=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1,fileUri:_u})=>{'
            '/*__agOpenLargeFilePatch*/'
            'var _fn=_u?.split("/").pop()??"file";try{_fn=decodeURIComponent(_fn)}catch(_){}'
            'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _u==="string"&&(_u.startsWith("file://")||_u.startsWith("/")),'
            '_isApk=/\\.apk$/i.test(_fn);'
        )
        z_body_target = 'a.type==="error"&&a.error&&F.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},\na.error),c&&F.createElement(aH,{variant:"secondary",size:"sm",icon:F.createElement(AFd,{size:16}),onClick:c,className:"mt-4"},d)'
        z_body_repl = (
            'a.type==="error"&&a.error&&F.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},\na.error),'
            '_canOpen&&F.createElement("button",{type:"button",className:"mt-4 px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_u)}},_isApk?"Install "+_fn:"Open "+_fn+" with App"),'
            'c&&F.createElement(aH,{variant:"secondary",size:"sm",icon:F.createElement(AFd,{size:16}),onClick:c,className:"mt-4"},d)'
        )
        if z_sig_target in content and z_body_target in content and c1_target in content and c2_target in content:
            content = content.replace(z_sig_target, z_sig_repl, 1).replace(z_body_target, z_body_repl, 1)
            content = content.replace(c1_target, c1_repl, 1)
            content = content.replace(c2_target, c2_repl, 1)
            modified = True
        else:
            print(
                f"[web-patch] WARNING: Large file open patterns (EFd) did not match in main.js "
                f"(sig={z_sig_target in content}, body={z_body_target in content}, "
                f"c1={c1_target in content}, c2={c2_target in content})",
                file=sys.stderr,
            )

    if modified:
        print("[web-patch] Successfully patched External/Large file open (__agOpenExternalFilePatch / __agOpenLargeFilePatch)")
    return content, modified


def patch_terminal_not_found(content):
    """Stop retrying StreamTerminalOutput when terminal no longer exists (gRPC NOT_FOUND=5)."""
    if "__agTerminalNotFoundPatch" in content:
        print("[web-patch] Terminal NOT_FOUND guard already present in main.js")
        return content, False

    m = re.search(
        r'if\(([A-Za-z0-9_$]+)\(h\)===9\)\{a\.onDataEmitter\.fire\("\\r\\n\\u001b\[33mThis chat\'s environment is paused\. Open a new terminal to resume it\.\\u001b\[0m\\r\\n"\);\n?'
        r'a\.vmStopped=!0;a\.onVmStoppedEmitter\.fire\(\);a\.dispose\(\);break\}',
        content,
    )
    if not m:
        print("[web-patch] WARNING: Terminal NOT_FOUND pattern did not match in main.js", file=sys.stderr)
        return content, False

    fn = m.group(1)
    repl = (
        m.group(0)
        + f'if({fn}(h)===5&&f>=1){{/*__agTerminalNotFoundPatch*/a.onDataEmitter.fire("\\r\\n\\u001b[33mTerminal session ended. Open a new terminal tab.\\u001b[0m\\r\\n");a.dispose();break}}'
    )
    content = content[:m.start()] + repl + content[m.end():]
    print("[web-patch] Successfully patched Terminal NOT_FOUND guard (__agTerminalNotFoundPatch)")
    return content, True


def patch_side_question_insert(content):
    """Fix Side Question 'Insert into main conversation' when main composer is occluded by mobile sheet/popover/maximized pane."""
    if "__agSideQuestionInsertPatch" in content:
        print("[web-patch] Side Question insert patch already present in main.js")
        return content, False

    target = (
        'function axd(){var a=qp();return(0,F.useCallback)((b,c)=>{var d=Zwd(b);'
        'if(!d)return a({tag:"side-question-composer-unavailable",'
        'title:"The main conversation\'s input isn\'t available right now."}),!1;'
        'b=d._rootElement;var f=b!==null&&b.contains(document.activeElement);'
        'f8c(d,()=>{y4a(d,c,{skipDomSelection:!f})});return!0},[a])};'
    )
    # Delegate to upstream e8c/f8c occluded draft sync when registered (v2.40.0+),
    # fall back to Redux inputDrafts persistence otherwise, and always close the
    # stacked/popover sheet or unmaximize the aux pane to reveal the main composer.
    repl = (
        'function axd(){/*__agSideQuestionInsertPatch*/var a=qp(),_st=pm(),_cl=f_(),_ps=HO(),_pr=e3c();'
        'return(0,F.useCallback)((b,c)=>{var _cid=b,_ref,d;a:{if(d=c3.get(b)){d=Array.from(d);'
        'for(var _i=d.length-1;_i>=0;_i--){let _ed=d[_i].current?.lexicalRef.current;if(_ed){_ref=d[_i].current;d=_ed;break a}}}'
        'd=Zwd(b)}if(!d)return a({tag:"side-question-composer-unavailable",'
        'title:"The main conversation\'s input isn\'t available right now."}),!1;'
        'b=d._rootElement;var f=b!==null&&b.contains(document.activeElement);'
        'if(e8c.has(d)){f8c(d,()=>{y4a(d,c,{skipDomSelection:!f})})}else{'
        'var _occ=_pr==="stacked"||_pr==="popover"||_pr==="maximized",'
        '_prev=_occ?_st.getState()?.inputDrafts?.drafts?.[_cid]:void 0;'
        'if(_occ){try{_prev?.editorStateJson?.root?.children?.length?'
        'd.setEditorState(Au(d,_prev.editorStateJson),{tag:"input-draft-sync"}):'
        'd.update(()=>{var _r=Gu();_r.setDirection(null);_r.clear()},'
        '{discrete:!0,tag:["skip-dom-selection","input-draft-sync"]})}catch(_){}}'
        'y4a(d,c,{skipDomSelection:!f});'
        'if(_occ){try{var _json=Uy(d.getEditorState().toJSON()),'
        '_media=_prev?.media??g8c(_ref?.getMediaAttachments?.()??[]);'
        '_st.dispatch(S4a({scope:_cid,draft:{editorStateJson:_json,media:_media}}))}catch(_){}}}'
        '_pr==="stacked"||_pr==="popover"?_ps&&_cl(_ps):_pr==="maximized"&&_st.dispatch(CIa(!1));'
        'return!0},[a,_st,_cl,_ps,_pr])};'
    )
    if target not in content:
        print("[web-patch] WARNING: Side Question insert pattern (axd) did not match in main.js", file=sys.stderr)
        return content, False

    content = content.replace(target, repl, 1)
    print("[web-patch] Successfully patched Side Question insert (__agSideQuestionInsertPatch)")
    return content, True


def patch_desktop_swipe(content):
    """Enable interior-screen horizontal swipe in Desktop Mode for both Left Sidebar and Right Side Panel (including narrow popover mode)."""
    if "__agDesktopSwipePatch" in content:
        print("[web-patch] Desktop swipe patch already present in main.js")
        return content, False

    wzd_target = (
        'var fhe=1/3;function ghe(a,b){if(!(a<b.left+24||a>b.right-24)){var c=b.width*fhe;if(a<=b.left+c)return"left";if(a>=b.right-c)return"right"}}\n'
        'function hhe(a){var b=sl(a),c=(0,F.useRef)(null),d=(0,F.useRef)(null),f=(0,F.useCallback)(()=>{d.current!==null&&(clearTimeout(d.current),d.current=null)},[]),g=(0,F.useCallback)(()=>{f();c.current?.();c.current=null},[f]);(0,F.useEffect)(()=>()=>{g()},[g]);var h=(0,F.useCallback)(k=>{g();if(k.touches.length===1){var l=k.touches[0],m=k.currentTarget,n=l.target??k.target;if(n instanceof Element&&m.contains(n)&&(k=m.getBoundingClientRect(),!(k.width<=0))){var p=ghe(l.clientX,k);if(p&&(k=b.current[p])&&\n'
        '!n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\')){var q=k.isOpen,r=q?p:p==="left"?"right":"left",t=r==="left"?-1:1,v=m.ownerDocument.defaultView??window,u=performance.now(),x=l.clientX,y=l.clientY,z=x,A=0,B=0,C=!1,D=!1,E=[{x,time:u}],G=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier&&T.target===l.target)return T}},I=()=>{var R=(z-x)*t;if(R>=64&&B-R<=24)return!0;if(A!==t)return!1;for(var S=performance.now();E.length>\n'
        '1&&S-E[0].time>120;)E.shift();var T=E[0];S-=T.time;T=(z-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},K=()=>{var R=b.current[p];R&&R.isOpen===q&&R.setOpen(!q)},J=()=>{D=!0;d.current=null;K()},M=R=>{var S=performance.now(),T=R-z;T!==0&&(A=T>0?1:-1);z=R;E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();B=Math.max(B,(R-x)*t)},N=R=>{var S=R.touches.length===1?G(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();\n'
        'else{if(!C){var T=S.clientX-x,W=S.clientY-y;if(Math.hypot(T,W)<11){performance.now()-u>450?g():T*t>0&&M(S.clientX);return}if(!(T=performance.now()-u>450||Math.abs(T)<=2*Math.abs(W)||(T<0?"left":"right")!==r||R.defaultPrevented))a:{for(T=n;T&&T!==m;T=T.parentElement){var Z=window.getComputedStyle(T);if(Z.touchAction!=="auto"&&Z.touchAction!=="manipulation"&&!/pan-(x|left|right)/.test(Z.touchAction)){T=!0;break a}if(T instanceof HTMLElement&&(Z.overflowX==="auto"||Z.overflowX==="scroll")){W=T.scrollWidth-\n'
        'T.clientWidth;var V=Z.direction==="rtl";Z=V?-W:0;V=V?0:W;if(W>1&&(r==="left"?T.scrollLeft<V-1:T.scrollLeft>Z+1)){T=!0;break a}}}T=!1}if(T){g();return}C=!0}R.cancelable&&R.preventDefault();M(S.clientX);R=(z-x)*t;R>=64&&B-R<=24?d.current===null&&(d.current=setTimeout(J,220)):f()}else g()},O=R=>{if(!G(R.touches)&&(g(),!D&&C)){var S=G(R.changedTouches);!S&&R.changedTouches.length>0||(S&&(S.clientX-z)*t>0&&M(S.clientX),I()&&K())}},Q=R=>{G(R.touches)||g()},P=()=>{D||g()};v.addEventListener("touchmove",\n'
        'N,{passive:!1});v.addEventListener("touchend",O);v.addEventListener("touchcancel",Q);v.addEventListener("contextmenu",P,!0);c.current=()=>{v.removeEventListener("touchmove",N);v.removeEventListener("touchend",O);v.removeEventListener("touchcancel",Q);v.removeEventListener("contextmenu",P,!0)}}}}},[f,g,b]);return a.left||a.right?h:void 0};'
    )
    # Resolve target side from swipe direction rather than edge thirds so swipes work from anywhere
    # across the screen interior while excluding the 24px outer strips to avoid Android system back.
    wzd_repl = (
        'var fhe=1/3;function ghe(a,b,c,d){var f=c.left&&(c.left.isOpen?d==="left":d==="right"),'
        'g=c.right&&(c.right.isOpen?d==="right":d==="left");'
        'return f&&g?a<b.left+b.width/2?"left":"right":f?"left":g?"right":void 0}\n'
        'function hhe(a){/*__agDesktopSwipePatch*/var b=sl(a),c=(0,F.useRef)(null),d=(0,F.useRef)(null),'
        'f=(0,F.useCallback)(()=>{d.current!==null&&(clearTimeout(d.current),d.current=null)},[]),'
        'g=(0,F.useCallback)(()=>{f();c.current?.();c.current=null},[f]);'
        '(0,F.useEffect)(()=>()=>{g()},[g]);'
        '(0,F.useEffect)(()=>{if(typeof window==="undefined"||typeof window.addEventListener!=="function")return;'
        'var _om=k=>{if(k?.data?.type==="__ag_sidecar_swipe"&&k.data.direction==="right"&&'
        'typeof k.origin==="string"&&/^https?:\\/\\/(localhost|127\\.0\\.0\\.1)(:\\d+)?$/i.test(k.origin)){'
        'var _r=b.current.right;_r&&_r.isOpen&&_r.setOpen(!1)}};'
        'window.addEventListener("message",_om);return()=>{window.removeEventListener("message",_om)}},[b]);'
        'var h=(0,F.useCallback)(k=>{g();if(k.touches.length===1){var l=k.touches[0],m=k.currentTarget,n=l.target??k.target;'
        'n instanceof Element||(n=n?.parentElement);'
        'if(n instanceof Element&&m.contains(n)&&(k=m.getBoundingClientRect(),!(k.width<=0))){'
        'var _doc=m.ownerDocument;'
        'if(!(l.clientX<k.left+24||l.clientX>k.right-24)&&(b.current.left||b.current.right)&&'
        '!n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\')&&'
        '!(_doc&&_doc.querySelector(\'.agy-picker-backdrop,.agy-remote-backdrop,.agy-ga-backdrop,.agy-cat-backdrop,.agy-ai-backdrop,[role="dialog"][data-state="open"],[role="dialog"][data-open],[role="alertdialog"][data-state="open"],[role="alertdialog"][data-open],[role="menu"][data-open],[data-radix-popper-content-wrapper],[data-bottom-sheet-popup]\'))){'
        'var p=void 0,q=!1,r="",t=0,_rc=k,v=_doc?.defaultView??window,u=performance.now(),'
        'x=l.clientX,y=l.clientY,z=x,A=0,B=0,C=!1,D=!1,E=[{x,time:u}],'
        'G=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier&&T.target===l.target)return T}},'
        'I=()=>{var R=(z-x)*t;if(R>=64&&B-R<=24)return!0;if(A!==t)return!1;'
        'for(var S=performance.now();E.length>1&&S-E[0].time>120;)E.shift();'
        'var T=E[0];S-=T.time;T=(z-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},'
        'K=()=>{var R=p?b.current[p]:void 0;R&&R.isOpen===q&&R.setOpen(!q)},'
        'J=()=>{D=!0;d.current=null;K()},'
        'M=R=>{var S=performance.now(),T=R-z;T!==0&&(A=T>0?1:-1);z=R;'
        'E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));'
        'for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();B=Math.max(B,(R-x)*t)},'
        'N=R=>{var S=R.touches.length===1?G(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();'
        'else{if(!C){var T=S.clientX-x,W=S.clientY-y;'
        'if(Math.hypot(T,W)<11){performance.now()-u>450&&g();return}'
        'var _dir=T<0?"left":"right",_side=ghe(x,_rc,b.current,_dir),_cfg=_side?b.current[_side]:void 0;'
        'if(!_cfg||performance.now()-u>450||Math.abs(T)<=1.5*Math.abs(W)||R.defaultPrevented){g();return}'
        'p=_side;q=_cfg.isOpen;r=_dir;t=r==="left"?-1:1;var _blk=!1;'
        'a:{for(T=n;T&&T!==m;T=T.parentElement){var Z=v.getComputedStyle(T);'
        'if(Z.touchAction!=="auto"&&Z.touchAction!=="manipulation"&&!/pan-(x|left|right)/.test(Z.touchAction)){_blk=!0;break a}'
        'if(T instanceof HTMLElement&&(Z.overflowX==="auto"||Z.overflowX==="scroll")){W=T.scrollWidth-T.clientWidth;'
        'var V=Z.direction==="rtl";Z=V?-W:0;V=V?0:W;'
        'if(W>1&&(r==="left"?T.scrollLeft<V-1:T.scrollLeft>Z+1)){_blk=!0;break a}}}}'
        'if(_blk){g();return}C=!0}'
        'R.cancelable&&R.preventDefault();M(S.clientX);R=(z-x)*t;'
        'R>=64&&B-R<=24?d.current===null&&(d.current=setTimeout(J,220)):f()}else g()},'
        'O=R=>{if(!G(R.touches)&&(g(),!D&&C)){var S=G(R.changedTouches);'
        '!S&&R.changedTouches.length>0||(S&&(S.clientX-z)*t>0&&M(S.clientX),I()&&K())}},'
        'Q=R=>{G(R.touches)||g()},P=()=>{D||g()};'
        'v.addEventListener("touchmove",N,{passive:!1});v.addEventListener("touchend",O);'
        'v.addEventListener("touchcancel",Q);v.addEventListener("contextmenu",P,!0);'
        'c.current=()=>{v.removeEventListener("touchmove",N);v.removeEventListener("touchend",O);'
        'v.removeEventListener("touchcancel",Q);v.removeEventListener("contextmenu",P,!0)}}}}},[f,g,b]);'
        'return a.left||a.right?h:void 0};'
    )

    cd_target = 'pb=hhe({left:!y||E||ha&&!k?void 0:{isOpen:k,setOpen:lb},right:!(y&&oa&&Lb)||hb||U&&k?void 0:{isOpen:ca,setOpen:Ya}})'
    cd_repl = 'pb=hhe({left:!y||E||(ha||hb&&ca)&&!k?void 0:{isOpen:k,setOpen:lb},right:!(y&&oa&&Lb)||U&&k?void 0:{isOpen:ca,setOpen:Ya}})'

    kd_target = (
        'F.createElement("div",{className:"absolute inset-0 bg-black/25 z-[5999] transition-opacity duration-300 motion-reduce:transition-none",'
        'style:{opacity:c?0:1,pointerEvents:c?"none":"auto"},onClick:()=>{var g=f();g&&d(Ds({panelScope:g,isOpen:!1}))}})'
    )
    kd_repl = (
        'F.createElement("div",{"data-testid":"side-panel-popover-backdrop",'
        'className:"absolute inset-0 bg-black/25 z-[5999] transition-opacity duration-300 motion-reduce:transition-none",'
        'style:{opacity:c?0:1,pointerEvents:c?"none":"auto"},onClick:()=>{var g=f();g&&d(Ds({panelScope:g,isOpen:!1}))}})'
    )

    if wzd_target not in content or cd_target not in content or kd_target not in content:
        print(
            f"[web-patch] WARNING: Desktop swipe patterns did not match in main.js "
            f"(hhe={wzd_target in content}, pb={cd_target in content}, kd={kd_target in content})",
            file=sys.stderr,
        )
        return content, False

    content = content.replace(wzd_target, wzd_repl, 1)
    content = content.replace(cd_target, cd_repl, 1)
    content = content.replace(kd_target, kd_repl, 1)
    print("[web-patch] Successfully patched Desktop Mode full-screen horizontal swipe (__agDesktopSwipePatch)")
    return content, True


def patch_settings_menu_swipe(content):
    """Enable horizontal swipe gesture (and Android Back testid) for the Settings hamburger navigation drawer (qJc)."""
    if "__agSettingsMenuSwipePatch" in content:
        print("[web-patch] Settings menu swipe patch already present in main.js")
        return content, False

    dtc_target = (
        'function qJc(){var a=rm(HD),b=rm(ID),c=rm(JD),d=rm(LD),f=JSON.stringify([a,b,c,d]),[g,h]=(0,F.useState)(null);'
        'a=g===f;b=eGc();return F.createElement(F.Fragment,null,'
        'F.createElement("div",{className:"h-12 w-full bg-background flex items-center px-16 shrink-0 z-20"},'
        'F.createElement("div",{className:"flex items-center gap-1.5 select-none"},'
        'b.map((k,l,m)=>F.createElement(F.Fragment,{key:k},'
        'F.createElement("span",{className:"text-sm font-medium text-muted-foreground"},k),'
        'l<m.length-1&&F.createElement(Px,\n{name:"chevron_right",size:14,className:"text-muted-foreground/60 shrink-0"}))))),'
        'F.createElement("button",{onClick:()=>{h(f)},className:"absolute top-2 left-4 z-30 p-1.5 rounded-md hover:bg-muted text-muted-foreground hover:text-foreground transition-colors","aria-label":"Open settings menu"},'
        'F.createElement(Px,{name:"menu",size:20})),'
        'a&&F.createElement(F.Fragment,null,'
        'F.createElement("div",{className:"absolute inset-0 bg-black/45 z-40 transition-opacity animate-in fade-in",onClick:()=>{h(null)}}),\n'
        'F.createElement("div",{className:"surface-opaque absolute left-0 top-0 bottom-0 w-[240px] bg-sidebar z-50 shadow-2xl flex flex-col animate-in slide-in-from-left duration-200"},'
        'F.createElement("div",{className:"flex justify-end items-center px-4 py-2"},'
        'F.createElement("button",{onClick:()=>{h(null)},className:"p-1 rounded hover:bg-muted text-muted-foreground hover:text-foreground"},'
        'F.createElement(Px,{name:"close",size:16}))),'
        'F.createElement("div",{className:"flex-1 overflow-hidden min-h-0"},F.createElement(pJc,\nnull)))))};'
    )

    dtc_repl = (
        'function qJc(){/*__agSettingsMenuSwipePatch*/var a=rm(HD),b=rm(ID),c=rm(JD),d=rm(LD),f=JSON.stringify([a,b,c,d]),[g,h]=(0,F.useState)(null);'
        'a=g===f;b=eGc();'
        'var _hr=(0,F.useRef)(null),_sr=(0,F.useRef)({open:a,key:f});_sr.current={open:a,key:f};'
        '(0,F.useEffect)(()=>{var _root=_hr.current?.parentElement;if(!_root)return;'
        'var _cl=null,_tm=null,'
        '_ct=()=>{_tm!==null&&(clearTimeout(_tm),_tm=null)},'
        '_rst=()=>{_ct();_cl?.();_cl=null},'
        '_onS=k=>{_rst();if(!k.touches||k.touches.length!==1)return;'
        'var l=k.touches[0],n=l.target??k.target;n instanceof Element||(n=n?.parentElement);'
        'if(!(n instanceof Element&&_root.contains(n)))return;'
        'var _rc=_root.getBoundingClientRect();if(_rc.width<=0)return;'
        'var _onBtn=!!n.closest(\'[aria-label="Open settings menu"]\');'
        'if(!_onBtn&&(l.clientX<_rc.left+24||l.clientX>_rc.right-24))return;'
        'if(n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\'))return;'
        'var _doc=_root.ownerDocument;'
        'if(_doc&&_doc.querySelector(\'.agy-picker-backdrop,.agy-remote-backdrop,.agy-ga-backdrop,.agy-cat-backdrop,.agy-ai-backdrop,[role="alertdialog"][data-state="open"],[role="alertdialog"][data-open],[role="menu"][data-open],[data-radix-popper-content-wrapper],[data-bottom-sheet-popup]\'))return;'
        'var q=_sr.current.open,r=q?"left":"right",t=q?-1:1,'
        'v=_doc?.defaultView??window,w=performance.now(),'
        'x=l.clientX,y=l.clientY,z=x,A=0,B=0,C=!1,D=!1,E=[{x,time:w}],'
        'G=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier)return T}},'
        'I=()=>{var R=(z-x)*t;if(R>=64&&B-R<=24)return!0;if(A!==t)return!1;'
        'for(var S=performance.now();E.length>1&&S-E[0].time>120;)E.shift();'
        'var T=E[0];S-=T.time;T=(z-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},'
        'J=()=>{_sr.current.open===q&&h(q?null:_sr.current.key)},'
        'K=()=>{D=!0;_tm=null;J()},'
        'L=R=>{var S=performance.now(),T=R-z;T!==0&&(A=T>0?1:-1);z=R;'
        'E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));'
        'for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();B=Math.max(B,(R-x)*t)},'
        'N=R=>{var S=R.touches.length===1?G(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();'
        'else{if(!C){var T=S.clientX-x,V=S.clientY-y;'
        'if(Math.hypot(T,V)<11){performance.now()-w>450&&_rst();return}'
        'if(performance.now()-w>450||Math.abs(T)<=1.5*Math.abs(V)||(T<0?"left":"right")!==r||R.defaultPrevented){_rst();return}'
        'var _blk=!1;'
        'if(!_onBtn)a:{for(T=n;T&&T!==_root;T=T.parentElement){var W=v.getComputedStyle(T);'
        'if(W.touchAction!=="auto"&&W.touchAction!=="manipulation"&&!/pan-(x|left|right)/.test(W.touchAction)){_blk=!0;break a}'
        'if(T instanceof HTMLElement&&(W.overflowX==="auto"||W.overflowX==="scroll")){V=T.scrollWidth-T.clientWidth;'
        'var X=W.direction==="rtl";W=X?-V:0;X=X?0:V;'
        'if(V>1&&(r==="left"?T.scrollLeft<X-1:T.scrollLeft>W+1)){_blk=!0;break a}}}}'
        'if(_blk){_rst();return}C=!0}'
        'R.cancelable&&R.preventDefault();L(S.clientX);R=(z-x)*t;'
        'R>=64&&B-R<=24?_tm===null&&(_tm=setTimeout(K,220)):_ct()}else _rst()},'
        'O=R=>{if(!G(R.touches)&&(_rst(),!D&&C)){var S=G(R.changedTouches);'
        '!S&&R.changedTouches.length>0||(S&&(S.clientX-z)*t>0&&L(S.clientX),I()&&J())}},'
        'P=R=>{G(R.touches)||_rst()},Q=()=>{D||_rst()};'
        'v.addEventListener("touchmove",N,{passive:!1});v.addEventListener("touchend",O);'
        'v.addEventListener("touchcancel",P);v.addEventListener("contextmenu",Q,!0);'
        '_cl=()=>{v.removeEventListener("touchmove",N);v.removeEventListener("touchend",O);'
        'v.removeEventListener("touchcancel",P);v.removeEventListener("contextmenu",Q,!0)}};'
        '_root.addEventListener("touchstart",_onS,{capture:!0,passive:!0});'
        'return()=>{_rst();_root.removeEventListener("touchstart",_onS,{capture:!0})}},[]);'
        'return F.createElement(F.Fragment,null,'
        'F.createElement("div",{ref:_hr,className:"h-12 w-full bg-background flex items-center px-16 shrink-0 z-20"},'
        'F.createElement("div",{className:"flex items-center gap-1.5 select-none"},'
        'b.map((k,l,m)=>F.createElement(F.Fragment,{key:k},'
        'F.createElement("span",{className:"text-sm font-medium text-muted-foreground"},k),'
        'l<m.length-1&&F.createElement(Px,\n{name:"chevron_right",size:14,className:"text-muted-foreground/60 shrink-0"}))))),'
        'F.createElement("button",{onClick:()=>{h(f)},className:"absolute top-2 left-4 z-30 p-1.5 rounded-md hover:bg-muted text-muted-foreground hover:text-foreground transition-colors","aria-label":"Open settings menu"},'
        'F.createElement(Px,{name:"menu",size:20})),'
        'a&&F.createElement(F.Fragment,null,'
        'F.createElement("div",{"data-testid":"settings-menu-backdrop",className:"absolute inset-0 bg-black/45 z-40 transition-opacity animate-in fade-in",onClick:()=>{h(null)}}),\n'
        'F.createElement("div",{"data-testid":"settings-menu-drawer",className:"surface-opaque absolute left-0 top-0 bottom-0 w-[240px] bg-sidebar z-50 shadow-2xl flex flex-col animate-in slide-in-from-left duration-200"},'
        'F.createElement("div",{className:"flex justify-end items-center px-4 py-2"},'
        'F.createElement("button",{onClick:()=>{h(null)},className:"p-1 rounded hover:bg-muted text-muted-foreground hover:text-foreground"},'
        'F.createElement(Px,{name:"close",size:16}))),'
        'F.createElement("div",{className:"flex-1 overflow-hidden min-h-0"},F.createElement(pJc,\nnull)))))};'
    )

    if dtc_target not in content:
        print("[web-patch] WARNING: Settings menu pattern (qJc) did not match in main.js", file=sys.stderr)
        return content, False

    content = content.replace(dtc_target, dtc_repl, 1)
    print("[web-patch] Successfully patched Settings menu drawer swipe (__agSettingsMenuSwipePatch)")
    return content, True


def patch_terminal_mobile(content):
    """Guard xterm/PTY resize against hidden/zero-width collapses (cols=2 wrap bug) and hook mobile terminal bridge."""
    if "__agTerminalMobilePatch" in content:
        print("[web-patch] Terminal mobile patch already present in main.js")
        return content, False

    modified = False

    # 1. Guard useAutoResize against collapsed/hidden containers (e.g. side-panel-popover width:0 -> cols=2)
    #    and register live xterm instances with window.__agTerminalMobile.
    resize_target = (
        'useAutoResize(a,b,c){(0,F.useEffect)(()=>{if(a&&b){var d=new dMc;a.loadAddon(d);'
        'var f=new ResizeObserver(g=>{if(g&&g.length!==0&&(g=cMc(d))&&g.cols>0&&g.rows>0){'
        'let h=cMc(d);h&&d._terminal&&!isNaN(h.cols)&&!isNaN(h.rows)&&'
        '(g=d._terminal._core,d._terminal.rows!==h.rows||d._terminal.cols!==h.cols)&&'
        '(g._renderService.clear(),d._terminal.resize(h.cols,h.rows));\n'
        'a.cols>0&&a.rows>0&&c(a.cols,a.rows)}});f.observe(b);return()=>{f.disconnect();d.dispose()}}},[a,b,c])}'
    )
    resize_repl = (
        'useAutoResize(a,b,c){(0,F.useEffect)(()=>{if(a&&b){/*__agTerminalMobilePatch*/var d=new dMc;a.loadAddon(d);'
        'var _fit=()=>{try{if(!b.isConnected)return;var _r=b.getBoundingClientRect();'
        'if(!_r||_r.width<80||_r.height<32)return;'
        'var _cs=window.getComputedStyle?window.getComputedStyle(b):null;'
        'if(_cs&&(_cs.display==="none"||_cs.visibility==="hidden"))return;'
        'var _h=cMc(d);if(!_h||!d._terminal||isNaN(_h.cols)||isNaN(_h.rows)||_h.cols<10||_h.rows<2)return;'
        '(d._terminal.rows!==_h.rows||d._terminal.cols!==_h.cols)&&'
        '(d._terminal._core._renderService.clear(),d._terminal.resize(_h.cols,_h.rows));'
        'a.cols>=10&&a.rows>=2&&c(a.cols,a.rows)}catch(_){}},'
        '_raf=0,_sched=()=>{_raf||(typeof requestAnimationFrame==="function"?_raf=requestAnimationFrame(()=>{_raf=0;_fit()}):_fit())};'
        'var f=new ResizeObserver(g=>{g&&g.length!==0&&_fit()});f.observe(b);_sched();'
        'try{document.fonts&&document.fonts.ready&&document.fonts.ready.then(_sched)}catch(_){}'
        'try{window.__agTerminalMobile&&typeof window.__agTerminalMobile.registerTerminal==="function"&&window.__agTerminalMobile.registerTerminal(a,b,c,_sched)}catch(_){}'
        'return()=>{if(_raf&&typeof cancelAnimationFrame==="function")cancelAnimationFrame(_raf);'
        'try{window.__agTerminalMobile&&typeof window.__agTerminalMobile.unregisterTerminal==="function"&&window.__agTerminalMobile.unregisterTerminal(a)}catch(_){}'
        'f.disconnect();d.dispose()}}},[a,b,c])}'
    )
    if resize_target in content:
        content = content.replace(resize_target, resize_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: useAutoResize pattern did not match in main.js", file=sys.stderr)

    # 2. Guard grb.prototype.resize against degenerate PTY resize payloads (cols < 10 or rows < 2).
    pty_resize_target = 'async resize(a,b){var c=e,d=e;try{if(!this.isDisposed&&(this.pendingResize={cols:a,rows:b},!this.resizeInFlight)){'
    pty_resize_repl = 'async resize(a,b){var c=e,d=e;try{if(!this.isDisposed&&a>=10&&b>=2&&(this.pendingResize={cols:a,rows:b},!this.resizeInFlight)){'
    if pty_resize_target in content:
        content = content.replace(pty_resize_target, pty_resize_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: grb.resize pattern did not match in main.js", file=sys.stderr)

    # 3. Route desktop Ctrl+C terminal copy through __agTerminalMobile.copyText when present (AndroidBridge fallback).
    copy_target = (
        'navigator.clipboard.writeText(a.getSelection()).catch(c=>\n'
        '{console.warn("Failed to copy text to clipboard:",c)})'
    )
    copy_repl = (
        '(window.__agTerminalMobile&&typeof window.__agTerminalMobile.copyText==="function"'
        '?Promise.resolve(window.__agTerminalMobile.copyText(a.getSelection()))'
        ':navigator.clipboard.writeText(a.getSelection())).catch(c=>\n'
        '{console.warn("Failed to copy text to clipboard:",c)})'
    )
    if copy_target in content:
        content = content.replace(copy_target, copy_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: useTerminalCopyPaste pattern did not match in main.js", file=sys.stderr)

    if modified:
        print("[web-patch] Successfully patched Terminal mobile resize & copy hooks (__agTerminalMobilePatch)")
    return content, modified


def patch_context_quota_indicator(content):
    """Make 'Context and quota indicator' reliably render, open on touch/narrow viewports, and work in Google OAuth + BYOK modes."""
    if "__agContextIndicatorPatch" in content:
        print("[web-patch] Context & quota indicator patch already present in main.js")
        return content, False

    modified = False

    # 1. Safe eNd subscription via bI(a) so new conversations (conversationId === undefined) never crash.
    jyd_target = 'function eNd(a){a=aI(a);return sm(a,{selector:$Md,equalityFn:aNd})};'
    jyd_repl = 'function eNd(a){/*__agContextIndicatorPatch*/var b=bI(a);return sm(b??ZH,{selector:$Md,equalityFn:aNd})};'

    # 2. Render gNd whenever contextUsageIndicatorEnabled is ON (including new chats & before 1st turn),
    #    forwarding currentModelConfig (ma) + quotaScope (na) for accurate Model Quota + BYOK display.
    ehd_target = 'contextUsageIndicator:s2a&&d?F.createElement(gNd,{conversationId:d}):void 0,'
    ehd_repl = 'contextUsageIndicator:s2a?F.createElement(gNd,{conversationId:d,currentModelConfig:ma,quotaScope:na}):void 0,'

    # 3. Upgrade gNd: never disappear when enabled; add type="button", finalFocus:!1, viewport clamping,
    #    mobile sheet "Model Quota" header, qAc.Provider scope, and BYOK model badge.
    lyd_target = (
        'function gNd({conversationId:a}){a=eNd(a);var b=pl().get("inputComponent")?.showModelUsage===!0,'
        '[c,d]=(0,F.useState)(!1),f=dNd(),g=(0,F.useCallback)(l=>{l&&f();d(l)},[f]);if(!a)return null;'
        'var h=Math.round(a.usedFraction*100),k=String(h);return F.createElement(vS,{open:c,onOpenChange:g,placement:"top-end"},'
        'F.createElement(wS,{asChild:!0},F.createElement(aH,{variant:"ghost",size:"icon-lg",'
        '"data-testid":"context-usage-indicator","aria-label":a.compactedSinceLastCall?'
        '"Context window about "+k+"% full, compacted since the last response":\n"Context window "+k+"% full",'
        'className:lk("rounded-full",a.usedFraction>=.8?"text-warning":"text-muted-foreground")},'
        'F.createElement(hNd,{fraction:a.usedFraction}))),F.createElement(xS,{className:"w-80 !p-0",scrollable:!0},'
        'F.createElement(iNd,{summary:a,percent:h}),b&&F.createElement("div",{className:"border-t border-border px-1 py-2"},'
        'F.createElement(sAc,null))))}'
    )
    lyd_repl = (
        'function gNd({conversationId:a,currentModelConfig:_mc,quotaScope:_qs}){'
        'a=eNd(a);var b=pl().get("inputComponent")?.showModelUsage===!0,'
        '[c,d]=(0,F.useState)(!1),f=dNd(),g=(0,F.useCallback)(l=>{l&&f();d(l)},[f]),'
        '_isMobSheet=DK()||(u7b()<2&&CK()),'
        '_isLocalHf=!!(_mc&&typeof _mc.modelId==="string"&&_mc.modelId.indexOf("agy-byok::local-huggingface::")===0),'
        '_isByok=!!(_mc&&((typeof _mc.modelId==="string"&&_mc.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("_mc")
        + ')),'
        '_frac=a?a.usedFraction:0,h=a?Math.round(a.usedFraction*100):0,k=String(h),'
        '_aria=a?(a.compactedSinceLastCall?"Context window about "+k+"% full, compacted since the last response":"Context window "+k+"% full"):"Context window and model quota";'
        'if(typeof window!=="undefined"&&_mc&&typeof _mc.modelId==="string"){window.__agActiveModelId=_mc.modelId;if(a)(window.__agConvModelIds=window.__agConvModelIds||{})[a]=_mc.modelId}'
        'return F.createElement(vS,{open:c,onOpenChange:g,placement:"top-end"},'
        'F.createElement(wS,{asChild:!0},F.createElement(aH,{type:"button",variant:"ghost",size:"icon-lg",'
        '"data-testid":"context-usage-indicator","aria-label":_aria,'
        'className:lk("rounded-full agy-ctx-indicator-btn",a&&a.usedFraction>=.8?"text-warning":"text-muted-foreground")},'
        'F.createElement(hNd,{fraction:_frac}))),'
        'F.createElement(xS,{className:"w-80 max-w-[calc(100vw-16px)] !p-0 agy-ctx-popover",scrollable:!0,finalFocus:!1},'
        'a?F.createElement(iNd,{summary:a,percent:h}):'
        'F.createElement("div",{className:"flex flex-col gap-2 p-3 text-sm","data-testid":"context-usage-panel"},'
        'F.createElement("div",{className:"font-medium text-muted-foreground"},"Context Window"),'
        'F.createElement("div",{className:"flex items-center justify-between text-foreground tabular-nums"},'
        'F.createElement("span",null,"0% used")," ",'
        'F.createElement("span",{className:"text-muted-foreground"},"Waiting for first response")),'
        'F.createElement("div",{className:"flex h-1.5 w-full overflow-hidden rounded-full bg-muted",role:"img","aria-label":"0% of the context window used"})),'
        '_isByok&&F.createElement("div",{className:"px-3 pb-2"},'
        'F.createElement("div",{"data-testid":"context-usage-byok-note"},'
        'F.createElement("span",null,_isLocalHf?"Local HF":"Custom API Key"),'
        'F.createElement("span",{className:"agy-ctx-byok-model"},_mc.label||(_isLocalHf?"Local HF":"BYOK")))),'
        'b&&F.createElement("div",{className:"border-t border-border px-1 py-2"},'
        '_isMobSheet&&F.createElement("div",{"data-testid":"context-quota-mobile-header",className:"px-2 pb-1 text-sm font-medium text-muted-foreground"},"Model Quota"),'
        'F.createElement(qAc.Provider,{value:_qs},F.createElement(sAc,null)))))}'
    )

    # 4. Adapt Popover (vS) to touch bottom sheet on narrow Desktop Mode portrait viewports (respecting disableMobileSheet).
    at_target = 'function vS({open:a,defaultOpen:b=!1,onOpenChange:c,onOpenChangeComplete:d,placement:f="bottom-start",matchTriggerWidth:g=!1,children:h,openOnMouseDown:k=!1,modal:l,disableMobileSheet:m=!1}){var [n,p]=F.useState(b),q=a!==void 0,r=q?a:n,t=DK()&&!m,'
    at_repl = 'function vS({open:a,defaultOpen:b=!1,onOpenChange:c,onOpenChangeComplete:d,placement:f="bottom-start",matchTriggerWidth:g=!1,children:h,openOnMouseDown:k=!1,modal:l,disableMobileSheet:m=!1}){var [n,p]=F.useState(b),q=a!==void 0,r=q?a:n,_agNarrowPop=u7b()<2,t=(DK()||(_agNarrowPop&&CK()))&&!m,'

    # 5. Prevent transient jetboxWriteState RPC failures from causing unhandled rejections when toggling contextUsageIndicatorEnabled.
    vwe_target = 'async function RPe(a,b){var c=e,d=e;try{d(await c(M$(a,{contextUsageIndicatorEnabled:b})))}finally{c()}}'
    vwe_repl = 'async function RPe(a,b){var c=e,d=e;try{try{d(await c(M$(a,{contextUsageIndicatorEnabled:b})))}catch(_){d()}}finally{c()}}'

    if (
        jyd_target in content
        and ehd_target in content
        and lyd_target in content
        and at_target in content
        and vwe_target in content
    ):
        content = (
            content.replace(jyd_target, jyd_repl, 1)
            .replace(ehd_target, ehd_repl, 1)
            .replace(lyd_target, lyd_repl, 1)
            .replace(at_target, at_repl, 1)
            .replace(vwe_target, vwe_repl, 1)
        )
        modified = True
        print("[web-patch] Successfully patched Context & quota indicator (__agContextIndicatorPatch)")
    else:
        print(
            f"[web-patch] WARNING: Context & quota indicator patterns did not match "
            f"(eNd={jyd_target in content}, ehd={ehd_target in content}, gNd={lyd_target in content}, "
            f"vS={at_target in content}, RPe={vwe_target in content})",
            file=sys.stderr,
        )
    return content, modified


def patch_agent_notifications(content):
    """Enable desktop-style native Android agent notifications via WebNotificationService + real host focus."""
    if "__agAgentNotificationsPatch" in content:
        print("[web-patch] Agent notifications patch already present in main.js")
        return content, False

    modified = False

    # 1. WebNotificationService.sendNotification: allow native Android notifications when another
    #    conversation finishes while the app is focused (upstream already gates via !isConversationInView)
    #    and forward a.payload as Notification data so native click intents carry cascadeId.
    uae_send_target = 'else if(typeof document==="undefined"||!document.hasFocus()){try{var g=new Notification(a.title,{body:a.body,silent:f,tag:a.id})}'
    uae_send_repl = 'else if(/*__agAgentNotificationsPatch*/typeof document==="undefined"||!document.hasFocus()||!!window.__agAgentNotifications?.shouldAllowForegroundNotification?.()){try{var g=new Notification(a.title,{body:a.body,silent:f,tag:a.id,data:a.payload})}'

    # 2. WebNotificationService.clearNotifications: also clear native Android shade alerts by cascadeId
    #    so alerts posted prior to a WebView reload are dismissed when opening the conversation.
    uae_clear_target = 'async clearNotifications(a){this.extensionApi?this.extensionApi.clearBrowserNotifications({cascadeId:a}).catch(b=>{console.error("[WebNotificationService] Failed to clear notifications:",b)}):this.isEmbedded?(a=ADe(new H9,(new $Ce).setCascadeId(a)),J9(a)):this.tracker.clear(a)}'
    uae_clear_repl = 'async clearNotifications(a){this.extensionApi?this.extensionApi.clearBrowserNotifications({cascadeId:a}).catch(b=>{console.error("[WebNotificationService] Failed to clear notifications:",b)}):this.isEmbedded?(a=ADe(new H9,(new $Ce).setCascadeId(a)),J9(a)):(this.tracker.clear(a),window.__agAgentNotifications?.clearForConversation?.(a))}'

    # 3. isConversationInView callback in tjb dispatch: use real Android Activity foreground state
    #    so backgrounded/locked WebViews never falsely suppress notifications when document.hasFocus() stays true.
    dgb_inview_target = 'm||B.dispatch(tjb(Ya=>za.notificationService.sendNotification(Ya),sa.product.nameShort,sa.product.soundFiles,Ya=>{za.notificationService.playSound?.(Ya)},Ya=>{var lb;if(lb=document.visibilityState==="visible"&&document.hasFocus()){'
    dgb_inview_repl = 'm||B.dispatch(tjb(Ya=>za.notificationService.sendNotification(Ya),sa.product.nameShort,sa.product.soundFiles,Ya=>{za.notificationService.playSound?.(Ya)},Ya=>{var lb;if(lb=window.__agAgentNotifications?.isHostForeground?window.__agAgentNotifications.isHostForeground():document.visibilityState==="visible"&&document.hasFocus()){'

    # 4. Register router navigator (Oke) when router h6 initializes so cold-start / post-reload
    #    notification taps still navigate directly to /c/$cascadeId.
    router_nav_target = 'h6=p=new Sxa({routeTree:Kke,history:q,InnerWrap:k,context:rke,basepath:p.basepath,parseSearch:Mke,stringifySearch:Nke})'
    router_nav_repl = 'h6=p=new Sxa({routeTree:Kke,history:q,InnerWrap:k,context:rke,basepath:p.basepath,parseSearch:Mke,stringifySearch:Nke});window.__agAgentNotifications?.registerNavigator?.(Oke)'

    # 5. Expose Settings -> Notifications screen and optional sound toggle in both Google OAuth and BYOK modes.
    notif_settings_target = 'notificationsSettings:{feature:!1,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},\nfeature:!0}]}'
    notif_settings_repl = 'notificationsSettings:{feature:!0,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},\nfeature:!0}]}'
    eae_sound_target = 'function mEe(a){return Ek(Bk(),"enable-notifications-settings")&&(a?.getEnableSoundsForSpecialEvents()??!1)}'
    eae_sound_repl = 'function mEe(a){return(!!window.__agAgentNotifications?.hasNativeBridge?.()||Ek(Bk(),"enable-notifications-settings"))&&(a?.getEnableSoundsForSpecialEvents()??!1)}'

    if (
        uae_send_target in content
        and uae_clear_target in content
        and dgb_inview_target in content
        and router_nav_target in content
        and notif_settings_target in content
        and eae_sound_target in content
    ):
        content = (
            content.replace(uae_send_target, uae_send_repl, 1)
            .replace(uae_clear_target, uae_clear_repl, 1)
            .replace(dgb_inview_target, dgb_inview_repl, 1)
            .replace(router_nav_target, router_nav_repl, 1)
            .replace(notif_settings_target, notif_settings_repl, 1)
            .replace(eae_sound_target, eae_sound_repl, 1)
        )
        modified = True
        print("[web-patch] Successfully patched Agent notifications (__agAgentNotificationsPatch)")
    else:
        print(
            f"[web-patch] WARNING: Agent notifications patterns did not match "
            f"(uae_send={uae_send_target in content}, uae_clear={uae_clear_target in content}, "
            f"dgb_inview={dgb_inview_target in content}, router_nav={router_nav_target in content}, "
            f"notif_settings={notif_settings_target in content}, eae_sound={eae_sound_target in content})",
            file=sys.stderr,
        )
    return content, modified


def verify_patched_content(content):
    checks = [
        # Appearance
        ("appearance:desktop_mode", "Desktop Mode" in content and "ag_desktop_mode" in content),
        ("appearance:desktop_mode_token", "window.Android.setDesktopMode(window.__AG_NATIVE_BRIDGE_TOKEN__||'',v)" in content),
        ("appearance:no_legacy_ai_models", "AI Models & API Keys" not in content),
        ("appearance:no_legacy_catalogue", "Skills & Plugins Catalogue" not in content),
        # Voice input
        ("voice_input:exp_flags", '==="enable-audio-transcription"||' in content and "this.experimentEnabledProviders.set(" in content),
        ("voice_input:has_microphone", "window.__agVoiceBridge?.hasMicrophone?.()" in content),
        ("voice_input:rpc_bridge", "window.__agVoiceBridge.streamAudioTranscription(" in content),
        ("voice_input:native_mic_bypass", "window.__agVoiceBridge?.shouldUseNativeMic?.()" in content),
        # Onboarding layout & mobile non-sandboxed terminal defaults
        (
            "onboarding:card_1",
            'className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-full max-w-[440px] box-border max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-center gap-4 mb-4"' in content,
        ),
        (
            # Second upstream variant of the same card, differing only in `items-stretch`.
            # Asserting `items-center` alone let this one stay 480px wide (V7).
            "onboarding:card_1_stretch",
            'className:"relative border border-border bg-card rounded-2xl shadow-sm !bg-card/90 w-full max-w-[440px] box-border max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-stretch gap-4 mb-4"' in content,
        ),
        (
            # Any onboarding card still carrying the fixed 480px width would overflow a
            # 360-430px portrait viewport. `w-[480px] max-w-full` matches all four upstream
            # card variants and deliberately ignores unrelated `max-w-[480px]` /
            # `w-[480px] rounded-xl` usages elsewhere in the bundle.
            "onboarding:no_fixed_480px_cards",
            "w-[480px] max-w-full" not in content,
        ),
        (
            "onboarding:card_2",
            'className:"w-full max-w-[440px] box-border min-h-0 max-h-full flex flex-col overflow-hidden p-6"' in content,
        ),
        ("onboarding:card_3", 'className:"w-full max-w-[440px] box-border p-6"' in content),
        (
            "onboarding:no_enableTerminalSandbox_true",
            "enableTerminalSandbox:!0" not in content and "ENABLE_TERMINAL_SANDBOX]:!0" not in content,
        ),
        ("onboarding:no_sandboxMode_true", "sandboxMode:!0" not in content),
        (
            "onboarding:enableTerminalSandbox_false",
            bool(re.search(r"(?:enableTerminalSandbox|\[[A-Za-z0-9_$]+\.ENABLE_TERMINAL_SANDBOX\]):!1,\s*(?:cascadeAutoExecutionPolicy|\[[A-Za-z0-9_$]+\.CASCADE_AUTO_EXECUTION_POLICY\]):", content)),
        ),
        (
            "onboarding:default_sandboxMode_false",
            bool(re.search(r"default:return[^{]*\{sandboxMode:!1,\s*autoExecutionPolicy:[A-Za-z0-9_$]+\.CascadeCommandsAutoExecution\.EAGER", content)),
        ),
        # MCP & Plugins fallback
        ("mcp_plugins_fallback", "__agMcpPluginsFallback" in content),
        # Voice mode AudioWorklet & mic fallback
        ("voice_mode_worklet", "__agVoiceMicWorkletPatch" in content),
        ("voice_mode_worklet:gum_fallback", "window.Android?.cancelVoiceRecognition?." in content),
        # Remote projects startup (all required v2.40 sub-patches)
        ("remote_startup:ui_flag", "__agRemoteStartupPatch" in content),
        (
            "remote_startup:all_flags",
            'for(var _f of["enable-audio-transcription","enable-remote-ai","enable-github-decorator","enable-voice-relay"])' in content,
        ),
        ("remote_startup:mendel_retry", "__agMendelRetried" in content),
        ("remote_startup:cloud_stream_poll", "listProjects({backend:2},{signal:" in content),
        ("remote_startup:gh_repo_retry", '}).catch(()=>\n{t.current=!1;' in content or '}).catch(()=>{t.current=!1;' in content),
        # Agent state stream resync
        ("agent_stream_resync", "__agStreamResyncPatch" in content and "(_isLoc()?12E4:2E4)" in content),
        # Composer '+' button IME conflict fix
        ("composer_plus:marker", "__agComposerPlusPatch" in content),
        (
            "composer_plus:button_type",
            'type:"button","aria-label":"Add context"' in content or '"type":"button","aria-label":"Add context"' in content,
        ),
        # Default project directory
        ("default_project_dir:open", "__agDefaultProjectDirPatch" in content),
        ("default_project_dir:picker_guard", "var _agInit=" in content),
        # Mobile Project Settings
        ("mobile_project_settings:tec", "__agMobileProjectSettingsPatch" in content),
        (
            # The injected cases must land inside the settings screen switcher ($Fc), directly
            # before its own `case "Provide Feedback":return F.createElement(`, and never in the
            # earlier screen-id -> display-title mapper `DU` (whose first `case "Provide
            # Feedback":` starts ~355 KB earlier). A plain substring check passes even when the
            # cases were injected into the wrong function, which blanks the mobile Project
            # General / Folders / Agent screens (`default:return null`).
            "mobile_project_settings:switch",
            _mobile_project_settings_switch_anchor(content)[0] != -1,
        ),
        (
            "mobile_project_settings:switch_single",
            content.count(MOBILE_PROJECT_SETTINGS_CASES) == 1,
        ),
        ("mobile_project_settings:xec", "_agPid=" in content),
        # Remote avatar spacer
        ("remote_avatar_spacer", "__agRemoteAvatarSpacerPatch" in content),
        # Google accounts quota hooks
        ("google_accounts_hooks", "__agGoogleAccountsPatch" in content),
        ("google_accounts_hooks:quota_fetcher", "window.__agGoogleAccounts?.setQuotaFetcher?." in content),
        ("google_accounts_hooks:quota_summary", "window.__agGoogleAccounts?.onQuotaSummary?." in content),
        ("google_accounts_hooks:user_status_refresh", "window.__agUserStatusRefresh=" in content),
        # Desktop portrait UX (all 10 sub-patches)
        ("desktop_portrait:sb", "__agDesktopPortraitPatch" in content),
        (
            "desktop_portrait:aux",
            '{runtimeGating:{host:[Xj.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}}' in content,
        ),
        (
            "desktop_portrait:touch",
            '{runtimeGating:{host:[Xj.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}' in content,
        ),
        (
            "desktop_portrait:tic",
            'v=rm(LD);var _agNarrow=u7b()<1;h=h.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow;' in content,
        ),
        (
            "desktop_portrait:yic",
            '_agNarrow=u7b()<1,m=k.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow,' in content,
        ),
        (
            "desktop_portrait:QK",
            'function QK({children:a,open:b,onOpenChange:c,onOpenChangeComplete:d,handle:f,ownsHighlight:g=!1,onHighlightExit:h,searchQuery:k,onSearchQueryChange:l}){var _agNarrowMenu=u7b()<2,m=DK()||(_agNarrowMenu&&CK()),' in content,
        ),
        (
            "desktop_portrait:RK",
            'function RK({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=F.useContext(OK),_agNarrowMenu=u7b()<2,k=DK()||(_agNarrowMenu&&CK());' in content,
        ),
        (
            "desktop_portrait:xRd",
            'var wRd=["impression"],xRd=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=u7b()<2,c=DK()||(_agNarrowMenu&&CK()),' in content,
        ),
        ("desktop_portrait:smd", "__agComposerMenusPatch" in content),
        (
            "desktop_portrait:gkd",
            'F.createElement(SK,{side:b,align:"end",offset:6,finalFocus:!1,"data-testid":"permissions-menu",' in content,
        ),
        # Customizations store bridge
        ("customizations_store_bridge", "__agCustomizationsStorePatch" in content),
        # External & large file open (Epd, EFd sig, EFd body, c1, c2)
        ("external_file_open:Epd", "__agOpenExternalFilePatch" in content),
        ("external_file_open:EFd_sig", "__agOpenLargeFilePatch" in content),
        (
            "external_file_open:EFd_body",
            '_canOpen&&F.createElement("button",{type:"button",className:"mt-4 px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer"' in content,
        ),
        (
            "external_file_open:EFd_c1",
            'F.createElement(EFd,{fileContents:r,fileUri:a,customNotFoundView:d,' in content,
        ),
        (
            "external_file_open:EFd_c2",
            'F.createElement(EFd,\n{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},fileUri:a,' in content,
        ),
        # Terminal NOT_FOUND guard
        ("terminal_not_found", "__agTerminalNotFoundPatch" in content),
        # Hybrid models (sRd, locked pRd, Local HF section, and Cloud Remote BYOK filter)
        ("hybrid_models:cmd", "__agHybridModelsPatch" in content and '"local-hf-section-header"' in content),
        ("hybrid_models:remote_desktop_byok", '"byok-remote-enable-row"' in content and "window.__agRemoteDesktop?.openByokSettings" in content and "+ Use Android API Keys on Desktop..." in content),
        ("hybrid_models:cloud_remote_filter", "__agCloudRemoteByokFilterPatch" in content and "_agPms=Ld()?.core.projectManagementService," in content and 'ia.modelId==="gemini-pro-orchestrator-hybrid"))||ia.tagTitle==="Hybrid"' in content),
        ("hybrid_models:cloud_remote_badge", '"Local / Desktop only"' in content),
        ("hybrid_models:cloud_remote_prop", "isCloudRemote:_agIsCloudRemote," in content),
        (
            "hybrid_models:row_label_clamp",
            'className:"min-w-0 flex-1 text-sm text-left",title:Y,style:{display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2"' in content,
        ),
        ("hybrid_models:row_label_prof_strip", '.replace(/^prof_[A-Za-z0-9_-]+::/,"")' in content),
        (
            "hybrid_models:locked_pRd",
            'function pRd(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||PU(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)' in content,
        ),
        # Hybrid orchestrator (all 7 sub-patch groups / 11 targets)
        ("hybrid_orchestrator:rb", 'var _eo=["none","minimal","low","medium","high","xhigh","max"],' in content),
        ("hybrid_orchestrator:sb", 'a.some(o=>o?.modelId?.includes("::effort=")))&&(b=Lzc(a,b||{}))' in content),
        (
            "hybrid_orchestrator:isVisible",
            'isVisible(a){if(a==="orchestratorModel"||a==="orchestratorExecutorModel")return!0;' in content,
        ),
        (
            "hybrid_orchestrator:QU",
            'var _go=a.filter(g=>g&&g.modelId&&g.modelId.indexOf("agy-byok::")!==0);return _go.length>0?_pb(_go):(a.length>0?_pb(a):void 0)}' in content,
        ),
        ("hybrid_orchestrator:SU", "__agHybridOrchestratorPatch" in content),
        (
            "hybrid_orchestrator:bBc",
            'var bBc=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>' in content,
        ),
        ("hybrid_orchestrator:aBc", "window.__agOrchestratorBridge=_br;" in content),
        (
            "hybrid_orchestrator:QQd_ctx",
            "orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:t,contextWindow:v,hidePlanAndUsage:u,showModelQuota:x,isModePresetsActive:y}=ZU()" in content,
        ),
        ("hybrid_orchestrator:QQd_memo", 'ka=_agHybOn?"Hybrid":"Orchestrator",' in content),
        ("hybrid_orchestrator:QQd_hybrid_quota", '_agQS=S;if(_agHybOn&&D){' in content),
        ("hybrid_orchestrator:pWd_hybrid_send_guard", 'Wke=(0,F.useMemo)(()=>{if(q&&(be||r))return!0;try{var _hc=null;' in content),
        (
            "hybrid_orchestrator:nRd_ctx",
            "orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,isCloudRemote:_agIsCloud,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=ZU()" in content,
        ),
        ("hybrid_orchestrator:nRd_row", "hybridMeta:_agHybMeta," in content),
        (
            "hybrid_orchestrator:hybrid_off_row",
            'className:"flex-1 min-w-0 text-sm text-left"},"Hybrid Orchestrator"),F.createElement("span",{className:"shrink-0 whitespace-nowrap opacity-60 text-xs"}' in content,
        ),
        ("hybrid_orchestrator:bBc_label_clamp", "_agDl=o=>" in content and "style:_agCl,title:x" in content),
        # Side Question insert
        ("side_question_insert", "__agSideQuestionInsertPatch" in content),
        # Desktop swipe (hhe, pb, kd)
        ("desktop_swipe:hhe", "__agDesktopSwipePatch" in content),
        (
            "desktop_swipe:pb",
            "pb=hhe({left:!y||E||(ha||hb&&ca)&&!k?void 0:{isOpen:k,setOpen:lb},right:!(y&&oa&&Lb)||U&&k?void 0:{isOpen:ca,setOpen:Ya}})" in content,
        ),
        ("desktop_swipe:kd", '"data-testid":"side-panel-popover-backdrop"' in content),
        # Settings menu swipe
        ("settings_menu_swipe:marker", "__agSettingsMenuSwipePatch" in content),
        ("settings_menu_swipe:backdrop", '"data-testid":"settings-menu-backdrop"' in content),
        ("settings_menu_swipe:drawer", '"data-testid":"settings-menu-drawer"' in content),
        # Terminal mobile resize guard & hooks
        ("terminal_mobile:useAutoResize", "__agTerminalMobilePatch" in content),
        (
            "terminal_mobile:pty_resize_guard",
            "async resize(a,b){var c=e,d=e;try{if(!this.isDisposed&&a>=10&&b>=2&&(this.pendingResize={cols:a,rows:b},!this.resizeInFlight)){" in content,
        ),
        (
            "terminal_mobile:copy_hook",
            'window.__agTerminalMobile&&typeof window.__agTerminalMobile.copyText==="function"' in content,
        ),
        # Context & quota indicator
        ("context_indicator:eNd", "__agContextIndicatorPatch" in content),
        (
            "context_indicator:ehd",
            "contextUsageIndicator:s2a?F.createElement(gNd,{conversationId:d,currentModelConfig:ma,quotaScope:na}):void 0," in content,
        ),
        ("context_indicator:gNd", '"data-testid":"context-usage-byok-note"' in content and "agy-ctx-popover" in content and '_isLocalHf?"Local HF":"Custom API Key"' in content),
        ("context_indicator:vS", "_agNarrowPop=u7b()<2,t=(DK()||(_agNarrowPop&&CK()))&&!m," in content),
        ("context_indicator:RPe", "async function RPe(a,b){var c=e,d=e;try{try{d(await c(M$(a,{contextUsageIndicatorEnabled:b})))}catch(_){d()}}finally{c()}}" in content),
        # Agent notifications
        (
            "agent_notifications:uae_send",
            "__agAgentNotificationsPatch" in content
            and "shouldAllowForegroundNotification" in content
            and "tag:a.id,data:a.payload" in content,
        ),
        ("agent_notifications:uae_clear", "window.__agAgentNotifications?.clearForConversation?.(a)" in content),
        (
            "agent_notifications:dgb_inview",
            "window.__agAgentNotifications?.isHostForeground?window.__agAgentNotifications.isHostForeground():" in content,
        ),
        ("agent_notifications:router_nav", "window.__agAgentNotifications?.registerNavigator?.(Oke)" in content),
        (
            "agent_notifications:settings_screen",
            'notificationsSettings:{feature:!0,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},\nfeature:!0}]}' in content,
        ),
        (
            "agent_notifications:eae_sound",
            'window.__agAgentNotifications?.hasNativeBridge?.()||Ek(Bk(),"enable-notifications-settings")' in content,
        ),
        # Negative / regression guards
        ("guard:no_drag_folders", "__agDragFoldersPatch" not in content),
        ("guard:move_conversation_disabled", "moveConversationToProject:{feature:{enabled:!1}" in content),
    ]
    return [name for name, ok in checks if not ok]


def patch_main(file_path):
    if not os.path.isfile(file_path):
        print(f"[web-patch] file not found: {file_path}", file=sys.stderr)
        return False

    with open(file_path, "r", encoding="utf-8", newline="") as f:
        content = f.read()

    content, mod1 = patch_appearance(content)
    content, mod2 = patch_voice_input(content)
    content, mod3 = patch_onboarding_layout(content)
    content, mod4 = patch_mcp_plugins_fallback(content)
    content, mod5 = patch_voice_mode_worklet(content)
    content, mod6 = patch_remote_projects_startup(content)
    content, mod7 = patch_agent_stream_resync(content)
    content, mod8 = patch_composer_plus_button(content)
    content, mod9 = patch_default_project_dir(content)
    content, mod10 = patch_mobile_project_settings(content)
    content, mod11 = patch_remote_avatar_spacer(content)
    content, mod12 = patch_google_accounts_hooks(content)
    content, mod13 = patch_desktop_portrait_ux(content)
    content, mod14 = patch_customizations_store_bridge(content)
    content, mod15 = patch_external_file_open(content)
    content, mod16 = patch_terminal_not_found(content)
    content, mod17 = patch_hybrid_models(content)
    content, mod18 = patch_hybrid_orchestrator(content)
    content, mod19 = patch_side_question_insert(content)
    content, mod20 = patch_desktop_swipe(content)
    content, mod21 = patch_settings_menu_swipe(content)
    content, mod22 = patch_terminal_mobile(content)
    content, mod23 = patch_context_quota_indicator(content)
    content, mod24 = patch_agent_notifications(content)

    failed = verify_patched_content(content)
    if failed:
        print(
            f"[web-patch] FATAL: verification failed for {len(failed)} check(s): {', '.join(failed)}",
            file=sys.stderr,
        )
        return False

    if any((mod1, mod2, mod3, mod4, mod5, mod6, mod7, mod8, mod9, mod10, mod11, mod12, mod13, mod14, mod15, mod16, mod17, mod18, mod19, mod20, mod21, mod22, mod23, mod24)):
        with open(file_path, "w", encoding="utf-8", newline="") as f:
            f.write(content)

    return True


if __name__ == "__main__":
    path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "main.js")
    if not patch_main(path):
        sys.exit(1)
