param(
    [switch]$Install,
    [string]$ZipPath,
    [string]$DistDir,
    [string]$IdeaPluginsDir,
    [string]$PluginFolderName = "idea-ai-vcs-helper"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
$projectRoot = Split-Path -Parent $scriptDir

if ([string]::IsNullOrWhiteSpace($ZipPath)) {
    $ZipPath = Join-Path $projectRoot "build\distributions\idea-ai-vcs-helper-1.0.0.zip"
}
if ([string]::IsNullOrWhiteSpace($DistDir)) {
    $DistDir = Join-Path $projectRoot "build\plugin-dist\idea-ai-vcs-helper"
}
if ([string]::IsNullOrWhiteSpace($IdeaPluginsDir)) {
    $IdeaPluginsDir = Join-Path $env:APPDATA "JetBrains\IntelliJIdea2026.3\plugins"
}

$expectedJars = @(
    "ai-engine-1.0.0.jar",
    "core-model-1.0.0.jar",
    "plugin-app-1.0.0.jar",
    "settings-store-1.0.0.jar",
    "vcs-adapter-1.0.0.jar"
)
$requiredPluginResources = @(
    "META-INF/plugin.xml",
    "META-INF/plugin-git.xml",
    "META-INF/plugin-svn.xml",
    "icons/ai-vcs-helper.svg"
)

function Test-PluginZipArchive {
    param([Parameter(Mandatory = $true)][string]$ArchivePath)

    if (-not (Test-Path -LiteralPath $ArchivePath -PathType Leaf)) {
        throw "Plugin ZIP not found: $ArchivePath. Run 'gradle.bat clean test buildPluginZip --no-daemon' first."
    }

    $zipInfo = Get-Item -LiteralPath $ArchivePath
    $sha256 = (Get-FileHash -LiteralPath $ArchivePath -Algorithm SHA256).Hash

    $jarEntries = New-Object System.Collections.Generic.List[object]
    $unexpectedEntries = New-Object System.Collections.Generic.List[string]
    $foundPluginResources = New-Object System.Collections.Generic.HashSet[string]

    $zipArchive = [System.IO.Compression.ZipFile]::OpenRead($ArchivePath)
    try {
        foreach ($entry in $zipArchive.Entries) {
            if ($entry.FullName.EndsWith("/")) {
                continue
            }
            $normalized = $entry.FullName.Replace("\", "/")
            if ($normalized -match '^idea-ai-vcs-helper/lib/([^/]+\.jar)$') {
                $jarName = $Matches[1]
                $jarEntries.Add([PSCustomObject]@{
                    Name = $jarName
                    Path = $normalized
                    SizeBytes = [long]$entry.Length
                })
                if ($jarName -eq "plugin-app-1.0.0.jar") {
                    $mem = New-Object System.IO.MemoryStream
                    $entryStream = $entry.Open()
                    try {
                        $entryStream.CopyTo($mem)
                    } finally {
                        $entryStream.Dispose()
                    }
                    $mem.Position = 0
                    $jarArchive = New-Object System.IO.Compression.ZipArchive($mem, [System.IO.Compression.ZipArchiveMode]::Read, $false)
                    try {
                        foreach ($resName in $requiredPluginResources) {
                            if ($null -ne $jarArchive.GetEntry($resName)) {
                                [void]$foundPluginResources.Add($resName)
                            }
                        }
                    } finally {
                        $jarArchive.Dispose()
                    }
                }
            } else {
                $unexpectedEntries.Add($normalized)
            }
        }
    } finally {
        $zipArchive.Dispose()
    }

    if ($unexpectedEntries.Count -gt 0) {
        throw "Unexpected entries inside plugin ZIP: $($unexpectedEntries -join ', ')"
    }

    $actualNames = @($jarEntries | ForEach-Object { $_.Name } | Sort-Object)
    $expectedSorted = @($expectedJars | Sort-Object)
    if (($actualNames -join '|') -ne ($expectedSorted -join '|')) {
        throw "lib/*.jar mismatch. Expected [$($expectedSorted -join ', ')], got [$($actualNames -join ', ')]"
    }

    $missingResources = @($requiredPluginResources | Where-Object { -not $foundPluginResources.Contains($_) })
    if ($missingResources.Count -gt 0) {
        throw "plugin-app-1.0.0.jar missing required resources: $($missingResources -join ', ')"
    }

    return [PSCustomObject]@{
        ZipPath = $zipInfo.FullName
        SizeBytes = $zipInfo.Length
        Sha256 = $sha256
        Jars = @($jarEntries | Sort-Object Name)
        VerifiedResources = @($requiredPluginResources)
    }
}

function Test-PluginDistDirectory {
    param([Parameter(Mandatory = $true)][string]$DirectoryPath)

    $libDir = Join-Path $DirectoryPath "lib"
    if (-not (Test-Path -LiteralPath $libDir -PathType Container)) {
        throw "Plugin dist lib directory not found: $libDir"
    }
    $actualJars = @(Get-ChildItem -LiteralPath $libDir -File | Sort-Object Name)
    $actualNames = @($actualJars | ForEach-Object { $_.Name })
    $expectedSorted = @($expectedJars | Sort-Object)
    if (($actualNames -join '|') -ne ($expectedSorted -join '|')) {
        throw "Dist lib/*.jar mismatch. Expected [$($expectedSorted -join ', ')], got [$($actualNames -join ', ')]"
    }
    return [PSCustomObject]@{
        DistDir = (Get-Item -LiteralPath $DirectoryPath).FullName
        Jars = @($actualJars | ForEach-Object {
            [PSCustomObject]@{
                Name = $_.Name
                Path = "idea-ai-vcs-helper/lib/$($_.Name)"
                SizeBytes = [long]$_.Length
            }
        })
    }
}

$targetDir = Join-Path $IdeaPluginsDir $PluginFolderName

if (Test-Path -LiteralPath $ZipPath -PathType Leaf) {
    $audit = Test-PluginZipArchive -ArchivePath $ZipPath
    Write-Host "=== AI VCS Helper Plugin Package Check ==="
    Write-Host "Mode         : $(if ($Install) { 'INSTALL' } else { 'CHECK-ONLY (read-only)' })"
    Write-Host "ZipPath      : $($audit.ZipPath)"
    Write-Host "ZipSizeBytes : $($audit.SizeBytes)"
    Write-Host "SHA256       : $($audit.Sha256)"
    Write-Host "TargetDir    : $targetDir"
    Write-Host "lib/*.jar    : $($audit.Jars.Count) module jar(s) verified (no kotlin-stdlib/gson bundled)"
    foreach ($jar in $audit.Jars) {
        Write-Host ("  - {0,-28} {1,10} bytes" -f $jar.Name, $jar.SizeBytes)
    }
    Write-Host "plugin-app   : verified resources [$($audit.VerifiedResources -join ', ')]"
    $sourceType = "ZIP"
} elseif ($Install -and (Test-Path -LiteralPath $DistDir -PathType Container)) {
    $distAudit = Test-PluginDistDirectory -DirectoryPath $DistDir
    Write-Host "=== AI VCS Helper Plugin Dist Check ==="
    Write-Host "Mode         : INSTALL (from plugin-dist)"
    Write-Host "DistDir      : $($distAudit.DistDir)"
    Write-Host "TargetDir    : $targetDir"
    foreach ($jar in $distAudit.Jars) {
        Write-Host ("  - {0,-28} {1,10} bytes" -f $jar.Name, $jar.SizeBytes)
    }
    $sourceType = "DIR"
} else {
    throw "Neither plugin ZIP ($ZipPath) nor dist dir ($DistDir) exists."
}

if (-not $Install) {
    Write-Host "[CHECK-ONLY] Verification passed. Running IDEA instance and plugins directory were not touched."
    Write-Host "To install safely (backs up existing directory first), pass -Install."
    exit 0
}

$runningIdea = @(Get-Process -Name "idea64", "idea" -ErrorAction SilentlyContinue)
if ($runningIdea.Count -gt 0) {
    Write-Host "[WARN] IntelliJ IDEA is currently running (PID: $(($runningIdea | Select-Object -ExpandProperty Id) -join ', ')). Restart IDEA after installation completes."
}

if (-not (Test-Path -LiteralPath $IdeaPluginsDir -PathType Container)) {
    New-Item -ItemType Directory -Path $IdeaPluginsDir -Force | Out-Null
}

$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$stagingRoot = Join-Path $IdeaPluginsDir ".staging-$PluginFolderName-$stamp"
$backupDir = Join-Path $IdeaPluginsDir "$PluginFolderName.bak-$stamp"
$movedOldToBackup = $false

try {
    New-Item -ItemType Directory -Path $stagingRoot -Force | Out-Null
    if ($sourceType -eq "ZIP") {
        [System.IO.Compression.ZipFile]::ExtractToDirectory($ZipPath, $stagingRoot)
        $stagedPluginDir = Join-Path $stagingRoot $PluginFolderName
    } else {
        $stagedPluginDir = Join-Path $stagingRoot $PluginFolderName
        New-Item -ItemType Directory -Path $stagedPluginDir -Force | Out-Null
        Copy-Item -LiteralPath (Join-Path $DistDir "lib") -Destination $stagedPluginDir -Recurse -Force
    }

    $stagedPluginJar = Join-Path $stagedPluginDir "lib\plugin-app-1.0.0.jar"
    if (-not (Test-Path -LiteralPath $stagedPluginJar -PathType Leaf)) {
        throw "Staging verification failed; missing $stagedPluginJar"
    }

    if (Test-Path -LiteralPath $targetDir) {
        Move-Item -LiteralPath $targetDir -Destination $backupDir -Force
        $movedOldToBackup = $true
        Write-Host "[BACKUP] Moved existing plugin directory to: $backupDir"
    }

    Move-Item -LiteralPath $stagedPluginDir -Destination $targetDir -Force
    Write-Host "[INSTALLED] Successfully deployed plugin to: $targetDir"
    Write-Host "Please restart IntelliJ IDEA to load AI VCS Helper 1.0.0."
} catch {
    if ($movedOldToBackup -and -not (Test-Path -LiteralPath $targetDir) -and (Test-Path -LiteralPath $backupDir)) {
        Move-Item -LiteralPath $backupDir -Destination $targetDir -Force -ErrorAction SilentlyContinue
        Write-Host "[ROLLBACK] Restored previous plugin directory from $backupDir"
    }
    throw
} finally {
    if (Test-Path -LiteralPath $stagingRoot) {
        Remove-Item -LiteralPath $stagingRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
