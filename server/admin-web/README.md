# 妍宇远程 · 白名单后台（admin-web）

纯静态页面：**无构建工具、无 npm 依赖、无外网 CDN**。浅色妍宇风格（视觉 token 对齐 `Android UI 风格稿`），原生 JS + `fetch`。

- 负责人：admin-dev
- 本机目录：`server\admin-web\`
- **定稿部署（2026-12-28）**：`https://remote.example.com` **根路径**，无 `/yanyu` 前缀：
  - 管理后台：`https://remote.example.com/<username>/admin/`
  - API：`https://remote.example.com/api/v1/...`
  - 映射访问：`https://remote.example.com/<username>/<alias>/`
- 页面上线后由 Go 后端 `yanyud` 以静态文件方式托管（**本目录不负责部署**，不改 VPS）。

---

## 1. 目录结构

```
admin-web/
├─ index.html                 # 登录页 + 主界面（单页，两个视图）
├─ assets/
│  ├─ app.js                  # 全部交互逻辑（无依赖）
│  ├─ style.css               # 浅色妍宇风格样式（响应式）
│  ├─ logo.svg                # 官方 logo（复制自 ui_mockup_mobile/brand/logo.svg）
│  ├─ favicon.svg             # 官方 favicon（复制自 ui_mockup_mobile/brand/favicon.svg）
│  └─ MaShanZheng-Subset.ttf  # 书法字标字体（复制自 docs/MaShanZheng-Subset.ttf）
├─ test/
│  └─ admin.test.js           # 本地自测：本机静态服务器 + mock API + puppeteer-core
├─ preview/
│  ├─ admin-main-desktop.png  # 自测截图（1366 宽）
│  ├─ admin-main-mobile.png   # 自测截图（390 宽 @2x）
│  └─ test-report.json        # 最近一次自测报告（断言、请求记录、JS 报错）
└─ README.md
```

> `test/`、`preview/`、`README.md` 仅用于开发与验收；**后端托管时不要把这三个路径当静态文件对外暴露**。建议 `go:embed` 只嵌入 `index.html` 与 `assets/`。

---

## 2. 部署前缀、API 基址与展示地址（与 backend-dev 对齐，定稿为根路径）

| 部署方式 | 页面地址 | 推导前缀 | API 基址 | 展示的访问地址 |
|---|---|---|---|---|
| **根路径（定稿）** | `https://remote.example.com/<username>/admin/` | `""` | `/api/v1` | `https://remote.example.com/<username>/admin/`、`https://remote.example.com/<username>/<alias>/` |
| 带前缀（兼容保留，将来若用） | `https://host/yanyu/<username>/admin/` | `/yanyu` | `/yanyu/api/v1` | `https://host/yanyu/<username>/admin/`、`.../yanyu/<username>/<alias>/` |

`BASE_PATH` 在 `assets/app.js` 启动时求值一次：

1. **后端注入优先**：`window.YANYU_BASE_PATH` 是字符串时以它为准（**空串 `""` 也是明确的值**，表示根路径部署 → API = `/api/v1`；`"/yanyu"` → `/yanyu/api/v1`）。两端多余的 `/` 会被规范化（`"/yanyu/"` → `"/yanyu"`，`"/"` → `""`）。
   - 该变量需要在 `assets/app.js` 执行之前就绪。`app.js` 是 `defer` 脚本，因此后端在返回的 HTML 里、`app.js` 之前放一段 inline `<script>window.YANYU_BASE_PATH="..."</script>` 即可（根路径部署时值为 `""`）。
2. **未注入**（`undefined` / 非字符串）时从 `location.pathname` 推导，正则：`^(.*?)\/[^\/]+\/admin(?:\/|$)`：
   - `/lxk/admin/` → `""`（根路径，无前缀）
   - `/yanyu/lxk/admin/` → `"/yanyu"`
   - `/a/b/lxk/admin/` → `"/a/b"`
   - `/lxk/admin`（无末尾斜杠）、`/lxk/admin/index.html` 同样可推导
3. 正则不匹配 → 退回 `""`（无前缀）。

- **API 基址 = `BASE_PATH + '/api/v1'`**，请求同源：定稿为 `/api/v1/auth/login`、`/api/v1/auth/me`、`/api/v1/whitelist`、`/api/v1/mappings`、`/api/v1/account/tunnel` 等；**页面默认不会请求 `/yanyu/...`**。
- **隧道端口来源**：`GET {API}/account/tunnel` → `{ranges:{deviceRdpPort:{min,max}, mappingTunnelPort:{min,max}}, devices:[{id,name,rdpPort,online}], mappings:[{id,alias,tunnelPort,targetPort,protocol,enabled}], ssh:{device,mapping}}`（字段与 `backend/keepalive.go: handleAccountTunnel` 一致）。页面进入主界面时与白名单/映射并行拉取；之后每次增删改映射都会重新拉取（`tunnelPort` 由后端分配）。
  - 设备 `rdpPort`（15000–15999）与映射 `tunnelPort`（20000–29999）由系统分配，页面展示并用于生成 `ssh -R` 命令：
    - 设备：`ssh -R <rdpPort>:127.0.0.1:3389 <vps-user>@<vps-host>`
    - 映射：`ssh -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@<vps-host>`
  - 后端 `ssh.device` / `ssh.mapping` 目前只返回**模板**（带 `<vps-user>@<vps-host>` 占位符，没有返回具体主机/用户）。前端替换端口占位符；主机优先取 `account/tunnel` 可能返回的 `ssh.host` / `ssh.hostName` / `vpsHost` / `sshHost` / `host`，否则取 `location.hostname`（当前访问域名）；SSH 用户名优先取 `ssh.user` / `ssh.userName` / `vpsUser` / `sshUser` / `sshUsername` / `user`，否则保留 `<vps-user>` 占位符并在页面上提示用户替换。
  - `/account/tunnel` 失败（非 401）时：「我的隧道端口」与「我的设备」显示错误信息 + 重试（`retry-lists` 重新拉取三个接口）；映射列表仍用内置模板展示 SSH 命令并 toast 错误。
- **管理员入口**：`user.role === 'admin'` 时，主界面 hero 右侧显示「项目总后台」链接，`href = BASE_PATH + '/admin/'`（根路径即 `/admin/`）；普通用户隐藏。登录与 `/auth/me` 的用户对象都带 `role`（后端 `userView`）。
- **展示的访问地址 = `location.origin + BASE_PATH + '/<username>/admin/'` 与 `.../<username>/<alias>/`**，不写死域名与前缀，定稿下即 `https://remote.example.com/<username>/admin/` 与 `.../<alias>/`。
- **静态资源一律相对路径**（`assets/app.js`、`assets/style.css`、CSS 内 `MaShanZheng-Subset.ttf`、`assets/logo.svg`、`assets/favicon.svg`），可挂在任意用户名路径下。
- 本地联调可用 `localStorage.setItem('yy_api_base', 'http://127.0.0.1:18090/api/v1')` 覆盖 API 基址（仅调试用；正常部署不要设置）。

### 后端（Go）需要保证的托管行为

1. `/<username>/admin`（无末尾斜杠）→ **301 到 `/<username>/admin/`**。页面使用相对资源路径，必须带末尾斜杠才能正确解析 `assets/...`。
2. `index.html` 与 `assets/*` 按 `/<username>/admin/` 精确挂载；API 路由 `/api/v1/...` 优先于静态页。
3. 可选：在返回的 `index.html` 里、`assets/app.js` 之前注入 `window.YANYU_BASE_PATH`（根路径部署为 `""`）。不注入也能从路径推导为 `""`，结果一致。
4. 不要额外为页面添加需要凭据的子资源；页面自身只请求同源 `BASE_PATH + /api/v1/...`。
5. 缓存建议：`index.html` 用 `Cache-Control: no-cache`；`assets/*` 可短缓存（若后端支持可在 URL 加版本号）。

---

## 3. 功能清单

- **登录**
  - 用户名/密码 → `POST {API}/auth/login`，`{token, user}` 成功后将 token 存入 `localStorage`，key 为 **`yy_token`**。
  - 首次进入页面有 token 时先调 `GET {API}/auth/me` 校验：401 则清除 token 回登录页并 toast「登录已过期，请重新登录」；网络/服务错误保留 token 并回登录页提示，可重试。
  - 密码可切换明文显示；错误密码在表单内联 + toast 展示后端 `message`；Enter 可提交；按钮在请求中禁用并显示「登录中…」。
- **防串号（账号与 URL 路径不一致的处理）**
  - 从 `location.pathname` 解析路径里的 `<username>`：正则 `^(.*)\/[^\/]+\/admin(?:\/|$)` 取 `/admin` 前一段（`/123456/admin/`→`123456`、`/yanyu/operator/admin/`→`operator`、`/a/b/bob/admin`→`bob`；与 BASE_PATH 无关）。
  - **登录成功后**与**页面加载时（`GET /auth/me` 之后、进入主界面前）**都比较 `me.username` 与路径 username（不区分大小写）；`enterApp()` 里再校验一次作为最后防线。
  - 不一致时**不渲染任何后台数据**（不请求白名单/映射/隧道接口，清空已有数据、隐藏 app 视图），显示「账号与访问地址不一致」视图：**「当前登录账号 operator，无权访问 123456 的后台」**、当前账号自己的后台地址、倒计时与「立即前往我的后台」按钮；约 **2 秒**后（或点击按钮立即）用 `location.replace` 跳到当前账号自己的后台。保留当前登录 token（跳过去仍是已登录状态）。
  - 跳转地址：**保留当前 URL 的域名与路径前缀**，只替换 username 段（`/bob/admin/`→`/alice/admin/`、`/yanyu/bob/admin/`→`/yanyu/alice/admin/`、带 `index.html` 会规范化到 `/<me>/admin/`）；路径不符合 `/<username>/admin/` 结构时兜底 `BASE_PATH + '/<me>/admin/'`。
  - **登录页**在 `/<username>/admin/` 下显示提示：「当前访问的是 `<username>` 的后台，请使用该账号登录。」（`#loginPathHint`，无 token 或 401 回登录页时都会显示）。
  - 在 A 的地址页用 B 的账号登录成功：不进入本页后台，直接走上面的不一致提示 → 自动跳到 `/<B>/admin/`。
  - 带了旧 token（属于别的账号）打开 `/<username>/admin/`：启动即拦截，同样提示 + 跳转，绝不把旧账号数据渲染到当前 URL 下。
  - 其它标签页改动 `localStorage.yy_token`（`storage` 事件）时，当前页立即 `reload()`，重新走 `/auth/me` 与路径校验，避免沿用旧身份/旧数据。
  - 在跳转后的自己的后台退出登录，再回到原地址即可用该地址对应的账号登录。
- **顶栏**：logo + 书法字标「妍宇远程」+ 当前用户名（首字母头像）+ 退出登录（调 `POST {API}/auth/logout`，无论接口结果都清理本地 token 与内存数据后回登录页）。
- **hero 区**：问候语 + 副标题「管理你的访问地址、隧道端口、IP 白名单与端口映射…」；`role === 'admin'` 时右侧显示「项目总后台」按钮（`#adminEntry`，指向 `BASE_PATH + '/admin/'`）。
- **「我的隧道端口」卡片**（位于 hero 下方，最靠前）
  - 显示端口段胶囊：`设备 rdpPort 15000–15999`、`映射 tunnelPort 20000–29999`（来自 `account/tunnel.ranges`，缺失时回退默认值）。
  - 三步简短提示：端口由系统分配不要自行修改；在本机终端执行对应 `ssh -R …` 命令并保持终端不关闭；设备隧道把本机 3389 转到 rdpPort（远程桌面 / 保活），映射隧道把本机 targetPort 转到 tunnelPort（专属访问地址）。
  - 显示当前 SSH 目标 `<user>@<host>`：用户名是占位符 `<vps-user>` 时提示「命令中的 &lt;vps-user&gt; 请替换为你的 VPS SSH 用户名」；主机来自后端时不再提示默认取当前访问域名。
  - 加载中 / 加载失败（后端 message + 重试）有独立状态。
- **「我的设备」卡片**
  - 数据来自 `GET {API}/account/tunnel` 的 `devices`（`{id, name, rdpPort, online}`）。
  - 每台设备一行：设备名、在线/离线徽标、`rdpPort <port>` 徽标、设备 ID、`本机 3389 → VPS <rdpPort>`，以及一条可复制的 `ssh -R <rdpPort>:127.0.0.1:3389 <vps-user>@<host>` 命令（复制按钮 toast「已复制 SSH 命令」，剪贴板内容即命令本身）；`rdpPort` 缺失时显示 `—` 并提示尚未分配。
  - 空状态：「还没有绑定设备」；数量徽标显示设备数；加载失败显示后端 message + 重试。
- **「我的访问地址」**
  - 固定显示白名单后台地址 `https://remote.example.com/<username>/admin/`（= 当前源 + 前缀 + `/admin/`）。
  - 按 `GET {API}/mappings` 的数据实时渲染每个别名地址 `https://remote.example.com/<username>/<alias>/`，每项带「复制」按钮；未启用的映射带「未启用」标记但仍显示地址。
  - **添加映射成功后立即重新拉取列表，新地址立刻出现并可复制；删除映射后该地址立刻消失**；映射为空时显示空状态提示。
- **「IP 白名单」**
  - `GET {API}/whitelist` 列表：spec（IP/CIDR + 类型徽标）、备注（空则「未填写备注」）、创建时间（本地时间 `YYYY-MM-DD HH:mm`）、删除按钮。
  - 添加表单：IP 或 CIDR + 备注（选填）→ `POST {API}/whitelist {spec,note}`。前端会校验 IPv4/IPv6/CIDR 前缀长度（支持 `::` 缩写与内嵌 IPv4），非法时不发请求并提示；最终以后端校验为准。
  - 删除 → `DELETE {API}/whitelist/{id}`（**两步确认**：第一次点击变为「确认删除」，3.5 秒内再点一次才发请求；点击别处/Esc 取消）。
  - 空状态：「还没有白名单规则」。
- **「端口映射」**
  - `GET {API}/mappings` 列表：别名、协议（HTTP/WS 徽标）、**启用状态徽标（已启用 / 未启用）**、**隧道端口 `tunnelPort`**、**本机 `127.0.0.1:<targetPort>`**、备注、创建时间、启用开关、删除按钮；每条映射下方有可复制的 `ssh -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@<host>` 命令（复制 toast「已复制 SSH 命令」）；`tunnelPort` 缺失时显示「tunnelPort 尚未分配…」提示。
  - 添加表单：别名（自动转小写；2-32 位 `[a-z0-9_-]`；保留字 `admin` 前端拦截）、本机目标端口（1-65535 整数，界面固定前缀 `127.0.0.1:`）、协议 `http`/`ws`、备注（选填）→ `POST {API}/mappings {alias,targetHost:"127.0.0.1",targetPort:<number>,protocol,note}`；后端返回的 `tunnelPort` 在随后的列表中显示并生成 SSH 命令。
  - 启用/禁用开关 → `PATCH {API}/mappings/{id} {enabled}`；先本地同步状态并刷新列表，失败回滚开关并 toast；状态徽标、tunnelPort 与 SSH 命令随刷新更新。
  - 删除 → `DELETE {API}/mappings/{id}`（两步确认同白名单）。
  - 空状态：「还没有端口映射」。
- **反馈与刷新**：所有增删改成功后都会重新 `GET` 白名单、映射与 `account/tunnel` 并重绘（「我的访问地址」、设备/隧道卡片随之更新）；失败时 toast 显示后端返回的 `message`（无 message 时显示状态码兜底）。列表加载中/加载失败（带「重试」）/空数据分别有独立状态。删除成功后还会先本地移除行（乐观更新），避免刷新失败时界面残留。
- **响应式**：≥981px 两张管理卡片双列并排；≤980px 单列；≤560px 表单纵向堆叠、地址复制按钮换行右对齐；手机端顶栏收起尺寸并限制用户名省略。390px 宽无横向溢出。
- **可访问性**：表单 label 关联、错误 `role="alert"`、toast 容器 `aria-live`、开关 `role="switch"` + `aria-label`、可见 focus 环、`prefers-reduced-motion` 降级。
- **安全**：所有后端数据渲染前做 HTML 转义（`esc()`），不把用户数据拼进未转义的 HTML；token 只存 `localStorage.yy_token`，请求用 `Authorization: Bearer`。复制优先 `navigator.clipboard`，不可用时降级为 `execCommand('copy')`。

---

## 4. 本地运行 / 构建

- **构建：不需要**。没有打包步骤，改完文件即生效；把 `index.html` 与 `assets/` 交给后端静态托管即可。
- **本地自测**（推荐，直接可跑，自带 mock 后端和静态挂载）：
  ```powershell
  & "C:\Program Files\nodejs\node.exe" server\admin-web\test\admin.test.js
  ```
  - 依赖：本机 Chrome `C:\Program Files\Google\Chrome\Application\chrome.exe`；`puppeteer-core` 取自 `/path/to/node_modules\puppeteer-core`（均可用环境变量 `CHROME_PATH` / `PUPPETEER_CORE_PATH` 覆盖）。
  - 脚本只在 `127.0.0.1` 随机端口起临时静态服务器，把页面挂在 **`/lxk/admin/`**（根路径定稿，无 `/yanyu`），用 `page.setRequestInterception(true)` + `request.respond` 拦截 `**/api/v1/**` 返回假数据，不改动任何真实服务。mock 登录账号 `lxk` / `Passw0rd!23`。
  - 输出：`preview/admin-main-desktop.png`、`preview/admin-main-mobile.png`、`preview/test-report.json`；退出码 0 表示全部断言通过。
  - 注意：`puppeteer-core@26.3.0` 已移除旧版 `page.route()`，所以脚本用的是 `setRequestInterception` + `request.respond`（效果等价）。
- **手动看界面**：用任意静态服务器把本目录挂在 `/lxk/admin/` 下打开即可（登录会失败并提示网络错误，仅可看 UI）；或直接看 `preview/` 下两张截图。

---

## 5. 最近一次本地自测结果（定稿根路径版）

- 运行时间：见 `preview/test-report.json` 的 `generatedAt`（本机 2026-12-28，页面 URL 形如 `http://127.0.0.1:<port>/lxk/admin/`）。
- 结果：**120 / 120 项断言通过，0 失败，退出码 0；全程 0 条未捕获 JS 异常 / `console.error` / 请求失败**（浏览器对预期的 401/409 响应会打印 `Failed to load resource` 提示，4 条已归类排除）。
- 覆盖要点：
  - 未登录进登录页、logo/CSS/书法字体相对路径加载、所有静态资源都在 `/lxk/admin/assets/` 下；
  - **在 `/lxk/admin/` 下推导 `BASE_PATH=""`、`API=/api/v1`**；实际登录请求 URL 为 `/api/v1/auth/login`；全部 API 请求都命中 `/api/v1/...` 且同源；**展示的访问地址为 `<源>/lxk/admin/` 与 `<源>/lxk/<alias>/`，不含 `/yanyu`**；剪贴板内容一致；
  - 注入 `window.YANYU_BASE_PATH=""` → `/api/v1`；注入 `"/yanyu"` → `/yanyu/api/v1`；注入 `"/custom/prefix"` → `/custom/prefix/api/v1`（注入优先，空前缀兼容）；
  - 推导兼容单元验证：`/yanyu/lxk/admin/` → `/yanyu`、`/lxk/admin/` → `""`、无末尾斜杠、`index.html`、多层前缀 `/a/b/lxk/admin/` → `/a/b`、不匹配 → `""`、注入 `/` 与 `/yanyu/` 归一化；
  - 错误密码/重复白名单/重复别名显示后端 `message`（内联 + toast）；客户端 IP/CIDR 校验与保留别名 `admin` 拦截；
  - 登录 → 列表渲染 → 刷新保持登录（`GET /auth/me` 带 Bearer）→ 复制地址 → 加/删白名单 → 加/删/启停映射 → **「我的访问地址」随映射增删即时出现/消失**；
  - 删除两步确认（第一次点击不发请求）；退出登录清 token 与界面数据；token 失效（401）回登录页；
  - 1366px 双列布局、390px 移动端无横向溢出、顶栏三要素依次在视口内、单列表单撑满；
  - **本轮新增（隧道/设备/入口，+20 项）**：
    - 加载时 `GET /api/v1/account/tunnel` 带 Bearer；
    - 「我的隧道端口」卡片显示 `15000–15999` / `20000–29999` 端口段、ssh -R 说明、SSH 目标 `<vps-user>@127.0.0.1` 与替换提示；
    - 「我的设备」2 台：名称、设备 ID、`rdpPort 15000 / 15001`、在线/离线、数量徽标 2；两条 SSH 命令分别为 `ssh -R 15000:127.0.0.1:3389 <vps-user>@127.0.0.1`、`ssh -R 15001:…`，复制按钮 data-copy 与命令一致；
    - 映射列表每条显示 `隧道端口 20000/20001`、`本机 127.0.0.1:5000/9000`、HTTP/WS、已启用/未启用；SSH 命令 `ssh -R 20000:127.0.0.1:5000 …` / `ssh -R 20001:127.0.0.1:9000 …` 与复制按钮；访问地址仍为 `<源>/lxk/<alias>/`；
    - 点击设备 SSH 复制按钮 → toast「已复制 SSH 命令」+ 剪贴板内容为完整命令；
    - `normalizeTunnel` 单测：默认主机=当前域名、用户=`<vps-user>`；`ssh.host/ssh.user` 返回时自动采用；空响应回落默认端口段/模板；
    - `role=user` 隐藏「项目总后台」入口；把 mock 用户切到 `role=admin` 刷新后入口可见、文字「项目总后台」、`href=/admin/`；切回 `role=user` 后再次隐藏；
    - 添加映射后新行显示后端分配的 `tunnelPort 20002`、本机 `127.0.0.1:8080`、`ssh -R 20002:127.0.0.1:8080 <vps-user>@127.0.0.1`，并重新 `GET /account/tunnel`；禁用映射后状态徽标变「未启用」但 tunnelPort/ssh 命令保留。
  - **本轮新增（防串号，+11 项）**：
    - 路径用户名解析单测：`/lxk/admin/`→`lxk`、`/123456/admin/`→`123456`、`/yanyu/operator/admin/`→`operator`、`/a/b/bob/admin`→`bob`、`/Bob/admin/`→`Bob`、`/admin/`→空、`/lxk/admin/index.html`→`lxk`；
    - 自己的后台地址单测：`/bob/admin/`→`/alice/admin/`、`/yanyu/bob/admin/`→`/yanyu/alice/admin/`、`/a/b/bob/admin/index.html`→`/a/b/alice/admin/`、`/`→兜底 `/alice/admin/`、`/123456/admin/` 换成 `/123/admin/`；
    - 未登录打开 `/bob/admin/`：登录页显示「当前访问的是 bob 的后台，请使用该账号登录」；
    - 用 `alice` 在 `/bob/admin/` 登录：进入不一致提示页（`body.dataset.view=mismatch`、app 隐藏、列表/地址/设备/隧道卡片全为空、不请求白名单/映射/隧道接口），文案含「当前登录账号 alice，无权访问 bob 的后台」，目标地址 `/alice/admin/`、倒计时 1~2 秒、有「立即前往」按钮、保留 alice 的 token；
    - 点击按钮 → `location.replace('/alice/admin/')`（历史长度不变）→ 以 alice 身份正常渲染后台（标题用户名 alice、地址卡含 `/alice/admin/`、不再显示不一致页）；
    - 带旧 token（alice）直接打开 `/bob/admin/`：启动即进入不一致提示（app 隐藏、无数据渲染）→ 约 2 秒后自动 `location.replace` 到 `/alice/admin/` → 正常渲染（实测耗时在 1.5s~7s 断言区间内）；
    - 派发 `storage` 事件（模拟其它标签页改动 `yy_token`）→ 当前页自动 reload（探针变量被清除）并重新以 alice 渲染；
    - 原有 `/lxk/admin/` 正确账号流程、双列布局、移动端无溢出等全部继续通过（测试静态服务器改为支持任意 `/<username>/admin/` 路径，mock 增加 `alice/AlicePass!23` 账号与 token）。

---

## 6. 未完成事项 / 风险点

1. **未对接真实 Go 后端与真实域名**：本阶段只做了 mock API 自测；`remote.example.com` 真实联调与部署由 lead 执行后验证（后端需按根路径托管 `/api/v1/...` 与 `/<username>/admin/`）。本轮隧道/设备/SSH/管理员入口的 mock 字段按 `backend/keepalive.go`、`backend/api.go` 源码构造，尚未对真实后端跑页面冒烟。
1.1 **SSH 用户名/主机占位符**：后端 `GET /api/v1/account/tunnel` 目前只返回模板 `ssh -R … <vps-user>@<vps-host>`，没有返回 VPS 的 SSH 用户名/主机。前端已做兼容：若后端以后返回 `ssh.host/ssh.user`（或 `vpsHost/vpsUser`、`sshHost/sshUser`、`host/user`）会自动替换；否则主机用 `location.hostname`、用户保留 `<vps-user>` 占位符并在卡片提示用户替换。要不要由后端补返回真实 SSH 用户名/主机，请 lead 与 backend-dev 确认（避免在页面写死 root 等账号）。
1.2 **`ssh -R` 命令按后端模板生成（无 `-N`）**：与 `account/tunnel.ssh.*` 模板和需求给的命令一致；页面提示保持终端不关闭。若后端改成带 `-N` 或其它参数，只要模板含 `<rdpPort>`/`<tunnelPort>` 占位符，前端会原样采用（不含占位符的模板会被忽略并回落内置模板）。
1.3 **`account/tunnel` 失败时**：两个新卡片显示后端 message + 重试；映射 SSH 命令仍用内置模板 + 当前主机生成（用户占位），不会让原有白名单/映射功能失效。
1.4 **防串号目前是前端拦截**（按要求未改后端）：页面在登录成功、启动 `/auth/me`、`enterApp()` 时校验 URL 路径 username 与 `me.username`，不一致时不渲染数据、提示并 `location.replace` 到自己的后台，并监听 `storage` 改动 token 时 reload。后端 `/api/v1/*` 仍只按 token 授权（不会校验 URL 归属），所以这层护栏防止的是「浏览器页面串号」；若要在接口层彻底禁止跨租户，需要后端在路由/接口层按 URL username 再校验（由 lead/backend-dev 决定）。
1.5 不一致跳转**保留 token**（跳到自己的后台仍是登录态）；想用地址对应的账号登录，需先在自己的后台退出登录再回到原地址。URL 路径不符合 `/<username>/admin` 结构时无法判断归属，按不拦截处理（正常只会在 `/<username>/admin/` 下使用）。
2. **`/<username>/admin` 无末尾斜杠必须由后端 301 到带 `/` 的地址**，否则 `assets/...` 相对路径会解析到 `/<username>/assets/...` 而 404（页面本身已按带斜杠的规范地址生成 API 前缀与展示地址）。
3. **`go:embed` 范围**：若后端整目录嵌入 `admin-web`，`test/`、`preview/`（约 0.9 MB 图片）、`README.md` 会被打进二进制；若静态处理器按目录对外提供文件，这些文件也可被访问。建议仅嵌入 `index.html` 与 `assets/`，或显式拒绝这三个路径。
4. **`window.YANYU_BASE_PATH` 的注入时机**：必须在 `assets/app.js` 执行前就绪；否则会退回按路径推导（当前根路径 `/lxk/admin/` 下推导结果同为 `""`，不注入也正确）。
5. **删除的两步确认**为界面防误触，不是权限控制；真正的权限与校验在后端。若后端返回 404（他人已删），页面会 toast 后端 message，但列表保持旧数据，刷新页面后同步。
6. **备注长度**前端未设上限（只做 `.trim()`），上限以后端为准，超出时 toast 显示后端 message；别名/端口/白名单 spec 前端按契约先校验一遍。登录密码前端按契约限制 64 字符。
7. **`yy_api_base` 调试覆盖**：若浏览器里残留该 localStorage 键，会覆盖推导出的 API 基址（仅本地联调用，正常用户不会存在）。
8. 前端没有做跨标签页登录态同步（`storage` 事件刷新）与 token 自动续期（后端 30 天过期、无 refresh 接口）；401 时统一回登录页。
9. 登录页不提供注册入口（按约定注册在客户端完成），如需网页注册需另加页面与 `POST /auth/register` 流程。
