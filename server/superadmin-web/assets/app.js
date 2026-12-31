/* ============================================================
 * 依宇远程 · 项目总后台（超级管理员后台）
 * 纯原生 JS + fetch，无第三方依赖、无外网请求。
 * 访问路径：<BASE_PATH>/admin/（定稿：根路径 /admin/，后端由 /admin/ 托管本目录）
 * - 静态资源：相对路径 assets/...
 * - 登录：POST {BASE_PATH}/api/v1/auth/login（token 存 localStorage.yy_token，与用户后台共用）
 * - 管理接口：{BASE_PATH}/api/admin/...
 * - BASE_PATH：优先 window.YANYU_BASE_PATH（字符串，含空串）；否则从 location.pathname 推导
 *   （/admin/ → ""；/yanyu/admin/ → "/yanyu"）；无法判断时退回 ""。
 * - 不使用 localStorage.yy_api_base（避免与用户后台的调试覆盖串用）。
 * ============================================================ */
(function () {
  'use strict';

  var TOKEN_KEY = 'yy_token';

  /* ------------------------------------------------------------
   * 基础工具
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

  function fmtTime(value) {
    if (value === undefined || value === null || value === '') return '—';
    var d = new Date(value);
    if (isNaN(d.getTime())) return String(value);
    function p(n) { return n < 10 ? '0' + n : String(n); }
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
  }

  /* 字段读取：按候选 key 顺序取第一个非 undefined/null 的值 */
  function val(obj, keys, fallback) {
    if (!obj) return fallback;
    for (var i = 0; i < keys.length; i++) {
      var v = obj[keys[i]];
      if (v !== undefined && v !== null) return v;
    }
    return fallback;
  }

  function str(v, fallback) {
    if (v === undefined || v === null || v === '') return fallback === undefined ? '—' : fallback;
    return String(v);
  }

  function numOrDash(v) {
    if (typeof v === 'number' && isFinite(v)) return String(v);
    if (v === undefined || v === null || v === '') return '—';
    return String(v);
  }

  function initialOf(name) {
    var s = String(name || '').trim();
    return s ? s.charAt(0).toUpperCase() : '·';
  }

  /* ------------------------------------------------------------
   * BASE_PATH 解析
   * ---------------------------------------------------------- */
  function resolveBasePath(pathname, injected) {
    var base;
    if (typeof injected === 'string') {
      base = injected; // 后端明确注入（空串表示根路径部署），不再看 pathname
    } else {
      var p = String(pathname || '/');
      var m = p.match(/^(.*?)\/admin(?:\/|$)/); // 超级管理员后台：<prefix>/admin/ → prefix（根路径 ""）
      if (m) {
        base = m[1];
      } else {
        var m2 = p.match(/^(.*?)\/[^\/]+\/admin(?:\/|$)/); // 兼容用户后台风格路径
        base = (m2 && m2[1] !== '') ? m2[1] : '';
      }
    }
    return base.replace(/\/+$/, '');
  }

  var BASE_PATH = resolveBasePath(window.location.pathname, window.YANYU_BASE_PATH);
  var AUTH_API = BASE_PATH + '/api/v1';
  var ADMIN_API = BASE_PATH + '/api/admin';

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

  /* ------------------------------------------------------------
   * 图标
   * ---------------------------------------------------------- */
  var ICONS = {
    toastCheck: '<svg class="toast-ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="m8.4 12.3 2.5 2.5 4.7-5"/></svg>',
    toastAlert: '<svg class="toast-ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 7.6v5.2"/><path d="M12 16.4h.01"/></svg>',
    alert: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3.6 21 19.4H3L12 3.6Z"/><path d="M12 9.6v4.4"/><path d="M12 16.8h.01"/></svg>',
    inbox: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 13.5 6.4 5.6h11.2L20 13.5v5.1a1.4 1.4 0 0 1-1.4 1.4H5.4A1.4 1.4 0 0 1 4 18.6v-5.1Z"/><path d="M4 13.5h4.6l1.2 2.2h4.4l1.2-2.2H20"/></svg>',
    users: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="9" cy="8.4" r="3.3"/><path d="M3.2 19.3c.7-3.2 3-5 5.8-5s5.1 1.8 5.8 5"/><path d="M16 5.6a3.2 3.2 0 0 1 0 5.9"/><path d="M17.4 14.6c2 .5 3.3 2.1 3.8 4.6"/></svg>',
    monitor: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3.2" y="4.2" width="17.6" height="11.6" rx="2.4"/><path d="M8.5 19.6h7"/><path d="M12 15.8v3.8"/></svg>',
    route: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 8h13"/><path d="m13.5 4.5 3.5 3.5-3.5 3.5"/><path d="M20 16H7"/><path d="M10.5 12.5 7 16l3.5 3.5"/></svg>',
    shield: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3.2 19 6v5.4c0 4.4-2.9 7.9-7 9.4-4.1-1.5-7-5-7-9.4V6l7-2.8Z"/><path d="m8.8 11.8 2.3 2.3 4.2-4.5"/></svg>',
    logs: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M8.4 6.2h11.4M8.4 12h11.4M8.4 17.8h11.4"/><circle cx="4.4" cy="6.2" r="1.1" fill="currentColor" stroke="none"/><circle cx="4.4" cy="12" r="1.1" fill="currentColor" stroke="none"/><circle cx="4.4" cy="17.8" r="1.1" fill="currentColor" stroke="none"/></svg>',
    pulse: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3.4 12.4h4.2l2.2-5.8 4.2 11.2 2-5.4h4.6"/></svg>',
    package: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3.5 20 7.5v9L12 20.5 4 16.5v-9L12 3.5Z"/><path d="M12 12v8.5"/><path d="M4 7.5l8 4.5 8-4.5"/></svg>'
  };

  /* ------------------------------------------------------------
   * 状态
   * ---------------------------------------------------------- */
  var state = {
    user: null,
    route: 'overview',
    overview: { data: null, loaded: false, error: '', seq: 0 },
    keepalive: { items: [], loaded: false, error: '', seq: 0, total: 0 },
    users: { items: [], loaded: false, error: '', query: '', seq: 0, total: 0, page: 1, size: 20 },
    devices: { items: [], loaded: false, error: '', query: '', seq: 0, total: 0 },
    mappings: { items: [], loaded: false, error: '', query: '', seq: 0, total: 0 },
    whitelist: { items: [], loaded: false, error: '', query: '', seq: 0, total: 0 },
    logs: { items: [], loaded: false, error: '', seq: 0, total: 0 },
    releases: { items: [], loaded: false, error: '', seq: 0, total: 0 },
    resetTarget: null,
  };

  var VIEWS = {};
  var pendingConfirm = null;
  var loginBusy = false;
  var logoutBusy = false;
  var resetBusy = false;
  var toggleBusy = null;
  var releaseToggleBusy = null;
  var releaseMandatoryBusy = null;
  var lastExpireAt = 0;
  // 软件版本上传（XMLHttpRequest + FormData 以拿到进度）
  var RELEASE_MAX_BYTES = 300 * 1024 * 1024;
  var releaseUpload = { busy: false, xhr: null };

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
      res = await fetch(BASE_PATH + path, {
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

  /* 列表响应兼容：数组 / {items} / {<key>} / 第一个数组字段 */
  function pickList(data, keys) {
    if (Array.isArray(data)) return data;
    if (!data || typeof data !== 'object') return null;
    for (var i = 0; i < keys.length; i++) {
      if (Array.isArray(data[keys[i]])) return data[keys[i]];
    }
    for (var k in data) {
      if (Object.prototype.hasOwnProperty.call(data, k) && Array.isArray(data[k])) return data[k];
    }
    return null;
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
   * 视图与表单辅助
   * ---------------------------------------------------------- */
  function showView(name) {
    Object.keys(VIEWS).forEach(function (key) {
      if (VIEWS[key]) VIEWS[key].hidden = key !== name;
    });
    if (document.body.dataset.view !== name) window.scrollTo(0, 0);
    document.body.dataset.view = name;
  }

  function canAutoFocus() {
    return !window.matchMedia || window.matchMedia('(pointer: fine)').matches;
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
   * 数据格式归一化
   * ---------------------------------------------------------- */
  function isUserDisabled(u) {
    var d = val(u, ['disabled'], undefined);
    if (typeof d === 'boolean') return d;
    var status = String(val(u, ['status'], '')).toLowerCase();
    return status === 'disabled' || status === 'banned' || status === 'inactive';
  }

  function roleLabel(role) {
    var r = String(role === undefined || role === null || role === '' ? 'user' : role);
    if (r === 'admin') return '管理员';
    if (r === 'user') return '普通用户';
    return r;
  }

  function normalizeUser(u) {
    u = u || {};
    return {
      id: val(u, ['id'], ''),
      username: String(val(u, ['username', 'name'], '')),
      email: String(val(u, ['email'], '')),
      role: String(val(u, ['role'], 'user')),
      disabled: isUserDisabled(u),
      createdAt: val(u, ['createdAt', 'created_at'], ''),
      lastLoginAt: val(u, ['lastLoginAt', 'last_login_at', 'lastLogin'], ''),
      deviceCount: val(u, ['deviceCount', 'device_count'], undefined),
      mappingCount: val(u, ['mappingCount', 'mapping_count'], undefined),
    };
  }

  function normalizeDevice(d) {
    d = d || {};
    return {
      id: String(val(d, ['id', 'deviceId', 'deviceID'], '')),
      username: String(val(d, ['username', 'user'], '')),
      name: String(val(d, ['name'], '')),
      online: val(d, ['online'], false) === true,
      lastSeen: val(d, ['lastSeen', 'last_seen', 'lastOnlineAt', 'lastOnline'], ''),
      rdpPort: val(d, ['rdpPort', 'rdp_port', 'port'], undefined),
    };
  }

  function normalizeMapping(m) {
    m = m || {};
    return {
      id: String(val(m, ['id'], '')),
      username: String(val(m, ['username', 'user'], '')),
      alias: String(val(m, ['alias'], '')),
      tunnelPort: val(m, ['tunnelPort', 'tunnel_port'], undefined),
      targetPort: val(m, ['targetPort', 'target_port'], undefined),
      protocol: String(val(m, ['protocol'], 'http')),
      enabled: val(m, ['enabled'], false) === true,
      createdAt: val(m, ['createdAt', 'created_at'], ''),
    };
  }

  function normalizeWhitelist(w) {
    w = w || {};
    return {
      id: String(val(w, ['id'], '')),
      username: String(val(w, ['username', 'user'], '')),
      spec: String(val(w, ['spec'], '')),
      note: String(val(w, ['note'], '')),
      createdAt: val(w, ['createdAt', 'created_at'], ''),
    };
  }

  function normalizeLog(l) {
    l = l || {};
    return {
      at: val(l, ['at', 'time', 'createdAt', 'timestamp'], ''),
      by: String(val(l, ['by', 'actor', 'username', 'user'], '')),
      action: String(val(l, ['action', 'type', 'op'], '')),
      target: String(val(l, ['target', 'object', 'resource'], '')),
      detail: val(l, ['detail', 'message', 'info'], ''),
    };
  }

  function normalizeKeepalive(k) {
    k = k || {};
    return {
      owner: String(val(k, ['owner', 'ownerId'], '')),
      deviceId: String(val(k, ['deviceId', 'device_id', 'device'], '')),
      deviceName: String(val(k, ['deviceName', 'device_name'], '')),
      username: String(val(k, ['username', 'user'], '')),
      state: String(val(k, ['state', 'status'], '')),
      pid: val(k, ['pid'], undefined),
      mode: String(val(k, ['mode'], '')),
      rdpPort: val(k, ['rdpPort', 'rdp_port'], undefined),
      width: val(k, ['width'], undefined),
      height: val(k, ['height'], undefined),
      startedAt: val(k, ['startedAt', 'started_at'], ''),
      lastSeen: val(k, ['lastSeen', 'last_seen'], ''),
      message: String(val(k, ['message', 'note', 'detail'], '')),
    };
  }

  /* 保活状态归一化：running / starting / stopped / error / other */
  function normalizeKeepaliveState(value) {
    var s = String(value === undefined || value === null ? '' : value).trim();
    var low = s.toLowerCase();
    if (low === 'running' || low === 'run' || low === 'active' || low === 'alive' || low === 'up' || s === '运行中' || s === '运行') {
      return { key: 'running', label: '运行中', badge: 'badge--ok' };
    }
    if (low === 'starting' || low === 'start' || low === 'pending' || low === 'launching' || low === 'restarting' || s === '启动中') {
      return { key: 'starting', label: '启动中', badge: 'badge--warn' };
    }
    if (low === 'stopped' || low === 'stop' || low === 'exited' || low === 'dead' || low === 'inactive' || s === '已停止' || s === '停止') {
      return { key: 'stopped', label: '已停止', badge: 'badge--muted' };
    }
    if (low === 'error' || low === 'failed' || low === 'failure' || low === 'crashed' || s === '异常' || s === '失败') {
      return { key: 'error', label: '异常', badge: 'badge--danger' };
    }
    return { key: 'other', label: s || '未知', badge: 'badge--muted' };
  }

  function isKeepaliveRunning(value) { return normalizeKeepaliveState(value).key === 'running'; }

  function extractTotal(data, fallback) {
    if (data && typeof data === 'object' && !Array.isArray(data)) {
      if (typeof data.total === 'number' && isFinite(data.total)) return data.total;
    }
    return fallback;
  }

  function countKeepaliveFromOverview(data) {
    if (!data || typeof data !== 'object') return null;
    var k = data.keepalive;
    if (k === undefined || k === null) return null;
    if (typeof k === 'number' && isFinite(k)) return k;
    if (typeof k === 'boolean') return k ? 1 : 0;
    if (typeof k === 'object') {
      var cand = [k.running, k.active, k.count, k.runningCount];
      for (var i = 0; i < cand.length; i++) {
        if (typeof cand[i] === 'number' && isFinite(cand[i])) return cand[i];
      }
    }
    return null;
  }

  function myId() { return state.user && state.user.id !== undefined && state.user.id !== null ? String(state.user.id) : ''; }
  function myName() { return state.user && state.user.username ? String(state.user.username) : ''; }

  function isSelfTarget(id, username) {
    if (id !== undefined && id !== null && myId() && String(id) === myId()) return true;
    if (username && myName() && String(username) === myName()) return true;
    return false;
  }
  function isSelfUser(u) { return isSelfTarget(u && u.id, u && u.username); }

  /* ------------------------------------------------------------
   * 渲染：通用片段
   * ---------------------------------------------------------- */
  function loadingState(text) {
    return '<div class="list-state" role="status">' +
      '<span class="spinner spinner--sm" aria-hidden="true"></span>' +
      '<span class="state-sub">' + esc(text) + '</span>' +
    '</div>';
  }

  function emptyState(iconName, title, sub) {
    return '<div class="list-state">' +
      '<span class="state-ico" aria-hidden="true">' + (ICONS[iconName] || ICONS.inbox) + '</span>' +
      '<span class="state-title">' + esc(title) + '</span>' +
      '<span class="state-sub">' + esc(sub) + '</span>' +
    '</div>';
  }

  function errorState(title, message, target) {
    return '<div class="list-state state-error" role="alert">' +
      '<span class="state-ico" aria-hidden="true">' + ICONS.alert + '</span>' +
      '<span class="state-title">' + esc(title) + '</span>' +
      '<span class="state-sub">' + esc(message) + '</span>' +
      '<button type="button" class="btn btn-soft btn-sm" data-action="refresh" data-target="' + esc(target) + '">重试</button>' +
    '</div>';
  }

  function td(label, html, cls) {
    return '<td data-label="' + esc(label) + '"' + (cls ? ' class="' + cls + '"' : '') + '><span class="cell-val">' + html + '</span></td>';
  }

  function tableHtml(headers, rows) {
    var head = headers.map(function (h) {
      var cls = [];
      if (h.num) cls.push('num');
      if (h.cls) cls.push(h.cls);
      return '<th' + (cls.length ? ' class="' + cls.join(' ') + '"' : '') + '>' + esc(h.label) + '</th>';
    }).join('');
    return '<div class="table-wrap"><table class="data"><thead><tr>' + head + '</tr></thead><tbody>' + rows.join('') + '</tbody></table></div>';
  }

  function roleBadge(role) {
    var r = String(role || 'user');
    return '<span class="badge ' + (r === 'admin' ? 'badge--role' : 'badge--muted') + '">' + esc(roleLabel(r)) + '</span>';
  }

  /* ------------------------------------------------------------
   * 渲染：概览
   * ---------------------------------------------------------- */
  function statCard(label, value, sub, icon, tone, action) {
    var inner = '<span class="stat-ico' + (tone ? ' stat-ico--' + tone : '') + '" aria-hidden="true">' + icon + '</span>' +
      '<div class="stat-body">' +
        '<div class="stat-label">' + esc(label) + '</div>' +
        '<div class="stat-value">' + esc(value) + '</div>' +
        '<div class="stat-sub">' + esc(sub) + '</div>' +
      '</div>' +
      (action ? '<span class="stat-go" aria-hidden="true">→</span>' : '');
    if (action) {
      return '<button type="button" class="stat-card stat-card--btn" data-action="' + esc(action) + '" title="' + esc(label) + '：点击进入保活进程页">' + inner + '</button>';
    }
    return '<div class="stat-card">' + inner + '</div>';
  }

  function extractOverview(data) {
    var d = data && typeof data === 'object' ? data : {};
    var dev = d.devices && typeof d.devices === 'object' ? d.devices : {};
    function countOf(v) {
      if (typeof v === 'number' && isFinite(v)) return v;
      if (v && typeof v === 'object') {
        if (typeof v.total === 'number' && isFinite(v.total)) return v.total;
        if (typeof v.count === 'number' && isFinite(v.count)) return v.count;
      }
      return 0;
    }
    var recent = Array.isArray(d.recentUsers) ? d.recentUsers : [];
    return {
      users: countOf(d.users),
      devicesTotal: countOf(dev.total !== undefined ? dev.total : d.devices),
      devicesOnline: countOf(dev.online),
      mappings: countOf(d.mappings),
      whitelist: countOf(d.whitelist),
      keepalive: countKeepaliveFromOverview(d),
      recentUsers: recent.map(normalizeUser),
    };
  }

  function renderOverview() {
    var el = $('#overviewBody');
    if (!el) return;
    var s = state.overview;
    if (!s.loaded) {
      el.innerHTML = '<div class="card">' + (s.error ? errorState('概览加载失败', s.error, 'overview') : loadingState('正在加载概览数据…')) + '</div>';
      return;
    }
    var d = s.data || extractOverview({});
    var onlineRate = d.devicesTotal > 0 ? Math.round(d.devicesOnline / d.devicesTotal * 100) : 0;
    var keepaliveValue = d.keepalive === null || d.keepalive === undefined ? '—' : String(d.keepalive);
    var keepaliveSub = d.keepalive === null || d.keepalive === undefined ? '保活数据暂不可用' : '运行中的保活进程';
    var stats =
      '<div class="stat-grid">' +
        statCard('用户总数', String(d.users), '已注册账号', ICONS.users, '') +
        statCard('设备总数', String(d.devicesTotal), '已绑定设备', ICONS.monitor, 'blue') +
        statCard('在线设备', String(d.devicesOnline), '在线率 ' + onlineRate + '%', ICONS.pulse, 'green') +
        statCard('映射数', String(d.mappings), '全部端口映射', ICONS.route, 'coral') +
        statCard('白名单数', String(d.whitelist), '全部 IP / CIDR 规则', ICONS.shield, '') +
        statCard('运行中保活', keepaliveValue, keepaliveSub, ICONS.pulse, 'green', 'go-keepalive') +
      '</div>';

    var recentHtml;
    if (!d.recentUsers.length) {
      recentHtml = emptyState('inbox', '还没有注册用户', '用户在客户端注册后会显示在这里。');
    } else {
      recentHtml = '<div class="recent-list">' + d.recentUsers.map(function (u) {
        return '<div class="recent-item">' +
          '<span class="avatar avatar--sm" aria-hidden="true">' + esc(initialOf(u.username)) + '</span>' +
          '<div class="recent-main">' +
            '<div class="recent-name"><span>' + esc(str(u.username)) + '</span>' + roleBadge(u.role) + (u.disabled ? '<span class="badge badge--danger">已禁用</span>' : '') + '</div>' +
            '<div class="recent-sub">' + esc(str(u.email)) + '</div>' +
          '</div>' +
          '<div class="recent-time" title="注册时间">' + esc(fmtTime(u.createdAt)) + '</div>' +
        '</div>';
      }).join('') + '</div>';
    }

    el.innerHTML = '<div class="overview">' + stats +
      '<div class="card">' +
        '<div class="card-head">' +
          '<div class="card-head-main">' +
            '<span class="icon-tile" aria-hidden="true">' + ICONS.users + '</span>' +
            '<div><h2 class="card-title">最近注册用户</h2><p class="card-sub">按注册时间展示最近加入的用户。</p></div>' +
          '</div>' +
          '<button type="button" class="btn btn-soft btn-sm" data-action="go-users">查看全部用户</button>' +
        '</div>' +
        recentHtml +
      '</div>' +
    '</div>';
  }

  /* ------------------------------------------------------------
   * 渲染：用户
   * ---------------------------------------------------------- */
  function renderUsers() {
    var el = $('#usersBody');
    if (!el) return;
    var s = state.users;
    var meta = $('#usersMeta');
    if (!s.loaded) {
      if (meta) meta.textContent = '';
      el.innerHTML = s.error ? errorState('用户列表加载失败', s.error, 'users') : loadingState('正在加载用户…');
      return;
    }
    var total = typeof s.total === 'number' ? s.total : s.items.length;
    if (meta) meta.textContent = (s.query ? '匹配 ' : '共 ') + total + ' 位用户';
    if (s.items.length === 0) {
      el.innerHTML = s.query
        ? emptyState('users', '没有找到匹配的用户', '换个关键词再试试，或点击「清除」查看全部用户。')
        : emptyState('users', '还没有注册用户', '用户在客户端注册后会显示在这里。');
      return;
    }
    var rows = s.items.map(function (u) {
      var self = isSelfUser(u);
      var status = u.disabled ? '<span class="badge badge--danger">已禁用</span>' : '<span class="badge badge--ok">正常</span>';
      var nameCell = '<span class="cell-strong">' + esc(str(u.username)) + '</span>' + (self ? '<span class="badge badge--role">当前账号</span>' : '');
      var toggleDisabled = self ? ' disabled title="不能禁用 / 启用当前登录的管理员账号"' : '';
      var delDisabled = self ? ' disabled title="不能删除当前登录的管理员账号"' : '';
      var toggleBtn = '<button type="button" class="btn btn-sm ' + (u.disabled ? 'btn-soft' : 'btn-warn-soft') + '" data-action="toggle-user" data-id="' + esc(u.id) + '" data-username="' + esc(u.username) + '" data-disabled="' + (u.disabled ? '1' : '0') + '"' + toggleDisabled + '>' + (u.disabled ? '启用' : '禁用') + '</button>';
      var resetBtn = '<button type="button" class="btn btn-soft-grey btn-sm" data-action="reset-password" data-id="' + esc(u.id) + '" data-username="' + esc(u.username) + '">重置密码</button>';
      var delBtn = '<button type="button" class="btn btn-danger-soft btn-sm" data-action="delete-user" data-id="' + esc(u.id) + '" data-username="' + esc(u.username) + '"' + delDisabled + '><span class="label">删除</span></button>';
      return '<tr>' +
        td('用户名', nameCell) +
        td('邮箱', '<span class="cell-muted">' + esc(str(u.email)) + '</span>') +
        td('角色', roleBadge(u.role)) +
        td('状态', status) +
        td('设备数', '<span class="cell-mono">' + esc(numOrDash(u.deviceCount)) + '</span>', 'num') +
        td('映射数', '<span class="cell-mono">' + esc(numOrDash(u.mappingCount)) + '</span>', 'num') +
        td('注册时间', esc(fmtTime(u.createdAt))) +
        td('最近登录', esc(fmtTime(u.lastLoginAt))) +
        '<td class="cell-actions"><div class="row-actions">' + toggleBtn + resetBtn + delBtn + '</div></td>' +
      '</tr>';
    });
    // 后端 GET /api/admin/users 支持 page/size 分页（默认每页 20，最大 100），这里按每页 20 展示分页器
    var pageSize = s.size || 20;
    var page = s.page || 1;
    var pages = Math.max(1, Math.ceil(total / pageSize));
    var pager = '';
    if (total > pageSize) {
      pager = '<div class="pager">' +
        '<span class="meta-text">第 ' + page + ' / ' + pages + ' 页 · 每页 ' + pageSize + ' 位</span>' +
        '<div class="pager-btns">' +
          '<button type="button" class="btn btn-ghost btn-sm" data-action="users-page" data-page="' + (page - 1) + '"' + (page <= 1 ? ' disabled' : '') + '>上一页</button>' +
          '<button type="button" class="btn btn-ghost btn-sm" data-action="users-page" data-page="' + (page + 1) + '"' + (page >= pages ? ' disabled' : '') + '>下一页</button>' +
        '</div>' +
      '</div>';
    }
    el.innerHTML = tableHtml([
      { label: '用户名' }, { label: '邮箱' }, { label: '角色' }, { label: '状态' },
      { label: '设备数', num: true }, { label: '映射数', num: true },
      { label: '注册时间' }, { label: '最近登录' }, { label: '操作', cls: 'th-actions' }
    ], rows) + pager;
  }

  /* ------------------------------------------------------------
   * 渲染：设备
   * ---------------------------------------------------------- */
  function renderDevices() {
    var el = $('#devicesBody');
    if (!el) return;
    var s = state.devices;
    var meta = $('#devicesMeta');
    if (!s.loaded) {
      if (meta) meta.textContent = '';
      el.innerHTML = s.error ? errorState('设备列表加载失败', s.error, 'devices') : loadingState('正在加载设备…');
      return;
    }
    if (meta) meta.textContent = (s.query ? '匹配 ' : '共 ') + s.items.length + ' 台设备';
    if (s.items.length === 0) {
      el.innerHTML = s.query
        ? emptyState('monitor', '没有找到匹配的设备', '换个关键词再试试，或点击「清除」查看全部设备。')
        : emptyState('monitor', '还没有绑定设备', '用户在客户端完成设备绑定后会显示在这里。');
      return;
    }
    var rows = s.items.map(function (d) {
      var status = d.online ? '<span class="badge badge--ok">在线</span>' : '<span class="badge badge--muted">离线</span>';
      var unbindBtn = '<button type="button" class="btn btn-danger-soft btn-sm" data-action="delete-device" data-id="' + esc(d.id) + '" data-name="' + esc(d.name || d.id) + '"><span class="label">解绑</span></button>';
      return '<tr>' +
        td('设备 ID', '<span class="cell-mono cell-strong">' + esc(str(d.id)) + '</span>') +
        td('所属用户', '<span class="cell-strong">' + esc(str(d.username)) + '</span>') +
        td('名称', esc(str(d.name))) +
        td('状态', status) +
        td('最近在线', esc(fmtTime(d.lastSeen))) +
        td('rdpPort', '<span class="cell-mono">' + esc(numOrDash(d.rdpPort)) + '</span>', 'num') +
        '<td class="cell-actions"><div class="row-actions">' + unbindBtn + '</div></td>' +
      '</tr>';
    });
    el.innerHTML = tableHtml([
      { label: '设备 ID' }, { label: '所属用户' }, { label: '名称' }, { label: '状态' },
      { label: '最近在线' }, { label: 'rdpPort', num: true }, { label: '操作', cls: 'th-actions' }
    ], rows);
  }

  /* ------------------------------------------------------------
   * 渲染：端口映射
   * ---------------------------------------------------------- */
  function renderMappings() {
    var el = $('#mappingsBody');
    if (!el) return;
    var s = state.mappings;
    var meta = $('#mappingsMeta');
    if (!s.loaded) {
      if (meta) meta.textContent = '';
      el.innerHTML = s.error ? errorState('端口映射加载失败', s.error, 'mappings') : loadingState('正在加载端口映射…');
      return;
    }
    if (meta) meta.textContent = (s.query ? '匹配 ' : '共 ') + s.items.length + ' 条映射';
    if (s.items.length === 0) {
      el.innerHTML = s.query
        ? emptyState('route', '没有找到匹配的端口映射', '换个关键词再试试，或点击「清除」查看全部映射。')
        : emptyState('route', '还没有端口映射', '用户在各自后台添加端口映射后会显示在这里。');
      return;
    }
    var rows = s.items.map(function (m) {
      var proto = String(m.protocol || '').toLowerCase() === 'ws' ? 'ws' : 'http';
      var protoBadge = '<span class="badge ' + (proto === 'ws' ? 'badge--ws' : 'badge--http') + '">' + (proto === 'ws' ? 'WS' : 'HTTP') + '</span>';
      var enabledBadge = m.enabled ? '<span class="badge badge--ok">已启用</span>' : '<span class="badge badge--muted">已停用</span>';
      var delBtn = '<button type="button" class="btn btn-danger-soft btn-sm" data-action="delete-mapping" data-id="' + esc(m.id) + '" data-name="' + esc(m.username + '/' + m.alias) + '"><span class="label">删除</span></button>';
      return '<tr>' +
        td('用户名', '<span class="cell-strong">' + esc(str(m.username)) + '</span>') +
        td('别名', '<span class="cell-mono cell-strong">' + esc(str(m.alias)) + '</span>') +
        td('tunnelPort', '<span class="cell-mono">' + esc(numOrDash(m.tunnelPort)) + '</span>', 'num') +
        td('targetPort', '<span class="cell-mono">' + esc(numOrDash(m.targetPort)) + '</span>', 'num') +
        td('协议', protoBadge) +
        td('启用', enabledBadge) +
        td('创建时间', esc(fmtTime(m.createdAt))) +
        '<td class="cell-actions"><div class="row-actions">' + delBtn + '</div></td>' +
      '</tr>';
    });
    el.innerHTML = tableHtml([
      { label: '用户名' }, { label: '别名' }, { label: 'tunnelPort', num: true }, { label: 'targetPort', num: true },
      { label: '协议' }, { label: '启用' }, { label: '创建时间' }, { label: '操作', cls: 'th-actions' }
    ], rows);
  }

  /* ------------------------------------------------------------
   * 渲染：白名单
   * ---------------------------------------------------------- */
  function renderWhitelist() {
    var el = $('#whitelistBody');
    if (!el) return;
    var s = state.whitelist;
    var meta = $('#whitelistMeta');
    if (!s.loaded) {
      if (meta) meta.textContent = '';
      el.innerHTML = s.error ? errorState('白名单加载失败', s.error, 'whitelist') : loadingState('正在加载白名单…');
      return;
    }
    if (meta) meta.textContent = (s.query ? '用户 ' + s.query + ' · ' : '共 ') + s.items.length + ' 条规则';
    if (s.items.length === 0) {
      el.innerHTML = s.query
        ? emptyState('shield', '没有找到该用户的白名单', '该用户名下暂无规则，或用户名拼写有误，可点击「清除」查看全部。')
        : emptyState('shield', '还没有白名单规则', '用户在各自后台添加 IP / CIDR 规则后会显示在这里。');
      return;
    }
    var rows = s.items.map(function (w) {
      var delBtn = '<button type="button" class="btn btn-danger-soft btn-sm" data-action="delete-whitelist" data-id="' + esc(w.id) + '" data-name="' + esc((w.username ? w.username + ' ' : '') + w.spec) + '"><span class="label">删除</span></button>';
      return '<tr>' +
        td('用户名', '<span class="cell-strong">' + esc(str(w.username)) + '</span>') +
        td('spec', '<span class="cell-mono cell-strong">' + esc(str(w.spec)) + '</span>') +
        td('note', esc(w.note ? w.note : '未填写备注')) +
        td('创建时间', esc(fmtTime(w.createdAt))) +
        '<td class="cell-actions"><div class="row-actions">' + delBtn + '</div></td>' +
      '</tr>';
    });
    el.innerHTML = tableHtml([
      { label: '用户名' }, { label: 'spec' }, { label: 'note' }, { label: '创建时间' }, { label: '操作', cls: 'th-actions' }
    ], rows);
  }

  /* ------------------------------------------------------------
   * 渲染：保活进程
   * ---------------------------------------------------------- */
  function keepaliveInfoHtml(k) {
    var parts = [];
    if (k.message) parts.push('<span>' + esc(k.message) + '</span>');
    if (k.lastSeen) parts.push('<span class="cell-sub">最后心跳：' + esc(fmtTime(k.lastSeen)) + '</span>');
    if (!parts.length) return '<span class="cell-muted">—</span>';
    return parts.join('');
  }

  function renderKeepalive() {
    var el = $('#keepaliveBody');
    if (!el) return;
    var s = state.keepalive;
    var meta = $('#keepaliveMeta');
    if (!s.loaded) {
      if (meta) meta.textContent = '';
      el.innerHTML = s.error ? errorState('保活进程加载失败', s.error, 'keepalive') : loadingState('正在加载保活进程…');
      return;
    }
    var running = s.items.filter(function (k) { return isKeepaliveRunning(k.state); }).length;
    if (meta) meta.textContent = '运行中 ' + running + ' · 共 ' + s.items.length + ' 个';
    if (s.items.length === 0) {
      el.innerHTML = emptyState('pulse', '还没有保活进程', '用户在远程会话中开启 RDP 保活后，运行中的进程会显示在这里。');
      return;
    }
    var rows = s.items.map(function (k) {
      var st = normalizeKeepaliveState(k.state);
      // 后端宽高为 0 表示未知；startedAt 为 Unix 毫秒，0 表示未启动
      var res = (Number(k.width) > 0 && Number(k.height) > 0) ? (k.width + ' × ' + k.height) : '—';
      var deviceCell = '<span class="cell-mono cell-strong">' + esc(str(k.deviceId)) + '</span>' +
        '<span class="cell-sub">owner：' + esc(str(k.owner)) + (k.deviceName ? ' · 设备名：' + esc(k.deviceName) : '') + '</span>';
      // 查看/操作：仅 running / starting 可点；其它状态按钮禁用
      var viewable = st.key === 'running' || st.key === 'starting';
      var viewBtn = '<button type="button" class="btn btn-soft btn-sm" data-action="view-keepalive" data-owner="' + esc(k.owner) + '"' +
        (viewable ? '' : ' disabled title="仅运行中或启动中的保活进程可以查看 / 操作"') +
        '><span class="label">查看/操作</span></button>';
      var stopBtn = '';
      if (st.key === 'running') {
        stopBtn = '<button type="button" class="btn btn-warn-soft btn-sm" data-action="stop-keepalive" data-owner="' + esc(k.owner) +
          '" data-username="' + esc(k.username) + '"><span class="label">停止</span></button>';
      }
      var actions = '<td class="cell-actions"><div class="row-actions">' + viewBtn + stopBtn + '</div></td>';
      return '<tr>' +
        td('用户名', '<span class="cell-strong">' + esc(str(k.username)) + '</span>') +
        td('设备 / owner', deviceCell) +
        td('状态', '<span class="badge ' + st.badge + '">' + esc(st.label) + '</span>') +
        td('PID', '<span class="cell-mono">' + esc(numOrDash(k.pid)) + '</span>', 'num') +
        td('模式', '<span class="cell-mono">' + esc(str(k.mode)) + '</span>') +
        td('rdpPort', '<span class="cell-mono">' + esc(numOrDash(k.rdpPort)) + '</span>', 'num') +
        td('分辨率', '<span class="cell-mono">' + esc(res) + '</span>') +
        td('启动时间', esc(k.startedAt ? fmtTime(k.startedAt) : '—')) +
        td('说明 / 最后信息', keepaliveInfoHtml(k)) +
        actions +
      '</tr>';
    });
    el.innerHTML = tableHtml([
      { label: '用户名' }, { label: '设备 / owner' }, { label: '状态' }, { label: 'PID', num: true },
      { label: '模式' }, { label: 'rdpPort', num: true }, { label: '分辨率' },
      { label: '启动时间' }, { label: '说明 / 最后信息' }, { label: '操作', cls: 'th-actions' }
    ], rows);
  }

  /* ------------------------------------------------------------
   * 渲染：操作日志
   * ---------------------------------------------------------- */
  function detailText(v) {
    if (v === undefined || v === null || v === '') return '—';
    if (typeof v === 'string') return v;
    try { return JSON.stringify(v); } catch (e) { return String(v); }
  }

  function renderLogs() {
    var el = $('#logsBody');
    if (!el) return;
    var s = state.logs;
    var meta = $('#logsMeta');
    if (!s.loaded) {
      if (meta) meta.textContent = '';
      el.innerHTML = s.error ? errorState('操作日志加载失败', s.error, 'logs') : loadingState('正在加载操作日志…');
      return;
    }
    if (meta) meta.textContent = '共 ' + s.items.length + ' 条';
    if (s.items.length === 0) {
      el.innerHTML = emptyState('logs', '还没有操作日志', '管理员与系统的操作记录会显示在这里。');
      return;
    }
    var rows = s.items.map(function (l) {
      return '<tr>' +
        td('时间', esc(fmtTime(l.at))) +
        td('操作人', '<span class="cell-strong">' + esc(str(l.by)) + '</span>') +
        td('动作', '<span class="cell-mono">' + esc(str(l.action)) + '</span>') +
        td('对象', esc(str(l.target))) +
        td('详情', esc(detailText(l.detail))) +
      '</tr>';
    });
    el.innerHTML = tableHtml([
      { label: '时间' }, { label: '操作人' }, { label: '动作' }, { label: '对象' }, { label: '详情' }
    ], rows);
  }

  /* ------------------------------------------------------------
   * 软件版本（/api/admin/releases）
   *  - GET    /api/admin/releases            → {items:[{id,platform,version,channel,notes,filename,size,sha256,published,createdAt,publishedAt}]}
   *  - POST   /api/admin/releases            → multipart/form-data: platform, version, notes, published, file（不手动设 Content-Type）
   *  - PATCH  /api/admin/releases/{id}       → {published: true|false}
   *  - DELETE /api/admin/releases/{id}
   *  - 下载地址：<origin><BASE_PATH>/releases/<platform>/<filename>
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

  function fmtBytes(n) {
    var v = Number(n);
    if (!isFinite(v) || v < 0) return '—';
    if (v < 1024) return Math.round(v) + ' B';
    var units = ['KB', 'MB', 'GB'];
    var i = -1;
    do { v = v / 1024; i++; } while (v >= 1024 && i < units.length - 1);
    var s = v.toFixed(1);
    if (s.slice(-2) === '.0') s = s.slice(0, -2);
    return s + ' ' + units[i];
  }

  function releasePlatformBadge(platform) {
    var p = String(platform || '').toLowerCase();
    if (p === 'windows') return { label: 'Windows', cls: 'badge--win' };
    if (p === 'android') return { label: 'Android', cls: 'badge--android' };
    return { label: platform ? String(platform) : '—', cls: 'badge--muted' };
  }

  function releaseDownloadUrl(r) {
    // 后端 releaseView 已带 downloadUrl（带 YANYU_BASE_PATH 的相对路径，如 /releases/windows/X.zip），优先使用
    var raw = r && r.downloadUrl ? String(r.downloadUrl) : '';
    if (raw) {
      if (/^https?:\/\//i.test(raw)) return raw;
      return window.location.origin + (raw.charAt(0) === '/' ? raw : '/' + raw);
    }
    var platform = String(r && r.platform ? r.platform : '').toLowerCase();
    var filename = String(r && r.filename ? r.filename : '');
    return window.location.origin + BASE_PATH + '/releases/' + encodeURIComponent(platform) + '/' + encodeURIComponent(filename);
  }

  // 版本号校验：与后端 releases_api.go: normalizeSemver 一致（语义化版本 major.minor.patch[-pre][+build]，可带前导 v）
  function isValidReleaseVersion(raw) {
    var s = String(raw || '').trim();
    if (s.length >= 2 && (s.charAt(0) === 'v' || s.charAt(0) === 'V') && s.charAt(1) >= '0' && s.charAt(1) <= '9') s = s.slice(1);
    if (!s) return false;
    var plus = s.indexOf('+');
    if (plus >= 0) {
      var build = s.slice(plus + 1);
      if (!build || !/^[0-9A-Za-z.-]+$/.test(build)) return false;
      s = s.slice(0, plus);
    }
    var dash = s.indexOf('-');
    if (dash >= 0) {
      var pre = s.slice(dash + 1);
      s = s.slice(0, dash);
      if (!pre) return false;
      var ids = pre.split('.');
      for (var i = 0; i < ids.length; i++) {
        if (!ids[i] || !/^[0-9A-Za-z-]+$/.test(ids[i])) return false;
      }
    }
    var parts = s.split('.');
    if (parts.length !== 3) return false;
    for (var j = 0; j < parts.length; j++) {
      if (!/^\d{1,9}$/.test(parts[j])) return false;
    }
    return true;
  }

  function renderReleases() {
    var el = $('#releasesBody');
    if (!el) return;
    var s = state.releases;
    var meta = $('#releasesMeta');
    if (!s.loaded) {
      if (meta) meta.textContent = '';
      el.innerHTML = s.error ? errorState('版本列表加载失败', s.error, 'releases') : loadingState('正在加载软件版本…');
      return;
    }
    var publishedCount = 0;
    for (var i = 0; i < s.items.length; i++) {
      if (s.items[i] && s.items[i].published === true) publishedCount++;
    }
    if (meta) meta.textContent = '共 ' + s.items.length + ' 个版本 · 已发布 ' + publishedCount;
    if (s.items.length === 0) {
      el.innerHTML = emptyState('package', '还没有发布任何版本', '在上方选择平台并上传 Windows(.zip) 或 Android(.apk) 安装包，上传完成后会显示在这里并生成下载地址。');
      return;
    }
    var rows = s.items.map(function (r) {
      r = r || {};
      var platform = String(r.platform || '').toLowerCase();
      var pl = releasePlatformBadge(platform);
      var version = String(r.version || '');
      var channel = r.channel ? String(r.channel) : '';
      var filename = String(r.filename || '');
      var sha = String(r.sha256 || '');
      var shaShort = sha ? sha.slice(0, 12) : '—';
      var published = r.published === true;
      var mandatory = r.mandatory === true;
      var id = String(r.id === undefined || r.id === null ? '' : r.id);
      var statusBadge = published ? '<span class="badge badge--ok">已发布</span>' : '<span class="badge badge--muted">草稿</span>';
      var mandatoryBadge = mandatory ? '<span class="badge badge--mandatory" title="强制更新：客户端必须更新后才能继续使用">强制</span>' : '';
      var pubTime = (published && r.publishedAt) ? '<span class="cell-sub">发布于 ' + esc(fmtTime(r.publishedAt)) + '</span>' : '';
      var notesText = r.notes && String(r.notes).trim() ? String(r.notes) : '—';
      var url = filename ? releaseDownloadUrl(r) : '';
      var toggleBtn = '<button type="button" class="btn btn-sm ' + (published ? 'btn-warn-soft' : 'btn-soft') + '" data-action="toggle-release" data-id="' + esc(id) + '" data-published="' + (published ? '1' : '0') + '" data-version="' + esc(version) + '"><span class="label">' + (published ? '撤回' : '发布') + '</span></button>';
      var mandatoryBtn = '<button type="button" class="btn btn-sm ' + (mandatory ? 'btn-soft-grey' : 'btn-warn-soft') + '" data-action="toggle-mandatory" data-id="' + esc(id) + '" data-mandatory="' + (mandatory ? '1' : '0') + '" data-version="' + esc(version) + '"><span class="label">' + (mandatory ? '取消强制' : '设为强制') + '</span></button>';
      var copyBtn = url
        ? '<button type="button" class="btn btn-soft-grey btn-sm" data-action="copy-release-url" data-url="' + esc(url) + '"' +
          (published ? '' : ' title="草稿：发布后下载地址才可用"') + '><span class="label">复制下载地址</span></button>'
        : '';
      var delBtn = '<button type="button" class="btn btn-danger-soft btn-sm" data-action="delete-release" data-id="' + esc(id) + '" data-version="' + esc(version) + '"><span class="label">删除</span></button>';
      return '<tr>' +
        td('平台', '<span class="badge ' + pl.cls + '">' + esc(pl.label) + '</span>') +
        td('版本', '<span class="cell-mono cell-strong">' + esc(version || '—') + '</span>' + (channel ? '<span class="badge badge--muted">' + esc(channel) + '</span>' : '')) +
        td('大小', '<span class="cell-mono">' + esc(fmtBytes(r.size)) + '</span>') +
        td('SHA-256', '<span class="cell-hash" title="' + esc(sha) + '">' + esc(shaShort) + '</span>') +
        td('状态', statusBadge + mandatoryBadge + pubTime) +
        td('说明', '<span class="release-notes">' + esc(notesText) + '</span>') +
        td('创建时间', esc(fmtTime(r.createdAt))) +
        '<td class="cell-actions"><div class="row-actions">' + toggleBtn + mandatoryBtn + copyBtn + delBtn + '</div></td>' +
      '</tr>';
    });
    el.innerHTML = tableHtml([
      { label: '平台' }, { label: '版本' }, { label: '大小' }, { label: 'SHA-256' },
      { label: '状态' }, { label: '说明' }, { label: '创建时间' }, { label: '操作', cls: 'th-actions' }
    ], rows);
  }

  async function handleToggleRelease(btn) {
    var id = btn.dataset.id || '';
    var version = btn.dataset.version || '';
    var currentlyPublished = btn.dataset.published === '1';
    if (releaseToggleBusy) return;
    releaseToggleBusy = id;
    btn.disabled = true;
    try {
      await api('/api/admin/releases/' + encodeURIComponent(id), { method: 'PATCH', body: { published: !currentlyPublished } });
      toast(currentlyPublished ? ('已撤回版本 ' + version) : ('已发布版本 ' + version), 'success');
      await loadList('releases');
    } catch (err) {
      if (handleAuthError(err)) return;
      toast((err && err.message) || '操作失败', 'error');
      if (btn.isConnected) btn.disabled = false;
    } finally {
      releaseToggleBusy = null;
    }
  }

  async function handleToggleMandatory(btn) {
    var id = btn.dataset.id || '';
    var version = btn.dataset.version || '';
    var isMandatory = btn.dataset.mandatory === '1';
    if (releaseMandatoryBusy) return;
    releaseMandatoryBusy = id;
    btn.disabled = true;
    try {
      await api('/api/admin/releases/' + encodeURIComponent(id), { method: 'PATCH', body: { mandatory: !isMandatory } });
      toast(!isMandatory ? ('已设为强制更新：' + version) : ('已取消强制更新：' + version), 'success');
      await loadList('releases');
    } catch (err) {
      if (handleAuthError(err)) return;
      toast((err && err.message) || '操作失败', 'error');
      if (btn.isConnected) btn.disabled = false;
    } finally {
      releaseMandatoryBusy = null;
    }
  }

  function handleCopyReleaseUrl(url) {
    copyText(url).then(function (ok) {
      if (ok) toast('下载地址已复制', 'success');
      else toast('复制失败，请手动选择下载地址复制', 'error');
    });
  }

  function updateReleaseSubmitLabel() {
    var chk = $('#relPublished');
    var btn = $('#relSubmit');
    if (!btn) return;
    var lab = btn.querySelector('.label');
    var text = (chk && chk.checked) ? '上传并发布' : '上传为草稿';
    if (lab) lab.textContent = text;
  }

  function setReleaseFormDisabled(disabled) {
    ['relPlatform', 'relVersion', 'relNotes', 'relFile', 'relPublished', 'relMandatory'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.disabled = !!disabled;
    });
  }

  function handleReleaseSubmit(e) {
    e.preventDefault();
    if (releaseUpload.busy) return;
    var platformEl = $('#relPlatform');
    var versionEl = $('#relVersion');
    var notesEl = $('#relNotes');
    var fileEl = $('#relFile');
    var pubEl = $('#relPublished');
    var mandatoryEl = $('#relMandatory');
    var errEl = $('#relError');
    var form = $('#releaseForm');
    if (!platformEl || !versionEl || !fileEl) return;
    clearInvalid(form);
    showFormError(errEl, '');

    var platform = platformEl.value === 'android' ? 'android' : 'windows';
    var version = versionEl.value.trim();
    // 与后端一致：语义化版本 major.minor.patch（可带 v 前缀、-预发布、+build），如 1.4.6 / 1.4.6-beta.1
    if (!isValidReleaseVersion(version)) {
      var vMsg = '请输入语义化版本号（例如 1.4.6 或 1.4.6-beta.1）';
      markInvalid(versionEl, true); showFormError(errEl, vMsg); toast(vMsg, 'error'); versionEl.focus(); return;
    }
    var file = fileEl.files && fileEl.files[0] ? fileEl.files[0] : null;
    if (!file) {
      var fMsg = '请选择要上传的安装包文件（Windows 用 .zip，Android 用 .apk）';
      markInvalid(fileEl, true); showFormError(errEl, fMsg); toast(fMsg, 'error'); fileEl.focus(); return;
    }
    var dot = file.name.lastIndexOf('.');
    var ext = dot >= 0 ? file.name.slice(dot).toLowerCase() : '';
    if (ext !== '.zip' && ext !== '.apk') {
      var eMsg = '仅支持 .zip（Windows）或 .apk（Android）文件';
      markInvalid(fileEl, true); showFormError(errEl, eMsg); toast(eMsg, 'error'); return;
    }
    if (platform === 'windows' && ext !== '.zip') {
      var pMsg = 'Windows 版本请上传 .zip 文件（当前选择的是 ' + ext + '）';
      markInvalid(fileEl, true); showFormError(errEl, pMsg); toast(pMsg, 'error'); return;
    }
    if (platform === 'android' && ext !== '.apk') {
      var aMsg = 'Android 版本请上传 .apk 文件（当前选择的是 ' + ext + '）';
      markInvalid(fileEl, true); showFormError(errEl, aMsg); toast(aMsg, 'error'); return;
    }
    if (typeof file.size === 'number' && file.size > RELEASE_MAX_BYTES) {
      var sMsg = '文件超过 300MB 上限（当前 ' + fmtBytes(file.size) + '），请压缩或拆分后再上传';
      markInvalid(fileEl, true); showFormError(errEl, sMsg); toast(sMsg, 'error'); return;
    }
    var published = !!(pubEl && pubEl.checked);
    var mandatory = !!(mandatoryEl && mandatoryEl.checked);
    var fd = new FormData();
    fd.append('platform', platform);
    fd.append('version', version);
    fd.append('notes', notesEl ? notesEl.value.trim() : '');
    fd.append('published', published ? 'true' : 'false');
    fd.append('mandatory', mandatory ? 'true' : 'false');
    fd.append('file', file, file.name);
    startReleaseUpload(fd);
  }

  function startReleaseUpload(formData) {
    var btn = $('#relSubmit');
    var errEl = $('#relError');
    var prog = $('#relProgress');
    var bar = $('#relProgressBar');
    var textEl = $('#relProgressText');
    releaseUpload.busy = true;
    showFormError(errEl, '');
    setButtonBusy(btn, true, '上传中…');
    setReleaseFormDisabled(true);
    if (prog) prog.hidden = false;
    if (bar) bar.style.width = '0%';
    if (textEl) textEl.textContent = '0%';

    var xhr = new XMLHttpRequest();
    releaseUpload.xhr = xhr;
    xhr.open('POST', BASE_PATH + '/api/admin/releases', true);
    var token = getToken();
    if (token) xhr.setRequestHeader('Authorization', 'Bearer ' + token);
    // 注意：不设置 Content-Type —— 浏览器会自动带 multipart/form-data; boundary=...
    xhr.upload.onprogress = function (evt) {
      if (xhr !== releaseUpload.xhr) return;
      if (!evt.lengthComputable) return;
      var pct = Math.max(0, Math.min(100, Math.round((evt.loaded / evt.total) * 100)));
      if (bar) bar.style.width = pct + '%';
      if (textEl) textEl.textContent = pct + '%';
    };
    xhr.onerror = function () { finishReleaseUpload(xhr, makeUploadError('网络连接失败，上传未完成，请检查网络后重试')); };
    xhr.ontimeout = function () { finishReleaseUpload(xhr, makeUploadError('上传超时，请稍后重试')); };
    xhr.onabort = function () { finishReleaseUpload(xhr, makeUploadError('上传已取消')); };
    xhr.onload = function () {
      var status = xhr.status;
      var data = null;
      try { data = xhr.responseText ? JSON.parse(xhr.responseText) : null; } catch (e) { data = null; }
      if (status >= 200 && status < 300) {
        finishReleaseUpload(xhr, null, data);
        return;
      }
      var msg = (data && (data.message || data.error)) || ('上传失败（HTTP ' + status + '）');
      var err = makeUploadError(msg);
      err.status = status;
      err.code = data && data.error;
      finishReleaseUpload(xhr, err);
    };
    xhr.send(formData);
  }

  function makeUploadError(message) {
    var err = new Error(message);
    err.status = 0;
    return err;
  }

  function finishReleaseUpload(xhr, err, data) {
    if (xhr !== releaseUpload.xhr) return; // 已被登出/取消
    releaseUpload.xhr = null;
    releaseUpload.busy = false;
    var btn = $('#relSubmit');
    var errEl = $('#relError');
    var prog = $('#relProgress');
    var progText = $('#relProgressText');
    setReleaseFormDisabled(false);
    setButtonBusy(btn, false, '');
    if (err) {
      if (prog) prog.hidden = true;
      if (err.status === 401) {
        expireSession('登录已过期，请重新登录');
        return;
      }
      var msg = err.message || '上传失败';
      showFormError(errEl, msg);
      toast(msg, 'error');
      if (progText) progText.textContent = '0%';
      return;
    }
    if (prog) prog.hidden = true;
    var form = $('#releaseForm');
    if (form) form.reset();
    updateReleaseSubmitLabel();
    showFormError(errEl, '');
    clearInvalid(form);
    var item = data && data.item ? data.item : null;
    var tip = '版本已上传';
    if (item && item.version) tip += '：' + item.version + (item.published ? '（已发布）' : '（草稿）');
    toast(tip, 'success');
    loadList('releases');
  }

  function cancelReleaseUpload() {
    var xhr = releaseUpload.xhr;
    releaseUpload.xhr = null;
    releaseUpload.busy = false;
    if (xhr) { try { xhr.abort(); } catch (e) { /* ignore */ } }
    var prog = $('#relProgress'); if (prog) prog.hidden = true;
    var btn = $('#relSubmit');
    if (btn) setButtonBusy(btn, false, '');
    setReleaseFormDisabled(false);
    var form = $('#releaseForm');
    if (form) form.reset();
    updateReleaseSubmitLabel();
    showFormError($('#relError'), '');
    clearInvalid(form);
  }

  /* ------------------------------------------------------------
   * 保活进程「查看 / 操作」查看器（guacamole-common-js 1.5.4，本地 vendor 文件）
   *
   * 约定：ws 地址 = ws(s)://<location.host><BASE_PATH>/api/admin/keepalive/<owner>/view?token=<yy_token>
   * 实现细节：WebSocketTunnel.connect(data) 会用 `tunnelURL + '?' + data` 打开 WebSocket，
   *   所以这里把 token 作为 connect(data) 传入（'token=' + encodeURIComponent(token)），
   *   最终请求 URL 正好是上面的约定格式（token 作为 query 参数 `token`）。
   * 画面：Client.getDisplay() 返回与 Client 绑定的 Guacamole.Display（必须用它才能收到绘制），
   *   display.getElement() 放进 viewer-bounds，display.scale() 做自适应缩放（实际大小 = 1:1）。
   * 输入：Guacamole.Mouse(display.getElement()) 旧式回调 + client.sendMouseState(state, true)；
   *   Guacamole.Keyboard(viewer-display) + client.sendKeyEvent(pressed, keysym)。
   * ---------------------------------------------------------- */
  var VIEWER_STATE = { IDLE: 0, CONNECTING: 1, WAITING: 2, CONNECTED: 3, DISCONNECTING: 4, DISCONNECTED: 5 };
  // Guacamole.Status.Code 的中文兜底说明（WebSocket 握手失败时浏览器拿不到 HTTP 响应体，只能得到 1006 → 0x0207）
  var GUAC_STATUS_HINTS = {
    0x0100: '请求不被支持',
    0x0200: '服务端内部错误，请稍后重试',
    0x0201: '服务端繁忙，请稍后重试',
    0x0202: '连接上游超时，请稍后重试',
    0x0203: '上游连接错误，请稍后重试',
    0x0204: '资源不存在',
    0x0205: '资源冲突',
    0x0206: '资源已关闭',
    0x0207: '无法连接到保活画面服务（会话可能未运行、画面尚未就绪，或没有查看权限），请稍后重试',
    0x0208: '保活画面服务暂时不可用，请稍后重试',
    0x0209: '会话冲突',
    0x020A: '会话超时',
    0x020B: '会话已关闭',
    0x0300: '请求参数有误',
    0x0301: '未授权（登录可能已失效）',
    0x0303: '没有权限查看该保活会话',
    0x0308: '请求超时',
    0x030D: '网络连接中断',
    0x030F: '连接被安全策略阻断'
  };
  var viewer = {
    open: false,
    item: null,
    session: 0,
    tunnel: null,
    client: null,
    display: null,
    mouse: null,
    keyboard: null,
    host: null,
    fit: true,
    manualClose: false,
    lastError: '',
    wsUrl: ''
  };

  function guacAvailable() {
    return typeof window.Guacamole !== 'undefined' && !!window.Guacamole.WebSocketTunnel && !!window.Guacamole.Client;
  }

  function canViewKeepalive(item) {
    if (!item) return false;
    var st = normalizeKeepaliveState(item.state);
    return st.key === 'running' || st.key === 'starting';
  }

  function buildViewerTunnelUrl(owner) {
    var proto = window.location.protocol === 'https:' ? 'wss://' : 'ws://';
    return proto + window.location.host + BASE_PATH + '/api/admin/keepalive/' + encodeURIComponent(owner) + '/view';
  }
  function viewerTokenQuery() { return 'token=' + encodeURIComponent(getToken()); }

  function setViewerConn(text, tone) {
    var el = $('#viewerConn');
    if (!el) return;
    el.textContent = text || '未连接';
    el.classList.remove('is-ok', 'is-connecting', 'is-error');
    if (tone === 'ok') el.classList.add('is-ok');
    else if (tone === 'connecting') el.classList.add('is-connecting');
    else if (tone === 'error') el.classList.add('is-error');
  }

  function setViewerStatus(mode, title, sub) {
    var box = $('#viewerStatus');
    if (!box) return;
    if (mode === 'hidden') { box.hidden = true; return; }
    box.hidden = false;
    box.classList.toggle('viewer-status--error', mode === 'error');
    var spinner = box.querySelector('.spinner');
    if (spinner) spinner.hidden = mode !== 'loading';
    var t = $('#viewerStatusTitle'); if (t) t.textContent = title || '';
    var s = $('#viewerStatusSub'); if (s) s.textContent = sub || '';
    var retry = $('#viewerStatusRetry'); if (retry) retry.hidden = mode !== 'error';
  }

  function updateViewerScaleButton() {
    var btn = $('#viewerScaleBtn');
    if (btn) btn.textContent = viewer.fit ? '实际大小' : '适应窗口';
  }
  function updateViewerFullButton() {
    var btn = $('#viewerFullBtn');
    if (btn) btn.textContent = document.fullscreenElement === $('#viewerOverlay') ? '退出全屏' : '全屏';
  }

  function renderViewerHeader() {
    var k = viewer.item;
    if (!k) return;
    var st = normalizeKeepaliveState(k.state);
    var title = $('#viewerTitle');
    var sub = $('#viewerSub');
    if (title) title.textContent = str(k.owner) + ' · ' + (k.username ? k.username : '未绑定用户');
    if (sub) {
      var bits = [];
      if (k.deviceName) bits.push('设备：' + k.deviceName);
      if (k.deviceId) bits.push('ID：' + k.deviceId);
      if (k.mode) bits.push('模式：' + k.mode);
      if (k.rdpPort !== undefined && k.rdpPort !== null) bits.push('rdpPort：' + k.rdpPort);
      sub.textContent = bits.length ? bits.join(' · ') : '保活会话';
    }
    var badge = $('#viewerStateBadge');
    if (badge) {
      badge.className = 'badge ' + st.badge;
      badge.textContent = st.label;
    }
    var foot = $('#viewerFootInfo');
    if (foot) foot.textContent = 'owner：' + str(k.owner) + (k.deviceId ? ' · 设备 ' + k.deviceId : '');
  }

  function applyViewerScale() {
    if (!viewer.display) return;
    var canvasBox = $('#viewerCanvas');
    if (!canvasBox) return;
    var w = viewer.display.getWidth();
    var h = viewer.display.getHeight();
    if (!w || !h) return;
    var scale = 1;
    if (viewer.fit) {
      var availW = Math.max(160, canvasBox.clientWidth - 32);
      var availH = Math.max(120, canvasBox.clientHeight - 32);
      scale = Math.min(availW / w, availH / h, 1);
      if (!isFinite(scale) || scale <= 0) scale = 0.05;
      if (scale < 0.05) scale = 0.05;
    }
    viewer.display.scale(scale);
  }

  function focusViewerHost() {
    if (!viewer.host) return;
    try { viewer.host.focus({ preventScroll: true }); }
    catch (e) { try { viewer.host.focus(); } catch (e2) { /* ignore */ } }
  }

  function handleViewerError(status) {
    if (viewer.manualClose) return;
    var code = status && typeof status.code === 'number' ? status.code : -1;
    var msg = status && status.message ? String(status.message) : '';
    if (code === 0 && /manually closed/i.test(msg)) return;
    var hint = (typeof code === 'number' && GUAC_STATUS_HINTS[code]) || '';
    viewer.lastError = msg || hint || (code >= 0 ? '连接被服务端关闭（错误码 ' + code + '）' : '连接失败');
    setViewerConn('连接失败', 'error');
    setViewerStatus('error', '连接失败', viewer.lastError + (code >= 0 && msg ? '（状态码 ' + code + '）' : ''));
  }

  function handleViewerState(newState) {
    if (newState === VIEWER_STATE.CONNECTING) {
      setViewerConn('正在连接…', 'connecting');
    } else if (newState === VIEWER_STATE.WAITING) {
      setViewerConn('等待远程画面…', 'connecting');
      setViewerStatus('loading', '等待远程画面…', 'WebSocket 隧道已建立，正在等待远程桌面数据。');
    } else if (newState === VIEWER_STATE.CONNECTED) {
      viewer.lastError = '';
      setViewerConn('已连接', 'ok');
      setViewerStatus('hidden');
      applyViewerScale();
      focusViewerHost();
    } else if (newState === VIEWER_STATE.DISCONNECTING) {
      if (!viewer.manualClose) setViewerConn('正在断开…', 'connecting');
    } else if (newState === VIEWER_STATE.DISCONNECTED) {
      if (viewer.manualClose) return;
      setViewerConn('已断开', 'error');
      if (viewer.lastError) {
        setViewerStatus('error', '连接失败 / 已断开', viewer.lastError);
      } else {
        setViewerStatus('error', '查看已断开', '远程会话已结束，或服务端关闭了连接。可点击「重试」重新连接。');
      }
    }
  }

  function teardownViewerSession() {
    viewer.manualClose = true;
    try { if (viewer.keyboard) { viewer.keyboard.onkeydown = null; viewer.keyboard.onkeyup = null; } } catch (e) { /* ignore */ }
    try { if (viewer.mouse) { viewer.mouse.onmousedown = null; viewer.mouse.onmouseup = null; viewer.mouse.onmousemove = null; } } catch (e) { /* ignore */ }
    try { if (viewer.client) { viewer.client.onstatechange = null; viewer.client.onerror = null; } } catch (e) { /* ignore */ }
    try { if (viewer.tunnel) viewer.tunnel.onerror = null; } catch (e) { /* ignore */ }
    try { if (viewer.display) viewer.display.onresize = null; } catch (e) { /* ignore */ }
    try { if (viewer.client) viewer.client.disconnect(); } catch (e) { /* ignore */ }
    try { if (viewer.tunnel) viewer.tunnel.disconnect(); } catch (e) { /* ignore */ }
    var canvasBox = $('#viewerCanvas');
    if (canvasBox) canvasBox.innerHTML = '';
    viewer.client = null;
    viewer.tunnel = null;
    viewer.display = null;
    viewer.mouse = null;
    viewer.keyboard = null;
    viewer.host = null;
  }

  function connectViewer() {
    if (!viewer.open || !viewer.item) return;
    var item = viewer.item;
    teardownViewerSession();
    viewer.manualClose = false;
    viewer.lastError = '';
    var mySession = ++viewer.session;
    setViewerConn('正在连接…', 'connecting');
    setViewerStatus('loading', '正在连接保活会话…', '正在建立 WebSocket 隧道，请稍候。');

    if (!guacAvailable()) {
      viewer.manualClose = true;
      viewer.lastError = '查看器组件未加载（缺少 assets/vendor/guacamole-common-js/all.min.js）';
      setViewerConn('连接失败', 'error');
      setViewerStatus('error', '查看器组件未加载', viewer.lastError);
      return;
    }
    // 后端约定：仅 guacd 模式支持画面查看（其它模式会以 409 viewer_unsupported 拒绝升级；
    // 浏览器的 WebSocket 握手失败拿不到响应体，这里提前给出同样的中文提示，不发起 WS）
    if (item.mode && String(item.mode).toLowerCase() !== 'guacd') {
      viewer.lastError = '该保活会话没有可查看的画面（仅 guacd 模式支持）';
      setViewerConn('不支持查看', 'error');
      setViewerStatus('error', '无法查看该保活会话', viewer.lastError + '。当前模式：' + String(item.mode));
      return;
    }
    var token = getToken();
    if (!token) {
      viewer.manualClose = true;
      viewer.lastError = '登录已失效，请重新登录';
      setViewerConn('连接失败', 'error');
      setViewerStatus('error', '登录已失效', '请关闭查看器后重新登录，再打开查看器。');
      return;
    }

    var canvasBox = $('#viewerCanvas');
    if (!canvasBox) return;
    var fit = document.createElement('div');
    fit.className = 'viewer-fit';
    var host = document.createElement('div');
    host.className = 'viewer-display';
    host.tabIndex = 0;
    host.setAttribute('role', 'application');
    host.setAttribute('aria-label', '远程桌面画面（点击后可用键盘 / 鼠标操作）');
    fit.appendChild(host);
    canvasBox.innerHTML = '';
    canvasBox.appendChild(fit);
    viewer.host = host;

    var tunnel = null;
    var client = null;
    try {
      tunnel = new window.Guacamole.WebSocketTunnel(buildViewerTunnelUrl(item.owner));
      client = new window.Guacamole.Client(tunnel);
    } catch (e) {
      viewer.lastError = (e && e.message) || '查看器初始化失败';
      setViewerConn('连接失败', 'error');
      setViewerStatus('error', '查看器初始化失败', viewer.lastError);
      return;
    }
    viewer.tunnel = tunnel;
    viewer.client = client;

    var display = client.getDisplay();
    viewer.display = display;
    var bounds = display.getElement();
    bounds.classList.add('viewer-bounds');
    host.appendChild(bounds);

    display.onresize = function () {
      if (viewer.session !== mySession) return;
      applyViewerScale();
    };
    tunnel.onerror = function (status) {
      if (viewer.session !== mySession || viewer.manualClose) return;
      handleViewerError(status);
    };
    client.onerror = function (status) {
      if (viewer.session !== mySession || viewer.manualClose) return;
      handleViewerError(status);
    };
    client.onstatechange = function (newState) {
      if (viewer.session !== mySession) return;
      handleViewerState(newState);
    };

    // 鼠标：旧式回调（1.5.4 仍然支持 onmousedown/onmouseup/onmousemove，滚轮被转换为 up/down 按键状态）
    var mouse = new window.Guacamole.Mouse(bounds);
    var forwardMouse = function (mouseState) {
      if (viewer.session !== mySession || !viewer.client) return;
      viewer.client.sendMouseState(mouseState, true);
    };
    mouse.onmousedown = forwardMouse;
    mouse.onmouseup = forwardMouse;
    mouse.onmousemove = forwardMouse;
    viewer.mouse = mouse;

    // 键盘：绑定到可聚焦容器；点击画面聚焦后按键转发
    var keyboard = new window.Guacamole.Keyboard(host);
    keyboard.onkeydown = function (keysym) {
      if (viewer.session === mySession && viewer.client) viewer.client.sendKeyEvent(1, keysym);
      return false;
    };
    keyboard.onkeyup = function (keysym) {
      if (viewer.session === mySession && viewer.client) viewer.client.sendKeyEvent(0, keysym);
    };
    viewer.keyboard = keyboard;

    bounds.addEventListener('mousedown', function () { focusViewerHost(); });
    host.addEventListener('mousedown', function () { focusViewerHost(); });
    bounds.addEventListener('touchstart', function () { focusViewerHost(); }, { passive: true });

    viewer.wsUrl = buildViewerTunnelUrl(item.owner) + '?' + viewerTokenQuery();
    try {
      // WebSocketTunnel.connect(data) = new WebSocket(tunnelURL + '?' + data, 'guacamole')
      // → 最终 URL 为 .../api/admin/keepalive/<owner>/view?token=<yy_token>
      client.connect(viewerTokenQuery());
    } catch (e2) {
      viewer.lastError = (e2 && e2.message) || '建立连接失败';
      setViewerConn('连接失败', 'error');
      setViewerStatus('error', '连接失败', viewer.lastError);
      return;
    }
    updateViewerScaleButton();
    setTimeout(function () { if (viewer.session === mySession && viewer.open) focusViewerHost(); }, 60);
  }

  function openKeepaliveViewerByOwner(owner) {
    var item = null;
    for (var i = 0; i < state.keepalive.items.length; i++) {
      if (String(state.keepalive.items[i].owner) === String(owner)) { item = state.keepalive.items[i]; break; }
    }
    if (!item) { toast('该保活进程已不在列表中，请刷新后重试', 'error'); return; }
    if (!canViewKeepalive(item)) { toast('仅运行中或启动中的保活进程可以查看 / 操作', 'error'); return; }
    viewer.open = true;
    viewer.item = item;
    viewer.fit = true;
    viewer.manualClose = false;
    var overlay = $('#viewerOverlay');
    if (overlay) overlay.hidden = false;
    document.body.classList.add('viewer-open');
    updateViewerScaleButton();
    updateViewerFullButton();
    renderViewerHeader();
    connectViewer();
  }

  function closeViewer() {
    viewer.open = false;
    viewer.item = null;
    viewer.session++;
    teardownViewerSession();
    var overlay = $('#viewerOverlay');
    if (overlay) overlay.hidden = true;
    document.body.classList.remove('viewer-open');
    if (document.fullscreenElement === overlay && document.exitFullscreen) {
      try { var p = document.exitFullscreen(); if (p && p.catch) p.catch(function () {}); } catch (e) { /* ignore */ }
    }
    setViewerStatus('hidden');
    setViewerConn('未连接', 'idle');
  }

  function toggleViewerScale() {
    if (!viewer.open) return;
    viewer.fit = !viewer.fit;
    applyViewerScale();
    updateViewerScaleButton();
  }

  function toggleViewerFullscreen() {
    var overlay = $('#viewerOverlay');
    if (!overlay) return;
    if (document.fullscreenElement) {
      if (document.exitFullscreen) {
        try { var p = document.exitFullscreen(); if (p && p.catch) p.catch(function () {}); } catch (e) { /* ignore */ }
      }
      return;
    }
    if (overlay.requestFullscreen) {
      try {
        var q = overlay.requestFullscreen();
        if (q && q.catch) q.catch(function () { toast('当前环境不允许进入全屏，可尝试按 F11', 'error'); });
      } catch (e2) { toast('当前环境不允许进入全屏，可尝试按 F11', 'error'); }
    } else {
      toast('当前浏览器不支持全屏，可尝试按 F11', 'error');
    }
  }

  /* ------------------------------------------------------------
   * 路由
   * ---------------------------------------------------------- */
  var ROUTES = {
    overview: { title: '概览', sub: '平台整体运行情况与最新加入的用户。', panel: 'panel-overview' },
    users: { title: '用户', sub: '管理全部注册用户：禁用 / 启用、重置密码或删除账号。', panel: 'panel-users' },
    devices: { title: '设备', sub: '查看全部已绑定设备，必要时解除绑定。', panel: 'panel-devices' },
    keepalive: { title: '保活进程', sub: '查看各用户的 RDP 会话保活进程，可停止运行中的进程。', panel: 'panel-keepalive' },
    mappings: { title: '端口映射', sub: '查看并清理所有用户的端口映射。', panel: 'panel-mappings' },
    whitelist: { title: '白名单', sub: '查看并清理所有用户的 IP / CIDR 白名单规则。', panel: 'panel-whitelist' },
    releases: { title: '软件版本', sub: '上传 Windows / Android 安装包，管理发布状态与下载地址；客户端通过 GET /api/v1/update/latest 检查更新。', panel: 'panel-releases' },
    logs: { title: '操作日志', sub: '最近 100 条管理员与系统操作记录。', panel: 'panel-logs' },
  };

  function goRoute(route) {
    if (!ROUTES[route]) route = 'overview';
    state.route = route;
    $all('.nav-item').forEach(function (btn) {
      var active = btn.dataset.route === route;
      btn.classList.toggle('is-active', active);
      if (active) btn.setAttribute('aria-current', 'page');
      else btn.removeAttribute('aria-current');
    });
    Object.keys(ROUTES).forEach(function (r) {
      var panel = document.getElementById(ROUTES[r].panel);
      if (panel) panel.hidden = r !== route;
    });
    var titleEl = $('#pageTitle');
    var subEl = $('#pageSub');
    if (titleEl) titleEl.textContent = ROUTES[route].title;
    if (subEl) subEl.textContent = ROUTES[route].sub;
    window.scrollTo(0, 0);
    reloadTarget(route);
  }

  /* ------------------------------------------------------------
   * 数据加载
   * ---------------------------------------------------------- */
  var LIST_DEFS = {
    users: {
      endpoint: function () {
        var s = state.users;
        var parts = [];
        if (s.query) parts.push('query=' + encodeURIComponent(s.query));
        parts.push('page=' + (s.page || 1));
        parts.push('size=' + (s.size || 20));
        return '/api/admin/users?' + parts.join('&');
      },
      keys: ['items', 'users'], render: renderUsers
    },
    devices: {
      endpoint: function () {
        var q = state.devices.query;
        return '/api/admin/devices' + (q ? '?query=' + encodeURIComponent(q) : '');
      },
      keys: ['items', 'devices'], render: renderDevices
    },
    mappings: {
      endpoint: function () {
        var q = state.mappings.query;
        return '/api/admin/mappings' + (q ? '?query=' + encodeURIComponent(q) : '');
      },
      keys: ['items', 'mappings'], render: renderMappings
    },
    whitelist: {
      endpoint: function () {
        var q = state.whitelist.query;
        return '/api/admin/whitelist' + (q ? '?username=' + encodeURIComponent(q) : '');
      },
      keys: ['items', 'whitelist'], render: renderWhitelist
    },
    logs: {
      endpoint: function () { return '/api/admin/logs?limit=100'; },
      keys: ['items', 'logs'], render: renderLogs
    },
    keepalive: {
      endpoint: function () { return '/api/admin/keepalive'; },
      keys: ['items', 'keepalive', 'list'], render: renderKeepalive
    },
    releases: {
      endpoint: function () { return '/api/admin/releases'; },
      keys: ['items', 'releases'], render: renderReleases
    },
  };

  async function loadOverview() {
    var s = state.overview;
    var seq = ++s.seq;
    if (!s.loaded && state.route === 'overview') renderOverview();
    try {
      var data = await api('/api/admin/overview');
      if (seq !== s.seq) return;
      var parsed = extractOverview(data);
      if (parsed.keepalive === null) {
        // 概览未带 keepalive 字段 → 退回从 /api/admin/keepalive 统计运行中数量
        try {
          var kd = await api('/api/admin/keepalive');
          if (seq !== s.seq) return;
          var list = pickList(kd, ['items', 'keepalive', 'list']);
          if (list) parsed.keepalive = list.filter(function (k) { return isKeepaliveRunning(val(k, ['state', 'status'], '')); }).length;
        } catch (err2) {
          if (handleAuthError(err2)) return;
          parsed.keepalive = null;
        }
      }
      s.data = parsed;
      s.loaded = true;
      s.error = '';
      if (state.route === 'overview') renderOverview();
    } catch (err) {
      if (handleAuthError(err)) return;
      if (seq !== s.seq) return;
      s.error = (err && err.message) || '加载失败';
      if (!s.loaded) {
        if (state.route === 'overview') renderOverview();
      } else {
        toast('概览加载失败：' + s.error, 'error');
      }
    }
  }

  async function loadList(kind) {
    var s = state[kind];
    var def = LIST_DEFS[kind];
    if (!s || !def) return;
    var seq = ++s.seq;
    if (!s.loaded && state.route === kind) def.render();
    try {
      var data = await api(def.endpoint());
      if (seq !== s.seq) return;
      var list = pickList(data, def.keys);
      if (!list) {
        var bad = new Error('服务器返回的数据格式异常');
        bad.status = 0;
        throw bad;
      }
      s.items = list;
      s.total = extractTotal(data, list.length);
      s.loaded = true;
      s.error = '';
      // 用户分页：删除后当前页可能为空，回退一页重新拉取
      if (kind === 'users' && list.length === 0 && s.total > 0 && s.page > 1) {
        s.page -= 1;
        loadList('users');
        return;
      }
      def.render();
    } catch (err) {
      if (handleAuthError(err)) return;
      if (seq !== s.seq) return;
      s.error = (err && err.message) || '加载失败';
      if (!s.loaded) {
        def.render();
      } else {
        toast('加载失败：' + s.error, 'error');
      }
    }
  }

  function reloadTarget(kind) {
    if (kind === 'overview') return loadOverview();
    if (LIST_DEFS[kind]) return loadList(kind);
    return Promise.resolve();
  }

  /* ------------------------------------------------------------
   * 登录态
   * ---------------------------------------------------------- */
  function resetListState(s) {
    s.items = [];
    s.loaded = false;
    s.error = '';
    s.seq = 0;
    s.total = 0;
    if (s.page !== undefined) s.page = 1;
  }

  function resetAppState() {
    clearPendingConfirm();
    cancelReleaseUpload();
    closeResetDialog(true);
    closeViewer();
    state.user = null;
    state.route = 'overview';
    state.overview.data = null;
    state.overview.loaded = false;
    state.overview.error = '';
    state.overview.seq = 0;
    ['users', 'devices', 'mappings', 'whitelist', 'logs', 'keepalive', 'releases'].forEach(function (k) {
      resetListState(state[k]);
      if (state[k].query !== undefined) state[k].query = '';
    });

    var meName = $('#meName'); if (meName) meName.textContent = '';
    var meAvatar = $('#meAvatar'); if (meAvatar) meAvatar.textContent = '·';
    ['overviewBody', 'usersBody', 'devicesBody', 'mappingsBody', 'whitelistBody', 'logsBody', 'keepaliveBody', 'releasesBody'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.innerHTML = '';
    });
    ['usersMeta', 'devicesMeta', 'mappingsMeta', 'whitelistMeta', 'logsMeta', 'keepaliveMeta', 'releasesMeta'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.textContent = '';
    });
    ['users', 'devices', 'mappings', 'whitelist'].forEach(function (kind) {
      var input = document.getElementById(kind + 'Query');
      if (input) input.value = '';
      var clearBtn = document.querySelector('[data-action="clear-search"][data-target="' + kind + '"]');
      if (clearBtn) clearBtn.hidden = true;
    });
    $all('.nav-item').forEach(function (btn) {
      var active = btn.dataset.route === 'overview';
      btn.classList.toggle('is-active', active);
      if (active) btn.setAttribute('aria-current', 'page');
      else btn.removeAttribute('aria-current');
    });
    var titleEl = $('#pageTitle'); if (titleEl) titleEl.textContent = ROUTES.overview.title;
    var subEl = $('#pageSub'); if (subEl) subEl.textContent = ROUTES.overview.sub;
    Object.keys(ROUTES).forEach(function (r) {
      var panel = document.getElementById(ROUTES[r].panel);
      if (panel) panel.hidden = r !== 'overview';
    });
  }

  function showLogin() {
    showView('login');
    showFormError($('#loginError'), '');
    clearInvalid($('#loginForm'));
    var pw = $('#loginPassword');
    if (pw) pw.value = '';
    setPasswordVisible(false);
    focusLogin();
  }

  function expireSession(message) {
    var now = Date.now();
    if (now - lastExpireAt < 1200) return;
    lastExpireAt = now;
    setToken('');
    resetAppState();
    showLogin();
    toast(message || '登录已过期，请重新登录', 'error');
  }

  function handleAuthError(err) {
    if (err && err.status === 401) {
      expireSession('登录已过期，请重新登录');
      return true;
    }
    return false;
  }

  function enterApp(user) {
    resetAppState();
    state.user = user;
    var name = user && user.username ? String(user.username) : '';
    var meName = $('#meName'); if (meName) meName.textContent = name;
    var meAvatar = $('#meAvatar'); if (meAvatar) meAvatar.textContent = initialOf(name);
    showView('app');
    goRoute('overview');
  }

  async function boot() {
    if (!getToken()) {
      showLogin();
      return;
    }
    showView('boot');
    try {
      var data = await api('/api/v1/auth/me');
      var user = data && data.user;
      if (!user || !user.username) {
        var bad = new Error('登录信息响应异常，请稍后重试');
        bad.status = 0;
        throw bad;
      }
      if (user.role !== 'admin') {
        setToken('');
        showLogin();
        toast('无管理员权限', 'error');
        return;
      }
      enterApp(user);
    } catch (err) {
      if (err && err.status === 401) {
        expireSession('登录已过期，请重新登录');
      } else {
        showLogin();
        toast((err && err.message) || '验证登录状态失败，请重新登录', 'error');
      }
    }
  }

  /* ------------------------------------------------------------
   * 登录 / 退出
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
      showFormError(errEl, '请输入管理员账号');
      toast('请输入管理员账号', 'error');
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
      var data = await api('/api/v1/auth/login', {
        method: 'POST',
        auth: false,
        body: { username: username, password: password }
      });
      if (!data || !data.token || !data.user || !data.user.username) {
        throw new Error('登录响应异常，请稍后重试');
      }
      // 非管理员：不保存 token，提示并留在登录页
      if (data.user.role !== 'admin') {
        setToken('');
        passInput.value = '';
        markInvalid(passInput, false);
        showFormError(errEl, '无管理员权限');
        toast('无管理员权限', 'error');
        if (document.body.dataset.view !== 'login') showLogin();
        passInput.focus();
        return;
      }
      setToken(data.token);
      passInput.value = '';
      showFormError(errEl, '');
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
    try { await api('/api/v1/auth/logout', { method: 'POST' }); } catch (err) { /* 本地状态仍需清理 */ }
    setToken('');
    resetAppState();
    showLogin();
    toast('已退出登录', 'success');
    logoutBusy = false;
    setButtonBusy(btn, false, '');
  }

  /* ------------------------------------------------------------
   * 两步确认（删除 / 停止保活）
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
      if (label) label.textContent = p.idleLabel || '删除';
    }
  }

  async function handleConfirmAction(btn, cfg) {
    if (btn.dataset.confirming !== '1') {
      clearPendingConfirm();
      btn.dataset.confirming = '1';
      btn.classList.add('is-confirming');
      btn.setAttribute('title', '再次点击确认');
      var lab0 = btn.querySelector('.label');
      pendingConfirm = {
        btn: btn,
        timer: setTimeout(clearPendingConfirm, 3500),
        idleLabel: lab0 ? lab0.textContent : (cfg.idleLabel || '')
      };
      if (lab0) lab0.textContent = cfg.confirmText || '确认';
      return;
    }
    clearPendingConfirm();
    btn.disabled = true;
    var label = btn.querySelector('.label');
    if (label) label.textContent = cfg.busyText || '处理中…';
    try {
      await api(cfg.url, { method: cfg.method || 'DELETE' });
      toast(cfg.success, 'success');
      await reloadTarget(cfg.target);
    } catch (err) {
      if (handleAuthError(err)) return;
      toast((err && err.message) || '操作失败', 'error');
      if (btn.isConnected) {
        btn.disabled = false;
        if (label) label.textContent = cfg.idleLabel || '删除';
      }
    }
  }

  /* ------------------------------------------------------------
   * 用户操作：禁用 / 启用
   * ---------------------------------------------------------- */
  async function handleToggleUser(btn) {
    var id = btn.dataset.id || '';
    var username = btn.dataset.username || '';
    var disabled = btn.dataset.disabled === '1';
    if (isSelfTarget(id, username)) {
      toast('不能禁用 / 启用当前登录的管理员账号', 'error');
      return;
    }
    if (toggleBusy) return;
    toggleBusy = id;
    btn.disabled = true;
    try {
      await api('/api/admin/users/' + encodeURIComponent(id) + (disabled ? '/enable' : '/disable'), { method: 'POST' });
      toast((disabled ? '已启用用户 ' : '已禁用用户 ') + username, 'success');
      await loadList('users');
    } catch (err) {
      if (handleAuthError(err)) return;
      toast((err && err.message) || '操作失败', 'error');
      if (btn.isConnected) btn.disabled = false;
    } finally {
      toggleBusy = null;
    }
  }

  /* ------------------------------------------------------------
   * 用户操作：重置密码弹窗
   * ---------------------------------------------------------- */
  function openResetDialog(btn) {
    var id = btn.dataset.id || '';
    var username = btn.dataset.username || '';
    var dlg = $('#resetDialog');
    if (!dlg) return;
    state.resetTarget = { id: id, username: username };
    var sub = $('#resetSub');
    if (sub) sub.textContent = '为账号「' + username + '」设置新密码（8-64 位）。';
    var p1 = $('#resetPassword'); if (p1) p1.value = '';
    var p2 = $('#resetPassword2'); if (p2) p2.value = '';
    showFormError($('#resetError'), '');
    clearInvalid($('#resetForm'));
    markInvalid(p1, false);
    markInvalid(p2, false);
    try { dlg.showModal(); } catch (e) { dlg.setAttribute('open', ''); }
    if (p1 && canAutoFocus()) {
      try { p1.focus({ preventScroll: true }); } catch (e2) { /* ignore */ }
    }
  }

  function closeResetDialog(silent) {
    var dlg = $('#resetDialog');
    state.resetTarget = null;
    if (!dlg) return;
    if (dlg.open) {
      try { dlg.close(); } catch (e) { dlg.removeAttribute('open'); }
    }
    if (!silent) {
      var p1 = $('#resetPassword'); if (p1) p1.value = '';
      var p2 = $('#resetPassword2'); if (p2) p2.value = '';
      showFormError($('#resetError'), '');
      clearInvalid($('#resetForm'));
    }
  }

  async function handleResetSubmit(e) {
    e.preventDefault();
    if (resetBusy) return;
    var target = state.resetTarget;
    if (!target || !target.id) { closeResetDialog(); return; }
    var p1 = $('#resetPassword');
    var p2 = $('#resetPassword2');
    var errEl = $('#resetError');
    var btn = $('#resetSubmit');
    if (!p1 || !p2) return;

    var password = p1.value;
    var confirm = p2.value;
    markInvalid(p1, false);
    markInvalid(p2, false);
    if (password.length < 8 || password.length > 64) {
      markInvalid(p1, true);
      showFormError(errEl, '新密码长度需为 8-64 位');
      toast('新密码长度需为 8-64 位', 'error');
      p1.focus();
      return;
    }
    if (password !== confirm) {
      markInvalid(p2, true);
      showFormError(errEl, '两次输入的密码不一致');
      toast('两次输入的密码不一致', 'error');
      p2.focus();
      return;
    }

    resetBusy = true;
    setButtonBusy(btn, true, '重置中…');
    showFormError(errEl, '');
    try {
      await api('/api/admin/users/' + encodeURIComponent(target.id) + '/reset-password', {
        method: 'POST',
        body: { password: password }
      });
      var username = target.username;
      closeResetDialog();
      toast('已重置 ' + username + ' 的密码', 'success');
      await loadList('users');
    } catch (err) {
      if (handleAuthError(err)) { closeResetDialog(); return; }
      var message = (err && err.message) || '重置密码失败';
      showFormError(errEl, message);
      toast(message, 'error');
    } finally {
      resetBusy = false;
      setButtonBusy(btn, false, '');
    }
  }

  /* ------------------------------------------------------------
   * 搜索 / 刷新
   * ---------------------------------------------------------- */
  function toggleClearButtons(kind) {
    var clearBtn = document.querySelector('[data-action="clear-search"][data-target="' + kind + '"]');
    if (clearBtn) clearBtn.hidden = !(state[kind] && state[kind].query);
  }

  function handleSearchSubmit(form) {
    var kind = form.dataset.search;
    if (!LIST_DEFS[kind]) return;
    var input = document.getElementById(kind + 'Query');
    var q = input ? input.value.trim() : '';
    state[kind].query = q;
    if (state[kind].page !== undefined) state[kind].page = 1;
    toggleClearButtons(kind);
    loadList(kind);
  }

  function handleClearSearch(kind) {
    if (!LIST_DEFS[kind]) return;
    var input = document.getElementById(kind + 'Query');
    if (input) input.value = '';
    state[kind].query = '';
    if (state[kind].page !== undefined) state[kind].page = 1;
    toggleClearButtons(kind);
    loadList(kind);
  }

  /* ------------------------------------------------------------
   * 事件绑定
   * ---------------------------------------------------------- */
  function bindEvents() {
    var loginForm = $('#loginForm');
    if (loginForm) loginForm.addEventListener('submit', handleLoginSubmit);

    var logoutBtn = $('#logoutBtn');
    if (logoutBtn) logoutBtn.addEventListener('click', handleLogout);

    var pwToggle = $('#pwToggle');
    if (pwToggle) {
      pwToggle.addEventListener('click', function () {
        var pw = $('#loginPassword');
        if (pw) setPasswordVisible(pw.type === 'password');
      });
    }
    var loginUser = $('#loginUsername');
    if (loginUser) loginUser.addEventListener('input', function () { markInvalid(loginUser, false); });
    var loginPass = $('#loginPassword');
    if (loginPass) loginPass.addEventListener('input', function () { markInvalid(loginPass, false); });

    $all('.nav-item').forEach(function (btn) {
      btn.addEventListener('click', function () { goRoute(btn.dataset.route); });
    });

    $all('.search-form').forEach(function (form) {
      form.addEventListener('submit', function (e) {
        e.preventDefault();
        handleSearchSubmit(form);
      });
    });

    ['users', 'devices', 'mappings', 'whitelist'].forEach(function (kind) {
      var input = document.getElementById(kind + 'Query');
      if (input) {
        input.addEventListener('input', function () {
          // 输入清空时同步恢复清除按钮显隐（不自动触发搜索）
          var clearBtn = document.querySelector('[data-action="clear-search"][data-target="' + kind + '"]');
          if (clearBtn) clearBtn.hidden = !(input.value.trim() || state[kind].query);
        });
      }
    });

    var resetForm = $('#resetForm');
    if (resetForm) {
      resetForm.addEventListener('submit', handleResetSubmit);
      resetForm.addEventListener('input', function (e) {
        if (e.target && e.target.closest) {
          var field = e.target.closest('.field');
          if (field) field.classList.remove('has-error');
          if (e.target.removeAttribute) e.target.removeAttribute('aria-invalid');
        }
        showFormError($('#resetError'), '');
      });
    }
    var releaseForm = $('#releaseForm');
    if (releaseForm) {
      releaseForm.addEventListener('submit', handleReleaseSubmit);
      releaseForm.addEventListener('input', function (e) {
        if (e.target && e.target.closest) {
          var field = e.target.closest('.field');
          if (field) field.classList.remove('has-error');
          if (e.target.removeAttribute) e.target.removeAttribute('aria-invalid');
        }
        showFormError($('#relError'), '');
      });
      releaseForm.addEventListener('change', function (e) {
        if (e.target && e.target.id === 'relPublished') updateReleaseSubmitLabel();
      });
    }

    var resetDialog = $('#resetDialog');
    if (resetDialog) {
      resetDialog.addEventListener('click', function (e) {
        if (e.target === resetDialog) closeResetDialog();
      });
      resetDialog.addEventListener('close', function () {
        state.resetTarget = null;
        resetBusy = false;
        var btn = $('#resetSubmit');
        if (btn && btn.dataset.wasDisabled !== undefined) setButtonBusy(btn, false, '');
      });
    }

    document.addEventListener('click', function (e) {
      var target = e.target && e.target.closest ? e.target.closest('[data-action]') : null;
      if (!target) { clearPendingConfirm(); return; }
      var action = target.dataset.action;
      var isConfirmable = action === 'delete-user' || action === 'delete-device' ||
        action === 'delete-mapping' || action === 'delete-whitelist' || action === 'stop-keepalive' ||
        action === 'delete-release';
      if (!isConfirmable) clearPendingConfirm();

      if (action === 'go-users') {
        goRoute('users');
      } else if (action === 'go-keepalive') {
        goRoute('keepalive');
      } else if (action === 'view-keepalive') {
        openKeepaliveViewerByOwner(target.dataset.owner || '');
      } else if (action === 'viewer-close') {
        closeViewer();
      } else if (action === 'viewer-retry') {
        connectViewer();
      } else if (action === 'viewer-scale') {
        toggleViewerScale();
      } else if (action === 'viewer-fullscreen') {
        toggleViewerFullscreen();
      } else if (action === 'refresh') {
        reloadTarget(target.dataset.target || state.route);
      } else if (action === 'clear-search') {
        handleClearSearch(target.dataset.target || '');
      } else if (action === 'users-page') {
        var page = parseInt(target.dataset.page || '1', 10);
        if (!isFinite(page) || page < 1) page = 1;
        clearPendingConfirm();
        state.users.page = page;
        loadList('users');
      } else if (action === 'toggle-user') {
        handleToggleUser(target);
      } else if (action === 'reset-password') {
        openResetDialog(target);
      } else if (action === 'close-reset') {
        closeResetDialog();
      } else if (action === 'delete-user') {
        if (isSelfTarget(target.dataset.id, target.dataset.username)) {
          toast('不能删除当前登录的管理员账号', 'error');
          return;
        }
        handleConfirmAction(target, {
          method: 'DELETE',
          url: '/api/admin/users/' + encodeURIComponent(target.dataset.id || ''),
          success: '已删除用户 ' + (target.dataset.username || ''),
          confirmText: '确认删除', idleLabel: '删除', busyText: '删除中…', target: 'users'
        });
      } else if (action === 'delete-device') {
        handleConfirmAction(target, {
          method: 'DELETE',
          url: '/api/admin/devices/' + encodeURIComponent(target.dataset.id || ''),
          success: '已解绑设备 ' + (target.dataset.name || ''),
          confirmText: '确认解绑', idleLabel: '解绑', busyText: '解绑中…', target: 'devices'
        });
      } else if (action === 'delete-mapping') {
        handleConfirmAction(target, {
          method: 'DELETE',
          url: '/api/admin/mappings/' + encodeURIComponent(target.dataset.id || ''),
          success: '已删除端口映射 ' + (target.dataset.name || ''),
          confirmText: '确认删除', idleLabel: '删除', busyText: '删除中…', target: 'mappings'
        });
      } else if (action === 'delete-whitelist') {
        handleConfirmAction(target, {
          method: 'DELETE',
          url: '/api/admin/whitelist/' + encodeURIComponent(target.dataset.id || ''),
          success: '已删除白名单规则 ' + (target.dataset.name || ''),
          confirmText: '确认删除', idleLabel: '删除', busyText: '删除中…', target: 'whitelist'
        });
      } else if (action === 'stop-keepalive') {
        var owner = target.dataset.owner || '';
        handleConfirmAction(target, {
          method: 'POST',
          url: '/api/admin/keepalive/' + encodeURIComponent(owner) + '/stop',
          success: '已发送停止指令（' + (target.dataset.username || owner) + '）',
          confirmText: '确认停止', idleLabel: '停止', busyText: '停止中…', target: 'keepalive'
        });
      } else if (action === 'toggle-release') {
        handleToggleRelease(target);
      } else if (action === 'toggle-mandatory') {
        handleToggleMandatory(target);
      } else if (action === 'copy-release-url') {
        handleCopyReleaseUrl(target.dataset.url || '');
      } else if (action === 'delete-release') {
        handleConfirmAction(target, {
          method: 'DELETE',
          url: '/api/admin/releases/' + encodeURIComponent(target.dataset.id || ''),
          success: '已删除版本 ' + (target.dataset.version || ''),
          confirmText: '确认删除', idleLabel: '删除', busyText: '删除中…', target: 'releases'
        });
      }
    });

    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') clearPendingConfirm();
    });

    // 查看器：窗口尺寸变化 / 全屏切换后重新计算自适应缩放
    window.addEventListener('resize', function () {
      if (viewer.open) applyViewerScale();
    });
    document.addEventListener('fullscreenchange', function () {
      updateViewerFullButton();
      if (viewer.open) setTimeout(applyViewerScale, 60);
    });
  }

  /* ------------------------------------------------------------
   * 启动
   * ---------------------------------------------------------- */
  function init() {
    VIEWS.boot = $('#bootView');
    VIEWS.login = $('#loginView');
    VIEWS.app = $('#appView');
    bindEvents();
    boot();
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();

  // 便于自测与排障：只读诊断信息
  window.__YY_SUPERADMIN__ = {
    basePath: BASE_PATH,
    authApi: AUTH_API,
    adminApi: ADMIN_API,
    resolveBasePath: resolveBasePath,
    getToken: getToken,
    normalizeKeepaliveState: normalizeKeepaliveState,
    // 查看器只读诊断（自测用）
    viewerState: function () {
      return {
        open: viewer.open,
        owner: viewer.item && viewer.item.owner ? String(viewer.item.owner) : '',
        hasClient: !!viewer.client,
        hasTunnel: !!viewer.tunnel,
        hasMouse: !!viewer.mouse,
        hasKeyboard: !!viewer.keyboard,
        hostInDom: !!(viewer.host && viewer.host.isConnected),
        fit: viewer.fit,
        scale: viewer.display ? viewer.display.getScale() : null,
        displayWidth: viewer.display ? viewer.display.getWidth() : 0,
        displayHeight: viewer.display ? viewer.display.getHeight() : 0,
        wsUrl: viewer.wsUrl,
        conn: (function () { var el = document.getElementById('viewerConn'); return el ? el.textContent : ''; })()
      };
    }
  };
})();
