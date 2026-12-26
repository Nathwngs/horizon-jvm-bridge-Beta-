<#
.SYNOPSIS
    Horizon JVM Bridge - Smart Launcher & Preflight Auto-Setup (GPL-3.0)
.DESCRIPTION
    Works in both Portable Release layout (bin\horizon-client.exe + bin\jvm-bridge\)
    and Developer Checkout layout (..\horizon-main\target\fast\horizon-client.exe + build\).
    Performs 5 preflight checks before starting Horizon with Fabric 26.3 Java mods:
      1. Official Minecraft 26.3 client jar (read-only from user's .minecraft)
      2. Horizon 26.3 prepared resources (horizon-prepare.json)
      3. Java 25 runtime (auto-downloads portable Eclipse Temurin JRE 25 if missing)
      4. Fabric API 26.3 (auto-downloads official jar from Modrinth if missing)
      5. java-mods\ folder discovery (auto-creates & opens Explorer if empty)
#>
param(
    [string]$ModsDir = "",
    [string]$World = "",
    [string]$GameDir = "",
    [switch]$CheckOnly,
    [switch]$NoPrompt,
    [switch]$OpenMods,
    [switch]$Creative,
    [switch]$Offscreen
)

$ErrorActionPreference = 'Stop'
$UserAgent = 'HorizonJvmBridge-Starter/0.1 (GPL-3.0)'

# Enable TLS 1.2 for PowerShell 5.1 downloads (Adoptium / Modrinth)
try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
} catch {}

$RootDir = Split-Path -Parent $PSScriptRoot
$RepoRoot = Join-Path (Split-Path -Parent $RootDir) 'horizon-main'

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

# ---- 0. Resolve layout (Portable Release vs Dev Checkout) ----
$ExePath = $null
$BridgeDir = $null
$Layout = 'dev'

$portableExe = Join-Path $RootDir 'bin\horizon-client.exe'
$devFastExe  = Join-Path $RepoRoot 'target\fast\horizon-client.exe'
$devRelExe   = Join-Path $RepoRoot 'target\release\horizon-client.exe'

if (Test-Path -LiteralPath $portableExe) {
    $ExePath = $portableExe
    $BridgeDir = Join-Path $RootDir 'bin\jvm-bridge'
    $Layout = 'portable'
} elseif (Test-Path -LiteralPath $devFastExe) {
    $ExePath = $devFastExe
    $BridgeDir = Join-Path $RootDir 'build'
    $Layout = 'dev'
} elseif (Test-Path -LiteralPath $devRelExe) {
    $ExePath = $devRelExe
    $BridgeDir = Join-Path $RootDir 'build'
    $Layout = 'dev'
}

if (-not $ModsDir) {
    $ModsDir = Join-Path $RootDir 'java-mods'
}
if (-not (Test-Path -LiteralPath $ModsDir)) {
    New-Item -ItemType Directory -Force -Path $ModsDir | Out-Null
}
$readmeHint = Join-Path $ModsDir 'PUT_FABRIC_26.3_MODS_HERE.txt'
if (-not (Test-Path -LiteralPath $readmeHint)) {
    @(
        'Place Fabric 26.3 mod .jar files in this folder (java-mods).'
        'Example: balm-fabric-26.3-*.jar, shogi-fabric-26.3-*.jar, waystones-fabric-26.3-*.jar'
        'Fabric API 26.3 is auto-detected / auto-downloaded by Start-Horizon.bat.'
    ) | Set-Content -LiteralPath $readmeHint -Encoding UTF8
}

if ($OpenMods) {
    Start-Process explorer.exe -ArgumentList "`"$ModsDir`""
    exit 0
}

if (-not $GameDir) {
    if ($Layout -eq 'portable') {
        $GameDir = Join-Path $RootDir 'game'
    } else {
        $GameDir = Join-Path $RootDir 'sandbox\horizon-home'
    }
}
New-Item -ItemType Directory -Force -Path $GameDir | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $GameDir 'config') | Out-Null

Write-Host ''
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Host '  Horizon JVM Bridge - Smart Launcher (GPL-3.0)' -ForegroundColor White
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Host ("  Layout   : {0}" -f $Layout)
Write-Host ("  Mods dir : {0}" -f $ModsDir)
Write-Host ("  Game dir : {0}" -f $GameDir)
Write-Host ''

$FailedChecks = New-Object System.Collections.Generic.List[string]

# ---- 1. Check Horizon executable & Bridge jars ----
if (-not $ExePath -or -not (Test-Path -LiteralPath $ExePath)) {
    $FailedChecks.Add('horizon-client.exe not found. Build Horizon with `--features jvm-bridge` or extract full release zip.')
    Write-Step 'FAIL' 'horizon-client.exe not found' 'Red'
} else {
    Write-Step 'OK' ("Horizon executable: {0}" -f $ExePath) 'Green'
}

$coreJar = if ($BridgeDir) { Join-Path $BridgeDir 'horizon-bridge-core.jar' } else { '' }
$fabJar  = if ($BridgeDir) { Join-Path $BridgeDir 'horizon-adapter-fabric.jar' } else { '' }
if (-not ($coreJar -and (Test-Path -LiteralPath $coreJar) -and (Test-Path -LiteralPath $fabJar))) {
    $FailedChecks.Add('Bridge jars missing (horizon-bridge-core.jar / horizon-adapter-fabric.jar). Run scripts\build-java.ps1.')
    Write-Step 'FAIL' 'Bridge jars missing in build/ or bin/jvm-bridge/' 'Red'
} else {
    Write-Step 'OK' ("Bridge jars: {0}" -f $BridgeDir) 'Green'
}

# ---- 2. Check Official Minecraft 26.3 ----
$McDir = if ($env:HORIZON_MC_DIR) { $env:HORIZON_MC_DIR } else { Join-Path $env:APPDATA '.minecraft' }
$McJar = Join-Path $McDir 'versions\26.3\26.3.jar'
if (Test-Path -LiteralPath $McJar) {
    Write-Step 'OK' ("Official Minecraft 26.3: {0}" -f $McJar) 'Green'
} else {
    $FailedChecks.Add("Official Minecraft 26.3 jar not found at $McJar. Install & launch Minecraft 26.3 once in official Minecraft Launcher.")
    Write-Step 'FAIL' ("Minecraft 26.3 not found at {0}" -f $McJar) 'Red'
    Write-Host '       Fix: Open official Minecraft Launcher, create/play a 26.3 profile once, then re-run.' -ForegroundColor Yellow
}

# ---- 3. Check Horizon 26.3 prepared resources ----
$Resources = $null
$resCandidates = @(
    (Join-Path $RepoRoot '.local\horizon-client\26.3'),
    (Join-Path $RootDir 'resources\26.3'),
    (Join-Path $env:APPDATA 'horizon-launcher\minecraft\26.3')
)
foreach ($c in $resCandidates) {
    if (Test-Path -LiteralPath (Join-Path $c 'horizon-prepare.json')) {
        $Resources = $c; break
    }
}
if (-not $Resources) {
    $versRoot = Join-Path $env:APPDATA 'horizon-launcher\versions'
    if (Test-Path -LiteralPath $versRoot) {
        $hit = Get-ChildItem -LiteralPath $versRoot -Directory -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending |
            ForEach-Object { Join-Path $_.FullName '.local\horizon-client\26.3' } |
            Where-Object { Test-Path -LiteralPath (Join-Path $_ 'horizon-prepare.json') } |
            Select-Object -First 1
        if ($hit) { $Resources = $hit }
    }
}
if ($Resources) {
    Write-Step 'OK' ("Horizon 26.3 resources: {0}" -f $Resources) 'Green'
} else {
    $FailedChecks.Add('Horizon 26.3 prepared resources (horizon-prepare.json) not found. Launch Horizon Launcher 26.3 once.')
    Write-Step 'FAIL' 'Horizon 26.3 prepared resources not found' 'Red'
    Write-Host '       Fix: Launch official Horizon Launcher for 26.3 once so resources prepare automatically.' -ForegroundColor Yellow
}

# ---- 4. Check Java 25 Runtime (with optional Adoptium JRE 25 auto-download) ----
function Find-Java25Home {
    $candidates = New-Object System.Collections.Generic.List[string]
    $portableJreRoot = Join-Path $RootDir 'runtime\jre-25'
    if (Test-Path -LiteralPath $portableJreRoot) {
        $candidates.Add($portableJreRoot)
        Get-ChildItem -LiteralPath $portableJreRoot -Directory -ErrorAction SilentlyContinue |
            ForEach-Object { $candidates.Add($_.FullName) }
    }
    if ($env:HORIZON_JDK25) { $candidates.Add($env:HORIZON_JDK25) }
    if ($env:JAVA_HOME)     { $candidates.Add($env:JAVA_HOME) }
    foreach ($base in @('C:\Program Files\Java', 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Microsoft')) {
        if (Test-Path -LiteralPath $base) {
            Get-ChildItem -LiteralPath $base -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '25' } |
                Sort-Object Name -Descending |
                ForEach-Object { $candidates.Add($_.FullName) }
        }
    }
    foreach ($dir in $candidates) {
        if (-not $dir) { continue }
        $dll = Join-Path $dir 'bin\server\jvm.dll'
        $javaExe = Join-Path $dir 'bin\java.exe'
        if ((Test-Path -LiteralPath $dll) -and (Test-Path -LiteralPath $javaExe)) {
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try {
                $verLine = (& $javaExe -version 2>&1 | Select-Object -First 1) -as [string]
            } finally {
                $ErrorActionPreference = $prevEap
            }
            if ($verLine -match '"25(\.|")') {
                return $dir
            }
        }
    }
    return $null
}

$Java25Home = Find-Java25Home
if ($Java25Home) {
    Write-Step 'OK' ("Java 25 runtime: {0}" -f $Java25Home) 'Green'
} elseif ($CheckOnly) {
    $FailedChecks.Add('Java 25 runtime not found (run without -CheckOnly to auto-download portable Eclipse Temurin JRE 25).')
    Write-Step 'WARN' 'Java 25 runtime not found (auto-download available on normal launch)' 'Yellow'
} else {
    Write-Step 'SETUP' 'Java 25 runtime not found on this PC.' 'Yellow'
    if (Ask-YesNo 'Download portable Eclipse Temurin JRE 25 (~56 MB) from Adoptium into runtime\jre-25?' $true) {
        try {
            $apiUrl = 'https://api.adoptium.net/v3/assets/latest/25/hotspot?os=windows&architecture=x64&image_type=jre'
            $assets = Invoke-RestMethod -Uri $apiUrl -Headers @{ 'User-Agent' = $UserAgent } -TimeoutSec 20
            $pkg = $assets | Select-Object -First 1 | ForEach-Object { $_.binary.package }
            if (-not $pkg -or -not $pkg.link) { throw 'Adoptium API returned no JRE 25 package.' }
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
            if ($Java25Home) {
                Write-Step 'OK' ("Installed portable JRE 25: {0}" -f $Java25Home) 'Green'
            } else {
                throw 'Extracted JRE 25 archive did not contain bin\server\jvm.dll.'
            }
        } catch {
            $FailedChecks.Add("Failed downloading JRE 25: $_")
            Write-Step 'FAIL' ("JRE 25 download failed: {0}" -f $_) 'Red'
        }
    } else {
        $FailedChecks.Add('Java 25 runtime required. Install Temurin/Oracle JDK 25 or set HORIZON_JDK25.')
    }
}

# ---- 5. Check Fabric API 26.3 (with optional Modrinth auto-download) ----
function Find-FabricApi263 {
    $inMods = Get-ChildItem -LiteralPath $ModsDir -Filter '*fabric-api*.jar' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($inMods) { return $inMods.FullName }

    $rtFapi = Join-Path $RootDir 'runtime\fabric-api'
    if (Test-Path -LiteralPath $rtFapi) {
        $hit = Get-ChildItem -LiteralPath $rtFapi -Filter '*fabric-api*26.3*.jar' -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }

    $buildFapi = Join-Path $RootDir 'build\fabric-api-26.3.jar'
    if (Test-Path -LiteralPath $buildFapi) { return $buildFapi }

    $cfRoot = Join-Path $env:USERPROFILE 'curseforge\minecraft\Instances'
    if (Test-Path -LiteralPath $cfRoot) {
        $hit = Get-ChildItem -LiteralPath $cfRoot -Recurse -Filter '*fabric-api*26.3*.jar' -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    return $null
}

$FabricApiJar = Find-FabricApi263
if ($FabricApiJar) {
    Write-Step 'OK' ("Fabric API 26.3: {0}" -f $FabricApiJar) 'Green'
} elseif ($CheckOnly) {
    Write-Step 'WARN' 'Fabric API 26.3 not found locally (auto-download from Modrinth available on normal launch)' 'Yellow'
} else {
    Write-Step 'SETUP' 'Fabric API 26.3 not found.' 'Yellow'
    if (Ask-YesNo 'Download official Fabric API for MC 26.3 from Modrinth into runtime\fabric-api?' $true) {
        try {
            $mrUri = 'https://api.modrinth.com/v2/project/P7dR8mSH/version?loaders=%5B%22fabric%22%5D'
            $vers = Invoke-RestMethod -Uri $mrUri -Headers @{ 'User-Agent' = $UserAgent } -TimeoutSec 20
            $v263 = $vers | Where-Object { $_.game_versions -contains '26.3' } | Select-Object -First 1
            if (-not $v263) { throw 'No Fabric API 26.3 release found on Modrinth.' }
            $file = $v263.files | Where-Object { $_.primary } | Select-Object -First 1
            if (-not $file) { $file = $v263.files | Select-Object -First 1 }
            $rtFapi = Join-Path $RootDir 'runtime\fabric-api'
            New-Item -ItemType Directory -Force -Path $rtFapi | Out-Null
            $destJar = Join-Path $rtFapi $file.filename
            Write-Step 'DL' ("Downloading {0} from Modrinth..." -f $file.filename) 'Cyan'
            Invoke-WebRequest -Uri $file.url -OutFile $destJar -Headers @{ 'User-Agent' = $UserAgent } -UseBasicParsing
            $FabricApiJar = $destJar
            Write-Step 'OK' ("Installed Fabric API 26.3: {0}" -f $FabricApiJar) 'Green'
        } catch {
            Write-Step 'WARN' ("Fabric API auto-download failed: {0} (you can manually place fabric-api-*-26.3.jar in java-mods\)" -f $_) 'Yellow'
        }
    }
}

# ---- 6. Inspect java-mods\ folder ----
$modJars = @(Get-ChildItem -LiteralPath $ModsDir -Filter '*.jar' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notlike '*fabric-api*' })
if ($modJars.Count -gt 0) {
    Write-Step 'OK' ("Found {0} Java mod(s) in java-mods\:" -f $modJars.Count) 'Green'
    foreach ($mj in $modJars) {
        Write-Host ("       - {0}" -f $mj.Name) -ForegroundColor Gray
    }
} else {
    Write-Step 'INFO' ("No mod .jar files in {0} yet." -f $ModsDir) 'Yellow'
    if (-not $CheckOnly -and -not $NoPrompt) {
        Write-Host '       Opening java-mods\ folder so you can drop Fabric 26.3 .jar mods inside.' -ForegroundColor Yellow
        Start-Process explorer.exe -ArgumentList "`"$ModsDir`""
        if (-not (Ask-YesNo 'Continue launching Horizon now?' $true)) {
            exit 0
        }
    }
}

if ($FailedChecks.Count -gt 0) {
    Write-Host ''
    Write-Step 'ERROR' 'Preflight checks failed:' 'Red'
    foreach ($err in $FailedChecks) {
        Write-Host ("  * {0}" -f $err) -ForegroundColor Red
    }
    exit 1
}

if ($CheckOnly) {
    Write-Host ''
    Write-Step 'PASS' 'All preflight checks passed! Ready to launch.' 'Green'
    exit 0
}

# ---- 7. Launch Horizon with isolated game directory ----
$env:HORIZON_HOME = $GameDir
$env:HORIZON_JVM_BRIDGE_DIR = $RootDir
$env:HORIZON_JAVA_MODS = $ModsDir
$env:HORIZON_MC_DIR = $McDir
$env:HORIZON_JDK25 = $Java25Home
if ($FabricApiJar -and (Test-Path -LiteralPath $FabricApiJar)) {
    $env:HORIZON_FABRIC_API = $FabricApiJar
}

$argsList = @(
    '--resources', $Resources,
    '--home', $GameDir,
    '--game-dir', $GameDir
)
if ($World) {
    $argsList += @('--world', $World)
}
if ($Creative) {
    $argsList += '--creative'
}
if ($Offscreen) {
    $env:HORIZON_NO_AUDIO = '1'
    $reportPath = Join-Path $GameDir 'smoke-report.json'
    $argsList += @('--offscreen', '--world-frames', '60', '--timeout-seconds', '90', '--smoke-report', $reportPath)
}

Write-Host ''
Write-Step 'LAUNCH' 'Starting Horizon with JVM Bridge...' 'Cyan'
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & $ExePath @argsList
    $exitCode = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $prevEap
}

if ($exitCode -ne 0) {
    Write-Host ''
    Write-Step 'WARN' ("Horizon exited with code {0}." -f $exitCode) 'Yellow'
    Write-Host ("  Bridge log : {0}" -f (Join-Path $GameDir 'logs\horizon-jvm-bridge.log')) -ForegroundColor Yellow
    Write-Host ("  Client log : {0}" -f (Join-Path $GameDir 'logs\latest.log')) -ForegroundColor Yellow
}
exit $exitCode
