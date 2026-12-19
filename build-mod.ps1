param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs = @("build")
)

$ErrorActionPreference = "Stop"

$PolyCandidates = @(
    "C:\Games\PolyMC-Windows-Portable-7.0",
    "$env:USERPROFILE\Desktop\PolyMC-Windows-Portable-7.0"
)
$SelectedJdk = $null
foreach ($cand in $PolyCandidates) {
    $jdkCand = Join-Path $cand "java\OpenJDK64"
    if (Test-Path (Join-Path $jdkCand "bin\java.exe")) {
        $SelectedJdk = $jdkCand
        break
    }
}
if (-not $SelectedJdk -and $env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $SelectedJdk = $env:JAVA_HOME
}
if (-not $SelectedJdk) {
    $javaCmd = Get-Command java -ErrorAction SilentlyContinue
    if ($javaCmd) {
        $SelectedJdk = Split-Path (Split-Path $javaCmd.Source -Parent) -Parent
    }
}
if (-not $SelectedJdk) {
    throw "JDK 21 not found. Set JAVA_HOME or install Java 21 (or PolyMC portable)."
}

$env:JAVA_HOME = $SelectedJdk
$env:PATH = "$SelectedJdk\bin;$env:PATH"
$CacheDir = Join-Path $env:LOCALAPPDATA "mine-friend-build\.gradle-project-cache"
New-Item -ItemType Directory -Force -Path $CacheDir | Out-Null

$JdkProp = ($SelectedJdk -replace '\\', '/')
& "$PSScriptRoot\gradlew.bat" --project-cache-dir $CacheDir "-Porg.gradle.java.installations.paths=$JdkProp" @GradleArgs
exit $LASTEXITCODE
