<#
.SYNOPSIS
Antigravity Desktop Companion BYOK Proxy Launcher (Windows PowerShell).

.DESCRIPTION
Starts the strict-loopback Desktop Companion Hybrid Proxy on 127.0.0.1:<Port>,
verifies /health, sets CLOUD_CODE_URL=http://127.0.0.1:<Port>/cloudcode, and
launches Antigravity Desktop without breaking Google OAuth or Remote Desktop Relay.
#>

[CmdletBinding()]
param(
    [ValidateRange(1, 65535)]
    [int]$Port = $(if ($env:AGY_BYOK_PROXY_PORT) { [int]$env:AGY_BYOK_PROXY_PORT } else { 45169 }),
    [string]$Config = $(if ($env:AGY_BYOK_CONFIG_PATH) { $env:AGY_BYOK_CONFIG_PATH } else { "" }),
    [string]$AppPath = $(if ($env:ANTIGRAVITY_DESKTOP_BIN) { $env:ANTIGRAVITY_DESKTOP_BIN } else { "" }),
    [switch]$ProxyOnly
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$CliPath = Join-Path $ScriptDir "cli.mjs"

$NodeCmd = Get-Command node -ErrorAction SilentlyContinue
if (-not $NodeCmd) {
    Write-Error "Node.js (>= 18) is required on PATH."
    exit 1
}

$NodeMajor = [int](& node -p 'process.versions.node.split(".")[0]')
if ($NodeMajor -lt 18) {
    $NodeVer = & node -v
    Write-Error "Node.js >= 18 is required (found $NodeVer)."
    exit 1
}

$HealthUrl = "http://127.0.0.1:$Port/health"
$CloudCodeUrl = "http://127.0.0.1:$Port/cloudcode"
$env:CLOUD_CODE_URL = $CloudCodeUrl

function ConvertTo-Win32Arg {
    param([AllowEmptyString()][string]$Arg)
    if ($null -eq $Arg -or $Arg.Length -eq 0) {
        return '""'
    }
    if ($Arg -notmatch '[\s"]') {
        return $Arg
    }
    $escaped = [regex]::Replace($Arg, '(\\*)"', '$1$1\"')
    $escaped = [regex]::Replace($escaped, '(\\+)$', '$1$1')
    return '"' + $escaped + '"'
}

function Get-ProxyHealth {
    try {
        $resp = Invoke-RestMethod -Uri $HealthUrl -TimeoutSec 2 -UseBasicParsing -ErrorAction Stop
        if ($resp.ok -eq $true -and $resp.service -eq "agy-desktop-byok-proxy") {
            return $resp
        }
        return $null
    } catch {
        return $null
    }
}

$NodeArgs = @($CliPath, "start", "--port", "$Port")
if ($Config) {
    $NodeArgs += @("--config", $Config)
}

if ($ProxyOnly) {
    & $NodeCmd.Source @NodeArgs
    exit $LASTEXITCODE
}

$ProxyProc = $null
try {
    $ExistingHealth = Get-ProxyHealth
    if ($null -ne $ExistingHealth) {
        Write-Host "[agy-byok-proxy] Reusing already-running healthy proxy at $HealthUrl"
        if ($Config) {
            $ResolvedReqCfg = [System.IO.Path]::GetFullPath($Config)
            $RunningCfg = if ($ExistingHealth.configPath) { [string]$ExistingHealth.configPath } else { "" }
            if ($RunningCfg -ne $ResolvedReqCfg) {
                Write-Warning "Running proxy at $HealthUrl is using config '$RunningCfg', not requested -Config '$ResolvedReqCfg'. Stop the existing proxy or pass a different -Port."
            }
        }
    } else {
        $QuotedArgString = ($NodeArgs | ForEach-Object { ConvertTo-Win32Arg $_ }) -join ' '
        $ProxyProc = Start-Process -FilePath $NodeCmd.Source -ArgumentList $QuotedArgString -NoNewWindow -PassThru
        $Ready = $false
        for ($i = 0; $i -lt 40; $i++) {
            if ($ProxyProc.HasExited) {
                throw "Proxy exited early with code $($ProxyProc.ExitCode)."
            }
            if ($null -ne (Get-ProxyHealth)) {
                $Ready = $true
                break
            }
            Start-Sleep -Milliseconds 150
        }
        if (-not $Ready) {
            throw "Proxy failed health check at $HealthUrl."
        }
        Write-Host "[agy-byok-proxy] Healthy at $HealthUrl"
    }

    Write-Host "[agy-byok-proxy] CLOUD_CODE_URL=$CloudCodeUrl"

    $ResolvedApp = $AppPath
    if (-not $ResolvedApp) {
        $Candidates = @()
        if ($env:LOCALAPPDATA) {
            $Candidates += (Join-Path $env:LOCALAPPDATA "Programs\Antigravity\Antigravity.exe")
        }
        if ($env:ProgramFiles) {
            $Candidates += (Join-Path $env:ProgramFiles "Antigravity\Antigravity.exe")
        }
        foreach ($cand in $Candidates) {
            if ($cand -and (Test-Path $cand)) {
                $ResolvedApp = $cand
                break
            }
        }
    }

    if ($ResolvedApp -and (Test-Path $ResolvedApp)) {
        Write-Host "[agy-byok-proxy] Launching Antigravity Desktop: $ResolvedApp"
        $AppProc = Start-Process -FilePath $ResolvedApp -PassThru
        Wait-Process -Id $AppProc.Id
    } else {
        Write-Host ""
        Write-Host "Antigravity Desktop executable was not auto-detected."
        Write-Host "Launch Antigravity Desktop from a terminal with:"
        Write-Host "  `$env:CLOUD_CODE_URL = `"$CloudCodeUrl`"; & `"<path-to-Antigravity.exe>`""
        Write-Host ""
        if ($ProxyProc) {
            Write-Host "Proxy is running (PID $($ProxyProc.Id)). Press Ctrl+C to stop."
            Wait-Process -Id $ProxyProc.Id
        }
    }
} finally {
    if ($ProxyProc -and -not $ProxyProc.HasExited) {
        Stop-Process -Id $ProxyProc.Id -Force -ErrorAction SilentlyContinue
    }
}
