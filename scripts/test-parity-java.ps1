$ErrorActionPreference = 'Stop'
$jdk = if ($env:HORIZON_JDK25) { $env:HORIZON_JDK25 } else { 'C:\Program Files\Java\jdk-25.0.4' }
$java = Join-Path $jdk 'bin\java.exe'
$bridge = Split-Path -Parent $PSScriptRoot

& (Join-Path $PSScriptRoot 'build-java.ps1')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$staging = Join-Path $bridge 'sandbox\staging'
$jarsStore = Join-Path $bridge 'sandbox\jars'
$modsDir = Join-Path $bridge 'sandbox\java-mods'

& $java --add-opens java.base/java.lang=ALL-UNNAMED `
    -cp (Join-Path $bridge 'build\horizon-bridge-core.jar') `
    dev.horizonjvm.core.BridgeBootstrap auto `
    (Join-Path $bridge 'build\horizon-adapter-fabric.jar') `
    $modsDir $staging $jarsStore
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host '=== Generated ruby_wand.json ==='
Get-Content -LiteralPath (Join-Path $staging 'packages\horizon_ruby\data\horizon_ruby\horizon\item\ruby_wand.json')
