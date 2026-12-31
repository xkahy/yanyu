# Build the YanYu Remote Windows desktop client locally (JDK 17) and copy the jar into dist.
# Usage (from anywhere):
#   powershell -ExecutionPolicy Bypass -File desktop\build_desktop.ps1
#   powershell -ExecutionPolicy Bypass -File desktop\build_desktop.ps1 -SkipSmoke
#   powershell -ExecutionPolicy Bypass -File desktop\build_desktop.ps1 -RunSelfTest
param(
  [switch]$SkipSmoke,
  [switch]$RunSelfTest
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$build = Join-Path $root 'build_ui'
New-Item -ItemType Directory -Force -Path $build | Out-Null
$jdk = 'YOUR_JDK_PATH\bin'
if (-not (Test-Path (Join-Path $jdk 'javac.exe'))) { throw "JDK 17 not found at $jdk" }
$dist = Join-Path (Split-Path -Parent $root) 'dist\XKRemote-Windows'
if (-not (Test-Path $dist)) { throw "dist directory not found: $dist" }

# 0. build the C# DXGI Desktop Duplication helper (Windows built-in csc; checked-in exe is the fallback)
$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$dxgiSrc = Join-Path $root 'dxgi\DxgiCapture.cs'
$dxgiOut = Join-Path $root 'src\main\resources\dxgi\dxgi_capture.exe'
if (Test-Path $csc) {
  New-Item -ItemType Directory -Force -Path (Split-Path $dxgiOut) | Out-Null
  & $csc /nologo /optimize+ /target:exe /r:System.Core.dll /out:$dxgiOut $dxgiSrc *> (Join-Path $build 'dxgi_csc.log')
  if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $build 'dxgi_csc.log') -Encoding UTF8 | Select-Object -Last 20
    throw "DXGI helper compile failed (exit $LASTEXITCODE)"
  }
  Write-Host "[build] dxgi_capture.exe -> $dxgiOut ($((Get-Item $dxgiOut).Length) bytes)"
} elseif (-not (Test-Path $dxgiOut)) {
  throw "csc.exe not found and prebuilt $dxgiOut is missing"
}

# 0b. build the C# Windows Graphics Capture (WGC) helper via WinRT projection (WinMetadata + System.Runtime.WindowsRuntime)
$wgcSrc = Join-Path $root 'wgc\WgcCapture.cs'
$wgcOut = Join-Path $root 'src\main\resources\dxgi\wgc_capture.exe'
if (Test-Path $csc) {
  $winmd = Join-Path $env:WINDIR 'System32\WinMetadata'
  $wgcRefs = @('/r:System.Runtime.dll', '/r:System.Runtime.WindowsRuntime.dll', '/r:System.Runtime.InteropServices.WindowsRuntime.dll',
    "/r:$(Join-Path $winmd 'Windows.Foundation.winmd')", "/r:$(Join-Path $winmd 'Windows.Graphics.winmd')", '/r:System.Core.dll')
  & $csc /nologo /optimize+ /target:exe /unsafe "/out:$wgcOut" @wgcRefs $wgcSrc *> (Join-Path $build 'wgc_csc.log')
  if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $build 'wgc_csc.log') -Encoding UTF8 | Select-Object -Last 20
    throw "WGC helper compile failed (exit $LASTEXITCODE)"
  }
  Write-Host "[build] wgc_capture.exe -> $wgcOut ($((Get-Item $wgcOut).Length) bytes)"
} elseif (-not (Test-Path $wgcOut)) {
  throw "csc.exe not found and prebuilt $wgcOut is missing"
}

# 0c. build the zero-copy hardware encoder helper (WGC -> D3D11 VideoProcessor NV12 -> MF hardware H.264 MFT -> AU ring)
#     used by encoderMode=zero (ZeroMftSource.java); build output stays in build_ui\wgc, staged into resources for the jar.
$mftSrc = Join-Path $root 'wgc\WgcMftCapture.cs'
$mftOut = Join-Path $build 'wgc\wgc_mft_capture.exe'
if (Test-Path $csc) {
  New-Item -ItemType Directory -Force -Path (Split-Path $mftOut) | Out-Null
  & $csc /nologo /optimize+ /target:exe /unsafe "/out:$mftOut" @wgcRefs $mftSrc *> (Join-Path $build 'mft_csc.log')
  if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $build 'mft_csc.log') -Encoding UTF8 | Select-Object -Last 30
    throw "WGC MFT helper compile failed (exit $LASTEXITCODE)"
  }
  $mftRes = Join-Path $root 'src\main\resources\dxgi\wgc_mft_capture.exe'
  Copy-Item $mftOut $mftRes -Force
  Write-Host "[build] wgc_mft_capture.exe -> $mftOut ($((Get-Item $mftOut).Length) bytes)"
} elseif (-not (Test-Path $mftOut)) {
  throw "csc.exe not found and prebuilt $mftOut is missing"
}

# 0d. build the secure-desktop service stack (YanYuRemoteSvc.exe + yy_secure_helper.exe + SecurePipeTest.exe)
$svcScript = Join-Path (Split-Path -Parent $root) 'svc\build_svc.ps1'
if (Test-Path $svcScript) {
  & powershell -NoProfile -ExecutionPolicy Bypass -File $svcScript
  if ($LASTEXITCODE -ne 0) { throw "svc build failed (exit $LASTEXITCODE)" }
} else {
  Write-Host "[build] svc\build_svc.ps1 not found, skipping service stack"
}

# 1. compile all sources (includes CLI/SelfTest and the new Listener default methods)
$classes = Join-Path $build 'classes'
if (Test-Path $classes) { Remove-Item -Recurse -Force $classes }
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$libCp = (Get-ChildItem (Join-Path $root 'lib') -Filter '*.jar' | ForEach-Object FullName) -join ';'
$files = Get-ChildItem -Recurse -Filter '*.java' (Join-Path $root 'src\main\java') | ForEach-Object FullName
$javacArgs = @('-encoding', 'UTF-8', '-Xlint:none', '-cp', $libCp, '-d', $classes) + $files
& (Join-Path $jdk 'javac.exe') @javacArgs *> (Join-Path $build 'javac.log')
if ($LASTEXITCODE -ne 0) {
  Get-Content (Join-Path $build 'javac.log') -Encoding UTF8 | Select-Object -Last 40
  throw "javac failed with exit code $LASTEXITCODE"
}
Write-Host "[build] compiled $($files.Count) source files"

# 2. stage: our classes + resources + webrtc-java API classes (same layout as previous XKRemote.jar)
$stage = Join-Path $build 'jar_stage'
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force -Path $stage | Out-Null
Copy-Item (Join-Path $classes '*') $stage -Recurse -Force
$resDir = Join-Path $root 'src\main\resources'
foreach ($need in @('brand\logo.png', 'brand\MaShanZheng-Subset.ttf', 'audio\audio_loopback.py', 'audio\audio_play.py', 'dxgi\dxgi_capture.exe', 'dxgi\wgc_capture.exe', 'dxgi\wgc_mft_capture.exe', 'agreement\AGREEMENT.txt')) {
  if (-not (Test-Path (Join-Path $resDir $need))) { throw "missing resources/$need" }
}
Copy-Item (Join-Path $resDir '*') $stage -Recurse -Force
$jarTool = Join-Path $jdk 'jar.exe'
Push-Location $stage
try { & $jarTool xf (Join-Path $root 'lib\webrtc-java-1.0.2.jar') 2>$null | Out-Null } finally { Pop-Location }
$meta = Join-Path $stage 'META-INF'
if (Test-Path $meta) { Remove-Item -Recurse -Force $meta }

# 3. package
$outJar = Join-Path $build 'XKRemote.jar'
if (Test-Path $outJar) { Remove-Item -Force $outJar }
& $jarTool cfe $outJar 'com.xk.remote.Main' '-C' $stage '.' | Out-Null
if ($LASTEXITCODE -ne 0) { throw "jar packaging failed" }
Copy-Item $outJar (Join-Path $dist 'XKRemote.jar') -Force
Write-Host "[build] XKRemote.jar -> $dist ($((Get-Item $outJar).Length) bytes)"

# 4. GUI smoke test with a throw-away config directory (Swing window rendering + screenshots)
if (-not $SkipSmoke) {
  $smoke = Join-Path $build 'smoke'
  if (Test-Path $smoke) { Remove-Item -Recurse -Force $smoke }
  New-Item -ItemType Directory -Force -Path $smoke | Out-Null
  $cp = "$(Join-Path $dist 'XKRemote.jar');$dist\lib\*"
  $args2 = @('-Dfile.encoding=UTF-8', '-Dsun.java2d.uiScale=1.0', '-cp', $cp, 'com.xk.remote.Main', '--ui-smoke', (Join-Path $smoke 'cfg'))
  & (Join-Path $jdk 'java.exe') @args2 *> (Join-Path $build 'smoke.log')
  $smokeExit = $LASTEXITCODE
  $resLine = Select-String -Path (Join-Path $smoke 'cfg\app.log') -Pattern 'ui-smoke\] (checks|RESULT)' -Encoding UTF8 -ErrorAction SilentlyContinue | ForEach-Object { $_.Line }
  $resLine | ForEach-Object { Write-Host "[smoke] $_" }
  if ($smokeExit -ne 0) { throw "UI smoke failed (exit $smokeExit); see build_ui\smoke\cfg\app.log" }
}

# 5. optional signaling/WebRTC self-test (needs a capturable desktop session)
if ($RunSelfTest) {
  $cp = "$(Join-Path $dist 'XKRemote.jar');$dist\lib\*"
  $sa = @('-Dfile.encoding=UTF-8', '-Dsun.java2d.uiScale=1.0', '-cp', $cp, 'com.xk.remote.Main', '--selftest')
  & (Join-Path $jdk 'java.exe') @sa *> (Join-Path $build 'selftest.log')
  Write-Host "[selftest] exit=$LASTEXITCODE (see build_ui\selftest.log)"
}
Write-Host '[build] done'
