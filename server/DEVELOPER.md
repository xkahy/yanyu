# 妍宇远程 · 服务端说明（DEVELOPER）

> **基于 WebRTC 深度定制**：视频入口（自研采集 + 硬件 H.264/MF MFT 编码，经 RTCEncodedVideoFrameInjector 注入）、控制面（自建信令与配对、DataChannel 应用协议）、网络面（自建 STUN/TURN、反向隧道与反代）、画质控制（档位/自适应/保活/PLI→IDR）、系统能力（Windows 服务与安全桌面、SendInput 注入、RDP 保活）均为深度定制，WebRTC 作为标准传输底座。

本文说明服务端每个组件做什么、对外接口、端口关系、配置与部署步骤。客户端（Windows / Android）见 [`../windows/README.md`](../windows/README.md)、[`../android/local_project/README.md`](../android/local_project/README.md)。本目录只含服务端源码（无编译产物、无真实凭据），文中域名/IP/账号/令牌均为占位符，清单见第 8 节。

## 1. 组件一览

- **yanyud（`backend/`，Go）**：主后端，单进程 + JSON 文件存储。负责账号注册/登录与会话、设备绑定、IP 白名单、端口映射（HTTP/WebSocket 反向代理）、保活代理、超管 API、安装包发布与更新检查，并托管 `admin-web`/`superadmin-web` 静态页。默认只监听 `127.0.0.1:18090`，由 Caddy 对外。
- **xk-signal（`signal/`，Node.js）**：信令中继与设备在线状态服务。WebSocket `/signal/ws` 按 `id/secret` 登记设备，在设备间原样转发消息（不解析 WebRTC 信令内容）；同时承担 RDP 保活进程管理与超管查看画面的内部接口。默认 `127.0.0.1:28100`，依赖 `ws`。
- **admin-web（`admin-web/`）**：用户后台静态页，路径 `/<username>/admin/`，调用 `/api/v1/*`：设备、端口映射、白名单、保活、改密等。
- **superadmin-web（`superadmin-web/`）**：超管后台静态页，路径 `/admin/`，调用 `/api/admin/*`：概览、用户/设备/映射/白名单管理、日志、安装包发布、保活列表与画面查看（`assets/vendor/guacamole-common-js`）。
- **site（`site/`）**：官网静态站，含首页、用户协议 `agreement.html`、下载卡片；由 Caddy 直接提供（`/`、`/agreement.html`、`/assets/*`）。下载卡片读更新接口，接口不可用时用 `assets/js/site.js` 里的 `FALLBACK`。
- **xk-gateway（`gateway/`，Node.js）**：可选的 IP/CIDR 白名单访问网关，只让白名单来源访问映射过来的隧道应用；自带管理登录面板（`admin.html`）。配置由 `XK_CONFIG`（默认 `/etc/xk-gateway/config.json`）指定，见 `gateway/config.example.json`。
- **coturn（`turn/turnserver.conf.example`）**：STUN/TURN 服务器（UDP/TCP 3478，TURN 中继端口 49200–49250，可配置）。客户端 WebRTC 直连失败时经它中继。
- **RDP 保活（guacd / xfreerdp）**：控制端调用 `/api/v1/devices/{id}/keepalive` 后，xk-signal 在 VPS 上启动 `guacd` + `guac_keeper.js`（默认，`XK_KEEPALIVE_MODE=guacd`）或 `xfreerdp`（`XK_KEEPALIVE_MODE=xfreerdp`，需要 `xvfb-run`），经设备 SSH 反向隧道连到被控机 3389，保持/恢复锁屏时的桌面会话。guacd 模式下超管可在后台实时查看/操作该 RDP 会话。
- **反向隧道与端口映射**：设备用 `ssh -N -R <rdpPort>:127.0.0.1:3389` 把 RDP 端口映射到 VPS 回环（`rdpPort` 池 15000–15999，由 yanyud 分配）；用户的应用/网页用 `ssh -N -R <tunnelPort>:127.0.0.1:<port>` 映射（`tunnelPort` 池 20000–29999），yanyud 把 `/<username>/<alias>/` 反代到 `127.0.0.1:<tunnelPort>`。
- **文件共享（不经服务端）**：文件互传/共享文件夹走客户端之间的 **WebRTC DataChannel**（桌面 `FileShareHost/Controller`、Android `file_share.dart`），文件内容不落服务端、也不经 yanyud/xk-signal 的 HTTP；服务端只为 DataChannel 提供信令转发。仅当 ICE 选择 TURN 时，加密流量由 coturn 中转。

## 2. 端口与反向代理

| 监听 | 组件 | 说明 |
|---|---|---|
| `443/tcp` | Caddy | TLS 入口（`remote.example.com`） |
| `127.0.0.1:18090` | yanyud | 主后端（Caddy 反代） |
| `127.0.0.1:28100` | xk-signal | 信令 `/signal/ws`、内部接口（Caddy 反代 `/signal/*`） |
| `0.0.0.0:3478` udp/tcp | coturn | STUN / TURN |
| `49200–49250/udp` | coturn | TURN 中继端口（`min-port`/`max-port`） |
| `127.0.0.1:4822` | guacd | guacd 模式保活连接（默认端口） |
| `127.0.0.1:15000–15999` | sshd（`ssh -R`） | `rdpPort` 反向隧道（设备 3389） |
| `127.0.0.1:20000–29999` | sshd（`ssh -R`） | `tunnelPort` 映射隧道 |
| `127.0.0.1:<adminPort>`、`routes[].port` | xk-gateway | 网关管理面板 / 受保护应用（端口在 config.json 配） |
| `8443/9443/tcp` | nginx | 服务器上另装的面板 nginx，不参与本服务端链路，可不部署 |
| `22/tcp` | sshd | SSH 反向隧道 |

Caddy 路由（域名 `remote.example.com`）：

- `/`、`/agreement.html`、`/assets/*` → 静态站点 `/opt/yanyu/site`
- `/signal/download/*` → 静态文件 `/var/lib/xk-signal/downloads`（安装包直链，GET/HEAD）
- `/signal/*` → `127.0.0.1:28100`（xk-signal）
- 其余（`/api/*`、`/admin*`、`/<username>/admin/`、`/<username>/<alias>/`、`/releases/*`）→ `127.0.0.1:18090`（yanyud）

yanyud 内部路由顺序：`/api/*` → `/admin`（301）→ `/admin/*` 超管静态 → `/<username>/admin/` 用户静态 → `/<username>/<alias>/` 反向代理（先查 IP 白名单，再查映射）→ 404。

## 3. 账号、设备、鉴权（要点）

- **用户**：`register`/`login` → Bearer token（随机 64 位 hex，30 天有效，服务端只存哈希）。登出吊销当前会话；禁用/重置密码/删除用户会清空该用户全部会话；改密保留当前会话。
- **设备与配对**：被控端本机生成设备号 `id`（6–12 位数字）和随机 `secret`（hex）；控制端还使用 6 位「配对码」，由客户端在连接消息里校验，**服务端不参与**。`POST /api/v1/devices` 用账号 Bearer 把 `deviceId`/`deviceSecret`/`name` 绑定到账号并获得 `rdpPort`。
- **信令上线**：设备连 `/signal/ws` 发 `hello {id, secret, name}`；同一 id 后续 secret 不一致会被拒绝（`id_taken`），同 id 的新连接会顶掉旧连接（`replaced`）。
- **内部 token**：`YANYU_INTERNAL_TOKEN`（或 `XK_INTERNAL_TOKEN`，或 `YANYU_INTERNAL_TOKEN_FILE`/`XK_INTERNAL_TOKEN_FILE` 指向的文件）在 yanyud 与 xk-signal 两端必须相同；内部请求用 `X-Yanyu-Internal` 头，且只接受回环来源。
- **管理员与超管**：`YANYU_ADMIN_USERS`（逗号分隔）在启动时把已存在的用户提升为 `role=admin`；超管接口要求 `Bearer` 且 `role=admin`。管理操作记入 `admin_logs.json`（保留 500 条）。
- **在线状态**：xk-signal 在 `hello`/断开时通知 yanyud 设备上下线；被顶掉的旧连接不推离线；未绑定设备的上下线会暂存（24h 内存缓存），绑定后套用。
- **保活**：`/api/v1/devices/{id}/keepalive` 由账号发起，owner 为设备 id；每会话 TTL 6 小时，owner 离线 15 秒后自动结束；同一设备 5 分钟内最多 6 次 start。
- **发布与更新**：安装包在 `<YANYU_DATA>/releases/<platform>/`，元数据在 `releases.json`；只有 `published=true` 且 `channel=stable` 的最大版本参与 `update/latest`；下载只服务已发布记录。

## 4. 接口一览

### 4.1 用户端 REST（`/api/v1`，除非注明否则需要 `Authorization: Bearer <token>`）

| 方法 | 路径 | 说明 | 鉴权 |
|---|---|---|---|
| GET | `/api/v1/health` | 健康检查 `{ok:true,version}` | 无 |
| POST | `/api/v1/auth/register` | 注册 `{username,email,password}`（用户名/邮箱/密码校验） | 无 |
| POST | `/api/v1/auth/login` | 登录 `{username,password}` → token | 无 |
| POST | `/api/v1/auth/logout` | 登出当前会话 | Bearer |
| GET | `/api/v1/auth/me` | 当前用户信息（含 `role`/`disabled`） | Bearer |
| POST | `/api/v1/auth/change-password` | 改密 `{oldPassword,newPassword}`，保留当前会话 | Bearer |
| GET | `/api/v1/account/tunnel` | 端口范围、设备/映射汇总与 `ssh -R` 示例 | Bearer |
| GET/POST | `/api/v1/devices` | 列出 / 绑定设备（`deviceId,deviceSecret,name`） | Bearer |
| DELETE | `/api/v1/devices/{id}` | 解绑设备（释放 `rdpPort`） | Bearer |
| POST/GET/DELETE | `/api/v1/devices/{id}/keepalive` | 启动/查询/停止 RDP 保活（POST `{user,password,width?,height?}`） | Bearer |
| GET/POST | `/api/v1/whitelist` | 列出 / 新增映射访问白名单（IP/CIDR） | Bearer |
| DELETE | `/api/v1/whitelist/{id}` | 删除白名单条目 | Bearer |
| GET/POST | `/api/v1/mappings` | 列出 / 新增端口映射（`alias,targetPort,protocol` 等） | Bearer |
| PATCH/DELETE | `/api/v1/mappings/{id}` | 修改（`enabled?/note?`）/ 删除映射 | Bearer |

### 4.2 公开接口（无需登录）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/update/latest?platform=windows\|android&version=<当前版本>` | 返回 `{hasUpdate,version,notes,downloadUrl,sha256,size,publishedAt,mandatory}`；无更新时 `hasUpdate:false` 且其余字段为空/0 |
| GET/HEAD | `/releases/<platform>/<filename>` | 下载已发布安装包（windows 为 `.zip`、android 为 `.apk`） |
| GET/HEAD | `/signal/download/<filename>` | Caddy 直接提供的安装包直链（与上面同一个目录） |

### 4.3 内部接口（仅回环 + `X-Yanyu-Internal: <内部 token>`）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/internal/signal/device` | xk-signal 推送设备上下线 `{deviceId,online,at?}` |
| GET | `/signal/internal/keepalive` | 保活会话快照列表 |
| GET | `/signal/internal/keepalive/view?owner=<id>` | 指定保活会话的查看信息（状态、rdpPort、wsPort） |

### 4.4 超管接口（Bearer 且 `role=admin`）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/admin/overview` | 概览（用户/设备/映射/在线/保活计数等） |
| GET | `/api/admin/users?query=&page=&size=` | 用户列表 |
| POST | `/api/admin/users/{id}/disable\|enable\|reset-password` | 禁用 / 启用 / 重置密码 |
| DELETE | `/api/admin/users/{id}` | 删除用户（级联清理） |
| GET/DELETE | `/api/admin/devices`、`/api/admin/devices/{id}` | 全部设备 / 删除设备 |
| GET/DELETE | `/api/admin/mappings`、`/api/admin/mappings/{id}` | 全部映射 / 删除映射 |
| GET/DELETE | `/api/admin/whitelist`、`/api/admin/whitelist/{id}` | 全部白名单 / 删除 |
| GET | `/api/admin/logs?limit=` | 管理日志（新的在前，最多 500 条） |
| GET | `/api/admin/keepalive` | 保活列表（含 `viewerPort`） |
| POST | `/api/admin/keepalive/{owner}/stop` | 停止指定保活会话 |
| GET（WebSocket） | `/api/admin/keepalive/{owner}/view?token=<admin token>` | 实时查看/操作保活 RDP 画面（子协议 `guacamole`，仅 guacd 模式） |
| GET/POST | `/api/admin/releases` | 发布列表 / 上传安装包（multipart：`platform,version,notes,published?,mandatory?,channel?,file`；windows 只能 `.zip`、android 只能 `.apk`，≤300MB） |
| PATCH/DELETE | `/api/admin/releases/{id}` | 修改 `{published?,notes?,mandatory?}` / 删除记录与文件 |

### 4.5 页面与下载路由

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/admin/` | 超管后台（`superadmin-web`） |
| GET | `/<username>/admin/` | 用户后台（`admin-web`） |
| GET | `/<username>/<alias>/...` | 反向代理到 `127.0.0.1:<tunnelPort>`（HTTP + WebSocket；先查白名单） |
| GET | `/`、`/agreement.html`、`/assets/*` | 官网静态资源（Caddy） |

### 4.6 信令 WebSocket（`GET /signal/ws`，JSON 文本）

| 方向 | 消息 | 说明 |
|---|---|---|
| C→S | `{"type":"hello","id":"123456","secret":"<32-128 位 hex>","name":"..."}` | 设备上线；`id` 6–12 位数字；同 id 必须同 secret |
| S→C | `{"type":"welcome","id":"123456"}` | hello 成功 |
| C→S | `{"type":"relay","to":"<设备号>","data":{...}}` | 把 `data` 原样转发给在线设备 `to`（大小上限约 256KB） |
| S→C | `{"type":"relay","from":"<设备号>","data":{...}}` | 收到其他设备的消息 |
| C→S | `{"type":"who","id":"<设备号>"}` | 查询设备是否在线 |
| S→C | `{"type":"who","id":"...","online":true}` | 查询结果 |
| C→S | `{"type":"ping"}` | 应用层心跳 |
| S→C | `{"type":"pong"}` | 心跳应答 |
| S→C | `{"type":"error","code":"..."}` | 错误：`bad_json` / `bad_id` / `bad_secret` / `id_taken` / `replaced` / `not_registered` / `rate_limited` / `too_large` / `unknown_type` |
| S→C | `{"type":"relay_error","to":"...","code":"offline"}` | 目标不在线 |

- **WebRTC 信令**（offer/answer/candidate）、连接控制（`connect` 等）和自研 UDP 协商（`uv_hello`/`uv_ok`/`uv_set`/`uv_bye`）都放在 `relay.data` 里，由客户端双方约定，服务端不解析。
- **心跳**：服务端每 15s 发 WebSocket ping，35s 内既无 pong 也无任何客户端消息则断开（`XK_WS_PING_INTERVAL_MS` / `XK_WS_PONG_TIMEOUT_MS` 可调）。消息限速：每个连接每 10 秒最多 600 条。
- 保活 HTTP（`/signal/keepalive/start|status|stop`）保留旧客户端兼容接口；新客户端走 yanyud 的 `/api/v1/devices/{id}/keepalive`（由 yanyud 代填 owner/rdpPort）。

## 5. 转发说明

- **反向 SSH 隧道**：`sshd` 在 VPS 回环监听从 `ssh -R` 申请的端口；yanyud 只做端口分配与记录（`rdpPort` 15000–15999、`tunnelPort` 20000–29999，全局唯一、删除回收）。
- **yanyud 反向代理**：`/<username>/<alias>/...` → `http://127.0.0.1:<tunnelPort>`；剥离前缀，支持 HTTP 与 WebSocket（长连接、SSE 不缓冲），并做子路径兼容（HTML/CSS 的根路径补前缀、注入 shim 等，详见 `backend/README.md`）。
- **xk-gateway**：独立进程，`XK_CONFIG` 指向的配置文件里定义管理端口与 `routes`/`tcpRoutes`（每个路由 `port` 监听在 `listenHost`，转发到 `upstream`）；对来访 IP 做白名单/CIDR 校验（取 `X-Real-IP`/`X-Forwarded-For`，由前级 Caddy 写入）；带独立管理登录（`/api/login` 等）与日志。
- **Caddy**：TLS 终止与路由（见第 2 节）；`/signal/download/*` 与站点静态文件由 Caddy 的 `file_server` 直接提供。

## 6. 配置 / 环境变量

### yanyud（`YANYU_*`）

| 变量 | 默认 | 说明 |
|---|---|---|
| `YANYU_LISTEN` | `127.0.0.1:18090` | 监听地址 |
| `YANYU_DATA` | `./data` | 数据目录（JSON 文件、`releases/`） |
| `YANYU_ADMIN_DIR` | 自动探测 | 用户后台静态目录 |
| `YANYU_SUPER_ADMIN_DIR` | 自动探测 | 超管后台静态目录 |
| `YANYU_BASE_PATH` | 空（根路径） | 路径前缀，如 `/yanyu` |
| `YANYU_REWRITE_JS` | 关 | 子路径兼容时改写 JS 字符串字面量（`1`/`true` 开） |
| `YANYU_INTERNAL_TOKEN` | 内置默认（告警） | 内部令牌；`XK_INTERNAL_TOKEN`、`*_FILE` 为别名/文件形式；生产必须设置随机值 |
| `YANYU_SIGNAL_URL` | `http://127.0.0.1:28100` | xk-signal 地址 |
| `YANYU_ADMIN_USERS` | 空 | 逗号分隔的用户名，启动时提升为管理员 |

### xk-signal（`XK_*`）

| 变量 | 默认 | 说明 |
|---|---|---|
| `XK_SIGNAL_HOST` / `XK_SIGNAL_PORT` | `127.0.0.1` / `28100` | 监听地址/端口 |
| `XK_SIGNAL_STATE` | 状态目录 | 设备登记、保活日志、viewer 端口文件 |
| `YANYU_INTERNAL_TOKEN`（`XK_INTERNAL_TOKEN`、`*_FILE`） | 内置默认 | 与 yanyud 相同 |
| `YANYU_INTERNAL_URL` | `http://127.0.0.1:18090/api/internal/signal/device` | 推送设备在线状态的地址 |
| `XK_WS_PING_INTERVAL_MS` / `XK_WS_PONG_TIMEOUT_MS` | 15000 / 35000 | WS 心跳 |
| `XK_KEEPALIVE_MODE` | `guacd` | `guacd` 或 `xfreerdp` |
| `XK_GUACD_HOST` / `XK_GUACD_PORT` | `127.0.0.1` / `4822` | guacd 地址 |
| `XK_GUAC_USER`/`XK_GUAC_PASS`/`XK_GUAC_W`/`XK_GUAC_H`/`XK_GUAC_RDP_HOST`/`XK_GUAC_RDP_PORT` | — | 由 xk-signal 在启动保活时注入给 keeper |
| `XK_VIEWER_PORT_FILE` / `XK_VIEWER_OWNER` / `XK_VIEWER_REPLAY_MAX` | — / — / 64MB | 查看画面用的端口文件、owner、回放缓存上限 |

### xk-gateway 与 coturn

- xk-gateway：`XK_CONFIG`（默认 `/etc/xk-gateway/config.json`），字段见 `gateway/config.example.json`；密码用 scrypt 哈希配置（`passwordSalt`/`passwordHash`，可用 `node -e "const c=require('crypto');const s=c.randomBytes(16);console.log(s.toString('hex'),c.scryptSync('你的密码',s,32).toString('hex'))"` 生成）。
- coturn：见 `turn/turnserver.conf.example`。TURN 用户凭据、`realm`、`external-ip` 按实际环境修改；域名需与客户端配置的 `turn:` 地址一致。

## 7. 部署

### 7.1 构建

```bash
cd server/backend && GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go build -o yanyud .   # Go 1.24+，无第三方依赖
cd server/signal && npm install --omit=dev && node --check server.js && node --check guac_keeper.js   # 需要 ws
```

布局示例：`/opt/yanyu/{yanyud,admin-web,superadmin-web,site}`、`/opt/xk-signal/`、`/var/lib/yanyu/`（数据）、`/var/lib/xk-signal/`、`/opt/xk-gateway/`、`/etc/xk-gateway/config.json`。

### 7.2 systemd（示例）

```ini
# /etc/systemd/system/yanyu.service
[Unit]
Description=YanYu Remote backend (yanyud)
After=network-online.target
[Service]
User=yanyu
Group=yanyu
ExecStart=/opt/yanyu/yanyud
Environment=YANYU_LISTEN=127.0.0.1:18090
Environment=YANYU_DATA=/var/lib/yanyu
Environment=YANYU_ADMIN_DIR=/opt/yanyu/admin-web
Environment=YANYU_SUPER_ADMIN_DIR=/opt/yanyu/superadmin-web
Environment=YANYU_SIGNAL_URL=http://127.0.0.1:28100
Environment=YANYU_INTERNAL_TOKEN=REPLACE_WITH_SHARED_RANDOM_TOKEN
Environment=YANYU_ADMIN_USERS=operator
Restart=on-failure
[Install]
WantedBy=multi-user.target

# /etc/systemd/system/xk-signal.service（环境也可写到 xk-signal.service.d/override.conf）
[Unit]
Description=YanYu signaling relay
After=network-online.target
[Service]
WorkingDirectory=/opt/xk-signal
ExecStart=/usr/local/bin/node /opt/xk-signal/server.js
Environment=YANYU_INTERNAL_TOKEN=REPLACE_WITH_SHARED_RANDOM_TOKEN
Environment=YANYU_INTERNAL_URL=http://127.0.0.1:18090/api/internal/signal/device
Restart=always
[Install]
WantedBy=multi-user.target
```

xk-gateway 的服务单元同上（`WorkingDirectory=/opt/xk-gateway`、`ExecStart=/usr/local/bin/node /opt/xk-gateway/server.js`）。启用：`systemctl daemon-reload && systemctl enable --now yanyu xk-signal [xk-gateway] coturn`。

### 7.3 Caddy（`/etc/caddy/Caddyfile` 示例）

```caddyfile
remote.example.com {
	tls /etc/letsencrypt/live/remote.example.com/fullchain.pem /etc/letsencrypt/live/remote.example.com/privkey.pem
	handle_path /signal/download/* { root * /var/lib/xk-signal/downloads
		file_server }
	handle /signal/* {
		reverse_proxy 127.0.0.1:28100 {
			header_up X-Forwarded-For {http.request.remote.host}
			header_up X-Real-IP {http.request.remote.host}
		}
	}
	@site path / /agreement.html /assets/*
	handle @site { root * /opt/yanyu/site
		file_server }
	handle {
		reverse_proxy 127.0.0.1:18090 {
			header_up X-Forwarded-For {http.request.remote.host}
			header_up X-Real-IP {http.request.remote.host}
			flush_interval -1
		}
	}
}
```

（`/signal/download/*` 需要附件头时可在该块里加 `header Content-Disposition "attachment"`。）

### 7.4 coturn / 保活依赖 / 防火墙

```bash
sudo cp server/turn/turnserver.conf.example /etc/turnserver.conf  # 改 realm/user/password/external-ip
sudo systemctl restart coturn
# guacd 模式：guacd（127.0.0.1:4822）；xfreerdp 模式：xfreerdp + xvfb-run
```

放行：`443/tcp`、`3478/udp`、`3478/tcp`、`49200–49250/udp`、`22/tcp`；gateway 的 TCP 路由按需放行。

### 7.5 初始化管理员与发布

```bash
# 1) 注册普通用户 → 在 YANYU_ADMIN_USERS 里写上用户名并重启 yanyu（提升为超管）
curl -s https://remote.example.com/api/v1/auth/register -H 'Content-Type: application/json' \
  -d '{"username":"operator","email":"operator@example.com","password":"<强密码>"}'
TOKEN=$(curl -s https://remote.example.com/api/v1/auth/login -H 'Content-Type: application/json' \
  -d '{"username":"operator","password":"<强密码>"}' | jq -r .token)
# 2) 发布安装包（windows：.zip；android：.apk；published=true 才对外可见）
curl -s -X POST https://remote.example.com/api/admin/releases -H "Authorization: Bearer $TOKEN" \
  -F platform=windows -F version=1.0.0 -F notes='首版' -F published=true -F file=@YanYuRemote-Windows-1.0.0.zip
curl -s "https://remote.example.com/api/v1/update/latest?platform=windows&version=0.0.0"
```

官网 `site/assets/js/site.js` 的 `FALLBACK`（`version`/`size`/`downloadUrl`/`notes`）可同步更新。

### 7.6 反向隧道

```bash
ssh -N -R <rdpPort>:127.0.0.1:3389 <vps-user>@remote.example.com     # 设备 3389 → VPS（<rdpPort> 由 /api/v1/devices 返回）
ssh -N -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@remote.example.com   # 映射（访问 /<username>/<alias>/）
```

## 8. 开源占位符清单

| 内容 | 本包中的占位符 |
|---|---|
| 站点域名 / 公网 IP / 内网 IP | `remote.example.com` / `203.0.113.10` / `10.0.0.2` |
| 管理员账号 | `operator` |
| 管理员密码、SSH 密码、TURN 密码、内部 token | 未随包提供，统一用 `REPLACE_*` / `CHANGE_ME_*` |
| 开发机绝对路径 | 项目相对路径或 `server/...` |
| 未复制的内容 | `.admin_token`、`.deploy_test_token`、`.internal_token`、`yanyud.exe`、`dist/`、各 Web 组件的 `preview/`、`test/`、`backup-*`、`vendor-src/` |

部署前把 `remote.example.com`、`203.0.113.10`、`10.0.0.2`、`operator` 和所有 `REPLACE_*`/`CHANGE_ME_*` 换成自己的值；`YANYU_INTERNAL_TOKEN` 两端一致。
