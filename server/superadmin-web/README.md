# 妍宇远程 · 项目总后台（超级管理员后台）

纯静态页面：**无构建工具、无 npm 依赖、无外网 CDN**。浅色妍宇风格（视觉 token 对齐 `ui_mockup_mobile/style.css`，官方 logo + 书法体字标），原生 JS + `fetch`；保活进程的「查看 / 操作」查看器使用本地 vendored 的 **guacamole-common-js 1.5.4**。

- 负责人：admin-dev
- 本机目录：`server\superadmin-web\`
- 访问地址（定稿）：`https://remote.example.com/admin/`（根路径）
- 与「用户白名单后台」`/<username>/admin/` 完全分开；由 Go 后端 `yanyud` 通过 `/admin/` 静态托管（`web.go: serveSuperAdmin`，`index.html` 会被注入 `window.YANYU_BASE_PATH`）
- 本目录不负责部署（不改 VPS、不部署）

---

## 1. 目录结构

```
superadmin-web/
├─ index.html                    # 登录页 + 主界面（侧边导航：概览/用户/设备/保活进程/端口映射/白名单/软件版本/操作日志）
│                                #   + 重置密码弹窗 + 保活查看器全屏覆盖层 + 软件版本上传表单
├─ assets/
│  ├─ app.js                     # 全部交互逻辑（无依赖）：列表/操作/分页 + 保活查看器（guacamole-common-js）+ 版本上传/发布
│  ├─ style.css                  # 浅色妍宇风格、响应式 + 深色查看器外壳
│  ├─ logo.svg / favicon.svg     # 官方 logo / favicon（复制自 admin-web/assets）
│  ├─ MaShanZheng-Subset.ttf     # 书法字标字体（复制自 admin-web/assets）
│  └─ vendor/
│     └─ guacamole-common-js/
│        ├─ all.min.js           # 页面实际引用（Apache Guacamole 官方 guacamole-common-js 1.5.4）
│        ├─ all.js               # 同版本未压缩源码（便于排查）
│        └─ VENDOR.md            # 来源与许可说明（Apache-2.0）
├─ test/
│  ├─ admin-super.test.js        # 本地自测：本机静态服务器 + mock HTTP API + mock WS（guacd 指令流）+ puppeteer-core
│  └─ real-backend-smoke.js      # 可选：真实后端冒烟（启动本机 yanyud 二进制 + 临时数据目录）
├─ preview/
│  ├─ admin-super-viewer.png     # 保活查看器预览（已连接的 mock 画面，1366×900）
│  ├─ admin-super-releases.png   # 软件版本页预览（上传表单 + 版本列表，1366）
│  ├─ admin-super-desktop.png    # 桌面端预览（概览，1366×900）
│  ├─ admin-super-mobile.png     # 移动端预览（用户页卡片，390 宽 @2x）
│  ├─ test-report.json           # mock 自测报告
│  └─ smoke-report.json          # 真实后端冒烟记录
└─ README.md
```

> `test/`、`preview/`、`README.md`、`vendor-src/` 仅供开发验收；**部署时建议只拷贝 `index.html` 与 `assets/`**（后端的 `serveSuperAdmin` 会直接按目录提供文件，若整个目录上传，这些文件也会在 `/admin/test/...` 等路径可访问）。

![保活查看器预览](preview/admin-super-viewer.png)

![软件版本页预览](preview/admin-super-releases.png)

![桌面端概览预览](preview/admin-super-desktop.png)

![移动端用户页预览](preview/admin-super-mobile.png)

---

## 2. 接入方式与 BASE_PATH

- 静态资源全部**相对路径** `assets/...`；页面挂在 `/admin/`（后端对 `/admin` 无斜杠 301 到 `/admin/`）。
- **登录/自身接口**：`POST {BASE_PATH}/api/v1/auth/login`、`GET {BASE_PATH}/api/v1/auth/me`、`POST {BASE_PATH}/api/v1/auth/logout`。
- **管理接口**：`{BASE_PATH}/api/admin/...`（见第 3 节）。
- **保活查看 WebSocket**：`ws(s)://<location.host>{BASE_PATH}/api/admin/keepalive/<owner>/view?token=<yy_token>`（见 3.9）。
- `BASE_PATH` 解析（`assets/app.js` 启动时求值一次）：
  1. `window.YANYU_BASE_PATH` 是字符串时以其为准（**空串 `""` 也是明确的值** → 根路径部署，API = `/api/v1`、`/api/admin`）；两端多余 `/` 会被规范化。
  2. 未注入时从 `location.pathname` 推导：`/admin/` → `""`；`/yanyu/admin/` → `"/yanyu"`；`/a/b/admin/` → `"/a/b"`（也兼容 `/<user>/admin/` 形态）。
  3. 都不匹配 → `""`。
- 定稿为根路径：`BASE_PATH = ""`，管理接口即 `/api/admin/...`。
- 后端 `web.go` 已在返回 `index.html` 时于 `<head>` 注入 `window.YANYU_BASE_PATH`（根路径时为 `""`），`app.js` 为 `defer`，注入脚本早于它执行。**不注入也能正确推导**。
- **token**：存 `localStorage`，key 沿用 **`yy_token`**（与用户白名单后台同源共用）。**不读取** `localStorage.yy_api_base`。

### 登录与权限

- `POST /api/v1/auth/login` 成功后检查 `user.role === 'admin'`：不是 `admin` → 不保存 token，回登录页，内联 + toast 提示「无管理员权限」，不请求任何 `/api/admin/*`；是 `admin` → 保存 token → 主界面 → 概览。
- 刷新时先 `GET /api/v1/auth/me`：401 → 清 token 回登录页（toast「登录已过期，请重新登录」）；`role !== 'admin'` → 清 token 回登录页（toast「无管理员权限」）。
- 任何管理接口返回 **401** → 清 token、清空界面数据、关闭查看器、回登录页 + toast；403（如「需要超级管理员权限」「无管理员权限」）→ 只 toast 后端 message，不强制退出。
- 侧边栏底部显示当前管理员（首字母头像 + 用户名 + 「超级管理员」）+ 「退出登录」（`POST /api/v1/auth/logout`，成功与否都清本地状态）。
- 登录失败内联 + toast 显示后端 `message`。

---

## 3. 页面与接口（已对齐 backend 源码 `admin_api.go` / `admin_keepalive.go` / `wsview.go` / `releases_api.go`）

### 3.1 概览（nav: 概览）
- `GET /api/admin/overview` → 6 张统计卡：**用户总数、设备总数、在线设备、映射数、白名单数、运行中保活**；下方「最近注册用户」列表（`recentUsers`，最多 5 条：用户名、角色徽标、邮箱、注册时间，已禁用标「已禁用」）。
- 「运行中保活」取值：`overview.keepalive` 存在时直接用（后端当前实现为 `countActiveKeepalives()`：PID>0 的实例数，即 starting/running，信令不可用时为 0）；字段缺失时回退 `GET /api/admin/keepalive` 统计 `state === 'running'` 的数量；回退请求也失败时显示 `—`。
- **「运行中保活」统计卡可点击**（`→` 提示）→ 进入「保活进程」页；「查看全部用户」按钮 → 用户页。

### 3.2 用户（nav: 用户）
- `GET /api/admin/users?query=&page=&size=`（后端：`query` 模糊匹配用户名/邮箱；`page` 默认 1、`size` 默认 20、最大 100；返回 `{items,total}`，按注册时间倒序）。前端固定 `size=20`，`total > 20` 显示分页器「第 X / Y 页 · 每页 20 位」+ 上一页/下一页；搜索/清除重置第 1 页；删除后当前页为空时自动回退一页；数量文案用 `total`。
- 表格列：用户名、邮箱、角色（管理员 / 普通用户）、状态（正常 / 已禁用）、设备数、映射数、注册时间、最近登录、操作。
- 操作：**禁用/启用**（`POST /api/admin/users/{id}/disable|enable`，成功后 toast + 刷新当前页）；**重置密码**（弹窗输入新密码 + 确认，前端校验 8-64 位且两次一致 → `POST .../reset-password {password}` → 关闭弹窗、toast、刷新）；**删除**（两步确认 → `DELETE /api/admin/users/{id}` → toast + 刷新）；**自我保护**：当前登录账号行标「当前账号」，禁用/启用与删除按钮 `disabled` + title 提示，处理函数里也二次拦截（重置密码仍可用）。

### 3.3 设备（nav: 设备）
- `GET /api/admin/devices?query=` → 设备 ID、所属用户、名称、在线/离线、最近在线、rdpPort、操作；**解绑**（两步确认「确认解绑」→ `DELETE /api/admin/devices/{id}` → 刷新）；空状态「没有找到匹配的设备」/「还没有绑定设备」。

### 3.4 保活进程（nav: 保活进程）
- `GET /api/admin/keepalive` → `{items:[{owner, deviceId, deviceName, username, state, pid, mode, rdpPort, width, height, startedAt, lastSeen, message, viewerPort?}]}`（字段与 `admin_keepalive.go` 的 `adminKeepaliveItem` 对齐；`viewerPort` 为后端后加字段，前端暂不展示）。
- 表格列：用户名、设备 / owner（`deviceId` 主行；副行 `owner：…` + 有 `deviceName` 时「设备名：…」）、状态、PID、模式、rdpPort、分辨率（宽高 ≤ 0 显示 `—`）、启动时间（`startedAt` 为 Unix 毫秒，0 显示 `—`）、说明 / 最后信息（`message` 主行 + `lastSeen` 副行「最后心跳：时间」）、**操作**。
- 状态映射：`running` → 运行中（绿）、`starting` → 启动中（琥珀）、`stopped` → 已停止（灰）、`error/failed` → 异常（红）；其他值原样灰色显示，空值「未知」。
- 操作按钮：
  - **查看/操作**：每行都有；**仅 `running` / `starting` 可点**，其余状态禁用并 title「仅运行中或启动中的保活进程可以查看 / 操作」。
  - **停止**：仅 `running` 有 → 两步确认（「确认停止」）→ `POST /api/admin/keepalive/{owner}/stop`（无 body）→ toast + 刷新列表与数量文案。
- 工具栏显示「运行中 X · 共 Y 个」+「刷新」；空状态「还没有保活进程」；接口失败（如 502 信令不可用）显示后端 message + 「重试」。

### 3.5 端口映射（nav: 端口映射）
- `GET /api/admin/mappings?query=` → 用户名、别名、tunnelPort、targetPort、协议（HTTP/WS）、启用（已启用/已停用）、创建时间、操作；**删除**（两步确认 → `DELETE /api/admin/mappings/{id}` → 刷新）；空状态「没有找到匹配的端口映射」/「还没有端口映射」。

### 3.6 白名单（nav: 白名单）
- `GET /api/admin/whitelist?username=`（按用户名精确筛选，忽略大小写）→ 用户名、spec、note（空显示「未填写备注」）、创建时间、操作；**删除**（两步确认 → `DELETE /api/admin/whitelist/{id}` → 刷新）；空状态「没有找到该用户的白名单」/「还没有白名单规则」。

### 3.6.1 软件版本（nav: 软件版本）

> 已对齐 backend 源码 `backend/releases_api.go`（`GET/POST /api/admin/releases`、`PATCH/DELETE /api/admin/releases/{id}`、`GET /api/v1/update/latest?platform=&version=`、`GET /releases/<platform>/<filename>`）：列表项 `{id, platform, version, channel, notes, filename, size, sha256, published, mandatory, createdAt, publishedAt, downloadUrl}`；上传 multipart 字段 `platform, version, notes, published?, mandatory?, channel?, file`（`published`/`mandatory` 前端固定发送 `'true'`/`'false'`；`channel` 前端不发送，由后端默认 `stable`）；`PATCH` 接受 `{published?, notes?, mandatory?}`（至少一个字段）；`update/latest` 返回最新已发布（stable）版本的 `mandatory`（无更新/非强制时为 `false`）；版本号必须是语义化版本（`major.minor.patch[-pre][+build]`，可带 `v` 前缀）。

- **列表**：`GET /api/admin/releases` → `{items:[{id, platform, version, channel, notes, filename, size, sha256, published, mandatory, createdAt, publishedAt, downloadUrl}]}`。
  - 表格列：平台（Windows / Android 徽标）、版本（+ channel 徽标，如 stable/beta）、大小（人类可读，如 `23.5 MB`/`39.3 MB`）、SHA-256（显示前 12 位，`title` 为完整 sha）、状态（已发布 绿 / 草稿 灰；`mandatory===true` 时追加醒目珊瑚红渐变「强制」徽标 `.badge--mandatory`（白字 + 轻光晕，title「强制更新：客户端必须更新后才能继续使用」）；已发布时副行显示发布时间）、说明（空显示 `—`）、创建时间、操作。
  - 工具栏右侧：「共 N 个版本 · 已发布 M」+「刷新」；加载失败显示后端 message + 重试；空状态「还没有发布任何版本」。
- **操作**（每行）：
  - **发布 / 撤回**：草稿行按钮「发布」→ `PATCH /api/admin/releases/{id}` `{published:true}`；已发布行按钮「撤回」→ `{published:false}`；成功后 toast（「已发布版本 1.4.7」/「已撤回版本 1.4.6」）+ 重新拉取列表（徽标/按钮/计数同步）。
  - **设为强制 / 取消强制**：`mandatory===true` 时按钮为「取消强制」（点击 `PATCH {mandatory:false}`），否则为「设为强制」（点击 `PATCH {mandatory:true}`），请求体只带 `mandatory`（不带 published/notes）；成功后 toast（「已设为强制更新：1.4.7」/「已取消强制更新：1.4.6」）+ 重新拉取列表（「强制」徽标出现/消失、按钮文案切换）。草稿/非 stable 版本也能打强制标记（是否生效由后端 `update/latest` 决定：只取已发布且 stable 的最新版本，`hasUpdate=false` 时 `mandatory` 恒为 false）。
  - **删除**：两步确认（第一次点击变「确认删除」，3.5 秒内再点一次才发 `DELETE /api/admin/releases/{id}`；点别处/Esc 取消）→ toast「已删除版本 x」+ 刷新。
  - **复制下载地址**：`<origin><BASE_PATH>/releases/<platform>/<filename>`（platform/filename 做 URL 编码，域名/前缀取当前页面）；点击用 `navigator.clipboard`（不可用降级 `execCommand('copy')`）复制，toast「下载地址已复制」。
- **上传新版本**（表单）：
  - 字段：平台下拉（`windows` / `android`）、版本号（如 `1.4.6`）、更新说明（选填 `notes`，textarea）、文件（`accept=".zip,.apk"`，提示 ≤ 300MB）、复选框「上传后立即发布（取消勾选 = 保存为草稿）」、复选框「强制更新（客户端必须更新后才能继续使用）」（默认不勾选）、提交按钮（随发布复选框在「上传并发布」/「上传为草稿」间切换）。
  - 提交 → `POST /api/admin/releases`，**`multipart/form-data` 的 `FormData`**：`platform`、`version`、`notes`、`published`（`'true'`/`'false'`）、`mandatory`（`'true'`/`'false'`）、`file`（原始文件与文件名）。用 `XMLHttpRequest` 发送以便拿到进度；`Authorization: Bearer <yy_token>` 由脚本手动加，**不设置 Content-Type**（浏览器自动带 `multipart/form-data; boundary=...`）。
  - 前端校验（与后端 `normalizeSemver`/上传校验一致）：版本号必须是语义化版本 `major.minor.patch[-pre][+build]`（可带前导 v，例如 `1.4.6` / `1.4.6-beta.1`）；必须选文件；仅 `.zip`/`.apk`；Windows 只能 `.zip`、Android 只能 `.apk`；文件 > 300MB 拦截并提示「文件超过 300MB 上限…」。校验失败不发请求，内联 + toast 提示并高亮字段。
  - 后端另有：文件名 ASCII 安全化（非 `[A-Za-z0-9._-]` 折叠为 `_`）、同名文件 409「该平台下已存在同名安装包文件，请重命名后上传」、`notes` ≤ 4000 字符等——这些以后端为准，失败时 toast 显示后端 `message`。
  - 下载地址优先使用后端 `releaseView.downloadUrl`（带 YANYU_BASE_PATH 的相对路径 + 当前 origin），缺失时按 `<origin><BASE_PATH>/releases/<platform>/<filename>` 计算；草稿行「复制下载地址」按钮带提示「草稿：发布后下载地址才可用」（后端下载接口只服务已发布记录，未发布返回 404）。列表按后端顺序（platform 升序、同平台 createdAt 倒序）原样展示。
  - 上传中：显示进度条 + 百分比（`xhr.upload.onprogress`）、按钮禁用并显示「上传中…」、其余表单控件禁用；成功 → 隐藏进度条、重置表单、toast「版本已上传：1.5.0（已发布）/（草稿）」、`GET /api/admin/releases` 刷新列表；失败 → 进度条隐藏、控件恢复可用、内联 + toast 显示后端 `message`（输入保留便于重试）；401 → 回登录页；登出/会话过期时中止未完成的上传。
  - 上传后的文件对外地址是 `<origin><BASE_PATH>/releases/<platform>/<filename>`；客户端检查更新走 `GET /api/v1/update/latest?platform=&version=`（面板副标题也有说明）；该接口返回 `hasUpdate/version/notes/downloadUrl/sha256/size/publishedAt/mandatory`，`mandatory` 为 true 时客户端必须更新后才能继续使用。

### 3.7 操作日志（nav: 操作日志）
- `GET /api/admin/logs?limit=100` → 时间、操作人、动作、对象、详情。动作原样显示，如 `user.disable` / `user.enable` / `user.reset_password` / `user.delete` / `device.delete` / `mapping.delete` / `whitelist.delete` / `keepalive.stop`；后端查看器还会写入 `keepalive.view`、`keepalive.view_end`。

### 3.8 通用交互
- 成功/失败操作都用 toast（右下角；失败 6s / 成功 3.6s 自动消失、可点击关闭）；不同接口错误会合并显示。
- 增删改成功后重新请求对应列表；搜索/筛选保留状态；401 统一回登录页；列表有加载中/失败（后端 message + 重试）/空状态。
- 响应式：>900px 左侧固定侧边栏；≤900px 变顶部两行（品牌 + 当前管理员 + 退出登录；导航横向可滚动）；≤760px 表格转卡片；390px 宽无页面横向溢出。
- 可访问性：label 关联、错误 `role="alert"`、toast `aria-live`、导航 `aria-current`、可见 focus 环、`prefers-reduced-motion` 降级。
- 安全：所有后端数据渲染前 HTML 转义；token 只存 `localStorage.yy_token`，请求带 `Authorization: Bearer <token>`。

### 3.9 保活查看器（「查看 / 操作」→ 全屏覆盖层，guacamole-common-js 1.5.4）

**依赖**：`assets/vendor/guacamole-common-js/all.min.js`（Apache Guacamole 官方 **guacamole-common-js 1.5.4**，**Apache License 2.0**；由本地 `vendor-src/guacamole-common-js/` 复制，未改第三方代码；`all.js` 为同版本未压缩源码；许可声明保留在文件头，说明见 `assets/vendor/guacamole-common-js/VENDOR.md`）。页面用相对路径 `<script defer>` 加载，**无 CDN**。

**打开条件**：`state` 为 `running` 或 `starting`（按钮才可点）；`mode` 存在且不是 `guacd`（例如 `xfreerdp`）时后端不支持画面查看（`wsview.go` 返回 409 `viewer_unsupported`），前端**不发起 WS**，直接在看查看器内显示「无法查看该保活会话：该保活会话没有可查看的画面（仅 guacd 模式支持）。当前模式：<mode>」+ 重试按钮。

**WebSocket 地址**（token 来自 `localStorage.yy_token`）：
```
ws(s)://<location.host>{BASE_PATH}/api/admin/keepalive/<owner>/view?token=<yy_token>
```
- 协议随页面：https → `wss://`，http → `ws://`；`owner`、`token` 做 `encodeURIComponent`；子协议固定为 `guacamole`（WebSocketTunnel 行为，后端会转发给 keeper）。
- 实现说明：`Guacamole.WebSocketTunnel.connect(data)` 会用 `tunnelURL + '?' + data` 打开 WebSocket；因此代码里 tunnelURL **不带查询串**，把 `token=<yy_token>` 作为 `client.connect('token=...')` 的 data 传入，最终 URL 正好是上面的约定格式（不会出现 `connect('')` 导致的尾部多余 `?`；后端 `wsview.go` 也做了截掉 `?`/`&` 之后内容的容错，两种写法都兼容）。
- 鉴权：后端 `wsview.go` 要求 query `token` 为未禁用且 `role=admin` 的会话 token，并校验 owner 在 xk-signal 有 `starting/running` 的 `guacd` 会话且 keeper 的 viewer 端口已就绪；否则 HTTP 401/403/404/409/426 拒绝升级。浏览器 WebSocket 握手失败拿不到 JSON 响应体（浏览器只给 1006），前端用中文兜底文案（Guacamole 状态码 0x0207 等）提示，并提供「重试」。

**查看器结构（全屏覆盖层 `#viewerOverlay`）**：
- 标题栏：`owner · 用户名`（或「未绑定用户」）、副行「设备名 · 设备 ID · 模式 · rdpPort」、状态徽标（运行中/启动中…）、连接状态（正在连接… / 等待远程画面… / 已连接 / 连接失败 / 已断开）带颜色指示点、底部 `owner：… · 设备 …`；
- 按钮：**实际大小/适应窗口**（在 1:1 与自适应缩放间切换）、**全屏 / 退出全屏**（`requestFullscreen`，`fullscreenchange` 同步按钮）、**重连**（重建连接）、**断开查看并关闭**；
- 画面区：`#viewerCanvas` 可滚动容器，`#viewerStage` 内居中；未连接/失败时显示状态遮罩（转圈 + 中文标题/说明 + 「重试」按钮）；失败态保留「断开查看并关闭」。

**guacamole-common-js 用法要点**：
```js
var tunnel = new Guacamole.WebSocketTunnel(wsBase);           // 不含 ?token
var client = new Guacamole.Client(tunnel);
var display = client.getDisplay();                            // 与 Client 绑定的 Display（必须用它才能收到绘制）
host.appendChild(display.getElement());
display.scale(scale);                                         // 自适应：min(可用宽/显示宽, 可用高/显示高, 1)；实际大小 = 1
display.onresize = applyScale;                                // size 指令到达后重新计算
var mouse = new Guacamole.Mouse(display.getElement());        // 旧式 onmousedown/onmouseup/onmousemove 回调
mouse.onmousedown = mouse.onmouseup = mouse.onmousemove = function (state) {
  client.sendMouseState(state, true);                         // 第二参数 true：按 display.getScale() 换算远端坐标
};
var keyboard = new Guacamole.Keyboard(host);                  // host 为 tabindex=0 的可聚焦容器
keyboard.onkeydown = function (keysym) { client.sendKeyEvent(1, keysym); return false; };
keyboard.onkeyup = function (keysym) { client.sendKeyEvent(0, keysym); };
client.connect('token=' + encodeURIComponent(token));
```
- `tunnel.onerror` / `client.onerror`（`Guacamole.Status`，`code`/`message`）→ 查看器内中文错误 + 重试；`client.onstatechange`（0 IDLE / 1 CONNECTING / 2 WAITING / 3 CONNECTED / 4 DISCONNECTING / 5 DISCONNECTED）：首个 `sync` 后变为 CONNECTED → 连接状态「已连接」、隐藏遮罩、重新应用缩放并聚焦画面。
- 鼠标：左键/右键/拖动/滚轮均由 `Guacamole.Mouse` 转为状态（滚轮 → up/down 按键状态）经 `client.sendMouseState` 发送；键盘：聚焦画面容器后 `Guacamole.Keyboard` 捕获按键（返回 false 阻止浏览器默认行为）经 `client.sendKeyEvent` 发送。
- **关闭清理**：置 `manualClose` 抑制回调 → 清空键盘/鼠标回调 → 置空 `client.onstatechange/onerror`、`tunnel.onerror`、`display.onresize` → `client.disconnect()`、`tunnel.disconnect()` → 清空 `#viewerCanvas`（可聚焦 host 与监听器随元素移除）→ 隐藏覆盖层、移除 `body.viewer-open`、若在查看器全屏则退出全屏 → 递增 session 使旧异步回调失效。关闭后列表页保持原状态、操作不受影响。
- 登出 / 会话过期 / 401 时也会自动关闭查看器并释放连接。

---

## 4. 本地运行 / 自测

- **构建：不需要**。把 `index.html` 与 `assets/` 交给 Go 后端 `/admin/` 托管即可（后端自动注入 `window.YANYU_BASE_PATH`）。
- **mock 自测（主）**：
  ```powershell
  & "C:\Program Files\nodejs\node.exe" server\superadmin-web\test\admin-super.test.js
  ```
  - 依赖本机 Chrome `C:\Program Files\Google\Chrome\Application\chrome.exe`、`/path/to/node_modules\puppeteer-core@26.3.0`，以及 `/path/to/node_modules\ws@8`（可用 `CHROME_PATH` / `PUPPETEER_CORE_PATH` / `WS_MODULE_PATH` 覆盖）。
  - 脚本只在 `127.0.0.1` 随机端口起临时 HTTP + WS 服务：静态页面挂在 `/admin/`；`page.setRequestInterception(true)` 拦截 `/api/v1/*`、`/api/admin/*` 返回假数据（WebSocket 握手按 resourceType=websocket 放行给本地 ws 服务）。
  - **mock WS**（`/api/admin/keepalive/<owner>/view?token=...`，子协议 `guacamole`）：校验 token 必须等于当前管理员 token，否则 401 拒绝升级；对 `lkx-owner-1` 发送 guacamole 指令流 `size(0,1920,1080)` → `rect(0,100,100,300,200)` → `cfill(7,0,0,200,0,255)`（绿色）→ `sync(5)`；对 `lkx-owner-2` 握手成功后主动 `close(1000, '模拟后端失败：保活会话不可用')` 模拟失败；记录收到的客户端指令（鼠标/键盘/sync/ping）。
  - mock 账号：管理员 `admin / AdminPass!23`；普通用户 `lxk / UserPass!23`。
  - **版本上传 mock**：`POST /api/admin/releases` 的 multipart 请求不走 Fetch 拦截（Puppeteer 拦截拿不到 multipart body），而是 `request.continue()` 放行到本地 HTTP 服务：由服务端读取原始 body、按 boundary 解析出 `platform/version/notes/published/file`（记录到 `mock.requests`）、校验 Authorization 与字段/平台扩展名，再按 `mock.releaseUploadDelayMs` 延迟返回 201 或 500（`mock.failNextReleaseUpload`），用于验证「上传中…」状态、FormData 字段与失败 toast。
  - 输出：`preview/test-report.json`、`preview/admin-super-viewer.png`、`preview/admin-super-releases.png`、`preview/admin-super-desktop.png`、`preview/admin-super-mobile.png`；退出码 0 表示全部断言通过。
  - 备注：Puppeteer 26 切换 `isMobile` 时会自动 reload 页面，脚本已等待用保存的 token 恢复登录后再继续。
- **真实后端冒烟（可选，本机）**：
  ```powershell
  & "C:\Program Files\nodejs\node.exe" server\superadmin-web\test\real-backend-smoke.js
  ```
  - 使用本机 `server/backend\yanyud.exe`（可用 `YANYU_BACKEND_EXE` 覆盖），在 `%TEMP%` 建临时数据目录、随机回环端口启动两次（注册 `itadmin/ituser/itbob` → `YANYU_ADMIN_USERS=itadmin` 提升超管），通过真实 `/admin/` 页面走登录/非管理员/概览/用户/搜索/映射/白名单删除/日志/保活错误态；另外用真实 HTTP 做软件版本上传（multipart）、列表、发布、下载、更新检查、删除，并在真实页面打开「软件版本」页确认记录渲染；`YANYU_SIGNAL_URL` 指向不可达地址（不触碰任何远端服务）。本机没有 xk-signal/keeper，所以真实查看器（WS 画面）与真实保活列表未包含在冒烟中（保活页只验证了信令不可用时的错误态）。

---

## 5. 最近一次自测结果（2026-12-28）

### 5.1 mock 自测（`test/admin-super.test.js`）
- **176 / 176 断言通过，0 失败，退出码 0**；`jsErrors = []`；3 条浏览器对预期 4xx 响应的资源提示已归类排除。
- 原有覆盖（136 项）全部保留：登录/非管理员/概览/用户分页与操作/设备/映射/白名单/保活列表与停止/日志/退出/401/移动端等。
- 本轮「软件版本」（含 **强制更新 mandatory**）新增覆盖（+40 项）：
  - 导航 8 项（含软件版本，位于白名单与操作日志之间）、标题「软件版本」、导航高亮；`GET /api/admin/releases` 带 Bearer；表格 8 列；
  - 列表渲染 2 行：Android 草稿（mandatory=false：Android / 1.4.7 / beta / 39.3 MB / `f0e1d2c3b4a5` / 草稿 / 无「强制」徽标 / 说明 / 创建时间 / 操作 = 发布+设为强制+复制下载地址+删除）；Windows 已发布（mandatory=true：Windows / 1.4.6 / stable / 23.5 MB / `a1b2c3d4e5f6` / 已发布 + 醒目「强制」徽标 + 发布于时间 / 撤回+取消强制+复制下载地址+删除）；文案「共 2 个版本 · 已发布 1」；
  - 下载地址按钮 `data-url` = `<origin>/releases/windows/YanYuRemote-1.4.6-win.zip`、`<origin>/releases/android/YanYuRemote-1.4.7-beta.apk`；点击复制 → toast「下载地址已复制」+ 剪贴板内容一致；
  - 发布草稿 → `PATCH /api/admin/releases/rel_2 {published:true}` + 刷新为「已发布 / 撤回」+ 计数「已发布 2」+ toast；撤回已发布 → `PATCH rel_1 {published:false}` +「草稿 / 发布」+「已发布 1」+ toast；
  - **设为强制**：点击 1.4.7 行「设为强制」→ `PATCH /api/admin/releases/rel_2 {mandatory:true}`（请求体只含 mandatory，不带 published/notes）+ Bearer；刷新后 `.badge--mandatory` 文本「强制」且为渐变背景（醒目色）+ 按钮变「取消强制」+ toast「已设为强制更新：1.4.7」；
  - **取消强制**：点击 1.4.6 行「取消强制」→ `PATCH /api/admin/releases/rel_1 {mandatory:false}`（只含 mandatory）；刷新后无「强制」徽标 + 按钮变「设为强制」+ toast「已取消强制更新：1.4.6」；
  - 上传表单默认值（platform=windows、勾选发布、**未勾选「强制更新（客户端必须更新后才能继续使用）」**、按钮「上传并发布」、面板含 300MB、`/releases/`、`/api/v1/update/latest` 说明）；
  - 校验：版本号空 / 非语义化版本 `1.4`（提示「请输入语义化版本号」）/ `.txt` 文件 / windows 配 `.apk` / 超过 300MB（DataTransfer 伪造 301MB 文件）均被前端拦截且不发 POST；
  - 上传并发布（Android `.apk`，延迟 800ms 模拟）：上传中状态（进度条显示、百分比、按钮禁用「上传中…」、控件含强制更新复选框禁用）；请求为 `multipart/form-data; boundary=...`（未手动设 Content-Type）+ Bearer；解析出的 FormData 字段 `platform=android, version=1.5.0, notes=新增保活画面查看, published=true, mandatory=false, file=YanYuRemote-1.5.0.apk`（内容/大小一致）；成功 → toast、新行置顶显示 Android/1.5.0/sha 前 12 位与文件 SHA-256 一致/已发布/无强制徽标/说明/下载地址 `/releases/android/YanYuRemote-1.5.0.apk`/按钮「撤回」「设为强制」、进度条隐藏、表单重置、计数「共 3 个版本 · 已发布 2」；
  - 上传为草稿（Windows `.zip`）：取消勾选发布后按钮变「上传为草稿」；再勾选「强制更新」后按钮/发布勾选不受影响；FormData `published=false`、**`mandatory=true`**、`platform=windows`；新行「草稿 + 强制徽标 + 发布按钮 + 取消强制按钮」；成功后表单重置（强制复选框回到未勾选、发布复选框回到勾选）；计数「共 4 个版本 · 已发布 2」；
  - 上传失败（mock 返回 500「磁盘空间不足，上传失败」）：内联 + 错误 toast 显示后端 message，列表保持 4 行，进度条隐藏、控件恢复可用、输入保留；
  - 删除草稿（两步确认）：第一次点击不发 DELETE、显示「确认删除」；确认后 `DELETE /api/admin/releases/rel_102` 带 Bearer → 列表 3 行、1.5.1 行消失、toast「已删除版本 1.5.1」；
  - 空状态：`mock.releases=[]` + 刷新 →「还没有发布任何版本」+ 文案「共 0 个版本 · 已发布 0」；恢复后 3 行；
  - 输出预览图 `preview/admin-super-releases.png`（1366，含强制徽标）。
- 本轮保活查看器新增覆盖：
  - guacamole-common-js 经本地 `assets/vendor/.../all.min.js` 加载（API 1.5.4，WebSocketTunnel/Client/Display/Mouse/Keyboard 齐全，无 CDN）；
  - 「查看/操作」按钮：running、starting 可点，stopped 禁用并带中文 title；
  - 打开查看器：标题栏 owner、用户名、设备名/模式/rdpPort、状态徽标「运行中」、footer owner；`body.viewer-open`；等待「已连接」+ 遮罩隐藏；
  - **WS 请求断言**：path `/api/admin/keepalive/lkx-owner-1/view`、query `token=<管理员 token>`、子协议 `guacamole`；
  - **画面断言**：Display 收到 `size`（逻辑 1920×1080；内部 canvas 自 1920×1088，64 对齐）、`rect+cfill` 绘制后像素为绿色且 alpha=255；fit 模式 bounds 宽度 < 1920 且 ≤ 视口，scale ∈ (0,1)；
  - 缩放按钮：实际大小 → bounds 1920×1080、按钮变「适应窗口」；再点 → 回到 fit、按钮变「实际大小」；
  - 全屏：headless 下成功进入全屏（`document.fullscreenElement = viewerOverlay`）、按钮变「退出全屏」，再点退出恢复「全屏」（环境不允许时只验证按钮可点不报错）；
  - 鼠标/键盘：点击画面后焦点在 `viewer-display`；mock WS 收到 `.mouse,`（点击/移动/滚轮）与 `.key,`（KeyA 按下/抬起）指令；Client 回发 `.sync,`；
  - 重连：旧 WS 关闭、新 WS 连接（token 正确）、重新回到「已连接」；
  - 关闭清理：overlay 隐藏、移除 `viewer-open`、画面容器清空，client/tunnel/mouse/keyboard 置空、host 移出 DOM、WS close 记录、列表仍有 3 行可用；
  - 失败态：starting 会话被服务端关闭 → 查看器内「连接失败」+ 原因「模拟后端失败…」+ 重试按钮 + 连接状态「连接失败」；点重试再次发起 WS 且仍显示错误；失败态可「断开查看并关闭」；
  - 非 guacd 模式（临时把 lkx-owner-2 的 mode 改成 xfreerdp 并刷新）：点击查看不发起 WS，直接显示「无法查看该保活会话…仅 guacd 模式支持…当前模式：xfreerdp」+ 重试按钮；恢复后列表正常；
  - 概览「运行中保活」卡片可点击进入保活进程页。

### 5.2 真实后端冒烟（`test/real-backend-smoke.js`，可选）
- **30 / 30 通过，0 失败**（当前 `backend/` 源码构建的 `yanyud.exe` + 临时数据目录）：注册/登录/role/403、`/admin/` 托管与 `YANYU_BASE_PATH=""`、非管理员登录提示、概览、用户/搜索/自我保护、映射、白名单删除、保活接口（信令不可用）错误态、日志、0 JS 报错。
- 软件版本真实后端验证（11 项）：以 `itadmin` token 用 `multipart/form-data` 上传 Android `9.9.9`（草稿，`mandatory=true`）→ 201 且 item 含 `filename/size/sha256/published=false/mandatory=true/channel=stable/downloadUrl`；`GET /api/admin/releases` 含新版本；草稿下载 404；`PATCH {published:true}` → 200 且 published=true；发布后 `GET /releases/android/YanYuRemote-9.9.9.apk` 可下载且内容/`sha256` 一致；`GET /api/v1/update/latest?platform=android&version=1.0.0` → `hasUpdate=true, version=9.9.9, downloadUrl` 正确且 `mandatory=true`；`PATCH {mandatory:false}` → item.mandatory=false 且 update/latest 同步 false；`PATCH {mandatory:true}` → item.mandatory=true 且列表回读 true；真实页面「软件版本」页渲染该版本（Android / 9.9.9 / 已发布 / `downloadUrl` 一致 / 出现「强制」徽标 + 按钮「取消强制」）；`DELETE` → `{ok:true}`；删除后下载 404。
- **构建提示**：本机 `backend/yanyud.exe` 若是旧构建（早于 `releases_api.go` 加 `mandatory`），上传/`PATCH {mandatory}` 相关 5 项断言会失败（旧版 PATCH 只认 published/notes）；此时用当前 `backend/` 源码重新构建 exe（或 `YANYU_BACKEND_EXE` 指向新构建）后重跑即可。本轮用当前源码临时构建（输出到 `%TEMP%`，未改 `backend/` 目录与现成 exe）验证为 30/30。
- 真实查看器的 WS 画面需要 xk-signal/keeper（`/signal/internal/keepalive/view` + keeper 画面端口）就绪，本机不可用，未在冒烟中覆盖。

---

## 6. 与约定 / 后端的差异与风险点

1. **用户列表分页**：backend `admin_api.go` 的 `GET /api/admin/users` 支持 `page`（默认 1）与 `size`（默认 20，最大 100）并返回 `total`；前端已按 `?query=&page=&size=20` 请求并做了分页器。
2. **保活字段**：后端 `adminKeepaliveItem` 比最初约定多 `deviceName`、`viewerPort`（前端展示 deviceName；viewerPort 暂不展示）；`startedAt` 为 **Unix 毫秒**（0 → `—`）；`pid/mode/rdpPort` 可为 `null`，`width/height` 可为 0；`state` 为 `running/starting/stopped`。
3. **概览 `keepalive` 语义**：后端 `countActiveKeepalives()` 统计 PID>0（starting + running）；前端优先直接显示 `overview.keepalive`，仅字段缺失时回退 running 计数。
4. **查看器 WS 接口已由 backend 实现（`backend/wsview.go`）**：`GET /api/admin/keepalive/{owner}/view?token=<admin token>` 升级 WebSocket → 字节级透传 keeper 画面流；query 参数名 `token`；**仅 `guacd` 模式、`starting/running`、viewer 端口就绪** 才允许；非 guacd 返回 409 `viewer_unsupported`、未就绪 409 `viewer_not_ready`、未运行/不存在 404、非管理员 403、token 无效 401、非升级请求 426。成功升级后写 `keepalive.view` / `keepalive.view_end` 日志。
5. **WebSocket 握手失败的错误可见性**：浏览器拿不到 401/403/404/409/426 的 JSON 响应体（common-js 只能得到 WebSocket 1006 → Guacamole 状态 0x0207）。前端已把非 guacd 模式提前拦成中文提示，并为常见 Guacamole 状态码提供中文兜底（0x0207「无法连接到保活画面服务（会话可能未运行、画面尚未就绪，或没有查看权限）」等）；若需展示后端精确 message，需要后端在可升级后的首条 `error` 指令里下发（或提供 HTTP 探测接口）。
6. **`WebSocketTunnel.connect(data)` 会追加 `?`**：本实现把 `token=` 作为 data 传入（最终 URL 无多余 `?`）；后端也兼容 `connect('')` 多出的尾部 `?`。如果 backend 以后改成别的鉴权方式（如 `token.<token>` 子协议），需同步改 `viewerTokenQuery()`/连接方式（README 本节为准）。
7. **`yy_token` 共用**：普通用户 token 打开 `/admin/` 或超管登录页用普通账号登录会清掉 `yy_token`（同源 `/<user>/admin/` 需重新登录）；查看器 URL 里的 token 来自同一个 `yy_token`。
8. **未接入真实 xk-signal/keeper 画面流联调**：查看器用 mock WS（真实 guacamole 指令流）验证了连接、画面渲染、鼠标/键盘指令、缩放、全屏、重连、清理与失败重试；真实链路（guacd 指令流、画面分辨率、输入效果）需要 lead 部署后配合 xk-signal/keeper 上机验证。
9. **静态目录暴露范围**：后端 `serveSuperAdmin` 直接按目录提供文件；若把整个 `superadmin-web` 拷到 `/opt/yanyu/superadmin-web`，`test/`、`preview/`、`vendor-src/`、`README.md` 也会在 `/admin/...` 下可访问。**建议部署只拷贝 `index.html` 与 `assets/`**。
10. 登录页不提供注册；删除/停止为界面两步确认；查看器关闭按钮是唯一退出方式（Esc 在画面聚焦时被转发给远程会话）；前端不做跨标签页登录态同步与 token 自动续期。
11. 依赖本机 Chrome、`puppeteer-core`、`ws` 仅用于自测脚本；站点运行时依赖只有本地 vendored 的 guacamole-common-js（Apache-2.0）。
12. **软件版本接口（含 `mandatory` 强制更新）已由 backend 实现并与本页对齐**（`backend/releases_api.go`，字段/动作见 §3.6.1）：mock 自测按同一契约构造；真实后端冒烟已覆盖 API 上传（multipart，带 `mandatory`）/列表/草稿 404/发布/下载/更新检查（`mandatory` 随 PATCH 切换同步）/PATCH `{mandatory}`/删除 与真实页面渲染「强制」徽标（见 §5.2）。真实页面上的「点按钮上传大文件 + XHR 进度条」未在冒烟里跑（上传走 API 验证），部署前建议用浏览器真实上传一次大文件确认进度条与耗时。**注意**：真实冒烟依赖包含 `mandatory` 的后端构建；`backend/yanyud.exe` 旧构建会缺该字段/拒绝 `PATCH {mandatory}`（见 §5.2 构建提示）。
12.1 **强制更新的语义**由后端 `GET /api/v1/update/latest` 决定：只看 `published==true && channel=='stable'` 的最新版本，`hasUpdate=true` 时返回该版本的 `mandatory`，否则恒为 `false`。因此草稿或 beta 版本上的「强制」标记在页面上会显示徽标、但不会影响客户端检查更新；后端 PATCH 允许单独改 `mandatory`（不改 published/notes）。强制更新时客户端必须更新后才能继续使用（客户端行为由客户端实现）。
13. **前端校验与后端对齐**：版本号语义化校验 `isValidReleaseVersion()` 镜像 `normalizeSemver`（三段数字、可带 v 前缀 / `-pre` / `+build`、数字段 ≤ 9 位）；平台与扩展名强绑定（windows↔.zip、android↔.apk）；文件 ≤ 300MB；`notes` 前端只做 `trim()` 与 `maxlength=2000`（后端允许 4000 字符，如需更长可调大），`channel` 不在表单中（后端默认 stable / 或后端以后加编辑）；上传文件名由后端 ASCII 安全化，页面显示/复制的是后端返回的 `filename`/`downloadUrl`。
14. **上传实现细节**：使用 `XMLHttpRequest`（`xhr.upload.onprogress` 进度）而非 fetch；手动只加了 `Authorization`，Content-Type 由浏览器自动生成 boundary；非 2xx 时解析响应 JSON 的 `message`（401 回登录页）；登出/会话过期会 abort 未完成的上传。后端 413（`payload_too_large`）等也会以 message 形式展示。
