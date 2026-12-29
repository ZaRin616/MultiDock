<#
.SYNOPSIS
  Builds the standalone MultiDock Windows executable and optional all-in-one installer (MultiDock-Setup.exe).
  Bundles: MultiDock.exe + adb.exe + ViGEmBusSetup_x64.msi + VirtualDisplayDriver (Driver Only).
#>
$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $PSScriptRoot
$DistDir = Join-Path $PSScriptRoot "dist"
$StageDir = Join-Path $DistDir "stage"
$DriversDir = Join-Path $StageDir "drivers"
$AdbDir = Join-Path $StageDir "adb"

Write-Host "==> Preparing staging directory: $StageDir"
New-Item -ItemType Directory -Force -Path $DriversDir, $AdbDir | Out-Null

# 1. Build MultiDock.exe via PyInstaller
if (-not (Get-Command pyinstaller -ErrorAction SilentlyContinue)) {
    Write-Host "Installing PyInstaller..."
    pip install pyinstaller
}

Push-Location (Join-Path $Root "pc-server")
try {
    pyinstaller --noconfirm --onefile --windowed --name MultiDock `
        --icon (Join-Path $PSScriptRoot "multidock.ico") `
        --add-data "multidock_pc\web\dashboard.html;multidock_pc\web" `
        --add-data "multidock_pc\web\logo.png;multidock_pc\web" `
        --add-data "multidock_pc\web\multidock.ico;multidock_pc\web" `
        --add-data "multidock_pc\web\fonts;multidock_pc\web\fonts" `
        --hidden-import aiohttp `
        --hidden-import pyaudiowpatch `
        --hidden-import vgamepad `
        --collect-binaries vgamepad `
        --collect-data webview `
        --hidden-import mss `
        --hidden-import PIL `
        --hidden-import qrcode `
        --hidden-import webview `
        --hidden-import pystray `
        --exclude-module PyQt5 `
        --exclude-module PyQt6 `
        --exclude-module PySide2 `
        --exclude-module PySide6 `
        --exclude-module qtpy `
        --exclude-module tkinter `
        --exclude-module matplotlib `
        --exclude-module scipy `
        --exclude-module pandas `
        --exclude-module IPython `
        --exclude-module pytest `
        multidock_pc\__main__.py
    Copy-Item "dist\MultiDock.exe" (Join-Path $StageDir "MultiDock.exe") -Force
} finally {
    Pop-Location
}

# 2. Bundle ADB platform-tools (if installed locally)
$LocalAdb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools"
foreach ($file in @("adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll")) {
    $src = Join-Path $LocalAdb $file
    if (Test-Path $src) {
        Copy-Item $src (Join-Path $AdbDir $file) -Force
    }
}

# 3. Bundle ViGEmBusSetup_x64.msi from installed vgamepad package
$VigemMsi = python -c "import vgamepad, pathlib; p = pathlib.Path(vgamepad.__file__).parent / 'win/vigem/install/x64/ViGEmBusSetup_x64.msi'; print(p if p.is_file() else '')"
if ($VigemMsi -and (Test-Path $VigemMsi)) {
    Copy-Item $VigemMsi (Join-Path $DriversDir "ViGEmBusSetup_x64.msi") -Force
}

# 4. Download lightweight Virtual Display Driver (Driver Only ~2 MB) if not cached
$VddZip = Join-Path $DriversDir "VirtualDisplayDriver-x64.Driver.Only.zip"
$VddExtract = Join-Path $DriversDir "vdd"
if (-not (Test-Path $VddExtract)) {
    $rel = Invoke-RestMethod -Uri "https://api.github.com/repos/VirtualDrivers/Virtual-Display-Driver/releases/latest" -Headers @{"User-Agent"="MultiDock-Builder"}
    $asset = $rel.assets | Where-Object { $_.name -like "*x64.Driver.Only.zip" } | Select-Object -First 1
    if ($asset) {
        curl.exe -L -f -o $VddZip $asset.browser_download_url
        Expand-Archive -Path $VddZip -DestinationPath $VddExtract -Force
        Remove-Item $VddZip -Force -ErrorAction SilentlyContinue
    }
}

# 5. Compile MultiDock-Setup.exe if Inno Setup (ISCC.exe) is installed
$Iscc = Get-Command ISCC.exe -ErrorAction SilentlyContinue
if (-not $Iscc) {
    $FoundIscc = @(
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe",
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
        "$env:ProgramFiles\Inno Setup 6\ISCC.exe"
    ) | Where-Object { Test-Path $_ } | Select-Object -First 1
    if ($FoundIscc) { $Iscc = Get-Item $FoundIscc }
}

if ($Iscc) {
    Write-Host "==> Building MultiDock-Setup.exe with Inno Setup..."
    & $Iscc.FullName (Join-Path $PSScriptRoot "MultiDock.iss")
    Write-Host "==> Installer ready in $DistDir"
} else {
    Write-Host "==> MultiDock.exe staged in $StageDir (install Inno Setup 6 to generate MultiDock-Setup.exe)"
}

# 6. Generate SHA256SUMS.txt for release verification
$HashTargets = @()
if (Test-Path (Join-Path $StageDir "MultiDock.exe")) { $HashTargets += Get-Item (Join-Path $StageDir "MultiDock.exe") }
$HashTargets += Get-ChildItem -Path $DistDir -Filter "MultiDock-Setup-*.exe" -ErrorAction SilentlyContinue
$HashTargets += Get-ChildItem -Path $DistDir -Filter "MultiDock-*.apk" -ErrorAction SilentlyContinue
if ($HashTargets.Count -gt 0) {
    $Lines = foreach ($f in $HashTargets) {
        $h = (Get-FileHash -Path $f.FullName -Algorithm SHA256).Hash.ToLower()
        "$h  $($f.Name)"
    }
    $Lines | Set-Content -Path (Join-Path $DistDir "SHA256SUMS.txt") -Encoding ascii
    Write-Host "==> SHA256SUMS.txt generated in $DistDir"
}
