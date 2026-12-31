# yanyud + xk-signal 部署说明（多用户隔离 / 保活按 owner / 总后台版）

> 本文档只描述部署步骤与示例配置，**不包含任何已执行的部署动作**。代码只在本机 `server/backend`、`server/signal` 编写与构建；VPS 上的部署（上传、systemd、Caddy 重载、重启服务）由 lead 执行。VPS 现状（lead 维护）：yanyud 已部署在 `127.0.0.1:18090`、数据在 `/var/lib/yanyu`、Caddy 根路径（`/signal/*` 仍归 xk-signal）；信令源码在 `/opt/xk-signal`。

## 0. 本次变更总览

| 能力 | 位置 | 说明 |
| --- | --- | --- |
| 设备在线联动 | xk-signal → yanyud | 设备 `hello` 成功推 `online:true`，ws `close`（非替换）推 `online:false` 到 `POST http://127.0.0.1:18090/api/internal/signal/device`，Header `X-Yanyu-Internal: <token>`；yanyud 更新已绑定设备的 `online/lastSeen`；**未绑定设备的推送写入内存缓存（24h TTL），用户随后绑定设备时立即套用缓存的 online/lastSeen**（设备先 hello 在线、后绑定的时序也能立即显示 `online:true`）；`/api/v1/devices` 返回真实值。被替换的旧 ws 的 close 不会误标离线。xk-signal 推送为异步、2s 超时、失败按“当前最新状态”退避重试最多 3 次（500ms/1.5s/4s），任何失败只写 diag 日志，不影响 ws 连接。 |
| 端口池 | yanyud | 设备 `rdpPort`（15000–15999）、映射 `tunnelPort`（20000–29999），全局唯一、持久化、解绑/删除后回收复用；同一设备重复绑定保留原端口；老数据缺端口启动时自动补分配。**映射反代上游改为 `127.0.0.1:<tunnelPort>`**，`targetPort` 仅展示/生成 ssh -R。 |
| 保活多实例 | xk-signal | 全局单例改为 `Map(owner → session)`；`/signal/keepalive/start` 支持可选 `rdpPort`（默认 13489）；每个 owner 一个 guac_keeper/xfreerdp 进程（`XK_GUAC_RDP_PORT` 按次传入）；`status?owner=`、`stop {owner}` 按 owner 操作；无 owner 时保持旧单对象兼容（0/1 个会话），多会话返回 409 `multiple_owners`。 |
| 保活客户端 API | yanyud | `POST/GET/DELETE /api/v1/devices/{id}/keepalive`（Bearer）：校验设备归属 → 以 `owner=deviceId`、`rdpPort=设备.rdpPort` 调 xk-signal。客户端不再直连 `/signal/keepalive/*`（旧端点保留）。 |
| **保活画面实时查看（超管，可操作）** | guac_keeper.js + xk-signal + yanyud | keeper 在 guacd `ready` 后开一个**只绑 127.0.0.1** 的 WebSocket 服务（随机端口，`ws` 依赖，子协议 `guacamole`，多查看者）做双向桥：guacd→查看者广播显示指令（`audio`/`video` 及其 blob/end 不下发）；查看者→guacd 只转发 `key/mouse/size/sync/clipboard/nop/ack`（`disconnect` 等被过滤；common-js 的隧道内部 ping `0.,4.ping,<ts>;` 原样回显给发送者、不发给 guacd）。新查看者先收到**初始回放**（从会话开始记录的全部显示指令，按原顺序、含完整 blob 流；内存上限默认 64MB，可 `XK_VIEWER_REPLAY_MAX` 调小；超限丢弃最旧内容、尽量对齐 `img` 起始并补发最近一次 `size`），回放完成才加入实时集合（同 tick 内，不丢不乱序）。keeper 把端口原子写入 `<XK_SIGNAL_STATE>/keepalive-<owner>.viewer.port`；xk-signal 每 150ms 轮询记录到会话的 `viewerPort`（停止/退出/重启时清理并删除文件）。xk-signal 新增 `GET /signal/internal/keepalive/view?owner=<id>`（回环 + 内部 token）。yanyud 新增 `GET /api/admin/keepalive/{owner}/view?token=<admin token>`（WebSocket 升级代理，字节级透传，审计 `keepalive.view`/`keepalive.view_end`）。**仅 guacd 模式有画面**（xfreerdp 无查看器，返回 409 `viewer_unsupported`）。 |
| 隧道信息 | yanyud | `GET /api/v1/account/tunnel`：端口段、每设备 rdpPort、每映射 tunnelPort、ssh -R 示例。 |
| 超管后台 API | yanyud | `/api/admin/*`（Bearer 且 role=admin）：overview / users / devices / mappings / whitelist / logs / **keepalive（聚合 xk-signal 内部接口）** / keepalive 停止。 |
| 超管后台静态 | yanyud | `/admin` → 301 `/admin/`；`/admin/...` 从 `YANYU_SUPER_ADMIN_DIR`（默认 `/opt/yanyu/superadmin-web`）提供，`index.html` 注入 `window.YANYU_BASE_PATH`。路由优先级：`/api/admin/...` → `/admin/...` → `/<username>/admin/...` → `/<username>/<alias>/...`。 |
| 用户模型 | yanyud | `role`（user/admin，默认 user）、`disabled`、`lastLoginAt`；`YANYU_ADMIN_USERS` 启动时提升已存在的用户名为 admin；禁用用户登录 403、已有 token 失效；保留用户名 `admin` 不可注册。 |
| **软件更新（安装包发布/检查/下载）** | yanyud | 超管 API：`GET/POST /api/admin/releases`、`PATCH/DELETE /api/admin/releases/{id}`（multipart 上传，windows 仅 `.zip`、android 仅 `.apk`，上限 **300MB**）；客户端公开 API：`GET /api/v1/update/latest?platform=&version=`（语义化版本比较，只取 published+stable；响应含 `mandatory` 强制更新标记）；下载：`GET /releases/<platform>/<filename>`（无认证、流式、仅已发布记录、防穿越）。存储：`<YANYU_DATA>/releases/<platform>/<filename>` + `<YANYU_DATA>/releases.json`；**无新增环境变量**。日志 action：`release.upload` `release.publish` `release.unpublish` `release.update` `release.delete`。 |

**当前对外地址（不变）**：`https://remote.example.com` 根路径。API `/api/v1/...`、`/api/admin/...`，用户后台 `/<username>/admin/`，超管后台 `/admin/`，映射 `/<username>/<alias>/`，信令 `/signal/*`。

## 1. 环境变量

### yanyud

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `YANYU_LISTEN` | `127.0.0.1:18090` | 监听地址（生产保持回环）。 |
| `YANYU_DATA` | `./data` | 数据目录；生产 `/var/lib/yanyu`。文件：users/sessions/devices/whitelists/mappings/admin_logs/releases.json；安装包目录 `releases/<platform>/<filename>`（+ `.tmp-*` 临时文件）。 |
| `YANYU_ADMIN_DIR` | 自动探测 | 用户白名单后台静态目录（`admin-web`）；生产 `/opt/yanyu/admin-web`。 |
| `YANYU_SUPER_ADMIN_DIR` | 自动探测 | 超管后台静态目录（`superadmin-web`）；生产 `/opt/yanyu/superadmin-web`。自动探测顺序：环境变量 → 可执行文件 `../`、`../../` → 工作目录 `./`、`../` → `/opt/yanyu/superadmin-web`。 |
| `YANYU_BASE_PATH` | 空（根路径） | 可选路径前缀（如 `/yanyu`）；空或 `/` 表示根路径。 |
| `YANYU_INTERNAL_TOKEN` | 见下 | 内部接口令牌（`X-Yanyu-Internal`）。解析顺序（与 xk-signal 相同）：`YANYU_INTERNAL_TOKEN` → `XK_INTERNAL_TOKEN` → 环境变量 `YANYU_INTERNAL_TOKEN_FILE` / `XK_INTERNAL_TOKEN_FILE` 指向的文件内容 → 内置默认 `yanyu-internal-default-token`（仅联调，启动会打警告）。**生产必须在两端配置同一个随机值。** |
| `YANYU_SIGNAL_URL` | `http://127.0.0.1:28100` | xk-signal 基址（yanyud 调 keepalive start/stop/status 与内部保活列表用）。 |
| `YANYU_ADMIN_USERS` | 空 | 逗号分隔用户名（大小写不敏感）；**启动时**把这些已存在的用户提升为 `admin`（用户不存在则忽略，不创建；已是 admin 不重复提升；不传时不会降级已提升的 admin）。生产示例：`operator`。 |
| `YANYU_REWRITE_JS` | 空（关闭） | 子路径兼容：是否对映射反代返回的 `application/javascript` 响应做保守字符串字面量改写（默认只注入运行时 shim、不改 JS 文件）。设为 `1`/`true`/`yes`/`on` 开启；开启后可覆盖不经 fetch/XHR/WebSocket 等 API 的硬编码根路径，但可能误伤非 URL 的路径字符串，按需启用。详见 6.1。 |

### xk-signal（新增）

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `YANYU_INTERNAL_TOKEN`（或 `XK_INTERNAL_TOKEN` / `*_FILE`） | 同上内置默认 | 与 yanyud 相同的内部令牌；用于推送设备状态（请求头）与校验 `GET /signal/internal/keepalive`。启动日志会打印 `internal-token: 来源`，若显示 `DEFAULT(请配置…)` 说明未配置。 |
| `YANYU_INTERNAL_URL` | `http://127.0.0.1:18090/api/internal/signal/device` | 设备状态推送地址（本机回环直连 yanyud；若 yanyud 设了 `YANYU_BASE_PATH`，这里要带前缀）。 |
| `XK_KEEPALIVE_MODE` | `guacd` | 原样保留：`guacd` 或 `xfreerdp`；两种模式都会用本次会话的 `rdpPort`（guacd：`XK_GUAC_RDP_PORT`；xfreerdp：`/v:127.0.0.1:<rdpPort>`）。 |
| `XK_GUACD_HOST` / `XK_GUACD_PORT` | `127.0.0.1:4822` | 原样保留。 |
| `XK_VIEWER_REPLAY_MAX` | `67108864`（64MB） | 画面桥的初始回放缓存字节上限；超过后丢弃最旧内容（尽量对齐到 `img` 起始、必要时补发最近一次 `size`）。正常不用改，仅调试/测试可调小。 |
| `XK_VIEWER_PORT_FILE` / `XK_VIEWER_OWNER` | 由 xk-signal 注入 | 内部使用：xk-signal 每次 start 时设置 `XK_VIEWER_PORT_FILE=<XK_SIGNAL_STATE>/keepalive-<owner>.viewer.port`，keeper 在 guacd 就绪后把只绑 127.0.0.1 的 viewer WebSocket 随机端口原子写入该文件（退出时删除）；xk-signal 每 150ms 轮询读取（最多 60s）得到 `viewerPort`，停止/退出/重启时清理并删除文件。 |
| `XK_WS_PING_INTERVAL_MS` | `15000` | **ws 心跳**：每 15s 给每个已连接 ws（含未 hello 的）发一个 WebSocket ping 帧；连接建立时还会立即发一次 ping。 |
| `XK_WS_PONG_TIMEOUT_MS` | `35000` | **ws 心跳超时**：超过该时间既没收到 pong 帧、也没有任何客户端活动（客户端 ws ping 帧或任意 JSON 消息：hello/relay/who/`{"type":"ping"}`）→ 判定半开死连接，`terminate()` 并像正常 close 一样清理（从 conns 移除、推 `online:false` 给 yanyud）。按 15s tick 对齐，实际在最后一次活动后约 45s 内被清理。 |
| `XK_SIGNAL_PORT` / `XK_SIGNAL_HOST` / `XK_SIGNAL_STATE` | `28100` / `127.0.0.1` / `/var/lib/xk-signal` | 原样保留。 |

> **内部 token 约定（两端一致、务必写进两个 systemd 单元）**：建议 `YANYU_INTERNAL_TOKEN=$(openssl rand -hex 32)` 生成同一个值，同时写进 `yanyu.service` 与 xk-signal 的单元（或 drop-in）。不设置时两端都退回内置默认值并告警。
>
> 内部接口自身还有来源校验：只接受本机回环来源（非回环 403），令牌错误/缺失 401（常量时间比较）。

## 2. 目录与权限（VPS）

```
/opt/yanyu/
├── yanyud                     # Linux amd64 二进制（root:root 0755）
├── admin-web/                 # 用户白名单后台静态：index.html + assets/...
├── superadmin-web/            # 超级管理员后台静态：index.html + assets/...（新增）
└── DEPLOY.md                  # 可选
/var/lib/yanyu/                # 数据目录（yanyu:yanyu 0700）
├── users.json  sessions.json  devices.json  whitelists.json  mappings.json  admin_logs.json  releases.json
└── releases/                  # 安装包文件（yanyud 启动时自动创建）：
    ├── windows/<ASCII 安全文件名>.zip
    ├── android/<ASCII 安全文件名>.apk
    └── .tmp/                  # 上传中的临时文件（成功后改名移走，失败清理）
/opt/xk-signal/
├── server.js                  # 本次更新（原文件已被替换，保留备份）
├── guac_keeper.js             # 本次源码核对：已支持 XK_GUAC_RDP_PORT，无需改动（可原样保留）
└── node_modules/              # 原有 ws 等依赖保持不变
```

创建 superadmin 目录示例（lead 执行）：

```bash
sudo mkdir -p /opt/yanyu/superadmin-web
sudo cp -r /tmp/superadmin-web/. /opt/yanyu/superadmin-web/
sudo chown -R root:root /opt/yanyu/superadmin-web
```

## 3. systemd

### 3.1 `yanyu.service`（完整示例）

```ini
[Unit]
Description=YanYu Remote backend (yanyud)
Documentation=file:///opt/yanyu/DEPLOY.md
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=yanyu
Group=yanyu
WorkingDirectory=/opt/yanyu
Environment=YANYU_LISTEN=127.0.0.1:18090
Environment=YANYU_DATA=/var/lib/yanyu
Environment=YANYU_ADMIN_DIR=/opt/yanyu/admin-web
Environment=YANYU_SUPER_ADMIN_DIR=/opt/yanyu/superadmin-web
Environment=YANYU_SIGNAL_URL=http://127.0.0.1:28100
# 内部接口令牌：与 xk-signal 的 YANYU_INTERNAL_TOKEN 必须是同一个值（示例请替换为随机值）
Environment=YANYU_INTERNAL_TOKEN=REPLACE_WITH_SAME_RANDOM_TOKEN
# 启动时把已存在的 operator 提升为超级管理员（可按需逗号分隔多个）
Environment=YANYU_ADMIN_USERS=operator
# 根路径部署：不设 YANYU_BASE_PATH
ExecStart=/opt/yanyu/yanyud
Restart=on-failure
RestartSec=3
TimeoutStopSec=15
KillSignal=SIGTERM
LimitNOFILE=65536

NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true
ReadWritePaths=/var/lib/yanyu
ProtectKernelTunables=true
ProtectControlGroups=true
RestrictSUIDSGID=true

[Install]
WantedBy=multi-user.target
```

### 3.2 xk-signal：最小改动方式（systemd drop-in，不重写原单元）

单元名以 VPS 实际为准（`systemctl list-units | grep -i signal`，例如 `xk-signal.service`）：

```bash
sudo systemctl edit xk-signal
# 在打开的 override.conf 中写入：
# [Service]
# Environment=YANYU_INTERNAL_TOKEN=REPLACE_WITH_SAME_RANDOM_TOKEN
# Environment=YANYU_INTERNAL_URL=http://127.0.0.1:18090/api/internal/signal/device
sudo systemctl daemon-reload
```

（如果原单元已有 `EnvironmentFile`，也可以把这两个变量加到该文件里。）

推送逻辑说明：`hello` 成功后推送 `{deviceId, online:true, at:毫秒时间戳}`；ws `close` 且该 ws 仍是当前连接时推送 `online:false`；**被新连接替换的旧 ws 在 hello 时已被清空 `deviceId`，其 close 不推送**；SIGTERM 时对所有在线设备尽力推 offline 并停掉全部保活子进程（等待约 300ms 再退出）。yanyud 暂时不可达时推送失败只写 `/var/lib/xk-signal/diag.log`，等下一次 hello/close 再同步。

## 4. Caddy（无需改动）

```caddyfile
remote.example.com {
	handle /signal/* {
		reverse_proxy 127.0.0.1:28100
	}
	handle {
		reverse_proxy 127.0.0.1:18090 {
			header_up X-Forwarded-For {remote_host}   # 推荐（Caddy 直接面对客户端时）
		}
	}
}
```

- `/signal/*` 直接转给 xk-signal，不经过 yanyud；`/signal/internal/keepalive` 虽经 Caddy 暴露到 `/signal/*`，但 xk-signal 只接受**回环来源 + 内部 token**（公网经 Caddy 过来对端仍是 127.0.0.1，但无正确 token 一律 401；Caddy 不会透传客户端自带的 `X-Yanyu-Internal` 吗？会透传——**因此内部 token 必须设置为强随机值**，不要使用默认值）。
- **`/signal/download/*` 静态下载（2026-12-30 新增 Caddy 路由）**：Caddy 在 `handle /signal/*` 之前用 `handle_path /signal/download/*` 直接 `file_server` 提供 `/var/lib/xk-signal/downloads` 下的安装包（GET + HEAD 均可用；`Content-Disposition: attachment; filename=...`、`Cache-Control: no-store`、`X-Content-Type-Options: nosniff`；`/signal/download/` 目录列表与 `..` 穿越均 404）。原因：xk-signal 自己的 `/signal/download/<name>` 处理器原先只接受 GET，`curl -I`（HEAD）会 404；现已同时在 `signal/server.js` 补上 HEAD 支持（下次 xk-signal 重启后原生生效；当前线上由 Caddy 路由提供，无需重启信令）。
- `/admin/*`、`/api/admin/*`、`/api/v1/*`、`/<username>/admin/*`、`/<username>/<alias>/*` 全部走 yanyud（根路径 `handle`）。

## 5. 端口池与 `ssh -R` 用法（给用户/客户端）

| 资源 | 字段 | 端口池 | 分配规则 |
| --- | --- | --- | --- |
| 设备绑定 | `rdpPort` | 15000–15999（1000 个） | 新绑定取全局最小空闲端口；同一设备重复绑定保留原端口；解绑释放；池满返回 503 `port_pool_exhausted`。 |
| 端口映射 | `tunnelPort` | 20000–29999（10000 个） | 新映射取全局最小空闲端口；删除释放；同一用户重复 alias 仍 409 且不占端口；池满 503。 |

- 设备 JSON（`POST/GET /api/v1/devices`）现在含 `rdpPort`；映射 JSON（`GET/POST/PATCH /api/v1/mappings`）含 `tunnelPort`；`GET /api/v1/account/tunnel` 汇总当前用户的端口与示例。
- 老数据自动迁移：启动时给缺少/越界/重复的 `rdpPort`、`tunnelPort` 按文件顺序补分配并落盘（`rdpPort` 与 `tunnelPort` 池互不相交）。

**用户侧用法（反向隧道由用户/客户端自己建立，后端只分配端口；VPS 侧只需普通 sshd，不需要 GatewayPorts）**

```bash
# 1) 设备保活/远程桌面隧道：本机 3389 → VPS 的 <rdpPort>
ssh -N -R <rdpPort>:127.0.0.1:3389 <vps-user>@remote.example.com

# 2) 端口映射隧道：本机 <targetPort> → VPS 的 <tunnelPort>
ssh -N -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@remote.example.com
# 然后访问：https://remote.example.com/<username>/<alias>/
```

- `rdpPort` / `tunnelPort` 从上述 API 获取；`ssh` 在 VPS 回环地址上监听该端口，yanyud 反代到 `127.0.0.1:<tunnelPort>`，保活/远程桌面连 `127.0.0.1:<rdpPort>`（保活由 xk-signal 的 keeper 进程连）。
- 若用户手动 `ssh -R` 的端口与 VPS 上已有监听冲突，隧道会失败；请始终使用 API 分配的端口。

## 6. 新增/变更 API 速查

**用户端（Bearer）**

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/account/tunnel` | `{ranges:{deviceRdpPort:{min,max}, mappingTunnelPort:{min,max}}, devices:[{id,name,rdpPort,online}], mappings:[{id,alias,tunnelPort,targetPort,protocol,enabled}], ssh:{device,mapping}}` |
| POST | `/api/v1/auth/change-password` | **自助修改密码（Bearer）**。body `{oldPassword,newPassword}`：未登录/坏 token → 401；原密码错误 → 400 `bad_request`「原密码不正确」（不泄露其他细节）；`newPassword` 需 8–64 个字符且不能与原密码相同（否则 400）；成功 → 200 `{ok:true}`，更新 PBKDF2 哈希，**保留当前会话 token，该用户其他会话全部失效**（旧密码立即不能登录，新密码可登录）；服务端日志记录成功/失败（不记密码）。桌面/手机端「修改密码」直接调这个接口即可，不需要管理员权限。 |
| POST | `/api/v1/devices/{id}/keepalive` | body `{user,password,width?,height?}` → 校验设备归属 → 调信令 `start`（`owner=id`、`rdpPort=设备.rdpPort`）→ 透传信令 JSON/状态码（如 200 `{ok,state,message,owner,rdpPort,width,height}`、403 `controller_offline`、429 `rate_limited`） |
| GET | `/api/v1/devices/{id}/keepalive` | 调信令 `status?owner=id` 透传 |
| DELETE | `/api/v1/devices/{id}/keepalive` | 调信令 `stop {owner:id}` 透传 |
| — | `/api/v1/devices` | 每项新增 `rdpPort`；`online/lastSeen` 由信令推送更新 |
| — | `/api/v1/mappings` | 每项新增 `tunnelPort`；反代上游改为 `127.0.0.1:<tunnelPort>`，502 提示页含 `ssh -R <tunnelPort>:127.0.0.1:<targetPort>` 提示 |
| — | `/api/v1/auth/*` | `user` JSON 新增 `role`、`disabled`；禁用用户登录 403、token 立即失效；保留用户名 `admin` 不可注册 |
| GET | `/api/v1/update/latest?platform=windows\|android&version=<当前版本>` | **无需登录**。只考虑 `published=true && channel=stable` 的记录，取**版本号最大**者与 `version` 做语义化版本比较（`1.10.0 > 1.9.0`；正式版 > 同版本预发布；忽略 `+build`；可带前导 `v`）。有更新 → `{hasUpdate:true, version, notes, downloadUrl, sha256, size, publishedAt, mandatory}`（`mandatory` 是该版本记录的强制更新标记：true 表示客户端必须完成本次更新后才能继续使用）；无已发布版本 / 已是最新 / 当前版本更高 → `{hasUpdate:false, version:"", notes:"", downloadUrl:"", sha256:"", size:0, publishedAt:"", mandatory:false}`（**约定：hasUpdate=false 时 mandatory 固定为 false**）。旧客户端忽略 `mandatory` 字段不受影响（向后兼容）。`version` 缺省按 `0.0.0`；格式非法（非 `1.2.3` 形式）→ 400 `bad_request`；`platform` 非法 → 400。**`downloadUrl` 是绝对 http(s) URL**：`<scheme>://<host><YANYU_BASE_PATH>/releases/<platform>/<filename>`（如 `https://remote.example.com/releases/windows/XKRemote-1.10.0.zip`，带 basePath 时 `https://remote.example.com/yanyu/releases/...`）。`scheme` 取 `X-Forwarded-Proto` 首个条目（仅接受 `http`/`https`，大小写/逗号列表容错），否则 `r.TLS != nil` → `https`，否则 `http`；`host` 取 `X-Forwarded-Host` 首个条目（形状非法则忽略）否则 `Host`；请求没有可用 Host 时回落为相对路径（`<basePath>/releases/...`）。管理端 `item.downloadUrl` 仍为相对路径（`<basePath>/releases/...`）。 |
| GET/HEAD | `/releases/<platform>/<filename>` | **无需登录**的安装包下载（仅服务 `published=true` 且元数据中存在的记录；未发布/不存在/路径非法 → 404 JSON；非 GET/HEAD → 405）。流式返回（`http.ServeContent`，支持 Range/HEAD/If-Modified-Since），`Content-Type`：`.zip` → `application/zip`，`.apk` → `application/vnd.android.package-archive`；`Content-Disposition: attachment; filename="<文件名>"`；`X-Content-Type-Options: nosniff`。只接受 `/releases/<platform>/<ASCII 安全文件名>` 三段并做目录归属校验（防 `..`/`%2f`/`%5c` 穿越）。 |

**内部接口（仅回环 + `X-Yanyu-Internal` 令牌）**

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/internal/signal/device` | body `{deviceId, online, at?/ts?}`（`at/ts`：Unix 秒/毫秒或 RFC3339，缺省=当前时间）→ `{ok:true, updated:bool}`。已绑定设备：直接更新 `online/lastSeen`（`updated:true`，lastSeen 只前进不后退）；未绑定设备：`updated:false`，并把 `{online, at}` 写入内存缓存（自最后一次推送起保留 24h，最多 4096 条）；之后 `POST /api/v1/devices` 绑定该 deviceId 时套用缓存的 `online/lastSeen` 并消费该缓存条目。 |
| GET | xk-signal 的 `/signal/internal/keepalive` | 返回 `{ok:true, items:[{owner,state,pid,mode,rdpPort,width,height,startedAt,lastSeen,message,viewerPort}]}`（`pid` 可为 null、`startedAt` 为 Unix 毫秒、`viewerPort` 为 keeper 画面桥端口，未就绪/非 guacd 为 null）。 |
| GET | xk-signal 的 `/signal/internal/keepalive/view?owner=<id>` | 回环 + `X-Yanyu-Internal`。返回 `{ok:true, owner, state, pid, mode, rdpPort, wsPort, hasProcess}`；该 owner 没有会话 → 404；`wsPort` 未就绪/非 guacd 时为 null。 |

**超级管理员（Bearer 且 `role=admin`，否则 403 `forbidden`；未登录 401）**

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/admin/overview` | `{users, devices:{total,online}, mappings, whitelist, keepalive(运行中实例数，信令不可用时 0), recentUsers:[最近 5 个注册用户]}` |
| GET | `/api/admin/users?query=&page=&size=` | `{items:[{id,username,email,role,disabled,createdAt,lastLoginAt,deviceCount,mappingCount}], total}`（`query` 匹配 username/email；按注册时间倒序；`size` 1–100 默认 20） |
| POST | `/api/admin/users/{id}/disable` 或 `/enable` | `{ok:true}`（不能禁用自己 → 400；禁用同时删除该用户全部会话） |
| POST | `/api/admin/users/{id}/reset-password` | body `{password}`（8–64 位）→ `{ok:true}`，并删除该用户全部会话 |
| DELETE | `/api/admin/users/{id}` | `{ok:true}`，级联删除其 devices/mappings/whitelists/sessions；不能删自己（400） |
| GET | `/api/admin/devices?query=` | `{items:[{id,username,name,online,lastSeen,rdpPort,createdAt}]}` |
| DELETE | `/api/admin/devices/{id}` | `{ok:true}`（解绑，端口回收） |
| GET | `/api/admin/mappings?query=` | `{items:[{id,username,alias,tunnelPort,targetPort,protocol,enabled,createdAt}]}` |
| DELETE | `/api/admin/mappings/{id}` | `{ok:true}` |
| GET | `/api/admin/whitelist?username=` | `{items:[{id,username,spec,note,createdAt}]}` |
| DELETE | `/api/admin/whitelist/{id}` | `{ok:true}` |
| GET | `/api/admin/logs?limit=100` | `{items:[{at,by,action,target,detail}]}`，新的在前，`limit` 1–500；保留最近 500 条；记录的 action：`user.disable` `user.enable` `user.reset_password` `user.delete` `device.delete` `mapping.delete` `whitelist.delete` `keepalive.stop` |
| GET | `/api/admin/keepalive` | `{items:[{owner,deviceId,deviceName,username,state,pid,mode,rdpPort,viewerPort,width,height,startedAt,lastSeen,message}]}`；`owner=deviceId`，按设备归属映射出 `username/deviceName`，未绑定/无主 owner 用户名留空；按 `startedAt` 倒序；信令不可达 → 502 `signal_unavailable`。 |
| POST | `/api/admin/keepalive/{owner}/stop` | 调信令 `stop {owner}` → `{ok:true}` 并记 `keepalive.stop` 日志；信令不可达 → 502。 |
| POST | `/api/admin/releases` | **multipart/form-data** 上传安装包（Bearer + role=admin）。字段：`platform`（`windows`｜`android`）、`version`（语义化版本，如 `1.4.5` / `1.4.5-beta.1`，可带前导 `v`，保存时规范化为无 `v`/无 `+build`）、`notes`（≤4000 字符，可空）、`published`（可选 `true`/`false`，默认 `false`）、`mandatory`（可选 `true`/`false`/`1`/`0`/`yes`/`no`/`on`/`off`，默认 `false`；**强制更新**标记）、`channel`（可选，默认 `stable`，`[a-z0-9_-]{1,20}`）、`file`（文件，必须带 filename）。校验：platform 合法；version 形如 3 段数字；windows 只收 `.zip`、android 只收 `.apk`（扩展名大小写不敏感，保存时统一小写）；文件大小 ≤ **300MB**（超出 → 413 `payload_too_large`）；同平台同名文件已存在 → 409 `conflict`。文件名会被清洗为 **ASCII 安全名**（只保留 `[A-Za-z0-9._-]`，其它字符折叠为 `_`，去前导点，超长截断保留扩展名；如 `我的 安装包(1).zip` → `_1_.zip`）。文件边流式写 `<数据目录>/releases/.tmp/upload-*` 边算 sha256，校验通过后移动到 `releases/<platform>/<filename>`。成功 → **201** `{item:{id,platform,version,channel,notes,filename,size,sha256,published,mandatory,createdAt,publishedAt,downloadUrl}}`；记 `release.upload` 日志（detail 含 `mandatory=`）。字段可在 `file` 之前或之后任意顺序。 |
| GET | `/api/admin/releases` | `{items:[...]}`（每项同上，含 `downloadUrl`）；排序：`platform` 升序（android → windows），同 `platform` 内 `createdAt` 倒序（新的在前），再按 id。 |
| PATCH | `/api/admin/releases/{id}` | body `{published?:bool, notes?:string, mandatory?:bool}`，至少给一个字段（空 body → 400 `bad_request`）；`notes` 规则同上；记录不存在 → 404。可单独改 `mandatory`（切换强制更新标记），也可与 published/notes 一起改。`published` false→true 时设置 `publishedAt`（已发布再发布保留原值）；true→false 保留最后 `publishedAt`。响应 `{item:{...}}`（含 `mandatory`）。日志：`release.publish`（published=true）/ `release.unpublish`（published=false）/ `release.update`（未改 published，只改 notes/mandatory；detail 含 `notes_updated` 与 `mandatory=<bool>`）。 |
| DELETE | `/api/admin/releases/{id}` | 删除元数据记录并删除对应文件（文件删除失败只记服务器日志、记录已删，孤儿文件不可经下载接口访问）；不存在 → 404。响应 `{ok:true}`；记 `release.delete` 日志。 |
| GET（Upgrade） | `/api/admin/keepalive/{owner}/view?token=<admin token>` | **WebSocket 实时查看/操作保活 RDP 画面**。鉴权 token 优先级：`?token=`（首选，兼容 guacamole-common-js 在 URL 末尾追加的 `?`）→ `Authorization: Bearer` → `Sec-WebSocket-Protocol: token.<token>`（转发 keeper 时剔除 `token.*` 条目）。token 必须属于未禁用的 admin 会话。owner 必须存在且状态为 `starting`/`running`、`mode=guacd`、keeper 已上报 `wsPort`。失败（普通 HTTP JSON，不升级）：401 `unauthorized`、403 `forbidden`、404 `not_found`（无会话/未运行/owner 不存在）、409 `viewer_not_ready`（画面尚未就绪）/`viewer_unsupported`（非 guacd 模式）、426 `upgrade_required`、405、502 `viewer_unavailable`/`signal_unavailable`；并写服务器日志。成功 101 后与 keeper 的 `127.0.0.1:<viewerPort>` 做**字节级双向透传**（文本/二进制帧原样通过，不解析帧；子协议沿用 keeper 选中的值，通常是 `guacamole`）。审计：升级成功记 `keepalive.view`（detail 含 `viewer start（state=… wsPort=…）`），连接结束记 `keepalive.view_end`（detail 含 `duration/in/out` 字节数）。keeper 退出或保活停止 → keeper 的 WS 连接关闭 → 上游读结束 → 查看连接被关闭。 |

**xk-signal `/signal/keepalive/*` 行为变化（旧端点保留）**

- `start`：`owner` 仍必须是已连接信令的 deviceId（否则 403）；新增可选 `rdpPort`（1–65535 的整数，缺省 13489；非法 → 400 `bad_rdp_port`）。同一 owner 重复 start 会结束旧进程、复用会话条目；不同 owner 各自独立进程与日志文件 `keepalive-<owner>.log`。限速改为按 `ip|owner`（6 次/5 分钟），yanyud 代理过来的请求按 owner 分开计数。
- `status`：`?owner=<id>` 返回该 owner 状态（不存在 → `{state:"stopped", message:"未开启", ...}`，刚被停止的 owner 会带上一次停止原因）；不带 owner：0 个会话返回旧单对象（含最后一次停止消息），1 个会话返回该会话，多个会话返回 409 `{ok:false,error:"multiple_owners",owners:[...]}`。
- `stop`：`{owner}` 只停该 owner（不存在也返回 `{ok:true,state:"stopped"}`）；不带 owner：0/1 个会话按旧行为停止，多会话返回 409（不再误停其他用户）。
- 保留语义：6 小时 TTL、控制端离线 15 秒宽限后自动停止、进程级自动清理（退出后的终态条目保留 10 分钟供查询）。
- 新增 `GET /signal/internal/keepalive`（回环 + `X-Yanyu-Internal`）。

### 6.1 子路径兼容改写（只作用于用户映射反代 `/<username>/<alias>/...`，不影响 `/admin/`、`/api/`、超管后台）

当用户把使用根绝对路径的本机 Web 应用（如 ComfyUI 类：`/comfy/system_stats`、`/upload/image`、`/prompt`、`/history/`、`/queue`、`/free`、`/system_stats`、`/object_info`，以及 WebSocket `/ws`）映射到 `/<username>/<alias>/` 时，yanyud 在反代响应侧做兼容（实现在 `subpath.go`；**公开前缀** = `YANYU_BASE_PATH` + `/<username>/<alias>`，根路径模式下例如 `/operator/gzs`）：

1. **HTML（text/html、application/xhtml+xml）**：改写 `src` / `href` / `action` / `poster` 属性（单/双引号；属性名大小写不敏感；`data-src="…"` 这类连字符属性名也会匹配）里以**单个 `/`** 开头、不是 `//`、且**未以当前公开前缀开头**的值 → 前面补公开前缀（`href="/prompt"` → `href="/operator/gzs/prompt"`；`href="/"` → `href="/operator/gzs/"`；`href="//cdn/x"`、`href="https://other/x"`、`href="relative/x"`、`href="/operator/gzs/x"` 不动）。并在 `<head ...>` 之后的**最前面**注入运行时 shim `<script data-yanyu-subpath-shim>…</script>`（没有 `<head>` 时依次退化到 `<html ...>` 之后 → `<!doctype ...>` 之后 → 文档最前）。
2. **CSS（text/css）**：改写 `url(/x)`、`url('/x')`、`url("/x")` 与 `@import "/x.css"`；`//host`、`data:`、相对路径、已带前缀不动。
3. **运行时 shim（每个 HTML 响应注入，先于页面自身脚本执行）**：包装 `fetch`（字符串 / `URL` 对象 / `Request` 对象）、`XMLHttpRequest.prototype.open`、`WebSocket`（保留 `ws:`/`wss:` 协议、host、query）、`EventSource`、`navigator.sendBeacon`、`history.pushState`/`replaceState`（字符串 / URL 对象）：解析 pathname，若**以单个 `/` 开头、同源（绝对 URL 的主机必须等于 `location.host`）、不是 `//`、且不以公开前缀开头** → pathname 前补公开前缀并保留 query/hash；跨域、协议相对、已带前缀、相对路径一律不动。shim 幂等（`window.__yanyuSubpathShim` 防重复包装）。因此 `fetch('/comfy/system_stats')`、`new WebSocket('wss://'+location.host+'/ws')`、`'/comfy' + '/prompt'` 交给 `fetch` 时都会在运行时自动带上前缀。
4. **JS 文件（application/javascript、text/javascript、application/x-javascript、application/ecmascript、text/ecmascript）**：**默认不改写**（字符串字面量改写有误伤非 URL 路径字符串的风险，以上 shim 已覆盖主要请求 API）；设置 `YANYU_REWRITE_JS=1` 后启用保守改写：只改单/双引号字符串字面量里严格符合 URL 路径字符集（字母数字与 `/-.?&=#%:@!$*+,;~_`）、以单个 `/` 开头、不是单独的 `/`、不是 `//`、未带前缀的内容；行/块注释、模板字面量、含空格/反斜杠/引号/花括号的字符串不动。开启后如遇页面异常，关闭该变量并重启即可回退为纯 shim。
5. **Location 响应头**：任何状态码下，以单个 `/` 开头的根路径补前缀（`/login?next=/prompt` → `/operator/gzs/login?next=/prompt`）；`//host`、绝对 URL、已带前缀不动。
6. **上游压缩**：反代请求上游时设 `Accept-Encoding: identity`（上游在 127.0.0.1，无需压缩）；若上游仍返回 gzip/deflate 且属于要改写的类型 → 解压后改写、删除 `Content-Encoding`、重算 `Content-Length`（并去掉 `Content-MD5`/`Digest`）；br/zstd 等无法解压的编码原样透传（已读部分拼回，不改写）。
7. **改写条件（不再依赖 Content-Length）**：状态必须为 `200`；方法非 HEAD；`Content-Type` 按前缀/包含匹配（取 `;` 前部分、忽略 charset 等参数）：`text/html`、`application/xhtml+xml`、`text/css`、以及含 `javascript` 或 `ecmascript` 的类型（JS 仅 `YANYU_REWRITE_JS` 开启时）；无 `Content-Range`；声明长度 >2MB 的直接跳过。**没有 Content-Length（`Transfer-Encoding: chunked`）的 HTML/CSS/(JS) 同样会被改写**：最多读取 2MB+1 字节——读完且 ≤2MB → 改写、设置新的 `Content-Length`、清掉 `Transfer-Encoding`（不再 chunked）；**超过 2MB → 把已读部分与剩余流拼回，原样透传（剩余部分不缓冲）**。**不改写**：`text/event-stream`（SSE）、二进制/未知类型、声明长度 >2MB、206/3xx/4xx/5xx、WebSocket 升级（101）、`/admin/`、`/api/` 等非映射路由。若 yanyud 前面还有一层反向代理（如 Caddy）使其看到的上游响应是 chunked，同样按上述规则处理（≤2MB 改写并带新 Content-Length，>2MB 拼回透传）。
8. **未覆盖的场景**（需上游自身支持 base path，或开启 `YANYU_REWRITE_JS=1` 覆盖部分字符串字面量）：JS 里的 `new Worker('/x.js')`、动态 `import('/mod.js')`、importmap、`<style>` 块与内联 `style="background:url(/x)"`、`srcset`、`<meta http-equiv="refresh">`、`window.open('/x')`、`location.href='/x'` 等。**SSE 与 WebSocket 的请求 URL 本身若由 JS 用根路径发起，同样会被 shim 补前缀**（`new EventSource('/comfy/events')`、`new WebSocket('/ws')` 均已覆盖）。
9. **Cookie**：不改写 `Set-Cookie`（上游 `Path=/` 的 cookie 天然匹配 `/operator/gzs/...`，无需改写）。

## 7. 本机构建（Windows，仅标准库；Node 侧只需 `node --check`）

```powershell
cd server/backend
$go = 'go'

& $go vet ./...
& $go test ./... -count=1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build.ps1   # fmt → vet → test → windows + linux 构建 + SHA256

# Linux 二进制（部署用）：与 build.ps1 中等价的手动命令
$env:CGO_ENABLED = '0'; $env:GOOS = 'linux'; $env:GOARCH = 'amd64'
& $go build -trimpath -ldflags "-s -w -X main.Version=1.0.0" -o dist\yanyud-linux-amd64 .
Remove-Item Env:GOOS, Env:GOARCH, Env:CGO_ENABLED

# xk-signal 本机语法检查 + mock 测试（不需要真实 guacd/yanyud）
cd server/signal
node --check server.js
node --check guac_keeper.js
$env:NODE_PATH = '/path/to/node_modules'   # 本机 ws 模块位置；VPS 上 /opt/xk-signal/node_modules 已有 ws
node test_keepalive_multi.js

# yanyud 端到端自测（实际起二进制 + curl.exe）
cd server/backend
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\selftest.ps1
```

**本次本地结果**

- `go vet ./...`：通过；`go test ./... -count=1 -v -cover`：**60 个顶层测试 + 51 个子测试全部 PASS**，语句覆盖率 **82.9%**，约 12–16s。新增覆盖：**latest 的 `downloadUrl` 绝对化**（`TestReleaseDownloadURLAbsolute`：默认 httptest 主机 → `http://127.0.0.1:<port>/releases/windows/...`；`X-Forwarded-Proto: https` → https + Host；`X-Forwarded-Proto`+`X-Forwarded-Host` → `https://remote.example.com/releases/...`；多值列表取首个、大小写/空格容错；非法 `X-Forwarded-Proto` 回退 http；非法 `X-Forwarded-Host` 忽略并回退 Host；仅 Host、Host+XFP、`r.TLS` 非空无 XFP；无 Host 时回落相对路径；带 `YANYU_BASE_PATH=/yanyu` 时 `https://remote.example.com/yanyu/releases/android/...`；管理端 item 的 `downloadUrl` 仍为相对路径）；**强制更新 `mandatory`**（`TestReleaseMandatory`：上传缺省 false / 显式 false / 显式 true / 非法值 400；item 与列表含 `mandatory`；releases.json 持久化；latest 在有更新时返回最新版本记录的 `mandatory`（true 与 false 两种）、hasUpdate=false（已最新/当前更高/无发布平台）时 `mandatory:false`；PATCH 仅改 `mandatory`（published 不变）→ 记录 `release.update` 且 detail 含 `mandatory=false`；PATCH 组合 mandatory+notes+published；旧客户端只发 notes 仍工作；latest 取「版本号最大」的已发布记录的 mandatory（改旧版本不影响）；取消发布最新版本后 latest 回退并带次新版本的 mandatory；**旧数据迁移**：手工把 releases.json 中记录的 `mandatory` 字段删除 → 重新加载后列表/latest 按 false 处理）；**软件更新/发布**（`TestSemverCompare`：1.10>1.9、2.0.0>1.99.99、1.0.0>1.0.0-beta、beta.2<beta.11、alpha<beta、1<alpha、v 前缀与 +build 忽略、非法版本拒绝；`TestSanitizeReleaseFilename`：中文/空格/括号/反斜杠/前导点/为空/超长截断；`TestReleaseUploadListPatchDelete`：权限 401/403/405、11 种 400 校验（platform/version/扩展名/缺文件/published/notes 超长/channel）、上传 201 + sha256 + size + 落盘内容 + `release.upload` 日志、列表、未发布时 latest=false 且下载 404、PATCH 发布 → `release.publish` + latest 命中 + 下载 200（Content-Type/Disposition/Length）与 HEAD、latest 参数化（1.4.4→有更新、1.4.5/1.4.6→无更新、缺省 version、带 v、非法 platform/version 400、POST 405）、PATCH notes→`release.update`、空 body 400、不存在 404、取消发布→`release.unpublish` 且 latest=false/下载 404、删除→文件消失+下载 404+再删 404+`release.delete`、删除最新版本后 latest 回退次新；`TestReleaseLatestVersionOrderingAndChannel`：1.9.0/1.10.0/1.2.0 已发布 + 2.0.0 草稿 + 9.9.9 beta 通道 → latest 始终 1.10.0（1.10>1.9 数值比较），草稿与 beta 不参与，windows/android 互不影响，apk 下载 Content-Type；`TestReleaseUploadOrderSanitizeConflictAndLimits`：file 在字段前的乱序 multipart、文件名清洗与扩展名大小写统一、重复文件名 409、超限 413 + 无残留、恰好 512B 成功、`.tmp` 清理、重启后持久化与下载；`TestReleaseDownloadSecurity`：未发布/不存在/多段路径/非法扩展名 404、POST 405、8 种路径穿越（`../`、`%2f`、`%2e%2e`、`%5c`、`....//`）不返回 200 且不泄露 users/sessions/releases；`TestReleasesListOrdering`：platform 升序 + 同平台 createdAt 倒序）；**子路径兼容改写**（`TestPrefixPath`、`TestRewriteHTMLAttrs`、`TestRewriteCSSBody`、`TestRewriteJSStringLiterals`、`TestInjectSubpathShim`、`TestRewriteKindAndDecodeContentEncoding`、`TestModifyProxyResponse`、`TestProxySubpathRewrite`、`TestProxySubpathRewriteWithBasePath`：前缀规则 / 已带前缀不重复 / `//host` 与跨域不动；HTML src/href/action/poster 单双引号、CSS url()/@import、JS 字符串字面量（注释/模板/含空格/跨域/协议相对/单独 `/` 不动）、shim 注入位置（head / html / doctype / 兜底 / `<header>` 不误判）与包装清单；`Content-Type` 前缀/包含匹配（`text/html;charset=UTF-8`、`application/xhtml+xml`、`text/x-javascript`、`text/ecmascript` 等）；Location 头补前缀；gzip 解压改写并删 Content-Encoding、重算 Content-Length；br 透传；404/304/206/101/HEAD/SSE/JSON/二进制/声明长度>2MB/Content-Range 不改写；**chunked（无 Content-Length）**：小 HTML/CSS 被缓冲改写并设置新 Content-Length、清 Transfer-Encoding，>2MB chunked 拼回原样透传不崩溃（单元 + 集成，集成先直连上游确认 fixture 确实 chunked）；集成：mock 上游 HTML/CSS/JS/redirect/JSON/2MB+ HTML 经反代后按公开前缀改写、默认 JS 不改写、开启 RewriteJS 后改写、SSE 首个事件不被缓冲（上游未结束即可读）、`YANYU_BASE_PATH` 下公开前缀含 basePath；WebSocket 升级 `/alice/ws/ws` → 上游收到 `/ws`）；**自助修改密码**（`TestChangePassword`：未登录/坏 token 401、GET 405、坏 JSON/缺字段 400、原密码错误 400「原密码不正确」且密码与会话不变、新密码太短/太长/与原密码相同 400 且不改密码、成功后当前会话保留 + 其他会话失效 + 旧密码不能登录 + 新密码可登录、`/auth/me` user 字段齐全、用新密码再改一次只保留当时的当前会话、重启后新密码生效且保留的会话可用、被禁用用户 401）；**管理员保活画面 WS 代理**（`TestAdminKeepaliveViewProxy`，手写最小 WebSocket 帧/握手工具 + fake keeper WS 回显服务端 + mock 信令：无 token 401、错 token 401、普通用户 403、无会话 404、`viewer_not_ready`/`viewer_unsupported` 409、已退出会话 404、非升级 426、POST 405、keeper 不可达 502、信令不可达 502；admin `?token=` 成功 101 + `Sec-WebSocket-Accept` 校验 + 子协议 `guacamole` 透传且 `token.*` 被剔除、URL 末尾 `?` 容错；文本帧/二进制帧双向透传；审计 `keepalive.view` + `keepalive.view_end`；`token.<token>` 子协议鉴权路径；keeper 断开后查看连接被关闭；admin keepalive 列表含 `viewerPort`）。
- `node --check server.js` / `guac_keeper.js`：通过；`node test_keepalive_multi.js`：**64 PASS / 0 FAIL**（keeper 上报 viewer 端口与信令 `view` 接口 200/401/404、快照含 `viewerPort`、viewer 子协议 `guacamole`、新查看者初始回放（size→img→blob→end→sync）且不下发 audio 流、key/size 输入转发到 guacd、查看者 `disconnect` 被过滤、tunnel 内部 ping 只回显不转发、实时广播、第二查看者回放含此前画面、多查看者同收、查看者断开不影响保活且他人仍收画面、回放缓存上限裁剪（4096B 测试上限）+ 补发 size、停止保活 → 查看者 WS 被关闭、view 接口 404、端口文件清理）。
- `node test_ws_heartbeat.js`（mock yanyud，`XK_WS_PING_INTERVAL_MS=250` / `XK_WS_PONG_TIMEOUT_MS=600` 加速）：**30 PASS / 0 FAIL**——连接建立立即 ping、自动回 pong 的客户端持续收 ping 且连接保持、不回 pong（`autoPong:false`）的客户端在超时窗口内被 terminate 且 `online:false` 推送、conns 清理、不回 pong 但主动发 `{"type":"ping"}` 的客户端可保活且停发后被清理、未 hello 且不回 pong 的空连接被清理且无 presence 推送、连接替换（replaced）逻辑不变（旧连接 close 不推 offline，新连接靠心跳保持在线）。
- `node subpath_shim_smoke.js`（本机 Node、vm 沙箱执行 `subpath.go` 里的 shim 模板，stub fetch/XHR/WebSocket/EventSource/sendBeacon/history）：**24 项全部 PASS**——根路径补前缀并保留 query/hash、同源绝对 URL 补前缀、跨域/协议相对/相对路径/已带前缀不动、`URL`/`Request` 对象、XHR.open、WebSocket 保留 wss/协议常量/protocol 参数、EventSource、sendBeacon、history.pushState/replaceState、重复注入幂等。
- `selftest.ps1`：**71 PASS / 0 FAIL**（根路径全链路 + 重启提升 admin 超管 API + `/yanyu` 前缀与目录缺失占位）。
- **强制更新字段约定（v1.4.5 起）**：`Release` 元数据新增 `mandatory:bool`（`releases.json` 中与 `published` 同级，缺省 false；老数据文件里没有该字段时加载后按 false 处理，无需迁移脚本）；上传 multipart 可选字段 `mandatory`；PATCH 可改；`GET /api/v1/update/latest` 响应新增 `mandatory`（`hasUpdate:true` 时为该最新已发布 stable 版本的 `mandatory`；`hasUpdate:false` 时固定 `false`）；旧客户端忽略未知字段不受影响。`downloadUrl` 等其余字段不变。
- Linux 产物：`dist\yanyud-linux-amd64`（9,101,496 字节，ELF x86-64，`go1.24.4`，`GOOS=linux GOARCH=amd64 CGO_ENABLED=0`），SHA256 `1183B55D19C7C5FD3936116952EE268E52FB9135FB3C54677E5C2447B6FE6EBA`；Windows `dist\yanyud.exe`（9,396,736 字节）SHA256 `2252E7587E6822DC31C0E17368A4D0C561681F481572BF862DFB0384ECD7509B`。重新构建后以 `Get-FileHash` 为准。

## 8. 部署步骤清单（lead 执行）

1. 本机：`build.ps1` 通过；上传 `dist\yanyud-linux-amd64` → VPS `/tmp/yanyud-linux-amd64`；上传 `admin-web/`、`superadmin-web/`（如已有）→ `/tmp/...`；上传 `signal/server.js`、`signal/guac_keeper.js` → `/tmp/signal/`。
2. VPS：
   ```bash
   sudo systemctl stop yanyu
   sudo cp /opt/yanyu/yanyud /opt/yanyu/yanyud.bak
   sudo install -m 0755 /tmp/yanyud-linux-amd64 /opt/yanyu/yanyud
   sudo cp -r /tmp/admin-web/. /opt/yanyu/admin-web/
   sudo mkdir -p /opt/yanyu/superadmin-web && sudo cp -r /tmp/superadmin-web/. /opt/yanyu/superadmin-web/
   sudo chown -R root:root /opt/yanyu/admin-web /opt/yanyu/superadmin-web
   sudo tar -C /var/lib -czf /root/yanyu-data-$(date +%Y%m%d-%H%M%S).tar.gz yanyu   # 升级前备份
   ```
3. **xk-signal**：备份并替换代码（**`server.js` 与 `guac_keeper.js` 两个文件都要更新**：后者现在是画面双向桥），配置同一个内部 token，重启：
   ```bash
   sudo cp /opt/xk-signal/server.js /opt/xk-signal/server.js.bak.$(date +%Y%m%d%H%M%S)
   sudo cp /opt/xk-signal/guac_keeper.js /opt/xk-signal/guac_keeper.js.bak.$(date +%Y%m%d%H%M%S)
   sudo install -m 0644 /tmp/signal/server.js /opt/xk-signal/server.js
   sudo install -m 0644 /tmp/signal/guac_keeper.js /opt/xk-signal/guac_keeper.js
   sudo systemctl edit xk-signal    # 写入 YANYU_INTERNAL_TOKEN（与 yanyu.service 相同）与 YANYU_INTERNAL_URL
   sudo systemctl daemon-reload
   sudo systemctl restart xk-signal
   journalctl -u xk-signal -n 20 --no-pager   # 应看到 listening 与 internal-token: YANYU_INTERNAL_TOKEN
   ```
4. **yanyud**：更新 `yanyu.service`（`YANYU_INTERNAL_TOKEN`、`YANYU_SIGNAL_URL`、`YANYU_SUPER_ADMIN_DIR`、`YANYU_ADMIN_USERS=operator`），`daemon-reload && restart yanyu`。
5. （若 superadmin-web 未就绪）`/admin/` 会返回 404 中文占位页，不影响 yanyud 启动；admin-web 同样。
6. Caddy 无需改动（若尚未按根路径配置，见第 4 节）；`caddy validate` 仅在改了 Caddyfile 时需要。
7. 验证：
   ```bash
   curl -sS http://127.0.0.1:18090/api/v1/health
   curl -sS https://remote.example.com/api/v1/health
   # 内部状态接口：错 token 应 401（仅本机测）
   curl -sS -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:18090/api/internal/signal/device -d '{"deviceId":"1","online":true}'
   # 内部保活列表（应 401 不带 token；带正确 token 应 200）
   curl -sS http://127.0.0.1:28100/signal/internal/keepalive
   ```
   - 浏览器：`https://remote.example.com/admin/`（超管后台）、`https://remote.example.com/<username>/admin/`（用户后台）。
   - 设备上线下发：设备连上 `/signal/ws` 后，`GET /api/v1/devices` 的 `online` 应变为 `true`，断开后变 `false`。
   - 映射：在用户后台新增映射拿到 `tunnelPort`，本机 `ssh -N -R <tunnelPort>:127.0.0.1:<targetPort> ...`，再访问 `/<username>/<alias>/`。
   - 多用户保活：两个用户各自 `POST /api/v1/devices/{id}/keepalive`，`GET /api/admin/keepalive` 应看到两条（含 `username`、`pid`、`rdpPort`），`POST /api/admin/keepalive/{owner}/stop` 只停对应一条。
   - `/signal/*` 信令回归（旧桌面/手机客户端仍走 `/signal/keepalive/*`，`rdpPort` 不传时仍是 13489）。

## 9. 升级与回滚 / 备份

- 数据备份（含 `admin_logs.json`）：`systemctl stop yanyu && tar -C /var/lib -czf /root/yanyu-data-<时间>.tar.gz yanyu && systemctl start yanyu`。
- 回滚 yanyud：`yanyud.bak` 覆盖回 `/opt/yanyu/yanyud` 后重启；新数据字段（rdpPort/tunnelPort/role/disabled/admin_logs）旧版会忽略或迁移，回滚数据用升级前 tar。
- 回滚 xk-signal：`server.js.bak.*` / `guac_keeper.js.bak.*` 覆盖后重启；保活只能走旧的单例（多用户同时保活失效）；yanyud 的 `/api/v1/devices/{id}/keepalive` 在旧信令上仍可工作（多 owner 会退化为互相覆盖），旧客户端不受影响。
- 回滚 Caddy：`/etc/caddy/Caddyfile` 改动（若有）恢复后 `caddy validate && systemctl reload caddy`。

## 10. 行为说明与风险

1. **内部令牌**：必须两端一致且为强随机值；yanyud 端点在回环来源校验之外仍校验令牌；xk-signal 的 `/signal/internal/keepalive` 经 Caddy 对外部可见，安全完全依赖令牌与回环来源校验（经 Caddy 的都是回环对端），因此**绝不能使用默认令牌**。yanyud / xk-signal 启动日志会在使用默认值时告警。
2. **推送时序 / 替换连接**：hello 推送 `online:true`；被替换的旧 ws 在 hello 时已清空 `deviceId`，其 close 不推 `online:false`；`lastSeen` 只前进不后退（at 为旧时间不会回退）。**未绑定设备的推送进入 yanyud 内存缓存（24h TTL，不落盘）：yanyud 重启会清空未消费的缓存（设备重连 hello 或再绑定前的推送会重新填充）；绑定成功后缓存被消费，之后以 devices.json 为准。** xk-signal 推送异步执行：单次 2s 超时，失败（网络错误/超时/非 2xx）按 500ms→1.5s→4s 退避重试（最多 3 次），每次重试推送的是**当时的最新状态** `conns.has(deviceId)`（不重推旧事件，避免覆盖之后的 close/上线），重试定时器 unref 不阻止进程退出；推送失败只写 `/var/lib/xk-signal/diag.log`，绝不阻塞或中断 ws 连接（hello 仍立即回 `welcome`）。yanyud 若长时间不可用导致重试耗尽，状态会滞后到下一次 hello/close；重启设备连接即可同步。
3. **`lastSeen` 语义**：为最近一次上线/离线事件时间（`at` 由信令给）；yanyud 重启不会丢（持久化在 devices.json）；`online` 不随 yanyud 重启清零（信令仍在推）。
4. **超管后台静态**：`/admin/*` 不校验 IP 白名单（API 都需要 admin token）；`index.html` 注入 `window.YANYU_BASE_PATH`（根路径为空串），超管前端需据此拼 API 基址（`/api/admin/...`）。上传的 superadmin-web `assets/` 用相对路径。
5. **用户后台/超管后端的 `user.role/disabled`**：`/api/v1/auth/login|register|me` 的 `user` JSON 都带 `role`、`disabled`，前端据此显示超管入口（`role==="admin"` 时可跳 `/admin/`）。
6. **禁用用户**：登录时先校验密码，密码正确但被禁用返回 403 `forbidden`（密码错误仍 401，不泄露禁用状态）；禁用/重置密码都会删除该用户全部会话；鉴权时还会二次检查 `disabled`（双保险）。
7. **管理员引导**：`YANYU_ADMIN_USERS` 只在启动时提升已存在用户；不创建用户、不降级；被提升者下次登录起 `user.role=admin`；已登录的旧 token 调用 `/api/v1/auth/me` 立即返回 `role=admin`（用户记录实时读取）。
8. **端口池**：`rdpPort` 15000–15999、`tunnelPort` 20000–29999，全局（跨用户）唯一；池满 503。VPS 上已有服务若占用这些端口区间，会影响用户 `ssh -R` 建立隧道（不会影响后端分配逻辑），部署前可排查：`ss -ltnp | grep -E ':(15[0-9]{3}|2[0-9]{4})\b'`。
9. **旧数据迁移**：启动时一次性补齐端口（按文件顺序先到先得，重复/越界重分配）；老用户 `role` 缺省补 `user`；迁移写回原 JSON 文件。
10. **保活接口兼容**：旧 `/signal/keepalive/*` 保留；无 owner 的 status/stop 在多会话时返回 409;旧客户端单会话场景行为不变（`rdpPort` 默认 13489）。新客户端应走 yanyud 的 Bearer API，owner=设备 ID（必须与信令 hello 的数值设备 ID 一致，否则 403 `controller_offline`）。
11. **保活限速**由 yanyud 代理时按 `ip|owner` 计数；同一设备 5 分钟内最多 6 次 start。
12. **超管日志**：`admin_logs.json` 只保留最近 500 条（追加时截断）；日志只读接口无清空功能；`detail` 不记录密码。
13. **保活聚合依赖信令**：`GET /api/admin/keepalive` 与 stop 在信令不可达时返回 502 `signal_unavailable`；`overview.keepalive` 此时记 0（overview 本身仍 200）。
14. **`/admin` 保留**：用户名 `admin` 注册返回 400；超管静态路由在 `/<username>/admin/` 之前匹配。
15. 其余沿用之前结论：XFF 首项信任风险（推荐 Caddy `header_up X-Forwarded-For {remote_host}`）、无登录限速、单进程 JSON 存储、上游 Location 不改写、管理后台静态页公开、admin-web 需读取注入的 `window.YANYU_BASE_PATH`。
16. **保活画面查看 = 可操作该 RDP 会话**：管理员通过 `/api/admin/keepalive/{owner}/view` 连上后，经 guacd 转发到用户 Windows 的输入（键鼠/剪贴板）是真实生效的，等于以保活账号操作那台 RDP 会话——这是「可操作」需求预期的能力，访问控制完全依赖 admin token（一次性 64 位 hex token 在 URL query 里，可能出现在浏览器历史/代理日志中；Caddy 访问日志不记录 query，yanyud 访问日志只记 path 不记 query）。审计：每次查看开始/结束记 `keepalive.view` / `keepalive.view_end`（含 by=管理员用户名、target=owner、duration/字节数）。查看者发来的 `disconnect`、`connect`、`args` 等指令会被 keeper 过滤，**查看者无法结束/重启保活会话，也看不到保活密码**（guacd 握手只存在于 keeper 与 guacd 之间）。
17. **画面桥数据面（guac_keeper.js）**：每条 guacd 模式保活会话一个只绑 127.0.0.1 的 WS 服务（随机端口），查看者数量不设上限但**单个查看者发送缓冲超过 16MB 会被断开**（避免慢客户端拖垮 keeper）；`audio`/`video` 流整条丢弃（保活握手仍协商 audio 以维持 Windows 远端音频端点，只是不转发给查看者）；回放缓存为 keeper 进程内存（默认 64MB，`XK_VIEWER_REPLAY_MAX` 可调），**会话重启/停止后清空**，新会话从新的 guacd 画面重新记录；超限裁剪可能丢早期画面指令（现代 guacamole-common-js 对缺失的流/层状态是容错的，下一次更新会补上；裁剪后自动补发最近一次 `size`）。
18. **画面查看仅 guacd 模式**：`XK_KEEPALIVE_MODE=xfreerdp` 时没有查看器（`viewerPort` 为 null → view 接口 409 `viewer_unsupported`）。guacd 刚 ready 但 keeper 端口还没被 xk-signal 轮询到时（≤150ms 窗口）→ 409 `viewer_not_ready`，前端可稍后重试。信令/keeper 不可达 → 502。
19. **ws 心跳 / 半开死连接清理（xk-signal）**：每个 ws 连接建立即发一次 ws ping；之后每 15s 一个 ping 帧；判定“死”的条件是**超过 35s 既没有收到 pong 帧、也没有任何客户端活动**（客户端 ws ping 帧或任意 JSON 消息：hello、relay、who、`{"type":"ping"}` 都算活动）。超时后 `terminate()` → 触发正常的 close 清理：若该 ws 仍是当前连接则从 conns 移除并推 `online:false` 给 yanyud（`/api/v1/devices` 的 online 随之变 false，手机 connect 不再把死设备当在线）。被替换的旧 ws（hello 时 `deviceId` 已清空）不推 offline；SIGTERM 逻辑不变。**客户端兼容性**：标准客户端会自动回 pong —— 桌面端用的 `java.net.http.WebSocket`（JDK 17 源码 `jdk.internal.net.http.websocket.WebSocketImpl.processPing` 自动 `sendPong`，已在 `YOUR_JDK_PATH\lib\src.zip` 核对）；浏览器 WebSocket、`ws`(Node)、Dart `dart:io` WebSocket（Flutter `web_socket_channel` 默认 IOWebSocketChannel）同样在协议层自动回 pong。**兜底**：极少数不回 pong 的客户端，只要在超时窗口内主动发任意 JSON 消息即可保活（建议每 ≤20s 发 `{"type":"ping"}`，服务端会回 `{"type":"pong"}`；`hello` 也计为活动）。若某客户端既不回 pong 又长时间静默，会被当成死连接断开（约最后活动后 45s 内），其重连逻辑会重新 hello 并推 `online:true`。**注意**：服务端重启（如 02:44:31 重启 xk-signal）后旧进程里的连接已不存在，新进程无法 ping 它们；这类“客户端侧半开”需要客户端自己的断线检测/重连（心跳断开/重连由客户端负责），服务端心跳解决的是**服务端持有但已半开**的连接（NAT 超时、对端崩溃、网络切换等）——最多约 45s 发现并清理。

20. **子路径兼容改写（映射反代）**：只作用于 `/<username>/<alias>/...` 的反代响应（`/admin/`、`/api/`、超管后台一律不动）。运行时 shim 会改写页面对 `fetch/XHR/WebSocket/EventSource/sendBeacon/history` 的调用（同源根路径 → 补公开前缀），HTML 静态属性与 CSS `url()` 同步补前缀；**JS 文件默认不改写**（`YANYU_REWRITE_JS=1` 可开保守字符串改写，有误伤非 URL 字符串的可能）；**不依赖 Content-Length：chunked 的 HTML/CSS/(JS) 也会读取到 2MB 上限内后改写（设置新 Content-Length、清 Transfer-Encoding），超过 2MB 则把已读部分与剩余流拼回原样透传**；SSE/二进制/声明长度>2MB/206/3xx/4xx/5xx/WS 升级原样透传；上游仍返回 gzip/deflate 会解压改写并重算 Content-Length，br/zstd 原样透传；对上游请求 `Accept-Encoding: identity`（上游在 127.0.0.1）。**未覆盖**：`Worker`/动态 `import()`/importmap、`<style>` 与内联 style、`srcset`、meta refresh、`window.open`/`location.href` 等——这类应用仍需在上游配置 base path。若上游同时返回原 ETag/Last-Modified，浏览器缓存语义与改写后内容可能不完全一致（本实现未改 ETag；需要强一致可在上游禁用协商缓存）。

21. **软件更新（安装包发布/检查/下载）**：安装包存在 `<YANYU_DATA>/releases/<platform>/<filename>`，元数据在 `<YANYU_DATA>/releases.json`（原子写）。上传上限 **300MB**（硬编码常量 `defaultMaxReleaseBytes`；测试可通过 `Config.MaxReleaseFileBytes` 调小，无环境变量）；请求体上限 = 上限 + 1MB。上传名会被清洗为 ASCII 安全名（`[A-Za-z0-9._-]`，其它折叠为 `_`），同平台文件名唯一（重复 → 409）。**下载无认证，但只服务 `published=true` 且在元数据中存在的记录**（未发布/不存在 → 404；删除后记录消失 → 404）；只接受 `/releases/<platform>/<filename>` 三段，filename 需匹配 `^[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}$`，并做 `filepath.Rel` 目录归属校验，防 `..`、`%2f`、`%5c` 穿越。`GET /api/v1/update/latest` 无需登录；只考虑 `published && channel=="stable"`，按语义化版本取最大；**没有更新时除 `hasUpdate:false` 外各字段为空串/0**（客户端以 `hasUpdate` 判断）；`downloadUrl` 是**绝对 http(s) URL**（`<scheme>://<host><basePath>/releases/<platform>/<filename>`）：scheme 优先 `X-Forwarded-Proto`（仅 http/https），否则 TLS→https、否则 http；host 优先 `X-Forwarded-Host`（非法则忽略）否则 `Host`；请求没有可用 Host 时回落相对路径（`<basePath>/releases/...`）。Caddy 默认会带 `X-Forwarded-Proto`/`X-Forwarded-Host`，因此线上返回的即 `https://remote.example.com/releases/windows/...`；管理端 `GET /api/admin/releases` 的 `downloadUrl` 仍为相对路径（`<basePath>/releases/...`）不变。注意转发头由客户端/代理控制，仅用于拼给请求者自己的下载地址，服务端不会据此发起请求。若同一版本号重复发布，latest 取版本最大者（相同版本由 `ListReleases` 顺序决定，后创建者在前不会覆盖先创建的判定——同版本号不推荐重复发布，删除旧记录即可）。`DELETE` 时若文件删除失败只记服务器日志（记录已删，孤儿文件不可下载）。`release.delete`/`release.upload` 等写入 `admin_logs.json`（保留 500 条）。Caddy 无需改动（`/releases/*` 走 catch-all → yanyud；上传走 `/api/admin/releases`，注意 Caddy 默认无请求体大小限制；如中间有其它代理需放开 300MB+）。**强制更新 `mandatory`**：记录字段（默认 false，老数据缺失字段加载后按 false）；上传/列表/PATCH/返回 item 均带该字段；`GET /api/v1/update/latest` 的 `mandatory` 取自「最新已发布 stable 版本」记录（即响应里的那个 `version`），`hasUpdate:false` 时固定返回 `false`（约定）；改 `mandatory` 不影响 `published`/`publishedAt`；只有改 notes/mandatory（未改 published）时日志 action 为 `release.update`，detail 追加 `mandatory=<true|false>`；客户端必须自己实现强制更新行为（例如 `hasUpdate && mandatory` 时弹出不可关闭的更新提示/阻止继续使用），后端只提供标记。

## 11. 前端对接（admin-dev）：超管后台「保活进程 → 查看/操作画面」

**入口**（系统管理员已登录、`user.role === "admin"`）：

```
wss://<host>/api/admin/keepalive/<owner>/view?token=<管理员会话 token>
```

- `owner` = 保活列表里的 `owner`（= 设备 ID，形如 `"123456"`，做 URL 编码）。
- `token` = 登录后保存的同一个 Bearer token（localStorage 里的 `yy_token`，64 位 hex）；**参数名固定 `token`**。也支持：`Authorization: Bearer`（非浏览器）或子协议 `token.<token>`；浏览器里用 query 即可。
- **keepalive 列表先判断能力**：`GET /api/admin/keepalive` 的每项有 `state`、`mode`、`viewerPort`：
  - `state` 为 `starting`/`running` 且 `mode === "guacd"` 且 `viewerPort` 非 null → 可以点「查看」；
  - `viewerPort === null` 或 409 `viewer_not_ready` → 显示「画面加载中，请稍候重试」（可 1–2 秒后重试几次）；
  - `mode !== "guacd"` 或 409 `viewer_unsupported` → 按钮禁用/提示「该会话不支持画面查看」。

**使用 guacamole-common-js（`vendor-src/guacamole-common-js/all.min.js`）**：

```js
const base = (window.YANYU_BASE_PATH || '');                       // 根路径时为空串
const wsBase = location.origin.replace(/^http/, 'ws') + base;
const tunnelUrl = wsBase + '/api/admin/keepalive/' + encodeURIComponent(owner) + '/view?token=' + encodeURIComponent(token);
const tunnel = new Guacamole.WebSocketTunnel(tunnelUrl);           // 它会带子协议 "guacamole"
const client = new Guacamole.Client(tunnel);
const display = client.getDisplay();
const keyboard = new Guacamole.Keyboard(document);
const mouse = new Guacamole.Mouse(display.getElement());
displayContainer.appendChild(display.getElement());
client.connect('');                                                // 注意：必须传空串（或可信的附加参数）
```

- **common-js 的 WebSocketTunnel 会把 `tunnelURL + "?" + data` 直接当 WebSocket 地址**：`client.connect('')` 会在 URL 末尾再追加一个 `?`，于是最终是 `…view?token=<token>?`。服务端已对 token 末尾的 `?` 做了容错（截掉 `?`/`&` 之后的内容），所以直接这样用即可；**不要**自己用 URLSearchParams 把 token 再 encode 一遍（token 是 hex，无需编码）。若你传 `data` 非空，请保证它不包含会被误解的字符（服务端只取 token 的 `?` 之前部分）。
- 子协议：浏览器会带 `guacamole`；yanyud 转发给 keeper，keeper 回选 `guacamole`，yanyud 再把结果回给浏览器。
- **不需要 `/api/v1/auth/me` 先调**；token 直接放 query。握手被拒绝时（401/403/404/409/426/502）是普通 HTTP JSON 错误，浏览器的 `WebSocket` 会触发 `onerror`/`onclose`（拿不到 JSON body，只能看到 close；如需精确提示可在点「查看」前预检 `GET /api/admin/keepalive` 的 `viewerPort/state/mode`，或在 `tunnel.onerror` 里给出通用提示）。
- **画面加载中提示**：服务端**不发送自定义状态帧**（common-js 只认 Guacamole 指令）。建议前端：点「查看」后显示「画面加载中…」遮罩，等到第一次 `sync` 指令/首次 `display` 重绘完成再隐藏——可用 `client.onsync = function(){…}`（common-js 每个绘制帧结束都会回调；第一帧包含完整回放）或监听 `tunnel.oninstruction`（`opcode === "sync"`）。
- **指令方向**（都由 common-js 自动完成，无需手写）：
  - 服务端→浏览器（文本帧）：`size`、`img`（+ `blob`/`end` 流，按 stream index）、`png`/`jpeg`/`webp`、`rect`/`cfill`/`lfill`/`copy`/`transfer`/`cursor`/`start`/`move`/`line`/`arc`/`curve`/`cstroke`/`close`/`clip`/`push`/`pop`/`reset`/`set`/`shade`/`transform`/`nest`、`sync`、`clipboard` 等；**不会**下发 `audio`/`video` 指令（及其 blob），也不会下发 `args`/`ready`/`error`/`disconnect`（guacd 断开时 TCP 直接关闭，common-js 会走 `tunnel.onerror`/`onclose`）。
  - 浏览器→服务端（文本帧）：`key`、`mouse`、`size`、`sync`、`clipboard`、`nop`、`ack` 会被转发到 guacd（`Guacamole.Keyboard`/`Mouse` 会自动发 `key`/`mouse`，`Display` 的 `sync` 应答由 Client 自动发）；`disconnect`、`connect`、`args` 等被过滤；common-js 隧道自带的内部稳定性 ping（opcode 为空：`0.,4.ping,<ts>;`）由 keeper 原样回显给该查看者，不会发给 guacd。
- **多查看者**：同一 owner 可同时开多个查看者，都能收到画面与操作（输入都会生效）；任一查看者断开不影响保活会话与其他人。
- **会话结束**：管理员点「停止」保活（`POST /api/admin/keepalive/{owner}/stop`）或 keeper 退出 → 服务端关闭保活 → 查看者的 WebSocket 被关闭（`tunnel.onerror`/`client.onstatechange`），前端应清理 display 并回到列表。
- **资源清理**：`client.disconnect()`（会先发 `disconnect` 指令——已被 keeper 过滤，不会影响保活；然后关闭 WS）+ 移除 display 元素 + 解绑 Keyboard/Mouse 监听。
- 权限：任何 401/403 都说明当前 token 不是有效管理员会话；重新登录后再试。审计日志用 `GET /api/admin/logs?limit=50` 查看 `keepalive.view` / `keepalive.view_end`。
- 不要用 `tunnel.onerror` 的 message 区分 409/404（浏览器 WS 拿不到握手响应体）；需要精确文案请以「查看前预检列表 + 重试」为准，例如：`viewerPort === null` 时按钮显示「画面准备中」。

## 12. 本次未执行的事项

- 未 SSH 登录 VPS、未修改 `/etc/caddy/Caddyfile`、未启停/重启任何 VPS 服务、未上传文件、未改 DNS、未部署。
- 以上命令均为部署参考，由 lead 在用户确认后执行。
