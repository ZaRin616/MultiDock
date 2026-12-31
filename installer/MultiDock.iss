; Inno Setup 6 script for MultiDock All-in-One Windows Installer
; Bundles MultiDock.exe + ADB + ViGEmBus (Xbox 360 virtual gamepad) + Virtual Display Driver (2nd monitor)

#define MyAppName "MultiDock"
#define MyAppVersion "1.2.0"
#define MyAppPublisher "MultiDock Contributors"
#define MyAppExeName "MultiDock.exe"

[Setup]
AppId={{8F7B5A91-2B4C-4E12-A844-5A7F2E3D910C}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
OutputDir=dist
OutputBaseFilename=MultiDock-Setup-{#MyAppVersion}-x64
SetupIconFile=multidock.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
Compression=lzma2
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
UsedUserAreasWarning=no
WizardStyle=modern

[Languages]
Name: "brazilianportuguese"; MessagesFile: "compiler:Languages\BrazilianPortuguese.isl"
Name: "english"; MessagesFile: "compiler:Default.isl"

[Components]
Name: "core"; Description: "MultiDock Desktop (obrigatório)"; Types: full compact custom; Flags: fixed
Name: "gamepad"; Description: "Driver Gamepad Xbox 360 virtual (ViGEmBus)"; Types: full
Name: "display"; Description: "Driver 2º Monitor Estendido (Virtual Display Driver)"; Types: full

[Tasks]
Name: "desktopicon"; Description: "Criar atalho na Área de Trabalho"; GroupDescription: "Atalhos:"
Name: "autostart"; Description: "Iniciar o MultiDock junto com o Windows"; GroupDescription: "Inicialização:"; Flags: unchecked

[Files]
Source: "dist\stage\MultiDock.exe"; DestDir: "{app}"; Components: core; Flags: ignoreversion
Source: "dist\stage\adb\*"; DestDir: "{app}\adb"; Components: core; Flags: ignoreversion recursesubdirs createallsubdirs skipifsourcedoesntexist
Source: "dist\stage\drivers\ViGEmBusSetup_x64.msi"; DestDir: "{app}\drivers"; Components: gamepad; Flags: ignoreversion skipifsourcedoesntexist
Source: "dist\stage\drivers\vdd\*"; DestDir: "{app}\drivers\vdd"; Components: display; Flags: ignoreversion recursesubdirs createallsubdirs skipifsourcedoesntexist
Source: "install_vdd_driver.ps1"; DestDir: "{app}\drivers"; Components: display; Flags: ignoreversion
Source: "..\LICENSE"; DestDir: "{app}"; Components: core; Flags: ignoreversion
Source: "..\THIRD_PARTY_NOTICES.md"; DestDir: "{app}"; Components: core; Flags: ignoreversion

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Parameters: "--transport wifi --host 127.0.0.1"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Parameters: "--transport wifi --host 127.0.0.1"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "MultiDock"; ValueData: """{app}\{#MyAppExeName}"" --transport wifi --host 127.0.0.1"; Tasks: autostart; Flags: uninsdeletevalue

[Run]
; Open local private-network firewall ports for LAN discovery (8764 UDP), 2nd Screen (8768 TCP), and QR Pairing (8769 TCP)
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""MultiDock Discovery"" dir=in action=allow protocol=UDP localport=8764 profile=private"; Flags: runhidden waituntilterminated
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""MultiDock Screen"" dir=in action=allow protocol=TCP localport=8768 profile=private"; Flags: runhidden waituntilterminated
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""MultiDock QR Pair"" dir=in action=allow protocol=TCP localport=8769 profile=private"; Flags: runhidden waituntilterminated
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""MultiDock Mirror Audio"" dir=in action=allow protocol=UDP localport=8771 profile=private"; Flags: runhidden waituntilterminated
Filename: "msiexec.exe"; Parameters: "/i ""{app}\drivers\ViGEmBusSetup_x64.msi"" /qn /norestart"; StatusMsg: "Instalando driver de Gamepad Xbox 360..."; Components: gamepad; Flags: runhidden waituntilterminated; Check: FileExists(ExpandConstant('{app}\drivers\ViGEmBusSetup_x64.msi'))
Filename: "powershell.exe"; Parameters: "-NoProfile -ExecutionPolicy Bypass -File ""{app}\drivers\install_vdd_driver.ps1"""; StatusMsg: "Instalando driver de 2º Monitor Estendido..."; Components: display; Flags: runhidden waituntilterminated; Check: FileExists(ExpandConstant('{app}\drivers\install_vdd_driver.ps1'))
Filename: "{app}\{#MyAppExeName}"; Parameters: "--transport wifi --host 127.0.0.1"; Description: "Abrir MultiDock agora"; Flags: nowait postinstall skipifsilent

[UninstallRun]
; Clean up Windows Firewall rules and restore direct Windows internet proxy on uninstall
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""MultiDock Discovery"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwDiscovery"
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""MultiDock Screen"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwScreen"
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""MultiDock QR Pair"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwQr"
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""MultiDock Mirror Audio"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwMirrorAudio"
Filename: "reg.exe"; Parameters: "add ""HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings"" /v ProxyEnable /t REG_DWORD /d 0 /f"; Flags: runhidden waituntilterminated; RunOnceId: "RestoreProxy"
