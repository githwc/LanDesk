$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$PublishDir = Join-Path $Root "publish\pc-host"
$DistDir = Join-Path $Root "dist"

New-Item -ItemType Directory -Force -Path $PublishDir | Out-Null
New-Item -ItemType Directory -Force -Path $DistDir | Out-Null

Write-Host "=== [1/4] Running PC Host Automated Verification Tests ===" -ForegroundColor Cyan
dotnet run --project (Join-Path $Root "pc-host\LanDesk.Tests\LanDesk.Tests.csproj") -c Release

Write-Host "=== [2/4] Publishing Self-Contained Single-File Windows PC Host EXE ===" -ForegroundColor Cyan
Get-ChildItem $PublishDir -ErrorAction SilentlyContinue | Remove-Item -Recurse -Force
dotnet publish (Join-Path $Root "pc-host\LanDesk.Host\LanDesk.Host.csproj") `
    -c Release -r win-x64 --self-contained true `
    -p:PublishSingleFile=true `
    -p:IncludeNativeLibrariesForSelfExtract=true `
    -p:EnableCompressionInSingleFile=true `
    -o $PublishDir

Get-Process -Name "LanDeskHost" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Start-Sleep -Milliseconds 500
try {
    Copy-Item (Join-Path $PublishDir "LanDeskHost.exe") (Join-Path $DistDir "LanDeskHost.exe") -Force -ErrorAction Stop
} catch {
    Write-Warning "dist\LanDeskHost.exe is currently running (likely elevated). Writing dist\LanDeskHost-5.9.0.exe instead."
    Copy-Item (Join-Path $PublishDir "LanDeskHost.exe") (Join-Path $DistDir "LanDeskHost-5.9.0.exe") -Force
}

Write-Host "=== [3/4] Building Windows Setup Installer (Inno Setup 6) ===" -ForegroundColor Cyan
$Iscc = "C:\Program Files (x86)\Inno Setup 6\ISCC.exe"
if (Test-Path $Iscc) {
    & $Iscc (Join-Path $Root "installer\LanDeskSetup.iss")
    if ($LASTEXITCODE -ne 0) { throw "Inno Setup build failed with exit code $LASTEXITCODE" }
} else {
    Write-Warning "Inno Setup 6 not found at $Iscc, skipping Setup EXE."
}

Write-Host "=== [4/4] Building Android Client APK ===" -ForegroundColor Cyan
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
Push-Location (Join-Path $Root "android-client")
try {
    .\gradlew.bat assembleRelease --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle APK build failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

$ApkSrc = Join-Path $Root "android-client\app\build\outputs\apk\release\app-release.apk"
Remove-Item (Join-Path $DistDir "LanDesk-Client-*.apk") -ErrorAction SilentlyContinue
Copy-Item $ApkSrc (Join-Path $DistDir "LanDesk-Client-5.9.0.apk") -Force

Write-Host "=== BUILD COMPLETE! Deliverables in $DistDir ===" -ForegroundColor Green
Get-ChildItem $DistDir | Format-Table Name, @{Label="Size(MB)";Expression={[math]::Round($_.Length/1MB,2)}}, LastWriteTime
