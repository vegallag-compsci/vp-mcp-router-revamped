<#
.SYNOPSIS
  Install vp-mcp-router-revamped into Visual Paradigm on Windows.

.DESCRIPTION
  Windows counterpart of opencode/install.sh. Two modes, picked
  automatically:

  - Release mode: run from an unpacked release zip (router.jar sits next
    to this script). Nothing is built; no JDK or Maven needed. In a
    release zip, double-click install.cmd instead of running this file:
    it starts PowerShell in a way Windows does not block.
  - Source mode: run from a repo checkout. Builds plugin\ with Maven
    (unit tests included) unless -SkipBuild.

  Either way it copies plugin.xml, lib\router.jar and the schema pack into
  <PluginsDir>\vp.router\. Existing mcp.properties, backups, journal and
  vpmcp.log in that folder are kept.

  Visual Paradigm is found automatically (Windows' installed-programs list,
  then C:\Program Files\Visual Paradigm*); pass -VpHome to override. Its
  install folder is needed only to build from source and to regenerate the
  schema pack, so a release install still works when it is not found.

  The schema pack is regenerated from the local VP runtime jar (lib02.jar)
  into the installed copy only (needs python and javap on PATH), so the
  schema guard matches this exact VP build. The source schemas are never
  modified.

  Afterwards it offers to connect Claude Code: registers the MCP server
  (user scope) and copies the vp-router skill to ~\.claude\skills. Use
  -ClaudeSetup Yes|No to answer without a prompt.

  Refuses to run while Visual Paradigm is open: copying over a loaded jar
  breaks VP's classloader. Also refuses when the original Avernus plugin
  (vpmcp.server) is still active, since both listen on port 8899.

.EXAMPLE
  .\install.cmd                              # release zip: double-click this
.EXAMPLE
  .\scripts\install-windows.ps1 -DryRun      # from a checkout: show the plan
.EXAMPLE
  .\scripts\install-windows.ps1 -SkipBuild   # reuse plugin\target\router.jar
#>
[CmdletBinding()]
param(
    [string]$VpHome,
    [string]$PluginsDir = (Join-Path $env:APPDATA 'VisualParadigm\plugins'),
    [string]$SchemaVersion = 'v18.1',
    [ValidateSet('Ask', 'Yes', 'No')]
    [string]$ClaudeSetup = 'Ask',
    [switch]$SkipBuild,
    [switch]$KeepRepoSchemas,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$TestedVpVersion = '18.1'

function Step($message) { Write-Host "==> $message" -ForegroundColor Cyan }
function Fail($message) { Write-Host "ERROR: $message" -ForegroundColor Red; exit 1 }

# Returns @{ Home; Version } for the newest Visual Paradigm install, or $null.
function Find-VisualParadigm {
    $found = @()
    $keys = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*',
            'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*',
            'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*'
    foreach ($entry in (Get-ItemProperty $keys -ErrorAction SilentlyContinue |
            Where-Object { $_.DisplayName -like 'Visual Paradigm*' -and $_.InstallLocation })) {
        $found += @{ Home = $entry.InstallLocation.TrimEnd('\'); Version = "$($entry.DisplayVersion)" }
    }
    foreach ($root in @($env:ProgramFiles, ${env:ProgramFiles(x86)}, (Join-Path $env:LOCALAPPDATA 'Programs')) |
            Where-Object { $_ -and (Test-Path $_) }) {
        foreach ($dir in Get-ChildItem $root -Directory -Filter 'Visual Paradigm*' -ErrorAction SilentlyContinue) {
            $found += @{ Home = $dir.FullName; Version = '' }
        }
    }
    $usable = @($found | Where-Object { Test-Path (Join-Path $_.Home 'lib') })
    foreach ($vp in $usable) {
        if (-not $vp.Version -and $vp.Home -match '(\d+\.\d+)') { $vp.Version = $Matches[1] }
    }
    if (-not $usable) { return $null }
    return $usable | Sort-Object { try { [version]($_.Version -replace '[^\d.].*$', '') } catch { [version]'0.0' } } |
        Select-Object -Last 1
}

$releaseMode = Test-Path (Join-Path $PSScriptRoot 'router.jar')
if ($releaseMode) {
    $repo = $PSScriptRoot
    $jar = Join-Path $repo 'router.jar'
    $pluginXml = Join-Path $repo 'plugin.xml'
    $skillSource = Join-Path $repo 'claude-skills\vp-router'
} else {
    $repo = Split-Path -Parent $PSScriptRoot
    $jar = Join-Path $repo 'plugin\target\router.jar'
    $pluginXml = Join-Path $repo 'plugin\src\main\resources\vp.router\plugin.xml'
    $skillSource = Join-Path $repo '.claude\skills\vp-router'
}
$target = Join-Path $PluginsDir 'vp.router'
$sourceSchemas = Join-Path $repo "schemas\$SchemaVersion"
$autovendor = Join-Path $repo 'schemas\autovendor.py'

# --- find Visual Paradigm --------------------------------------------------
$vpVersion = ''
if ($VpHome) {
    if ($VpHome -match '(\d+\.\d+)') { $vpVersion = $Matches[1] }
} else {
    $vp = Find-VisualParadigm
    if ($vp) { $VpHome = $vp.Home; $vpVersion = $vp.Version }
}
if ($VpHome -and (Test-Path $VpHome)) {
    Step "Visual Paradigm: $VpHome$(if ($vpVersion) { " (version $vpVersion)" })"
    if ($vpVersion -and -not $vpVersion.StartsWith($TestedVpVersion)) {
        Write-Warning "This plugin is tested on Visual Paradigm $TestedVpVersion. It will probably work on $vpVersion, but if a tool fails, send the plugin log (path shown at the end)."
    }
} else {
    if ($VpHome) { Write-Warning "Visual Paradigm folder not found: $VpHome" }
    else { Write-Warning 'Could not find the Visual Paradigm install folder (pass -VpHome to set it).' }
    if (-not $releaseMode -and -not $SkipBuild) { Fail 'Building from source needs the Visual Paradigm folder (for lib\openapi.jar). Pass -VpHome.' }
    $VpHome = $null
}
$openApi = if ($VpHome) { Join-Path $VpHome 'lib\openapi.jar' } else { $null }
$runtimeJar = if ($VpHome) { Join-Path $VpHome 'lib\lib02.jar' } else { $null }

# --- preconditions ---------------------------------------------------------
if (Get-Process -ErrorAction SilentlyContinue | Where-Object { $_.Name -like 'Visual Paradigm*' }) {
    if ($DryRun) { Write-Warning 'Visual Paradigm is running; a real install will ask you to close it first.' }
    else { Fail 'Visual Paradigm is running. Save your project, close Visual Paradigm, then run this again.' }
}
if (-not (Test-Path $PluginsDir)) {
    $vpData = Split-Path -Parent $PluginsDir
    if (Test-Path $vpData) {
        if ($DryRun) { Step "Would create the plugins folder: $PluginsDir" }
        else { New-Item -ItemType Directory -Force $PluginsDir | Out-Null; Step "Created the plugins folder: $PluginsDir" }
    } else {
        Fail "Visual Paradigm's settings folder was not found ($vpData). Start Visual Paradigm once, close it, then run this again (or pass -PluginsDir)."
    }
}
if (-not (Test-Path $sourceSchemas)) { Fail "Schema pack not found: $sourceSchemas (pass -SchemaVersion)." }
$oldPlugin = Join-Path $PluginsDir 'vpmcp.server'
if (Test-Path $oldPlugin) {
    Fail "The original read-only plugin is still active at $oldPlugin and would clash on port 8899. Move it out of the plugins folder first."
}

# --- build -----------------------------------------------------------------
if ($releaseMode) {
    Step "Release mode: installing the prebuilt jar from $repo"
} elseif ($SkipBuild) {
    Step 'Skipping build (-SkipBuild)'
} elseif ($DryRun) {
    Step "Would build: mvn -B package -Dvp.openApi=`"$openApi`" (in plugin\)"
} else {
    if (-not (Test-Path $openApi)) { Fail "openapi.jar not found at $openApi (pass -VpHome)." }
    Step 'Building plugin (mvn package, unit tests included)'
    Push-Location (Join-Path $repo 'plugin')
    try {
        & mvn -B -q package "-Dvp.openApi=$openApi"
        if ($LASTEXITCODE -ne 0) { Fail "Maven build failed (exit $LASTEXITCODE)." }
    } finally { Pop-Location }
}
if (-not $DryRun -and -not (Test-Path $jar)) { Fail "Plugin jar missing: $jar" }

# --- install ---------------------------------------------------------------
$copies = @(
    @{ From = $pluginXml;     To = Join-Path $target 'plugin.xml' },
    @{ From = $jar;           To = Join-Path $target 'lib\router.jar' },
    @{ From = $sourceSchemas; To = Join-Path $target "schemas\$SchemaVersion" }
)
Step "Installing into $target"
foreach ($copy in $copies) {
    Write-Host "    $($copy.From)`n      -> $($copy.To)"
}

if (-not $DryRun) {
    New-Item -ItemType Directory -Force (Join-Path $target 'lib') | Out-Null
    New-Item -ItemType Directory -Force (Join-Path $target 'schemas') | Out-Null
    Copy-Item -Force $pluginXml (Join-Path $target 'plugin.xml')
    # Stage the jar next to the target, then swap, so a failed copy never leaves a torn jar.
    $staged = Join-Path $target 'lib\router.jar.new'
    Copy-Item -Force $jar $staged
    Move-Item -Force $staged (Join-Path $target 'lib\router.jar')
    $installedSchemas = Join-Path $target "schemas\$SchemaVersion"
    if (Test-Path $installedSchemas) { Remove-Item -Recurse -Force $installedSchemas }
    Copy-Item -Recurse $sourceSchemas $installedSchemas
    # Downloaded zips mark every file as "from the internet"; clear that on the installed copy.
    Get-ChildItem -Recurse -File $target | Unblock-File -ErrorAction SilentlyContinue

    # --- schema pack for this VP build --------------------------------------
    if ($KeepRepoSchemas) {
        Step 'Keeping the shipped schema pack (-KeepRepoSchemas)'
    } elseif (-not $runtimeJar -or -not (Test-Path $runtimeJar)) {
        Write-Warning 'lib02.jar not found; keeping the shipped schema pack (the schema guard may warn, which is harmless).'
    } elseif (-not (Test-Path $autovendor) -or -not (Get-Command python -ErrorAction SilentlyContinue) `
            -or -not (Get-Command javap -ErrorAction SilentlyContinue)) {
        Step 'Keeping the shipped schema pack (python or javap not installed; the schema guard may warn, which is harmless)'
    } else {
        Step 'Regenerating schema pack from this VP build (installed copy only)'
        $packVersion = if ($vpVersion) { $vpVersion } else { $SchemaVersion.TrimStart('v') }
        & python -I $autovendor --openapi $runtimeJar --out $installedSchemas --vp-version $packVersion
        if ($LASTEXITCODE -ne 0) {
            Write-Warning 'Schema regeneration failed; restoring the shipped pack.'
            Remove-Item -Recurse -Force $installedSchemas
            Copy-Item -Recurse $sourceSchemas $installedSchemas
        }
    }
}

# --- connect Claude Code ---------------------------------------------------
$port = 8899
$props = Join-Path $target 'mcp.properties'
if (Test-Path $props) {
    $line = Select-String -Path $props -Pattern '^\s*port\s*=\s*(\d+)' | Select-Object -First 1
    if ($line) { $port = [int]$line.Matches[0].Groups[1].Value }
}
$mcpUrl = "http://127.0.0.1:$port/mcp"
$claude = Get-Command claude -ErrorAction SilentlyContinue
$skillTarget = Join-Path $HOME '.claude\skills\vp-router'

if (-not $claude) {
    Step 'Claude Code (the claude command) was not found, so it was not connected.'
    Write-Host "    Any MCP client works: point it at $mcpUrl (Streamable HTTP)."
    Write-Host "    For Claude Code, after installing it run:"
    Write-Host "      claude mcp add -s user --transport http visual-paradigm $mcpUrl"
} elseif ($DryRun) {
    Step "Would offer to register visual-paradigm -> $mcpUrl with Claude Code and copy the skill to $skillTarget"
} else {
    $answer = $ClaudeSetup
    if ($answer -eq 'Ask') {
        $reply = Read-Host "Connect Claude Code now (register the MCP server and install the vp-router skill)? [Y/n]"
        $answer = if ($reply -match '^\s*(n|no)\s*$') { 'No' } else { 'Yes' }
    }
    if ($answer -eq 'Yes') {
        & claude mcp get visual-paradigm *> $null
        if ($LASTEXITCODE -eq 0) {
            Step 'Claude Code already has a visual-paradigm server; left it as is.'
        } else {
            & claude mcp add -s user --transport http visual-paradigm $mcpUrl
            if ($LASTEXITCODE -eq 0) { Step "Registered visual-paradigm -> $mcpUrl with Claude Code (all projects)." }
            else { Write-Warning "Registering with Claude Code failed. Run: claude mcp add -s user --transport http visual-paradigm $mcpUrl" }
        }
        if (Test-Path $skillSource) {
            New-Item -ItemType Directory -Force $skillTarget | Out-Null
            Copy-Item -Recurse -Force (Join-Path $skillSource '*') $skillTarget
            Step "Installed the vp-router skill in $skillTarget"
        }
    } else {
        Step "Skipped Claude Code setup. To do it later: claude mcp add -s user --transport http visual-paradigm $mcpUrl"
    }
}

if ($DryRun) {
    Step 'Dry run: nothing copied.'
    exit 0
}
Step 'Installed. Open Visual Paradigm with a project; Tools > MCP Router shows the status.'
Write-Host "    Log: $(Join-Path $target 'vpmcp.log')"
