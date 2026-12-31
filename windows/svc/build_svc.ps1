# 1.7.21 build the Windows service stack (csc / .NET Framework 4):
#   YanYuRemoteSvc.exe   (LocalSystem service: secure desktop poll + Winlogon helper + named pipe IPC)
#   yy_secure_helper.exe (Winlogon desktop GDI capture -> MF software H.264 -> stdout AUs; stdin input commands)
#   SecurePipeTest.exe   (local IPC protocol test tool: --selftest / --server / --client)
# Output: <desktop>\build_ui\svc\
param(
  [switch]$Quiet
)
$ErrorActionPreference = 'Stop'
$svcDir = $PSScriptRoot
$desktop = Join-Path (Split-Path -Parent $svcDir) 'desktop'
$out = Join-Path $desktop 'build_ui\svc'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path $csc)) { $csc = 'C:\Windows\Microsoft.NET\Framework\v4.0.30319\csc.exe' }
if (-not (Test-Path $csc)) { throw "csc.exe (.NET Framework 4) not found" }

function Build-One([string]$src, [string]$exe, [string[]]$refs, [string]$log) {
  $args = @('/nologo', '/optimize+', '/target:exe', '/codepage:65001') + $refs + @("/out:$exe", (Join-Path $svcDir $src))
  & $csc @args *> (Join-Path $out $log)
  if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $out $log) -Encoding UTF8 | Select-Object -Last 25
    throw "$src compile failed (exit $LASTEXITCODE)"
  }
  if (-not $Quiet) { Write-Host "[svc] $src -> $exe ($((Get-Item $exe).Length) bytes)" }
}

Build-One 'SecureHelper.cs' (Join-Path $out 'yy_secure_helper.exe') @('/r:System.Core.dll', '/r:System.Web.Extensions.dll') 'helper_csc.log'
Build-One 'YanYuRemoteSvc.cs' (Join-Path $out 'YanYuRemoteSvc.exe') @('/r:System.Core.dll', '/r:System.ServiceProcess.dll', '/r:System.Web.Extensions.dll') 'svc_csc.log'
Build-One 'SecurePipeTest.cs' (Join-Path $out 'SecurePipeTest.exe') @('/r:System.Core.dll', '/r:System.Web.Extensions.dll') 'pipetest_csc.log'
Write-Host "[svc] done -> $out"
