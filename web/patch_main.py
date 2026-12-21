#!/usr/bin/env python3
"""
web/patch_main.py - Dynamic patcher for web/main.js (supports v2.41.1, v2.40.0, v2.39.0, v2.38.0, v2.37.0, v2.36.0, v2.35.0, v2.34.0, and v2.33.0).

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

    # v2.42.0+ i18n Appearance theme customizer (id:"theme", react=H, row=wqd)
    v242_hook_target = 'P=g!==3;var Q=g!==2,R=chrome.i18n.getMessage("8886642965462916654"),'
    v242_theme_target = (
        'a(mj.THEME_MODE)&&H.createElement("div",{ref:b},H.createElement(fqd,'
        '{label:S,value:g,options:f,resolveOptionToDescription:f6e,resolveOptionToIconName:g6e,onSelect:m}))'
    )
    if v242_hook_target in content and v242_theme_target in content:
        injected_hook = (
            "var [isDesktop,setIsDesktop]=(0,H.useState)(()=>{"
            "try{if(window.Android&&typeof window.Android.isDesktopMode==='function')return window.Android.isDesktopMode();"
            "var s=localStorage.getItem('ag_desktop_mode');return s===null?!1:s==='true'}catch(_){return !1}});"
            "var onDesktopToggle=(0,H.useCallback)(v=>{"
            "setIsDesktop(v);try{localStorage.setItem('ag_desktop_mode',String(v));"
            "if(window.Android&&typeof window.Android.setDesktopMode==='function')window.Android.setDesktopMode(window.__AG_NATIVE_BRIDGE_TOKEN__||'',v)}catch(_){}},[]);"
            + v242_hook_target
        )
        injected_theme = (
            v242_theme_target
            + ',H.createElement("div",{id:"appearance-desktop-mode",className:"w-full"},'
            + 'H.createElement(wqd,{label:"Desktop Mode",description:"Use desktop viewport and user agent for the workspace",checked:isDesktop,onCheckedChange:onDesktopToggle}))'
        )
        content = content.replace(v242_hook_target, injected_hook, 1).replace(v242_theme_target, injected_theme, 1)
        print("[web-patch] Successfully patched Desktop Mode into Appearance (v2.42.0 react=H, row=wqd)")
        return content, True

    # v2.41.1+ i18n Appearance theme customizer (id:"theme", chrome.i18n.getMessage("1345573038734947887"))
    v241_hook_target = 'N=g!==3;var Q=g!==2,R=chrome.i18n.getMessage("8886642965462916654"),'
    v241_theme_target = (
        'a(jj.THEME_MODE)&&H.createElement("div",{ref:b},H.createElement(EBc,\n'
        '{label:S,value:g,options:f,resolveOptionToDescription:TPe,resolveOptionToIconName:UPe,onSelect:m}))'
    )
    if v241_hook_target in content and v241_theme_target in content:
        injected_hook = (
            "var [isDesktop,setIsDesktop]=(0,H.useState)(()=>{"
            "try{if(window.Android&&typeof window.Android.isDesktopMode==='function')return window.Android.isDesktopMode();"
            "var s=localStorage.getItem('ag_desktop_mode');return s===null?!1:s==='true'}catch(_){return !1}});"
            "var onDesktopToggle=(0,H.useCallback)(v=>{"
            "setIsDesktop(v);try{localStorage.setItem('ag_desktop_mode',String(v));"
            "if(window.Android&&typeof window.Android.setDesktopMode==='function')window.Android.setDesktopMode(window.__AG_NATIVE_BRIDGE_TOKEN__||'',v)}catch(_){}},[]);"
            + v241_hook_target
        )
        injected_theme = (
            v241_theme_target
            + ',H.createElement("div",{id:"appearance-desktop-mode",className:"w-full"},'
            + 'H.createElement(aCc,{label:"Desktop Mode",description:"Use desktop viewport and user agent for the workspace",checked:isDesktop,onCheckedChange:onDesktopToggle}))'
        )
        content = content.replace(v241_hook_target, injected_hook, 1).replace(v241_theme_target, injected_theme, 1)
        print("[web-patch] Successfully patched Desktop Mode into Appearance (v2.41.1 react=H, row=aCc)")
        return content, True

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
                f'({key_id}==="enable-audio-transcription"||{key_id}==="enable-remote-ai"||{key_id}==="enable-github-decorator"||{key_id}==="enable-voice-relay"||{key_id}==="enable-i18n")),'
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
                    '(b==="enable-audio-transcription"||b==="enable-remote-ai"||b==="enable-github-decorator"||b==="enable-voice-relay"||b==="enable-i18n")),'
                    'a.experimentEnabledProviders.set(b,c))'
                )
                content = content[:exp_ws + m_exp.start()] + repl + content[exp_ws + m_exp.end():]
                modified = True

    mic_anc = content.find('Error checking microphone availability:')
    if mic_anc != -1:
        mic_ws = max(0, mic_anc - 260)
        mic_we = min(len(content), mic_anc + 260)
        mic_win = content[mic_ws:mic_we]
        mic_v241_re = re.compile(
            r'(var ([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.length===0\|\|\3\.some\(([A-Za-z0-9_$]+)=>\4\.kind==="audioinput"\);\s*[A-Za-z0-9_$]+\.set\(d,\2\);)g\(\2\)(.*?\[d,a,b\]\);)return a&&c&&\(d===void 0\|\|f\)\};',
            re.DOTALL,
        )
        mic_v239_re = re.compile(
            r'(var ([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.length===0\|\|\3\.some\(([A-Za-z0-9_$]+)=>\4\.kind==="audioinput"\);)b\(\2\)(.*?\[c,g,d\]\);)return c&&f&&\(!g\|\|a\)\};',
            re.DOTALL,
        )
        m_mic_241 = mic_v241_re.search(mic_win)
        if m_mic_241:
            mic_decl, p_var, _r_var, _t_var, mic_mid = m_mic_241.groups()
            repl = (
                f'{mic_decl}g({p_var}||!!window.__agVoiceBridge?.hasMicrophone?.()){mic_mid}'
                'return a&&((c&&(d===void 0||f))||!!window.__agVoiceBridge?.hasMicrophone?.())};'
            )
            content = content[:mic_ws + m_mic_241.start()] + repl + content[mic_ws + m_mic_241.end():]
            modified = True
        else:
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
            r'sendAudioChunk:async\s+([A-Za-z0-9_$]+)=>\s*\2\(async\s+([A-Za-z0-9_$]+)=>\s*\5\.sendAudioChunk\(\4\)\),\s*'
            r'endAudioSession:async\s+([A-Za-z0-9_$]+)=>\s*\2\(async\s+([A-Za-z0-9_$]+)=>\s*\7\.endAudioSession\(\6\)\),',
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
        r'getAvailableCascadePlugins:async\s+([A-Za-z0-9_$]+)=>\s*([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)=>\3\.getAvailableCascadePlugins\(([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+),\1\)\)\),\s*'
        r'getBuildWithGooglePlugins:async\(\)=>\s*\2\(([A-Za-z0-9_$]+)=>\6\.getBuildWithGooglePlugins\(\4\(([A-Za-z0-9_$]+),\s*\{\}\)\)\),\s*'
        r'downloadBuildWithGooglePlugin:async\s+([A-Za-z0-9_$]+)=>\s*\2\(async\s+([A-Za-z0-9_$]+)=>\s*\{var\s+([A-Za-z0-9_$]+)=\4\(([A-Za-z0-9_$]+)\);\s*\10\.pluginId=\8\.uid;return\s+\9\.downloadBuildWithGooglePlugin\(\10\)\}\),\s*'
        r'deletePlugin:async\s+([A-Za-z0-9_$]+)=>\s*\2\(async\s+([A-Za-z0-9_$]+)=>\s*\{var\s+([A-Za-z0-9_$]+)=\4\(([A-Za-z0-9_$]+)\);\s*\14\.pluginId=\12\.pluginId;return\s+\13\.deletePlugin\(\14\)\}\)'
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
                f'({b_var}==="enable-audio-transcription"||{b_var}==="enable-remote-ai"||{b_var}==="enable-github-decorator"||{b_var}==="enable-voice-relay"||{b_var}==="enable-i18n")}}'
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
                f'for(var _f of["enable-audio-transcription","enable-remote-ai","enable-github-decorator","enable-voice-relay","enable-i18n"])'
                f'!{b_var}[_f]&&!_k.includes(_f)&&_k.push(_f);return _k}}'
            )
            content = content[:af_start + m_af.start()] + repl + content[af_start + m_af.end():]
            modified = True

    mr_anchor = content.find('flagOverrideSync.retry()')
    if mr_anchor != -1:
        mr_start = max(0, mr_anchor - 300)
        mr_end = min(len(content), mr_anchor + 220)
        mr_win = content[mr_start:mr_end]
        mendel_retry_v242_re = re.compile(
            r'(async function ([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\)\{[^}]{0,280}?if\(!\(([A-Za-z0-9_$]+)===void 0\|\|[A-Za-z0-9_$]+<\3\.appliedFetchSeq\)\)\{\3\.appliedFetchSeq=[A-Za-z0-9_$]+;var [A-Za-z0-9_$]+=\3\.loaded,[A-Za-z0-9_$]+=\!\(\3\.isFlagsPending\?\.\(\)\?\?!1\);\3\.loaded=[A-Za-z0-9_$]+;\3\.flagOverrideSync\.retry\(\);[A-Za-z0-9_$]+===[A-Za-z0-9_$]+&&[A-Za-z0-9_$]+\(\3\.experiments,\4\)\|\|\3\.stateProvider\.setState\(\4\))(\}(?:\}(?:finally\{[A-Za-z0-9_$]+\(\)\})?\})?)'
        )
        mendel_retry_v240_re = re.compile(
            r'(async function ([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\)\{[^}]{0,260}?if\(!\(([A-Za-z0-9_$]+)===void 0\|\|[A-Za-z0-9_$]+<\3\.appliedFetchSeq\)\)\{\3\.appliedFetchSeq=[A-Za-z0-9_$]+;var [A-Za-z0-9_$]+=\3\.loaded;\3\.loaded=!0;\3\.flagOverrideSync\.retry\(\);[A-Za-z0-9_$]+===!0&&[A-Za-z0-9_$]+\(\3\.experiments,\4\)\|\|\3\.stateProvider\.setState\(\4\))(\}(?:\}(?:finally\{[A-Za-z0-9_$]+\(\)\})?\})?)'
        )
        mendel_retry_re = re.compile(
            r'(async function ([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)\)\{[^}]{0,260}?if\(([A-Za-z0-9_$]+)!==void 0\)\{var [A-Za-z0-9_$]+=\3\.loaded;\3\.loaded=!0;\3\.flagOverrideSync\.retry\(\);[A-Za-z0-9_$]+&&[A-Za-z0-9_$]+\(\3\.experiments,\4\)\|\|\3\.stateProvider\.setState\(\4\))(\}(?:\}(?:finally\{[A-Za-z0-9_$]+\(\)\})?\})?)'
        )
        m_mr = mendel_retry_v242_re.search(mr_win) or mendel_retry_v240_re.search(mr_win) or mendel_retry_re.search(mr_win)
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
            r'(function [A-Za-z0-9_$]+\(([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+),([A-Za-z0-9_$]+)(?:,[A-Za-z0-9_$]+)*\)\{)'
            r'([A-Za-z0-9_$]+\(\{abort:\3,(?:maxRetryTimeoutMs:[A-Za-z0-9_$]+,)?createStream:[A-Za-z0-9_$]+=>\2\.lsClient\.projectUpdatesStream\(\{backend:\4\},\{signal:[A-Za-z0-9_$]+\}\),onMessage:[A-Za-z0-9_$]+=>\{[A-Za-z0-9_$]+\.update\.case==="projectList"\?\(\6\([A-Za-z0-9_$]+\.update\.value\.projectIds\),([A-Za-z0-9_$]+)\(\2\)\):[A-Za-z0-9_$]+\.update\.case==="projectUpdatedId"&&\7&&\7\([A-Za-z0-9_$]+\.update\.value\)\},onError:[A-Za-z0-9_$]+=>\{console\.warn\(`\[ProjectUpdates\] \$\{\5\} stream error:`,[A-Za-z0-9_$]+\)(?:;return [A-Za-z0-9_$]+\?\.\([A-Za-z0-9_$]+\))?\},onDisconnect:\(\)=>\{console\.warn\(`\[ProjectUpdates\] \$\{\5\} disconnected`\)\}\}\))(\})'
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

    anchor = content.find('"chat-composer-attach"')
    if anchor == -1:
        anchor = content.find('"aria-label":"Add context"')
    if anchor == -1:
        print("[web-patch] WARNING: Add context button anchor not found in main.js", file=sys.stderr)
        return content, False

    win_start = max(0, anchor - 300)
    win_end = min(len(content), anchor + 650)
    win = content[win_start:win_end]

    plus_re = re.compile(
        r'((?:"aria-label":"Add context"|"chat-composer-attach").*?[A-Za-z0-9_$]+\.createElement\([A-Za-z0-9_$]+,\{side:[^,]+,align:[^,]+,)(finalFocus:[A-Za-z0-9_$]+\?[A-Za-z0-9_$]+:void 0)(,className:)',
        re.DOTALL,
    )
    m = plus_re.search(win)
    if not m:
        print("[web-patch] WARNING: Composer '+' finalFocus pattern did not match in main.js", file=sys.stderr)
        return content, False

    new_win = win[:m.start()] + f'{m.group(1)}/*__agComposerPlusPatch*/finalFocus:!1{m.group(3)}' + win[m.end():]
    # Also ensure explicit button type so Android WebView never misinterprets button activation
    if '"aria-label":"Add context"' in new_win and 'type:"button","aria-label":"Add context"' not in new_win and '"type":"button","aria-label":"Add context"' not in new_win:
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
    xec_is_v242 = False
    xec_ws = 0
    xec_we = len(content)
    xec_hdr_re_v242 = re.compile(
        r'(function [A-Za-z0-9_$]+\(\{isOpen:a=!0\}=\{\}\)\{var b=[A-Za-z0-9_$]+\(\),c=([A-Za-z0-9_$]+)\(\),d=([A-Za-z0-9_$]+)\(\),f=d\.settings\.isScreenVisible\("Provide Feedback"\);d=d\.get\("settings"\)\?\.navHeading;var \{sharedNavItems:g,globalScreens:h,workspaces:k,showWorkspacesSection:l\}=[A-Za-z0-9_$]+\(\),m=g\.filter\(([A-Za-z0-9_$]+)=>\4!=="Account"\),n=[A-Za-z0-9_$]+\(h\),p=\[\.\.\.m,\.\.\.h,\.\.\.\(f\?\["Provide Feedback"\]:\[\]\)\],q=[A-Za-z0-9_$]+\(!0\),r=Fl\(([A-Za-z0-9_$]+)\),t=Fl\(([A-Za-z0-9_$]+)\),\[u,v\]=\(0,([A-Za-z0-9_$]+)\.useState\)\(void 0\);p=p\.includes\(r\)\|\|g\.includes\(r\);t===void 0&&u!==void 0\?v\(void 0\):t!==void 0&&t!==u&&p&&\(v\(t\),q\.path\[0\]!==r&&q\.replace\(\[r\]\)\);)'
        r'r=q\.path\.length;p=\s*r===0;var x=q\.path\[0\]\?\?q\.exiting\[0\],y=x\?\.startsWith\("workspace:"\),\{navigateToScreen:A\}=[A-Za-z0-9_$]+\(\),C=\(\)=>\{t!==void 0&&c\(([A-Za-z0-9_$]+)\(void 0\)\);q\.pop\(\)\}([,;])'
    )
    xec_hdr_re = re.compile(
        r'(var [A-Za-z0-9_$]+=\(\)=>\{var a=[A-Za-z0-9_$]+\(\),b=([A-Za-z0-9_$]+)\(\),c=([A-Za-z0-9_$]+)\(\)\.settings\.isScreenVisible\("Provide Feedback"\),\{sharedNavItems:d,globalScreens:f,workspaces:g,showWorkspacesSection:h\}=([A-Za-z0-9_$]+)\(\);'
        r'c=\[\.\.\.d\.filter\(([A-Za-z0-9_$]+)=>\5!=="Account"\),\.\.\.f,\.\.\.\(c\?\["Provide Feedback"\]:\[\]\)\];'
        r'var k=([A-Za-z0-9_$]+)\(!0\),l=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),m=[A-Za-z0-9_$]+\(([A-Za-z0-9_$]+)\),\[n,p\]=\(0,([A-Za-z0-9_$]+)\.useState\)\(void 0\),q=c\.includes\(l\)\|\|d\.includes\(l\);'
        r'm===void 0&&n!==void 0\?p\(void 0\):m!==void 0&&m!==n&&q&&\(p\(m\),k\.path\[0\]!==l&&k\.replace\(\[l\]\)\);)'
        r'l=k\.path\.length;q=l===0;var r=k\.path\[0\]\?\?k\.exiting\[0\],t=r\?\.startsWith\("workspace:"\),(?:\{navigateToScreen:u\}=\s*[A-Za-z0-9_$]+\(\),)?\s*v=\s*\(\)=>\{m!==void 0&&b\(([A-Za-z0-9_$]+)\(void 0\)\);k\.pop\(\)\}([,;])'
    )
    xec_ws_re_v242 = re.compile(
        r'l&&([A-Za-z0-9_$]+)\.createElement\(\1\.Fragment,null,\1\.createElement\(([A-Za-z0-9_$]+),\{text:(?:"Workspaces"|[A-Za-z0-9_$]+)\}\)'
    )
    xec_ws_re = re.compile(
        r'h&&([A-Za-z0-9_$]+)\.createElement\(\1\.Fragment,null,\1\.createElement\(([A-Za-z0-9_$]+),\{text:(?:"Workspaces"|[A-Za-z0-9_$]+)\}\)'
    )
    if xec_anchor != -1:
        xec_ws = max(0, xec_anchor - 200)
        xec_we = min(len(content), xec_anchor + 2400)
        xec_win = content[xec_ws:xec_we]
        m_xec_hdr = xec_hdr_re_v242.search(xec_win)
        if m_xec_hdr:
            xec_is_v242 = True
            m_xec_ws = xec_ws_re_v242.search(xec_win)
        else:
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
        if xec_is_v242:
            xec_p1, _el_fn, lk_fn, _filter_arg, _xd_sel, _be_sel, react_id, og_fn, v_sep = m_xec_hdr.groups()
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
                f'var _agIsProjScreen=r==="Project General"||r==="Project Folders"||r==="Project Agent";'
                f'(0,{react_id}.useEffect)(function(){{if(_agPid&&_agIsProjScreen){{var _pk="project:"+_agPid;if(q.path[0]!==_pk)q.replace([_pk])}}}},[_agPid,_agIsProjScreen]);'
            )
            v_new = (
                f'r=q.path.length;p=r===0;var x=q.path[0]??q.exiting[0],y=x?.startsWith("workspace:"),{{navigateToScreen:A}}=A1(),'
                f'C=()=>{{t!==void 0&&c({og_fn}(void 0));if(x&&x.startsWith("project:"))c({mg_fn}("General"));q.pop()}}{v_sep}'
            )
            proj_section = (
                f'!_agHideProjs&&_agProjs.length>0&&{react_id}.createElement({react_id}.Fragment,null,'
                f'{react_id}.createElement({vec_fn},{{text:"Projects"}}),'
                f'_agVisProjs.map(function(px){{var pid=px.id,pname=px.name;'
                f'return {react_id}.createElement({uec_fn},{{key:pid,text:"project-"+pid,label:pname,'
                f'onClick:function(){{c({gbb_fn}(pid));c({pg_fn}({{projectId:pid}}));q.push("project:"+pid)}}}})}}),'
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
        else:
            xec_p1, _b_fn, lk_fn, _pec_fn, _filter_arg, _tfb_fn, _qg_sel, _vg_sel, react_id, og_fn, v_sep = m_xec_hdr.groups()
            _r2, vec_fn = m_xec_ws.groups()
            mg_fn, _lg_obj, pg_fn, gbb_fn, sg_sel, tg_sel = sg_m.groups()
            _m_var, po_fn, el_fn = po_m.groups()
            uec_fn = uec_m.group(1)
            bl_fn, ap_sel, _el2, ghc_fn = lhc_m.groups()
            ehc_fn = ehc_m.group(1)

            nav_mid = ""
            m_nav_mid = re.search(r'(\{navigateToScreen:u\}=\s*[A-Za-z0-9_$]+\(\),)', m_xec_hdr.group(0))
            if m_nav_mid:
                nav_mid = m_nav_mid.group(1)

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
                f'l=k.path.length;q=l===0;var r=k.path[0]??k.exiting[0],t=r?.startsWith("workspace:"),{nav_mid}'
                f'v=()=>{{m!==void 0&&b({og_fn}(void 0));if(r&&r.startsWith("project:"))b({mg_fn}("General"));k.pop()}}{v_sep}'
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

    us_target_v242 = "lastForceFetchTimestamp=A);let {userStatus:B}=n(await m(k?a.getUserStatus({forceRefresh:!0}):a.getUserStatus()));if(!(f()||x<t.minValidFetchSeq||x<t.latestAppliedSeq)){if(B){"
    us_target = "let {userStatus:q}=m(await l(k?a.getUserStatus({forceRefresh:!0}):a.getUserStatus()));if(!f()){if(q){"
    us_idx_v242 = content.find(us_target_v242)
    us_idx = content.find(us_target)
    if us_idx_v242 != -1:
        fn_win = content[max(0, us_idx_v242 - 750):us_idx_v242]
        fn_m = re.search(r'async function ([A-Za-z0-9_$]+)\(\{agentService:a,store:b,', fn_win)
        sync_fn = fn_m.group(1) if fn_m else "$1"
        reset_win = content[us_idx_v242:min(len(content), us_idx_v242 + 4500)]
        rst_m = re.search(
            r'a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\),a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\)(?:,a\(([A-Za-z0-9_$]+)\.util\.resetApiState\(\)\))?',
            reset_win,
        )
        reset_calls = "".join(f"b.dispatch({g}.util.resetApiState());" for g in rst_m.groups() if g) if rst_m else ""
        us_repl = (
            us_target_v242
            + "/*__agGoogleAccountsPatch*/"
            + "try{window.__agGoogleAccounts?.patchUserStatus?.(B)}catch(_){}"
            + f"var _agRefreshUs=()=>{{try{{return {sync_fn}({{agentService:a,store:b,geminiModelsOnly:c,onTelemetrySettingChanged:d,isDisposed:()=>!1,onStatusUnavailable:g,ifFetchFails:\"keepStatus\",forceRefresh:!0}})}}catch(_){{}}}};"
            + f"var _agHelpers={{resetCaches:()=>{{try{{{reset_calls}}}catch(_){{}}}}}};"
            + "window.__agUserStatusRefresh=()=>{try{_agHelpers.resetCaches();return _agRefreshUs()}catch(_){}};"
            + "try{window.__agGoogleAccounts?.onUserStatus?.(B,b,a,_agRefreshUs,_agHelpers)}catch(_){}"
        )
        content = content[:us_idx_v242] + us_repl + content[us_idx_v242 + len(us_target_v242):]
        modified = True
    elif us_idx != -1:
        fn_win = content[max(0, us_idx - 350):us_idx]
        fn_m = re.search(r'async function ([A-Za-z0-9_$]+)\(\{agentService:a,store:b,', fn_win)
        sync_fn = fn_m.group(1) if fn_m else "oBc"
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
            + "try{window.__agGoogleAccounts?.patchUserStatus?.(q)}catch(_){}"
            + f"var _agRefreshUs=()=>{{try{{return {sync_fn}({{agentService:a,store:b,geminiModelsOnly:c,onTelemetrySettingChanged:d,isDisposed:()=>!1,onStatusUnavailable:g,ifFetchFails:\"keepStatus\",forceRefresh:!0}})}}catch(_){{}}}};"
            + f"var _agHelpers={{resetCaches:()=>{{try{{{reset_calls}}}catch(_){{}}}}}};"
            + "window.__agUserStatusRefresh=()=>{try{_agHelpers.resetCaches();return _agRefreshUs()}catch(_){}};"
            + "try{window.__agGoogleAccounts?.onUserStatus?.(q,b,a,_agRefreshUs,_agHelpers)}catch(_){}"
        )
        content = content[:us_idx] + us_repl + content[us_idx + len(us_target):]
        modified = True

    # Hook Upd() cloudCodeService.retrieveUserQuotaSummary so refreshLiveQuota works immediately in v2.42.0+
    puc_target = 'function Upd(){var a=El(),b=Dl(),c=(0,H.useContext)(Iz),d=Fl(Al),f=Md()?.core.authService,'
    puc_repl = (
        'function Upd(){var a=El(),b=Dl(),c=(0,H.useContext)(Iz),d=Fl(Al),f=Md()?.core.authService,'
        '_agCc=Md()?.core.cloudCodeService;'
        '(0,H.useEffect)(()=>{if(_agCc&&typeof _agCc.retrieveUserQuotaSummary==="function")'
        'try{window.__agGoogleAccounts?.setQuotaFetcher?.(_agCc.retrieveUserQuotaSummary.bind(_agCc))}catch(_){}},[_agCc]);'
        'var '
    )
    if puc_target in content:
        content = content.replace(puc_target, puc_repl, 1)
        modified = True

    bmb_target = 'if(!a)return zD;try{let {response:h,overageInfo:k,fromBusinessAiCode:l}=g(await f(d===void 0?a(c):a(c,d)));return amb(h,k?.enabled,l)}'
    bmb_repl = (
        'if(!a)return zD;'
        'if(d===void 0)try{window.__agGoogleAccounts?.setQuotaFetcher?.(a)}catch(_){}'
        'try{let {response:h,overageInfo:k,fromBusinessAiCode:l}=g(await f(d===void 0?a(c):a(c,d)));'
        'if(d===void 0)try{window.__agGoogleAccounts?.onQuotaSummary?.(h)}catch(_){}'
        'return amb(h,k?.enabled,l)}'
    )
    ifb_target = 'if(!a)return OC;try{let {response:h,overageInfo:k}=g(await f(d===void 0?a(c):a(c,d)));return clb(h,k?.enabled)}'
    ifb_repl = (
        'if(!a)return OC;'
        'if(d===void 0)try{window.__agGoogleAccounts?.setQuotaFetcher?.(a)}catch(_){}'
        'try{let {response:h,overageInfo:k}=g(await f(d===void 0?a(c):a(c,d)));'
        'if(d===void 0)try{window.__agGoogleAccounts?.onQuotaSummary?.(h)}catch(_){}'
        'return clb(h,k?.enabled)}'
    )
    h9a_target = "let {response:g}=f(await d(a(c)));return{groups:g?.groups??[],description:g?.description,isInitialized:!0}"
    h9a_repl = "let {response:g}=f(await d(a(c)));try{window.__agGoogleAccounts?.onQuotaSummary?.(g)}catch(_){}return{groups:g?.groups??[],description:g?.description,isInitialized:!0}"
    if bmb_target in content:
        content = content.replace(bmb_target, bmb_repl, 1)
        modified = True
    elif ifb_target in content:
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

    # 1. Detect Cloud Remote (BACKEND_TYPE_REMOTE_AICODE = 2/3 or remote-agent) in i_d while keeping
    #    Local (1) and Paired Remote Desktop (BACKEND_TYPE_REMOTE_CONTROL = 4 / q !== void 0) enabled.
    mdd_top_target = (
        'function ice({placement:a,conversationId:b,fallbackConversationId:c,isSideQuestion:d=!1,canStartSideQuestion:f=!d,bestOfNConfig:g,footerExtra:h,orchestratorPickable:k=!0}){'
        'var l=XK(),{cascadeContext:m}=HJ(),n=m.state?.agentStateProvider,p=El(),q=y_(b,c),r=z_(b,c),'
        '{customModels:t,modelSorts:u,visibleModelConfigs:v}=Fl(ea=>MB(ea,r)),x=Fl(ffb),y=Fl(gfb),'
    )
    mdd_top_repl = (
        'function ice({placement:a,conversationId:b,fallbackConversationId:c,isSideQuestion:d=!1,canStartSideQuestion:f=!d,bestOfNConfig:g,footerExtra:h,orchestratorPickable:k=!0}){'
        '/*__agCloudRemoteByokFilterPatch*/'
        'var l=XK(),{cascadeContext:m}=HJ(),n=m.state?.agentStateProvider,p=El(),q=y_(b,c),r=z_(b,c),'
        '{customModels:t,modelSorts:u,visibleModelConfigs:v}=Fl(ea=>MB(ea,r)),x=Fl(ffb),y=Fl(gfb),'
        '_agIsByokOpt=fa=>!!(fa&&((typeof fa.modelId==="string"&&(fa.modelId.indexOf("agy-byok::")===0||fa.modelId==="gemini-pro-orchestrator-hybrid"))||fa.tagTitle==="Hybrid"||(typeof fa.value==="number"&&fa.value>=2500&&fa.value<=2650))),'
        '_agPms=Md()?.core.projectManagementService,'
        '_agSum=Fl(ea=>b===void 0?void 0:ea.cascadeSummaries?.summaries?.[b]),'
        '_agPid=_agSum?.projectId,'
        '_agPsp=_agPms&&_agPid?_agPms.getProjectStateProvider?.(_agPid)?.getState?.():void 0,'
        '_agBt=_agPsp?.project?.backendType,'
        '_agIsCloudRemote=q===void 0&&(r==="remote-agent"||_agBt===2||_agBt===3),'
    )
    mdd_seed_target = '(0,H.useEffect)(()=>{b===void 0||B||A||r===void 0&&y||!S||p(zfb({conversationId:b,model:S.value,customLabel:S.isCustom?S.label:void 0,...(r!==void 0&&{scope:r}),scopeResolved:!0}))},[b,B,A,y,S,p,r]);'
    mdd_seed_repl = (
        '(0,H.useEffect)(()=>{b===void 0||B||A||r===void 0&&y||!S||(_agIsCloudRemote&&_agIsByokOpt(S))||p(zfb({conversationId:b,model:S.value,customLabel:S.isCustom?S.label:void 0,...(r!==void 0&&{scope:r}),scopeResolved:!0}))},[b,B,A,y,S,p,r,_agIsCloudRemote]);'
        '(0,H.useEffect)(()=>{if(typeof window!=="undefined"&&S&&typeof S.modelId==="string"){window.__agActiveModelId=S.modelId;if(b)(window.__agConvModelIds=window.__agConvModelIds||{})[b]=S.modelId}},[b,S]);'
        '(0,H.useEffect)(()=>{if(_agIsCloudRemote&&!L&&!A&&!(r===void 0&&y)&&S&&_agIsByokOpt(S)&&(b!==void 0||r==="remote-agent")){var _gf=(v||[]).find(fa=>fa&&!fa.disabled&&!_agIsByokOpt(fa)&&!n_(fa)&&fa.value!==J.Model.UNSPECIFIED);_gf&&p(xfb({conversationId:b,...(c!==void 0&&{fallbackConversationId:c}),model:_gf.value,...(r!==void 0&&{scope:r}),scopeResolved:!0}))}},[_agIsCloudRemote,L,A,y,S,v,b,c,r,p]);'
    )
    mdd_w_target = (
        'V=(0,H.useCallback)((ea,pa)=>{if(!L){l(bh.MODEL_CHANGED,"model_selector_button",{extra:{name:ea.label,...(pa&&{context_window:pa})}});'
        'var wa=ea.isCustom?ea:gce(v,t,ea.label);if(wa){ea=n?.getState();let ua=ea?.trajectorySlice;p(xfb({conversationId:b,...(c!==void 0&&{fallbackConversationId:c}),model:wa.value,customLabel:wa.isCustom?wa.label:void 0,contextWindow:pa,pick:{atStep:ua?.totalStepsLength||\n'
        'ua?.stepsInSlice.length||0,queuedMessageIds:RDd(ea)},...(r!==void 0&&{scope:r}),scopeResolved:!0}));Z(wa)}else console.error(`[Model Select] Invalid model label: ${ea.label}`);'
    )
    mdd_w_repl = (
        'V=(0,H.useCallback)((ea,pa)=>{if(!L&&!(_agIsCloudRemote&&_agIsByokOpt(ea))){l(bh.MODEL_CHANGED,"model_selector_button",{extra:{name:ea.label,...(pa&&{context_window:pa})}});'
        'var wa=ea.isCustom?ea:gce(v,t,ea.label);if(wa&&!(_agIsCloudRemote&&_agIsByokOpt(wa))){ea=n?.getState();let ua=ea?.trajectorySlice;p(xfb({conversationId:b,...(c!==void 0&&{fallbackConversationId:c}),model:wa.value,customLabel:wa.isCustom?wa.label:void 0,contextWindow:pa,pick:{atStep:ua?.totalStepsLength||\n'
        'ua?.stepsInSlice.length||0,queuedMessageIds:RDd(ea)},...(r!==void 0&&{scope:r}),scopeResolved:!0}));Z(wa)}else if(!wa)console.error(`[Model Select] Invalid model label: ${ea.label}`);'
    )
    mdd_idd_target = 'H.createElement(ece,{placement:a,selectedModel:k,setSelectedModel:V,'
    mdd_idd_repl = 'H.createElement(ece,{placement:a,selectedModel:k,setSelectedModel:V,isCloudRemote:_agIsCloudRemote,'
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
            f"[web-patch] WARNING: i_d Cloud Remote BYOK filter patterns did not match "
            f"(top={mdd_top_target in content}, seed={mdd_seed_target in content}, "
            f"w={mdd_w_target in content}, idd={mdd_idd_target in content})",
            file=sys.stderr,
        )

    # 2. Model Picker dropdown (XZd): separate Google Account and Custom API Key sections,
    #    disabling BYOK rows with clear "Local / Desktop only" badge on Cloud Remote,
    #    while preserving the v2.41.0 manual plan/quota refresh button (OZd).
    cmd_target = (
        'var Xbe=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l,emptyMessage:m}=p2(),'
        'n=k?.isBestOfNEnabled??!1,p=a!==void 0&&!n,{available:q,locked:r}=H.useMemo(()=>p?Ube(b):{available:b,locked:[]},[p,b]);'
        'if(l)return H.createElement(vbe,{refreshModels:c});var t=b.some(y=>y.options.length>0),u=chrome.i18n.getMessage("8895648895441360863"),v=chrome.i18n.getMessage("8494656798977736743"),x=chrome.i18n.getMessage("5939862093425408963");\n'
        'a=H.createElement(H.Fragment,null,H.createElement("div",{"data-testid":"model-selector-header",className:"flex items-center justify-between gap-2 text-sm px-2 pb-1 text-muted-foreground font-medium"},H.createElement("span",null,n?u:v),t&&H.createElement(Obe,{deferMenuFocus:!0})),'
        't?q.map(y=>y.options.length>0&&H.createElement(Tbe,{key:y.groupName,group:y})):'
        'H.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},H.createElement("span",{className:"text-sm opacity-50 text-center"},\nm??x),H.createElement(ube,{refreshModels:c})),'
    )
    cmd_repl = (
        'var Xbe=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l,emptyMessage:m,isCloudRemote:_agCloud}=p2(),'
        'n=k?.isBestOfNEnabled??!1,p=a!==void 0&&!n,{available:q,locked:r}=H.useMemo(()=>p?Ube(b):{available:b,locked:[]},[p,b]);'
        'if(l)return H.createElement(vbe,{refreshModels:c});'
        '/*__agHybridModelsPatch*/'
        'var _agRemote=!!window.__APP_CONFIG__?.isRemoteControl;'
        'var _agByokOnly=!_agRemote&&typeof window!=="undefined"&&typeof window.__agIsByokOnlyMode==="function"&&window.__agIsByokOnlyMode()===!0;'
        'var _isLocalHf=o=>!!(o&&((typeof o.modelId==="string"&&(o.modelId.indexOf("agy-byok::local-huggingface::")===0||/^(?:models\\/)?local-huggingface::/.test(o.modelId)))||(typeof o.label==="string"&&/^(?:models\\/)?local-huggingface::/.test(o.label))||(_agByokOnly&&typeof window.__agIsLocalHfModel==="function"&&window.__agIsLocalHfModel(o.label,o.modelId))));'
        'var _isByok=o=>!!(o&&((typeof o.modelId==="string"&&(o.modelId.indexOf("agy-byok::")===0||/^(?:models\\/)?prof_[A-Za-z0-9_-]+::/.test(o.modelId)||o.modelId==="byok-setup-required"))||(typeof o.label==="string"&&(/^(?:models\\/)?prof_[A-Za-z0-9_-]+::/.test(o.label)||o.label==="byok-setup-required"))||'
        + _byok_value_range_js("o")
        + '||_agByokOnly));'
        'var _gGroups=[],_byokOpts=[],_localHfOpts=[];'
        'q.forEach(w=>{var _go=[];(w.options||[]).forEach(o=>{if(_isLocalHf(o)){_localHfOpts.push(_agCloud?{...o,disabled:!0,tagTitle:"Local / Desktop only",tagDescription:"Local HF models run offline on Android and are unavailable on Cloud Remote."}:o)}else if(_isByok(o)){_byokOpts.push(_agCloud?{...o,disabled:!0,tagTitle:"Local / Desktop only",tagDescription:"Custom API Key (BYOK) models run locally on Android or via Paired Remote Desktop and are unavailable on Cloud Remote."}:o)}else{_go.push(o)}});if(_go.length>0)_gGroups.push({...w,options:_go})});'
        'var _agCanRemoteByok=_agRemote&&!_agCloud&&typeof window.__agRemoteDesktop?.openByokSettings==="function";'
        'var t=_gGroups.length>0||_byokOpts.length>0||_localHfOpts.length>0,u=chrome.i18n.getMessage("8895648895441360863"),v=chrome.i18n.getMessage("8494656798977736743"),x=chrome.i18n.getMessage("5939862093425408963");\n'
        'a=H.createElement(H.Fragment,null,'
        'H.createElement("div",{"data-testid":"model-selector-header",className:"flex items-center justify-between gap-2 text-sm px-2 pb-1 text-muted-foreground font-medium"},H.createElement("span",null,n?u:((_gGroups.length>0&&(_byokOpts.length>0||_localHfOpts.length>0))?"Google Account":v)),t&&H.createElement(Obe,{deferMenuFocus:!0})),'
        't?(_gGroups.length>0?_gGroups.map(y=>H.createElement(Tbe,{key:y.groupName,group:y})):null):'
        'H.createElement("div",{"data-testid":"model-selector-empty",className:"flex flex-col items-center gap-3 px-2 py-4"},H.createElement("span",{className:"text-sm opacity-50 text-center"},\nm??x),H.createElement(ube,{refreshModels:c})),'
        '!n&&_localHfOpts.length>0&&H.createElement(H.Fragment,null,'
        '_gGroups.length>0&&H.createElement(oM,{className:"shrink-0 !mx-0"}),'
        'H.createElement("div",{"data-testid":"local-hf-section-header",className:"flex items-center justify-between gap-2 px-2 pt-1 pb-0.5 text-xs font-medium text-muted-foreground"},'
        'H.createElement("span",{className:"inline-flex items-center gap-1.5 min-w-0"},"Local HF",_agCloud&&H.createElement("span",{"data-testid":"local-hf-cloud-disabled-badge",className:"text-[10px] font-medium px-1.5 py-0.5 rounded-full bg-secondary text-muted-foreground"},"Local / Desktop only")),'
        'H.createElement("button",{type:"button","data-testid":"local-hf-manage-btn",className:"text-xs text-primary hover:underline cursor-pointer bg-transparent border-0 p-0 shrink-0",onClick:ev=>{ev.stopPropagation();window.__agOpenAiModelsModal?.(null,"local")}},"Manage")),'
        'H.createElement(Tbe,{key:"agy-local-hf-section",group:{groupName:"Local HF",options:_localHfOpts}})),'
        '!n&&(_byokOpts.length>0||window.__agAiModels||_agCanRemoteByok)&&H.createElement(H.Fragment,null,'
        '(_gGroups.length>0||_localHfOpts.length>0)&&H.createElement(oM,{className:"shrink-0 !mx-0"}),'
        'H.createElement("div",{"data-testid":"byok-section-header",className:"flex items-center justify-between gap-2 px-2 pt-1 pb-0.5 text-xs font-medium text-muted-foreground"},'
        'H.createElement("span",{className:"inline-flex items-center gap-1.5 min-w-0"},"Custom API Key",_agCloud&&H.createElement("span",{"data-testid":"byok-cloud-disabled-badge",className:"text-[10px] font-medium px-1.5 py-0.5 rounded-full bg-secondary text-muted-foreground"},"Local / Desktop only")),'
        'H.createElement("button",{type:"button","data-testid":_agRemote?"byok-remote-manage-btn":"byok-local-manage-btn",className:"text-xs text-primary hover:underline cursor-pointer bg-transparent border-0 p-0 shrink-0",onClick:ev=>{ev.stopPropagation();(_agRemote?window.__agRemoteDesktop?.openByokSettings:window.__agOpenAiModelsModal)?.()}},_agRemote?"Android Keys":"Manage")),'
        '_byokOpts.length>0?H.createElement(Tbe,{key:"agy-byok-section",group:{groupName:"Custom API Key",options:_byokOpts}}):'
        '(_agCloud?H.createElement("div",{"data-testid":"byok-cloud-disabled-note",className:"px-2 py-1.5 text-xs text-muted-foreground opacity-75"},"Local / Desktop only \u2014 unavailable on Cloud Remote"):'
        '(_agRemote?H.createElement(kM,{"data-testid":"byok-remote-enable-row",onClick:()=>{window.__agRemoteDesktop?.openByokSettings?.()}},H.createElement("span",{className:"text-xs text-muted-foreground"},"+ Use Android API Keys on Desktop...")):'
        'H.createElement(kM,{onClick:()=>{window.__agOpenAiModelsModal?.()}},H.createElement("span",{className:"text-xs text-muted-foreground"},"+ Configure API Key models..."))))),'
    )
    if cmd_target in content:
        content = content.replace(cmd_target, cmd_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: cmd pattern did not match in main.js", file=sys.stderr)

    locked_target = 'function Ube(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||n_(d)?!0:(b.push(d),!1))})),locked:b}}'
    locked_repl = ('function Ube(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||n_(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("d")
        + '?!0:(b.push(d),!1))})),locked:b}}')
    if locked_target in content:
        content = content.replace(locked_target, locked_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: UZd locked pattern did not match in main.js", file=sys.stderr)

    # 3. Model picker row label (SZd): readable 2-line clamp, format BYOK display names & strip internal prefix,
    #    full text kept in title. Replaces the single-line ellipsis clipping.
    row_label_target = (
        'H.createElement("span",{"data-testid":"model-selector-row-label-text",className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] text-sm text-left"},\nba)'
    )
    row_label_repl = (
        'H.createElement("span",{"data-testid":"model-selector-row-label-text",className:"min-w-0 flex-1 text-sm text-left",title:ba,style:{display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2",overflow:"hidden",overflowWrap:"anywhere"}},_agFmtModel(ba,a))'
    )
    if row_label_target in content:
        content = content.replace(row_label_target, row_label_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: SZd row label pattern did not match in main.js", file=sys.stderr)

    # 4. Central BYOK display-label formatter (_agFmtModel) wired into xGc, cV, fV, tZd, SZd effortGroup, and MZd/DZd
    #    so BYOK-only gateway models never display raw prof_<id>:: / local-huggingface:: / raw IDs.
    xgc_target = (
        'uYc=(a,b)=>{var c=c_.get(b);if(c)return c=(b=e_(c,a))?c.groupsByKey.get(b.groupKey):void 0,b&&c&&c.byEffort.size>=2?{name:c.displayName,effort:b.effort}:{name:a.label};b=(c=g_(a,b))?b_(a):void 0;return c&&b?{name:c.base,effort:b.effort}:{name:a.label}};\n'
        'function vYc(a,b){b=(a=(b=c_.get(b))?e_(b,a):void 0)?b?.groupsByKey.get(a.groupKey):void 0;return a&&b?{name:b.displayName,effort:a.effort}:void 0}function i_(a,b){if(!a.isCustom)return(b=c_.get(b))?e_(b,a)?.groupKey??(a.modelId?b.disabledFamiliesByModelId.get(a.modelId)?.groupKey:void 0):b_(a)?.base}function j_(a,b){var c=c_.get(b);return c?vYc(a,b)?.name??(a.modelId&&!a.isCustom?c.disabledFamiliesByModelId.get(a.modelId)?.displayName:void 0)??a.label:b_(a)?.base??a.label}'
    )
    xgc_repl = (
        '_agFmtModel=(s,o)=>{var r=s==null?"":String(s);if(!r)return r;try{if(typeof window!=="undefined"&&typeof window.__agFormatModelLabel==="function"){var w=window.__agFormatModelLabel(r,o&&typeof o==="object"?o.modelId:o);if(typeof w==="string"&&w)return w}}catch(_){}if(r==="byok-setup-required")return"Configure API Key (BYOK)";if(r==="gemini-pro-orchestrator-hybrid")return"Hybrid Orchestrator";return r.replace(/^prof_[A-Za-z0-9_-]+::/,"").replace(/^(?:agy-byok::)?(?:prof_[A-Za-z0-9_-]+|local-huggingface)::/,"")||r},'
        'uYc=(a,b)=>{var c=c_.get(b);if(c)return c=(b=e_(c,a))?c.groupsByKey.get(b.groupKey):void 0,b&&c&&c.byEffort.size>=2?{name:_agFmtModel(c.displayName,a),effort:b.effort}:{name:_agFmtModel(a.label,a)};b=(c=g_(a,b))?b_(a):void 0;return c&&b?{name:_agFmtModel(c.base,a),effort:b.effort}:{name:_agFmtModel(a.label,a)}};\n'
        'function vYc(a,b){b=(a=(b=c_.get(b))?e_(b,a):void 0)?b?.groupsByKey.get(a.groupKey):void 0;return a&&b?{name:b.displayName,effort:a.effort}:void 0}function i_(a,b){if(!a.isCustom)return(b=c_.get(b))?e_(b,a)?.groupKey??(a.modelId?b.disabledFamiliesByModelId.get(a.modelId)?.groupKey:void 0):b_(a)?.base}function j_(a,b){var c=c_.get(b);return _agFmtModel(c?vYc(a,b)?.name??(a.modelId&&!a.isCustom?c.disabledFamiliesByModelId.get(a.modelId)?.displayName:void 0)??a.label:b_(a)?.base??a.label,a)}'
    )
    fv_target = 'function n_(a){return m_(a?.modelId)}'
    fv_repl = 'function n_(a){return m_(a?.modelId||a?.label)}'
    tzd_init_target = (
        'var {label:ba,tooltipContent:ca,effortLabel:aa,hasEffort:fa,plannerLabel:ka,triggerIconDetails:ja}=(0,H.useMemo)(()=>{var xa=chrome.i18n.getMessage("8769321861848199692");\n'
        'xa=E?.label??xa;var qa="",oa="",ra=!1,na="",ea=k?.selectedBestOfNModels??[],pa=rvd({selectedModel:E,groups:g,effortIndex:l,hideThinkingEffort:m,isBestOfNEnabled:B,selectedBestOfNCount:ea.length,collapseOrchestrators:F});if(B&&ea.length>0)ea.length>=3?(xa=`${ea.length} models selected`,qa=ea.map(wa=>wa.label).join(", ")):qa=xa=ea.map(wa=>wa.label).join(", ");'
    )
    tzd_init_repl = (
        'var {label:ba,tooltipContent:ca,effortLabel:aa,hasEffort:fa,plannerLabel:ka,triggerIconDetails:ja}=(0,H.useMemo)(()=>{var xa=chrome.i18n.getMessage("8769321861848199692");\n'
        'xa=E?_agFmtModel(E.label,E):xa;var qa="",oa="",ra=!1,na="",ea=k?.selectedBestOfNModels??[],pa=rvd({selectedModel:E,groups:g,effortIndex:l,hideThinkingEffort:m,isBestOfNEnabled:B,selectedBestOfNCount:ea.length,collapseOrchestrators:F});if(B&&ea.length>0)ea.length>=3?(xa=`${ea.length} models selected`,qa=ea.map(wa=>_agFmtModel(wa.label,wa)).join(", ")):qa=xa=ea.map(wa=>_agFmtModel(wa.label,wa)).join(", ");'
    )
    szd_eg_target = (
        'if(u.kind==="effortGroup"){let aa=u.effective;B=u.effectiveOption;F=u.effortGroup.efforts;return H.createElement(rM,{title:u.effortGroup.base},H.createElement(sM,{selected:u.baseActive,disabled:T,"data-testid":"model-selector-effort-group-row",\n'
        '"data-model-base":u.effortGroup.base,onDesktopClick:()=>{var fa=u.effortGroup.byEffort.get(aa);fa&&b(fa)}},H.createElement(n2,{iconDetails:v,reserveSlot:p}),H.createElement("span",{ref:U,"data-testid":"model-selector-effort-group","data-model-base":u.effortGroup.base,className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] text-sm text-left"},\n'
        'u.effortGroup.base),'
    )
    szd_eg_repl = (
        'if(u.kind==="effortGroup"){let aa=u.effective;B=u.effectiveOption;F=u.effortGroup.efforts;return H.createElement(rM,{title:_agFmtModel(u.effortGroup.base,B??a)},H.createElement(sM,{selected:u.baseActive,disabled:T,"data-testid":"model-selector-effort-group-row",\n'
        '"data-model-base":u.effortGroup.base,onDesktopClick:()=>{var fa=u.effortGroup.byEffort.get(aa);fa&&b(fa)}},H.createElement(n2,{iconDetails:v,reserveSlot:p}),H.createElement("span",{ref:U,"data-testid":"model-selector-effort-group","data-model-base":u.effortGroup.base,className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] text-sm text-left"},\n'
        '_agFmtModel(u.effortGroup.base,B??a)),'
    )
    mzd_dzd_target = 'H.createElement(Dbe,{title:g,iconDetails:d,reserveIconSlot:f,quotaWarning:M,effortRangeHint:P})),L&&K&&H.createElement(Ibe,{baseTitle:g,effortGroup:I?\nA:void 0,'
    mzd_dzd_repl = 'H.createElement(Dbe,{title:_agFmtModel(g,G),iconDetails:d,reserveIconSlot:f,quotaWarning:M,effortRangeHint:P})),L&&K&&H.createElement(Ibe,{baseTitle:_agFmtModel(g,G),effortGroup:I?\nA:void 0,'
    if (
        xgc_target in content
        and fv_target in content
        and tzd_init_target in content
        and szd_eg_target in content
        and mzd_dzd_target in content
    ):
        content = (
            content.replace(xgc_target, xgc_repl, 1)
            .replace(fv_target, fv_repl, 1)
            .replace(tzd_init_target, tzd_init_repl, 1)
            .replace(szd_eg_target, szd_eg_repl, 1)
            .replace(mzd_dzd_target, mzd_dzd_repl, 1)
        )
        modified = True
    else:
        print(
            f"[web-patch] WARNING: BYOK model display formatter patterns did not match "
            f"(xGc={xgc_target in content}, fV={fv_target in content}, tZd={tzd_init_target in content}, "
            f"SZd_eg={szd_eg_target in content}, MZd={mzd_dzd_target in content})",
            file=sys.stderr,
        )

    if modified and "__agHybridModelsPatch" in content and "__agCloudRemoteByokFilterPatch" in content:
        print("[web-patch] Successfully patched Hybrid Custom API Key section & Cloud Remote BYOK filter (__agHybridModelsPatch / __agCloudRemoteByokFilterPatch)")
    return content, modified


def patch_hybrid_orchestrator(content):
    """Enable Google <-> Custom API Key pairing in Orchestrator and expose __agOrchestratorBridge."""
    if "__agHybridOrchestratorPatch" in content:
        print("[web-patch] Hybrid orchestrator patch already present in main.js")
        return content, False

    modified = False

    # 0. Group BYOK ::effort= variants cleanly inside vGc / XU (matching Google effort submenus)
    rb_target = 'for(let [r,t]of d)c.byOption.set(t,{groupKey:b,effort:r})}c_.set(a,c);return a}}'
    rb_repl = (
        'for(let [r,t]of d)c.byOption.set(t,{groupKey:b,effort:r})}'
        'var _eo=["none","minimal","low","medium","high","xhigh","max"],'
        '_el={none:"Off",minimal:"Minimal",low:"Low",medium:"Medium",high:"High",xhigh:"Extra High",max:"Max"},'
        '_bm=new Map;'
        'for(let [mid,opt]of f){var _m=/^(agy-byok::.+?)::effort=(none|minimal|low|medium|high|xhigh|max)$/.exec(mid);if(!_m)continue;var _gk=_m[1],_ef=_m[2],_be=_bm.get(_gk);_be||(_be=new Map,_bm.set(_gk,_be));_be.has(_ef)||_be.set(_ef,[mid,opt])}'
        'for(let [_gk,_be]of _bm){if(_be.size<2)continue;var _d=new Map,_l=[],_q=new Map;'
        'for(let _ef of _eo){var _hit=_be.get(_ef);if(!_hit)continue;_d.set(_ef,_hit[1]);_l.push(_ef);_q.set(_ef,_el[_ef]||_ef)}'
        'if(_d.size<2)continue;var _f0=_d.get(_l[0]),'
        '_dn=_agFmtModel(_f0?.label||_gk,_f0).replace(/\\s*\\((Off|None|Minimal|Low|Medium|High|Extra\\s*High|XHigh|Max)\\)\\s*$/i,"").trim()||_gk,'
        '_de=_d.has("medium")?"medium":_d.has("high")?"high":(_l.find(e=>e!=="none")??_l[0]);'
        'a.set(_gk,_d);qYc.set(_d,_l);c.groupsByKey.set(_gk,{displayName:_dn,byEffort:_d,labels:_q,defaultEffort:_de});'
        'c.groupsByDisplayName.set(_dn,c.groupsByDisplayName.has(_dn)?null:_gk);'
        'for(let [_ef,_hit]of _be){c.byModelId.has(_hit[0])||c.byModelId.set(_hit[0],{groupKey:_gk,effort:_ef});c.byOption.set(_hit[1],{groupKey:_gk,effort:_ef})}}'
        'c_.set(a,c);return a}}'
    )
    sb_target = 'var d_=(a,b)=>{if(a.length===0)return new Map;if(b&&Object.keys(b).length>0&&(b=sYc(a,b)))return b;'
    sb_repl = 'var d_=(a,b)=>{if(a.length===0)return new Map;if(((b&&Object.keys(b).length>0)||a.some(o=>o?.modelId?.includes("::effort=")))&&(b=sYc(a,b||{})))return b;'
    if rb_target in content and sb_target in content:
        content = content.replace(rb_target, rb_repl, 1).replace(sb_target, sb_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: vGc/XU pattern did not match in main.js", file=sys.stderr)

    # 1. Unlock orchestrator visibility + include all unlocked Google & BYOK models in iV/gV
    vis_target = 'isVisible(a){var b=this.config[a];return b?Fpa(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}'
    vis_repl = 'isVisible(a){if(a==="orchestratorModel"||a==="orchestratorExecutorModel")return!0;var b=this.config[a];return b?Fpa(b,this.variantSettings.map(c=>c[a]).filter(c=>c!==void 0),this.env)?.visible===!0:!1}'
    if vis_target in content:
        content = content.replace(vis_target, vis_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: isVisible pattern did not match in main.js", file=sys.stderr)

    xw_target = (
        'function o_(a,b,c=s_){var d=f=>(f.modelId?yYc.exec(f.modelId)?.[1]:void 0)??b_(f)?.effort??"";for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(yYc,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>BYc.indexOf(d(h))>BYc.indexOf(d(g))?h:g)}'
    )
    xw_repl = (
        'function o_(a,b,c=s_){var d=f=>(f.modelId?yYc.exec(f.modelId)?.[1]:void 0)??b_(f)?.effort??"",_pb=l=>l.find(g=>d(g)==="high")??l.find(g=>d(g)==="medium")??l.reduce((g,h)=>BYc.indexOf(d(h))>BYc.indexOf(d(g))?h:g);for(let f of b==="orchestrator"?c.orchestrators:c.executors)if(b=a.filter(g=>g.modelId!==void 0&&g.modelId.replace(yYc,"")===f),b.length>0)return b.find(g=>d(g)==="high")??b.reduce((g,h)=>BYc.indexOf(d(h))>BYc.indexOf(d(g))?h:g);var _go=a.filter(g=>g&&g.modelId&&g.modelId.indexOf("agy-byok::")!==0);return _go.length>0?_pb(_go):(a.length>0?_pb(a):void 0)}'
    )
    zw_target = (
        'function t_(a,b,c=s_){var d=new Set(b==="orchestrator"?c.orchestrators:c.executors);return a.filter(f=>!f.disabled&&!f.isCustom&&f.value!==J.Model.UNSPECIFIED&&!n_(f)&&f.modelId!==void 0&&d.has(f.modelId.replace(yYc,"")))}'
    )
    zw_repl = (
        'function t_(a,b,c=s_){/*__agHybridOrchestratorPatch*/var d=new Set(b==="orchestrator"?c.orchestrators:c.executors),_isB=f=>f.modelId.indexOf("agy-byok::")===0,_ok=a.filter(f=>!f.disabled&&f.value!==J.Model.UNSPECIFIED&&!n_(f)&&f.modelId!==void 0&&(_isB(f)||!f.isCustom)),_gm=[],_ge=[],_bm=[];for(let f of _ok){if(_isB(f))_bm.push(f);else if(d.size===0||d.has(f.modelId.replace(yYc,"")))_gm.push(f);else _ge.push(f)}return[..._gm,..._ge,..._bm]}'
    )
    if xw_target in content and zw_target in content:
        content = content.replace(xw_target, xw_repl, 1).replace(zw_target, zw_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: gV/iV pattern did not match in main.js", file=sys.stderr)

    # 2. Separate Google Account vs Custom API Key rows in LHc (Orchestrator submenus + Settings)
    xb_target = (
        'var Avd=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l})=>{var m=wQb();(0,H.useContext)(vvd);var n=u=>{if(l!==void 0)a:switch(u){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${u}`);}},p=u=>u?f_(u,b)??g_(u,b)?.base:void 0,q=p(c),r=p(d),t=(0,H.useMemo)(()=>a.some(u=>u.kind==="model"?Bud(u.option.iconDetails):!!m2(...Array.from(u.group.byEffort.values(),\n'
        'v=>v.iconDetails))),[a]);return H.createElement(H.Fragment,null,g&&H.createElement(H.Fragment,null,H.createElement(kM,{"data-testid":"orchestrator-picker-default",selected:g.selected,className:t?"gap-1.5!":void 0,onClick:u=>{n("default",u.currentTarget);g.onPick();m()}},H.createElement(n2,{iconDetails:void 0,reserveSlot:t}),H.createElement("span",{className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},\n'
        '"Default (Gemini Pro)")),a.length>0&&H.createElement(oM,null)),a.map(u=>{if(u.kind==="model"||k){var v=u.kind==="family"&&d!==void 0&&r===u.groupKey;let z=u.kind==="family"?v?d:u.group.byEffort.get(h_(b,k?void 0:c,u.groupKey)??u.group.efforts[0])??u.group.byEffort.get(u.group.efforts[0]):u.option;if(!z)return null;v=u.kind==="family"?u.groupKey:u.option.value;var x=u.kind==="family"?u.group.base:k?zYc(u.option,b,!0):u.option.label;let B=u.kind==="family"?q===u.groupKey:u.option.value===c?.value;u=\n'
        'u.kind==="family"?m2(B?c?.iconDetails:void 0,z.iconDetails,...Array.from(u.group.byEffort.values(),D=>D.iconDetails)):m2(u.option.iconDetails);return H.createElement(kM,{key:v,"data-testid":"orchestrator-picker-row","data-model-label":x,selected:B,className:t?"gap-1.5!":void 0,onClick:D=>{n("model",D.currentTarget);f(z);m()}},H.createElement(n2,{iconDetails:u,reserveSlot:t}),H.createElement("span",{className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},\n'
        'x))}var y=u.group;u=u.groupKey;v=q===u;var A=h_(b,c,u)??y.efforts[0];x=y.byEffort.get(A);x=m2(x?.iconDetails,...Array.from(y.byEffort.values(),z=>z.iconDetails));var C=z=>{var B=y.byEffort.get(z);return B?k_(z,b,B):z};return H.createElement(rM,{key:u,title:y.base},H.createElement(sM,{selected:v,"data-testid":"orchestrator-picker-row","data-model-base":y.base,onDesktopClick:()=>{var z=y.byEffort.get(A);z&&(n("model"),f(z),m())}},H.createElement(n2,{iconDetails:x,reserveSlot:t}),H.createElement("span",\n'
        '{className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] text-left"},y.base),H.createElement("span",{className:"shrink-0 opacity-70 supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},C(A))),H.createElement(jM,{side:"right",\n'
        'align:"start",collisionBoundary:h,className:"min-w-40"},H.createElement(mM,{value:v?A:"",onValueChange:z=>{if(z=y.byEffort.get(z))n("effort_level"),f(z),m()}},y.efforts.map(z=>H.createElement(nM,{key:z,value:z},H.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":z},C(z)))))))}))};'
    )
    xb_repl = (
        'var Avd=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>{var m=wQb();(0,H.useContext)(vvd);var n=u=>{if(l!==void 0)a:switch(u){case "default":break a;case "model":break a;case "effort_level":break a;default:throw Error(`Unhandled orchestrator option kind: ${u}`);}},p=u=>u?f_(u,b)??g_(u,b)?.base:void 0,q=p(c),r=p(d),t=(0,H.useMemo)(()=>a.some(u=>u.kind==="model"?Bud(u.option.iconDetails):!!m2(...Array.from(u.group.byEffort.values(),v=>v.iconDetails))),[a]),'
        '_agDl=o=>_agFmtModel(o),'
        '_agCl={display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2",overflow:"hidden",overflowWrap:"anywhere"},'
        '_hideByok=!!(_hm&&!_hm.enabled),_showHyb=!!(_hm&&_hm.enabled),_cloudBlk=!!(_hm&&_hm.isCloudRemote),'
        '_hp=_showHyb?p(_hm.plannerOpt):void 0,_hpVal=_showHyb?_hm.plannerOpt?.value:void 0,'
        '_he=_showHyb?(_hm.executorGroupKey??p(_hm.executorOpt)):void 0,_heVal=_showHyb?_hm.executorOpt?.value:void 0,'
        '_roleTag=(isP,isE)=>isP||isE?H.createElement("span",{className:"shrink-0 text-[10px] font-semibold px-1.5 py-0.5 rounded-full "+(isP?"bg-blue-500/15 text-blue-600 dark:text-blue-400":"bg-emerald-500/15 text-emerald-600 dark:text-emerald-400")},isP&&isE?"Plan+Exec":(isP?"Planner":"Executor")):null,'
        '_isB=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("o")
        + ')),'
        '_isBR=u=>u.kind==="model"?_isB(u.option):[...u.group.byEffort.values()].some(_isB),'
        '_gR=[],_bR=[];a.forEach(u=>{(_isBR(u)?_bR:_gR).push(u)});var _showB=!(_hideByok&&_gR.length>0);'
        'var _rr=u=>{if(u.kind==="model"||k){var v=u.kind==="family"&&d!==void 0&&r===u.groupKey;let z=u.kind==="family"?v?d:u.group.byEffort.get(h_(b,k?void 0:c,u.groupKey)??u.group.efforts[0])??u.group.byEffort.get(u.group.efforts[0]):u.option;if(!z)return null;v=u.kind==="family"?u.groupKey:u.option.value;var x=u.kind==="family"?u.group.base:k?zYc(u.option,b,!0):u.option.label;let _isFam=u.kind==="family",B=_isFam?q===u.groupKey:u.option.value===c?.value;u=u.kind==="family"?m2(B?c?.iconDetails:void 0,z.iconDetails,...Array.from(u.group.byEffort.values(),D=>D.iconDetails)):m2(u.option.iconDetails);let _ib=_isB(z),_cb=_cloudBlk&&_ib,_isP=_showHyb&&(_isFam?_hp===v:z.value===_hpVal),_isE=_showHyb&&(_isFam?_he===v:z.value===_heVal),_rt=_roleTag(_isP,_isE),_cn=[(t?"gap-1.5!":""),((_ib||_rt)?"justify-between gap-2":"")].filter(Boolean).join(" ")||void 0;return H.createElement(kM,{key:v,"data-testid":"orchestrator-picker-row","data-model-label":x,selected:B,disabled:_cb,className:_cn,onClick:D=>{if(_cb)return;n("model",D.currentTarget);f(z);m()}},H.createElement("span",{className:"flex items-center gap-1.5 min-w-0 flex-1"},H.createElement(n2,{iconDetails:u,reserveSlot:t}),H.createElement("span",{className:"min-w-0 flex-1",style:_agCl,title:x},_agDl(x))),(_ib||_rt)&&H.createElement("span",{className:"shrink-0 inline-flex items-center gap-1"},_rt,_ib&&H.createElement("span",{className:"text-[10px] px-1 rounded border opacity-65"},_cb?"Local / Desktop only":"API Key")))}var y=u.group,_cbFam=_cloudBlk&&_isBR(u);u=u.groupKey;v=q===u;var A=h_(b,c,u)??y.efforts[0];x=y.byEffort.get(A);x=m2(x?.iconDetails,...Array.from(y.byEffort.values(),z=>z.iconDetails));var C=z=>{var B=y.byEffort.get(z);return B?k_(z,b,B):z},_isP=_showHyb&&_hp===u,_isE=_showHyb&&_he===u,_rt=_roleTag(_isP,_isE);return H.createElement(rM,{key:u,title:y.base},H.createElement(sM,{selected:v,disabled:_cbFam,"data-testid":"orchestrator-picker-row","data-model-base":y.base,onDesktopClick:()=>{if(_cbFam)return;var z=y.byEffort.get(A);z&&(n("model"),f(z),m())}},H.createElement(n2,{iconDetails:x,reserveSlot:t}),H.createElement("span",{className:"min-w-0 flex-1 text-left",style:_agCl,title:y.base},_agDl(y.base)),H.createElement("span",{className:"shrink-0 whitespace-nowrap opacity-70"},_cbFam?"Local / Desktop only":C(A)),_rt),H.createElement(jM,{side:"right",align:"start",collisionBoundary:h,className:"min-w-40"},H.createElement(mM,{value:v?A:"",onValueChange:z=>{if(_cbFam)return;if(z=y.byEffort.get(z))n("effort_level"),f(z),m()}},y.efforts.map(z=>H.createElement(nM,{key:z,value:z},H.createElement("span",{"data-testid":"orchestrator-picker-effort","data-effort":z},C(z)))))))};'
        'return H.createElement(H.Fragment,null,'
        '_showHyb&&H.createElement("div",{className:"mx-1.5 my-1 px-2 py-1.5 rounded-md border text-[11px] leading-tight bg-emerald-500/10 border-emerald-500/30"},H.createElement("div",{className:"flex items-center justify-between gap-2 font-semibold"},H.createElement("span",null,"Hybrid Orchestrator"),H.createElement("span",{className:"text-[10px] px-1.5 py-0.5 rounded-full bg-emerald-500/20 text-emerald-600 dark:text-emerald-400"},"ON")),H.createElement("div",{className:"opacity-80 truncate mt-0.5"},"Planner: ",_hm.plannerLabel),H.createElement("div",{className:"opacity-80 truncate"},"Executor: ",_hm.executorLabel)),'
        'g&&H.createElement(H.Fragment,null,H.createElement(kM,{"data-testid":"orchestrator-picker-default",selected:g.selected,className:t?"gap-1.5!":void 0,onClick:u=>{n("default",u.currentTarget);g.onPick();m()}},H.createElement(n2,{iconDetails:void 0,reserveSlot:t}),H.createElement("span",{className:"truncate"},"Default (Gemini Pro)")),(_gR.length>0||(_showB&&_bR.length>0))&&H.createElement(oM,null)),'
        '(_showB&&_bR.length>0)?H.createElement(H.Fragment,null,_gR.length>0&&H.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},"Google Account"),_gR.map(_rr),_gR.length>0&&H.createElement(oM,null),H.createElement("div",{className:"px-2 pt-1 pb-0.5 text-[11px] font-medium text-muted-foreground"},_cloudBlk?"Custom API Key (Local / Desktop only)":"Custom API Key"),_bR.map(_rr)):_gR.map(_rr))};'
    )
    if xb_target in content:
        content = content.replace(xb_target, xb_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: LHc pattern did not match in main.js", file=sys.stderr)

    # 3. Expose live window.__agOrchestratorBridge from KHc + forward orchestratorExecutorValue & hybridOrchEnabled (preserving hideHeaderRefresh:g)
    wb_target = (
        'zvd=a=>{var b=a.setSelectedModel,c=qk(),d=c.get("inputComponent");c=c.get("models");var f=a.hidePlanAndUsage===!0,g=a.hideHeaderRefresh===!0,h=!f&&d?.showModelUsage===!0,k=c?.hideThinkingEffort===!0;d=\nc?.enableModelModePresets===!0;var l=(0,H.useMemo)(()=>a.customModels??[],[a.customModels]),m=(0,H.useMemo)(()=>a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}},[a.bestOfNConfig]),n=m.isBestOfNEnabled,{serverConfig:p,isModePresetsActive:q}=cvd({enableModelModePresets:d,disableModePresets:a.disableModePresets===!0,isBestOfNEnabled:n,userStatus:a.userStatus}),r=kvd(a.modelSorts),t=a.groupedModels??a.userStatus?.cascadeModelConfigData?.groupedModels,\nu=(0,H.useMemo)(()=>d_(a.modelOptions,t),[a.modelOptions,t]),v=mvd(a.orchestratorPick),x=IYc(v,a.userStatus),y=(0,H.useMemo)(()=>v?t_(a.modelOptions,"orchestrator",x):tvd,[v,a.modelOptions,x]),A=(0,H.useMemo)(()=>v?t_(a.modelOptions,"executor",x):tvd,[v,a.modelOptions,x]),C=!q&&y.length>0,z=(0,H.useMemo)(()=>o_(y,"orchestrator",x),[y,x]),B=(0,H.useMemo)(()=>y.length>0?d_(y,t):svd,[y,t]),D=(0,H.useMemo)(()=>n?r:r.map(K=>{if(k)var L=wYc(K.options,u);else{var N=K.options;L=c_.has(u);let P=new Set,Q=\n[];for(let R of N){N=f_(R,u);let S=N!==void 0?u.get(N):void 0;N===void 0||!S||S.size<2?Q.push(R):P.has(N)||(P.add(N),Q.push(L&&R.disabled?S.values().next().value??R:R))}L=Q}return{...K,options:C?DYc(L):L}}),[r,u,k,C,n]),E=a.supportsCustomModels??!1,F=a.showCustomModelHeader??!1,G=(0,H.useMemo)(()=>D.some(K=>K.options.some(L=>!!qvd({model:L,selectedModel:a.selectedModel,effortIndex:u,hideThinkingEffort:k,isBestOfNEnabled:n,collapseOrchestrators:C}).iconDetails))||F&&l.some(K=>Bud(K.iconDetails)),[D,\nn,C,u,k,a.selectedModel,F,l]),I=a.isModelListLoading??!1,M=nqd({enabled:a.open&&!g&&!I,refresh:a.refreshModels});d=(0,H.useMemo)(()=>({groups:D,modelOptions:a.modelOptions,selectedModel:a.selectedModel,setSelectedModel:b,effortIndex:u,hideThinkingEffort:k,orchestratorPlanners:y,orchestratorExecutors:A,orchestratorPlannerIndex:B,orchestratorDefaultPlanner:z,orchestratorPick:a.orchestratorPick,hasModelIcons:G,contextWindow:a.contextWindow,open:a.open,setIsOpen:a.setIsOpen,refreshModels:M,userStatus:a.userStatus,\ncustomModels:l,onAddCustomModel:a.onAddCustomModel,onEditCustomModel:a.onEditCustomModel,supportsCustomModels:E,showCustomModelHeader:F,isModelListLoading:I,emptyMessage:a.emptyMessage,hidePlanAndUsage:f,hideHeaderRefresh:g,bestOfNConfig:m,showModelQuota:h,isModePresetsActive:q}),[D,a.modelOptions,a.selectedModel,b,u,k,y,A,B,z,a.orchestratorPick,G,a.contextWindow,a.open,a.setIsOpen,M,a.userStatus,l,a.onAddCustomModel,a.onEditCustomModel,E,F,I,a.emptyMessage,f,g,m,h,q]);return H.createElement(ivd,\n{isModePresetsActive:q,showModelQuota:h,open:a.open,isModelListLoading:I,serverConfig:p,selectedModel:a.selectedModel,modelOptions:a.modelOptions,customModels:l,groups:D,effortIndex:u,setSelectedModel:b},H.createElement(uvd.Provider,{value:d},a.children))};'
    )
    wb_repl = (
        'zvd=a=>{var b=a.setSelectedModel,c=qk(),d=c.get("inputComponent");c=c.get("models");var f=a.hidePlanAndUsage===!0,g=a.hideHeaderRefresh===!0,h=!f&&d?.showModelUsage===!0,k=c?.hideThinkingEffort===!0;d=\nc?.enableModelModePresets===!0;var l=(0,H.useMemo)(()=>a.customModels??[],[a.customModels]),m=(0,H.useMemo)(()=>a.bestOfNConfig??{isBestOfNEnabled:!1,setIsBestOfNEnabled:()=>{},selectedBestOfNModels:[],setSelectedBestOfNModels:()=>{}},[a.bestOfNConfig]),n=m.isBestOfNEnabled,{serverConfig:p,isModePresetsActive:q}=cvd({enableModelModePresets:d,disableModePresets:a.disableModePresets===!0,isBestOfNEnabled:n,userStatus:a.userStatus}),r=kvd(a.modelSorts),t=a.groupedModels??a.userStatus?.cascadeModelConfigData?.groupedModels,\nu=(0,H.useMemo)(()=>d_(a.modelOptions,t),[a.modelOptions,t]),v=mvd(a.orchestratorPick),x=IYc(v,a.userStatus),y=(0,H.useMemo)(()=>v?t_(a.modelOptions,"orchestrator",x):tvd,[v,a.modelOptions,x]),A=(0,H.useMemo)(()=>v?t_(a.modelOptions,"executor",x):tvd,[v,a.modelOptions,x]),C=!q&&y.length>0,z=(0,H.useMemo)(()=>o_(y,"orchestrator",x),[y,x]),B=(0,H.useMemo)(()=>y.length>0?d_(y,t):svd,[y,t]),'
        '[_agHybTick,_setAgHybTick]=(0,H.useState)(0),'
        '_agMl=(0,H.useContext)(Jl),_agPVal=Ml("orchestratorModel",!0)??J.Model.UNSPECIFIED,_agEVal=Ml("orchestratorExecutorModel",!0)??J.Model.UNSPECIFIED,'
        '_agPlanners=(y&&y.length>0)?y:(a.modelOptions||[]).filter(o=>!o.disabled&&o.value!==J.Model.UNSPECIFIED&&!n_(o)&&o.modelId),'
        '_agExecutors=(A&&A.length>0)?A:_agPlanners,_agOrchOpt=AYc(a.modelOptions||[]),'
        '_agEffP=(_agPVal!==J.Model.UNSPECIFIED?_agPlanners.find(o=>o.value===_agPVal):void 0)||z||_agPlanners[0],'
        '_agEffE=(_agEVal!==J.Model.UNSPECIFIED?_agExecutors.find(o=>o.value===_agEVal):void 0)||o_(_agExecutors,"executor",x)||_agExecutors[0],'
        '_agHybCfg=(()=>{try{var _r=localStorage.getItem("agy_hybrid_orchestrator_v1");return _r?JSON.parse(_r):null}catch(_){return null}})(),'
        '_agIsBOpt=o=>!!(o&&((typeof o.modelId==="string"&&o.modelId.indexOf("agy-byok::")===0)||'
        + _byok_value_range_js("o")
        + ')),'
        '_agHybOn=(_agHybCfg&&typeof _agHybCfg.enabled==="boolean")?_agHybCfg.enabled:((_agPVal!==J.Model.UNSPECIFIED&&_agIsBOpt(_agEffP))||(_agEVal!==J.Model.UNSPECIFIED&&_agIsBOpt(_agEffE))),'
        '_agOrchOpt=(function(){if(_agHybOn){var _ho=(a.modelOptions||[]).find(o=>!o.disabled&&n_(o)&&(o.modelId==="gemini-pro-orchestrator-hybrid"||o.tagTitle==="Hybrid"||o.value===2650));if(_ho&&!(a.isCloudRemote&&(_ho.modelId==="gemini-pro-orchestrator-hybrid"||_ho.tagTitle==="Hybrid"||_ho.value===2650)))return _ho}return _agOrchOpt})(),'
        'D=(0,H.useMemo)(()=>n?r:r.map(K=>{if(k)var L=wYc(K.options,u);else{var N=K.options;L=c_.has(u);let P=new Set,Q=\n[];for(let R of N){N=f_(R,u);let S=N!==void 0?u.get(N):void 0;N===void 0||!S||S.size<2?Q.push(R):P.has(N)||(P.add(N),Q.push(L&&R.disabled?S.values().next().value??R:R))}L=Q}return{...K,options:C?DYc(L):L}}),[r,u,k,C,n]),E=a.supportsCustomModels??!1,F=a.showCustomModelHeader??!1,G=(0,H.useMemo)(()=>D.some(K=>K.options.some(L=>!!qvd({model:L,selectedModel:a.selectedModel,effortIndex:u,hideThinkingEffort:k,isBestOfNEnabled:n,collapseOrchestrators:C}).iconDetails))||F&&l.some(K=>Bud(K.iconDetails)),[D,\nn,C,u,k,a.selectedModel,F,l]),I=a.isModelListLoading??!1,M=nqd({enabled:a.open&&!g&&!I,refresh:a.refreshModels});'
        '(0,H.useEffect)(()=>{var _h=()=>_setAgHybTick(K=>K+1);window.addEventListener("agy:hybrid-orch-changed",_h);return()=>window.removeEventListener("agy:hybrid-orch-changed",_h)},[]);'
        '(0,H.useEffect)(()=>{var _br={getState:()=>{var _byokOnly=typeof window!=="undefined"&&typeof window.__agIsByokOnlyMode==="function"&&window.__agIsByokOnlyMode()===!0,fmt=o=>{var _gk=f_(o,u)||"",_tw=g_(o,u),_vb=uYc(o,u),_ef=_vb&&_vb.effort?_vb.effort:"",_efL=_ef?k_(_ef,u,o):"",_def=_gk?(h_(u,void 0,_gk)||""):"",_rawLbl=o.label||o.modelId||String(o.value),_fmtLbl=_agFmtModel(_rawLbl,o),_isB=!!((o.modelId&&(o.modelId.indexOf("agy-byok::")===0||/^(?:models\\/)?(?:prof_[A-Za-z0-9_-]+|local-huggingface)::/.test(o.modelId)))||(o.label&&/^(?:models\\/)?(?:prof_[A-Za-z0-9_-]+|local-huggingface)::/.test(o.label))||_agIsBOpt(o)||_byokOnly);return{value:o.value,modelId:o.modelId||"",label:_fmtLbl,isByok:_isB,tagTitle:o.tagTitle||"",disabled:!!o.disabled,groupKey:_gk,baseName:_tw?_agFmtModel(_tw.base,o):(_vb?_vb.name:_fmtLbl),effort:_ef,effortLabel:_efL,defaultEffort:_def}};return{available:!!_agOrchOpt,isCloudRemote:!!a.isCloudRemote,isOrchestratorSelected:!!n_(a.selectedModel),hybridEnabled:!!_agHybOn,savedHybrid:_agHybCfg,selectedModelLabel:a.selectedModel?_agFmtModel(a.selectedModel.label,a.selectedModel):"",selectedModelId:a.selectedModel?.modelId||"",orchestratorOption:_agOrchOpt?fmt(_agOrchOpt):null,plannerValue:_agPVal,executorValue:_agEVal,effectivePlanner:_agEffP?fmt(_agEffP):null,effectiveExecutor:_agEffE?fmt(_agEffE):null,planners:_agPlanners.map(fmt),executors:_agExecutors.map(fmt)}},'
        'setModels:async(pv,ev)=>{var st=_agMl?.getState?.();if(!st)return!1;pv=typeof pv==="number"?pv:J.Model.UNSPECIFIED;ev=typeof ev==="number"?ev:J.Model.UNSPECIFIED;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:pv,orchestratorExecutorModel:ev});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",pv);await st.setPrefValue("orchestratorExecutorModel",ev);return!0}return!1},'
        'setDefault:async()=>{var st=_agMl?.getState?.();if(!st)return!1;if(typeof st.setPrefValues==="function"){await st.setPrefValues({orchestratorModel:J.Model.UNSPECIFIED,orchestratorExecutorModel:J.Model.UNSPECIFIED});return!0}if(typeof st.setPrefValue==="function"){await st.setPrefValue("orchestratorModel",J.Model.UNSPECIFIED);await st.setPrefValue("orchestratorExecutorModel",J.Model.UNSPECIFIED);return!0}return!1},'
        'selectOrchestrator:()=>{if(_agOrchOpt&&!(a.isCloudRemote&&(_agOrchOpt.modelId==="gemini-pro-orchestrator-hybrid"||_agOrchOpt.tagTitle==="Hybrid"||_agOrchOpt.value===2650))&&typeof b==="function"){b(_agOrchOpt);try{a.orchestratorPick?.select?.(J.Model.UNSPECIFIED)}catch(_){}return!0}return!1},'
        'setHybridEnabled:async(en,pv,ev)=>{var cur=null;try{var r0=localStorage.getItem("agy_hybrid_orchestrator_v1");cur=r0?JSON.parse(r0):null}catch(_){}var ok=!1;if(en){var np=typeof pv==="number"?pv:(_agPVal!==J.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0));var ne=typeof ev==="number"?ev:(_agEVal!==J.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0));try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!0,plannerValue:np,executorValue:ne}))}catch(_){}ok=await _br.setModels(np,ne);_br.selectOrchestrator()}else{var sp=_agPVal!==J.Model.UNSPECIFIED?_agPVal:(cur&&typeof cur.plannerValue==="number"?cur.plannerValue:0);var se=_agEVal!==J.Model.UNSPECIFIED?_agEVal:(cur&&typeof cur.executorValue==="number"?cur.executorValue:0);try{localStorage.setItem("agy_hybrid_orchestrator_v1",JSON.stringify({enabled:!1,plannerValue:sp,executorValue:se}))}catch(_){}ok=await _br.setDefault();if(n_(a.selectedModel)&&(a.selectedModel.modelId==="gemini-pro-orchestrator-hybrid"||a.selectedModel.tagTitle==="Hybrid")&&typeof b==="function"){var _gf=_agPlanners.find(o=>!_agIsBOpt(o))||_agPlanners[0];if(_gf)b(_gf)}}try{window.dispatchEvent(new CustomEvent("agy:hybrid-orch-changed"))}catch(_){}return ok}};window.__agOrchestratorBridge=_br;'
        'try{if(!window.__agHybReplayDone){var _pc0=localStorage.getItem("agy_hybrid_orchestrator_v1"),_pc=_pc0?JSON.parse(_pc0):null;if(_pc&&_pc.enabled===!0&&_agPVal===J.Model.UNSPECIFIED&&_agEVal===J.Model.UNSPECIFIED){var _pp=typeof _pc.plannerValue==="number"?_pc.plannerValue:0,_pe=typeof _pc.executorValue==="number"?_pc.executorValue:0;if(_pp||_pe){window.__agHybReplayDone=!0;Promise.resolve(_br.setModels(_pp,_pe)).then(function(_ok){if(!_ok)return;try{window.dispatchEvent(new CustomEvent("agy:hybrid-orch-changed"))}catch(_){}},function(){})}}}}catch(_){}'
        'try{window.dispatchEvent(new CustomEvent("agy:orchestrator-bridge-ready"))}catch(_){}return()=>{if(window.__agOrchestratorBridge===_br)delete window.__agOrchestratorBridge}},[a.selectedModel,a.isCloudRemote,_agOrchOpt,_agPVal,_agEVal,_agPlanners,_agExecutors,_agEffP,_agEffE,_agHybOn,z,x,_agMl,b,u,_agHybTick]);'
        'd=(0,H.useMemo)(()=>({isCloudRemote:!!a.isCloudRemote,groups:D,modelOptions:a.modelOptions,selectedModel:a.selectedModel,setSelectedModel:b,effortIndex:u,hideThinkingEffort:k,orchestratorPlanners:y,orchestratorExecutors:A,orchestratorPlannerIndex:B,orchestratorDefaultPlanner:z,orchestratorExecutorValue:_agEVal,orchestratorExecutorOpt:_agEffE,hybridOrchEnabled:!!_agHybOn,orchestratorPick:a.orchestratorPick,hasModelIcons:G,contextWindow:a.contextWindow,open:a.open,setIsOpen:a.setIsOpen,refreshModels:M,userStatus:a.userStatus,\ncustomModels:l,onAddCustomModel:a.onAddCustomModel,onEditCustomModel:a.onEditCustomModel,supportsCustomModels:E,showCustomModelHeader:F,isModelListLoading:I,emptyMessage:a.emptyMessage,hidePlanAndUsage:f,hideHeaderRefresh:g,bestOfNConfig:m,showModelQuota:h,isModePresetsActive:q}),[a.isCloudRemote,D,a.modelOptions,a.selectedModel,b,u,k,y,A,B,z,_agEVal,_agEffE,_agHybOn,a.orchestratorPick,G,a.contextWindow,a.open,a.setIsOpen,M,a.userStatus,l,a.onAddCustomModel,a.onEditCustomModel,E,F,I,a.emptyMessage,f,g,m,h,q]);return H.createElement(ivd,\n{isModePresetsActive:q,showModelQuota:h,open:a.open,isModelListLoading:I,serverConfig:p,selectedModel:a.selectedModel,modelOptions:a.modelOptions,customModels:l,groups:D,effortIndex:u,setSelectedModel:b},H.createElement(uvd.Provider,{value:d},a.children))};'
    )
    if wb_target in content:
        content = content.replace(wb_target, wb_repl, 1)
        modified = True
    else:
        print("[web-patch] WARNING: KHc pattern did not match in main.js", file=sys.stderr)

    # 3a2. tZd quota indicator must use effective Hybrid planner/executor options, not an
    #      exhausted native Orchestrator row, when Hybrid Orchestrator is ON.
    qqd_quota_target = (
        'V=y&&I?qbe(P,P?j_(P,l):void 0,z):void 0,Y=I?y?V&&V.remainingFraction<=\n'
        '0?ZO(P,Q?.useAICredits??!1,Q?.availableCredits,Q?.minimumCreditAmountForUsage,R,V):void 0:ZO(P,Q?.useAICredits??!1,Q?.availableCredits,Q?.minimumCreditAmountForUsage,R):void 0,W=I&&(y?V!==void 0&&V.remainingFraction<=0:!!Y);Y=W?Y:void 0;I=I&&(y?!W&&V!==void 0&&V.remainingFraction<.25:P?.quotaInfo!=void 0&&P.quotaInfo.remainingFraction>0&&P.quotaInfo.remainingFraction<.2);'
    )
    qqd_quota_repl = (
        '_agQS=P;if(_agHybOn&&G){var _agIsB=o=>!!(o&&((typeof o.modelId===\"string\"&&o.modelId.indexOf(\"agy-byok::\")===0)'
        '||(typeof o.value===\"number\"&&o.value>=2500&&o.value<=2650))),'
        '_agP=n.find(ma=>ma.value===L)??r,_agQ=[_agP,_agExecOpt].filter(Boolean);'
        'if(_agQ.length){var _agG=_agQ.find(o=>!_agIsB(o));_agQS=_agG||_agQ[0]||P}}'
        'V=y&&I?qbe(_agQS,_agQS?j_(_agQS,l):void 0,z):void 0,Y=I?y?V&&V.remainingFraction<=\n'
        '0?ZO(_agQS,Q?.useAICredits??!1,Q?.availableCredits,Q?.minimumCreditAmountForUsage,R,V):void 0:ZO(_agQS,Q?.useAICredits??!1,Q?.availableCredits,Q?.minimumCreditAmountForUsage,R):void 0,W=I&&(y?V!==void 0&&V.remainingFraction<=0:!!Y);Y=W?Y:void 0;I=I&&(y?!W&&V!==void 0&&V.remainingFraction<.25:_agQS?.quotaInfo!=void 0&&_agQS.quotaInfo.remainingFraction>0&&_agQS.quotaInfo.remainingFraction<.2);'
    )
    if qqd_quota_target in content:
        content = content.replace(qqd_quota_target, qqd_quota_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: tZd hybrid quota pattern did not match (target={qqd_quota_target[:80]!r})", file=sys.stderr)

    # 3a3. Composer send-guard (pWd I7a) must evaluate the effective Hybrid planner/executor
    #      pair: bypass exhausted native Orchestrator quota for BYOK pairs, honor Google quota
    #      (and AI credits) for mixed pairs, and unblock healthy Google + BYOK mixed pairs.
    pwd_pref_target = 'Ka=Nl(mj.USE_AI_CREDITS),Ia=N.get("currentWorkspace")?.workspaceUri,'
    pwd_pref_repl = (
        'Ka=Nl(mj.USE_AI_CREDITS),'
        '_agPm=Ml(mj.ORCHESTRATOR_MODEL,!0)??0,_agEm=Ml(mj.ORCHESTRATOR_EXECUTOR_MODEL,!0)??0,_agMo=Fl(JB),'
        'Ia=N.get("currentWorkspace")?.workspaceUri,'
    )
    pwd_wke_target = (
        'Ecb=(0,H.useMemo)(()=>q&&(dg||r)?!0:!(Ica?J9b(Ica,Da===void 0?pa.useAICredits:Ka,'
        'pa.availableCredits,pa.minimumCreditAmountForUsage):void 0)?.code,'
        '[q,dg,r,Ica,Da,Ka,pa.useAICredits,pa.availableCredits,pa.minimumCreditAmountForUsage])'
    )
    pwd_wke_repl = (
        'Ecb=(0,H.useMemo)(()=>{if(q&&(dg||r))return!0;try{var _hc=null;'
        'try{var _r=localStorage.getItem("agy_hybrid_orchestrator_v1");_hc=_r?JSON.parse(_r):null}catch(_){}'
        'var _byokOnly=typeof window!=="undefined"&&typeof window.__agIsByokOnlyMode==="function"&&window.__agIsByokOnlyMode()===!0,'
        '_isB=v=>typeof v==="number"&&v>=2500&&v<=2650,'
        '_isBO=o=>!!(o&&(_byokOnly||(typeof o.modelId==="string"&&(o.modelId.indexOf("agy-byok::")===0||/^(?:models\\/)?(?:prof_[A-Za-z0-9_-]+|local-huggingface)::/.test(o.modelId)))||_isB(o.value))),'
        '_hv=(_hc&&typeof _hc.enabled==="boolean")?_hc.enabled:((_agPm!==0&&_isB(_agPm))||(_agEm!==0&&_isB(_agEm))),'
        '_pc=Eb?.plannerConfig,'
        '_pm=_agPm!==0?_agPm:((typeof _pc?.planModel==="number"&&_pc.planModel!==Ica?.value)?_pc.planModel:0),'
        '_em=_agEm!==0?_agEm:((typeof _pc?.planExecuteConfig?.executionModel==="number")?_pc.planExecuteConfig.executionModel:_pm);'
        'if(_hv&&n_(Ica)){'
        'var _mo=Array.isArray(_agMo)?_agMo:[],'
        '_pO=_pm?_mo.find(o=>o&&o.value===_pm):void 0,'
        '_eO=_em?_mo.find(o=>o&&o.value===_em):void 0,'
        '_pB=(_pm!==0&&_isB(_pm))||_isBO(_pO),'
        '_eB=(_em!==0&&_isB(_em))||_isBO(_eO);'
        'if(_pB&&_eB)return!0;'
        'var _gOpts=[_pO,_eO].filter(o=>o&&!_isBO(o)&&!n_(o));'
        'if(_gOpts.length>0)return _gOpts.every(o=>!J9b(o,Da===void 0?pa.useAICredits:Ka,pa.availableCredits,pa.minimumCreditAmountForUsage)?.code);'
        'if(Ica&&(Ica.modelId==="gemini-pro-orchestrator-hybrid"||Ica.tagTitle==="Hybrid"))return!0'
        '}'
        '}catch(_){}return!(Ica?J9b(Ica,Da===void 0?pa.useAICredits:Ka,pa.availableCredits,pa.minimumCreditAmountForUsage):void 0)?.code},'
        '[q,dg,r,Ica,Da,Ka,pa.useAICredits,pa.availableCredits,pa.minimumCreditAmountForUsage,Eb,_agPm,_agEm,_agMo])'
    )
    if pwd_pref_target in content and pwd_wke_target in content:
        content = content.replace(pwd_pref_target, pwd_pref_repl, 1).replace(pwd_wke_target, pwd_wke_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: pWd hybrid send-guard pattern did not match (pref={pwd_pref_target in content}, wke={pwd_wke_target in content})", file=sys.stderr)

    # 3b. Patch tZd composer model pill to show Hybrid Planner -> Executor when active
    rld_ctx_target = 'var tbe=H.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {groups:g,selectedModel:h,bestOfNConfig:k,effortIndex:l,hideThinkingEffort:m,orchestratorPlanners:n,orchestratorExecutors:p,orchestratorPlannerIndex:q,orchestratorDefaultPlanner:r,orchestratorPick:t,contextWindow:u,hidePlanAndUsage:v,showModelQuota:x,isModePresetsActive:y}=p2()'
    rld_ctx_repl = 'var tbe=H.forwardRef(({suppressShortcutTooltip:a,tooltipNote:b,locked:c,...d},f)=>{var {groups:g,selectedModel:h,bestOfNConfig:k,effortIndex:l,hideThinkingEffort:m,orchestratorPlanners:n,orchestratorExecutors:p,orchestratorPlannerIndex:q,orchestratorDefaultPlanner:r,orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:t,contextWindow:u,hidePlanAndUsage:v,showModelQuota:x,isModePresetsActive:y}=p2()'
    rld_memo_target = 'else h&&(G?(xa="Orchestrator",na=K?"Default (Gemini Pro)":N?zYc(N,q,m):""):(ea=uYc(h,l),xa=m?j_(h,l):ea.name,ea.effort&&(ra=!0,m||(oa=k_(ea.effort,l,h)))));return{label:xa,tooltipContent:qa,effortLabel:oa,hasEffort:ra,plannerLabel:na,triggerIconDetails:pa}},[g,E,h,k,B,D,A.activeModeDefinition,l,m,F,G,q,K,N])'
    rld_memo_repl = 'else h&&(G?(xa=_agHybOn?"Hybrid":"Orchestrator",na=_agHybOn?(K?r:(n.find(ma=>ma.value===L)??r)):void 0,na=_agHybOn?((na?zYc(na,q,m):"Default")+(_agExecOpt?(" \u2192 "+zYc(_agExecOpt,l,m)):"")):(K?"Default (Gemini Pro)":N?zYc(N,q,m):"")):(ea=uYc(h,l),xa=m?j_(h,l):ea.name,ea.effort&&(ra=!0,m||(oa=k_(ea.effort,l,h)))));return{label:xa,tooltipContent:qa,effortLabel:oa,hasEffort:ra,plannerLabel:na,triggerIconDetails:pa}},[g,E,h,k,B,D,A.activeModeDefinition,l,m,F,G,q,K,N,L,n,r,_agExecOpt,_agHybOn])'
    if rld_ctx_target in content and rld_memo_target in content:
        content = content.replace(rld_ctx_target, rld_ctx_repl, 1).replace(rld_memo_target, rld_memo_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: tZd pattern did not match in main.js (ctx={rld_ctx_target in content}, memo={rld_memo_target in content})", file=sys.stderr)

    # 4. Update SZd Orchestrator row to reflect Hybrid ON/OFF and pass hybridMeta to LHc
    yld_ctx_target = '({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=p2()'
    yld_ctx_repl = '({model:a})=>{var {setSelectedModel:b,selectedModel:c,bestOfNConfig:d,effortIndex:f,hideThinkingEffort:g,orchestratorPlanners:h,orchestratorExecutors:k,orchestratorPlannerIndex:l,orchestratorDefaultPlanner:m,orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,isCloudRemote:_agIsCloud,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=p2()'
    yld_row_target = (
        'if(u.kind==="orchestrator"&&E){L=u.orchestratorActive;let aa=\nu.keptRow;R=chrome.i18n.getMessage("8115180886332208306");R=B?"Default (Gemini Pro)":M?zYc(M,l,g):R;X=()=>{E(z?"default":J.Model.UNSPECIFIED);b(aa)};return H.createElement(rM,{title:"Orchestrator"},H.createElement(sM,{selected:L,disabled:T,"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(aa)}},H.createElement(n2,{iconDetails:v,reserveSlot:p}),H.createElement("span",{ref:U,className:"shrink-0 text-sm text-left supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))]"},\n'
        '"Orchestrator"),H.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 overflow-x-clip text-ellipsis whitespace-nowrap supports-[text-box:trim-both_cap_alphabetic]:[text-box:trim-both_cap_alphabetic] supports-[text-box:trim-both_cap_alphabetic]:my-[max(0px,calc((1lh-1cap)/2))] opacity-70 text-sm"},R),A&&H.createElement(Cbe,{modelWarning:A}),H.createElement(q4,{option:T?a:Rbe()})),H.createElement(jM,{side:"right",align:"start",className:"min-w-56"},H.createElement(Avd,\n'
        '{rows:F,index:l,selected:L?M:void 0,defaultOption:y?{selected:L&&B,onPick:X}:void 0,defaultModelOption:S,onPick:fa=>{fa=fa.value;E((y?z&&fa===S?.value:fa===S?.value)?J.Model.UNSPECIFIED:fa);b(aa)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"})))}'
    )
    yld_row_repl = (
        'if(u.kind==="orchestrator"&&E){L=u.orchestratorActive;let aa=u.keptRow;let _agSynth=aa.modelId==="gemini-pro-orchestrator-hybrid"||aa.tagTitle==="Hybrid";if(_agSynth&&_agIsCloud)return H.createElement(kM,{"data-testid":"model-selector-orchestrator","data-model-label":"Hybrid Orchestrator",disabled:!0,className:"justify-between gap-2"},H.createElement("span",{className:"flex-1 min-w-0 text-sm text-left"},"Hybrid Orchestrator"),H.createElement("span",{className:"shrink-0 whitespace-nowrap"},H.createElement(q4,{option:{tagTitle:"Local / Desktop only",tagDescription:"Hybrid Orchestrator using Custom API Key models is unavailable on Cloud Remote."}})));if(_agSynth&&!_agHybOn)return H.createElement(kM,{"data-testid":"model-selector-orchestrator","data-model-label":"Hybrid Orchestrator",className:"justify-between gap-2",onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},H.createElement("span",{className:"flex-1 min-w-0 text-sm text-left"},"Hybrid Orchestrator"),H.createElement("span",{className:"shrink-0 whitespace-nowrap opacity-60 text-xs"},"Off \u2014 tap to enable"),H.createElement("span",{className:"shrink-0 whitespace-nowrap"},H.createElement(q4,{option:{tagTitle:"Off",tagDescription:"Enable Hybrid Orchestrator to pair Google Account & Custom API Key models"}})));let _agPlanOpt=M??S;let _agExecShown=_agHybOn?((_agExecVal&&_agExecVal!==J.Model.UNSPECIFIED?k.find(fa=>fa.value===_agExecVal):void 0)||_agDefExecOpt):void 0;R=chrome.i18n.getMessage("8115180886332208306");R=_agHybOn&&_agExecShown?((_agPlanOpt?zYc(_agPlanOpt,l,g):"Default")+" \u2192 "+zYc(_agExecShown,f,g)):(B?"Default (Gemini Pro)":M?zYc(M,l,g):R);let _agOrchBadge=T?a:(_agHybOn?{tagTitle:"Hybrid",tagDescription:"Hybrid Orchestrator pairing Google Account & Custom API Key"}:Rbe());let _agHybMeta={enabled:!!_agHybOn,isCloudRemote:!!_agIsCloud,plannerOpt:_agPlanOpt,executorOpt:_agExecShown,plannerLabel:_agPlanOpt?zYc(_agPlanOpt,l,g):"Default (Gemini Pro)",executorLabel:_agExecShown?zYc(_agExecShown,f,g):"Auto",executorGroupKey:_agExecShown?(f_(_agExecShown,f)??g_(_agExecShown,f)?.base):void 0};X=()=>{E(z?"default":J.Model.UNSPECIFIED);b(aa)};return H.createElement(rM,{title:_agHybOn?"Hybrid Orchestrator":"Orchestrator"},H.createElement(sM,{selected:L,disabled:T,\n'
        '"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator",onDesktopClick:()=>{b(aa)}},H.createElement(n2,{iconDetails:v,reserveSlot:p}),H.createElement("span",{ref:U,className:"shrink-0 text-sm text-left"},_agHybOn?"Hybrid":"Orchestrator"),H.createElement("span",{"data-testid":"model-selector-orchestrator-model",className:"min-w-0 flex-1 opacity-70 text-sm",title:R,style:{display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2",overflow:"hidden",overflowWrap:"anywhere"}},_agFmtModel(R,aa)),A&&H.createElement(Cbe,{modelWarning:A}),H.createElement(q4,{option:_agOrchBadge})),\n'
        'H.createElement(jM,{side:"right",align:"start",className:"min-w-56"},H.createElement(Avd,{rows:F,index:l,selected:L?M:void 0,defaultOption:y?{selected:L&&B,onPick:X}:void 0,defaultModelOption:S,hybridMeta:_agHybMeta,onPick:fa=>{fa=fa.value;E((y?z&&fa===S?.value:fa===S?.value)?J.Model.UNSPECIFIED:fa);b(aa)},submenuCollisionBoundary:"viewport",hideThinkingEffort:g,veKey:"v211"}),H.createElement(oM,null),H.createElement(kM,{onClick:()=>{window.__agOpenAiModelsModal?.(null,"orchestrator")}},H.createElement("span",{className:"text-xs text-primary"},_agHybOn?"Configure / Disable Hybrid Orchestrator\u2026":"Enable Hybrid Orchestrator\u2026"))))}'
    )
    if yld_ctx_target in content and yld_row_target in content:
        content = content.replace(yld_ctx_target, yld_ctx_repl, 1).replace(yld_row_target, yld_row_repl, 1)
        modified = True
    else:
        print(f"[web-patch] WARNING: SZd pattern did not match in main.js (ctx={yld_ctx_target in content}, row={yld_row_target in content})", file=sys.stderr)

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
        'applyFirst:[{runtimeGating:{host:[ej.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}}],'
    )
    sb_repl = (
        'sidebarComponent:{feature:{layout:"SIDEBAR",defaultCollapsed:!1,peekOnHover:!1,showWslLabel:!1},'
        'applyFirst:[{runtimeGating:{host:[ej.Extension]},feature:{layout:"RESPONSIVE",hideSidebar:!1,defaultCollapsed:!0}},'
        '{runtimeGating:{host:[ej.Web.Desktop]},feature:{/*__agDesktopPortraitPatch*/layout:"RESPONSIVE",hideSidebar:!1,'
        'defaultCollapsed:typeof window!=="undefined"&&window.innerWidth<768}}],'
    )
    if sb_target in content:
        content = content.replace(sb_target, sb_repl, 1)
        modified = True

    aux_target = (
        'auxPaneComponent:{feature:{location:"sidebar",\nbottomTerminalPanelEnabled:!1,'
        'overviewPanelMode:"full",overviewPanelHeader:a.overviewPanelHeader},applyAll:[{runtimeGating:{host:[ej.Extension]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},'
    )
    aux_repl = (
        'auxPaneComponent:{feature:{location:"sidebar",\nbottomTerminalPanelEnabled:!1,'
        'overviewPanelMode:"full",overviewPanelHeader:a.overviewPanelHeader},applyAll:[{runtimeGating:{host:[ej.Extension]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},'
        '{runtimeGating:{host:[ej.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}},'
    )
    if aux_target in content:
        content = content.replace(aux_target, aux_repl, 1)
        modified = True

    touch_target = 'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:aFc},feature:{enabled:!0}}]}'
    touch_repl = (
        'touchInput:{feature:{enabled:!1},applyFirst:[{runtimeGating:{host:aFc},feature:{enabled:!0}},'
        '{runtimeGating:{host:[ej.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}]}'
    )
    if touch_target in content:
        content = content.replace(touch_target, touch_repl, 1)
        modified = True

    yic_target = 'y=h.get("settingsNavigation")?.modalFullScreen===!0,'
    yic_repl = '_agNarrow=Kfc()<1,y=h.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow,'
    if yic_target in content:
        content = content.replace(yic_target, yic_repl, 1)
        modified = True

    uq_target = 'function hM({children:a,open:b,onOpenChange:c,onOpenChangeComplete:d,handle:f,ownsHighlight:g=!1,onHighlightExit:h,searchQuery:k,onSearchQueryChange:l}){var m=VL(),'
    uq_repl = 'function hM({children:a,open:b,onOpenChange:c,onOpenChangeComplete:d,handle:f,ownsHighlight:g=!1,onHighlightExit:h,searchQuery:k,onSearchQueryChange:l}){var _agNarrowMenu=Kfc()<2,m=VL()||(_agNarrowMenu&&UL()),'
    if uq_target in content:
        content = content.replace(uq_target, uq_repl, 1)
        modified = True

    vq_target = 'function iM({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=H.useContext(fM),k=VL();'
    vq_repl = 'function iM({asChild:a,children:b,openOnHover:c,delay:d,closeDelay:f,handle:g}){var h=H.useContext(fM),_agNarrowMenu=Kfc()<2,k=VL()||(_agNarrowMenu&&UL());'
    if vq_target in content:
        content = content.replace(vq_target, vq_repl, 1)
        modified = True

    mmd_target = 'var ace=["impression"],bce=({modelListFootnote:a,footerExtra:b})=>{var c=VL(),'
    mmd_repl = 'var ace=["impression"],bce=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=Kfc()<2,c=VL()||(_agNarrowMenu&&UL()),'
    if mmd_target in content:
        content = content.replace(mmd_target, mmd_repl, 1)
        modified = True

    gkd_target = 'H.createElement(jM,{side:b,align:"end",offset:6,className:"max-w-[calc(100vw-16px)]","data-testid":"permissions-menu",'
    gkd_repl = 'H.createElement(jM,{side:b,align:"end",offset:6,/*__agComposerMenusPatch*/finalFocus:!1,className:"max-w-[calc(100vw-16px)]","data-testid":"permissions-menu",'
    if gkd_target in content:
        content = content.replace(gkd_target, gkd_repl, 1)
        modified = True

    if modified and "__agDesktopPortraitPatch" in content and "__agComposerMenusPatch" in content:
        print("[web-patch] Successfully patched Desktop portrait UX (__agDesktopPortraitPatch)")
    else:
        print("[web-patch] WARNING: Desktop portrait UX patterns did not match in main.js", file=sys.stderr)
    return content, modified


def patch_customizations_store_bridge(content):
    """Expose live CustomizationsStore (cLc) on window.__agCustomizationsStore for Catalogue sync."""
    if "__agCustomizationsStorePatch" in content:
        print("[web-patch] Customizations store bridge already present in main.js")
        return content, False

    vuc_target = '[r]=(0,H.useState)(()=>new uQc(()=>q.current));DQc(r,b,g,c,void 0,k);'
    vuc_repl = (
        '[r]=(0,H.useState)(()=>new uQc(()=>q.current));DQc(r,b,g,c,void 0,k);'
        'var _agNav=zn();(0,H.useEffect)(()=>{var _api={/*__agCustomizationsStorePatch*/'
        'getState:()=>r.state.getState(),'
        'subscribe:fn=>{if(typeof fn!=="function")return()=>{};var d=r.state.onDidChange(fn);return()=>{try{d&&d.dispose&&d.dispose()}catch(_){}}},'
        'refresh:async()=>{try{q.current?.onMutationSuccess?.()}catch(_){}try{await r.refresh()}catch(_){}try{await r.refreshSkills()}catch(_){}},'
        'togglePlugin:(pl,en)=>r.togglePlugin(pl,en),'
        'uninstallPlugin:id=>r.uninstallPlugin(id),'
        'uninstallSkill:id=>r.uninstallSkill(id),'
        'getPluginId:pl=>{try{return FY(pl)}catch(_){return pl?.name||""}},'
        'getSkillId:sk=>{try{return SY(sk)}catch(_){return""}},'
        'navigateToInstalled:()=>{try{_agNav({to:"/customizations/installed"});return!0}catch(_){return!1}},'
        'navigateToPlugin:id=>{try{if(!id)return!1;_agNav({to:"/customizations/plugins/$pluginId",params:{pluginId:String(id)}});return!0}catch(_){return!1}}};'
        'window.__agCustomizationsStore=_api;try{window.dispatchEvent(new CustomEvent("agy:customizations-store-ready"))}catch(_){}'
        'return()=>{if(window.__agCustomizationsStore===_api)delete window.__agCustomizationsStore}},[r,_agNav]);'
    )
    if vuc_target not in content:
        vuc_target = '[r]=(0,H.useState)(()=>new cLc(()=>q.current));D3c(r,b,g,c,void 0,k);'
        vuc_repl = vuc_repl.replace('uQc', 'cLc').replace('DQc', 'D3c').replace('zn()', 'ln()').replace('FY(', 'TV(').replace('SY(', 'cW(')
    if vuc_target not in content:
        print("[web-patch] WARNING: Customizations store bridge pattern did not match in main.js", file=sys.stderr)
        return content, False

    content = content.replace(vuc_target, vuc_repl, 1)
    print("[web-patch] Successfully patched Customizations store bridge (__agCustomizationsStorePatch)")
    return content, True


def patch_external_file_open(content):
    """Add native Android 'Install .apk' / 'Open with App' button to unpreviewable and >20MB file views (cyd, TNd) while preserving Reveal."""
    if "__agOpenExternalFilePatch" in content and "__agOpenLargeFilePatch" in content:
        print("[web-patch] External file open patch already present in main.js")
        return content, False

    modified = False

    if "__agOpenExternalFilePatch" not in content:
        target = (
            'var UXd=({message:a,url:b,onDownload:c,revealAction:d,fileUri:f,testId:g})=>{'
            'f=f?.split("/").pop()??"file";'
            'return H.createElement("div",{"data-testid":g,className:"flex h-full w-full flex-col items-center justify-center gap-2 opacity-80"},'
            'H.createElement("span",null,a),'
            'H.createElement("div",{className:"flex flex-wrap items-center justify-center gap-3"},'
            'c?H.createElement(TXd,{onDownload:c,fileName:f}):'
            'b?H.createElement("a",{href:b,download:f,className:"underline",target:"_blank",rel:"noreferrer",onClick:()=>\n{}},chrome.i18n.getMessage("2405174773912280523",[f])):'
            'H.createElement("span",null,f),'
            'd&&H.createElement(TH,{type:"button",variant:"secondary",size:"sm",icon:H.createElement(NXd,{size:16}),onClick:d.reveal,"data-testid":`${g}-reveal`},d.label)))}'
        )
        repl = (
            'var UXd=({message:a,url:b,onDownload:c,revealAction:d,fileUri:f,testId:g})=>{'
            '/*__agOpenExternalFilePatch*/'
            'var _raw=f;f=f?.split("/").pop()??"file";try{f=decodeURIComponent(f)}catch(_){}'
            'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _raw==="string"&&(_raw.startsWith("file://")||_raw.startsWith("/")),'
            '_isApk=/\\.apk$/i.test(f);'
            'return H.createElement("div",{"data-testid":g,className:"flex h-full w-full flex-col items-center justify-center gap-2"},'
            'H.createElement("span",{className:"opacity-80"},a),'
            '_canOpen?H.createElement("button",{type:"button",className:"px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_raw)}},_isApk?"Install "+f:"Open "+f+" with App"):null,'
            'H.createElement("div",{className:"flex flex-wrap items-center justify-center gap-3 opacity-80"},'
            'c?H.createElement(TXd,{onDownload:c,fileName:f}):'
            'b?H.createElement("a",{href:b,download:f,className:"underline",target:"_blank",rel:"noreferrer",onClick:()=>\n{}},chrome.i18n.getMessage("2405174773912280523",[f])):'
            'H.createElement("span",null,f),'
            'd&&H.createElement(TH,{type:"button",variant:"secondary",size:"sm",icon:H.createElement(NXd,{size:16}),onClick:d.reveal,"data-testid":`${g}-reveal`},d.label)))}'
        )
        if target in content:
            content = content.replace(target, repl, 1)
            modified = True
        else:
            print("[web-patch] WARNING: External file open pattern (cyd) did not match in main.js", file=sys.stderr)

    if "__agOpenLargeFilePatch" not in content:
        c1_target = 'H.createElement(wve,{fileContents:t,\ncustomNotFoundView:f,onReveal:Y?.reveal,revealLabel:Y?.label,onResumeVm:()=>{z()},resumingVm:A})'
        c1_repl = 'H.createElement(wve,{fileContents:t,fileUri:a,\ncustomNotFoundView:f,onReveal:Y?.reveal,revealLabel:Y?.label,onResumeVm:()=>{z()},resumingVm:A})'
        c2_target = 'H.createElement(wve,{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},onReveal:f,revealLabel:g,onResumeVm:p,resumingVm:l})'
        c2_repl = 'H.createElement(wve,{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},fileUri:a,onReveal:f,revealLabel:g,onResumeVm:p,resumingVm:l})'
        z_sig_target = 'var wve=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1})=>{'
        z_sig_repl = (
            'var wve=({fileContents:a,customNotFoundView:b,onReveal:c,revealLabel:d,onResumeVm:f,resumingVm:g=!1,fileUri:_u})=>{'
            '/*__agOpenLargeFilePatch*/'
            'var _fn=_u?.split("/").pop()??"file";try{_fn=decodeURIComponent(_fn)}catch(_){}'
            'var _canOpen=typeof window!=="undefined"&&window.Android&&typeof window.Android.openLocalFile==="function"&&typeof _u==="string"&&(_u.startsWith("file://")||_u.startsWith("/")),'
            '_isApk=/\\.apk$/i.test(_fn);'
        )
        z_body_target = 'a.type==="error"&&a.error&&H.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},a.error),c&&H.createElement(TH,{variant:"secondary",size:"sm",icon:H.createElement(NXd,{size:16}),onClick:c,className:"mt-4"},d)'
        z_body_repl = (
            'a.type==="error"&&a.error&&H.createElement("p",{className:" text-secondary-foreground mt-4 max-w-full px-16"},a.error),'
            '_canOpen&&H.createElement("button",{type:"button",className:"mt-4 px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer",onClick:()=>{window.Android.openLocalFile(window.__AG_NATIVE_BRIDGE_TOKEN__||"",_u)}},_isApk?"Install "+_fn:"Open "+_fn+" with App"),'
            'c&&H.createElement(TH,{variant:"secondary",size:"sm",icon:H.createElement(NXd,{size:16}),onClick:c,className:"mt-4"},d)'
        )
        if z_sig_target in content and z_body_target in content and c1_target in content and c2_target in content:
            content = content.replace(z_sig_target, z_sig_repl, 1).replace(z_body_target, z_body_repl, 1)
            content = content.replace(c1_target, c1_repl, 1)
            content = content.replace(c2_target, c2_repl, 1)
            modified = True
        else:
            print(
                f"[web-patch] WARNING: Large file open patterns (TNd) did not match in main.js "
                f"(sig={z_sig_target in content}, body={z_body_target in content}, "
                f"c1={c1_target in content}, c2={c2_target in content})",
                file=sys.stderr,
            )

    if modified:
        print("[web-patch] Successfully patched External/Large file open (__agOpenExternalFilePatch / __agOpenLargeFilePatch)")
    return content, modified


def patch_overview_browser_launcher(content):
    """Expose native Android AgentBrowserActivity launcher in the Overview panel (v2.41.0 Browser launcher)."""
    if "__agOverviewBrowserPatch" in content:
        print("[web-patch] Overview Browser launcher patch already present in main.js")
        return content, False

    vis_target = 'K=xr("customView",K)&&!(!k||!k.showInOverviewPanel);var R=L&&(M||N.length>\n0);M=t||E||P||Q||K||R;'
    vis_repl = (
        'K=xr("customView",K)&&!(!k||!k.showInOverviewPanel);'
        'var _agBrw=!k&&typeof window!=="undefined"&&typeof window.Android?.openAgentBrowser==="function",'
        'R=L&&(M||N.length>\n0);M=t||E||P||Q||K||R||_agBrw;'
    )
    row_target = 'K&&k&&H.createElement(I0,{testId:"overview-panel-row-browser",icon:"language",label:k.paneTitle,onClick:X}),'
    row_repl = (
        'K&&k?H.createElement(I0,{testId:"overview-panel-row-browser",icon:"language",label:k.paneTitle,onClick:X}):'
        '(_agBrw?H.createElement(I0,{testId:"overview-panel-row-browser",icon:"language",label:/*__agOverviewBrowserPatch*/MBc(),'
        'onClick:()=>{l("overview_panel_new_browser_click");try{window.Android.openAgentBrowser(window.__AG_NATIVE_BRIDGE_TOKEN__||"")}catch(_){}c?.()}}):null),'
    )
    if vis_target not in content or row_target not in content:
        print(
            f"[web-patch] WARNING: Overview Browser launcher patterns did not match "
            f"(vis={vis_target in content}, row={row_target in content})",
            file=sys.stderr,
        )
        return content, False

    content = content.replace(vis_target, vis_repl, 1).replace(row_target, row_repl, 1)
    print("[web-patch] Successfully patched Overview Browser launcher (__agOverviewBrowserPatch)")
    return content, True


def patch_i18n_catalog_path(content):
    """Strip /generated from aRe() basePrefix when main.js is loaded from ./generated/main.js so /i18n/<locale>.json resolves."""
    if "__agI18nCatalogPathPatch" in content:
        print("[web-patch] i18n catalog path patch already present in main.js")
        return content, False

    target = 'let q=n.pathname.slice(0,-8);if(!q.startsWith("//")){var f={basePrefix:p?q:`${n.origin}${q}`,versionParam:n.searchParams.get("v")};break a}'
    repl = 'let q=n.pathname.slice(0,-8);if(q.endsWith("/generated"))q=q.slice(0,-10);/*__agI18nCatalogPathPatch*/if(!q.startsWith("//")){var f={basePrefix:p?q:`${n.origin}${q}`,versionParam:n.searchParams.get("v")};break a}'
    if target not in content:
        print("[web-patch] WARNING: i18n catalog path pattern (aRe) did not match in main.js", file=sys.stderr)
        return content, False

    content = content.replace(target, repl, 1)
    print("[web-patch] Successfully patched i18n catalog path (__agI18nCatalogPathPatch)")
    return content, True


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
        'function iFd(){var a=vo();return(0,H.useCallback)((b,c)=>{var d=gFd(b);'
        'if(!d)return b=chrome.i18n.getMessage("1163139018942583340"),a({tag:"side-question-composer-unavailable",'
        'title:b}),!1;'
        'b=d._rootElement;var f=b!==null&&b.contains(document.activeElement);'
        'Sed(d,()=>{b7a(d,c,{skipDomSelection:!f})});return!0},[a])};'
    )
    # Delegate to upstream Red/Sed occluded draft sync when registered (v2.40.0+),
    # fall back to Redux inputDrafts persistence otherwise, and always close the
    # stacked/popover sheet or unmaximize the aux pane to reveal the main composer.
    repl = (
        'function iFd(){/*__agSideQuestionInsertPatch*/var a=vo(),_st=tl(),_cl=E_(),_ps=MO(),_pr=B$c();'
        'return(0,H.useCallback)((b,c)=>{var _cid=b,_ref,d;a:{if(d=E3.get(b)){d=Array.from(d);'
        'for(var _i=d.length-1;_i>=0;_i--){let _ed=d[_i].current?.lexicalRef.current;if(_ed){_ref=d[_i].current;d=_ed;break a}}}'
        'd=gFd(b)}if(!d)return b=chrome.i18n.getMessage("1163139018942583340"),a({tag:"side-question-composer-unavailable",'
        'title:b}),!1;'
        'b=d._rootElement;var f=b!==null&&b.contains(document.activeElement);'
        'if(Red.has(d)){Sed(d,()=>{b7a(d,c,{skipDomSelection:!f})})}else{'
        'var _occ=_pr==="stacked"||_pr==="popover"||_pr==="maximized",'
        '_prev=_occ?_st.getState()?.inputDrafts?.drafts?.[_cid]:void 0;'
        'if(_occ){try{_prev?.editorStateJson?.root?.children?.length?'
        'd.setEditorState(Jt(d,_prev.editorStateJson),{tag:"input-draft-sync"}):'
        'oy(d,{discrete:!0,skipDomSelection:!0,tag:"input-draft-sync"})}catch(_){}}'
        'b7a(d,c,{skipDomSelection:!f});'
        'if(_occ){try{var _json=gy(d.getEditorState().toJSON()),'
        '_media=_prev?.media??Ted(_ref?.getMediaAttachments?.()??[]);'
        '_st.dispatch(v7a({scope:_cid,draft:{editorStateJson:_json,media:_media}}))}catch(_){}}}'
        '_pr==="stacked"||_pr==="popover"?_ps&&_cl(_ps):_pr==="maximized"&&_st.dispatch(JKa(!1));'
        'return!0},[a,_st,_cl,_ps,_pr])};'
    )
    target_v242 = (
        'function $3d(){var a=Oo();return(0,H.useCallback)((b,c)=>{var d=Y3d(b);'
        'if(!d)return b=chrome.i18n.getMessage("1163139018942583340"),a({tag:"side-question-composer-unavailable",'
        'title:b}),!1;'
        'b=d._rootElement;var f=b!==null&&b.contains(document.activeElement);'
        'HHd(d,()=>{L7a(d,c,{skipDomSelection:!f})});return!0},[a])};'
    )
    repl_v242 = (
        'function $3d(){/*__agSideQuestionInsertPatch*/var a=Oo(),_st=Dl(),_cl=S2(),_ps=pQ(),_pr=xGd();'
        'return(0,H.useCallback)((b,c)=>{var _cid=b,_ref,d;a:{if(d=X3d.get(b)){d=Array.from(d);'
        'for(var _i=d.length-1;_i>=0;_i--){let _ed=d[_i].current?.lexicalRef.current;if(_ed){_ref=d[_i].current;d=_ed;break a}}}'
        'd=Y3d(b)}if(!d)return b=chrome.i18n.getMessage("1163139018942583340"),a({tag:"side-question-composer-unavailable",'
        'title:b}),!1;'
        'b=d._rootElement;var f=b!==null&&b.contains(document.activeElement);'
        'if(GHd.has(d)){HHd(d,()=>{L7a(d,c,{skipDomSelection:!f})})}else{'
        'var _occ=_pr==="stacked"||_pr==="popover"||_pr==="maximized",'
        '_prev=_occ?_st.getState()?.inputDrafts?.drafts?.[_cid]:void 0;'
        'if(_occ){try{_prev?.editorStateJson?.root?.children?.length?'
        'd.setEditorState(nu(d,_prev.editorStateJson),{tag:"input-draft-sync"}):'
        'Yy(d,{discrete:!0,skipDomSelection:!0,tag:"input-draft-sync"})}catch(_){}}'
        'L7a(d,c,{skipDomSelection:!f});'
        'if(_occ){try{var _json=Py(d.getEditorState().toJSON()),'
        '_media=_prev?.media??IHd(_ref?.getMediaAttachments?.()??[]);'
        '_st.dispatch(i8a({scope:_cid,draft:{editorStateJson:_json,media:_media}}))}catch(_){}}}'
        '_pr==="stacked"||_pr==="popover"?_ps&&_cl(_ps):_pr==="maximized"&&_st.dispatch(dLa(!1));'
        'return!0},[a,_st,_cl,_ps,_pr])};'
    )
    if target_v242 in content:
        content = content.replace(target_v242, repl_v242, 1)
        print("[web-patch] Successfully patched Side Question insert (__agSideQuestionInsertPatch)")
        return content, True
    if target not in content:
        print("[web-patch] WARNING: Side Question insert pattern (iFd) did not match in main.js", file=sys.stderr)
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
        'var PBe=1/3;function QBe(a,b){if(!(a<b.left+24||a>b.right-24)){var c=b.width*PBe;if(a<=b.left+c)return"left";if(a>=b.right-c)return"right"}}\n'
        'function RBe(a){var b=tk(a),c=(0,H.useRef)(null),d=(0,H.useRef)(null),f=(0,H.useCallback)(()=>{d.current!==null&&(clearTimeout(d.current),d.current=null)},[]),g=(0,H.useCallback)(()=>{f();c.current?.();c.current=null},[f]);(0,H.useEffect)(()=>()=>{g()},[g]);var h=(0,H.useCallback)(k=>{g();if(k.touches.length===1){var l=k.touches[0],m=k.currentTarget,n=l.target??k.target;if(n instanceof Element&&m.contains(n)&&(k=m.getBoundingClientRect(),!(k.width<=0))){var p=QBe(l.clientX,k);if(p&&(k=b.current[p])&&\n'
        '!n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\')){var q=k.isOpen,r=q?p:p==="left"?"right":"left",t=r==="left"?-1:1,u=m.ownerDocument.defaultView??window,v=performance.now(),x=l.clientX,y=l.clientY,A=x,C=0,z=0,B=!1,D=!1,E=[{x,time:v}],F=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier&&T.target===l.target)return T}},G=()=>{var R=(A-x)*t;if(R>=64&&z-R<=24)return!0;if(C!==t)return!1;for(var S=performance.now();E.length>\n'
        '1&&S-E[0].time>120;)E.shift();var T=E[0];S-=T.time;T=(A-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},I=()=>{var R=b.current[p];R&&R.isOpen===q&&R.setOpen(!q)},M=()=>{D=!0;d.current=null;I()},K=R=>{var S=performance.now(),T=R-A;T!==0&&(C=T>0?1:-1);A=R;E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();z=Math.max(z,(R-x)*t)},L=R=>{var S=R.touches.length===1?F(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();\n'
        'else{if(!B){var T=S.clientX-x,U=S.clientY-y;if(Math.hypot(T,U)<11){performance.now()-v>450?g():T*t>0&&K(S.clientX);return}if(!(T=performance.now()-v>450||Math.abs(T)<=2*Math.abs(U)||(T<0?"left":"right")!==r||R.defaultPrevented))a:{for(T=n;T&&T!==m;T=T.parentElement){var X=window.getComputedStyle(T);if(X.touchAction!=="auto"&&X.touchAction!=="manipulation"&&!/pan-(x|left|right)/.test(X.touchAction)){T=!0;break a}if(T instanceof HTMLElement&&(X.overflowX==="auto"||X.overflowX==="scroll")){U=T.scrollWidth-\n'
        'T.clientWidth;var Z=X.direction==="rtl";X=Z?-U:0;Z=Z?0:U;if(U>1&&(r==="left"?T.scrollLeft<Z-1:T.scrollLeft>X+1)){T=!0;break a}}}T=!1}if(T){g();return}B=!0}R.cancelable&&R.preventDefault();K(S.clientX);R=(A-x)*t;R>=64&&z-R<=24?d.current===null&&(d.current=setTimeout(M,220)):f()}else g()},N=R=>{if(!F(R.touches)&&(g(),!D&&B)){var S=F(R.changedTouches);!S&&R.changedTouches.length>0||(S&&(S.clientX-A)*t>0&&K(S.clientX),G()&&I())}},P=R=>{F(R.touches)||g()},Q=()=>{D||g()};u.addEventListener("touchmove",\n'
        'L,{passive:!1});u.addEventListener("touchend",N);u.addEventListener("touchcancel",P);u.addEventListener("contextmenu",Q,!0);c.current=()=>{u.removeEventListener("touchmove",L);u.removeEventListener("touchend",N);u.removeEventListener("touchcancel",P);u.removeEventListener("contextmenu",Q,!0)}}}}},[f,g,b]);return a.left||a.right?h:void 0};'
    )
    # Resolve target side from swipe direction rather than edge thirds so swipes work from anywhere
    # across the screen interior while excluding the 24px outer strips to avoid Android system back.
    wzd_repl = (
        'var PBe=1/3;function QBe(a,b,c,d){var f=c.left&&(c.left.isOpen?d==="left":d==="right"),'
        'g=c.right&&(c.right.isOpen?d==="right":d==="left");'
        'return f&&g?a<b.left+b.width/2?"left":"right":f?"left":g?"right":void 0}\n'
        'function RBe(a){/*__agDesktopSwipePatch*/var b=tk(a),c=(0,H.useRef)(null),d=(0,H.useRef)(null),'
        'f=(0,H.useCallback)(()=>{d.current!==null&&(clearTimeout(d.current),d.current=null)},[]),'
        'g=(0,H.useCallback)(()=>{f();c.current?.();c.current=null},[f]);'
        '(0,H.useEffect)(()=>()=>{g()},[g]);'
        '(0,H.useEffect)(()=>{if(typeof window==="undefined"||typeof window.addEventListener!=="function")return;'
        'var _om=k=>{if(k?.data?.type==="__ag_sidecar_swipe"&&k.data.direction==="right"&&'
        'typeof k.origin==="string"&&/^https?:\\/\\/(localhost|127\\.0\\.0\\.1)(:\\d+)?$/i.test(k.origin)){'
        'var _r=b.current.right;_r&&_r.isOpen&&_r.setOpen(!1)}};'
        'window.addEventListener("message",_om);return()=>{window.removeEventListener("message",_om)}},[b]);'
        'var h=(0,H.useCallback)(k=>{g();if(k.touches.length===1){var l=k.touches[0],m=k.currentTarget,n=l.target??k.target;'
        'n instanceof Element||(n=n?.parentElement);'
        'if(n instanceof Element&&m.contains(n)&&(k=m.getBoundingClientRect(),!(k.width<=0))){'
        'var _doc=m.ownerDocument;'
        'if(!(l.clientX<k.left+24||l.clientX>k.right-24)&&(b.current.left||b.current.right)&&'
        '!n.closest(\'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="slider"]\')&&'
        '!(_doc&&_doc.querySelector(\'.agy-picker-backdrop,.agy-remote-backdrop,.agy-ga-backdrop,.agy-cat-backdrop,.agy-ai-backdrop,[role="dialog"][data-state="open"],[role="dialog"][data-open],[role="alertdialog"][data-state="open"],[role="alertdialog"][data-open],[role="menu"][data-open],[data-radix-popper-content-wrapper],[data-bottom-sheet-popup]\'))){'
        'var p=void 0,q=!1,r="",t=0,_rc=k,v=_doc?.defaultView??window,u=performance.now(),'
        'x=l.clientX,y=l.clientY,z=x,A=0,B=0,C=!1,D=!1,E=[{x,time:u}],'
        'F=R=>{for(let S=0;S<R.length;S++){let T=R[S];if(T.identifier===l.identifier&&T.target===l.target)return T}},'
        'I=()=>{var R=(z-x)*t;if(R>=64&&B-R<=24)return!0;if(A!==t)return!1;'
        'for(var S=performance.now();E.length>1&&S-E[0].time>120;)E.shift();'
        'var T=E[0];S-=T.time;T=(z-T.x)*t;return R>=48&&T>=48&&S>=16&&T/S>=.5},'
        'K=()=>{var R=p?b.current[p]:void 0;R&&R.isOpen===q&&R.setOpen(!q)},'
        'J=()=>{D=!0;d.current=null;K()},'
        'M=R=>{var S=performance.now(),T=R-z;T!==0&&(A=T>0?1:-1);z=R;'
        'E.length===1&&Math.abs(R-x)<=22&&(E[0].time=Math.max(E[0].time,S-16));'
        'for(E.push({x:R,time:S});E.length>2&&S-E[0].time>120;)E.shift();B=Math.max(B,(R-x)*t)},'
        'N=R=>{var S=R.touches.length===1?F(R.touches):void 0;if(S)if(D)R.cancelable&&R.preventDefault();'
        'else{if(!C){var T=S.clientX-x,W=S.clientY-y;'
        'if(Math.hypot(T,W)<11){performance.now()-u>450&&g();return}'
        'var _dir=T<0?"left":"right",_side=QBe(x,_rc,b.current,_dir),_cfg=_side?b.current[_side]:void 0;'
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
        'O=R=>{if(!F(R.touches)&&(g(),!D&&C)){var S=F(R.changedTouches);'
        '!S&&R.changedTouches.length>0||(S&&(S.clientX-z)*t>0&&M(S.clientX),I()&&K())}},'
        'Q=R=>{F(R.touches)||g()},P=()=>{D||g()};'
        'v.addEventListener("touchmove",N,{passive:!1});v.addEventListener("touchend",O);'
        'v.addEventListener("touchcancel",Q);v.addEventListener("contextmenu",P,!0);'
        'c.current=()=>{v.removeEventListener("touchmove",N);v.removeEventListener("touchend",O);'
        'v.removeEventListener("touchcancel",Q);v.removeEventListener("contextmenu",P,!0)}}}}},[f,g,b]);'
        'return a.left||a.right?h:void 0};'
    )

    cd_target = 'Jb=RBe({left:!y||E||ka&&!k?void 0:{isOpen:k,setOpen:Pb},right:!(y&&ia&&Wa)||Ja||W&&k?void 0:{isOpen:aa,setOpen:Bb}})'
    cd_repl = 'Jb=RBe({left:!y||E||(ka||Ja&&aa)&&!k?void 0:{isOpen:k,setOpen:Pb},right:!(y&&ia&&Wa)||W&&k?void 0:{isOpen:aa,setOpen:Bb}})'

    kd_target = (
        'H.createElement("div",{className:"absolute inset-0 bg-black/25 z-[5999] transition-opacity duration-300 motion-reduce:transition-none",'
        'style:{opacity:b?0:1,pointerEvents:b?"none":"auto"},onClick:()=>{var f=d();f&&c(js({panelScope:f,isOpen:!1}))}})'
    )
    kd_repl = (
        'H.createElement("div",{"data-testid":"side-panel-popover-backdrop",'
        'className:"absolute inset-0 bg-black/25 z-[5999] transition-opacity duration-300 motion-reduce:transition-none",'
        'style:{opacity:b?0:1,pointerEvents:b?"none":"auto"},onClick:()=>{var f=d();f&&c(js({panelScope:f,isOpen:!1}))}})'
    )

    if wzd_target not in content or cd_target not in content or kd_target not in content:
        print(
            f"[web-patch] WARNING: Desktop swipe patterns did not match in main.js "
            f"(Wqe={wzd_target in content}, uc={cd_target in content}, kd={kd_target in content})",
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
        'function vBd(){var a=Fl(XD),b=Fl(YD),c=Fl(ZD),d=Fl(aE),f=JSON.stringify([a,b,c,d]),[g,h]=(0,H.useState)(null);'
        'a=g===f;b=Ezd();c=chrome.i18n.getMessage("4443708753465469855");return H.createElement(H.Fragment,null,'
        'H.createElement("div",{className:"h-12 w-full bg-background flex items-center px-16 shrink-0 z-20"},'
        'H.createElement("div",{className:"flex items-center gap-1.5 select-none"},'
        'b.map((k,l,m)=>H.createElement(H.Fragment,{key:`${l}-${k}`},'
        'H.createElement("span",{className:"text-sm font-medium text-muted-foreground"},\nk),'
        'l<m.length-1&&H.createElement(Ix,{name:"chevron_right",size:14,className:"text-muted-foreground/60 shrink-0"}))))),'
        'H.createElement("button",{onClick:()=>{h(f)},className:"absolute top-2 left-4 z-30 p-1.5 rounded-md hover:bg-muted text-muted-foreground hover:text-foreground transition-colors","aria-label":c},'
        'H.createElement(Ix,{name:"menu",size:20})),'
        'a&&H.createElement(H.Fragment,null,'
        'H.createElement("div",{className:"absolute inset-0 bg-black/45 z-40 transition-opacity animate-in fade-in",onClick:()=>\n{h(null)}}),'
        'H.createElement("div",{className:"surface-opaque absolute left-0 top-0 bottom-0 w-[240px] bg-sidebar z-50 shadow-2xl flex flex-col animate-in slide-in-from-left duration-200"},'
        'H.createElement("div",{className:"flex justify-end items-center px-4 py-2"},'
        'H.createElement("button",{onClick:()=>{h(null)},className:"p-1 rounded hover:bg-muted text-muted-foreground hover:text-foreground"},'
        'H.createElement(Ix,{name:"close",size:16}))),'
        'H.createElement("div",{className:"flex-1 overflow-hidden min-h-0"},\nH.createElement(uBd,null)))))};'
    )

    dtc_repl = (
        'function vBd(){/*__agSettingsMenuSwipePatch*/var a=Fl(XD),b=Fl(YD),c=Fl(ZD),d=Fl(aE),f=JSON.stringify([a,b,c,d]),[g,h]=(0,H.useState)(null);'
        'a=g===f;b=Ezd();c=chrome.i18n.getMessage("4443708753465469855");'
        'var _hr=(0,H.useRef)(null),_sr=(0,H.useRef)({open:a,key:f});_sr.current={open:a,key:f};'
        '(0,H.useEffect)(()=>{var _root=_hr.current?.parentElement;if(!_root)return;'
        'var _cl=null,_tm=null,'
        '_ct=()=>{_tm!==null&&(clearTimeout(_tm),_tm=null)},'
        '_rst=()=>{_ct();_cl?.();_cl=null},'
        '_onS=k=>{_rst();if(!k.touches||k.touches.length!==1)return;'
        'var l=k.touches[0],n=l.target??k.target;n instanceof Element||(n=n?.parentElement);'
        'if(!(n instanceof Element&&_root.contains(n)))return;'
        'var _rc=_root.getBoundingClientRect();if(_rc.width<=0)return;'
        'var _onBtn=!!n.closest(\'[data-testid="open-settings-menu-btn"],[aria-label="Open settings menu"]\');'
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
        'return H.createElement(H.Fragment,null,'
        'H.createElement("div",{ref:_hr,className:"h-12 w-full bg-background flex items-center px-16 shrink-0 z-20"},'
        'H.createElement("div",{className:"flex items-center gap-1.5 select-none"},'
        'b.map((k,l,m)=>H.createElement(H.Fragment,{key:`${l}-${k}`},'
        'H.createElement("span",{className:"text-sm font-medium text-muted-foreground"},\nk),'
        'l<m.length-1&&H.createElement(Ix,{name:"chevron_right",size:14,className:"text-muted-foreground/60 shrink-0"}))))),'
        'H.createElement("button",{"data-testid":"open-settings-menu-btn",onClick:()=>{h(f)},className:"absolute top-2 left-4 z-30 p-1.5 rounded-md hover:bg-muted text-muted-foreground hover:text-foreground transition-colors","aria-label":c},'
        'H.createElement(Ix,{name:"menu",size:20})),'
        'a&&H.createElement(H.Fragment,null,'
        'H.createElement("div",{"data-testid":"settings-menu-backdrop",className:"absolute inset-0 bg-black/45 z-40 transition-opacity animate-in fade-in",onClick:()=>\n{h(null)}}),'
        'H.createElement("div",{"data-testid":"settings-menu-drawer",className:"surface-opaque absolute left-0 top-0 bottom-0 w-[240px] bg-sidebar z-50 shadow-2xl flex flex-col animate-in slide-in-from-left duration-200"},'
        'H.createElement("div",{className:"flex justify-end items-center px-4 py-2"},'
        'H.createElement("button",{onClick:()=>{h(null)},className:"p-1 rounded hover:bg-muted text-muted-foreground hover:text-foreground"},'
        'H.createElement(Ix,{name:"close",size:16}))),'
        'H.createElement("div",{className:"flex-1 overflow-hidden min-h-0"},\nH.createElement(uBd,null)))))};'
    )

    if dtc_target not in content:
        print("[web-patch] WARNING: Settings menu pattern (PRc) did not match in main.js", file=sys.stderr)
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
        'useAutoResize(a,b,c){(0,H.useEffect)(()=>{if(a&&b){var d=new eFc;a.loadAddon(d);'
        'var f=new ResizeObserver(g=>{if(g&&g.length!==0&&(g=dFc(d))&&g.cols>0&&g.rows>0){'
        'let h=dFc(d);h&&d._terminal&&!isNaN(h.cols)&&!isNaN(h.rows)&&'
        '(g=d._terminal._core,d._terminal.rows!==h.rows||d._terminal.cols!==h.cols)&&'
        '(g._renderService.clear(),d._terminal.resize(h.cols,h.rows));\n'
        'a.cols>0&&a.rows>0&&c(a.cols,a.rows)}});f.observe(b);return()=>{f.disconnect();d.dispose()}}},[a,b,c])}'
    )
    resize_repl = (
        'useAutoResize(a,b,c){(0,H.useEffect)(()=>{if(a&&b){/*__agTerminalMobilePatch*/var d=new eFc;a.loadAddon(d);'
        'var _fit=()=>{try{if(!b.isConnected)return;var _r=b.getBoundingClientRect();'
        'if(!_r||_r.width<80||_r.height<32)return;'
        'var _cs=window.getComputedStyle?window.getComputedStyle(b):null;'
        'if(_cs&&(_cs.display==="none"||_cs.visibility==="hidden"))return;'
        'var _h=dFc(d);if(!_h||!d._terminal||isNaN(_h.cols)||isNaN(_h.rows)||_h.cols<10||_h.rows<2)return;'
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

    # 1. Safe K8d subscription when conversationId === undefined so new conversations never crash.
    jyd_target = 'function K8d(a){a=VI(a);return Gl(a,{selector:F8d,equalityFn:G8d})};'
    jyd_repl = 'function K8d(a){/*__agContextIndicatorPatch*/var b=(a&&VI(a))||{getState:()=>void 0,onDidChange:()=>({dispose:()=>{}})};return Gl(b,{selector:F8d,equalityFn:G8d})};'

    # 2. Render P8d whenever contextUsageIndicatorEnabled is ON (including new chats & before 1st turn).
    ehd_target = 'contextUsageIndicator:xcb&&d?H.createElement(P8d,{conversationId:d}):void 0,'
    ehd_repl = 'contextUsageIndicator:xcb?H.createElement(P8d,{conversationId:d,currentModelConfig:Ba}):void 0,'

    # 3. Upgrade P8d: never disappear when enabled; add type="button", finalFocus:!1, viewport clamping,
    #    mobile sheet "Model Quota" header, and BYOK model badge.
    lyd_target = (
        'function P8d({conversationId:a}){var b=K8d(a),c=sI();a=y_(a);c=c?a:void 0;a=qk().get("inputComponent")?.showModelUsage===!0;'
        'var [d,f]=(0,H.useState)(!1),g=J8d(),h=(0,H.useCallback)(p=>{p&&g();f(p)},[g]);if(!b)return null;'
        'var k=Math.round(b.usedFraction*100),l=String(k),m=b.usedFraction>=.8,n=chrome.i18n.getMessage("4258947925331040149",[l]);'
        'l=chrome.i18n.getMessage("3770515900952177614",[l]);return H.createElement(DQ,{open:d,onOpenChange:h,placement:"top-end"},'
        'H.createElement(JQ,{asChild:!0},H.createElement(TH,\n{variant:"ghost",size:"icon-lg",'
        '"data-testid":"context-usage-indicator","aria-label":b.compactedSinceLastCall?n:l,'
        'className:yj("rounded-full",m?"text-warning":"text-muted-foreground")},'
        'H.createElement(Q8d,{fraction:b.usedFraction}))),H.createElement(KQ,{className:"w-80 !p-0",scrollable:!0,"data-testid":"context-usage-popover"},'
        'H.createElement(R8d,{summary:b,percent:k}),a&&H.createElement(S8d,{quotaScope:c})))}'
    )
    lyd_repl = (
        'function P8d({conversationId:a,currentModelConfig:_mc}){'
        'var _cid=a,b=K8d(a),c=sI();a=y_(a);c=c?a:void 0;a=qk().get("inputComponent")?.showModelUsage===!0;'
        'var [d,f]=(0,H.useState)(!1),g=J8d(),h=(0,H.useCallback)(p=>{p&&g();f(p)},[g]);'
        'var _isMobSheet=VL()||(Kfc()<2&&UL()),'
        '_agByokOnly=typeof window!=="undefined"&&!window.__APP_CONFIG__?.isRemoteControl&&typeof window.__agIsByokOnlyMode==="function"&&window.__agIsByokOnlyMode()===!0,'
        '_isLocalHf=!!(_mc&&((typeof _mc.modelId==="string"&&(_mc.modelId.indexOf("agy-byok::local-huggingface::")===0||/^(?:models\\/)?local-huggingface::/.test(_mc.modelId)))||(typeof _mc.label==="string"&&/^(?:models\\/)?local-huggingface::/.test(_mc.label))||(_agByokOnly&&typeof window.__agIsLocalHfModel==="function"&&window.__agIsLocalHfModel(_mc.label,_mc.modelId)))),'
        '_isByok=!!(_mc&&((typeof _mc.modelId==="string"&&(_mc.modelId.indexOf("agy-byok::")===0||/^(?:models\\/)?(?:prof_[A-Za-z0-9_-]+|local-huggingface)::/.test(_mc.modelId)||_mc.modelId==="byok-setup-required"))||(typeof _mc.label==="string"&&(/^(?:models\\/)?(?:prof_[A-Za-z0-9_-]+|local-huggingface)::/.test(_mc.label)||_mc.label==="byok-setup-required"))||'
        + _byok_value_range_js("_mc")
        + '||_agByokOnly)),'
        '_frac=b?b.usedFraction:0,k=b?Math.round(b.usedFraction*100):0,l=String(k),m=!!(b&&b.usedFraction>=.8),'
        'n=chrome.i18n.getMessage("4258947925331040149",[l]),_l2=chrome.i18n.getMessage("3770515900952177614",[l]),'
        '_aria=b?(b.compactedSinceLastCall?n:_l2):"Context window and model quota";'
        'if(typeof window!=="undefined"&&_mc&&typeof _mc.modelId==="string"){window.__agActiveModelId=_mc.modelId;if(_cid)(window.__agConvModelIds=window.__agConvModelIds||{})[_cid]=_mc.modelId}'
        'return H.createElement(DQ,{open:d,onOpenChange:h,placement:"top-end"},'
        'H.createElement(JQ,{asChild:!0},H.createElement(TH,{type:"button",variant:"ghost",size:"icon-lg",'
        '"data-testid":"context-usage-indicator","aria-label":_aria,'
        'className:yj("rounded-full agy-ctx-indicator-btn",m?"text-warning":"text-muted-foreground")},'
        'H.createElement(Q8d,{fraction:_frac}))),'
        'H.createElement(KQ,{className:"w-80 max-w-[calc(100vw-16px)] !p-0 agy-ctx-popover",scrollable:!0,finalFocus:!1,"data-testid":"context-usage-popover"},'
        'b?H.createElement(R8d,{summary:b,percent:k}):'
        'H.createElement("div",{className:"flex flex-col gap-2 p-3 text-sm","data-testid":"context-usage-panel"},'
        'H.createElement("div",{className:"font-medium text-muted-foreground"},"Context Window"),'
        'H.createElement("div",{className:"flex items-center justify-between text-foreground tabular-nums"},'
        'H.createElement("span",null,"0% used")," ",'
        'H.createElement("span",{className:"text-muted-foreground"},"Waiting for first response")),'
        'H.createElement("div",{className:"flex h-1.5 w-full overflow-hidden rounded-full bg-muted",role:"img","aria-label":"0% of the context window used"})),'
        '_isByok&&H.createElement("div",{className:"px-3 pb-2"},'
        'H.createElement("div",{"data-testid":"context-usage-byok-note"},'
        'H.createElement("span",null,_isLocalHf?"Local HF":"Custom API Key"),'
        'H.createElement("span",{className:"agy-ctx-byok-model"},_agFmtModel(_mc.label,_mc)||(_isLocalHf?"Local HF":"BYOK")))),'
        'a&&H.createElement("div",{className:"border-t border-border px-1 py-2"},'
        '_isMobSheet&&H.createElement("div",{"data-testid":"context-quota-mobile-header",className:"px-2 pb-1 text-sm font-medium text-muted-foreground"},"Model Quota"),'
        'H.createElement(S8d,{quotaScope:c}))))}'
    )

    # 4. Adapt Popover (DQ) to touch bottom sheet on narrow Desktop Mode portrait viewports.
    at_target = 'function DQ({open:a,defaultOpen:b=!1,onOpenChange:c,onOpenChangeComplete:d,placement:f="bottom-start",matchTriggerWidth:g=!1,children:h,openOnMouseDown:k=!1,modal:l,disableMobileSheet:m=!1}){var [n,p]=H.useState(b),q=a!==void 0,r=q?a:n,t=VL()&&!m,'
    at_repl = 'function DQ({open:a,defaultOpen:b=!1,onOpenChange:c,onOpenChangeComplete:d,placement:f="bottom-start",matchTriggerWidth:g=!1,children:h,openOnMouseDown:k=!1,modal:l,disableMobileSheet:m=!1}){var [n,p]=H.useState(b),q=a!==void 0,r=q?a:n,_agNarrowPop=Kfc()<2,t=(VL()||(_agNarrowPop&&UL()))&&!m,'

    # 5. Prevent transient jetboxWriteState RPC failures from causing unhandled rejections.
    vwe_target = 'b?.store("contextUsageIndicatorEnabled",String(c)),f(await d(H9(a,{contextUsageIndicatorEnabled:c})))'
    vwe_repl = 'b?.store("contextUsageIndicatorEnabled",String(c));try{f(await d(H9(a,{contextUsageIndicatorEnabled:c})))}catch(_){f()}'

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
            f"(EVd={jyd_target in content}, ehd={ehd_target in content}, GVd={lyd_target in content}, "
            f"ES={at_target in content}, W9={vwe_target in content})",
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
    uae_clear_target = 'async clearNotifications(a){this.extensionApi?this.extensionApi.clearBrowserNotifications({cascadeId:a}).catch(b=>{console.error("[WebNotificationService] Failed to clear notifications:",b)}):this.isEmbedded?(a=P2e(new P8,(new n2e).setCascadeId(a)),R8(a)):this.tracker.clear(a)}'
    uae_clear_repl = 'async clearNotifications(a){this.extensionApi?this.extensionApi.clearBrowserNotifications({cascadeId:a}).catch(b=>{console.error("[WebNotificationService] Failed to clear notifications:",b)}):this.isEmbedded?(a=P2e(new P8,(new n2e).setCascadeId(a)),R8(a)):(this.tracker.clear(a),window.__agAgentNotifications?.clearForConversation?.(a))}'

    # 3. isConversationInView callback in Anb dispatch: use real Android Activity foreground state
    #    so backgrounded/locked WebViews never falsely suppress notifications when document.hasFocus() stays true.
    dgb_inview_target = 'z.dispatch(Anb(Pb=>ua.notificationService.sendNotification(Pb),ea.product.nameShort,ea.product.soundFiles,Pb=>{ua.notificationService.playSound?.(Pb)},Pb=>{var Jb;if(Jb=document.visibilityState==="visible"&&document.hasFocus()){'
    dgb_inview_repl = 'z.dispatch(Anb(Pb=>ua.notificationService.sendNotification(Pb),ea.product.nameShort,ea.product.soundFiles,Pb=>{ua.notificationService.playSound?.(Pb)},Pb=>{var Jb;if(Jb=window.__agAgentNotifications?.isHostForeground?window.__agAgentNotifications.isHostForeground():document.visibilityState==="visible"&&document.hasFocus()){'

    # 4. Register router navigator (h5.navigate) when router h5 initializes so cold-start / post-reload
    #    notification taps still navigate directly to /c/$cascadeId.
    router_nav_target = 'h5=p=new Vza({routeTree:SEe,history:q,InnerWrap:k,context:wEe,basepath:p.basepath,parseSearch:UEe,stringifySearch:VEe})'
    router_nav_repl = 'h5=p=new Vza({routeTree:SEe,history:q,InnerWrap:k,context:wEe,basepath:p.basepath,parseSearch:UEe,stringifySearch:VEe});window.__agAgentNotifications?.registerNavigator?.(o=>h5.navigate(o))'

    # 5. Expose Settings -> Notifications screen and optional sound toggle in both Google OAuth and BYOK modes.
    notif_settings_target = 'notificationsSettings:{feature:!1,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},feature:!0}]}'
    notif_settings_repl = 'notificationsSettings:{feature:!0,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},feature:!0}]}'
    eae_sound_target = 'function K3e(a){return Qj(Pj(),"enable-notifications-settings")&&(a?.getEnableSoundsForSpecialEvents()??!1)}'
    eae_sound_repl = 'function K3e(a){return(!!window.__agAgentNotifications?.hasNativeBridge?.()||Qj(Pj(),"enable-notifications-settings"))&&(a?.getEnableSoundsForSpecialEvents()??!1)}'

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
            'for(var _f of["enable-audio-transcription","enable-remote-ai","enable-github-decorator","enable-voice-relay","enable-i18n"])' in content,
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
            'type:"button","aria-label":"Add context"' in content
            or '"type":"button","aria-label":"Add context"' in content
            or ('type:"button","aria-label":' in content and '"chat-composer-attach"' in content),
        ),
        # Default project directory
        ("default_project_dir:open", "__agDefaultProjectDirPatch" in content),
        ("default_project_dir:picker_guard", "var _agInit=" in content),
        # Mobile Project Settings
        ("mobile_project_settings:tec", "__agMobileProjectSettingsPatch" in content),
        (
            # The injected cases must land inside the settings screen switcher, directly
            # before its own `case "Provide Feedback":return H.createElement(`, and never in the
            # earlier screen-id -> display-title mapper.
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
        ("google_accounts_hooks:force_refresh", "forceRefresh:!0" in content),
        # Desktop portrait UX (all 9 v2.41.1 sub-patches)
        ("desktop_portrait:sb", "__agDesktopPortraitPatch" in content),
        (
            "desktop_portrait:aux",
            '{runtimeGating:{host:[ej.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}}' in content
            or '{runtimeGating:{host:[fj.Web.Desktop]},feature:{location:"responsive",closeSidePanelPopoverOnNavigation:!0}}' in content,
        ),
        (
            "desktop_portrait:touch",
            '{runtimeGating:{host:[ej.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}' in content
            or '{runtimeGating:{host:[fj.Web.Desktop]},feature:{enabled:typeof window!=="undefined"&&(!!window.Android||navigator.maxTouchPoints>0)}}' in content,
        ),
        (
            "desktop_portrait:modal_fullscreen",
            '_agNarrow=Kfc()<1,y=h.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow,' in content
            or '_agNarrow=dcc()<1,m=k.get("settingsNavigation")?.modalFullScreen===!0||_agNarrow,' in content,
        ),
        (
            "desktop_portrait:JK",
            'var _agNarrowMenu=Kfc()<2,m=VL()||(_agNarrowMenu&&UL()),' in content
            or 'var _agNarrowMenu=dcc()<2,m=wK()||(_agNarrowMenu&&vK()),' in content,
        ),
        (
            "desktop_portrait:KK",
            'var h=H.useContext(fM),_agNarrowMenu=Kfc()<2,k=VL()||(_agNarrowMenu&&UL());' in content
            or 'var h=H.useContext(HK),_agNarrowMenu=dcc()<2,k=wK()||(_agNarrowMenu&&vK());' in content,
        ),
        (
            "desktop_portrait:b_d",
            'var ace=["impression"],bce=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=Kfc()<2,c=VL()||(_agNarrowMenu&&UL()),' in content
            or 'var a_d=["impression"],b_d=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=dcc()<2,c=wK()||(_agNarrowMenu&&vK()),' in content,
        ),
        ("desktop_portrait:smd", "__agComposerMenusPatch" in content),
        (
            "desktop_portrait:gkd",
            'H.createElement(jM,{side:b,align:"end",offset:6,/*__agComposerMenusPatch*/finalFocus:!1,className:"max-w-[calc(100vw-16px)]","data-testid":"permissions-menu",' in content
            or 'H.createElement(LK,{side:b,align:"end",offset:6,finalFocus:!1,"data-testid":"permissions-menu",' in content,
        ),
        # Customizations store bridge
        ("customizations_store_bridge", "__agCustomizationsStorePatch" in content),
        # External & large file open (cyd, revealAction preserved, TNd sig, TNd body, c1, c2)
        ("external_file_open:cyd", "__agOpenExternalFilePatch" in content),
        ("external_file_open:cyd_reveal", '`${g}-reveal`},d.label' in content),
        ("external_file_open:TNd_sig", "__agOpenLargeFilePatch" in content),
        (
            "external_file_open:TNd_body",
            '_canOpen&&H.createElement("button",{type:"button",className:"mt-4 px-3.5 py-1.5 rounded-md bg-primary text-primary-foreground text-sm font-medium cursor-pointer"' in content,
        ),
        (
            "external_file_open:TNd_c1",
            'H.createElement(wve,{fileContents:t,fileUri:a,\ncustomNotFoundView:f,' in content
            or 'H.createElement(TNd,{fileContents:r,fileUri:a,customNotFoundView:d,' in content,
        ),
        (
            "external_file_open:TNd_c2",
            'H.createElement(wve,{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},fileUri:a,' in content
            or 'H.createElement(TNd,{fileContents:{type:"error",error:m,vmNotRunning:n==="VmNotRunning"},fileUri:a,' in content,
        ),
        # Overview panel built-in Browser launcher (v2.41.0)
        (
            "overview_browser_launcher",
            "__agOverviewBrowserPatch" in content and "window.Android.openAgentBrowser(window.__AG_NATIVE_BRIDGE_TOKEN__||\"\")" in content,
        ),
        # i18n catalog path normalization (./generated/main.js -> /i18n/<locale>.json)
        (
            "i18n_catalog_path",
            "__agI18nCatalogPathPatch" in content and 'q.endsWith("/generated")' in content,
        ),
        # Terminal NOT_FOUND guard
        ("terminal_not_found", "__agTerminalNotFoundPatch" in content),
        # Hybrid models (XZd, OZd header refresh preserved, locked UZd, Local HF section, and Cloud Remote BYOK filter)
        ("hybrid_models:cmd", "__agHybridModelsPatch" in content and '"local-hf-section-header"' in content),
        ("hybrid_models:header_refresh_OZd", "t&&H.createElement(Obe,{deferMenuFocus:!0})" in content or "t&&H.createElement(OZd,{deferMenuFocus:!0})" in content),
        ("hybrid_models:remote_desktop_byok", '"byok-remote-enable-row"' in content and "window.__agRemoteDesktop?.openByokSettings" in content and "+ Use Android API Keys on Desktop..." in content),
        ("hybrid_models:cloud_remote_filter", "__agCloudRemoteByokFilterPatch" in content and "_agPms=Md()?.core.projectManagementService," in content and 'fa.modelId==="gemini-pro-orchestrator-hybrid"))||fa.tagTitle==="Hybrid"' in content),
        ("hybrid_models:cloud_remote_badge", '"Local / Desktop only"' in content),
        ("hybrid_models:cloud_remote_prop", "isCloudRemote:_agIsCloudRemote," in content),
        (
            "hybrid_models:row_label_clamp",
            'className:"min-w-0 flex-1 text-sm text-left",title:ba,style:{display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2"' in content
            or 'className:"min-w-0 flex-1 text-sm text-left",title:X,style:{display:"-webkit-box",WebkitBoxOrient:"vertical",WebkitLineClamp:"2"' in content,
        ),
        ("hybrid_models:row_label_prof_strip", '.replace(/^prof_[A-Za-z0-9_-]+::/,"")' in content),
        ("byok_model_label_fmt", "_agFmtModel=" in content and ("_agFmtModel(E.label,E)" in content or "_agFmtModel(S.label,S)" in content)),
        (
            "hybrid_models:locked_UZd",
            'function Ube(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||n_(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)' in content
            or 'function UZd(a){var b=[];return{available:a.map(c=>({...c,options:c.options.filter(d=>d.disabled!==!0||!d.tagTitle?.trim()||d.isCustom||fV(d)||(typeof d.modelId==="string"&&d.modelId.indexOf("agy-byok::")===0)' in content,
        ),
        # Hybrid orchestrator (all sub-patch groups)
        ("hybrid_orchestrator:rb", 'var _eo=["none","minimal","low","medium","high","xhigh","max"],' in content),
        ("hybrid_orchestrator:sb", 'a.some(o=>o?.modelId?.includes("::effort=")))&&(b=sYc(a,b||{}))' in content or 'a.some(o=>o?.modelId?.includes("::effort=")))&&(b=vGc(a,b||{}))' in content),
        (
            "hybrid_orchestrator:isVisible",
            'isVisible(a){if(a==="orchestratorModel"||a==="orchestratorExecutorModel")return!0;' in content,
        ),
        (
            "hybrid_orchestrator:gV",
            'var _go=a.filter(g=>g&&g.modelId&&g.modelId.indexOf("agy-byok::")!==0);return _go.length>0?_pb(_go):(a.length>0?_pb(a):void 0)}' in content,
        ),
        ("hybrid_orchestrator:iV", "__agHybridOrchestratorPatch" in content),
        (
            "hybrid_orchestrator:LHc",
            'var Avd=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>' in content
            or 'var LHc=({rows:a,index:b,selected:c,defaultModelOption:d,onPick:f,defaultOption:g,submenuCollisionBoundary:h,hideThinkingEffort:k=!1,veKey:l,hybridMeta:_hm})=>' in content,
        ),
        ("hybrid_orchestrator:KHc", "window.__agOrchestratorBridge=_br;" in content and "hideHeaderRefresh:g," in content),
        (
            "hybrid_orchestrator:tZd_ctx",
            "orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:t,contextWindow:u,hidePlanAndUsage:v,showModelQuota:x,isModePresetsActive:y}=p2()" in content
            or "orchestratorExecutorOpt:_agExecOpt,hybridOrchEnabled:_agHybOn,orchestratorPick:t,contextWindow:u,hidePlanAndUsage:v,showModelQuota:x,isModePresetsActive:y}=qV()" in content,
        ),
        ("hybrid_orchestrator:tZd_memo", 'xa=_agHybOn?"Hybrid":"Orchestrator",' in content or 'ra=_agHybOn?"Hybrid":"Orchestrator",' in content),
        ("hybrid_orchestrator:tZd_hybrid_quota", '_agQS=P;if(_agHybOn&&G){' in content or '_agQS=S;if(_agHybOn&&D){' in content),
        ("hybrid_orchestrator:pWd_hybrid_send_guard", 'Ecb=(0,H.useMemo)(()=>{if(q&&(dg||r))return!0;try{var _hc=null;' in content or 'I7a=(0,H.useMemo)(()=>{if(q&&(ed||r))return!0;try{var _hc=null;' in content),
        (
            "hybrid_orchestrator:SZd_ctx",
            "orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,isCloudRemote:_agIsCloud,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=p2()" in content
            or "orchestratorExecutorValue:_agExecVal,orchestratorExecutorOpt:_agDefExecOpt,hybridOrchEnabled:_agHybOn,isCloudRemote:_agIsCloud,orchestratorPick:n,hasModelIcons:p,contextWindow:q}=qV()" in content,
        ),
        ("hybrid_orchestrator:SZd_row", "hybridMeta:_agHybMeta," in content),
        (
            "hybrid_orchestrator:hybrid_off_row",
            'className:"flex-1 min-w-0 text-sm text-left"},"Hybrid Orchestrator"),H.createElement("span",{className:"shrink-0 whitespace-nowrap opacity-60 text-xs"}' in content,
        ),
        ("hybrid_orchestrator:LHc_label_clamp", "_agDl=o=>" in content and "style:_agCl,title:x" in content),
        # Side Question insert
        ("side_question_insert", "__agSideQuestionInsertPatch" in content),
        # Desktop swipe (Wqe, uc, kd)
        ("desktop_swipe:Wqe", "__agDesktopSwipePatch" in content),
        (
            "desktop_swipe:uc",
            "Jb=RBe({left:!y||E||(ka||Ja&&aa)&&!k?void 0:{isOpen:k,setOpen:Pb},right:!(y&&ia&&Wa)||W&&k?void 0:{isOpen:aa,setOpen:Bb}})" in content
            or "uc=Wqe({left:!y||E||(ja||Sa&&aa)&&!k?void 0:{isOpen:k,setOpen:ic},right:!(y&&oa&&Va)||W&&k?void 0:{isOpen:aa,setOpen:Cc}})" in content,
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
        ("context_indicator:EVd", "__agContextIndicatorPatch" in content),
        (
            "context_indicator:ehd",
            "contextUsageIndicator:xcb?H.createElement(P8d,{conversationId:d,currentModelConfig:Ba}):void 0," in content
            or "contextUsageIndicator:rwa?H.createElement(GVd,{conversationId:d,currentModelConfig:va,quotaScope:za}):void 0," in content,
        ),
        ("context_indicator:GVd", '"data-testid":"context-usage-byok-note"' in content and "agy-ctx-popover" in content and '_isLocalHf?"Local HF":"Custom API Key"' in content),
        (
            "context_indicator:ES",
            "_agNarrowPop=Kfc()<2,t=(VL()||(_agNarrowPop&&UL()))&&!m," in content
            or "_agNarrowPop=dcc()<2,t=(wK()||(_agNarrowPop&&vK()))&&!m," in content,
        ),
        (
            "context_indicator:W9",
            'b?.store("contextUsageIndicatorEnabled",String(c));try{f(await d(H9(a,{contextUsageIndicatorEnabled:c})))}catch(_){f()}' in content
            or 'b?.store("contextUsageIndicatorEnabled",String(c));try{f(await d(W9(a,{contextUsageIndicatorEnabled:c})))}catch(_){f()}' in content,
        ),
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
        ("agent_notifications:router_nav", "window.__agAgentNotifications?.registerNavigator?.(" in content),
        (
            "agent_notifications:settings_screen",
            'notificationsSettings:{feature:!0,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},feature:!0}]}' in content,
        ),
        (
            "agent_notifications:eae_sound",
            'window.__agAgentNotifications?.hasNativeBridge?.()||Qj(Pj(),"enable-notifications-settings")' in content
            or 'window.__agAgentNotifications?.hasNativeBridge?.()||Oj(Lj(),"enable-notifications-settings")' in content,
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
    content, mod25 = patch_overview_browser_launcher(content)
    content, mod26 = patch_i18n_catalog_path(content)

    failed = verify_patched_content(content)
    if failed:
        print(
            f"[web-patch] FATAL: verification failed for {len(failed)} check(s): {', '.join(failed)}",
            file=sys.stderr,
        )
        return False

    if any((mod1, mod2, mod3, mod4, mod5, mod6, mod7, mod8, mod9, mod10, mod11, mod12, mod13, mod14, mod15, mod16, mod17, mod18, mod19, mod20, mod21, mod22, mod23, mod24, mod25, mod26)):
        with open(file_path, "w", encoding="utf-8", newline="") as f:
            f.write(content)

    return True


if __name__ == "__main__":
    path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "main.js")
    if not patch_main(path):
        sys.exit(1)
