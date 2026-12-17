# FlashFTC native CLI (flash + flashd) installer for Windows (x86_64).
# Usage:
#   irm https://raw.githubusercontent.com/chimbiwide/FlashFTC/main/scripts/install.ps1 | iex
# Optional env vars:
#   $env:FLASHFTC_VERSION = "v0.5.0"
#   $env:FLASHFTC_INSTALL_DIR = "$env:LOCALAPPDATA\FlashFTC"

$ErrorActionPreference = "Stop"

$Repo = "chimbiwide/FlashFTC"
$InstallDir = if ($env:FLASHFTC_INSTALL_DIR) { $env:FLASHFTC_INSTALL_DIR } else { Join-Path $env:LOCALAPPDATA "FlashFTC" }

$Tag = $env:FLASHFTC_VERSION
if ([string]::IsNullOrWhiteSpace($Tag)) {
    Write-Host "Resolving latest FlashFTC release..."
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases/latest" -Headers @{ "User-Agent" = "FlashFTC-Installer" }
    $Tag = $release.tag_name
    if ([string]::IsNullOrWhiteSpace($Tag)) {
        throw "Could not determine latest release tag from GitHub. Set `$env:FLASHFTC_VERSION = 'v0.5.0' and retry."
    }
} elseif (-not $Tag.StartsWith("v")) {
    $Tag = "v$Tag"
}

$Archive = "flashftc-$Tag-windows-x86_64.zip"
$BaseUrl = "https://github.com/$Repo/releases/download/$Tag"
$ArchiveUrl = "$BaseUrl/$Archive"
$SumsUrl = "$BaseUrl/SHA256SUMS.txt"

$TmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("flashftc-install-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $TmpDir | Out-Null

try {
    $ArchivePath = Join-Path $TmpDir $Archive
    Write-Host "Downloading $Archive ($Tag)..."
    Invoke-WebRequest -Uri $ArchiveUrl -OutFile $ArchivePath

    $SumsPath = Join-Path $TmpDir "SHA256SUMS.txt"
    try {
        Invoke-WebRequest -Uri $SumsUrl -OutFile $SumsPath -ErrorAction Stop
        $expectedLine = Get-Content $SumsPath | Where-Object { $_ -match "\s+\*?$([regex]::Escape($Archive))$" } | Select-Object -First 1
        if ($expectedLine) {
            $expected = ($expectedLine -split '\s+')[0].ToLowerInvariant()
            $actual = (Get-FileHash -Path $ArchivePath -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($actual -ne $expected) {
                throw "SHA-256 checksum mismatch for $Archive (expected $expected, got $actual)"
            }
            Write-Host "[OK] Verified SHA-256 checksum."
        }
    } catch {
        if ($_.Exception.Message -like "SHA-256 checksum mismatch*") {
            throw
        }
    }

    $ExtractDir = Join-Path $TmpDir "extract"
    Expand-Archive -Path $ArchivePath -DestinationPath $ExtractDir -Force
    $SourceRoot = Join-Path $ExtractDir "flashftc"
    if (-not (Test-Path (Join-Path $SourceRoot "bin\flash.exe"))) {
        throw "Unexpected archive layout in $Archive"
    }

    New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
    $ExistingFlash = Join-Path $InstallDir "bin\flash.exe"
    if (Test-Path $ExistingFlash) {
        try { & $ExistingFlash daemon stop | Out-Null } catch { }
    }
    foreach ($sub in @("bin", "lib")) {
        $dest = Join-Path $InstallDir $sub
        if (Test-Path $dest) {
            Remove-Item -Recurse -Force $dest
        }
        Copy-Item -Recurse -Force (Join-Path $SourceRoot $sub) $dest
    }
    if (Test-Path (Join-Path $SourceRoot "LICENSE")) {
        Copy-Item -Force (Join-Path $SourceRoot "LICENSE") (Join-Path $InstallDir "LICENSE")
    }

    $BinDir = Join-Path $InstallDir "bin"
    $UserPath = [Environment]::GetEnvironmentVariable("Path", "User")
    $PathEntries = if ($UserPath) { $UserPath.Split(';', [System.StringSplitOptions]::RemoveEmptyEntries) } else { @() }
    if ($PathEntries -notcontains $BinDir) {
        $NewPath = if ($UserPath) { "$UserPath;$BinDir" } else { $BinDir }
        [Environment]::SetEnvironmentVariable("Path", $NewPath, "User")
        $env:Path = "$env:Path;$BinDir"
        Write-Host "[OK] Added $BinDir to your User PATH."
    }

    Write-Host ""
    Write-Host "[OK] Installed FlashFTC $Tag to $InstallDir"
    Write-Host "     Open a new PowerShell/Android Studio terminal and run 'flash doctor' inside your FTC project."
} finally {
    if (Test-Path $TmpDir) {
        Remove-Item -Recurse -Force $TmpDir
    }
}
