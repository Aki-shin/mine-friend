param(
    [string]$PolyMcRoot = "",
    [string]$InstanceRoot = "",
    [string]$Version = "",
    [string]$BrainProfile = "",
    [switch]$ResetCore,
    [switch]$WithTts,
    [switch]$RemoveTts
)

$ErrorActionPreference = "Stop"

if (-not $Version) {
    $GradleProps = Join-Path $PSScriptRoot "gradle.properties"
    if (Test-Path $GradleProps) {
        $verMatch = Get-Content -Path $GradleProps -Encoding UTF8 | Select-String -Pattern '^\s*version\s*=\s*(.+?)\s*$' | Select-Object -First 1
        if ($verMatch) {
            $Version = $verMatch.Matches[0].Groups[1].Value.Trim()
        }
    }
    if (-not $Version) {
        throw "Could not determine project version from gradle.properties and -Version was not provided."
    }
}

if (-not $PolyMcRoot) {
    foreach ($cand in @(
        "C:\Games\PolyMC-Windows-Portable-7.0",
        "$env:USERPROFILE\Desktop\PolyMC-Windows-Portable-7.0"
    )) {
        if (Test-Path (Join-Path $cand "java\OpenJDK64\bin\java.exe")) {
            $PolyMcRoot = $cand
            break
        }
    }
}
if (-not $PolyMcRoot) {
    throw "PolyMC portable directory not found. Pass -PolyMcRoot explicitly."
}
if (-not $InstanceRoot) {
    $InstanceRoot = Join-Path $PolyMcRoot "instances\1.21.1\.minecraft"
}

$RepoRoot = $PSScriptRoot
$SourceJar = Join-Path $RepoRoot "dist\minefriend-neoforge-1.21.1-$Version.jar"
$SourceTtsJar = Join-Path $RepoRoot "dist\minefriend-tts-1.21.1-$Version.jar"
$JavaExe = Join-Path $PolyMcRoot "java\OpenJDK64\bin\java.exe"
$BridgeDir = Join-Path $env:LOCALAPPDATA "mine-friend-build"
$BridgeJar = Join-Path $BridgeDir "minefriend-mcp-bridge-$Version.jar"

if (-not (Test-Path $SourceJar)) {
    throw "Built NeoForge JAR not found at $SourceJar. Run build-mod.ps1 build first."
}
if (-not (Test-Path $JavaExe)) {
    throw "Portable JDK 21 not found at $JavaExe."
}

$ModsDir = Join-Path $InstanceRoot "mods"
$BrainDir = Join-Path $InstanceRoot "mine-friend"
New-Item -ItemType Directory -Force -Path $ModsDir | Out-Null
New-Item -ItemType Directory -Force -Path $BridgeDir | Out-Null

# 1. Remove any old minefriend core JARs safely FIRST (fail immediately if locked by running Minecraft!)
$OldJars = Get-ChildItem -Path $ModsDir -Filter "minefriend-neoforge-*.jar" -ErrorAction SilentlyContinue
foreach ($old in $OldJars) {
    try {
        Remove-Item -Path $old.FullName -Force -ErrorAction Stop
    } catch {
        throw "LOCKED: Could not remove $($old.FullName). Please close Minecraft first so we don't leave duplicate mod JARs in mods\!"
    }
}

# 2. Copy new core JAR into mods\
$TargetModJar = Join-Path $ModsDir "minefriend-neoforge-1.21.1-$Version.jar"
Copy-Item -Path $SourceJar -Destination $TargetModJar -Force

# 2b. Optional separate minefriend-tts addon mod management
$OldTtsJars = Get-ChildItem -Path $ModsDir -Filter "minefriend-tts-*.jar" -ErrorAction SilentlyContinue
$HadTtsInstalled = ($OldTtsJars -and $OldTtsJars.Count -gt 0)
if ($RemoveTts -or $WithTts -or $HadTtsInstalled) {
    foreach ($oldTts in $OldTtsJars) {
        try {
            Remove-Item -Path $oldTts.FullName -Force -ErrorAction Stop
        } catch {
            throw "LOCKED: Could not remove $($oldTts.FullName). Please close Minecraft first!"
        }
    }
}
if (-not $RemoveTts -and ($WithTts -or $HadTtsInstalled)) {
    if (-not (Test-Path $SourceTtsJar)) {
        throw "Built TTS addon JAR not found at $SourceTtsJar."
    }
    $TargetTtsJar = Join-Path $ModsDir "minefriend-tts-1.21.1-$Version.jar"
    Copy-Item -Path $SourceTtsJar -Destination $TargetTtsJar -Force
    Write-Host "[OK] Deployed optional TTS addon -> $TargetTtsJar"
}

# 3. Copy standalone MCP stdio bridge JAR to local AppData (new versioned filename avoids lock conflicts)
Copy-Item -Path $SourceJar -Destination $BridgeJar -Force

# 4. Non-destructive unpack: NEVER wipe `skills/`, `projects/`, `behaviors/`, `mechanics/` (except idle_companion.js on -ResetCore), `memory/`, `auth.json`, `skins/`, `tts/`, or `config.json`!
# Refresh system `motor/`, `cognition/`, and `mechanics/idle_companion.js` across root and all `companions/*/` when `-ResetCore` is explicitly passed.
New-Item -ItemType Directory -Force -Path $BrainDir | Out-Null

$UnpackTargets = New-Object System.Collections.Generic.List[string]
$UnpackTargets.Add($BrainDir)
$CompanionsRoot = Join-Path $BrainDir "companions"
if (Test-Path $CompanionsRoot) {
    Get-ChildItem -Path $CompanionsRoot -Directory -ErrorAction SilentlyContinue | ForEach-Object {
        $UnpackTargets.Add($_.FullName)
    }
}

$TargetProfiles = @{}
foreach ($targetDir in $UnpackTargets) {
    $detectedProfile = $BrainProfile
    if (-not $detectedProfile) {
        $manifestFile = Join-Path $targetDir ".core_manifest.json"
        if (Test-Path $manifestFile) {
            try {
                $mJson = Get-Content -Path $manifestFile -Raw -Encoding UTF8 | ConvertFrom-Json
                if ($mJson.installed_packs -and ($mJson.installed_packs -contains "vanilla-survival")) {
                    $detectedProfile = "vanilla-survival"
                }
            } catch {}
        }
        if (-not $detectedProfile -and (Test-Path (Join-Path $targetDir "behaviors\universal_agent.js"))) {
            $detectedProfile = "vanilla-survival"
        }
        if (-not $detectedProfile) {
            $detectedProfile = "tabula_rasa"
        }
    }
    $TargetProfiles[$targetDir] = $detectedProfile
}

if ($ResetCore) {
    $StockBehaviors = @(
        "kernel.js", "common_survival.js", "universal_agent.js", "free_will.js",
        "archer_escort.js", "miner_companion.js", "lumberjack_escort.js",
        "builder_survival.js", "passive_chill.js"
    )
    foreach ($targetDir in $UnpackTargets) {
        foreach ($folder in @("motor", "cognition")) {
            $subPath = Join-Path $targetDir $folder
            if (Test-Path $subPath) {
                Get-ChildItem -Path $subPath -Filter "*.js" -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
            }
        }
        $manifestFile = Join-Path $targetDir ".core_manifest.json"
        $trackedManaged = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
        if (Test-Path $manifestFile) {
            try {
                $manifestJson = Get-Content -Path $manifestFile -Raw -Encoding UTF8 | ConvertFrom-Json
                $hashMap = if ($null -ne $manifestJson.files) { $manifestJson.files } elseif ($null -ne $manifestJson.file_hashes) { $manifestJson.file_hashes } else { $null }
                if ($null -ne $hashMap) {
                    foreach ($prop in $hashMap.PSObject.Properties) {
                        $relNorm = $prop.Name -replace '/', '\'
                        if ($relNorm -match '^(queries|mechanics)\\.+\.js$') {
                            [void]$trackedManaged.Add((Join-Path $targetDir $relNorm))
                        }
                    }
                }
            } catch {
                Write-Warning "[WARN] Could not parse $manifestFile before -ResetCore cleanup: $_"
            }
        }
        [void]$trackedManaged.Add((Join-Path $targetDir "mechanics\idle_companion.js"))
        foreach ($managedFile in $trackedManaged) {
            if (Test-Path $managedFile) {
                Remove-Item -Path $managedFile -Force -ErrorAction SilentlyContinue
            }
        }
        $behDir = Join-Path $targetDir "behaviors"
        if (Test-Path $behDir) {
            foreach ($stockBeh in $StockBehaviors) {
                $stockFile = Join-Path $behDir $stockBeh
                if (Test-Path $stockFile) {
                    Remove-Item -Path $stockFile -Force -ErrorAction SilentlyContinue
                }
            }
        }
        if (Test-Path $manifestFile) {
            Remove-Item -Path $manifestFile -Force -ErrorAction SilentlyContinue
        }
    }
    Write-Host "[INFO] -ResetCore: refreshing kernel, stock behaviors & manifest-tracked pack files across $($UnpackTargets.Count) workspace(s) (custom queries/, mechanics/, skills/, projects/, behaviors/, memory/, auth.json, tts/ preserved!)"
}

$TempUnpack = Join-Path $env:TEMP "UnpackMineFriendBrain.java"
$UnpackSource = @"
import dev.minefriend.brain.DefaultBrainLibrary;
import java.nio.file.Path;

public final class UnpackMineFriendBrain {
    public static void main(String[] args) {
        Path externalPacks = Path.of(args[0]).resolve("skill_packs");
        for (int i = 1; i + 1 < args.length; i += 2) {
            Path target = Path.of(args[i]);
            String profile = args[i + 1];
            DefaultBrainLibrary.ensureUnpacked(target, profile, externalPacks);
            System.out.println("Unpacked MineFriend v$Version (" + profile + ") scripts to " + target);
        }
    }
}
"@
[System.IO.File]::WriteAllText($TempUnpack, $UnpackSource, (New-Object System.Text.UTF8Encoding($false)))

$Slf4jDir = Join-Path $PolyMcRoot "libraries\org\slf4j"
$Slf4jJars = @(Get-ChildItem $Slf4jDir -Recurse -File -Filter "*.jar" -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch '-(sources|javadoc)\.jar$' } | ForEach-Object { $_.FullName })
$GsonDir = Join-Path $PolyMcRoot "libraries\com\google\code\gson"
$GsonJars = @(Get-ChildItem $GsonDir -Recurse -File -Filter "*.jar" -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch '-(sources|javadoc)\.jar$' } | ForEach-Object { $_.FullName })
$CpParts = @($TargetModJar) + $Slf4jJars + $GsonJars
$UnpackCp = $CpParts -join ";"

$UnpackArgs = New-Object System.Collections.Generic.List[string]
$UnpackArgs.Add($BrainDir)
foreach ($targetDir in $UnpackTargets) {
    $UnpackArgs.Add($targetDir)
    $UnpackArgs.Add($TargetProfiles[$targetDir])
}

& $JavaExe -cp $UnpackCp $TempUnpack @UnpackArgs
if ($LASTEXITCODE -ne 0) {
    throw "Failed unpacking default v$Version JS library"
}
Remove-Item -Path $TempUnpack -Force -ErrorAction SilentlyContinue

Write-Host "[OK] Deployed MineFriend v$Version -> $TargetModJar"
Write-Host "[OK] Bridge JAR updated -> $BridgeJar"
Write-Host "[OK] Open JS library synced -> $($UnpackTargets.Count) workspace(s) (preserved skills/, projects/, behaviors/, memory/, auth.json, skins/, tts/, config.json)"
