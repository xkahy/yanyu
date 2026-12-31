# Builds the branded YanYu Remote Windows app-image with JDK 17 jpackage and zips the distribution.
# Usage:
#   powershell -ExecutionPolicy Bypass -File desktop\build_appimage.ps1
#   ... -SkipBuild       (reuse the existing dist jar)
#   ... -SkipAppSmoke    (skip the --ui-smoke run through the packaged exe)
param(
  [switch]$SkipBuild,
  [switch]$SkipAppSmoke
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$build = Join-Path $root 'build_ui'
New-Item -ItemType Directory -Force -Path $build | Out-Null
$jdk = 'YOUR_JDK_PATH\bin'
$jpackage = Join-Path $jdk 'jpackage.exe'
if (-not (Test-Path $jpackage)) { throw "jpackage.exe not found in $jdk" }
$projectRoot = Split-Path -Parent $root
$dist = Join-Path $projectRoot 'dist'
$legacy = Join-Path $dist 'XKRemote-Windows'
$pkgSource = Join-Path $root 'packaging\README.txt'
if (-not (Test-Path $pkgSource)) { throw "missing $pkgSource" }

# Brand names are built from code points so this script stays ASCII-only (Windows PowerShell 5.1 safe).
$appName = -join ([char[]](0x598D, 0x5B87, 0x8FDC, 0x7A0B))   # YanYu Remote (4 chars)
$pkgDirName = $appName + '-Windows'
# Version always comes from the source of truth (Theme.VERSION) so the appimage, zip and setup exe stay in sync.
$themeFile = Join-Path $root 'src\main\java\com\xk\remote\Theme.java'
$themeText = Get-Content $themeFile -Raw -Encoding UTF8
if ($themeText -notmatch 'VERSION\s*=\s*"([^"]+)"') { throw "cannot read VERSION from $themeFile" }
$ver = $Matches[1]
$zipName = $appName + '-Windows-' + $ver + '.zip'
Write-Host "[appimage] version $ver (Theme.java)"

if (-not $SkipBuild) {
  Write-Host '[appimage] building jar via build_desktop.ps1 -SkipSmoke ...'
  & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root 'build_desktop.ps1') -SkipSmoke
  if ($LASTEXITCODE -ne 0) { throw 'build_desktop.ps1 failed' }
}

$jar = Join-Path $legacy 'XKRemote.jar'
if (-not (Test-Path $jar)) { throw "missing $jar (run build_desktop.ps1 first)" }

# 1. extra icon conversion (official 512px logo -> multi-size .ico) if Python + Pillow are available
$ico = Join-Path $root 'brand\yanyu.ico'
if (-not (Test-Path $ico)) {
  $py = 'python.exe'
  if (-not (Test-Path $py)) { throw "missing $ico and $py to regenerate it" }
  & $py (Join-Path $build 'make_ico.py') (Join-Path $root 'src\main\resources\brand\logo.png') $ico
  if ($LASTEXITCODE -ne 0) { throw 'ico generation failed' }
}

# 2. jpackage input directory (main jar + runtime libs it still loads from the classpath + audio helpers)
$in = Join-Path $build 'jpackage_input'
if (Test-Path $in) { Remove-Item -Recurse -Force $in }
New-Item -ItemType Directory -Force -Path $in | Out-Null
Copy-Item $jar $in
foreach ($j in @('gson-2.11.0.jar', 'jna-5.14.0.jar', 'webrtc-java-1.0.2.jar', 'webrtc-java-swing-1.0.2.jar', 'webrtc-java-1.0.2-windows-x86_64.jar')) {
  $src = Join-Path $legacy "lib\$j"
  if (-not (Test-Path $src)) { throw "missing dependency $src" }
  Copy-Item $src $in
}
foreach ($svcExe in @('YanYuRemoteSvc.exe', 'yy_secure_helper.exe')) {
  $svcSrc = Join-Path $build "svc\$svcExe"
  if (-not (Test-Path $svcSrc)) { throw "missing service binary $svcSrc (run build_desktop.ps1 / svc\build_svc.ps1)" }
  Copy-Item $svcSrc $in -Force
}
foreach ($s in @('audio_loopback.py', 'audio_play.py')) {
  $src = Join-Path $legacy $s
  if (-not (Test-Path $src)) { throw "missing $src" }
  Copy-Item $src $in
}

# 3. jpackage app-image
$out = Join-Path $build 'appimage_out'
$tmp = Join-Path $build 'jpackage_tmp'
$stale = Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and $_.ExecutablePath.StartsWith($out, [System.StringComparison]::OrdinalIgnoreCase) }
foreach ($p in $stale) {
  Write-Host "[appimage] stopping stale test process $($p.ProcessId) $($p.Name)"
  Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
}
Start-Sleep -Milliseconds 400
if (Test-Path $out) { Remove-Item -Recurse -Force $out }
if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
$jpArgs = @(
  '--type', 'app-image',
  '--name', $appName,
  '--app-version', $ver,
  '--input', $in,
  '--main-jar', 'XKRemote.jar',
  '--main-class', 'com.xk.remote.Main',
  '--icon', $ico,
  '--dest', $out,
  '--temp', $tmp,
  '--add-modules', 'java.se,jdk.unsupported,jdk.crypto.ec,jdk.localedata,jdk.accessibility,jdk.httpserver',
  '--java-options', '-Dfile.encoding=UTF-8',
  '--java-options', '-Dsun.java2d.uiScale=1.0',
  '--java-options', '-Dstdout.encoding=UTF-8',
  '--java-options', '-Dstderr.encoding=UTF-8'
)
& $jpackage @jpArgs *> (Join-Path $build 'jpackage.log')
if ($LASTEXITCODE -ne 0) {
  Get-Content (Join-Path $build 'jpackage.log') -Encoding UTF8 | Select-Object -Last 25
  throw "jpackage failed with exit code $LASTEXITCODE"
}
$appDir = Join-Path $out $appName
$exe = Join-Path $appDir ($appName + '.exe')
if (-not (Test-Path $exe)) { throw "jpackage output missing $exe" }
$cfg = Get-Content (Join-Path $appDir "app\$appName.cfg") -Raw -Encoding UTF8
if ($cfg -notmatch 'app\.mainclass=com\.xk\.remote\.Main' -or $cfg -notmatch '-Dfile\.encoding=UTF-8' -or $cfg -notmatch 'XKRemote\.jar') {
  throw 'generated cfg is missing main class / jar / UTF-8 option'
}
Write-Host "[appimage] jpackage OK -> $appDir"

# 4. assemble dist\<name>-Windows
$pkgDir = Join-Path $dist $pkgDirName
if (Test-Path $pkgDir) { Remove-Item -Recurse -Force $pkgDir }
New-Item -ItemType Directory -Force -Path $pkgDir | Out-Null
Copy-Item (Join-Path $appDir '*') $pkgDir -Recurse -Force
Copy-Item (Join-Path $legacy 'audio_loopback.py') $pkgDir -Force
Copy-Item (Join-Path $legacy 'audio_play.py') $pkgDir -Force
Copy-Item $pkgSource (Join-Path $pkgDir 'README.txt') -Force

# 5. zip (contains the top-level <name>-Windows folder)
$zip = Join-Path $dist $zipName
if (Test-Path $zip) { Remove-Item -Force $zip }
Compress-Archive -Path $pkgDir -DestinationPath $zip -CompressionLevel Optimal
if (-not (Test-Path $zip)) { throw 'zip creation failed' }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$z = [System.IO.Compression.ZipFile]::OpenRead($zip)
try {
  $entries = $z.Entries.Count
  $hasExe = @($z.Entries | Where-Object { $_.FullName -like "*$appName.exe" }).Count -gt 0
} finally { $z.Dispose() }
if (-not $hasExe) { throw 'zip does not contain the branded exe' }
$pkgMb = [math]::Round(((Get-ChildItem $pkgDir -Recurse -File | Measure-Object Length -Sum).Sum / 1MB), 1)
$zipMb = [math]::Round(((Get-Item $zip).Length / 1MB), 1)
Write-Host "[appimage] package: $pkgDir ($pkgMb MB, $(Get-ChildItem $pkgDir -Recurse -File | Measure-Object | ForEach-Object Count) files)"
Write-Host "[appimage] zip: $zip ($zipMb MB, $entries entries)"

# 6. smoke test through the packaged exe
if (-not $SkipAppSmoke) {
  $smoke = Join-Path $build 'appimage_smoke'
  if (Test-Path $smoke) { Remove-Item -Recurse -Force $smoke }
  New-Item -ItemType Directory -Force -Path $smoke | Out-Null
  $smokeCfg = Join-Path $smoke 'cfg'
  $distExe = Join-Path $pkgDir ($appName + '.exe')
  $p = Start-Process -FilePath $distExe -ArgumentList @('--ui-smoke', $smokeCfg) -PassThru
  if (-not $p.WaitForExit(180000)) {
    Write-Host "[appimage] app smoke timeout, stopping test process tree"
    Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and $_.ExecutablePath.StartsWith($pkgDir, [System.StringComparison]::OrdinalIgnoreCase) } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    throw 'app-image smoke timed out'
  }
  $log = Join-Path $smokeCfg 'app.log'
  $lines = @()
  if (Test-Path $log) { $lines = Select-String -Path $log -Pattern 'ui-smoke\] (checks|RESULT|FAIL|layout warnings)' -Encoding UTF8 | ForEach-Object { $_.Line } }
  $lines | ForEach-Object { Write-Host "[appimage-smoke] $_" }
  $resultOk = @($lines | Where-Object { $_ -like '*RESULT PASS*' }).Count -gt 0
  if ($p.ExitCode -ne 0 -or -not $resultOk) { throw "app-image smoke failed (exit $($p.ExitCode))" }
}
Write-Host '[appimage] done'
