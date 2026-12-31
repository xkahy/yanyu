/* ============================================================
 * 妍宇远程 · 白名单后台（admin-web）
 * 纯原生 JS + fetch，无第三方依赖、无外网请求。
 * - 资源引用全部为相对路径（assets/...），可挂在任意路径下
 * - 定稿部署：remote.example.com 根路径 → /<username>/admin/，API = /api/v1/...
 * - API 基址 = BASE_PATH + '/api/v1'：BASE_PATH 优先取后端注入的 window.YANYU_BASE_PATH
 *   （根路径部署时注入 ""，即 API = '/api/v1'）；未注入时从 location.pathname 推导
 *   （/<username>/admin/ → ""；/yanyu/<username>/admin/ → "/yanyu"，未来带前缀也能用），
 *   最后退回空前缀
 * - 展示的访问地址同样使用当前源 + 前缀，不写死域名
 * - token 存 localStorage，key 为 yy_token
 * - 可选本地联调：localStorage.setItem('yy_api_base', 'http://127.0.0.1:18090/yanyu/api/v1')
 * ============================================================ */
(function () {
  'use strict';

  var TOKEN_KEY = 'yy_token';
  var API_BASE_KEY = 'yy_api_base';
  var API_SUFFIX = '/api/v1';

  /*
   * 部署前缀 BASE_PATH 的确定顺序（与 Go 后端约定一致；定稿：remote.example.com 根路径部署）：
   *   1) 后端注入了 window.YANYU_BASE_PATH（字符串）时以其为准：
   *      根路径部署注入 ""（空串也视为明确的值），则 API = '/api/v1'；
   *      带前缀部署注入 "/yanyu"，则 API = '/yanyu/api/v1'
   *   2) 未注入（undefined / 非字符串）时从 location.pathname 推导：
   *      /yanyu/<username>/admin/ → "/yanyu"；/<username>/admin/ → ""（无前缀）
   *   3) 仍无法判断时退回 ""（无前缀，即同源 /api/v1）
   * API = BASE_PATH + '/api/v1'。
   * 展示的访问地址 = location.origin + BASE_PATH + '/<username>/...'，不写死域名。
   */
  function resolveBasePath(pathname, injected) {
    var base;
    if (typeof injected === 'string') {
      base = injected; // 明确注入，空串表示根路径，不再看 pathname
    } else {
      var m = String(pathname || '').match(/^(.*?)\/[^\/]+\/admin(?:\/|$)/);
      base = (m && m[1] !== '') ? m[1] : '';
    }
    return base.replace(/\/+$/, '');
  }

  var BASE_PATH = resolveBasePath(window.location.pathname, window.YANYU_BASE_PATH);
  var PUBLIC_BASE = window.location.origin + BASE_PATH;
  var DERIVED_API_BASE = BASE_PATH + API_SUFFIX;

  /* ------------------------------------------------------------
   * 小工具
   * ---------------------------------------------------------- */
  function $(sel, root) { return (root || document).querySelector(sel); }
  function $all(sel, root) { return Array.prototype.slice.call((root || document).querySelectorAll(sel)); }

  function esc(value) {
    return String(value === null || value === undefined ? '' : value)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function resolveApiBase() {
    var override = '';
    try { override = window.localStorage.getItem(API_BASE_KEY) || ''; } catch (e) { override = ''; }
    var base = String(override || DERIVED_API_BASE).trim().replace(/\/+$/, '');
    if (base && base.charAt(0) !== '/' && !/^https?:\/\//i.test(base)) base = '/' + base;
    return base || API_SUFFIX;
  }
  var API_BASE = resolveApiBase();

  var memoryToken = '';
  function getToken() {
    try { return window.localStorage.getItem(TOKEN_KEY) || memoryToken; } catch (e) { return memoryToken; }
  }
  function setToken(token) {
    memoryToken = token || '';
    try {
      if (token) window.localStorage.setItem(TOKEN_KEY, token);
      else window.localStorage.removeItem(TOKEN_KEY);
    } catch (e) { /* 隐私模式下忽略，内存态仍可用 */ }
  }

  var ICONS = {
    copy: '<svg class="ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="9" y="9" width="11" height="11" rx="2.6"/><path d="M5.5 15V6.6A2.1 2.1 0 0 1 7.6 4.5H15"/></svg>',
    trash: '<svg class="ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 7h16"/><path d="M9.5 7V4.9c0-.8.65-1.4 1.45-1.4h2.1c.8 0 1.45.6 1.45 1.4V7"/><path d="M6.4 7l.8 11.3A2 2 0 0 0 9.2 20h5.6a2 2 0 0 0 2-1.7L17.6 7"/><path d="M10 11v5.2M14 11v5.2"/></svg>',
    toastCheck: '<svg class="toast-ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="m8.4 12.3 2.5 2.5 4.7-5"/></svg>',
    toastAlert: '<svg class="toast-ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 7.6v5.2"/><path d="M12 16.4h.01"/></svg>',
    shield: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3.2 19 6v5.4c0 4.4-2.9 7.9-7 9.4-4.1-1.5-7-5-7-9.4V6l7-2.8Z"/><path d="m8.8 11.8 2.3 2.3 4.2-4.5"/></svg>',
    globe: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="8.6"/><path d="M3.6 12h16.8"/><path d="M12 3.4c2.4 2.4 3.6 5.3 3.6 8.6s-1.2 6.2-3.6 8.6c-2.4-2.4-3.6-5.3-3.6-8.6s1.2-6.2 3.6-8.6Z"/></svg>',
    device: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3.2" y="4.2" width="17.6" height="11.6" rx="2.4"/><path d="M8.5 19.6h7"/><path d="M12 15.8v3.8"/></svg>',
    alert: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3.6 21 19.4H3L12 3.6Z"/><path d="M12 9.6v4.4"/><path d="M12 16.8h.01"/></svg>'
  };

  /* ------------------------------------------------------------
   * 状态
   * ---------------------------------------------------------- */
  var state = {
    user: null,
    whitelist: [],
    mappings: [],
    loadedWhitelist: false,
    loadedMappings: false,
    whitelistError: '',
    mappingsError: '',
    // GET /api/v1/account/tunnel：{ranges:{deviceRdpPort,mappingTunnelPort}, devices, mappings, ssh:{device,mapping}}
    tunnel: { raw: null, data: null, loaded: false, error: '' }
  };
  var VIEWS = {};
  var loadSeq = 0;
  var pendingConfirm = null;
  var loginBusy = false;
  var wlBusy = false;
  var mapBusy = false;
  var logoutBusy = false;
  var lastExpireAt = 0;
  // 防串号：账号与 URL 路径不一致时的提示/跳转状态
  var mismatchRedirect = { active: false, timer: null, target: '', me: '', pathUser: '' };

  /* ------------------------------------------------------------
   * API
   * ---------------------------------------------------------- */
  async function api(path, opts) {
    opts = opts || {};
    var method = opts.method || 'GET';
    var headers = { 'Accept': 'application/json' };
    if (opts.body !== undefined) headers['Content-Type'] = 'application/json';
    if (opts.auth !== false) {
      var token = getToken();
      if (token) headers['Authorization'] = 'Bearer ' + token;
    }
    var res;
    try {
      res = await fetch(API_BASE + path, {
        method: method,
        headers: headers,
        body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined,
        cache: 'no-store'
      });
    } catch (e) {
      var netErr = new Error('网络连接失败，请检查网络后重试');
      netErr.status = 0;
      throw netErr;
    }
    var data = null;
    try {
      var text = await res.text();
      if (text) {
        try { data = JSON.parse(text); } catch (e2) { data = null; }
      }
    } catch (e3) { data = null; }
    if (!res.ok) {
      var message = '';
      if (data && typeof data === 'object') message = data.message || data.error || '';
      if (!message) message = res.status === 401 ? '登录已失效，请重新登录' : '请求失败（HTTP ' + res.status + '）';
      var err = new Error(message);
      err.status = res.status;
      err.code = data && data.error;
      throw err;
    }
    if (data === null) {
      var bad = new Error('服务器返回了无法解析的数据');
      bad.status = 0;
      throw bad;
    }
    return data;
  }

  /* ------------------------------------------------------------
   * Toast
   * ---------------------------------------------------------- */
  function dismissToast(el) {
    if (!el || !el.parentNode) return;
    clearTimeout(el._timer);
    el.classList.add('is-leaving');
    setTimeout(function () { if (el.parentNode) el.parentNode.removeChild(el); }, 200);
  }

  function toast(message, type) {
    var kind = type === 'error' ? 'error' : 'success';
    var root = $('#toastRoot');
    if (!root) return;
    var el = document.createElement('div');
    el.className = 'toast toast--' + kind;
    el.setAttribute('role', kind === 'error' ? 'alert' : 'status');
    el.innerHTML = (kind === 'error' ? ICONS.toastAlert : ICONS.toastCheck) + '<span class="toast-msg"></span>';
    el.querySelector('.toast-msg').textContent = String(message || (kind === 'error' ? '操作失败' : '操作成功'));
    el.addEventListener('click', function () { dismissToast(el); });
    root.appendChild(el);
    while (root.children.length > 4) root.removeChild(root.firstElementChild);
    el._timer = setTimeout(function () { dismissToast(el); }, kind === 'error' ? 6000 : 3600);
  }

  /* ------------------------------------------------------------
   * 复制
   * ---------------------------------------------------------- */
  async function copyText(text) {
    if (navigator.clipboard && window.isSecureContext) {
      try { await navigator.clipboard.writeText(text); return true; } catch (e) { /* 降级 */ }
    }
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed';
      ta.style.top = '0';
      ta.style.left = '0';
      ta.style.width = '1px';
      ta.style.height = '1px';
      ta.style.padding = '0';
      ta.style.border = '0';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.focus();
      ta.select();
      try { ta.setSelectionRange(0, text.length); } catch (e2) { /* ignore */ }
      var ok = false;
      try { ok = document.execCommand('copy'); } catch (e3) { ok = false; }
      if (ta.parentNode) ta.parentNode.removeChild(ta);
      return ok;
    } catch (e4) {
      return false;
    }
  }

  /* ------------------------------------------------------------
   * 视图切换
   * ---------------------------------------------------------- */
  function showView(name) {
    Object.keys(VIEWS).forEach(function (key) {
      if (VIEWS[key]) VIEWS[key].hidden = key !== name;
    });
    if (document.body.dataset.view !== name) window.scrollTo(0, 0);
    document.body.dataset.view = name;
  }

  /* ------------------------------------------------------------
   * 防串号：URL 路径里的 <username> 必须与当前登录账号一致
   *  - 路径形如 <prefix>/<username>/admin/（取 /admin 前一段，BASE_PATH 不影响解析）
   *  - 不一致时不渲染任何后台数据，显示提示并在约 2 秒后 location.replace 到当前账号自己的后台
   *    （保留当前 URL 的域名与路径前缀；解析不到时退回 BASE_PATH + '/<username>/admin/'）
   * ---------------------------------------------------------- */
  function pathUsernameFrom(pathname) {
    var p = String(pathname || '/');
    var m = p.match(/^(.*)\/([^\/]+)\/admin(?:\/|$)/);
    if (!m) return '';
    try { return decodeURIComponent(m[2]); } catch (e) { return m[2]; }
  }

  function getPathUsername() { return pathUsernameFrom(window.location.pathname); }

  function pathUsernameMatches(user) {
    var me = user && user.username ? String(user.username) : '';
    var pathUser = getPathUsername();
    if (!me || !pathUser) return true; // 无法判断路径时不阻止
    return pathUser.toLowerCase() === me.toLowerCase();
  }

  // 当前账号自己的后台地址：优先保留当前 URL 的前缀（如 /yanyu），只替换 username 段；兜底用 BASE_PATH 规则
  function buildOwnAdminPath(username, pathname) {
    var src = pathname === undefined ? String(window.location.pathname || '/') : String(pathname || '/');
    var encoded = encodeURIComponent(String(username || ''));
    if (!encoded) return BASE_PATH + '/admin/';
    var replaced = src.replace(/^(.*)\/[^\/]+\/admin(?:\/.*)?$/, function (all, prefix) {
      return prefix + '/' + encoded + '/admin/';
    });
    if (replaced !== src) return replaced;
    return BASE_PATH + '/' + encoded + '/admin/';
  }

  function setMismatchCountdown(n) {
    var el = $('#mismatchCountdown');
    if (el) el.textContent = String(n);
  }

  function clearMismatchRedirect() {
    if (mismatchRedirect.timer) { clearTimeout(mismatchRedirect.timer); mismatchRedirect.timer = null; }
    mismatchRedirect.active = false;
  }

  function goMismatchTarget() {
    var target = mismatchRedirect.target;
    clearMismatchRedirect();
    if (target) window.location.replace(target);
  }

  function showMismatch(me, pathUser, target) {
    clearMismatchRedirect();
    mismatchRedirect.active = true;
    mismatchRedirect.target = target;
    mismatchRedirect.me = me;
    mismatchRedirect.pathUser = pathUser;
    var meEl = $('#mismatchMe'); if (meEl) meEl.textContent = me;
    var pathEl = $('#mismatchPath'); if (pathEl) pathEl.textContent = pathUser;
    var urlEl = $('#mismatchTargetUrl'); if (urlEl) urlEl.textContent = target;
    var goBtn = $('#mismatchGo');
    if (goBtn) { goBtn.setAttribute('data-target', target); goBtn.disabled = false; }
    setMismatchCountdown(2);
    showView('mismatch');
    window.scrollTo(0, 0);
    var remain = 2;
    mismatchRedirect.timer = setTimeout(function tick() {
      remain -= 1;
      if (remain <= 0) { goMismatchTarget(); return; }
      setMismatchCountdown(remain);
      mismatchRedirect.timer = setTimeout(tick, 1000);
    }, 1000);
  }

  function redirectToOwnAdmin(user) {
    var me = String(user && user.username ? user.username : '');
    var pathUser = getPathUsername();
    var target = buildOwnAdminPath(me);
    clearMismatchRedirect();
    resetAppState(); // 清空已渲染数据：绝不让 A 账号的数据出现在 B 账号的 URL 下
    showMismatch(me, pathUser, target);
  }

  function enforcePathUser(user) {
    if (pathUsernameMatches(user)) return true;
    redirectToOwnAdmin(user);
    return false;
  }

  function updateLoginPathHint() {
    var el = $('#loginPathHint');
    if (!el) return;
    var pathUser = getPathUsername();
    if (!pathUser) { el.hidden = true; el.textContent = ''; return; }
    el.hidden = false;
    el.innerHTML = '当前访问的是 <b>' + esc(pathUser) + '</b> 的后台，请使用该账号登录。';
  }

  function canAutoFocus() {
    return !window.matchMedia || window.matchMedia('(pointer: fine)').matches;
  }

  function setPasswordVisible(show) {
    var input = $('#loginPassword');
    var btn = $('#pwToggle');
    if (!input || !btn) return;
    input.type = show ? 'text' : 'password';
    btn.setAttribute('aria-label', show ? '隐藏密码' : '显示密码');
    btn.setAttribute('aria-pressed', show ? 'true' : 'false');
    var eyeShow = $('#eyeShow');
    var eyeHide = $('#eyeHide');
    if (eyeShow) eyeShow.hidden = show;
    if (eyeHide) eyeHide.hidden = !show;
  }

  function focusLogin() {
    if (!canAutoFocus()) return;
    var u = $('#loginUsername');
    var p = $('#loginPassword');
    if (!u || !p) return;
    try {
      if (String(u.value || '').trim()) p.focus({ preventScroll: true });
      else u.focus({ preventScroll: true });
    } catch (e) { /* ignore */ }
  }

  /* ------------------------------------------------------------
   * 表单错误状态
   * ---------------------------------------------------------- */
  function showFormError(el, message) {
    if (!el) return;
    el.textContent = message || '';
    el.hidden = !message;
  }

  function markInvalid(input, invalid) {
    if (!input || !input.closest) return;
    var field = input.closest('.field');
    if (!field) return;
    field.classList.toggle('has-error', !!invalid);
    if (invalid) input.setAttribute('aria-invalid', 'true');
    else input.removeAttribute('aria-invalid');
  }

  function clearInvalid(form) {
    if (!form) return;
    $all('.field.has-error', form).forEach(function (field) { field.classList.remove('has-error'); });
    $all('[aria-invalid]', form).forEach(function (el) { el.removeAttribute('aria-invalid'); });
  }

  function setButtonBusy(btn, busy, busyText) {
    if (!btn) return;
    var label = btn.querySelector('.label');
    if (busy) {
      btn.dataset.wasDisabled = btn.disabled ? '1' : '0';
      if (label) {
        btn.dataset.idleLabel = label.textContent;
        label.textContent = busyText || '处理中…';
      } else {
        btn.dataset.idleText = btn.textContent;
        btn.textContent = busyText || '处理中…';
      }
      btn.disabled = true;
      btn.setAttribute('aria-busy', 'true');
    } else {
      if (label) {
        if (btn.dataset.idleLabel !== undefined) {
          label.textContent = btn.dataset.idleLabel;
          delete btn.dataset.idleLabel;
        }
      } else if (btn.dataset.idleText !== undefined) {
        btn.textContent = btn.dataset.idleText;
        delete btn.dataset.idleText;
      }
      btn.disabled = btn.dataset.wasDisabled === '1';
      delete btn.dataset.wasDisabled;
      btn.removeAttribute('aria-busy');
    }
  }

  /* ------------------------------------------------------------
   * 时间 / 校验
   * ---------------------------------------------------------- */
  function fmtTime(value) {
    if (!value) return '—';
    var d = new Date(value);
    if (isNaN(d.getTime())) return String(value);
    function p(n) { return n < 10 ? '0' + n : String(n); }
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
  }

  function isValidIPv4(input) {
    var parts = String(input).split('.');
    if (parts.length !== 4) return false;
    for (var i = 0; i < parts.length; i++) {
      if (!/^(0|[1-9]\d{0,2})$/.test(parts[i])) return false;
      if (Number(parts[i]) > 255) return false;
    }
    return true;
  }

  function isValidIPv6(input) {
    var s = String(input);
    if (s.length === 0 || s.length > 45) return false;
    if (!/^[0-9a-fA-F:.]+$/.test(s)) return false;
    // 支持末尾内嵌 IPv4（例如 ::ffff:192.0.2.1）：先折算成两个 16 位组
    if (s.indexOf('.') !== -1) {
      var idx = s.lastIndexOf(':');
      if (idx < 0) return false;
      var v4 = s.slice(idx + 1);
      if (!isValidIPv4(v4)) return false;
      var octets = v4.split('.').map(Number);
      var hi = ((octets[0] << 8) | octets[1]).toString(16);
      var lo = ((octets[2] << 8) | octets[3]).toString(16);
      s = s.slice(0, idx + 1) + hi + ':' + lo;
    }
    var halves = s.split('::');
    if (halves.length > 2) return false;
    function groups(part) {
      if (part === '') return [];
      return part.split(':');
    }
    var head = groups(halves[0]);
    var tail = halves.length === 2 ? groups(halves[1]) : [];
    function okGroup(g) { return /^[0-9a-fA-F]{1,4}$/.test(g); }
    if (!head.every(okGroup) || !tail.every(okGroup)) return false;
    if (halves.length === 2) return head.length + tail.length < 8; // "::" 至少压缩一个组
    return head.length === 8;
  }

  function parseSpec(raw) {
    var s = String(raw || '').trim();
    if (!s || /\s/.test(s)) return null;
    var pieces = s.split('/');
    if (pieces.length > 2) return null;
    var ip = pieces[0];
    var isV4 = isValidIPv4(ip);
    if (!isV4 && !isValidIPv6(ip)) return null;
    if (pieces.length === 1) return { spec: s, cidr: false };
    if (!/^(0|[1-9]\d{0,2})$/.test(pieces[1])) return null;
    var prefix = Number(pieces[1]);
    var max = isV4 ? 32 : 128;
    if (prefix > max) return null;
    return { spec: s, cidr: true };
  }

  /* ------------------------------------------------------------
   * 渲染：我的访问地址
   * ---------------------------------------------------------- */
  function copyButton(text, ariaLabel, message) {
    return '<button type="button" class="btn btn-soft btn-sm btn-copy" data-action="copy" data-copy="' + esc(text) + '"' +
      (message ? ' data-copy-msg="' + esc(message) + '"' : '') +
      ' aria-label="' + esc(ariaLabel) + '">' + ICONS.copy + '<span>复制</span></button>';
  }

  /* ------------------------------------------------------------
   * 隧道端口 / ssh -R 命令（字段对齐 backend keepalive.go: handleAccountTunnel）
   *  - ranges.deviceRdpPort {min,max} / ranges.mappingTunnelPort {min,max}
   *  - devices [{id,name,rdpPort,online}]、mappings [{id,alias,tunnelPort,targetPort,protocol,enabled}]
   *  - ssh.device / ssh.mapping 为模板：ssh -R <rdpPort>:127.0.0.1:3389 <vps-user>@<vps-host>
   *  - 后端目前只返回模板中的占位符 <vps-user>/<vps-host>；若以后返回了主机/用户（ssh.host/ssh.user、
   *    vpsHost/vpsUser、sshHost/sshUser 等），这里会自动替换；否则主机取当前访问域名，用户保留 <vps-user> 占位符。
   * ---------------------------------------------------------- */
  function firstNonEmpty(list) {
    for (var i = 0; i < list.length; i++) {
      var v = list[i];
      if (typeof v === 'string' && v.trim()) return v.trim();
    }
    return '';
  }

  function normalizeTunnel(raw) {
    raw = raw && typeof raw === 'object' ? raw : {};
    var sshRaw = raw.ssh && typeof raw.ssh === 'object' ? raw.ssh : {};
    var rangesRaw = raw.ranges && typeof raw.ranges === 'object' ? raw.ranges : {};
    function range(v, defMin, defMax) {
      var min = defMin, max = defMax;
      if (v && typeof v === 'object') {
        var a = Number(v.min), b = Number(v.max);
        if (isFinite(a)) min = a;
        if (isFinite(b)) max = b;
      }
      return { min: min, max: max };
    }
    var host = firstNonEmpty([sshRaw.host, sshRaw.hostName, sshRaw.vpsHost, raw.vpsHost, raw.sshHost, raw.host]);
    var user = firstNonEmpty([sshRaw.user, sshRaw.userName, sshRaw.vpsUser, raw.vpsUser, raw.sshUser, raw.sshUsername, raw.user]);
    var defDeviceTpl = 'ssh -R <rdpPort>:127.0.0.1:3389 <vps-user>@<vps-host>';
    var defMapTpl = 'ssh -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@<vps-host>';
    var devTpl = typeof sshRaw.device === 'string' && sshRaw.device.trim() ? sshRaw.device.trim() : defDeviceTpl;
    var mapTpl = typeof sshRaw.mapping === 'string' && sshRaw.mapping.trim() ? sshRaw.mapping.trim() : defMapTpl;
    // 模板必须含占位符才可用；否则退回内置模板
    if (devTpl.indexOf('<rdpPort>') === -1) devTpl = defDeviceTpl;
    if (mapTpl.indexOf('<tunnelPort>') === -1) mapTpl = defMapTpl;
    var devices = null;
    if (Array.isArray(raw.devices)) {
      devices = raw.devices.map(function (d) {
        d = d || {};
        return {
          id: String(d.id === undefined || d.id === null ? '' : d.id),
          name: String(d.name === undefined || d.name === null ? '' : d.name),
          rdpPort: d.rdpPort,
          online: d.online === true
        };
      });
    }
    return {
      ranges: {
        deviceRdpPort: range(rangesRaw.deviceRdpPort, 15000, 15999),
        mappingTunnelPort: range(rangesRaw.mappingTunnelPort, 20000, 29999)
      },
      sshTemplates: { device: devTpl, mapping: mapTpl },
      ssh: {
        host: host || window.location.hostname,
        hostFromServer: !!host,
        user: user || '<vps-user>',
        userFromServer: !!user
      },
      devices: devices
    };
  }

  function sshEndpoint() {
    var t = state.tunnel.data;
    return {
      host: (t && t.ssh && t.ssh.host) || window.location.hostname,
      user: (t && t.ssh && t.ssh.user) || '<vps-user>'
    };
  }

  function buildSshCommand(kind, item) {
    if (!item) return '';
    var t = state.tunnel.data;
    var defDeviceTpl = 'ssh -R <rdpPort>:127.0.0.1:3389 <vps-user>@<vps-host>';
    var defMapTpl = 'ssh -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@<vps-host>';
    var tpl = kind === 'device'
      ? ((t && t.sshTemplates && t.sshTemplates.device) || defDeviceTpl)
      : ((t && t.sshTemplates && t.sshTemplates.mapping) || defMapTpl);
    var ep = sshEndpoint();
    var cmd = tpl;
    if (kind === 'device') {
      if (item.rdpPort === undefined || item.rdpPort === null || item.rdpPort === '' || Number(item.rdpPort) <= 0) return '';
      cmd = cmd.replace(/<rdpPort>/g, String(item.rdpPort));
    } else {
      if (item.tunnelPort === undefined || item.tunnelPort === null || item.tunnelPort === '' || Number(item.tunnelPort) <= 0) return '';
      if (item.targetPort === undefined || item.targetPort === null || item.targetPort === '') return '';
      cmd = cmd.replace(/<tunnelPort>/g, String(item.tunnelPort));
      cmd = cmd.replace(/<targetPort>/g, String(item.targetPort));
    }
    cmd = cmd.replace(/<vps-user>/g, ep.user).replace(/<vps-host>/g, ep.host);
    return cmd;
  }

  /* ------------------------------------------------------------
   * 渲染：我的隧道端口
   * ---------------------------------------------------------- */
  function renderTunnel() {
    var el = $('#tunnelBody');
    if (!el) return;
    var t = state.tunnel;
    if (!t.loaded) {
      if (t.error) {
        el.innerHTML = '<div class="list-state state-error" role="alert">' +
          '<span class="state-ico" aria-hidden="true">' + ICONS.alert + '</span>' +
          '<span class="state-title">隧道信息加载失败</span>' +
          '<span class="state-sub">' + esc(t.error) + '</span>' +
          '<button type="button" class="btn btn-soft btn-sm" data-action="retry-lists">重试</button>' +
        '</div>';
      } else {
        el.innerHTML = '<div class="list-state" role="status">' +
          '<span class="spinner spinner--sm" aria-hidden="true"></span>' +
          '<span class="state-sub">正在加载隧道端口…</span>' +
        '</div>';
      }
      return;
    }
    var d = t.data || normalizeTunnel({});
    var r1 = d.ranges.deviceRdpPort, r2 = d.ranges.mappingTunnelPort;
    var ep = d.ssh;
    el.innerHTML = '<div class="tunnel-info">' +
      '<div class="tunnel-ranges">' +
        '<span class="range-pill">设备 rdpPort <b>' + esc(r1.min + '–' + r1.max) + '</b></span>' +
        '<span class="range-pill">映射 tunnelPort <b>' + esc(r2.min + '–' + r2.max) + '</b></span>' +
      '</div>' +
      '<ol class="tunnel-steps">' +
        '<li>端口由系统自动分配，请不要自行修改、重复使用或占用。</li>' +
        '<li>在需要被访问的本机终端里执行对应设备 / 映射下面的 <code>ssh -R …</code> 命令，执行成功后保持该终端窗口不要关闭。</li>' +
        '<li>设备隧道把本机 <code>3389</code> 转发到 rdpPort（远程桌面 / 保活）；映射隧道把本机 <code>targetPort</code> 转发到 tunnelPort（专属访问地址）。</li>' +
      '</ol>' +
      '<div class="tunnel-endpoint"><span>SSH 目标：</span><code>' + esc(ep.user + '@' + ep.host) + '</code>' +
        (ep.userFromServer ? '' : '<span class="tunnel-note">命令中的 &lt;vps-user&gt; 请替换为你的 VPS SSH 用户名。</span>') +
        (ep.hostFromServer ? '' : '<span class="tunnel-note">主机默认取当前访问域名（按 account/tunnel 返回优先）。</span>') +
      '</div>' +
    '</div>';
  }

  /* ------------------------------------------------------------
   * 渲染：我的设备（rdpPort + ssh -R 命令）
   * ---------------------------------------------------------- */
  function renderDevices() {
    var el = $('#deviceList');
    var countEl = $('#deviceCount');
    if (!el) return;
    var t = state.tunnel;
    if (!t.loaded) {
      if (countEl) countEl.textContent = '0';
      el.innerHTML = t.error ? errorState('设备加载失败', t.error, 'retry-lists') : loadingState('正在加载设备…');
      return;
    }
    var devices = (t.data && t.data.devices) || [];
    if (countEl) countEl.textContent = String(devices.length);
    if (devices.length === 0) {
      el.innerHTML = emptyState('device', '还没有绑定设备', '在妍宇远程客户端绑定设备后，这里会显示系统分配的 rdpPort 与 ssh -R 命令。');
      return;
    }
    el.innerHTML = devices.map(function (d) {
      var online = d.online ? '<span class="badge badge--ok">在线</span>' : '<span class="badge badge--off">离线</span>';
      var portText = (d.rdpPort === undefined || d.rdpPort === null || d.rdpPort === '') ? '—' : String(d.rdpPort);
      var cmd = buildSshCommand('device', d);
      var ssh = cmd
        ? '<div class="ssh-row">' +
            '<code class="ssh-cmd" title="复制后在本机（需能 SSH 到 VPS）执行">' + esc(cmd) + '</code>' +
            copyButton(cmd, '复制设备 ' + (d.name || d.id) + ' 的 ssh -R 命令', '已复制 SSH 命令') +
          '</div>'
        : '<div class="ssh-row"><span class="ssh-missing">rdpPort 尚未分配，绑定完成后刷新本页即可生成 ssh -R 命令。</span></div>';
      return '<li class="item item--device">' +
        '<div class="item-main">' +
          '<div class="item-head">' +
            '<span class="item-title">' + esc(d.name || d.id || '未命名设备') + '</span>' + online +
            '<span class="badge badge--role mono">rdpPort ' + esc(portText) + '</span>' +
          '</div>' +
          '<div class="item-meta">' +
            '<span class="item-target mono">' + esc(d.id || '—') + '</span>' +
            '<span class="dot" aria-hidden="true">·</span>' +
            '<span>本机 3389 → VPS ' + esc(portText) + '</span>' +
          '</div>' +
          ssh +
        '</div>' +
      '</li>';
    }).join('');
  }

  function renderAddresses() {
    var el = $('#addressList');
    if (!el) return;
    var user = state.user;
    if (!user || !user.username) { el.innerHTML = ''; return; }
    var username = String(user.username);
    var adminUrl = PUBLIC_BASE + '/' + encodeURIComponent(username) + '/admin/';
    var rows = [];

    rows.push(
      '<li class="addr addr--admin">' +
        '<div class="addr-main">' +
          '<div class="addr-head"><span class="addr-label">白名单后台</span><span class="badge badge--role">本后台</span></div>' +
          '<a class="addr-url" href="' + esc(adminUrl) + '" target="_blank" rel="noopener noreferrer">' + esc(adminUrl) + '</a>' +
        '</div>' +
        copyButton(adminUrl, '复制白名单后台的访问地址') +
      '</li>'
    );

    if (!state.loadedMappings) {
      var hint = state.mappingsError ? ('端口映射地址加载失败：' + state.mappingsError) : '正在加载端口映射地址…';
      rows.push(
        '<li class="addr addr--state"><div class="addr-main">' +
          '<div class="addr-head"><span class="addr-label">端口映射地址</span></div>' +
          '<div class="addr-hint">' + esc(hint) + '</div>' +
        '</div></li>'
      );
    } else if (state.mappings.length === 0) {
      rows.push(
        '<li class="addr addr--state"><div class="addr-main">' +
          '<div class="addr-head"><span class="addr-label">端口映射地址</span></div>' +
          '<div class="addr-hint">还没有端口映射；在下方添加后，每个别名的专属地址会立即显示在这里。</div>' +
        '</div></li>'
      );
    } else {
      state.mappings.forEach(function (m) {
        var alias = String(m.alias || '');
        if (!alias) return;
        var url = PUBLIC_BASE + '/' + encodeURIComponent(username) + '/' + encodeURIComponent(alias) + '/';
        var proto = String(m.protocol || '').toLowerCase() === 'ws' ? 'ws' : 'http';
        var protoBadge = '<span class="badge ' + (proto === 'ws' ? 'badge--ws' : 'badge--http') + '">' + (proto === 'ws' ? 'WS' : 'HTTP') + '</span>';
        var offBadge = m.enabled ? '' : '<span class="badge badge--off">未启用</span>';
        rows.push(
          '<li class="addr">' +
            '<div class="addr-main">' +
              '<div class="addr-head"><span class="addr-label mono">' + esc(alias) + '</span>' + protoBadge + offBadge + '</div>' +
              '<a class="addr-url" href="' + esc(url) + '" target="_blank" rel="noopener noreferrer">' + esc(url) + '</a>' +
            '</div>' +
            copyButton(url, '复制端口映射 ' + alias + ' 的访问地址') +
          '</li>'
        );
      });
    }
    el.innerHTML = rows.join('');
  }

  /* ------------------------------------------------------------
   * 渲染：列表状态 / 列表
   * ---------------------------------------------------------- */
  function emptyState(iconName, title, sub) {
    return '<li class="list-state">' +
      '<span class="state-ico" aria-hidden="true">' + (ICONS[iconName] || ICONS.globe) + '</span>' +
      '<span class="state-title">' + esc(title) + '</span>' +
      '<span class="state-sub">' + esc(sub) + '</span>' +
    '</li>';
  }

  function loadingState(text) {
    return '<li class="list-state" role="status">' +
      '<span class="spinner spinner--sm" aria-hidden="true"></span>' +
      '<span class="state-sub">' + esc(text) + '</span>' +
    '</li>';
  }

  function errorState(title, message, retryAction) {
    return '<li class="list-state state-error" role="alert">' +
      '<span class="state-ico" aria-hidden="true">' + ICONS.alert + '</span>' +
      '<span class="state-title">' + esc(title) + '</span>' +
      '<span class="state-sub">' + esc(message) + '</span>' +
      '<button type="button" class="btn btn-soft btn-sm" data-action="' + esc(retryAction) + '">重试</button>' +
    '</li>';
  }

  function deleteButton(action, id, label) {
    return '<button type="button" class="btn btn-danger-soft btn-sm" data-action="' + action + '" data-id="' + esc(String(id)) + '" aria-label="' + esc(label) + '">' +
      ICONS.trash + '<span class="label">删除</span></button>';
  }

  function renderWhitelist() {
    var el = $('#whitelistList');
    var countEl = $('#wlCount');
    if (!el) return;
    if (countEl) countEl.textContent = String(state.loadedWhitelist ? state.whitelist.length : 0);

    if (!state.loadedWhitelist) {
      if (state.whitelistError) {
        el.innerHTML = errorState('白名单加载失败', state.whitelistError, 'retry-lists');
      } else {
        el.innerHTML = loadingState('正在加载白名单…');
      }
      return;
    }
    if (state.whitelist.length === 0) {
      el.innerHTML = emptyState('shield', '还没有白名单规则', '在上方添加 IP 或 CIDR，只有命中的来源才能访问端口映射。');
      return;
    }
    el.innerHTML = state.whitelist.map(function (w) {
      var spec = String(w.spec || '');
      var kind = spec.indexOf('/') !== -1 ? 'CIDR' : 'IP';
      var noteText = w.note && String(w.note).trim() ? String(w.note) : '未填写备注';
      return '<li class="item">' +
        '<div class="item-main">' +
          '<div class="item-head"><span class="item-title mono">' + esc(spec) + '</span><span class="badge badge--role">' + kind + '</span></div>' +
          '<div class="item-meta">' +
            '<span class="item-note">' + esc(noteText) + '</span>' +
            '<span class="dot" aria-hidden="true">·</span>' +
            '<span class="item-time" title="创建时间">' + esc(fmtTime(w.createdAt)) + '</span>' +
          '</div>' +
        '</div>' +
        '<div class="item-actions">' + deleteButton('delete-whitelist', w.id, '删除白名单规则 ' + spec) + '</div>' +
      '</li>';
    }).join('');
  }

  function renderMappings() {
    var el = $('#mappingList');
    var countEl = $('#mapCount');
    if (!el) return;
    if (countEl) countEl.textContent = String(state.loadedMappings ? state.mappings.length : 0);

    if (!state.loadedMappings) {
      if (state.mappingsError) {
        el.innerHTML = errorState('端口映射加载失败', state.mappingsError, 'retry-lists');
      } else {
        el.innerHTML = loadingState('正在加载端口映射…');
      }
      return;
    }
    if (state.mappings.length === 0) {
      el.innerHTML = emptyState('globe', '还没有端口映射', '在上方添加别名与目标端口，即可获得专属访问地址。');
      return;
    }
    el.innerHTML = state.mappings.map(function (m) {
      var alias = String(m.alias || '');
      var protocol = String(m.protocol || '').toLowerCase() === 'ws' ? 'ws' : 'http';
      var protoBadge = '<span class="badge ' + (protocol === 'ws' ? 'badge--ws' : 'badge--http') + '">' + (protocol === 'ws' ? 'WS' : 'HTTP') + '</span>';
      var enabledBadge = m.enabled ? '<span class="badge badge--ok">已启用</span>' : '<span class="badge badge--off">未启用</span>';
      var host = String(m.targetHost || '127.0.0.1');
      var targetText = (m.targetPort === undefined || m.targetPort === null || m.targetPort === '') ? '—' : String(m.targetPort);
      var tunnelText = (m.tunnelPort === undefined || m.tunnelPort === null || m.tunnelPort === '') ? '—' : String(m.tunnelPort);
      var meta = [
        '<span class="item-target">隧道端口 <b class="mono">' + esc(tunnelText) + '</b></span>',
        '<span class="item-target">本机 <span class="mono">' + esc(host + ':' + targetText) + '</span></span>'
      ];
      if (m.note && String(m.note).trim()) meta.push('<span class="item-note">' + esc(String(m.note)) + '</span>');
      meta.push('<span class="item-time" title="创建时间">' + esc(fmtTime(m.createdAt)) + '</span>');
      var checked = m.enabled ? ' checked' : '';
      var cmd = buildSshCommand('mapping', m);
      var ssh = cmd
        ? '<div class="ssh-row">' +
            '<code class="ssh-cmd" title="复制后在本机（需能 SSH 到 VPS）执行">' + esc(cmd) + '</code>' +
            copyButton(cmd, '复制端口映射 ' + alias + ' 的 ssh -R 命令', '已复制 SSH 命令') +
          '</div>'
        : '<div class="ssh-row"><span class="ssh-missing">tunnelPort 尚未分配，刷新本页或重新添加映射后生成 ssh -R 命令。</span></div>';
      return '<li class="item item--mapping">' +
        '<div class="item-main">' +
          '<div class="item-head"><span class="item-title mono">' + esc(alias) + '</span>' + protoBadge + enabledBadge + '</div>' +
          '<div class="item-meta">' + meta.join('<span class="dot" aria-hidden="true">·</span>') + '</div>' +
          ssh +
        '</div>' +
        '<div class="item-actions">' +
          '<label class="switch" title="启用 / 禁用端口映射">' +
            '<input type="checkbox" role="switch" data-action="toggle-mapping" data-id="' + esc(String(m.id)) + '" aria-label="启用端口映射 ' + esc(alias) + '"' + checked + '>' +
            '<span aria-hidden="true"></span>' +
          '</label>' +
          deleteButton('delete-mapping', m.id, '删除端口映射 ' + alias) +
        '</div>' +
      '</li>';
    }).join('');
  }

  /* ------------------------------------------------------------
   * 加载数据
   * ---------------------------------------------------------- */
  async function loadAll() {
    var seq = ++loadSeq;
    var results = await Promise.allSettled([api('/whitelist'), api('/mappings'), api('/account/tunnel')]);
    if (seq !== loadSeq) return;
    for (var i = 0; i < results.length; i++) {
      var r0 = results[i];
      if (r0.status === 'rejected' && r0.reason && r0.reason.status === 401) {
        expireSession();
        return;
      }
    }
    var errors = [];

    var wl = results[0];
    if (wl.status === 'fulfilled') {
      if (wl.value && Array.isArray(wl.value.items)) {
        state.whitelist = wl.value.items;
        state.loadedWhitelist = true;
        state.whitelistError = '';
      } else {
        state.whitelistError = '服务器返回的数据格式异常';
        errors.push('白名单：服务器返回的数据格式异常');
      }
    } else {
      state.whitelistError = (wl.reason && wl.reason.message) || '加载失败';
      errors.push('白名单加载失败：' + state.whitelistError);
    }

    var mp = results[1];
    if (mp.status === 'fulfilled') {
      if (mp.value && Array.isArray(mp.value.items)) {
        state.mappings = mp.value.items;
        state.loadedMappings = true;
        state.mappingsError = '';
      } else {
        state.mappingsError = '服务器返回的数据格式异常';
        errors.push('端口映射：服务器返回的数据格式异常');
      }
    } else {
      state.mappingsError = (mp.reason && mp.reason.message) || '加载失败';
      errors.push('端口映射加载失败：' + state.mappingsError);
    }

    var tn = results[2];
    if (tn.status === 'fulfilled') {
      if (tn.value && typeof tn.value === 'object') {
        state.tunnel.raw = tn.value;
        state.tunnel.data = normalizeTunnel(tn.value);
        state.tunnel.loaded = true;
        state.tunnel.error = '';
      } else {
        state.tunnel.error = '服务器返回的数据格式异常';
        errors.push('隧道信息：服务器返回的数据格式异常');
      }
    } else {
      state.tunnel.error = (tn.reason && tn.reason.message) || '加载失败';
      errors.push('隧道信息加载失败：' + state.tunnel.error);
    }

    renderTunnel();
    renderDevices();
    renderAddresses();
    renderWhitelist();
    renderMappings();
    if (errors.length) toast(errors.join('；'), 'error');
  }

  /* ------------------------------------------------------------
   * 登录态
   * ---------------------------------------------------------- */
  function resetAppState() {
    clearPendingConfirm();
    clearMismatchRedirect();
    loadSeq++;
    state.user = null;
    state.whitelist = [];
    state.mappings = [];
    state.loadedWhitelist = false;
    state.loadedMappings = false;
    state.whitelistError = '';
    state.mappingsError = '';
    state.tunnel.raw = null;
    state.tunnel.data = null;
    state.tunnel.loaded = false;
    state.tunnel.error = '';

    var ids = { currentUsername: '', heroUsername: '' };
    Object.keys(ids).forEach(function (id) { var el = document.getElementById(id); if (el) el.textContent = ids[id]; });
    var avatar = $('#avatarLetter');
    if (avatar) avatar.textContent = '·';
    ['addressList', 'whitelistList', 'mappingList', 'tunnelBody', 'deviceList'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.innerHTML = '';
    });
    var wlc = $('#wlCount'); if (wlc) wlc.textContent = '0';
    var mc = $('#mapCount'); if (mc) mc.textContent = '0';
    var dc = $('#deviceCount'); if (dc) dc.textContent = '0';
    var adminEntry = $('#adminEntry');
    if (adminEntry) { adminEntry.hidden = true; adminEntry.setAttribute('href', BASE_PATH + '/admin/'); }
    var wf = $('#whitelistForm'); if (wf) { wf.reset(); showFormError($('#wlError'), ''); clearInvalid(wf); }
    var mf = $('#mappingForm'); if (mf) { mf.reset(); showFormError($('#mapError'), ''); clearInvalid(mf); }
  }

  // role === 'admin' 时在顶部显示「项目总后台」入口（指向 <BASE_PATH>/admin/）
  function updateAdminEntry() {
    var a = $('#adminEntry');
    if (!a) return;
    var isAdmin = !!(state.user && state.user.role === 'admin');
    a.setAttribute('href', BASE_PATH + '/admin/');
    a.hidden = !isAdmin;
    if (isAdmin) a.setAttribute('title', '进入项目总后台（超级管理员）');
    else a.removeAttribute('title');
  }

  function showLogin() {
    clearMismatchRedirect();
    showView('login');
    showFormError($('#loginError'), '');
    clearInvalid($('#loginForm'));
    var pw = $('#loginPassword');
    if (pw) pw.value = '';
    setPasswordVisible(false);
    updateLoginPathHint(); // 当前访问的是 <path-username> 的后台，请使用该账号登录
    focusLogin();
  }

  function expireSession() {
    var now = Date.now();
    if (now - lastExpireAt < 1200) return;
    lastExpireAt = now;
    setToken('');
    resetAppState();
    showLogin();
    toast('登录已过期，请重新登录', 'error');
  }

  function enterApp(user) {
    // 最后一道防线：账号必须与 URL 路径里的 <username> 一致，否则不渲染任何数据、提示并跳转
    if (!enforcePathUser(user)) return;
    clearMismatchRedirect();
    state.user = user;
    state.whitelist = [];
    state.mappings = [];
    state.loadedWhitelist = false;
    state.loadedMappings = false;
    state.whitelistError = '';
    state.mappingsError = '';
    state.tunnel.raw = null;
    state.tunnel.data = null;
    state.tunnel.loaded = false;
    state.tunnel.error = '';
    var name = user && user.username ? String(user.username) : '';
    var cur = $('#currentUsername'); if (cur) cur.textContent = name;
    var hero = $('#heroUsername'); if (hero) hero.textContent = name;
    var avatar = $('#avatarLetter'); if (avatar) avatar.textContent = name ? name.charAt(0).toUpperCase() : '·';
    updateAdminEntry();
    showView('app');
    renderTunnel();
    renderDevices();
    renderAddresses();
    renderWhitelist();
    renderMappings();
    loadAll();
  }

  async function boot() {
    if (!getToken()) {
      showLogin();
      return;
    }
    showView('boot');
    try {
      var data = await api('/auth/me');
      if (!data || !data.user || !data.user.username) {
        var bad = new Error('登录信息响应异常，请稍后重试');
        bad.status = 0;
        throw bad;
      }
      enterApp(data.user);
    } catch (err) {
      if (err && err.status === 401) {
        expireSession();
      } else {
        showLogin();
        toast((err && err.message) || '验证登录状态失败，请重新登录', 'error');
      }
    }
  }

  /* ------------------------------------------------------------
   * 事件：登录 / 退出
   * ---------------------------------------------------------- */
  async function handleLoginSubmit(e) {
    e.preventDefault();
    if (loginBusy) return;
    var userInput = $('#loginUsername');
    var passInput = $('#loginPassword');
    var btn = $('#loginSubmit');
    var errEl = $('#loginError');
    if (!userInput || !passInput) return;
    var username = userInput.value.trim();
    var password = passInput.value;

    if (!username) {
      markInvalid(userInput, true);
      showFormError(errEl, '请输入用户名');
      toast('请输入用户名', 'error');
      userInput.focus();
      return;
    }
    if (!password) {
      markInvalid(passInput, true);
      showFormError(errEl, '请输入密码');
      toast('请输入密码', 'error');
      passInput.focus();
      return;
    }

    loginBusy = true;
    setButtonBusy(btn, true, '登录中…');
    showFormError(errEl, '');
    try {
      var data = await api('/auth/login', {
        method: 'POST',
        auth: false,
        body: { username: username, password: password }
      });
      if (!data || !data.token || !data.user || !data.user.username) {
        throw new Error('登录响应异常，请稍后重试');
      }
      setToken(data.token);
      passInput.value = '';
      showFormError(errEl, '');
      if (!pathUsernameMatches(data.user)) {
        // 用别的账号在 /<other>/admin/ 登录：不进入本页后台，提示并跳到该账号自己的后台地址
        redirectToOwnAdmin(data.user);
        return;
      }
      toast('欢迎回来，' + data.user.username, 'success');
      enterApp(data.user);
    } catch (err) {
      var message = (err && err.message) || '登录失败，请稍后重试';
      showFormError(errEl, message);
      toast(message, 'error');
      if (err && err.status === 401) {
        markInvalid(passInput, true);
        passInput.focus();
        try { passInput.select(); } catch (e2) { /* ignore */ }
      }
    } finally {
      loginBusy = false;
      setButtonBusy(btn, false, '');
    }
  }

  async function handleLogout() {
    if (logoutBusy) return;
    logoutBusy = true;
    var btn = $('#logoutBtn');
    setButtonBusy(btn, true, '退出中…');
    try { await api('/auth/logout', { method: 'POST' }); } catch (err) { /* 本地状态仍需清理 */ }
    setToken('');
    resetAppState();
    showLogin();
    toast('已退出登录', 'success');
    logoutBusy = false;
    setButtonBusy(btn, false, '');
  }

  /* ------------------------------------------------------------
   * 事件：添加白名单 / 添加映射
   * ---------------------------------------------------------- */
  async function handleWhitelistSubmit(e) {
    e.preventDefault();
    if (wlBusy) return;
    var specInput = $('#wlSpec');
    var noteInput = $('#wlNote');
    var btn = $('#wlSubmit');
    var errEl = $('#wlError');
    if (!specInput || !noteInput) return;

    var parsed = parseSpec(specInput.value);
    if (!parsed) {
      var msg = '请输入有效的 IP 或 CIDR，例如 203.0.113.10 或 203.0.113.0/24';
      markInvalid(specInput, true);
      showFormError(errEl, msg);
      toast(msg, 'error');
      specInput.focus();
      return;
    }
    var note = noteInput.value.trim();

    wlBusy = true;
    setButtonBusy(btn, true, '添加中…');
    showFormError(errEl, '');
    markInvalid(specInput, false);
    try {
      await api('/whitelist', { method: 'POST', body: { spec: parsed.spec, note: note } });
      var form = $('#whitelistForm');
      if (form) form.reset();
      clearInvalid(form);
      toast('已添加白名单规则', 'success');
      await loadAll();
    } catch (err) {
      if (err && err.status === 401) {
        expireSession();
      } else {
        var message = (err && err.message) || '添加失败';
        showFormError(errEl, message);
        toast(message, 'error');
      }
    } finally {
      wlBusy = false;
      setButtonBusy(btn, false, '');
    }
  }

  async function handleMappingSubmit(e) {
    e.preventDefault();
    if (mapBusy) return;
    var aliasInput = $('#mapAlias');
    var portInput = $('#mapPort');
    var protoInput = $('#mapProtocol');
    var noteInput = $('#mapNote');
    var btn = $('#mapSubmit');
    var errEl = $('#mapError');
    if (!aliasInput || !portInput || !protoInput || !noteInput) return;

    var alias = aliasInput.value.trim().toLowerCase();
    aliasInput.value = alias;
    markInvalid(aliasInput, false);
    markInvalid(portInput, false);

    if (!/^[a-z0-9_-]{2,32}$/.test(alias)) {
      var aliasMsg = '别名需为 2-32 位小写字母、数字、下划线或连字符';
      markInvalid(aliasInput, true);
      showFormError(errEl, aliasMsg);
      toast(aliasMsg, 'error');
      aliasInput.focus();
      return;
    }
    if (alias === 'admin') {
      var reservedMsg = '别名不能使用系统保留字 admin，请更换一个';
      markInvalid(aliasInput, true);
      showFormError(errEl, reservedMsg);
      toast(reservedMsg, 'error');
      aliasInput.focus();
      return;
    }
    var portRaw = portInput.value.trim();
    if (!/^\d{1,5}$/.test(portRaw) || Number(portRaw) < 1 || Number(portRaw) > 65535) {
      var portMsg = '目标端口需为 1-65535 之间的整数';
      markInvalid(portInput, true);
      showFormError(errEl, portMsg);
      toast(portMsg, 'error');
      portInput.focus();
      return;
    }
    var protocol = protoInput.value === 'ws' ? 'ws' : 'http';
    var note = noteInput.value.trim();

    mapBusy = true;
    setButtonBusy(btn, true, '添加中…');
    showFormError(errEl, '');
    try {
      await api('/mappings', {
        method: 'POST',
        body: { alias: alias, targetHost: '127.0.0.1', targetPort: Number(portRaw), protocol: protocol, note: note }
      });
      var form = $('#mappingForm');
      if (form) form.reset();
      clearInvalid(form);
      toast('已添加端口映射', 'success');
      await loadAll();
    } catch (err) {
      if (err && err.status === 401) {
        expireSession();
      } else {
        var message = (err && err.message) || '添加失败';
        showFormError(errEl, message);
        toast(message, 'error');
      }
    } finally {
      mapBusy = false;
      setButtonBusy(btn, false, '');
    }
  }

  /* ------------------------------------------------------------
   * 事件：删除（两步确认）、复制、重试、开关
   * ---------------------------------------------------------- */
  function clearPendingConfirm() {
    if (!pendingConfirm) return;
    var p = pendingConfirm;
    pendingConfirm = null;
    clearTimeout(p.timer);
    var btn = p.btn;
    if (btn && btn.isConnected) {
      btn.classList.remove('is-confirming');
      btn.dataset.confirming = '0';
      btn.removeAttribute('title');
      var label = btn.querySelector('.label');
      if (label) label.textContent = '删除';
    }
  }

  async function handleDeleteClick(btn, kind) {
    if (btn.dataset.confirming !== '1') {
      clearPendingConfirm();
      btn.dataset.confirming = '1';
      btn.classList.add('is-confirming');
      btn.setAttribute('title', '再次点击确认删除');
      var lab0 = btn.querySelector('.label');
      if (lab0) lab0.textContent = '确认删除';
      pendingConfirm = { btn: btn, timer: setTimeout(clearPendingConfirm, 3500) };
      return;
    }
    clearPendingConfirm();
    btn.disabled = true;
    var label = btn.querySelector('.label');
    if (label) label.textContent = '删除中…';
    var id = btn.dataset.id || '';
    var path = (kind === 'whitelist' ? '/whitelist/' : '/mappings/') + encodeURIComponent(id);
    try {
      await api(path, { method: 'DELETE' });
      // 乐观移除，列表/访问地址立即反映删除；随后以服务端数据刷新
      if (kind === 'whitelist') {
        state.whitelist = state.whitelist.filter(function (w) { return String(w.id) !== String(id); });
      } else {
        state.mappings = state.mappings.filter(function (m) { return String(m.id) !== String(id); });
      }
      renderAddresses();
      renderWhitelist();
      renderMappings();
      toast(kind === 'whitelist' ? '已删除白名单规则' : '已删除端口映射', 'success');
      await loadAll();
    } catch (err) {
      if (err && err.status === 401) {
        expireSession();
      } else {
        toast((err && err.message) || '删除失败', 'error');
        if (btn.isConnected) {
          btn.disabled = false;
          if (label) label.textContent = '删除';
        }
      }
    }
  }

  function handleToggleChange(input) {
    var id = input.dataset.id || '';
    var enabled = !!input.checked;
    input.disabled = true;
    api('/mappings/' + encodeURIComponent(id), { method: 'PATCH', body: { enabled: enabled } })
      .then(function () {
        toast(enabled ? '已启用端口映射' : '已禁用端口映射', 'success');
        // 先同步本地状态，避免等待刷新期间开关停留在不可用状态
        state.mappings = state.mappings.map(function (m) {
          return String(m.id) === String(id) ? Object.assign({}, m, { enabled: enabled }) : m;
        });
        renderAddresses();
        renderMappings();
        return loadAll();
      })
      .catch(function (err) {
        if (err && err.status === 401) {
          expireSession();
          return;
        }
        toast((err && err.message) || '更新失败', 'error');
        if (input.isConnected) {
          input.checked = !enabled;
          input.disabled = false;
        }
      });
  }

  /* ------------------------------------------------------------
   * 事件绑定
   * ---------------------------------------------------------- */
  function bindEvents() {
    var loginForm = $('#loginForm');
    if (loginForm) loginForm.addEventListener('submit', handleLoginSubmit);

    var wlForm = $('#whitelistForm');
    if (wlForm) wlForm.addEventListener('submit', handleWhitelistSubmit);

    var mapForm = $('#mappingForm');
    if (mapForm) mapForm.addEventListener('submit', handleMappingSubmit);

    var logoutBtn = $('#logoutBtn');
    if (logoutBtn) logoutBtn.addEventListener('click', handleLogout);

    // 防串号提示页：立即前往自己的后台
    var mismatchGo = $('#mismatchGo');
    if (mismatchGo) mismatchGo.addEventListener('click', function () { goMismatchTarget(); });

    // 其它标签页登录/退出（共用 yy_token）→ 立即 reload，重新走 /auth/me 与路径账号校验，避免沿用旧身份/旧数据
    window.addEventListener('storage', function (e) {
      if (e.key === TOKEN_KEY || e.key === null) window.location.reload();
    });

    var pwToggle = $('#pwToggle');
    if (pwToggle) {
      pwToggle.addEventListener('click', function () {
        var pw = $('#loginPassword');
        if (pw) setPasswordVisible(pw.type === 'password');
      });
    }

    var loginUser = $('#loginUsername');
    if (loginUser) loginUser.addEventListener('input', function () { markInvalid(loginUser, false); });

    [wlForm, mapForm].forEach(function (form) {
      if (!form) return;
      var onEdit = function (e) {
        if (e.target && e.target.closest) {
          var field = e.target.closest('.field');
          if (field) field.classList.remove('has-error');
          if (e.target.removeAttribute) e.target.removeAttribute('aria-invalid');
        }
        var err = form.querySelector('.form-error');
        if (err) { err.hidden = true; err.textContent = ''; }
      };
      form.addEventListener('input', onEdit);
      form.addEventListener('change', onEdit);
    });

    // 别名输入时自动转小写，保持光标位置
    var aliasInput = $('#mapAlias');
    if (aliasInput) {
      aliasInput.addEventListener('input', function () {
        var start = aliasInput.selectionStart;
        var end = aliasInput.selectionEnd;
        var lower = aliasInput.value.toLowerCase();
        if (lower !== aliasInput.value) {
          aliasInput.value = lower;
          try { aliasInput.setSelectionRange(start, end); } catch (e) { /* ignore */ }
        }
      });
    }

    document.addEventListener('click', function (e) {
      var target = e.target && e.target.closest ? e.target.closest('[data-action]') : null;
      if (!target) { clearPendingConfirm(); return; }
      var action = target.dataset.action;
      if (action !== 'delete-whitelist' && action !== 'delete-mapping') clearPendingConfirm();

      if (action === 'copy') {
        var url = target.dataset.copy || '';
        var okMsg = target.dataset.copyMsg || '访问地址已复制';
        copyText(url).then(function (ok) {
          if (ok) toast(okMsg, 'success');
          else toast('复制失败，请手动选择内容后复制', 'error');
        });
      } else if (action === 'delete-whitelist') {
        handleDeleteClick(target, 'whitelist');
      } else if (action === 'delete-mapping') {
        handleDeleteClick(target, 'mapping');
      } else if (action === 'retry-lists') {
        loadAll();
      }
    });

    document.addEventListener('change', function (e) {
      var input = e.target && e.target.closest ? e.target.closest('input[data-action="toggle-mapping"]') : null;
      if (!input) return;
      handleToggleChange(input);
    });

    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') clearPendingConfirm();
    });
  }

  /* ------------------------------------------------------------
   * 启动
   * ---------------------------------------------------------- */
  function init() {
    VIEWS.boot = $('#bootView');
    VIEWS.login = $('#loginView');
    VIEWS.mismatch = $('#mismatchView');
    VIEWS.app = $('#appView');
    bindEvents();
    boot();
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();

  // 便于自测与排障：仅暴露只读的诊断信息
  window.__YY_ADMIN__ = {
    apiBase: API_BASE,
    basePath: BASE_PATH,
    publicBase: PUBLIC_BASE,
    resolveBasePath: resolveBasePath,
    getToken: getToken,
    parseSpec: parseSpec,
    normalizeTunnel: normalizeTunnel,
    pathUsernameFrom: pathUsernameFrom,
    getPathUsername: getPathUsername,
    buildOwnAdminPath: buildOwnAdminPath
  };
})();
