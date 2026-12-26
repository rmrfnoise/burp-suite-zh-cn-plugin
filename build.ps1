# Windows PowerShell 5.1 / PowerShell 7, JDK 21. The output targets Java 17.
[CmdletBinding()]
param(
    [ValidatePattern('\A(?:dev|[0-9]+\.[0-9]+\.[0-9]+)\z')]
    [string]$Version = 'dev',
    [switch]$Clean
)

$ErrorActionPreference = 'Stop'
$Name = 'burp-suite-zh-cn-plugin'
$ApiVersion = '2024.7'
$ApiFile = "montoya-api-$ApiVersion.jar"
$ApiUrl = "https://repo.maven.apache.org/maven2/net/portswigger/burp/extensions/montoya-api/$ApiVersion/$ApiFile"
$ApiHash = 'c091788bdd9e8eaef56d52404b19dc52cee4038e54a594376ff295ac7f6524f8'
$Utf8 = [Text.UTF8Encoding]::new($false)

function Get-BuildHash([string]$Path) {
    (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Install-CompileApi([string]$Path) {
    if ((Test-Path -LiteralPath $Path -PathType Leaf) -and (Get-BuildHash $Path) -eq $ApiHash) {
        return
    }
    if ($PSVersionTable.PSVersion.Major -lt 6) {
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    }
    $temp = "$Path.$PID.tmp"
    try {
        Write-Host "Downloading $ApiFile ..."
        Invoke-WebRequest -UseBasicParsing -Uri $ApiUrl -OutFile $temp -TimeoutSec 90
        if ((Get-BuildHash $temp) -ne $ApiHash) {
            throw "SHA256 mismatch for $ApiFile"
        }
        Move-Item -LiteralPath $temp -Destination $Path -Force
    } finally {
        if (Test-Path -LiteralPath $temp) { Remove-Item -LiteralPath $temp -Force }
    }
}

foreach ($tool in 'java', 'javac', 'jar') {
    if (-not (Get-Command $tool -CommandType Application -ErrorAction SilentlyContinue)) {
        throw "Missing $tool. Install JDK 21 and add its bin directory to PATH."
    }
}

Push-Location -LiteralPath $PSScriptRoot
try {
    foreach ($dir in 'lib', 'build', 'dist') {
        $path = Join-Path $PSScriptRoot $dir
        if ((Test-Path -LiteralPath $path) -and
            ((Get-Item -LiteralPath $path -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Refusing to build through a directory link: $path"
        }
        New-Item -ItemType Directory -Force -Path $path | Out-Null
    }
    $apiJar = Join-Path $PSScriptRoot "lib/$ApiFile"
    Install-CompileApi $apiJar

    $build = Join-Path $PSScriptRoot 'build'
    $classes = Join-Path $build 'classes'
    $reset = if ($Clean) { $build } else { $classes }
    if (Test-Path -LiteralPath $reset) {
        $target = Get-Item -LiteralPath $reset -Force
        if ($target.FullName -ne [IO.Path]::GetFullPath($reset) -or
            ($target.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Unexpected build path: $reset"
        }
        Remove-Item -LiteralPath $target.FullName -Recurse -Force
    }
    New-Item -ItemType Directory -Path "$classes/META-INF" -Force | Out-Null
    $sources = @(Get-ChildItem 'src/main/java' -Recurse -File -Filter '*.java' |
        Sort-Object FullName | ForEach-Object { $_.FullName })
    if (-not $sources) { throw 'No Java sources found.' }
    & javac -encoding UTF-8 --release 17 -Xlint:all -Werror -proc:none -cp $apiJar -d $classes @sources
    if ($LASTEXITCODE) { throw 'Java compilation failed.' }

    # Use the plugin's own parser and Java regex engine. Keep this check out of the JAR.
    $check = Join-Path $build 'CheckDictionary.java'
    [IO.File]::WriteAllText($check, @'
package cn.burp.i18n;
import java.nio.file.*;
public class CheckDictionary {
    public static void main(String[] args) throws Exception {
        String text = Files.readString(Path.of(args[0]));
        Dictionary dict = Dictionary.fromJson(text);
        int version = Dictionary.parseVersion(text);
        if (version < 1 || dict.size() == 0 || dict.ruleCount() == 0 || !dict.problems.isEmpty()) {
            throw new IllegalStateException("Invalid dictionary: " + dict.problems);
        }
        System.out.printf("Dictionary v%d: %d entries, %d rules%n", version, dict.size(), dict.ruleCount());
    }
}
'@, $Utf8)
    $dict = 'src/main/resources/dict.json'
    & javac -encoding UTF-8 --release 17 -proc:none -cp $classes -d $build $check
    if ($LASTEXITCODE) { throw 'Dictionary check compilation failed.' }
    & java -cp "$build$([IO.Path]::PathSeparator)$classes" cn.burp.i18n.CheckDictionary $dict
    if ($LASTEXITCODE) { throw 'Dictionary validation failed.' }

    Copy-Item -LiteralPath $dict -Destination $classes
    $manifest = "Manifest-Version: 1.0`r`nImplementation-Title: $Name`r`nImplementation-Version: $Version`r`n`r`n"
    [IO.File]::WriteAllText("$classes/META-INF/MANIFEST.MF", $manifest, $Utf8)
    $file = "$Name-$Version.jar"
    $staged = Join-Path $build $file
    # A fixed date and explicit manifest avoid clock and vendor-specific metadata.
    & jar --create --file $staged --date=2000-01-01T00:00:00Z --no-manifest -C $classes META-INF/MANIFEST.MF -C $classes cn -C $classes dict.json
    if ($LASTEXITCODE) { throw 'JAR packaging failed.' }
    $entries = @(& jar --list --file $staged)
    if ($LASTEXITCODE -or $entries -cnotcontains 'cn/burp/i18n/BurpChineseI18n.class' -or
        $entries -cnotcontains 'dict.json' -or $entries -cnotcontains 'META-INF/MANIFEST.MF' -or
        ($entries -cnotmatch '^(META-INF/MANIFEST\.MF|dict\.json|cn/(burp/(i18n/([\w$]+\.class)?)?)?)$')) {
        throw 'Unexpected JAR contents.'
    }

    $hash = Get-BuildHash $staged
    [IO.File]::WriteAllText("$staged.sha256", "$hash  $file`n", $Utf8)
    Move-Item -LiteralPath $staged -Destination "dist/$file" -Force
    Move-Item -LiteralPath "$staged.sha256" -Destination "dist/$file.sha256" -Force
    if ((Get-BuildHash "dist/$file") -ne $hash) { throw 'Output verification failed.' }
    Write-Host "Built dist/$file"
    Write-Host "SHA256: $hash"
} finally {
    Pop-Location
}
