<#
.SYNOPSIS
    Installs Horizon JVM Bridge as an Official Horizon Native Mod into Horizon Launcher (GPL-3.0).
.DESCRIPTION
    One-time setup for Option 2 (Native Mod inside Official Horizon Launcher):
      1. Detects Official `horizon-launcher.exe` and active Horizon base commit
      2. Syncs `[native]` pins in `native-mod\horizon_jvm_bridge\horizon-mod.toml` to match installed Horizon version
      3. Runs `sync-java-mods.ps1` (Preflight Auto-Setup + Pre-Harvester for `<Instance>\java-mods\`)
      4. Compiles & installs `horizon_jvm_bridge` ONCE via `horizon-launcher.exe native-build --instance <Name> --trust-native-code`
    After this one-time install:
      - Adding/removing Fabric 26.3 mods ONLY requires running `Sync-Java-Mods.bat` (~10s, zero Rust rebuild!)
      - Launch the game normally from Official Horizon Launcher!
#>
param(
    [string]$Instance = "",
    [string]$HorizonLauncher = "",
    [switch]$SkipSync,
    [switch]$DryRun,
    [switch]$NoPrompt
)

$ErrorActionPreference = 'Stop'
$RootDir = Split-Path -Parent $PSScriptRoot
$NativeModDir = Join-Path $RootDir 'native-mod\horizon_jvm_bridge'

function Write-Step([string]$Tag, [string]$Msg, [string]$Color = 'Cyan') {
    Write-Host ("[{0}] {1}" -f $Tag, $Msg) -ForegroundColor $Color
}

function Invoke-LauncherClean([string]$ExePath, [string[]]$ArgList) {
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $ExePath @ArgList 2>&1 | ForEach-Object {
            $line = if ($_ -is [System.Management.Automation.ErrorRecord]) {
                $_.Exception.Message
            } else {
                [string]$_
            }
            if ($line -match '^\s*(error(\[|:)|FAILED\b)') {
                Write-Host ("  {0}" -f $line) -ForegroundColor Red
            } elseif ($line -match '^\s*warning(\[|:)') {
                Write-Host ("  {0}" -f $line) -ForegroundColor Yellow
            } else {
                Write-Host ("  {0}" -f $line) -ForegroundColor Gray
            }
        }
        return $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
}

# ---- 1. Locate Official horizon-launcher.exe ----
if (-not $HorizonLauncher) {
    $cands = @(
        (Join-Path $env:LOCALAPPDATA 'Programs\Horizon Launcher\horizon-launcher.exe'),
        (Join-Path $env:ProgramFiles 'Horizon Launcher\horizon-launcher.exe')
    )
    $cmd = Get-Command horizon-launcher -ErrorAction SilentlyContinue
    if ($cmd) { $cands = @($cmd.Source) + $cands }
    foreach ($c in $cands) {
        if ($c -and (Test-Path -LiteralPath $c)) {
            $HorizonLauncher = $c
            break
        }
    }
}
if (-not $HorizonLauncher -or -not (Test-Path -LiteralPath $HorizonLauncher)) {
    throw 'Official horizon-launcher.exe not found. Install Horizon Launcher from https://playhorizon.dev first.'
}
if (-not (Test-Path -LiteralPath (Join-Path $NativeModDir 'horizon-mod.toml'))) {
    throw "Missing native mod package at $NativeModDir"
}

# ---- 1b. Guard: warn if Horizon Launcher UI or Horizon game is open ----
if (-not $DryRun) {
    while ($true) {
        $running = @(Get-Process -Name 'horizon-launcher','horizon','horizon-client' -ErrorAction SilentlyContinue)
        if ($running.Count -eq 0) { break }
        $names = ($running | Select-Object -ExpandProperty ProcessName -Unique) -join ', '
        Write-Step 'WARN' ("Detected running Horizon process ({0}). Keeping Horizon Launcher open during native-build can cause Launcher UI cache/lock errors." -f $names) 'Yellow'
        if ($NoPrompt) { break }
        $ans = Read-Host 'Close Horizon Launcher / game, then press Enter to re-check (or type Y to continue anyway)'
        if ($ans -match '^(?i)y(es)?$') { break }
    }
}

# ---- 2. Resolve Horizon Instance via Official Launcher ----
$SelectedInstName = ""
$SelectedInstDir  = ""
$SelectedInstVer  = ""
$instances = @()
try {
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $rawJson = (& $HorizonLauncher instance --json list 2>&1 | Out-String)
    $ErrorActionPreference = $prevEap
    $sIdx = $rawJson.IndexOf('[')
    $eIdx = $rawJson.LastIndexOf(']')
    if ($sIdx -ge 0 -and $eIdx -gt $sIdx) {
        $parsed = $rawJson.Substring($sIdx, $eIdx - $sIdx + 1) | ConvertFrom-Json
        $instances = @($parsed)
    }
} catch {}

if ($instances.Count -gt 0) {
    $chosen = $null
    if ($Instance) {
        $chosen = $instances | Where-Object { $_.name -ieq $Instance -or $_.id -ieq $Instance } | Select-Object -First 1
        if (-not $chosen) {
            $avail = ($instances | ForEach-Object { "$($_.name) ($($_.id))" }) -join ', '
            throw "Instance '$Instance' not found in Horizon Launcher. Available: $avail"
        }
    } elseif ($instances.Count -eq 1 -or $NoPrompt) {
        $chosen = ($instances | Where-Object { $_.selected } | Select-Object -First 1)
        if (-not $chosen) { $chosen = $instances[0] }
    } else {
        $defaultIdx = 0
        for ($i = 0; $i -lt $instances.Count; $i++) {
            if ($instances[$i].selected) { $defaultIdx = $i; break }
        }
        Write-Host 'Select Official Horizon Launcher instance to install Horizon JVM Bridge into:' -ForegroundColor Cyan
        for ($i = 0; $i -lt $instances.Count; $i++) {
            $mark = if ($instances[$i].selected) { '*' } else { ' ' }
            Write-Host ("  [{0}] {1} {2} ({3})  [{4}]" -f ($i + 1), $mark, $instances[$i].name, $instances[$i].version, $instances[$i].home)
        }
        $pick = Read-Host ("Number (default {0}: {1})" -f ($defaultIdx + 1), $instances[$defaultIdx].name)
        $idx = 0
        if ([int]::TryParse($pick, [ref]$idx) -and $idx -ge 1 -and $idx -le $instances.Count) {
            $chosen = $instances[$idx - 1]
        } else {
            $chosen = $instances[$defaultIdx]
        }
    }
    $SelectedInstName = [string]$chosen.name
    $SelectedInstDir  = [string]$chosen.home
    $SelectedInstVer  = [string]$chosen.version
} else {
    $SelectedInstName = $Instance
    $SelectedInstDir  = Join-Path $env:APPDATA 'horizon'
}

Write-Host ''
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Host '  Horizon JVM Bridge - Official Launcher Installer (GPL-3.0)' -ForegroundColor White
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Step 'OK' ("Horizon Launcher : {0}" -f $HorizonLauncher) 'Green'
Write-Step 'OK' ("Native Mod Dir   : {0}" -f $NativeModDir) 'Green'
Write-Step 'OK' ("Target Instance  : {0} ({1})" -f $(if ($SelectedInstName) { $SelectedInstName } else { '(default)' }), $SelectedInstDir) 'Green'
if ($SelectedInstVer) {
    Write-Step 'OK' ("Instance Version : {0}" -f $SelectedInstVer) 'Green'
}

# ---- 3. Auto-detect installed Horizon base commit pins (read-only) ----
$versionsRoot = Join-Path $env:APPDATA 'horizon-launcher\versions'
$detectedHorizon = $null
$detectedMixins = $null
$detectedGame = $null

# 3a. Try dist\*\releases.json first (works for fresh base releases like nightly-2026-12-25-0342a42)
$distRoot = Join-Path $env:APPDATA 'horizon-launcher\dist'
if ($SelectedInstVer -and (Test-Path -LiteralPath $distRoot)) {
    $shortRev = if ($SelectedInstVer -match '([0-9a-f]{7})(?:-|$)') { $Matches[1] } else { $null }
    $relFile = Get-ChildItem -LiteralPath $distRoot -Recurse -Filter 'releases.json' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($relFile -and $shortRev) {
        try {
            $rj = Get-Content -LiteralPath $relFile.FullName -Raw | ConvertFrom-Json
            $payload = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($rj.payload)) | ConvertFrom-Json
            $objNames = @($payload.objects.PSObject.Properties.Name)
            $hObj = $objNames | Where-Object { $_ -like "horizon@$shortRev*" } | Select-Object -First 1
            if ($hObj) { $detectedHorizon = $hObj.Substring('horizon@'.Length) }
            $mObjs = @($objNames | Where-Object { $_ -like 'horizon-mixins@*' } | Sort-Object { $payload.objects.$_.date } -Descending)
            if ($mObjs.Count -gt 0) { $detectedMixins = $mObjs[0].Substring('horizon-mixins@'.Length) }
            $tagEntry = $payload.tags | Where-Object { $_.tag -like "*$shortRev*" -and $_.minecraft } | Select-Object -First 1
            if ($tagEntry) { $detectedGame = [string]$tagEntry.minecraft }
        } catch {}
    }
}

# 3b. Fallback to native-mods.json in versions/
if ((-not $detectedHorizon -or -not $detectedMixins) -and (Test-Path -LiteralPath $versionsRoot)) {
    $nm = $null
    if ($SelectedInstVer) {
        $exactNm = Join-Path $versionsRoot "$SelectedInstVer\native-mods.json"
        if (Test-Path -LiteralPath $exactNm) { $nm = Get-Item -LiteralPath $exactNm }
    }
    if (-not $nm) {
        $nm = Get-ChildItem -LiteralPath $versionsRoot -Recurse -Depth 2 -Filter 'native-mods.json' -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
    }
    if ($nm) {
        try {
            $meta = Get-Content -LiteralPath $nm.FullName -Raw | ConvertFrom-Json
            if (-not $detectedHorizon -and $meta.horizon -and $meta.horizon.Length -eq 40) { $detectedHorizon = $meta.horizon }
            if (-not $detectedMixins -and $meta.horizon_mixins -and $meta.horizon_mixins.Length -eq 40) { $detectedMixins = $meta.horizon_mixins }
        } catch {}
    }
}
if ($detectedHorizon) {
    Write-Step 'OK' ("Detected Horizon commit : {0} (MC {1})" -f $detectedHorizon, $(if ($detectedGame) { $detectedGame } else { '26.4.1' })) 'Green'
}

if ($DryRun) {
    Write-Host ''
    Write-Step 'DRYRUN' 'Would perform these steps (no files in %APPDATA%\horizon modified):' 'Yellow'
    if ($detectedHorizon -and $detectedMixins) {
        Write-Host ("  1. Verify [native] pins: horizon={0}, mixins={1}" -f $detectedHorizon, $detectedMixins)
    }
    Write-Host ("  2. Run sync-java-mods.ps1 -InstanceDir `"{0}`"" -f $SelectedInstDir)
    $instFlag = if ($SelectedInstName) { "--instance `"$SelectedInstName`" " } else { '' }
    Write-Host ("  3. Run: `"{0}`" native-build `"{1}`" {2}--trust-native-code" -f $HorizonLauncher, $NativeModDir, $instFlag)
    Write-Step 'PASS' 'DryRun verified cleanly.' 'Green'
    exit 0
}

# Sync [native] pins in horizon-mod.toml if detected commit differs
if ($detectedHorizon -and $detectedMixins) {
    $tomlPath = Join-Path $NativeModDir 'horizon-mod.toml'
    $tomlText = Get-Content -LiteralPath $tomlPath -Raw
    $updated = $tomlText -replace 'horizon\s*=\s*"[0-9a-f]{40}"', "horizon = `"$detectedHorizon`""
    $updated = $updated  -replace 'mixins\s*=\s*"[0-9a-f]{40}"',  "mixins = `"$detectedMixins`""
    if ($detectedGame) {
        $updated = $updated -replace 'game\s*=\s*"[^"]+"', "game = `"$detectedGame`""
    }
    if ($updated -ne $tomlText) {
        [System.IO.File]::WriteAllText($tomlPath, $updated, (New-Object System.Text.UTF8Encoding($false)))
        Write-Step 'PIN' 'Updated [native] commit pins to match installed Horizon Launcher version.' 'Cyan'
    }
}

# Ensure Cargo.lock exists
if (-not (Test-Path -LiteralPath (Join-Path $NativeModDir 'Cargo.lock'))) {
    Write-Step 'LOCK' 'Generating Cargo.lock via horizon-launcher native-lock...' 'Cyan'
    $lkCode = Invoke-LauncherClean $HorizonLauncher @('native-lock', $NativeModDir)
    if ($lkCode -ne 0) { throw "horizon-launcher native-lock failed (exit $lkCode)" }
}

# Run Sync-Java-Mods (Preflight + Pre-Harvester)
if (-not $SkipSync) {
    $syncParams = @{ InstanceDir = $SelectedInstDir }
    if ($NoPrompt) { $syncParams['NoPrompt'] = $true }
    & (Join-Path $PSScriptRoot 'sync-java-mods.ps1') @syncParams
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

# Compile & Install Native Mod ONCE into Official Horizon Launcher!
Write-Host ''
Write-Step 'BUILD' 'Compiling horizon_jvm_bridge Native Mod via Official Horizon Launcher (one-time ~60s)...' 'Cyan'
Write-Host '  (Progress output below is normal - please wait until [DONE] appears.)' -ForegroundColor DarkGray
$nbArgs = @('native-build', $NativeModDir, '--trust-native-code')
if ($SelectedInstName) { $nbArgs += @('--instance', $SelectedInstName) }

$nbCode = Invoke-LauncherClean $HorizonLauncher $nbArgs
if ($nbCode -ne 0) {
    Write-Step 'FAIL' ("horizon-launcher native-build failed with exit code {0}." -f $nbCode) 'Red'
    Write-Host ("       See build log: {0}" -f (Join-Path $env:APPDATA 'horizon-launcher\native\build.log')) -ForegroundColor Yellow
    exit $nbCode
}

$javaModsDir = Join-Path $SelectedInstDir 'java-mods'
$syncBatPath = Join-Path $RootDir 'Sync-Java-Mods.bat'
$mcDisplay = if ($detectedGame) { $detectedGame } else { '26.4.1' }
$installedJars = @(Get-ChildItem -LiteralPath $javaModsDir -Filter '*.jar' -ErrorAction SilentlyContinue | Where-Object { $_.Name -notlike '*fabric-api*' })

Write-Host ''
Write-Host '======================================================================' -ForegroundColor Green
Write-Step 'DONE' 'Horizon JVM Bridge installed into Official Horizon Launcher!' 'Green'
Write-Host '======================================================================' -ForegroundColor Green
Write-Host ''
Write-Host '  [MODS FOLDER] Put your Java mod .jar files here:' -ForegroundColor Cyan
Write-Host ("    {0}" -f $javaModsDir) -ForegroundColor Yellow
Write-Host ("    (Currently detected: {0} mod .jar file(s); supports Fabric & NeoForge MC {1})" -f $installedJars.Count, $mcDisplay) -ForegroundColor DarkGray
Write-Host ''
Write-Host '  [HOW TO USE]' -ForegroundColor White
Write-Host '    Step 1: Copy Fabric or NeoForge .jar mod files into the [MODS FOLDER] above.' -ForegroundColor Gray
Write-Host ("    Step 2: Double-click Sync-Java-Mods.bat ({0})" -f $syncBatPath) -ForegroundColor Gray
Write-Host '            -> Only needed when you ADD, REMOVE, or UPDATE Java mods (~10s, no Rust rebuild).' -ForegroundColor DarkGray
Write-Host '    Step 3: Open Official Horizon Launcher and click PLAY!' -ForegroundColor Gray
Write-Host '            -> Next time you restart your PC, just open Horizon Launcher and click PLAY directly.' -ForegroundColor DarkGray
Write-Host ''
Write-Host '  [NOTE] You do NOT need to run Install-To-Horizon-Launcher.bat again' -ForegroundColor DarkGray
Write-Host '         unless Horizon Launcher updates to a new version or you update the bridge.' -ForegroundColor DarkGray

if (-not $NoPrompt -and $installedJars.Count -eq 0) {
    Write-Host ''
    $openAns = Read-Host '  Open the java-mods folder now so you can drop mods in? [Y/n]'
    if ([string]::IsNullOrWhiteSpace($openAns) -or $openAns.Trim().ToLowerInvariant().StartsWith('y')) {
        Start-Process explorer.exe -ArgumentList "`"$javaModsDir`""
    }
}
exit 0
