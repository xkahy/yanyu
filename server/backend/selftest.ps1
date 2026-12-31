# yanyud 本地端到端自测（Windows）：实际启动二进制，用 curl.exe 走关键路径。
# 用法（在 backend 目录）：
#   powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\selftest.ps1
# 可用参数：-Exe <二进制路径> -Port 18090
# 只在本机临时目录里读写，不碰 VPS；结束后自动停止进程并清理临时目录。
# 运行 1：默认根路径（不设 YANYU_BASE_PATH），注册/登录/白名单/映射/反代/设备+内部在线状态/隧道信息/超管静态/管理按钮
# 运行 1b：同数据目录重启并设 YANYU_ADMIN_USERS=boss → 验证超管 API（boss=admin、alice 普通用户 403）
# 运行 2：隔离目录 + YANYU_BASE_PATH=/yanyu 前缀模式 + 管理后台/超管后台目录缺失（仍能启动、404 占位）
param(
    [string]$Exe = (Join-Path $PSScriptRoot 'dist\yanyud.exe'),
    [int]$Port = 18090
)

$ErrorActionPreference = 'Stop'
$script:Failed = 0
$script:Passed = 0
$script:BodyFile = $null
$script:HeaderFile = $null
$script:ReqFile = $null
$script:Base = "http://127.0.0.1:$Port"
$script:InternalToken = 'selftest-internal-token'

function Check {
    param([string]$Name, [bool]$Cond, [string]$Detail = '')
    if ($Cond) {
        $script:Passed++
        Write-Host "PASS  $Name"
    } else {
        $script:Failed++
        Write-Host "FAIL  $Name  $Detail"
    }
}

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [string]$Token = '',
        $Body = $null,
        [string[]]$ExtraHeaders = @()
    )
    $curlArgs = @('-s', '--max-time', '10', '-X', $Method, '-o', $script:BodyFile, '-D', $script:HeaderFile, '-w', '%{http_code}', '-H', 'Expect:')
    if ($Token) { $curlArgs += @('-H', "Authorization: Bearer $Token") }
    if ($null -ne $Body) {
        if ($Body -is [string]) { $json = $Body } else { $json = ($Body | ConvertTo-Json -Compress -Depth 6) }
        # 经临时文件传递请求体，避免 Windows PowerShell 5.1 传参时吞掉 JSON 中的双引号
        [System.IO.File]::WriteAllText($script:ReqFile, $json, (New-Object System.Text.UTF8Encoding($false)))
        $curlArgs += @('-H', 'Content-Type: application/json', '--data-binary', "@$($script:ReqFile)")
    }
    foreach ($h in $ExtraHeaders) { $curlArgs += @('-H', $h) }
    $curlArgs += "$script:Base$Path"
    $code = & curl.exe @curlArgs
    $text = ''
    if (Test-Path $script:BodyFile) { $text = Get-Content -Raw -Encoding UTF8 -Path $script:BodyFile }
    $hdrs = @{}
    if (Test-Path $script:HeaderFile) {
        foreach ($line in Get-Content -Encoding UTF8 -Path $script:HeaderFile) {
            if ($line -match '^HTTP/') { $hdrs = @{}; continue }
            if ($line -match '^([^:]+):\s*(.*)$') { $hdrs[$matches[1].ToLower()] = $matches[2].Trim() }
        }
    }
    return [pscustomobject]@{ Code = [int]$code; Body = [string]$text; Headers = $hdrs }
}

function Wait-Health {
    param([string]$HealthPath, [string]$BaseUrl = '')
    if (-not $BaseUrl) { $BaseUrl = $script:Base }
    for ($i = 0; $i -lt 80; $i++) {
        $code = & curl.exe -s -o NUL -w '%{http_code}' --max-time 2 "$BaseUrl$HealthPath"
        if ($code -eq '200') { return $true }
        Start-Sleep -Milliseconds 150
    }
    return $false
}

function Start-Yanyud {
    param(
        [string]$Binary,
        [int]$ListenPort,
        [string]$WorkDir,
        [hashtable]$EnvVars,
        [string]$LogPrefix
    )
    # 兼容 Windows PowerShell 5.1：临时改当前进程环境变量启动子进程，随后恢复
    $saved = @{}
    foreach ($k in @('YANYU_LISTEN', 'YANYU_DATA', 'YANYU_ADMIN_DIR', 'YANYU_SUPER_ADMIN_DIR', 'YANYU_BASE_PATH', 'YANYU_ADMIN_USERS', 'YANYU_INTERNAL_TOKEN', 'YANYU_SIGNAL_URL')) {
        $saved[$k] = [Environment]::GetEnvironmentVariable($k, 'Process')
        [Environment]::SetEnvironmentVariable($k, $null, 'Process')
    }
    [Environment]::SetEnvironmentVariable('YANYU_LISTEN', "127.0.0.1:$ListenPort", 'Process')
    foreach ($k in $EnvVars.Keys) { [Environment]::SetEnvironmentVariable($k, [string]$EnvVars[$k], 'Process') }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Binary
    $psi.WorkingDirectory = $WorkDir
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    try {
        $proc = [System.Diagnostics.Process]::Start($psi)
        $outTask = $proc.StandardOutput.ReadToEndAsync()
        $errTask = $proc.StandardError.ReadToEndAsync()
    } finally {
        foreach ($k in $saved.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k], 'Process') }
    }
    return [pscustomobject]@{ Proc = $proc; OutTask = $outTask; ErrTask = $errTask }
}

function Stop-Yanyud {
    param($Run)
    if ($null -eq $Run) { return '' }
    if (-not $Run.Proc.HasExited) {
        try { $Run.Proc.Kill() } catch { }
        $Run.Proc.WaitForExit(5000) | Out-Null
    }
    $out = ''
    $err = ''
    try { $out = $Run.OutTask.GetAwaiter().GetResult() } catch { }
    try { $err = $Run.ErrTask.GetAwaiter().GetResult() } catch { }
    return ($out + "`n" + $err)
}

$root = Join-Path ([System.IO.Path]::GetTempPath()) ("yanyu-selftest-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
$adminDir = Join-Path $root 'admin-web'
$superDir = Join-Path $root 'superadmin-web'
$dataDir = Join-Path $root 'data'
$upDataDir = Join-Path $root 'upstream-data'
$script:BodyFile = Join-Path $root 'resp.body'
$script:HeaderFile = Join-Path $root 'resp.headers'
$script:ReqFile = Join-Path $root 'req.body'
New-Item -ItemType Directory -Force -Path (Join-Path $adminDir 'assets') | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $superDir 'assets') | Out-Null
Set-Content -Encoding UTF8 -Path (Join-Path $adminDir 'index.html') -Value '<!doctype html><html><head><meta charset="utf-8"><title>yanyu admin selftest</title></head><body><h1>admin-home</h1></body></html>'
Set-Content -Encoding UTF8 -Path (Join-Path $adminDir 'assets\app.js') -Value 'window.YANYU_SELFTEST = true;'
Set-Content -Encoding UTF8 -Path (Join-Path $superDir 'index.html') -Value '<!doctype html><html><head><meta charset="utf-8"><title>super selftest</title></head><body><h1>super-home</h1></body></html>'
Set-Content -Encoding UTF8 -Path (Join-Path $superDir 'assets\app.js') -Value 'window.YANYU_SUPER_SELFTEST = true;'

$run1 = $null
$run1b = $null
$run2 = $null
$upstream = $null
$isoRoot = $null

try {
    if (-not (Test-Path $Exe)) { throw "找不到可执行文件 $Exe（先执行 go build -o dist\yanyud.exe .）" }

    Write-Host "== 运行 1：默认根路径（不设 YANYU_BASE_PATH），监听 127.0.0.1:$Port =="
    $run1 = Start-Yanyud -Binary $Exe -ListenPort $Port -WorkDir $root -EnvVars @{
        YANYU_DATA = $dataDir; YANYU_ADMIN_DIR = $adminDir; YANYU_SUPER_ADMIN_DIR = $superDir; YANYU_INTERNAL_TOKEN = $script:InternalToken
    } -LogPrefix 'run1'
    if (-not (Wait-Health -HealthPath '/api/v1/health')) { throw 'yanyud 未在预期时间内就绪（根路径 /api/v1/health）' }

    $r = Invoke-Api -Method GET -Path '/api/v1/health'
    Check '健康检查 GET /api/v1/health → 200 {ok:true,version}' ($r.Code -eq 200 -and $r.Body -match '"ok":true' -and $r.Body -match '"version"') $r.Body
    $r = Invoke-Api -Method GET -Path '/yanyu/api/v1/health'
    Check '默认根路径：/yanyu/api/v1/health → 404（不再默认带前缀）' ($r.Code -eq 404) $r.Body

    $r = Invoke-Api -Method POST -Path '/api/v1/auth/register' -Body @{ username = 'alice'; email = 'alice@example.com'; password = 'alice-pass-123' }
    Check '注册 alice → 201，user 带 role=user / disabled=false' ($r.Code -eq 201 -and $r.Body -match '"role":"user"' -and $r.Body -match '"disabled":false') $r.Body
    $reg = $r.Body | ConvertFrom-Json
    $token = $reg.token
    Check '注册返回 64 位 hex token 与 user{id,username,email,role,disabled,createdAt}' ($token -match '^[0-9a-f]{64}$' -and $reg.user.username -eq 'alice' -and $reg.user.id -and $reg.user.createdAt) $r.Body
    $r = Invoke-Api -Method POST -Path '/api/v1/auth/register' -Body @{ username = 'boss'; email = 'boss@example.com'; password = 'boss-pass-123' }
    Check '注册 boss → 201（此时仍是普通用户）' ($r.Code -eq 201 -and $r.Body -match '"role":"user"') $r.Body
    $r = Invoke-Api -Method POST -Path '/api/v1/auth/register' -Body @{ username = 'admin'; email = 'admin@example.com'; password = 'admin-pass-123' }
    Check '保留用户名 admin 不允许注册 → 400' ($r.Code -eq 400) $r.Body
    $r = Invoke-Api -Method GET -Path '/api/v1/auth/me' -Token $token
    Check 'me（Bearer）→ 200 且带 role/disabled' ($r.Code -eq 200 -and $r.Body -match '"username":"alice"' -and $r.Body -match '"role":"user"' -and $r.Body -match '"disabled":false') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/v1/auth/me'
    Check 'me 未带 token → 401 JSON' ($r.Code -eq 401 -and $r.Body -match '"error"') $r.Body
    $r = Invoke-Api -Method POST -Path '/api/v1/auth/login' -Body @{ username = 'ALICE'; password = 'alice-pass-123' }
    Check '登录（用户名大小写不敏感）→ 200' ($r.Code -eq 200 -and $r.Body -match '"token"') $r.Body
    $token2 = ($r.Body | ConvertFrom-Json).token

    $r = Invoke-Api -Method POST -Path '/api/v1/mappings' -Token $token -Body @{ alias = 'admin'; targetHost = '127.0.0.1'; targetPort = 8080; protocol = 'http'; note = '' }
    Check '保留 alias=admin → 400' ($r.Code -eq 400) $r.Body
    $r = Invoke-Api -Method POST -Path '/api/v1/mappings' -Token $token -Body @{ alias = 'bad'; targetHost = '192.168.1.5'; targetPort = 8080; protocol = 'http'; note = '' }
    Check '非法 targetHost → 400' ($r.Code -eq 400) $r.Body

    $r = Invoke-Api -Method POST -Path '/api/v1/whitelist' -Token $token -Body @{ spec = '203.0.113.0/24'; note = 'selftest' }
    Check '添加 CIDR 白名单 203.0.113.0/24 → 201' ($r.Code -eq 201 -and $r.Body -match '203\.0\.113\.0/24') $r.Body
    $wl = ($r.Body | ConvertFrom-Json).item
    $r = Invoke-Api -Method POST -Path '/api/v1/whitelist' -Token $token -Body @{ spec = 'not-an-ip'; note = '' }
    Check '非法白名单 spec → 400' ($r.Code -eq 400) $r.Body

    # 设备绑定：分配 rdpPort（15000 起）；内部接口联动 online；隧道信息接口
    $r = Invoke-Api -Method POST -Path '/api/v1/devices' -Token $token -Body @{ deviceId = '123456'; deviceSecret = '0123456789abcdef0123456789abcdef'; name = 'selftest-pc' }
    Check '绑定设备 123456 → 201，分配 rdpPort（15000-15999）' ($r.Code -eq 201 -and $r.Body -match '"rdpPort":150\d\d') $r.Body
    $dev = ($r.Body | ConvertFrom-Json).device

    $r = Invoke-Api -Method POST -Path '/api/internal/signal/device' -Body @{ deviceId = '123456'; online = $true } -ExtraHeaders @("X-Yanyu-Internal: wrong-token")
    Check '内部接口：错 token → 401' ($r.Code -eq 401) $r.Body
    $r = Invoke-Api -Method POST -Path '/api/internal/signal/device' -Body @{ deviceId = '123456'; online = $true }
    Check '内部接口：无 token → 401' ($r.Code -eq 401) $r.Body
    $r = Invoke-Api -Method POST -Path '/api/internal/signal/device' -Body @{ deviceId = '123456'; online = $true } -ExtraHeaders @("X-Yanyu-Internal: $($script:InternalToken)")
    Check '内部接口：正确 token → 200 {ok:true,updated:true}' ($r.Code -eq 200 -and $r.Body -match '"updated":true') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/v1/devices' -Token $token
    Check 'GET /api/v1/devices 显示真实 online=true 与 rdpPort' ($r.Code -eq 200 -and $r.Body -match '"online":true' -and $r.Body -match ('"rdpPort":' + $dev.rdpPort)) $r.Body

    # 映射：分配 tunnelPort（20000 起）；反代上游用 tunnelPort
    $r = Invoke-Api -Method POST -Path '/api/v1/mappings' -Token $token -Body @{ alias = 'self'; targetHost = '127.0.0.1'; targetPort = $Port; protocol = 'http'; note = 'selftest' }
    Check '添加端口映射 self → 201，分配 tunnelPort（20000-29999）并默认 enabled' ($r.Code -eq 201 -and $r.Body -match '"tunnelPort":200\d\d' -and $r.Body -match '"enabled":true') $r.Body
    $mp = ($r.Body | ConvertFrom-Json).item

    $r = Invoke-Api -Method GET -Path '/api/v1/account/tunnel' -Token $token
    Check 'GET /api/v1/account/tunnel → 200（端口段、设备 rdpPort、映射 tunnelPort、ssh -R 示例）' ($r.Code -eq 200 -and $r.Body -match '"deviceRdpPort"' -and $r.Body -match '"mappingTunnelPort"' -and $r.Body -match ('"tunnelPort":' + $mp.tunnelPort) -and $r.Body -match 'ssh -R') $r.Body

    # 起一个"隧道上游"：第二个 yanyud 监听在分配的 tunnelPort 上（模拟用户 ssh -R 后本机服务出现在隧道端口）
    $upstream = Start-Yanyud -Binary $Exe -ListenPort ([int]$mp.tunnelPort) -WorkDir $root -EnvVars @{
        YANYU_DATA = $upDataDir; YANYU_ADMIN_DIR = (Join-Path $root 'no-admin-dir'); YANYU_SUPER_ADMIN_DIR = (Join-Path $root 'no-super-dir'); YANYU_BASE_PATH = '/'
    } -LogPrefix 'upstream'
    $upBase = "http://127.0.0.1:$($mp.tunnelPort)"
    if (-not (Wait-Health -HealthPath '/api/v1/health' -BaseUrl $upBase)) { throw "隧道上游 yanyud 未就绪（$upBase）" }

    $r = Invoke-Api -Method GET -Path '/alice/self/api/v1/health'
    Check '反代（回环始终放行，上游=127.0.0.1:tunnelPort）→ 200 且前缀剥离正确' ($r.Code -eq 200 -and $r.Body -match '"ok":true') $r.Body
    $r = Invoke-Api -Method GET -Path '/alice/self/api/v1/health' -ExtraHeaders @('X-Forwarded-For: 198.51.100.9')
    Check '反代非白名单 IP → 403 中文提示页' ($r.Code -eq 403 -and $r.Body -match '白名单' -and $r.Headers['content-type'] -match 'text/html') "$($r.Code) $($r.Body)"
    $r = Invoke-Api -Method GET -Path '/alice/self/api/v1/health' -ExtraHeaders @('X-Forwarded-For: 203.0.113.50')
    Check '反代白名单内 IP（CIDR 命中）→ 200' ($r.Code -eq 200) "$($r.Code) $($r.Body)"
    $r = Invoke-Api -Method GET -Path '/alice/nosuch/'
    Check '不存在的 alias → 404 中文提示页' ($r.Code -eq 404 -and $r.Body -match '不存在或已停用') "$($r.Code) $($r.Body)"

    $r = Invoke-Api -Method GET -Path '/alice/admin'
    Check 'GET /alice/admin → 301 Location=/alice/admin/' ($r.Code -eq 301 -and $r.Headers['location'] -eq '/alice/admin/') "$($r.Code) $($r.Headers['location'])"
    $r = Invoke-Api -Method GET -Path '/alice/admin/'
    Check 'GET /alice/admin/ → 200 index.html，注入 window.YANYU_BASE_PATH=""（空字符串）' ($r.Code -eq 200 -and $r.Body -match 'admin-home' -and $r.Body -match 'window\.YANYU_BASE_PATH = "";') $r.Body
    $r = Invoke-Api -Method GET -Path '/alice/admin/assets/app.js'
    Check '管理后台静态资源 → 200' ($r.Code -eq 200 -and $r.Body -match 'YANYU_SELFTEST') "$($r.Code) $($r.Body)"
    $r = Invoke-Api -Method GET -Path '/alice/admin/' -ExtraHeaders @('X-Forwarded-For: 198.51.100.9')
    Check '管理后台不校验 IP 白名单（非白名单 XFF 仍 200）' ($r.Code -eq 200) $r.Code
    $r = Invoke-Api -Method GET -Path '/bob/admin/'
    Check '未知用户管理后台 → 404' ($r.Code -eq 404) $r.Code

    # 超管后台静态（/admin/），用户名 admin 已保留不会冲突
    $r = Invoke-Api -Method GET -Path '/admin'
    Check 'GET /admin → 301 Location=/admin/' ($r.Code -eq 301 -and $r.Headers['location'] -eq '/admin/') "$($r.Code) $($r.Headers['location'])"
    $r = Invoke-Api -Method GET -Path '/admin/'
    Check 'GET /admin/ → 200 超管后台 index.html（注入空 base path）' ($r.Code -eq 200 -and $r.Body -match 'super-home' -and $r.Body -match 'window\.YANYU_BASE_PATH = "";') $r.Body
    $r = Invoke-Api -Method GET -Path '/admin/assets/app.js'
    Check '超管后台静态资源 → 200' ($r.Code -eq 200 -and $r.Body -match 'YANYU_SUPER_SELFTEST') $r.Code
    $r = Invoke-Api -Method GET -Path '/api/admin/overview' -Token $token
    Check '普通用户访问超管 API → 403' ($r.Code -eq 403 -and $r.Body -match '"error":"forbidden"') $r.Body

    $r = Invoke-Api -Method PATCH -Path "/api/v1/mappings/$($mp.id)" -Token $token -Body @{ enabled = $false }
    Check 'PATCH 映射 enabled=false → 200' ($r.Code -eq 200 -and $r.Body -match '"enabled":false') $r.Body
    $r = Invoke-Api -Method GET -Path '/alice/self/api/v1/health'
    Check '禁用映射后反代立即 404' ($r.Code -eq 404) $r.Code
    $r = Invoke-Api -Method PATCH -Path "/api/v1/mappings/$($mp.id)" -Token $token -Body @{ enabled = $true }
    Check 'PATCH 映射重新启用 → 200' ($r.Code -eq 200 -and $r.Body -match '"enabled":true') $r.Code
    $r = Invoke-Api -Method GET -Path '/alice/self/api/v1/health'
    Check '重新启用后反代 200' ($r.Code -eq 200) $r.Code

    $r = Invoke-Api -Method DELETE -Path "/api/v1/whitelist/$($wl.id)" -Token $token
    Check '删除白名单 → 200' ($r.Code -eq 200 -and $r.Body -match '"ok":true') $r.Code
    $r = Invoke-Api -Method GET -Path '/alice/self/api/v1/health' -ExtraHeaders @('X-Forwarded-For: 203.0.113.50')
    Check '删除白名单后原 IP 立即 403' ($r.Code -eq 403) $r.Code
    $r = Invoke-Api -Method DELETE -Path "/api/v1/mappings/$($mp.id)" -Token $token
    Check '删除映射 → 200' ($r.Code -eq 200) $r.Code
    $r = Invoke-Api -Method GET -Path '/alice/self/api/v1/health'
    Check '删除映射后反代 404' ($r.Code -eq 404) $r.Code

    $r = Invoke-Api -Method POST -Path '/api/v1/auth/logout' -Token $token2
    Check 'logout → 200 {ok:true}' ($r.Code -eq 200 -and $r.Body -match '"ok":true') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/v1/auth/me' -Token $token2
    Check 'logout 后 token 失效 → 401' ($r.Code -eq 401) $r.Code
    $r = Invoke-Api -Method GET -Path '/api/v1/auth/me' -Token $token
    Check '另一会话 token 仍有效 → 200' ($r.Code -eq 200) $r.Code

    Write-Host '-- 停止运行 1 并读取启动日志 --'
    $logText = Stop-Yanyud $run1
    $run1 = $null
    Check '启动日志包含 监听地址/数据目录/管理后台目录/超管后台目录/信令地址' ($logText -match '启动: 监听地址=127\.0\.0\.1:' -and $logText -match '数据目录=' -and $logText -match '管理后台目录=' -and $logText -match '超级管理员后台目录=' -and $logText -match '信令地址=') $logText
    Check '默认根路径启动日志：路径前缀=（无前缀）' ($logText -match '路径前缀=（无前缀）') $logText
    Check '启动日志：内部 token 已配置（无默认令牌警告）' ($logText -notmatch '内置默认令牌') $logText
    Write-Host '---- yanyud 运行 1 日志（节选）----'
    ($logText -split "`n" | Select-Object -First 6) | ForEach-Object { Write-Host "  $_" }

    Write-Host ''
    Write-Host "== 运行 1b：同数据目录重启并设 YANYU_ADMIN_USERS=boss → 超管 API =="
    $run1b = Start-Yanyud -Binary $Exe -ListenPort $Port -WorkDir $root -EnvVars @{
        YANYU_DATA = $dataDir; YANYU_ADMIN_DIR = $adminDir; YANYU_SUPER_ADMIN_DIR = $superDir; YANYU_INTERNAL_TOKEN = $script:InternalToken; YANYU_ADMIN_USERS = 'boss'
    } -LogPrefix 'run1b'
    if (-not (Wait-Health -HealthPath '/api/v1/health')) { throw '运行 1b：yanyud 未在预期时间内就绪' }
    $r = Invoke-Api -Method POST -Path '/api/v1/auth/login' -Body @{ username = 'boss'; password = 'boss-pass-123' }
    Check 'boss 登录 → user.role=admin（启动时按 YANYU_ADMIN_USERS 提升）' ($r.Code -eq 200 -and $r.Body -match '"role":"admin"') $r.Body
    $bossToken = ($r.Body | ConvertFrom-Json).token
    $r = Invoke-Api -Method POST -Path '/api/v1/auth/login' -Body @{ username = 'alice'; password = 'alice-pass-123' }
    $aliceToken = ($r.Body | ConvertFrom-Json).token

    $r = Invoke-Api -Method GET -Path '/api/admin/overview' -Token $bossToken
    Check 'GET /api/admin/overview（boss）→ 200，users/devices/mappings/whitelist/keepalive/recentUsers' ($r.Code -eq 200 -and $r.Body -match '"users":' -and $r.Body -match '"devices"' -and $r.Body -match '"mappings"' -and $r.Body -match '"whitelist"' -and $r.Body -match '"keepalive"' -and $r.Body -match '"recentUsers"') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/admin/overview' -Token $aliceToken
    Check '普通用户 alice 访问 /api/admin/overview → 403' ($r.Code -eq 403) $r.Body
    $r = Invoke-Api -Method GET -Path '/api/admin/users?query=boss' -Token $bossToken
    Check 'GET /api/admin/users?query=boss → 200 role=admin，含 deviceCount/mappingCount/lastLoginAt' ($r.Code -eq 200 -and $r.Body -match '"role":"admin"' -and $r.Body -match '"deviceCount"' -and $r.Body -match '"mappingCount"' -and $r.Body -match '"lastLoginAt"') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/admin/users?query=alice' -Token $bossToken
    $aliceId = (($r.Body | ConvertFrom-Json).items | Where-Object { $_.username -eq 'alice' }).id
    $r = Invoke-Api -Method POST -Path "/api/admin/users/$aliceId/disable" -Token $bossToken
    Check 'POST /api/admin/users/{alice}/disable → 200' ($r.Code -eq 200 -and $r.Body -match '"ok":true') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/v1/auth/me' -Token $aliceToken
    Check '被禁用用户已有 token 立即失效 → 401' ($r.Code -eq 401) $r.Code
    $r = Invoke-Api -Method POST -Path '/api/v1/auth/login' -Body @{ username = 'alice'; password = 'alice-pass-123' }
    Check '被禁用用户登录 → 403' ($r.Code -eq 403 -and $r.Body -match '禁用') $r.Body
    $r = Invoke-Api -Method POST -Path "/api/admin/users/$aliceId/enable" -Token $bossToken
    Check 'POST /api/admin/users/{alice}/enable → 200' ($r.Code -eq 200) $r.Code
    $r = Invoke-Api -Method GET -Path '/api/admin/logs' -Token $bossToken
    Check 'GET /api/admin/logs → 200，含 user.disable / user.enable（by=boss）' ($r.Code -eq 200 -and $r.Body -match '"action":"user.disable"' -and $r.Body -match '"action":"user.enable"' -and $r.Body -match '"by":"boss"') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/admin/devices' -Token $bossToken
    Check 'GET /api/admin/devices → 200，含 username/rdpPort/online' ($r.Code -eq 200 -and $r.Body -match '"username":"alice"' -and $r.Body -match '"rdpPort":150\d\d') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/admin/mappings' -Token $bossToken
    Check 'GET /api/admin/mappings → 200' ($r.Code -eq 200) $r.Code
    $r = Invoke-Api -Method GET -Path '/api/admin/whitelist?username=alice' -Token $bossToken
    Check 'GET /api/admin/whitelist?username=alice → 200' ($r.Code -eq 200) $r.Code

    Write-Host '-- 停止运行 1b --'
    $logText1b = Stop-Yanyud $run1b
    $run1b = $null
    Check '运行 1b 启动日志：已按 YANYU_ADMIN_USERS 提升 boss' ($logText1b -match '提升为管理员: boss') $logText1b

    Write-Host ''
    Write-Host '== 运行 2：隔离目录 + YANYU_BASE_PATH=/yanyu 前缀模式 + 管理后台/超管后台目录缺失 =='
    $isoRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("yanyu-selftest-iso-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
    $isoBin = Join-Path $isoRoot 'bin'
    New-Item -ItemType Directory -Force -Path $isoBin | Out-Null
    $isoExe = Join-Path $isoBin 'yanyud.exe'
    Copy-Item -Path $Exe -Destination $isoExe -Force
    $isoPort = $Port + 1
    $script:Base = "http://127.0.0.1:$isoPort"
    $run2 = Start-Yanyud -Binary $isoExe -ListenPort $isoPort -WorkDir $isoBin -EnvVars @{
        YANYU_DATA = (Join-Path $isoRoot 'data'); YANYU_BASE_PATH = '/yanyu'
    } -LogPrefix 'run2'
    if (-not (Wait-Health -HealthPath '/yanyu/api/v1/health')) { throw '运行 2：yanyud 未在预期时间内就绪（/yanyu/api/v1/health）' }

    $r = Invoke-Api -Method GET -Path '/yanyu/api/v1/health'
    Check '前缀模式：GET /yanyu/api/v1/health → 200' ($r.Code -eq 200 -and $r.Body -match '"ok":true') $r.Body
    $r = Invoke-Api -Method GET -Path '/api/v1/health'
    Check '前缀模式：/api/v1/health → 404' ($r.Code -eq 404) $r.Code
    $r = Invoke-Api -Method POST -Path '/yanyu/api/v1/auth/register' -Body @{ username = 'bob'; email = 'bob@example.com'; password = 'bob-pass-1234' }
    Check '前缀模式：注册 bob → 201' ($r.Code -eq 201) $r.Body
    $r = Invoke-Api -Method GET -Path '/yanyu/bob/admin'
    Check '前缀模式：/yanyu/bob/admin → 301 /yanyu/bob/admin/' ($r.Code -eq 301 -and $r.Headers['location'] -eq '/yanyu/bob/admin/') "$($r.Code) $($r.Headers['location'])"
    $r = Invoke-Api -Method GET -Path '/yanyu/bob/admin/'
    Check '管理后台目录缺失：仍启动，/yanyu/bob/admin/ → 404 占位提示' ($r.Code -eq 404 -and $r.Body -match '管理后台尚未部署') "$($r.Code) $($r.Body)"
    $r = Invoke-Api -Method GET -Path '/yanyu/admin/'
    Check '前缀模式 + 超管后台目录缺失：/yanyu/admin/ → 404 占位提示' ($r.Code -eq 404 -and $r.Body -match '超级管理员后台尚未部署') "$($r.Code) $($r.Body)"
    $r = Invoke-Api -Method GET -Path '/yanyu/bob/desk/'
    Check '前缀模式无映射时的 alias 路由 → 404（回环放行后查映射）' ($r.Code -eq 404 -and $r.Body -match '不存在或已停用') $r.Code

    $logText2 = Stop-Yanyud $run2
    $run2 = $null
    Check '运行 2 启动日志：管理后台目录=未找到…' ($logText2 -match '管理后台目录=未找到') $logText2
    Check '运行 2 启动日志：超级管理员后台目录=未找到…' ($logText2 -match '超级管理员后台目录=未找到') $logText2
    Check '运行 2 启动日志：路径前缀=/yanyu' ($logText2 -match '路径前缀=/yanyu') $logText2
    Check '运行 2 启动日志：未配置内部 token → 默认令牌警告' ($logText2 -match '内置默认令牌') $logText2
}
finally {
    foreach ($run in @($run1, $run1b, $run2, $upstream)) {
        if ($null -ne $run -and $null -ne $run.Proc -and -not $run.Proc.HasExited) {
            try { $run.Proc.Kill() } catch { }
        }
    }
    Start-Sleep -Milliseconds 200
    try { Remove-Item -Recurse -Force -Path $root -ErrorAction SilentlyContinue } catch { }
    if ($isoRoot) { try { Remove-Item -Recurse -Force -Path $isoRoot -ErrorAction SilentlyContinue } catch { } }
}

Write-Host ''
Write-Host ("== 自测结果：PASS {0} / FAIL {1} ==" -f $script:Passed, $script:Failed)
if ($script:Failed -gt 0) { exit 1 }
exit 0
