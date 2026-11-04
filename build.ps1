# ---------------------------------------------------------------------------
# burp-suite-zh-cn-plugin - local build script (Windows PowerShell 5.1+ / PowerShell 7+)
#
# Purpose:
#   Rebuild the jar in dist after editing dictionary entries or Java code.
#
# Usage:
#   .\build.ps1                     dev build (artifact is marked "dev")
#   .\build.ps1 -Version x.x.x      release build
#   .\build.ps1 -Clean              clean the build directory first
# ---------------------------------------------------------------------------
[CmdletBinding()]
param(
    [string]$Version = 'dev',
    [switch]$Clean
)

$ErrorActionPreference = 'Stop'

# Windows PowerShell 5.1 may default to old TLS; Maven Central requires TLS 1.2+
try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
} catch {
    # PowerShell 7 or an environment without ServicePointManager
}

$Root = $PSScriptRoot
$ApiVersion = '2024.7'
$ApiJar = Join-Path $Root "lib\montoya-api-$ApiVersion.jar"
$ApiUrl = "https://repo1.maven.org/maven2/net/portswigger/burp/extensions/montoya-api/$ApiVersion/montoya-api-$ApiVersion.jar"
$ApiSha256 = 'c091788bdd9e8eaef56d52404b19dc52cee4038e54a594376ff295ac7f6524f8'

Push-Location $Root
try {
    if ($Version -ne 'dev' -and $Version -notmatch '^\d+\.\d+\.\d+$') {
        throw "Invalid version format: $Version (expected x.x.x)"
    }
    if ($Version -eq 'dev') {
        Write-Host 'No -Version given, artifact is marked "dev" (for testing, not a release).'
    }

    # 1. Prepare Montoya API (compile-time only, not bundled into the jar)
    if (-not (Test-Path $ApiJar)) {
        Write-Host "Downloading Montoya API $ApiVersion ..."
        New-Item -ItemType Directory -Force -Path (Split-Path $ApiJar) | Out-Null
        Invoke-WebRequest -UseBasicParsing -Uri $ApiUrl -OutFile $ApiJar
    }
    $actualHash = (Get-FileHash $ApiJar -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualHash -ne $ApiSha256) {
        throw "Montoya API SHA256 mismatch: $actualHash"
    }

    # 2. Clean and compile Java sources
    if ($Clean -and (Test-Path 'build')) {
        Remove-Item 'build' -Recurse -Force
    }
    New-Item -ItemType Directory -Force -Path 'build\classes', 'dist' | Out-Null
    if (Test-Path 'build\classes') {
        Get-ChildItem 'build\classes' -Force | Remove-Item -Recurse -Force
    }

    $sources = Get-ChildItem 'src\main\java' -Recurse -File -Filter '*.java' |
        Sort-Object FullName |
        ForEach-Object { $_.FullName }
    if (-not $sources) {
        throw 'No Java source files found under src\main\java'
    }

    & javac -encoding UTF-8 --release 17 -Xlint:all -Xlint:-options -Xlint:-serial `
        -cp $ApiJar -d 'build\classes' @sources
    if ($LASTEXITCODE -ne 0) {
        throw "javac failed, exit code $LASTEXITCODE"
    }

    # 3. Bundle the dictionary into the jar as the built-in copy for first run / upgrade
    Copy-Item 'src\main\resources\dict.json' 'build\classes\dict.json' -Force

    # 4. Generate manifest
    $buildTime = Get-Date -Format 'yyyyMMdd-HHmm'
    $manifest = @(
        'Manifest-Version: 1.0',
        'Implementation-Title: burp-suite-zh-cn-plugin',
        "Implementation-Version: $Version+$buildTime",
        ''
    ) -join "`r`n"
    [IO.File]::WriteAllText((Join-Path $Root 'build\MANIFEST.MF'), $manifest,
        [Text.UTF8Encoding]::new($false))

    # 5. Package
    $OutJar = Join-Path $Root "dist\burp-suite-zh-cn-plugin-$Version.jar"
    if (Test-Path $OutJar) {
        try {
            Remove-Item $OutJar -Force
        } catch {
            throw "Cannot overwrite $OutJar. Remove the extension in Burp first, or close Burp and retry."
        }
    }

    & jar cfm $OutJar (Join-Path $Root 'build\MANIFEST.MF') -C 'build\classes' .
    if ($LASTEXITCODE -ne 0) {
        throw "jar packaging failed, exit code $LASTEXITCODE"
    }

    $hash = (Get-FileHash $OutJar -Algorithm SHA256).Hash.ToLowerInvariant()
    $dictText = Get-Content 'src\main\resources\dict.json' -Raw -Encoding UTF8
    $dictVersion = if ($dictText -match '"version"\s*:\s*(\d+)') { $Matches[1] } else { '?' }

    Write-Host ''
    Write-Host "Build complete:  $OutJar"
    Write-Host "Plugin version:  $Version+$buildTime"
    Write-Host "Dict version:    $dictVersion"
    Write-Host "SHA256:          $hash"
    Write-Host ''
    Write-Host 'Next: Burp > Extensions > Remove the old extension > Add this jar.'
}
finally {
    Pop-Location
}
