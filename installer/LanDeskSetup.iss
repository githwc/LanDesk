; LanDesk 远程控制安装脚本 (Inno Setup 6 · UTF-8 with BOM · 系统后台服务版)
#define MyAppName "LanDesk 远程控制"
#define MyAppVersion "5.9.0"
#define MyAppPublisher "LanDesk"
#define MyAppExeName "LanDeskHost.exe"
#define MyServiceName "LanDeskService"

[Setup]
AppId={{7E8C3A45-41E7-4F42-8E0A-7D5F24B161C1}
AppMutex=LanDeskHost_SingleInstance_Mutex_v1
CloseApplications=force
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={localappdata}\Programs\LanDesk
DefaultGroupName={#MyAppName}
AllowNoIcons=yes
OutputDir=..\dist
OutputBaseFilename=LanDeskHost-Setup-{#MyAppVersion}
SetupIconFile=..\pc-host\LanDesk.Host\Assets\app.ico
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64
ArchitecturesInstallIn64BitMode=x64
PrivilegesRequired=admin
UninstallDisplayIcon={app}\{#MyAppExeName}

[Languages]
Name: "chinesesimp"; MessagesFile: "compiler:Default.isl"

[Messages]
SetupWindowTitle=安装 - {#MyAppName} {#MyAppVersion}
WelcomeLabel1=欢迎使用 {#MyAppName} 安装向导
WelcomeLabel2=本程序将在你的电脑上安装 {#MyAppName} {#MyAppVersion}。%n%n安装将自动配置系统后台服务（开机锁屏前即可用手机解锁，且默认具备管理员全窗口控制权限，日常使用不再弹 UAC）。
ButtonNext=下一步(&N) >
ButtonBack=< 上一步(&B)
ButtonCancel=取消
ButtonInstall=立即安装(&I)
ButtonFinish=完成(&F)
WizardSelectDir=选择安装位置
SelectDirDesc=您想将 {#MyAppName} 安装在什么位置？
WizardSelectTasks=选择附加任务
SelectTasksDesc=您希望安装程序执行哪些附加任务？
SelectTasksLabel2=选择在安装 {#MyAppName} 期间要执行的附加任务，然后点击「下一步」。
WizardReady=准备安装
ReadyLabel1=安装程序现已准备就绪，即将开始安装 {#MyAppName}。
WizardInstalling=正在安装
InstallingLabel=请稍候，正在将 {#MyAppName} 安装到您的电脑...
FinishedHeadingLabel={#MyAppName} 安装完成
FinishedLabelNoIcons=安装程序已在您的电脑上安装完成 {#MyAppName}。
FinishedLabel=安装程序已在您的电脑上安装完成 {#MyAppName}，点击「完成」即可启动使用。

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加图标："
Name: "systemservice"; Description: "注册开机自启系统服务（重启锁屏前即可连接解锁 + 默认管理员全窗口控制，强烈推荐）"; GroupDescription: "系统服务与权限："

[Files]
Source: "..\publish\pc-host\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{group}\卸载 {#MyAppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Registry]
; Enable Windows SoftwareSASGeneration so mobile client can send Ctrl+Alt+Del on Lock Screen
Root: HKLM; Subkey: "SOFTWARE\Microsoft\Windows\CurrentVersion\Policies\System"; ValueType: dword; ValueName: "SoftwareSASGeneration"; ValueData: 3; Tasks: systemservice
; Clean up legacy per-user HKCU Run key when installing system service (avoids duplicate launch)
Root: HKCU; Subkey: "SOFTWARE\Microsoft\Windows\CurrentVersion\Run"; ValueName: "LanDeskHost"; Flags: deletevalue; Tasks: systemservice

[Run]
; Auto-configure Windows Firewall rules (TCP 21118 + UDP 21119)
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""LanDesk Remote TCP"""; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""LanDesk Remote UDP"""; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""LanDesk Remote TCP"" dir=in action=allow protocol=TCP localport=21118 profile=any enable=yes"; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""LanDesk Remote UDP"" dir=in action=allow protocol=UDP localport=21119 profile=any enable=yes"; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""LanDesk Host App"""; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""LanDesk Host App"" dir=in action=allow program=""{app}\{#MyAppExeName}"" profile=any enable=yes"; Flags: runhidden
; Install and start LocalSystem Windows Service (boots BEFORE Windows Lock Screen!)
Filename: "sc.exe"; Parameters: "delete {#MyServiceName}"; Flags: runhidden; Tasks: systemservice
Filename: "sc.exe"; Parameters: "create {#MyServiceName} binPath= ""\""{app}\{#MyAppExeName}\"" --service"" start= auto DisplayName= ""LanDesk 极速远程控制后台服务"""; Flags: runhidden; Tasks: systemservice
Filename: "sc.exe"; Parameters: "description {#MyServiceName} ""提供开机锁屏前自动上线、默认管理员级全窗口控制与 4K 120fps 硬件串流服务。"""; Flags: runhidden; Tasks: systemservice
Filename: "sc.exe"; Parameters: "failure {#MyServiceName} reset= 86400 actions= restart/3000/restart/5000/restart/10000"; Flags: runhidden; Tasks: systemservice
Filename: "sc.exe"; Parameters: "start {#MyServiceName}"; Flags: runhidden; Tasks: systemservice
; Launch desktop UI cleanly (connects to background service via IPC with zero port conflict!)
Filename: "{app}\{#MyAppExeName}"; Description: "立即打开 {#MyAppName} 主界面"; Flags: nowait postinstall skipifsilent runasoriginaluser

[UninstallRun]
Filename: "sc.exe"; Parameters: "stop {#MyServiceName}"; Flags: runhidden; RunOnceId: "StopLanDeskSvc"
Filename: "sc.exe"; Parameters: "delete {#MyServiceName}"; Flags: runhidden; RunOnceId: "DeleteLanDeskSvc"
Filename: "taskkill.exe"; Parameters: "/F /IM {#MyAppExeName}"; Flags: runhidden; RunOnceId: "KillLanDeskExe"

[Code]
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  ResultCode: Integer;
begin
  { Stop existing Windows service and running host processes cleanly before overwriting files }
  Exec('sc.exe', 'stop {#MyServiceName}', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Sleep(600);
  Exec('taskkill.exe', '/F /IM {#MyAppExeName}', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Sleep(400);
  Result := '';
end;
