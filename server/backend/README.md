# yanyud · 依宇远程 Go 后端（+ xk-signal 配套改动）

负责目录：`server/backend`（Go 1.24.4，模块 `yanyud`，**只使用标准库**，零第三方依赖）与 `server/signal`（Node 信令/保活，配套多用户改动）。接口字段以 `server\docs\CONTRACT.md` 第 2 节为基础，本文档与 [DEPLOY.md](DEPLOY.md) 记录后续增量（多用户隔离、端口池、超管后台）。部署见 [DEPLOY.md](DEPLOY.md)。

## 文件结构（backend）

| 文件 | 说明 |
| --- | --- |
| `main.go` | 入口：环境变量（`YANYU_LISTEN/DATA/BASE_PATH/ADMIN_USERS` 等）、启动日志、优雅退出、`YANYU_ADMIN_USERS` 提升管理员 |
| `server.go` | `Config`/`Server`、`ServeHTTP` 顶层分发（前缀剥离 → `/api` → 多租户）、访问日志、JSON 辅助、`clientIP`、内部 token / 信令地址解析 |
| `store.go` | JSON 文件存储（users/sessions/devices/whitelists/mappings/admin_logs），互斥锁 + 原子写、端口分配/迁移（`rdpPort` 15000–15999、`tunnelPort` 20000–29999）、在线状态更新、**未绑定设备在线状态内存缓存（24h TTL，绑定设备时套用）** |
| `password.go` | PBKDF2-HMAC-SHA256 自实现（120000 次、16 字节随机盐、常量时间校验） |
| `validation.go` | 用户名/别名/邮箱/设备号/IP·CIDR 校验与规范化；保留名 `api`、`admin`、别名 `admin` |
| `auth.go` | register / login / logout / me、Bearer 鉴权、token 哈希、禁用检查、登录时间更新 |
| `api.go` | `/api/v1` 路由分发；devices、whitelist、mappings（含 `rdpPort`/`tunnelPort`） |
| `internal.go` | `POST /api/internal/signal/device`（回环 + 内部 token）、在线状态解析（秒/毫秒/RFC3339） |
| `keepalive.go` | `/api/v1/devices/{id}/keepalive` POST/GET/DELETE → 调 xk-signal；`GET /api/v1/account/tunnel` |
| `admin_store.go` | 超管存储操作：提升管理员、禁用/启用、重置密码、级联删除、日志（保留 500 条）、任意设备/映射/白名单删除 |
| `admin_api.go` | `/api/admin/*`：overview/users/devices/mappings/whitelist/logs 与写操作 |
| `admin_keepalive.go` | `/api/admin/keepalive`、`/api/admin/keepalive/{owner}/stop`（聚合 xk-signal 内部列表，条目含 `viewerPort`） |
| `wsview.go` | `GET /api/admin/keepalive/{owner}/view`：管理员 WebSocket 实时查看/操作保活画面——`?token=`/Bearer/子协议 token 鉴权、校验信令 view 会话（starting/running + guacd + wsPort）、对 keeper `127.0.0.1:<viewerPort>` 与浏览器握手后**字节级双向透传**、审计 `keepalive.view`/`keepalive.view_end`；keeper 断开即关闭查看连接 |
| `wsview_test.go` | 手写最小 WebSocket 帧/握手工具 + fake keeper WS 回显服务 + mock 信令：鉴权/状态/升级/帧透传/审计/断开关闭 |
| `subpath.go` | **子路径兼容（仅映射反代）**：HTML `src/href/action/poster` 与 CSS `url()`/`@import` 根路径补公开前缀；HTML 注入运行时 shim（fetch/XHR/WebSocket/EventSource/sendBeacon/history 包装）；可选 JS 字符串字面量保守改写（`YANYU_REWRITE_JS=1`，默认关）；`Location` 头补前缀；gzip/deflate 解压改写；只处理 200 + 已知 Content-Length ≤2MB 的 html/css/(js)，其余（SSE/二进制/大文件/chunked/206/3xx/4xx/5xx/101）原样流式透传 |
| `subpath_test.go` | 前缀规则、HTML/CSS/JS 改写、shim 注入位置与包装清单、gzip、各类不改写条件、Location、集成（mock 上游 HTML/CSS/JS/redirect/JSON/大文件/SSE 不缓冲、WebSocket `/alice/ws/ws` → 上游 `/ws`、`YANYU_BASE_PATH` 下前缀含 basePath） |
| `subpath_shim_smoke.js` | 用 Node vm 沙箱执行 `subpath.go` 里的 shim 模板（stub 浏览器 API）验证 24 条前缀化规则 |
| `releases_store.go` | 安装包发布元数据（`Release` 类型含 `mandatory` + `releases.json` 读写：`ListReleases`/`FindRelease`/`FindReleaseFile`/`AddRelease`/`UpdateRelease`/`DeleteRelease`；platform 升序、同平台 createdAt 倒序） |
| `releases_api.go` | 超管 `POST/GET /api/admin/releases`、`PATCH/DELETE /api/admin/releases/{id}`（multipart 流式上传 + sha256，300MB 上限，ASCII 文件名清洗，扩展名校验，`mandatory` 字段上传/修改）；公开 `GET /api/v1/update/latest`（语义化版本比较，published+stable 最大版本，响应含 `mandatory`：hasUpdate=false 时固定 false；`downloadUrl` 按请求 `X-Forwarded-Proto`/`X-Forwarded-Host`/`Host` 生成绝对 http(s) URL，无 Host 时回落相对路径；`requestScheme`/`requestHost`/`releaseDownloadAbsURL`）；`GET/HEAD /releases/<platform>/<filename>`（仅已发布、防穿越、流式、attachment）；版本解析/比较 `parseSemver`/`compareSemver`/`normalizeSemver` |
| `releases_test.go` | 发布功能测试（版本比较、文件名清洗、上传/校验/权限/日志、latest、下载安全、排序、重启持久化、大小上限） |
| `web.go` | 多租户 + 超管静态路由（`/admin`、`/<user>/admin`、`/<user>/<alias>` 反代）、静态文件（穿越防护、`index.html` 注入 `window.YANYU_BASE_PATH`）、中文提示页 |
| `admin.go` | `resolveAdminDir()` / `resolveSuperAdminDir()`：`YANYU_ADMIN_DIR`/`YANYU_SUPER_ADMIN_DIR` → `../admin-web`/`../superadmin-web` → `./...`（超管额外 `/opt/yanyu/superadmin-web`） |
| `proxy.go` | `httputil.ReverseProxy`（HTTP + WebSocket Upgrade），剥离前缀、上游固定 `127.0.0.1:<tunnelPort>` |
| `*_test.go` | 见「测试」；`ports_test.go`、`internal_test.go`、`keepalive_test.go`、`admin_test.go` 为本次新增 |
| `selftest.ps1` | 端到端自测（起二进制 + curl.exe；根路径 / 重启提升 admin / `/yanyu` 前缀与目录缺失） |
| `build.ps1` | fmt → vet → test → windows/linux 构建 → SHA256 |
| `DEPLOY.md` | 部署说明（yanyud + xk-signal 更新、内部 token、systemd、Caddy、端口池与 ssh -R、超管后台） |

## 文件结构（signal）

| 文件 | 说明 |
| --- | --- |
| `server.js` | 信令中继 + 设备在线状态推送（hello/close/替换判断）+ 按 owner 的多实例保活（Map）+ 新增 `GET /signal/internal/keepalive`（回环 + 内部 token）；支持作为模块 `require` 供测试 |
| `guac_keeper.js` | 保活 + **画面双向桥**：guacd ready 后开只绑 127.0.0.1 的 WS 服务（随机端口，子协议 guacamole，多查看者）；guacd→查看者广播显示指令（audio/video 流整条丢弃）；查看者→guacd 仅转发 key/mouse/size/sync/clipboard/nop/ack（`disconnect` 等过滤；common-js 内部 ping 只回显）；初始回放缓存（默认 64MB，`XK_VIEWER_REPLAY_MAX` 可调，超限裁剪+补发 size）；viewer 端口原子写入 `XK_VIEWER_PORT_FILE`（退出删除）；`XK_GUAC_RDP_PORT` 仍按会话 rdpPort 传入 |
| `test_keepalive_multi.js` | mock 测试（mock yanyud + mock guacd + 真实 ws）：在线推送与重试、多 owner start/status/stop、rdpPort 透传、默认 13489、内部列表/view 鉴权、查看者初始回放/输入转发/多查看者/断开不影响保活/回放上限裁剪/停止时关闭查看连接 |
| `test_ws_heartbeat.js` | **ws 心跳测试**（mock yanyud，小超时加速）：连接建立立即 ping；自动回 pong 的客户端保持；`autoPong:false` 客户端超时被 terminate 且推 `online:false`、conns 清理；不回 pong 但发业务 `{"type":"ping"}` 的客户端可保活、停发后被清理；未 hello 空连接被清理且无 presence；replaced 替换逻辑不变 |

## 快速开始（本机）

```powershell
cd server/backend
$go = 'go'
& $go run .                                   # 默认根路径；数据 ./data
# 健康检查：curl.exe -s http://127.0.0.1:18090/api/v1/health

cd server/signal
$env:NODE_PATH = '/path/to/node_modules' # 本机 ws 模块位置（VPS 上为 /opt/xk-signal/node_modules）
node test_keepalive_multi.js                  # mock 测试（约 8 秒，包含 5 秒 keeper running 等待）
```

本地联调跨进程时可同时在本机起 xk-signal（`node server.js`，默认监听 127.0.0.1:28100，需要 `XK_SIGNAL_STATE` 指向临时目录与 `YANYU_INTERNAL_TOKEN` 与 yanyud 一致）。

## 环境变量（yanyud）

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `YANYU_LISTEN` | `127.0.0.1:18090` | 监听地址 |
| `YANYU_DATA` | `./data` | 数据目录（JSON 文件，自动创建） |
| `YANYU_ADMIN_DIR` | 自动探测 | 用户后台静态目录；`YANYU_ADMIN_DIR` → 可执行文件 `../admin-web`、`../../admin-web` → 工作目录 `./admin-web`、`../admin-web` |
| `YANYU_SUPER_ADMIN_DIR` | 自动探测 | 超管后台静态目录；同上规则（目录名 `superadmin-web`）+ `/opt/yanyu/superadmin-web` |
| `YANYU_BASE_PATH` | `""`（空，根路径） | 路径前缀；空或 `/` = 根路径；`/yanyu` = 挂前缀 |
| `YANYU_REWRITE_JS` | 空（关闭） | 子路径兼容：对映射反代的 `application/javascript` 响应做保守字符串字面量改写（默认只注入 shim、不改 JS 文件）；`1`/`true`/`yes`/`on` 开启 |
| `YANYU_INTERNAL_TOKEN` | 见下 | 内部令牌；`YANYU_INTERNAL_TOKEN` → `XK_INTERNAL_TOKEN` → `*_FILE` 文件 → 内置默认（告警）。xk-signal 用同一解析顺序 |
| `YANYU_SIGNAL_URL` | `http://127.0.0.1:28100` | 信令基址（保活代理与超管保活列表用） |
| `YANYU_ADMIN_USERS` | 空 | 逗号分隔；启动时把已存在的这些用户提升为 `admin`（如 `operator`） |

## API 速查（根路径）

**用户端（Bearer）**：`/api/v1/health`、`/api/v1/auth/{register,login,logout,me}`（user JSON 含 `role`/`disabled`）、**`POST /api/v1/auth/change-password`（自助改密：body `{oldPassword,newPassword}`，保留当前会话、失效其他会话）**、`/api/v1/devices`（GET/POST/DELETE，含 `rdpPort`、真实 `online/lastSeen`）、`/api/v1/devices/{id}/keepalive`（POST `{user,password,width?,height?}` / GET / DELETE）、`/api/v1/whitelist`、`/api/v1/mappings`（含 `tunnelPort`）、`/api/v1/account/tunnel`。

**公开（无需登录）**：`GET /api/v1/update/latest?platform=windows|android&version=<当前版本>`（`{hasUpdate, version, notes, downloadUrl, sha256, size, publishedAt, mandatory}`；只考虑 `published && channel=stable`，语义化版本比较 `1.10.0 > 1.9.0`；`mandatory` 为该最新已发布版本的强制更新标记，**`hasUpdate:false` 时固定 `false` 且其余字段为空串/0**；旧客户端忽略 `mandatory` 不受影响；**`downloadUrl` 为绝对 http(s) URL**（`<scheme>://<host><basePath>/releases/<platform>/<filename>`：scheme 取 `X-Forwarded-Proto` 否则 TLS/http，host 取 `X-Forwarded-Host` 否则 `Host`，无 Host 时回落相对路径；管理端 item 的 `downloadUrl` 仍为相对路径））；`GET/HEAD /releases/<platform>/<filename>`（仅已发布记录可下载，流式，`.zip`/`.apk` Content-Type + attachment，防路径穿越）。

**内部**：`POST /api/internal/signal/device`（回环 + `X-Yanyu-Internal`，body `{deviceId, online, at|ts?}` → `{ok, updated}`）；xk-signal `GET /signal/internal/keepalive`（快照含 `viewerPort`）与 `GET /signal/internal/keepalive/view?owner=<id>`（`{owner,state,pid,mode,rdpPort,wsPort,hasProcess}`，无会话 404）。

**超管（Bearer 且 role=admin）**：`GET /api/admin/overview`、`GET /api/admin/users?query=&page=&size=`、`POST /api/admin/users/{id}/disable|enable|reset-password`、`DELETE /api/admin/users/{id}`、`GET /api/admin/devices?query=`、`DELETE /api/admin/devices/{id}`、`GET /api/admin/mappings?query=`、`DELETE /api/admin/mappings/{id}`、`GET /api/admin/whitelist?username=`、`DELETE /api/admin/whitelist/{id}`、`GET /api/admin/logs?limit=`、`GET /api/admin/keepalive`（含 `viewerPort`）、`POST /api/admin/keepalive/{owner}/stop`、**`GET /api/admin/keepalive/{owner}/view?token=<admin token>`（WebSocket 升级，实时查看/操作保活画面）**、**`POST/GET /api/admin/releases`（multipart 上传 / 列表：platform、version、notes、published?、mandatory?、channel?、file；windows 仅 `.zip`、android 仅 `.apk`，≤300MB，文件名清洗为 ASCII 安全名；item 含 `mandatory`）**、**`PATCH/DELETE /api/admin/releases/{id}`（`{published?,notes?,mandatory?}`；删除记录+文件）**。日志 action 新增 `release.upload`/`release.publish`/`release.unpublish`/`release.update`/`release.delete`。字段、鉴权失败码与 admin-dev 对接说明见 [DEPLOY.md](DEPLOY.md) 第 6 节与第 11 节。

**对外路由**：`/api/...` → `/admin`（301）→ `/admin/...` 超管静态 → `/<username>/admin/...` 用户静态 → `/<username>/<alias>/...` 反代（先 IP 白名单，再查映射）→ 404 中文页。

## 实现约定与边界（联调须知）

- **用户名/保留名**：注册/登录/路径段转小写；保留 `api`、`admin`；alias 保留 `admin`；邮箱不唯一。
- **密码**：8–64 个 Unicode 字符；PBKDF2-HMAC-SHA256 120000 次；库中 `pbkdf2-sha256$120000$<salt>$<hash>`；管理员重置密码用同一规则并清空该用户全部会话。**自助改密** `POST /api/v1/auth/change-password`（Bearer，body `{oldPassword,newPassword}`）：未登录 401；原密码错误 400「原密码不正确」；新密码不合规（8–64）或与原密码相同 400；成功 200 `{ok:true}`，**保留当前会话 token、该用户其他会话全部失效**（旧密码立即失效），服务端日志记录结果不记密码；失败不改任何状态。
- **token**：32 字节随机数的 64 位 hex；库中只存 SHA-256 与 30 天过期；登出只吊销当前会话；禁用/重置密码/删除用户会清空该用户全部会话；鉴权时二次检查 `disabled`。
- **禁用用户**：登录时密码正确才返回 403（密码错误仍 401）；已有 token 立即 401。
- **设备**：`deviceId` 全局唯一（被他人绑定 409）；同账号重复绑定更新 secret/名称并**保留 rdpPort**；`online/lastSeen` 由信令内部推送更新（`lastSeen` 只前进不后退）；**未绑定设备的推送写入内存缓存（24h TTL，自最后一次推送起算，最多 4096 条），绑定/重绑时套用缓存的 `online/lastSeen` 并消费该条目——设备先 hello 在线、后绑定也能立即显示 `online:true`；yanyud 重启会清空未消费缓存**；删除释放 rdpPort。
- **端口池**：`rdpPort` 15000–15999、`tunnelPort` 20000–29999，全局唯一、最小空闲优先、删除回收、重启不变；池满 503 `port_pool_exhausted`；老数据启动时迁移（先到先得，重复/越界重分配）。
- **映射**：反代上游固定 `127.0.0.1:<tunnelPort>`；`targetHost/targetPort` 仅校验/展示；`protocol` http/ws 都走同一 ReverseProxy；PATCH 仅 `enabled?/note?`；删除回收 tunnelPort；所有增删改即时生效。
- **反代**：剥离 `/<username>/<alias>` 前缀；保留查询串/方法/请求体/响应头；上游 Host 改为 `127.0.0.1:<tunnelPort>`；XFF 由后端重写为直连对端；上游失败 502 中文页（含 ssh -R 提示）；不设置读写超时以支持 WebSocket/流式。**子路径兼容**（仅映射反代，不动 admin/API）：公开前缀 = `YANYU_BASE_PATH + "/" + username + "/" + alias`；HTML 的 `src/href/action/poster`、CSS 的 `url()`/`@import` 根路径（单 `/` 开头、非 `//`、未带前缀）补前缀，HTML 在 `<head>` 最前注入运行时 shim（包装 `fetch`（字符串/URL/Request）、`XMLHttpRequest.open`、`WebSocket`、`EventSource`、`navigator.sendBeacon`、`history.pushState/replaceState`：同源根路径补前缀，保留 query/hash 与 ws/wss，跨域/协议相对/已带前缀/相对路径不动）；`Location` 头根路径补前缀；请求上游 `Accept-Encoding: identity`，上游仍 gzip/deflate 时解压改写并删 `Content-Encoding`、重算 `Content-Length`；JS 文件默认不改写（`YANYU_REWRITE_JS=1` 开启保守字符串字面量改写）；改写不依赖 Content-Length（`Content-Type` 按前缀/包含匹配，忽略 charset 参数）：200 的 html/css/(js) 响应——无论已知长度 ≤2MB 还是 chunked——都会读取到 2MB 上限内后改写并设置新 `Content-Length`、清 `Transfer-Encoding`；超过 2MB 则把已读部分与剩余流拼回原样透传；SSE/二进制/声明长度>2MB/206/3xx/4xx/5xx/101 一律原样透传不缓冲。详见 [DEPLOY.md](DEPLOY.md) 6.1。
- **IP 白名单**：非回环对端忽略 XFF；回环对端取 XFF 首项（带但非法 → 403）；回环始终放行；先 IP 后映射；后台静态（用户后台与超管后台）不校验 IP。
- **内部 token 解析顺序**（yanyud 与 xk-signal 完全相同）：`YANYU_INTERNAL_TOKEN` → `XK_INTERNAL_TOKEN` → `YANYU_INTERNAL_TOKEN_FILE` → `XK_INTERNAL_TOKEN_FILE` 文件内容 → 默认 `yanyu-internal-default-token`（启动告警）。
- **设备在线推送**：hello 成功推 `online:true`；close 且该 ws 仍是当前连接（`conns.get(id) === ws`）才推 `online:false`；被替换的旧 ws 在 hello 时 `deviceId=null`，其 close 不推送；SIGTERM 尽力推 offline，等待 300ms 退出。推送异步非阻塞：单次 2s 超时，失败（网络/超时/非 2xx）按 500ms→1.5s→4s 退避重试最多 3 次，重试推送当时的最新状态 `conns.has(id)`（不重推旧事件）；推送成功会清掉待执行的重试；失败只写 diag 日志，不影响 ws 连接。
- **保活**：`/signal/keepalive/start` 可选 `rdpPort`（默认 13489，非法 400 `bad_rdp_port`）；`owner` 必须在信令在线（`conns`，即设备 hello 的数值 ID）否则 403 `controller_offline`；每个 owner 独立进程/日志；同一 owner 重复 start 替换旧进程；限速按 `ip|owner` 6 次/5 分钟；`status`/`stop` 带 `?owner=` / `{owner}` 按 owner；无 owner 时 0/1 个会话保持旧单对象，多会话 409 `multiple_owners`；TTL 6 小时；owner 离线 15 秒后自动停。
- **yanyud 保活代理**：设备必须属于当前用户（否则 404，不调信令）；`owner`/`rdpPort` 由后端按设备记录填写（忽略客户端传的同名字段），`width/height` 透传；信令业务错误（400/403/429）原样透传状态码与 JSON；信令不可达 502 `signal_unavailable`。
- **超管**：禁用自己 / 删除自己 → 400；重置密码不清自己的会话除外（重置谁就清谁的会话，包含管理员自己）；`users` 列表按注册时间倒序、分页；`logs` 新的在前、保留 500 条、`limit` 1–500；`overview.keepalive` 为有 PID 的保活会话数（信令不可达记 0）；保活列表按 `startedAt` 倒序，未绑定 owner 的 username 为空串。
- **数据文件**：`users.json`、`sessions.json`、`devices.json`、`whitelists.json`、`mappings.json`、`admin_logs.json`、`releases.json`；安装包文件在 `<数据目录>/releases/<platform>/<filename>`（启动时自动创建目录；上传临时文件在 `releases/.tmp/`）；写临时文件 → fsync → rename（Windows 重试）；失败回滚内存。

## 测试

```powershell
cd server/backend
$go = 'go'
& $go vet ./...
& $go test ./... -count=1 -v -cover
```

最近结果：**60 个顶层测试 + 51 个子测试全部 PASS，语句覆盖率 82.9%**，约 12–16s。新增覆盖：**latest `downloadUrl` 绝对化**（`TestReleaseDownloadURLAbsolute`：默认 httptest 主机 http URL、`X-Forwarded-Proto: https`、`X-Forwarded-Proto`+`X-Forwarded-Host`、多值/大小写/空格、非法 proto 回退 http、非法 XFH 回退 Host、仅 Host、`r.TLS`→https、无 Host 回落相对路径、带 `YANYU_BASE_PATH` 的绝对 URL、管理端 item 保持相对）；**强制更新 `mandatory`**（`TestReleaseMandatory`：上传缺省/显式 false/true/非法 400、item 与列表带 mandatory、releases.json 持久化、latest 有更新时返回最新版本的 mandatory（true/false）、hasUpdate=false（已最新/更高/无发布）时 mandatory=false、PATCH 仅改 mandatory → `release.update` 日志 detail 含 mandatory=false、组合 PATCH、只改 notes 兼容、latest 取版本号最大记录的 mandatory、取消发布最新后回退并带次新 mandatory、**旧数据缺 mandatory 字段重新加载后按 false**）；**软件更新/发布**（`TestSemverCompare`：1.10>1.9、1.0.0>1.0.0-beta、beta.2<beta.11、v 前缀与 +build、非法版本；`TestSanitizeReleaseFilename`：中文/空格/括号/反斜杠/前导点/空/超长；`TestReleaseUploadListPatchDelete`：权限 401/403/405、11 种 400 校验、201 + sha256/size/落盘/`release.upload`、列表、草稿不参与 latest/不可下载、PATCH 发布→`release.publish` + latest + 下载 200/HEAD（Content-Type/Disposition/Length）、latest 边界（1.4.4/1.4.5/1.4.6/缺省/带 v/非法 400）、PATCH notes→`release.update`、空 body/不存在/notes 超长、取消发布→`release.unpublish`、DELETE→文件消失+404+日志→latest 回退；`TestReleaseLatestVersionOrderingAndChannel`：1.9.0/1.10.0/1.2.0 已发布 + 2.0.0 草稿 + 9.9.9 beta → latest=1.10.0，windows/android 隔离，apk Content-Type；`TestReleaseUploadOrderSanitizeConflictAndLimits`：file 在字段前乱序、文件名清洗、409 重名、413 超限无残留、恰好上限成功、.tmp 清理、重启持久化；`TestReleaseDownloadSecurity`：未发布/不存在/多段/坏扩展名 404、POST 405、8 种路径穿越不泄露；`TestReleasesListOrdering`）；**子路径兼容**（`TestPrefixPath`、`TestRewriteHTMLAttrs`、`TestRewriteCSSBody`、`TestRewriteJSStringLiterals`、`TestInjectSubpathShim`、`TestRewriteKindAndDecodeContentEncoding`、`TestModifyProxyResponse`、`TestProxySubpathRewrite`、`TestProxySubpathRewriteWithBasePath`，以及 `TestProxyWebSocketUpgrade` 改为 `/alice/ws/ws` → 上游收到 `/ws`；**chunked（无 Content-Length）**：小 HTML/CSS 改写并设新 Content-Length/清 Transfer-Encoding，>2MB chunked 拼回原样透传不崩溃；`Content-Type` 前缀/包含匹配覆盖 `text/html;charset=UTF-8`、`application/xhtml+xml`、`text/x-javascript`、`text/ecmascript` 等；**自助修改密码**（`TestChangePassword`：未登录/坏 token 401、GET 405、坏 JSON/缺字段 400、原密码错误 400「原密码不正确」且不改密码、新密码太短/太长/与原密码相同 400、成功后当前会话保留 + 其他会话失效 + 旧密码不能登录 + 新密码可登录、`/auth/me` user 字段齐全、连续改密只保留当时的当前会话、重启持久化、被禁用用户 401）；管理员保活画面 WS 代理（401/403/404/409/426/405/502、`?token=` 升级 101、子协议透传、URL 末尾 `?` 容错、文本/二进制帧双向透传、审计、子协议 token 鉴权、keeper 断开后查看连接关闭）；此前各项（端口池、在线状态缓存、保活代理、反代 tunnelPort、超管 API、静态路由等）回归通过。Node 侧 `subpath_shim_smoke.js`：24 项全 PASS（shim 的 fetch/XHR/WebSocket/EventSource/sendBeacon/history 前缀化规则、跨域/协议相对/已带前缀不动、幂等）。

Node 端：`node --check server.js`、`node --check guac_keeper.js` 通过；`NODE_PATH=/path/to/node_modules node test_keepalive_multi.js`：**64 PASS / 0 FAIL**（画面桥 22 项：viewer 端口上报与信令 view 接口、viewer 子协议、初始回放顺序与 audio 流不下发、key/size 输入转发、`disconnect` 过滤、内部 ping 只回显、实时广播/第二查看者回放/多查看者、查看者断开不影响保活、回放上限裁剪与 size 补发、停止后查看连接关闭与端口文件清理）；`NODE_PATH=/path/to/node_modules node test_ws_heartbeat.js`：**30 PASS / 0 FAIL**（连接建立立即 ping、自动 pong 保持、不回 pong 超时 terminate + `online:false` 推送 + conns 清理、业务 ping 消息兜底保活、未 hello 空连接清理、replaced 逻辑不变）。

端到端 `selftest.ps1`：**71 PASS / 0 FAIL**（运行 1 根路径全链路；运行 1b 同数据目录重启 + `YANYU_ADMIN_USERS=boss` 超管 API；运行 2 `/yanyu` 前缀 + 用户/超管后台目录缺失）。

## 构建

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -Version 1.0.0
```

输出 `dist\yanyud.exe` 与 `dist\yanyud-linux-amd64`（`CGO_ENABLED=0`，纯 Go）。本次（多用户 + 超管版）上次构建：

- `dist\yanyud-linux-amd64`：**9,101,496 字节**，ELF x86-64，`go1.24.4`，`GOOS=linux GOARCH=amd64 CGO_ENABLED=0`，SHA256 `1183B55D19C7C5FD3936116952EE268E52FB9135FB3C54677E5C2447B6FE6EBA`
- `dist\yanyud.exe`：**9,396,736 字节**，SHA256 `2252E7587E6822DC31C0E17368A4D0C561681F481572BF862DFB0384ECD7509B`

重新构建后以 `Get-FileHash` 输出为准。

## 变更记录

- 2026-12-28 v1.0.0：CONTRACT §2 全量 API、多租户后台/反代、PBKDF2、JSON 存储、测试、DEPLOY。
- 2026-12-28 `YANYU_BASE_PATH` 可配置；最终定稿 base path 默认 `""`（xk 根路径）；`index.html` 总是注入 `window.YANYU_BASE_PATH`。
- 2026-12-28 **多用户隔离**：设备 `rdpPort`（15000–15999）与映射 `tunnelPort`（20000–29999）端口池（持久化/回收/迁移）；反代上游改为 `127.0.0.1:<tunnelPort>`；`/api/v1/account/tunnel`；信令在线状态推送内部接口（回环 + token）与 `online/lastSeen` 联动；`/api/v1/devices/{id}/keepalive` 代理；xk-signal 保活改为按 owner 的 Map 多实例（独立 `rdpPort`/进程/日志，`status?owner=`、`stop {owner}`、无 owner 兼容、`GET /signal/internal/keepalive`）。
- 2026-12-28 **超管后台**：用户 `role/disabled/lastLoginAt`、`YANYU_ADMIN_USERS` 引导、保留用户名 `admin`、禁用用户登录 403 与 token 失效；`/api/admin/*`（overview/users/devices/mappings/whitelist/logs/keepalive 与全部写操作 + 操作日志 500 条）；超管静态 `/admin/`（`YANYU_SUPER_ADMIN_DIR`，默认 `/opt/yanyu/superadmin-web`，路由优先级 `/api/admin` → `/admin/` → `/<user>/admin/` → `/<user>/<alias>/`）；`/api/admin/keepalive` 聚合 xk-signal 保活会话并在 `overview.keepalive` 给出运行中实例数。
- 2026-12-28 **绑定前后在线状态时序修复**：未绑定设备的在线推送进入 yanyud 内存缓存（24h TTL，最多 4096 条，不落盘）；绑定/重绑设备时套用缓存的 `online/lastSeen` 并消费条目（设备先 hello 在线、后绑定 → 列表立即 `online:true`）；已绑定设备推送直接更新设备并清残留缓存。xk-signal 推送增加非阻塞退避重试（2s 超时，失败按当时最新状态重推 500ms/1.5s/4s，最多 3 次），失败只写 diag 日志，不影响 ws 连接与 hello/welcome。
- 2026-12-28 **超管实时查看/操作保活画面**：`guac_keeper.js` 改为双向桥（127.0.0.1 随机端口 WS、多查看者、显示指令广播、输入转发过滤、64MB 初始回放缓存与裁剪策略、端口文件上报）；`server.js` 记录/清理 `viewerPort`、新增内部 `GET /signal/internal/keepalive/view?owner=`；yanyud 新增管理端 WebSocket 代理 `GET /api/admin/keepalive/{owner}/view?token=`（401/403/404/409/426/502 拒绝、字节级透传、审计 `keepalive.view`/`keepalive.view_end`、keeper 断开即关闭查看连接）；admin 保活列表条目新增 `viewerPort`。DEPLOY.md 新增 admin-dev 对接说明（第 11 节）。
- 2026-12-28 **xk-signal WebSocket 心跳（半开死连接清理）**：连接建立即 ping，之后每 15s 一个 ws ping（`XK_WS_PING_INTERVAL_MS`）；超过 35s（`XK_WS_PONG_TIMEOUT_MS`，按 tick 对齐约 45s 内）既无 pong 也无任何客户端活动（客户端 ws ping 帧或任意 JSON 消息，如 `{"type":"ping"}`/hello/relay/who）→ `terminate()` → 正常 close 清理（从 conns 移除 + 推 `online:false` 给 yanyud）。hello 前不回 pong 的空连接同样清理且不推 presence；replaced 旧连接不推 offline；SIGTERM 逻辑不变。新增 `test_ws_heartbeat.js`（30 PASS）。
- 2026-12-28 **自助修改密码**：新增 `POST /api/v1/auth/change-password`（Bearer，body `{oldPassword,newPassword}`）与存储层 `Store.ChangePassword`（先落盘会话再落盘用户哈希，失败回滚）：校验原密码（错 → 400「原密码不正确」）、新密码 8–64 位、新旧不同；成功更新 PBKDF2 哈希，**保留当前会话 token、该用户其他会话全部失效**；服务端日志记录结果不记密码。`/api/v1/auth/me` 的 user 已含 id/username/email/role/disabled/createdAt；新增 `change_password_test.go`（`TestChangePassword`，含 3 个子测试）。
- 2026-12-28 **映射反代子路径兼容**：新增 `subpath.go`（HTML `src/href/action/poster` 与 CSS `url()`/`@import` 根路径补公开前缀、注入运行时 shim 包装 fetch/XHR/WebSocket/EventSource/sendBeacon/history、`Location` 头补前缀、请求上游 `Accept-Encoding: identity` 并支持 gzip/deflate 解压后改写、只处理 200 且已知 Content-Length ≤2MB 的 html/css/(js)，其余原样流式透传；JS 文件默认不改写，`YANYU_REWRITE_JS=1` 开启保守改写）；新增 `subpath_test.go`、`subpath_shim_smoke.js`；`proxy.go` 接 `ModifyResponse` 与公开前缀参数（`web.go` 传入 `YANYU_BASE_PATH + /user/alias`）；DEPLOY.md 新增 6.1 与第 10 节第 20 条。
- 2026-12-28 **子路径改写修复（chunked 上游）**：不再要求 Content-Length——`Transfer-Encoding: chunked` 的 HTML/CSS/(JS) 也读取到 2MB 上限内后改写（设新 Content-Length、清 Transfer-Encoding）；超过 2MB 用 `io.MultiReader` 把已读字节与上游剩余流拼回原样透传；`Content-Type` 改为前缀/包含匹配（忽略 charset 等参数；含 `javascript`/`ecmascript` 变体）；`Location` 头改写保持；SSE/二进制/声明长度>2MB/206/3xx/4xx/5xx/101 仍原样透传。新增/更新 chunked 单元与集成测试。
- 2026-12-28 **软件更新（安装包发布 + 超管上传 + 公开检查/下载）**：新增 `releases_store.go`（`releases.json`：id/platform/version/channel/notes/filename/size/sha256/published/createdAt/publishedAt）与 `releases_api.go`：超管 `POST /api/admin/releases`（multipart 流式上传，windows 仅 .zip、android 仅 .apk，≤300MB，sha256 边写边算，文件名 ASCII 清洗，重名 409）、`GET /api/admin/releases`、`PATCH /api/admin/releases/{id}`（published/notes）、`DELETE /api/admin/releases/{id}`（删记录+文件），日志 `release.upload/publish/unpublish/update/delete`；公开 `GET /api/v1/update/latest?platform=&version=`（语义化版本比较、只取 published+stable、downloadUrl 为带 basePath 的相对路径；无更新时 hasUpdate:false 其余空）；公开下载 `GET/HEAD /releases/<platform>/<filename>`（仅已发布记录、流式、Range/HEAD、attachment、防穿越、按扩展名 Content-Type）；`ServeHTTP` 增加 `/releases/*` 路由；`api.go` 增加 `/api/v1/update/latest`；`admin_api.go` 增加 `/api/admin/releases` 系列；新增 `releases_test.go`。无新增环境变量（上传上限固定 300MB）。
- 2026-12-28 **latest 的 `downloadUrl` 绝对化**：`GET /api/v1/update/latest` 的 `downloadUrl` 改为按当前请求生成绝对地址 `<scheme>://<host><basePath>/releases/<platform>/<filename>`（scheme：`X-Forwarded-Proto` 首个条目仅接受 http/https → 否则 `r.TLS != nil` → https → 否则 http；host：`X-Forwarded-Host` 首个条目合法则用、非法忽略 → 否则 `Host`；无可用 Host 回落相对路径）；新增 `requestScheme`/`requestHost`/`releaseDownloadAbsURL`；管理端 item 的 `downloadUrl` 仍为相对路径不变；新增 `TestReleaseDownloadURLAbsolute` 并更新既有 latest 断言为绝对 URL。
- 2026-12-28 **强制更新 `mandatory`**：`Release` 增加 `mandatory:bool`（`releases.json`，缺省 false，老数据缺字段加载为 false）；上传 multipart 增加可选字段 `mandatory`（true/false/1/0/yes/no/on/off，默认 false，非法 400）；`PATCH /api/admin/releases/{id}` 支持 `{mandatory?:bool}`（可与 published/notes 组合；只改 notes/mandatory 时 action=`release.update`，detail 追加 `mandatory=<bool>`）；item（上传/列表/PATCH）均含 `mandatory`；`GET /api/v1/update/latest` 响应新增 `mandatory`（`hasUpdate:true` 取最新已发布 stable 版本的 mandatory；`hasUpdate:false` 固定 `false`）；`Store.UpdateRelease` 增加 mandatory 参数；新增 `TestReleaseMandatory`（含旧数据迁移）。
- 管理后台静态文件从磁盘目录读取（不再 `go:embed`）。
