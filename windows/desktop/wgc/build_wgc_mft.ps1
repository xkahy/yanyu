# Build wgc_mft_capture.exe (WGC -> D3D11 VideoProcessor NV12 -> Media Foundation hardware H.264 MFT -> Annex-B AU ring).
# Same toolchain as wgc_capture.exe: .NET Framework 4 csc + WinRT winmd + System.Runtime.WindowsRuntime.
# Output: <desktop>\build_ui\wgc\wgc_mft_capture.exe  (and a staged copy in src\main\resources\dxgi for jar packaging).
param([switch]$NoStage)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path $csc)) { throw "csc.exe not found: $csc" }
$winmd = Join-Path $env:WINDIR 'System32\WinMetadata'
$outDir = Join-Path $root 'build_ui\wgc'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$out = Join-Path $outDir 'wgc_mft_capture.exe'
$src = Join-Path $root 'wgc\WgcMftCapture.cs'
$refs = @('/r:System.Runtime.dll', '/r:System.Runtime.WindowsRuntime.dll', '/r:System.Runtime.InteropServices.WindowsRuntime.dll',
  "/r:$(Join-Path $winmd 'Windows.Foundation.winmd')", "/r:$(Join-Path $winmd 'Windows.Graphics.winmd')", '/r:System.Core.dll')
& $csc /nologo /optimize+ /target:exe /unsafe "/out:$out" @refs $src *> (Join-Path $outDir 'mft_csc.log')
if ($LASTEXITCODE -ne 0) {
  Get-Content (Join-Path $outDir 'mft_csc.log') -Encoding UTF8 | Select-Object -Last 30
  throw "wgc_mft_capture.exe compile failed (exit $LASTEXITCODE)"
}
Write-Host "[build] wgc_mft_capture.exe -> $out ($((Get-Item $out).Length) bytes)"
if (-not $NoStage) {
  $stage = Join-Path $root 'src\main\resources\dxgi\wgc_mft_capture.exe'
  Copy-Item $out $stage -Force
  Write-Host "[build] staged -> $stage"
}
