# Build + test yanyud locally. ASCII-only on purpose (Windows PowerShell 5.1 safe).
# Usage:  powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 [-Version 1.0.0]
param(
    [string]$Version = '1.0.0'
)

$ErrorActionPreference = 'Stop'
$go = 'go'
if (-not (Test-Path $go)) { $go = 'go' }

Set-Location -LiteralPath $PSScriptRoot
$dist = Join-Path $PSScriptRoot 'dist'
if (-not (Test-Path $dist)) { New-Item -ItemType Directory -Path $dist | Out-Null }

Write-Host '== gofmt =='
& $go fmt ./...
if ($LASTEXITCODE -ne 0) { exit 1 }

Write-Host '== go vet =='
& $go vet ./...
if ($LASTEXITCODE -ne 0) { exit 1 }

Write-Host '== go test =='
& $go test ./... -count=1
if ($LASTEXITCODE -ne 0) { exit 1 }

$ldflags = "-s -w -X main.Version=$Version"

Write-Host '== build windows/amd64 =='
$env:CGO_ENABLED = '0'
Remove-Item Env:GOOS -ErrorAction SilentlyContinue
Remove-Item Env:GOARCH -ErrorAction SilentlyContinue
& $go build -trimpath -ldflags $ldflags -o (Join-Path $dist 'yanyud.exe') .
if ($LASTEXITCODE -ne 0) { exit 1 }

Write-Host '== build linux/amd64 =='
$env:GOOS = 'linux'
$env:GOARCH = 'amd64'
& $go build -trimpath -ldflags $ldflags -o (Join-Path $dist 'yanyud-linux-amd64') .
$rc = $LASTEXITCODE
Remove-Item Env:GOOS -ErrorAction SilentlyContinue
Remove-Item Env:GOARCH -ErrorAction SilentlyContinue
Remove-Item Env:CGO_ENABLED -ErrorAction SilentlyContinue
if ($rc -ne 0) { exit 1 }

Write-Host '== artifacts =='
Get-ChildItem -LiteralPath $dist | Select-Object Name, Length, LastWriteTime | Format-Table -AutoSize
Get-FileHash -LiteralPath (Join-Path $dist 'yanyud-linux-amd64') -Algorithm SHA256 | Format-List Path, Hash
Get-FileHash -LiteralPath (Join-Path $dist 'yanyud.exe') -Algorithm SHA256 | Format-List Path, Hash
exit 0
