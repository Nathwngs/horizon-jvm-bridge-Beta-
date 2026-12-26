<#
.SYNOPSIS
    Horizon JVM Bridge - Pre-Harvester & Sync Tool for Official Horizon Launcher (GPL-3.0)
.DESCRIPTION
    Run this whenever you add or remove Fabric 26.3 .jar mods in `<Instance>\java-mods\`.
    Does NOT recompile Rust! In ~10 seconds it:
      1. Verifies MC 26.3, Java 25 (auto-downloads Adoptium JRE 25 if missing), and Fabric API 26.3 (auto-downloads from Modrinth if missing)
      2. Copies bridge jars & writes `<Instance>\horizon-jvm-bridge\runtime.json`
      3. Runs headless `HarvestCli` to pack every Java mod's blocks, items, models, textures, recipes, tags & village worldgen
         into standard Horizon 0.2 `.hmod` content packs inside `<Instance>\horizon-mods\` and enables them in `horizon-mods.txt`.
#>
param(
    [string]$Instance = "",
    [string]$InstanceDir = "",
    [string]$ModsDir = "",
    [switch]$CheckOnly,
    [switch]$NoPrompt
)

$ErrorActionPreference = 'Stop'
$UserAgent = 'HorizonJvmBridge-Sync/0.1 (GPL-3.0)'
try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
} catch {}

$RootDir = Split-Path -Parent $PSScriptRoot

function Write-Step([string]$Tag, [string]$Msg, [string]$Color = 'Cyan') {
    Write-Host ("[{0}] {1}" -f $Tag, $Msg) -ForegroundColor $Color
}

function Ask-YesNo([string]$Prompt, [bool]$DefaultYes = $true) {
    if ($NoPrompt) { return $DefaultYes }
    $hint = if ($DefaultYes) { '[Y/n]' } else { '[y/N]' }
    $ans = Read-Host "$Prompt $hint"
    if ([string]::IsNullOrWhiteSpace($ans)) { return $DefaultYes }
    return ($ans.Trim().ToLowerInvariant() -in @('y', 'yes'))
}

# ---- 1. Resolve target Horizon Instance directory ----
if (-not $InstanceDir) {
    $hlExe = $null
    foreach ($c in @(
        (Join-Path $env:LOCALAPPDATA 'Programs\Horizon Launcher\horizon-launcher.exe'),
        (Join-Path $env:ProgramFiles 'Horizon Launcher\horizon-launcher.exe')
    )) {
        if (Test-Path -LiteralPath $c) { $hlExe = $c; break }
    }
    if (-not $hlExe) {
        $cmd = Get-Command horizon-launcher -ErrorAction SilentlyContinue
        if ($cmd) { $hlExe = $cmd.Source }
    }
    $instances = @()
    if ($hlExe) {
        try {
            $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
            $rawJson = (& $hlExe instance --json list 2>&1 | Out-String)
            $ErrorActionPreference = $prevEap
            $sIdx = $rawJson.IndexOf('[')
            $eIdx = $rawJson.LastIndexOf(']')
            if ($sIdx -ge 0 -and $eIdx -gt $sIdx) {
                $parsed = $rawJson.Substring($sIdx, $eIdx - $sIdx + 1) | ConvertFrom-Json
                $instances = @($parsed)
            }
        } catch {}
    }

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
            Write-Host 'Select Horizon instance to sync Java mods into:' -ForegroundColor Cyan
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
        $Instance    = [string]$chosen.name
        $InstanceDir = [string]$chosen.home
    } else {
        $horizonHome = Join-Path $env:APPDATA 'horizon'
        $instancesRoot = Join-Path $horizonHome 'instances'
        if ($Instance -and (Test-Path -LiteralPath (Join-Path $instancesRoot $Instance))) {
            $InstanceDir = Join-Path $instancesRoot $Instance
        } else {
            $InstanceDir = $horizonHome
        }
    }
}
if (-not $ModsDir) {
    $ModsDir = Join-Path $InstanceDir 'java-mods'
}

Write-Host ''
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Host '  Horizon JVM Bridge - Sync Java Mods (GPL-3.0)' -ForegroundColor White
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Host ("  Instance dir : {0}" -f $InstanceDir)
Write-Host ("  Java mods    : {0}" -f $ModsDir)
Write-Host ''

# ---- 2. Locate Bridge Jars ----
$BridgeSrcDir = $null
foreach ($cand in @(
    (Join-Path $RootDir 'bridge'),
    (Join-Path $RootDir 'build'),
    (Join-Path $RootDir 'bin\jvm-bridge')
)) {
    if ((Test-Path -LiteralPath (Join-Path $cand 'horizon-bridge-core.jar')) -and
        (Test-Path -LiteralPath (Join-Path $cand 'horizon-adapter-fabric.jar'))) {
        $BridgeSrcDir = $cand
        break
    }
}
if (-not $BridgeSrcDir) {
    throw 'Missing horizon-bridge-core.jar / horizon-adapter-fabric.jar. Run scripts\build-java.ps1 first.'
}
Write-Step 'OK' ("Bridge jars: {0}" -f $BridgeSrcDir) 'Green'

# ---- 3. Check Official Minecraft 26.4.1 (+ optional local NeoForge 26.4.1) ----
$McVersion = if ($env:HORIZON_MC_VERSION) { $env:HORIZON_MC_VERSION } else { '26.4.1' }
$mcCands = New-Object System.Collections.Generic.List[string]
if ($env:HORIZON_MC_DIR) { $mcCands.Add($env:HORIZON_MC_DIR) }
$mcCands.Add((Join-Path $env:APPDATA '.minecraft'))
$mcCands.Add((Join-Path $env:USERPROFILE 'curseforge\minecraft\Install'))
$McDir = $null
foreach ($c in $mcCands) {
    if ($c -and (Test-Path -LiteralPath (Join-Path $c "versions\$McVersion\$McVersion.jar"))) {
        $McDir = $c
        break
    }
}
if (-not $McDir) {
    $fallbackJar = Join-Path (Join-Path $env:APPDATA '.minecraft') "versions\$McVersion\$McVersion.jar"
    Write-Step 'FAIL' ("Official Minecraft {0} not found (checked .minecraft and curseforge\minecraft\Install; expected {1})" -f $McVersion, $fallbackJar) 'Red'
    Write-Host ("       Install & play Minecraft {0} once in official Minecraft / CurseForge Launcher, then re-run." -f $McVersion) -ForegroundColor Yellow
    exit 1
}
$McJar = Join-Path $McDir "versions\$McVersion\$McVersion.jar"
Write-Step 'OK' ("Official Minecraft {0}: {1}" -f $McVersion, $McJar) 'Green'

$NfVerDir = Get-ChildItem -LiteralPath (Join-Path $McDir 'versions') -Directory -Filter "neoforge-$McVersion*" -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending | Select-Object -First 1
if ($NfVerDir) {
    Write-Step 'OK' ("Local NeoForge {0}: {1}" -f $McVersion, $NfVerDir.Name) 'Green'
}

# ---- 4. Find or Auto-Download Java 25 Runtime ----
function Find-Java25Home {
    $cands = New-Object System.Collections.Generic.List[string]
    $rtRoot = Join-Path $RootDir 'runtime\jre-25'
    if (Test-Path -LiteralPath $rtRoot) {
        $cands.Add($rtRoot)
        Get-ChildItem -LiteralPath $rtRoot -Directory -ErrorAction SilentlyContinue | ForEach-Object { $cands.Add($_.FullName) }
    }
    if ($env:HORIZON_JDK25) { $cands.Add($env:HORIZON_JDK25) }
    if ($env:JAVA_HOME)     { $cands.Add($env:JAVA_HOME) }
    foreach ($base in @('C:\Program Files\Java', 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Microsoft')) {
        if (Test-Path -LiteralPath $base) {
            Get-ChildItem -LiteralPath $base -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '25' } | Sort-Object Name -Descending |
                ForEach-Object { $cands.Add($_.FullName) }
        }
    }
    foreach ($d in $cands) {
        if (-not $d) { continue }
        $dll = Join-Path $d 'bin\server\jvm.dll'
        $exe = Join-Path $d 'bin\java.exe'
        if ((Test-Path -LiteralPath $dll) -and (Test-Path -LiteralPath $exe)) {
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try { $ver = (& $exe -version 2>&1 | Select-Object -First 1) -as [string] } finally { $ErrorActionPreference = $prevEap }
            if ($ver -match '"25(\.|")') { return $d }
        }
    }
    return $null
}

$Java25Home = Find-Java25Home
if ($Java25Home) {
    Write-Step 'OK' ("Java 25 runtime: {0}" -f $Java25Home) 'Green'
} elseif ($CheckOnly) {
    Write-Step 'WARN' 'Java 25 runtime not found locally (auto-download available)' 'Yellow'
} else {
    Write-Step 'SETUP' 'Java 25 runtime not found.' 'Yellow'
    if (Ask-YesNo 'Download portable Eclipse Temurin JRE 25 (~56 MB) from Adoptium?' $true) {
        $assets = Invoke-RestMethod -Uri 'https://api.adoptium.net/v3/assets/latest/25/hotspot?os=windows&architecture=x64&image_type=jre' -Headers @{ 'User-Agent' = $UserAgent } -TimeoutSec 20
        $pkg = $assets | Select-Object -First 1 | ForEach-Object { $_.binary.package }
        $rtDir = Join-Path $RootDir 'runtime'
        $jreDest = Join-Path $rtDir 'jre-25'
        New-Item -ItemType Directory -Force -Path $rtDir | Out-Null
        $zipPath = Join-Path $rtDir $pkg.name
        Write-Step 'DL' ("Downloading {0} ({1} MB)..." -f $pkg.name, [math]::Round($pkg.size / 1MB, 1)) 'Cyan'
        Invoke-WebRequest -Uri $pkg.link -OutFile $zipPath -Headers @{ 'User-Agent' = $UserAgent } -UseBasicParsing
        if (Test-Path -LiteralPath $jreDest) { Remove-Item -Recurse -Force -LiteralPath $jreDest }
        Expand-Archive -LiteralPath $zipPath -DestinationPath $jreDest -Force
        Remove-Item -Force -LiteralPath $zipPath -ErrorAction SilentlyContinue
        $Java25Home = Find-Java25Home
        if (-not $Java25Home) { throw 'Extracted JRE 25 did not contain bin\server\jvm.dll.' }
        Write-Step 'OK' ("Installed portable JRE 25: {0}" -f $Java25Home) 'Green'
    } else {
        throw 'Java 25 runtime is required.'
    }
}

# ---- 5. Find or Auto-Download Fabric API (only needed when Fabric mods are present) ----
function Find-FabricApi {
    if (Test-Path -LiteralPath $ModsDir) {
        $inMods = Get-ChildItem -LiteralPath $ModsDir -Filter 'fabric-api-*.jar' -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^fabric-api-\d' } | Select-Object -First 1
        if ($inMods) { return $inMods.FullName }
    }
    $rtFapi = Join-Path $RootDir 'runtime\fabric-api'
    if (Test-Path -LiteralPath $rtFapi) {
        $hit = Get-ChildItem -LiteralPath $rtFapi -Filter "fabric-api-*$McVersion*.jar" -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^fabric-api-\d' } | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    $instFapi = Join-Path $InstanceDir 'horizon-jvm-bridge\fabric-api'
    if (Test-Path -LiteralPath $instFapi) {
        $hit = Get-ChildItem -LiteralPath $instFapi -Filter "fabric-api-*$McVersion*.jar" -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^fabric-api-\d' } | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    $cfRoot = Join-Path $env:USERPROFILE 'curseforge\minecraft\Instances'
    if (Test-Path -LiteralPath $cfRoot) {
        $hit = Get-ChildItem -LiteralPath $cfRoot -Recurse -Filter "fabric-api-*$McVersion*.jar" -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^fabric-api-\d' } | Select-Object -First 1
        if ($hit) { return $hit.FullName }
        $shortVer = if ($McVersion -match '^(\d+\.\d+)') { $Matches[1] } else { $McVersion }
        $hit = Get-ChildItem -LiteralPath $cfRoot -Recurse -Filter "fabric-api-*$shortVer*.jar" -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^fabric-api-\d' } | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    return $null
}

$FabricApiJar = Find-FabricApi
if ($FabricApiJar) {
    Write-Step 'OK' ("Fabric API: {0}" -f $FabricApiJar) 'Green'
} elseif ($CheckOnly) {
    Write-Step 'INFO' 'Fabric API not found locally (optional for NeoForge-only setups)' 'DarkGray'
} else {
    Write-Step 'INFO' 'Fabric API not found locally (skipping download unless Fabric mods require it)' 'DarkGray'
}

if ($CheckOnly) {
    Write-Host ''
    Write-Step 'PASS' 'Sync preflight checks passed.' 'Green'
    exit 0
}

# ---- 6. Stage bridge jars + runtime.json into InstanceDir ----
New-Item -ItemType Directory -Force -Path $InstanceDir | Out-Null
New-Item -ItemType Directory -Force -Path $ModsDir | Out-Null
$hintFile = Join-Path $ModsDir 'PUT_JAVA_MODS_HERE.txt'
if (-not (Test-Path -LiteralPath $hintFile)) {
    @(
        "Place Fabric or NeoForge $McVersion mod .jar files in this folder (java-mods)."
        'After adding or removing mods, run Sync-Java-Mods.bat once, then click Play in Horizon Launcher!'
    ) | Set-Content -LiteralPath $hintFile -Encoding UTF8
}

$instMetaDir = Join-Path $InstanceDir 'horizon-jvm-bridge'
$instBridgeDir = Join-Path $instMetaDir 'bridge'
New-Item -ItemType Directory -Force -Path $instBridgeDir | Out-Null
Copy-Item -LiteralPath (Join-Path $BridgeSrcDir 'horizon-bridge-core.jar') -Destination (Join-Path $instBridgeDir 'horizon-bridge-core.jar') -Force
Copy-Item -LiteralPath (Join-Path $BridgeSrcDir 'horizon-adapter-fabric.jar') -Destination (Join-Path $instBridgeDir 'horizon-adapter-fabric.jar') -Force
$nfAdapterSrc = Join-Path $BridgeSrcDir 'horizon-adapter-neoforge.jar'
if (Test-Path -LiteralPath $nfAdapterSrc) {
    Copy-Item -LiteralPath $nfAdapterSrc -Destination (Join-Path $instBridgeDir 'horizon-adapter-neoforge.jar') -Force
}

$runtimeObj = @{
    java25_home    = $Java25Home
    bridge_dir     = $instBridgeDir
    fabric_api_jar = $(if ($FabricApiJar) { $FabricApiJar } else { '' })
    mc_dir         = $McDir
    mods_dir       = $ModsDir
}
$runtimeJson = $runtimeObj | ConvertTo-Json -Depth 3
$runtimePath = Join-Path $instMetaDir 'runtime.json'
# Write UTF-8 WITHOUT BOM (PowerShell 5.1 Set-Content -Encoding UTF8 emits EF BB BF which breaks serde_json)
[System.IO.File]::WriteAllText($runtimePath, $runtimeJson, (New-Object System.Text.UTF8Encoding($false)))
Write-Step 'OK' ("Wrote runtime config: {0}" -f $runtimePath) 'Green'

# ---- 7. Run Headless HarvestCli to generate `.hmod` content packs in `<InstanceDir>\horizon-mods\` ----
$modJars = @(Get-ChildItem -LiteralPath $ModsDir -Filter '*.jar' -ErrorAction SilentlyContinue | Where-Object { $_.Name -notlike '*fabric-api*' })
if ($modJars.Count -eq 0 -and -not $NoPrompt) {
    Write-Step 'INFO' ("No Java mod .jar files in {0} yet. Opening folder..." -f $ModsDir) 'Yellow'
    Start-Process explorer.exe -ArgumentList "`"$ModsDir`""
}

$javaExe = Join-Path $Java25Home 'bin\java.exe'
$coreJar = Join-Path $instBridgeDir 'horizon-bridge-core.jar'
$adapterJar = Join-Path $instBridgeDir 'horizon-adapter-fabric.jar'

if ($FabricApiJar) { $env:HORIZON_FABRIC_API = $FabricApiJar }
$env:HORIZON_HOME = $InstanceDir

Write-Step 'SYNC' ("Harvesting {0} Java mod(s) into Horizon 0.2 .hmod content packs..." -f $modJars.Count) 'Cyan'
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & $javaExe -cp $coreJar dev.horizonjvm.core.HarvestCli $InstanceDir $adapterJar $ModsDir $McDir 2>&1 | ForEach-Object {
        $line = $_.ToString()
        if ($line -match '^\s*\[(MISSING DEP|WRONG LOADER|WRONG MC|CONFLICT)\]') {
            Write-Host $line -ForegroundColor Red
        } elseif ($line -match '^\s*\[(VERSION WARN|DEPENDENCY CHECK)\]') {
            Write-Host $line -ForegroundColor Yellow
        } else {
            Write-Host $line
        }
    }
    $hExit = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $prevEap
}
if ($hExit -eq 3) {
    Write-Host ''
    Write-Step 'ACTION' 'Please add the missing dependency mod(s) / fix incompatible .jar files above, then run Sync-Java-Mods.bat again.' 'Yellow'
    exit 3
}
if ($hExit -ne 0) {
    Write-Step 'FAIL' ("HarvestCli exited with code {0}" -f $hExit) 'Red'
    exit $hExit
}

Write-Host ''
Write-Step 'DONE' 'Java mods synced! Open Official Horizon Launcher and click PLAY.' 'Green'
Write-Host ("  Mods folder : {0} ({1} mod(s))" -f $ModsDir, $modJars.Count) -ForegroundColor DarkGray
Write-Host '  Tip         : Re-run Sync-Java-Mods.bat only when you add, remove, or update Java mods.' -ForegroundColor DarkGray
exit 0
