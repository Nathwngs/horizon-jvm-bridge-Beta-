$ErrorActionPreference = 'Stop'

$jdk = if ($env:HORIZON_JDK25) { $env:HORIZON_JDK25 } else { 'C:\Program Files\Java\jdk-25.0.4' }
$javac = Join-Path $jdk 'bin\javac.exe'
$jar   = Join-Path $jdk 'bin\jar.exe'
if (-not (Test-Path $javac)) { throw "JDK 25 javac not found at $javac" }

$bridge = Split-Path -Parent $PSScriptRoot
$build  = Join-Path $bridge 'build'
New-Item -ItemType Directory -Force -Path $build | Out-Null

# Locate user's official MC 26.4.1 jar + libraries (never copied into repo!)
$mcVersion = if ($env:HORIZON_MC_VERSION) { $env:HORIZON_MC_VERSION } else { '26.4.1' }
$mcCandidates = New-Object System.Collections.Generic.List[string]
if ($env:HORIZON_MC_DIR) { $mcCandidates.Add($env:HORIZON_MC_DIR) }
$mcCandidates.Add((Join-Path $env:APPDATA '.minecraft'))
$mcCandidates.Add((Join-Path $env:USERPROFILE 'curseforge\minecraft\Install'))

$mcDir = $null
foreach ($cand in $mcCandidates) {
    if ($cand -and (Test-Path -LiteralPath (Join-Path $cand "versions\$mcVersion\$mcVersion.jar"))) {
        $mcDir = $cand
        break
    }
}
if (-not $mcDir) {
    throw "Official Minecraft $mcVersion jar not found in .minecraft or curseforge\minecraft\Install (set HORIZON_MC_DIR)."
}
$mcJar = Join-Path $mcDir "versions\$mcVersion\$mcVersion.jar"
$mcJson = Join-Path $mcDir "versions\$mcVersion\$mcVersion.json"
Write-Host "[MC] Using Minecraft $mcVersion from $mcDir"

$meta = Get-Content -LiteralPath $mcJson -Raw | ConvertFrom-Json
$libRoot = Join-Path $mcDir 'libraries'
$mcClasspath = New-Object System.Collections.Generic.List[string]
$seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
function Add-Cp([string]$p) {
    if ($p -and (Test-Path -LiteralPath $p) -and $seen.Add($p)) { $mcClasspath.Add($p) }
}

# Prefer local NeoForge 26.4.1 patched client + NeoForge universal + NeoForge libs when installed
$nfVersionDir = Get-ChildItem -LiteralPath (Join-Path $mcDir 'versions') -Directory -Filter "neoforge-$mcVersion*" -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending | Select-Object -First 1
if ($nfVersionDir) {
    $nfVer = $nfVersionDir.Name.Substring('neoforge-'.Length)
    $nfPatched = Join-Path $libRoot "net\neoforged\minecraft-client-patched\$nfVer\minecraft-client-patched-$nfVer.jar"
    $nfUniversal = Join-Path $libRoot "net\neoforged\neoforge\$nfVer\neoforge-$nfVer-universal.jar"
    if ((Test-Path -LiteralPath $nfPatched) -and (Test-Path -LiteralPath $nfUniversal)) {
        Write-Host "[NeoForge] Compiling with local NeoForge $nfVer runtime"
        Add-Cp $nfUniversal
        Add-Cp $nfPatched
        $nfJson = Join-Path $nfVersionDir.FullName "$($nfVersionDir.Name).json"
        if (Test-Path -LiteralPath $nfJson) {
            $nfMeta = Get-Content -LiteralPath $nfJson -Raw | ConvertFrom-Json
            foreach ($lib in $nfMeta.libraries) {
                if ($lib.name -match ':natives-') { continue }
                $rel = $lib.downloads.artifact.path
                if ($rel) { Add-Cp (Join-Path $libRoot ($rel -replace '/', '\')) }
            }
        }
    }
}
Add-Cp $mcJar
foreach ($lib in $meta.libraries) {
    if ($lib.name -match ':natives-') { continue }
    $rel = $lib.downloads.artifact.path
    if ($rel) {
        Add-Cp (Join-Path $libRoot ($rel -replace '/', '\'))
    }
}
$mcCpString = ($mcClasspath -join ';')

# 1. Compile bridge-core (JDK 25 pure, zero external deps)
Write-Host '[1/2] Compiling bridge-core...'
$coreOut = Join-Path $build 'bridge-core-classes'
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $coreOut
New-Item -ItemType Directory -Force -Path $coreOut | Out-Null
$coreSrcs = Get-ChildItem -LiteralPath (Join-Path $bridge 'bridge-core\src') -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName
& $javac --release 25 -d $coreOut @coreSrcs
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$coreJar = Join-Path $build 'horizon-bridge-core.jar'
& $jar --create --file $coreJar -C $coreOut .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 2. Compile adapter-fabric directly against real Minecraft 26.3 jar + MC libraries + bridge-core
Write-Host '[2/2] Compiling adapter-fabric against real MC 26.3...'
$fabOut = Join-Path $build 'adapter-fabric-classes'
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $fabOut
New-Item -ItemType Directory -Force -Path $fabOut | Out-Null
$fabSrcs = Get-ChildItem -LiteralPath (Join-Path $bridge 'adapter-fabric\src') -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName
$argFile = Join-Path $build 'adapter-fabric.args'
$cpArg = ("$coreJar;$mcCpString") -replace '\\', '/'
$outArg = $fabOut -replace '\\', '/'
$lines = @(
    '--release', '25',
    '-cp', "`"$cpArg`"",
    '-d', "`"$outArg`""
) + ($fabSrcs | ForEach-Object { "`"$($_ -replace '\\', '/')`"" })
Set-Content -LiteralPath $argFile -Value ($lines -join "`r`n") -Encoding ASCII
& $javac "@$argFile"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$fabJar = Join-Path $build 'horizon-adapter-fabric.jar'
& $jar --create --file $fabJar -C $fabOut .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 2b. Compile adapter-neoforge (when local NeoForge 26.4.1 runtime is present)
$nfSrcDir = Join-Path $bridge 'adapter-neoforge\src'
$nfJar = Join-Path $build 'horizon-adapter-neoforge.jar'
if ($nfVersionDir -and (Test-Path -LiteralPath $nfSrcDir)) {
    $nfSrcs = @(Get-ChildItem -LiteralPath $nfSrcDir -Recurse -Filter '*.java' -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
    if ($nfSrcs.Count -gt 0) {
        Write-Host "[2b/3] Compiling adapter-neoforge against real NeoForge $($nfVersionDir.Name)..."
        $nfOut = Join-Path $build 'adapter-neoforge-classes'
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $nfOut
        New-Item -ItemType Directory -Force -Path $nfOut | Out-Null
        $nfArgFile = Join-Path $build 'adapter-neoforge.args'
        $nfCpArg = ("$coreJar;$fabJar;$mcCpString") -replace '\\', '/'
        $nfOutArg = $nfOut -replace '\\', '/'
        $nfLines = @(
            '--release', '25',
            '-cp', "`"$nfCpArg`"",
            '-d', "`"$nfOutArg`""
        ) + ($nfSrcs | ForEach-Object { "`"$($_ -replace '\\', '/')`"" })
        Set-Content -LiteralPath $nfArgFile -Value ($nfLines -join "`r`n") -Encoding ASCII
        & $javac "@$nfArgFile"
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        & $jar --create --file $nfJar -C $nfOut .
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
}

# 3. Compile test mod horizon_ruby_test.jar against adapter-fabric + MC 26.3 and sync to sandbox/java-mods
Write-Host '[3/3] Compiling test mod horizon_ruby_test.jar...'
$rubyOut = Join-Path $build 'horizon-ruby-classes'
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $rubyOut
New-Item -ItemType Directory -Force -Path $rubyOut | Out-Null
$rubySrcs = Get-ChildItem -LiteralPath (Join-Path $bridge 'test-mods\horizon-ruby\src') -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName
$rubyArgFile = Join-Path $build 'horizon-ruby.args'
$rubyCpArg = ("$fabJar;$mcCpString") -replace '\\', '/'
$rubyOutArg = $rubyOut -replace '\\', '/'
$rubyLines = @(
    '--release', '25',
    '-cp', "`"$rubyCpArg`"",
    '-d', "`"$rubyOutArg`""
) + ($rubySrcs | ForEach-Object { "`"$($_ -replace '\\', '/')`"" })
Set-Content -LiteralPath $rubyArgFile -Value ($rubyLines -join "`r`n") -Encoding ASCII
& $javac "@$rubyArgFile"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Copy-Item -Recurse -Force (Join-Path $bridge 'test-mods\horizon-ruby\resources\*') $rubyOut
$rubyJar = Join-Path $build 'horizon_ruby_test.jar'
& $jar --create --file $rubyJar -C $rubyOut .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$sandboxModsDir = Join-Path $bridge 'sandbox\java-mods'
New-Item -ItemType Directory -Force -Path $sandboxModsDir | Out-Null
Copy-Item -Force $rubyJar (Join-Path $sandboxModsDir 'horizon_ruby_test.jar')

Write-Host "Build complete:"
Write-Host "  $coreJar"
Write-Host "  $fabJar"
Write-Host "  $rubyJar"
