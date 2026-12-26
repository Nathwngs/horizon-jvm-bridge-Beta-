param(
    [string]$World = "",
    [string]$ModsDir = "",
    [string]$FabricApiJar = "",
    [switch]$Offscreen,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$bridge = Split-Path -Parent $PSScriptRoot
$repo   = Join-Path (Split-Path -Parent $bridge) 'horizon-main'

if (-not $SkipBuild) {
    Write-Host '=== [1/2] Building Java 25 bridge jars ==='
    & (Join-Path $PSScriptRoot 'build-java.ps1')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    Write-Host '=== [2/2] Building Horizon (fast profile + jvm-bridge feature) ==='
    if (-not $env:HORIZON_GAME_BUILD_ID) { $env:HORIZON_GAME_BUILD_ID = 'local-jvm-bridge' }
    Push-Location $repo
    try {
        cargo build --profile fast -p horizon-game --features jvm-bridge
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    } finally {
        Pop-Location
    }
}

# Locate prepared 26.3 resources (read-only) from local checkout or Horizon launcher
$resCandidates = @(
    (Join-Path $repo '.local\horizon-client\26.3'),
    (Join-Path $env:APPDATA 'horizon-launcher\minecraft\26.3')
)
$resources = $null
foreach ($c in $resCandidates) {
    if (Test-Path (Join-Path $c 'horizon-prepare.json')) {
        $resources = $c
        break
    }
}
if (-not $resources) {
    # Check horizon-launcher versions/.local/horizon-client/26.3 (newest first)
    $versRoot = Join-Path $env:APPDATA 'horizon-launcher\versions'
    if (Test-Path $versRoot) {
        $hit = Get-ChildItem -LiteralPath $versRoot -Directory -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending |
            ForEach-Object { Join-Path $_.FullName '.local\horizon-client\26.3' } |
            Where-Object { Test-Path (Join-Path $_ 'horizon-prepare.json') } |
            Select-Object -First 1
        if ($hit) { $resources = $hit }
    }
}
if (-not $resources) {
    throw "Prepared 26.3 resources not found. Run horizon-prepare or launch Horizon once first."
}

# Completely isolated sandbox home (never touches %APPDATA%\horizon!)
$sandboxHome = Join-Path $bridge 'sandbox\horizon-home'
New-Item -ItemType Directory -Force -Path $sandboxHome | Out-Null

$resolvedModsDir = if ($ModsDir -and (Test-Path $ModsDir)) { $ModsDir } else { Join-Path $bridge 'sandbox\java-mods' }
if (-not $World) {
    $World = if ($ModsDir) { 'WaystonesClean' } else { 'BridgeParityTest' }
}

# Auto-detect official Fabric API 26.3 jar if not already inside modsDir
if (-not $FabricApiJar) {
    $hasFapiInMods = Get-ChildItem -LiteralPath $resolvedModsDir -Filter '*fabric-api*.jar' -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $hasFapiInMods) {
        $fapiCandidates = @(
            (Join-Path $bridge 'build\fabric-api-26.3.jar'),
            (Join-Path $env:USERPROFILE 'curseforge\minecraft\Instances')
        )
        foreach ($cand in $fapiCandidates) {
            if (Test-Path -LiteralPath $cand -PathType Leaf) {
                $FabricApiJar = $cand; break
            } elseif (Test-Path -LiteralPath $cand -PathType Container) {
                $found = Get-ChildItem -LiteralPath $cand -Recurse -Filter '*fabric-api*26.3*.jar' -ErrorAction SilentlyContinue | Select-Object -First 1
                if ($found) { $FabricApiJar = $found.FullName; break }
            }
        }
    }
}

$env:HORIZON_HOME = $sandboxHome
$env:HORIZON_JVM_BRIDGE_DIR = $bridge
$env:HORIZON_JAVA_MODS = $resolvedModsDir
if ($FabricApiJar -and (Test-Path -LiteralPath $FabricApiJar)) {
    $env:HORIZON_FABRIC_API = $FabricApiJar
}
$env:HORIZON_JDK25 = 'C:\Program Files\Java\jdk-25.0.4'

$exe = Join-Path $repo 'target\fast\horizon-client.exe'
$argsList = @(
    '--resources', $resources,
    '--home', $sandboxHome,
    '--game-dir', $sandboxHome,
    '--world', $World,
    '--creative'
)
if ($Offscreen) {
    $env:HORIZON_NO_AUDIO = '1'
    $reportPath = Join-Path $sandboxHome 'smoke-report.json'
    $argsList += @('--offscreen', '--world-frames', '60', '--timeout-seconds', '90', '--smoke-report', $reportPath)
}

Write-Host "Launching Horizon (sandboxed) with Java mods from $($env:HORIZON_JAVA_MODS)"
Write-Host "  Resources: $resources"
Write-Host "  Game dir : $sandboxHome"
& $exe @argsList
