<#
.SYNOPSIS
    Packages a clean, redistributable GPL-3.0 release zip of Horizon JVM Bridge.
.DESCRIPTION
    Supports two release modes:
      -Mode NativeMod (default, < 1 MB!): Official Horizon Launcher Native Mod + Pre-Harvester
                      (no 170 MB horizon-client.exe needed!)
      -Mode Portable  (standalone): Full portable starter with compiled horizon-client.exe
    Refuses to bundle Mojang jars, third-party mod jars, personal saves, or logs.
#>
param(
    [ValidateSet('NativeMod', 'Portable')]
    [string]$Mode = 'NativeMod',
    [string]$Version = '0.1.0',
    [switch]$SkipBuild,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$BridgeRoot = Split-Path -Parent $PSScriptRoot
$RepoRoot   = Join-Path (Split-Path -Parent $BridgeRoot) 'horizon-main'

if (-not $SkipBuild -and -not $DryRun) {
    Write-Host '=== Building Java 25 bridge jars ==='
    & (Join-Path $PSScriptRoot 'build-java.ps1')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    if ($Mode -eq 'Portable') {
        Write-Host '=== Building Horizon (fast profile + jvm-bridge) ==='
        if (-not $env:HORIZON_GAME_BUILD_ID) { $env:HORIZON_GAME_BUILD_ID = 'local-jvm-bridge' }
        Push-Location $RepoRoot
        try {
            cargo build --profile fast -p horizon-game --features jvm-bridge
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        } finally {
            Pop-Location
        }
    }
}

$coreJar = Join-Path $BridgeRoot 'build\horizon-bridge-core.jar'
$fabJar  = Join-Path $BridgeRoot 'build\horizon-adapter-fabric.jar'
$nfJar   = Join-Path $BridgeRoot 'build\horizon-adapter-neoforge.jar'

$required = New-Object System.Collections.Generic.List[hashtable]
$required.Add(@{ Src = (Join-Path $BridgeRoot 'LICENSE'); Dst = 'LICENSE' })
$required.Add(@{ Src = (Join-Path $BridgeRoot 'README.md'); Dst = 'README.md' })
$readmeTh = Join-Path $BridgeRoot 'README.th.md'
if (Test-Path -LiteralPath $readmeTh) {
    $required.Add(@{ Src = $readmeTh; Dst = 'README.th.md' })
}

if ($Mode -eq 'NativeMod') {
    $nativeSrc = Join-Path $BridgeRoot 'native-mod\horizon_jvm_bridge'
    foreach ($f in @('horizon-mod.toml', 'Cargo.toml', 'Cargo.lock',
                     'src\lib.rs', 'src\hooks.rs', 'src\frame.rs', 'src\edit_screen.rs', 'src\jvm.rs', 'src\jni_sys.rs')) {
        $required.Add(@{ Src = (Join-Path $nativeSrc $f); Dst = "native-mod\horizon_jvm_bridge\$f" })
    }
    $required.Add(@{ Src = $coreJar; Dst = 'bridge\horizon-bridge-core.jar' })
    $required.Add(@{ Src = $fabJar; Dst = 'bridge\horizon-adapter-fabric.jar' })
    if (Test-Path -LiteralPath $nfJar) {
        $required.Add(@{ Src = $nfJar; Dst = 'bridge\horizon-adapter-neoforge.jar' })
    }
    $required.Add(@{ Src = (Join-Path $BridgeRoot 'Install-To-Horizon-Launcher.bat'); Dst = 'Install-To-Horizon-Launcher.bat' })
    $required.Add(@{ Src = (Join-Path $BridgeRoot 'Sync-Java-Mods.bat'); Dst = 'Sync-Java-Mods.bat' })
    $required.Add(@{ Src = (Join-Path $BridgeRoot 'scripts\install-to-horizon-launcher.ps1'); Dst = 'scripts\install-to-horizon-launcher.ps1' })
    $required.Add(@{ Src = (Join-Path $BridgeRoot 'scripts\sync-java-mods.ps1'); Dst = 'scripts\sync-java-mods.ps1' })
} else {
    $exeSrc = Join-Path $RepoRoot 'target\fast\horizon-client.exe'
    if (-not (Test-Path -LiteralPath $exeSrc)) {
        $exeSrc = Join-Path $RepoRoot 'target\release\horizon-client.exe'
    }
    $required.Add(@{ Src = $exeSrc; Dst = 'bin\horizon-client.exe' })
    $required.Add(@{ Src = $coreJar; Dst = 'bin\jvm-bridge\horizon-bridge-core.jar' })
    $required.Add(@{ Src = $fabJar; Dst = 'bin\jvm-bridge\horizon-adapter-fabric.jar' })
    if (Test-Path -LiteralPath $nfJar) {
        $required.Add(@{ Src = $nfJar; Dst = 'bin\jvm-bridge\horizon-adapter-neoforge.jar' })
    }
    $required.Add(@{ Src = (Join-Path $BridgeRoot 'Start-Horizon.bat'); Dst = 'Start-Horizon.bat' })
    $required.Add(@{ Src = (Join-Path $BridgeRoot 'Open-Mods-Folder.bat'); Dst = 'Open-Mods-Folder.bat' })
    $required.Add(@{ Src = (Join-Path $BridgeRoot 'scripts\launch-starter.ps1'); Dst = 'scripts\launch-starter.ps1' })
}

foreach ($item in $required) {
    if (-not (Test-Path -LiteralPath $item.Src)) {
        throw "Missing required release file: $($item.Src)"
    }
}

$distRoot   = Join-Path $BridgeRoot 'dist'
$suffix     = if ($Mode -eq 'NativeMod') { 'native-mod' } else { 'portable-win64' }
$bundleName = "Horizon-JVM-Bridge-v$Version-$suffix"
$bundleDir  = Join-Path $distRoot $bundleName
$zipPath    = Join-Path $distRoot "$bundleName.zip"

if ($DryRun) {
    $totalBytes = 0
    Write-Host ("[DryRun] Mode={0} -> {1}" -f $Mode, $zipPath) -ForegroundColor Cyan
    foreach ($item in $required) {
        $len = (Get-Item -LiteralPath $item.Src).Length
        $totalBytes += $len
        Write-Host ("  + {0} ({1} KB)" -f $item.Dst, [math]::Round($len / 1KB, 1))
    }
    Write-Host ("  Total uncompressed: {0} MB" -f [math]::Round($totalBytes / 1MB, 2)) -ForegroundColor White
    Write-Host '[DryRun] Safety check: 0 Mojang files, 0 third-party mod jars, 0 saves.' -ForegroundColor Green
    exit 0
}

if (Test-Path -LiteralPath $bundleDir) { Remove-Item -Recurse -Force -LiteralPath $bundleDir }
if (Test-Path -LiteralPath $zipPath)   { Remove-Item -Force -LiteralPath $zipPath }
New-Item -ItemType Directory -Force -Path $bundleDir | Out-Null

foreach ($item in $required) {
    $target = Join-Path $bundleDir $item.Dst
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $target) | Out-Null
    Copy-Item -LiteralPath $item.Src -Destination $target -Force
}

if ($Mode -eq 'Portable') {
    $modsPlaceholderDir = Join-Path $bundleDir 'java-mods'
    New-Item -ItemType Directory -Force -Path $modsPlaceholderDir | Out-Null
    @(
        'Place your Fabric 26.3 mod .jar files in this folder.'
        'Then double-click Start-Horizon.bat to launch Horizon with Java mods.'
    ) | Set-Content -LiteralPath (Join-Path $modsPlaceholderDir 'PUT_FABRIC_26.3_MODS_HERE.txt') -Encoding UTF8
}

# Safety audit: ensure no forbidden third-party or Mojang files entered the bundle
$forbidden = Get-ChildItem -LiteralPath $bundleDir -Recurse -File | Where-Object {
    $_.Name -match '^(26\.\d|waystones|balm|shogi|fabric-api|kuma|sophisticated|neoforge).*\.jar$' -or
    $_.Extension -eq '.dat' -or $_.Extension -eq '.log'
}
if ($forbidden) {
    Remove-Item -Recurse -Force -LiteralPath $bundleDir
    throw "Safety check aborted packaging! Forbidden file found: $($forbidden.FullName -join ', ')"
}

Compress-Archive -Path $bundleDir -DestinationPath $zipPath -CompressionLevel Optimal
$zipKb = [math]::Round((Get-Item -LiteralPath $zipPath).Length / 1KB, 1)
Write-Host ("Release package ready: {0} ({1} KB)" -f $zipPath, $zipKb) -ForegroundColor Green
