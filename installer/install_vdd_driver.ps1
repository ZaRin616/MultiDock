<#
.SYNOPSIS
  Downloads and installs ONLY the lightweight Virtual Display Driver (~400 KB, zero third-party app).
  Creates the Root\MttVDD virtual display device node via native Windows setupapi.dll / newdev.dll.
#>
$ErrorActionPreference = 'Stop'
$InstalledVdd = Join-Path $PSScriptRoot "vdd"
$DevVdd = Join-Path $PSScriptRoot "dist\stage\drivers\vdd"
if (Test-Path (Join-Path $InstalledVdd "MttVDD.inf")) {
    $VddDir = $InstalledVdd
} else {
    $VddDir = $DevVdd
    New-Item -ItemType Directory -Force -Path $VddDir | Out-Null
}

$InfPath = Join-Path $VddDir "MttVDD.inf"
if (-not (Test-Path $InfPath)) {
    $ZipPath = Join-Path $env:TEMP "VirtualDisplayDriver-x64.Driver.Only.zip"
    $rel = Invoke-RestMethod -Uri "https://api.github.com/repos/VirtualDrivers/Virtual-Display-Driver/releases/latest" -Headers @{"User-Agent"="MultiDock"}
    $asset = $rel.assets | Where-Object { $_.name -like "*x64.Driver.Only.zip" } | Select-Object -First 1
    if (-not $asset) { throw "Could not locate x64 Driver Only release asset." }
    curl.exe -L -f -o $ZipPath $asset.browser_download_url
    Expand-Archive -Path $ZipPath -DestinationPath $VddDir -Force
    Remove-Item $ZipPath -Force -ErrorAction SilentlyContinue
}

# Copy vdd_settings.xml to C:\VirtualDisplayDriver\ (where MttVDD.dll reads resolutions)
$CfgDir = "C:\VirtualDisplayDriver"
New-Item -ItemType Directory -Force -Path $CfgDir | Out-Null
$SrcXml = Join-Path $VddDir "vdd_settings.xml"
if (Test-Path $SrcXml) {
    Copy-Item $SrcXml (Join-Path $CfgDir "vdd_settings.xml") -Force
}

# Register INF in Windows Driver Store
pnputil.exe /add-driver $InfPath /install | Out-Host

# Create Root\MttVDD virtual display node using native Windows SetupAPI + NewDev (no external tools)
$existing = Get-PnpDevice -Class Display -ErrorAction SilentlyContinue | Where-Object { $_.InstanceId -like "*MTTVDD*" -or $_.FriendlyName -like "*Virtual Display Driver*" }
if (-not $existing) {
    $code = @"
using System;
using System.Runtime.InteropServices;
using System.Text;

public static class VddInstaller {
    [StructLayout(LayoutKind.Sequential)]
    public struct SP_DEVINFO_DATA {
        public uint cbSize;
        public Guid ClassGuid;
        public uint DevInst;
        public IntPtr Reserved;
    }

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr SetupDiCreateDeviceInfoList(ref Guid ClassGuid, IntPtr hwndParent);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetupDiCreateDeviceInfo(IntPtr DeviceInfoSet, string DeviceName, ref Guid ClassGuid, string DeviceDescription, IntPtr hwndParent, uint CreationFlags, ref SP_DEVINFO_DATA DeviceInfoData);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetupDiSetDeviceRegistryProperty(IntPtr DeviceInfoSet, ref SP_DEVINFO_DATA DeviceInfoData, uint Property, byte[] PropertyBuffer, uint PropertyBufferSize);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiCallClassInstaller(uint InstallFunction, IntPtr DeviceInfoSet, ref SP_DEVINFO_DATA DeviceInfoData);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiDestroyDeviceInfoList(IntPtr DeviceInfoSet);

    [DllImport("newdev.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool UpdateDriverForPlugAndPlayDevices(IntPtr hwndParent, string HardwareId, string FullInfPath, uint InstallFlags, out bool bRebootRequired);

    public static int Install(string infPath) {
        Guid displayGuid = new Guid("4D36E968-E325-11CE-BFC1-08002BE10318");
        IntPtr devInfoSet = SetupDiCreateDeviceInfoList(ref displayGuid, IntPtr.Zero);
        if (devInfoSet == new IntPtr(-1)) return Marshal.GetLastWin32Error();
        try {
            var devData = new SP_DEVINFO_DATA { cbSize = (uint)Marshal.SizeOf(typeof(SP_DEVINFO_DATA)) };
            if (!SetupDiCreateDeviceInfo(devInfoSet, "Display", ref displayGuid, "Virtual Display Driver", IntPtr.Zero, 1 /* DICD_GENERATE_ID */, ref devData))
                return Marshal.GetLastWin32Error();

            byte[] hwId = Encoding.Unicode.GetBytes("Root\\MttVDD\0\0");
            if (!SetupDiSetDeviceRegistryProperty(devInfoSet, ref devData, 1 /* SPDRP_HARDWAREID */, hwId, (uint)hwId.Length))
                return Marshal.GetLastWin32Error();

            if (!SetupDiCallClassInstaller(0x19 /* DIF_REGISTERDEVICE */, devInfoSet, ref devData))
                return Marshal.GetLastWin32Error();

            bool reboot;
            if (!UpdateDriverForPlugAndPlayDevices(IntPtr.Zero, "Root\\MttVDD", infPath, 1 /* INSTALLFLAG_FORCE */, out reboot))
                return Marshal.GetLastWin32Error();

            return 0;
        } finally {
            SetupDiDestroyDeviceInfoList(devInfoSet);
        }
    }
}
"@
    Add-Type -TypeDefinition $code
    $err = [VddInstaller]::Install($InfPath)
    Write-Host "VddInstaller::Install returned $err"
    if ($err -ne 0) { exit $err }
}

