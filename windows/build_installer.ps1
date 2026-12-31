# Builds the YanYu Remote Windows installer exe (WinForms, .NET Framework 4 csc) with the app-image zip
# embedded as a managed resource: dist\YanYuRemote-Setup-<version>.exe
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File build_installer.ps1
#   ... -SkipBuild        reuse the existing dist appimage/zip (does NOT rebuild the jar / appimage)
#   ... -SkipAppSmoke     pass -SkipAppSmoke to build_appimage.ps1 (skip the packaged-exe UI smoke)
#
# Version always comes from desktop\src\main\java\com\xk\remote\Theme.java (VERSION). When a dist zip for that
# version does not exist the newest dist\妍宇远程-Windows-*.zip is used and the setup version follows that zip.
param(
  [switch]$SkipBuild,
  [switch]$SkipAppSmoke
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$desktop = Join-Path $root 'desktop'
$dist = Join-Path $root 'dist'
$installer = Join-Path $root 'installer'
$build = Join-Path $installer 'build'
New-Item -ItemType Directory -Force -Path $build | Out-Null
$appName = -join ([char[]](0x598D, 0x5B87, 0x8FDC, 0x7A0B))   # 妍宇远程

# ---- 1. version from source
$themeFile = Join-Path $desktop 'src\main\java\com\xk\remote\Theme.java'
$themeText = Get-Content $themeFile -Raw -Encoding UTF8
if ($themeText -notmatch 'VERSION\s*=\s*"([^"]+)"') { throw "cannot read VERSION from $themeFile" }
$sourceVer = $Matches[1]
Write-Host "[setup] source version (Theme.java): $sourceVer"

# ---- 2. optionally rebuild jar + jpackage app-image + zip (build_appimage.ps1 also reads Theme.VERSION)
if (-not $SkipBuild) {
  Write-Host '[setup] rebuilding app-image via desktop\build_appimage.ps1 ...'
  $appArgs = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $desktop 'build_appimage.ps1'))
  if ($SkipAppSmoke) { $appArgs += '-SkipAppSmoke' }
  & powershell @appArgs
  if ($LASTEXITCODE -ne 0) { throw "build_appimage.ps1 failed (exit $LASTEXITCODE)" }
}

# ---- 3. pick payload zip
$exactZip = Join-Path $dist ($appName + '-Windows-' + $sourceVer + '.zip')
$payload = $null
$ver = $sourceVer
if (Test-Path $exactZip) {
  $payload = $exactZip
} else {
  $zips = @(Get-ChildItem $dist -Filter ($appName + '-Windows-*.zip') -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending)
  if ($zips.Count -gt 0) {
    $payload = $zips[0].FullName
    $zipLeaf = [IO.Path]::GetFileNameWithoutExtension($zips[0].Name)
    if ($zipLeaf -match ('-Windows-(.+)$')) { $ver = $Matches[1] }
    Write-Host "[setup] zip for $sourceVer not found; using newest dist zip: $($zips[0].Name) (setup version -> $ver)"
  } else {
    $dir = Join-Path $dist ($appName + '-Windows')
    $exe = Join-Path $dir ($appName + '.exe')
    if (-not (Test-Path $exe)) { throw "no dist zip and no app-image exe at $exe" }
    $payload = Join-Path $build 'payload-from-dir.zip'
    if (Test-Path $payload) { Remove-Item -Force $payload }
    Compress-Archive -Path $dir -DestinationPath $payload -CompressionLevel Optimal
    Write-Host "[setup] no dist zip; packed app-image dir -> $payload"
  }
}
if (-not (Test-Path $payload)) { throw "payload zip missing: $payload" }
Write-Host "[setup] payload: $payload"

# ---- 4. validate payload contents (top-level 妍宇远程-Windows\妍宇远程.exe)
Add-Type -AssemblyName System.IO.Compression.FileSystem
$payloadStage = Join-Path $build 'payload.zip'
Copy-Item $payload $payloadStage -Force
$z = [System.IO.Compression.ZipFile]::OpenRead($payloadStage)
try {
  $norm = @($z.Entries | ForEach-Object { $_.FullName.Replace('\', '/') })
  $topExe = $appName + '-Windows/' + $appName + '.exe'
  $hasExe = @($norm | Where-Object { $_ -eq $topExe }).Count -gt 0
  $fileCount = @($norm | Where-Object { -not $_.EndsWith('/') }).Count
} finally { $z.Dispose() }
if (-not $hasExe) { throw "payload zip does not contain top-level $topExe" }
Write-Host "[setup] payload valid: $fileCount files incl. $topExe"

# ---- 5. BuildInfo.g.cs (setup version + resource name; also assembly metadata)
$asmVer = ($ver -replace '[^0-9.].*$', '')
$parts = @($asmVer.Split('.') | Where-Object { $_ -ne '' })
while ($parts.Count -lt 4) { $parts += '0' }
$asmVer = ($parts[0..3] -join '.')
$buildInfo = Join-Path $build 'BuildInfo.g.cs'
$bi = @"
using System.Reflection;
[assembly: AssemblyTitle("$appName 安装")]
[assembly: AssemblyDescription("$appName Windows 安装程序")]
[assembly: AssemblyCompany("$appName")]
[assembly: AssemblyProduct("$appName")]
[assembly: AssemblyVersion("$asmVer")]
[assembly: AssemblyFileVersion("$asmVer")]
[assembly: AssemblyInformationalVersion("$ver")]
internal static class BuildInfo {
    public const string Version = "$ver";
    public const string PayloadResource = "YanYuRemote.payload.zip";
}
"@
Set-Content -Path $buildInfo -Value $bi -Encoding UTF8

# ---- 6. compile with the in-box .NET Framework 4 csc
$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path $csc)) { $csc = 'C:\Windows\Microsoft.NET\Framework\v4.0.30319\csc.exe' }
if (-not (Test-Path $csc)) { throw 'csc.exe (.NET Framework 4) not found' }
$setupSrc = Join-Path $installer 'YanYuRemoteSetup.cs'
$manifest = Join-Path $installer 'app.manifest'
$icon = Join-Path $desktop 'brand\yanyu.ico'
$outExe = Join-Path $dist ("YanYuRemote-Setup-$ver.exe")
if (Test-Path $outExe) { Remove-Item -Force $outExe }
$refs = @(
  '/r:System.dll', '/r:System.Core.dll',
  '/r:System.Windows.Forms.dll', '/r:System.Drawing.dll',
  '/r:System.IO.Compression.dll', '/r:System.IO.Compression.FileSystem.dll',
  '/r:System.Management.dll'
)
$cscArgs = @(
  '/nologo', '/optimize+', '/target:winexe', '/codepage:65001', '/platform:anycpu',
  "/out:$outExe",
  "/win32manifest:$manifest",
  "/resource:$payloadStage,YanYuRemote.payload.zip"
) + $refs
if (Test-Path $icon) { $cscArgs += "/win32icon:$icon" }

# ---- 6b. brand resources for the WinForms installer (brush wordmark font + logo).
# Both are optional: YanYuRemoteSetup.cs falls back to a system KaiTi family / drawn mark if absent.
$fontRes = Join-Path $desktop 'src\main\resources\brand\MaShanZheng-Subset.ttf'
$logoRes = Join-Path (Split-Path -Parent $root) 'yanyu\site\assets\images\logo-512.png'
if (Test-Path $fontRes) {
  $fontStage = Join-Path $build 'MaShanZheng-Subset.ttf'
  Copy-Item $fontRes $fontStage -Force
  $cscArgs += "/resource:$fontStage,YanYuRemote.wordmark.ttf"
  Write-Host "[setup] embedded wordmark font: $fontRes"
} else {
  Write-Host "[setup] wordmark font not found; installer will use system KaiTi fallback"
}
if (Test-Path $logoRes) {
  $logoStage = Join-Path $build 'YanYuRemote.logo.png'
  Copy-Item $logoRes $logoStage -Force
  $cscArgs += "/resource:$logoStage,YanYuRemote.logo.png"
  Write-Host "[setup] embedded brand logo: $logoRes"
} else {
  Write-Host "[setup] brand logo not found; installer will draw a fallback mark"
}
$cscArgs += @($setupSrc, $buildInfo)
& $csc @cscArgs *> (Join-Path $build 'csc.log')
if ($LASTEXITCODE -ne 0) {
  Get-Content (Join-Path $build 'csc.log') -Encoding UTF8 | Select-Object -Last 30
  throw "setup csc failed (exit $LASTEXITCODE)"
}
if (-not (Test-Path $outExe)) { throw "setup exe missing: $outExe" }

# ---- 7. report
$fi = Get-Item $outExe
$sha = (Get-FileHash $outExe -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host ("[setup] OK -> {0}" -f $outExe)
Write-Host ("[setup] size: {0} bytes ({1:N1} MB)" -f $fi.Length, ($fi.Length / 1MB))
Write-Host ("[setup] version: {0}  payload files: {1}" -f $ver, $fileCount)
Write-Host ("[setup] SHA256: {0}" -f $sha)
