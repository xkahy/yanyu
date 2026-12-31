'use strict';
/**
 * XKRemote signaling relay (multi-user / per-owner keepalive edition).
 * - devices register with a persistent id + secret (first registration binds the secret)
 * - messages are relayed between devices: {type:"relay", to, data} -> {type:"relay", from, data}
 * - the relay never sees WebRTC media/input/frames: those go P2P (or via TURN when ICE needs it)
 * - device online/offline presence is pushed to yanyud: POST <YANYU_INTERNAL_URL>
 *   with header X-Yanyu-Internal: <token>  (token: YANYU_INTERNAL_TOKEN / XK_INTERNAL_TOKEN / *_FILE / built-in default)
 * - RDP keep-alive is tracked per owner (owner = controller deviceId): every owner gets its own
 *   keeper process and its own rdpPort (ssh -R <rdpPort>:127.0.0.1:3389, default 13489 for legacy callers)
 * - internal listing for yanyud super-admin: GET /signal/internal/keepalive (loopback + internal token)
 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { spawn } = require('child_process');
const WebSocket = require('ws');

const PORT = Number(process.env.XK_SIGNAL_PORT || 28100);
const HOST = process.env.XK_SIGNAL_HOST || '127.0.0.1';
const STATE_DIR = process.env.XK_SIGNAL_STATE || '/var/lib/xk-signal';
const DEV_FILE = path.join(STATE_DIR, 'devices.json');
const WS_PATH = '/signal/ws';
const MAX_DATA_BYTES = 300 * 1024;

/* ---------- WebSocket heartbeat（及时发现半开/死连接） ----------
 * 每 WS_PING_INTERVAL_MS 给每个连接发一个 ws ping 帧；记录最后 pong 时间与最后“客户端活动”时间（pong 帧、
 * 客户端 ws ping 帧、任意 JSON 消息如 hello/relay/who/{"type":"ping"}）。
 * 超过 WS_PONG_TIMEOUT_MS 既没有 pong 也没有任何客户端活动 → terminate（随后 close 事件按正常流程清理：
 * 从 conns 移除 + 推 online=false 给 yanyud）。
 * 默认 15s 一个 ping、35s 超时：3 个 tick（≈45s 内）即可判死；可用 XK_WS_PING_INTERVAL_MS / XK_WS_PONG_TIMEOUT_MS 调小（测试用）。
 * 兼容性：标准 WebSocket 客户端（浏览器 / Java java.net.http.WebSocket / OkHttp / Dart web_socket_channel / ws）会自动回 pong；
 * 不回 pong 的客户端只要在超时窗口内主动发业务消息（如 {"type":"ping"}）也能保活（见 heartbeatTick）。
 */
const WS_PING_INTERVAL_MS = Math.max(50, parseInt(process.env.XK_WS_PING_INTERVAL_MS || '', 10) || 15000);
const WS_PONG_TIMEOUT_MS = Math.max(100, parseInt(process.env.XK_WS_PONG_TIMEOUT_MS || '', 10) || 35000);

/* ---------- internal (yanyud) configuration ---------- */
const DEFAULT_INTERNAL_TOKEN = 'yanyu-internal-default-token';
function resolveInternalToken() {
  for (const k of ['YANYU_INTERNAL_TOKEN', 'XK_INTERNAL_TOKEN']) {
    const v = String(process.env[k] || '').trim();
    if (v) return { token: v, source: k };
  }
  for (const k of ['YANYU_INTERNAL_TOKEN_FILE', 'XK_INTERNAL_TOKEN_FILE']) {
    const f = String(process.env[k] || '').trim();
    if (!f) continue;
    try {
      const t = fs.readFileSync(f, 'utf8').trim();
      if (t) return { token: t, source: k + ':' + f };
    } catch (e) {}
  }
  return { token: DEFAULT_INTERNAL_TOKEN, source: 'default' };
}
const INTERNAL = resolveInternalToken();
const YANYU_INTERNAL_URL = String(process.env.YANYU_INTERNAL_URL || 'http://127.0.0.1:18090/api/internal/signal/device').trim();

try { fs.mkdirSync(STATE_DIR, { recursive: true, mode: 0o700 }); } catch (e) {}
let devices = {};
try {
  const raw = JSON.parse(fs.readFileSync(DEV_FILE, 'utf8'));
  if (raw && typeof raw === 'object') devices = raw;
} catch (e) { devices = {}; }

const RELAY_LOG = path.join(STATE_DIR, 'relay.log');
const DIAG_LOG = path.join(STATE_DIR, 'diag.log');
function appendCapped(file, line) {
  try {
    fs.appendFileSync(file, line + '\n');
    const st = fs.statSync(file);
    if (st.size > 2 * 1024 * 1024) fs.renameSync(file, file + '.1');
  } catch (e) {}
}

function isLoopbackAddr(a) {
  const s = String(a || '');
  return s === '::1' || s === '127.0.0.1' || s.startsWith('127.') || s.startsWith('::ffff:127.');
}
function internalTokenOk(given) {
  const a = Buffer.from(String(given || ''), 'utf8');
  const b = Buffer.from(INTERNAL.token, 'utf8');
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

/* ---------- presence push: xk-signal -> yanyud ---------- */
let presenceSeq = 0;
const PRESENCE_TIMEOUT_MS = 2000;
const PRESENCE_RETRY_DELAYS = [500, 1500, 4000]; // 失败后按“当前最新状态”退避重推，最多 3 次（不重推旧事件，避免与后续 hello/close 乱序）
const presenceRetryTimers = new Map(); // deviceId -> timer
const presenceRetryCount = new Map();  // deviceId -> 已安排的重试次数

function clearPresenceRetry(deviceId) {
  const t = presenceRetryTimers.get(deviceId);
  if (t) { clearTimeout(t); presenceRetryTimers.delete(deviceId); }
  presenceRetryCount.delete(deviceId);
}

// 单次异步推送：2s 超时；成功/失败都只写 diag 日志，绝不向调用方抛错，也不阻塞 ws 处理。
function pushPresenceOnce(deviceId, online, onFail) {
  const id = String(deviceId);
  if (!YANYU_INTERNAL_URL) return;
  let u;
  try { u = new URL(YANYU_INTERNAL_URL); } catch (e) { return; }
  const payload = JSON.stringify({ deviceId: id, online: !!online, at: Date.now(), seq: ++presenceSeq });
  const mod = u.protocol === 'https:' ? require('https') : http;
  let finished = false;
  const fail = (why) => {
    if (finished) return;
    finished = true;
    appendCapped(DIAG_LOG, new Date().toISOString() + ' presence push failed id=' + id + ' online=' + online + ' err=' + why);
    if (onFail) onFail();
  };
  try {
    const req = mod.request({
      protocol: u.protocol,
      hostname: u.hostname,
      port: u.port || (u.protocol === 'https:' ? 443 : 80),
      path: u.pathname + (u.search || ''),
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(payload),
        'X-Yanyu-Internal': INTERNAL.token
      },
      timeout: PRESENCE_TIMEOUT_MS
    }, (res) => {
      res.resume();
      if (res.statusCode >= 200 && res.statusCode < 300) {
        finished = true;
        clearPresenceRetry(id); // 推送成功：清掉之前安排的退避重试
      } else {
        fail('status=' + res.statusCode);
      }
    });
    req.on('timeout', () => req.destroy(new Error('timeout')));
    req.on('error', (err) => fail(err.message));
    req.end(payload);
  } catch (e) {
    fail(e.message);
  }
}

function schedulePresenceRetry(deviceId) {
  const id = String(deviceId);
  if (!YANYU_INTERNAL_URL) return;
  if (presenceRetryTimers.has(id)) return; // 已有待执行的重试（到时会推当时的最新状态）
  const attempt = (presenceRetryCount.get(id) || 0) + 1;
  if (attempt > PRESENCE_RETRY_DELAYS.length) { presenceRetryCount.delete(id); return; }
  presenceRetryCount.set(id, attempt);
  const delay = PRESENCE_RETRY_DELAYS[attempt - 1];
  const t = setTimeout(() => {
    presenceRetryTimers.delete(id);
    // 重推“当前最新状态”（conns.has），而不是旧事件，避免重试覆盖之后的 close/上线
    pushPresenceOnce(id, conns.has(id), () => schedulePresenceRetry(id));
  }, delay);
  t.unref();
  presenceRetryTimers.set(id, t);
}

// 触发一次异步推送（hello / close / SIGTERM 用）；不等结果、失败自动退避重试；不会影响 ws 连接。
function pushDevicePresence(deviceId, online) {
  pushPresenceOnce(deviceId, online, () => schedulePresenceRetry(deviceId));
}

/* ---------- RDP keep-alive: one session per owner (owner = controller deviceId) ---------- */
const KEEPALIVES = new Map(); // owner -> state object
const DEFAULT_RDP_PORT = 13489;
const RDP_PORT_MIN = 1;
const RDP_PORT_MAX = 65535;
const KEEPALIVE_TTL_MS = 6 * 3600 * 1000;
const KEEPALIVE_OWNER_GRACE_MS = 15000;
const KEEPALIVE_START_DELAY_MS = 5000;
const KEEPALIVE_TERMINAL_KEEP_MS = 10 * 60 * 1000;
let lastStopped = null; // { owner, message, rdpPort, at } —— 旧版无 owner 的 status 查询用

const startAttempts = new Map();
function rateLimitStart(key) {
  const now = Date.now();
  let b = startAttempts.get(key);
  if (!b || now - b.t > 5 * 60_000) { b = { t: now, n: 0 }; startAttempts.set(key, b); }
  b.n++;
  return b.n <= 6;
}
function tailFile(file, max) {
  try { const s = fs.readFileSync(file, 'utf8'); return s.length > max ? s.slice(-max) : s; } catch (e) { return ''; }
}
function ownerSafeName(owner) {
  return String(owner).replace(/[^A-Za-z0-9_.-]/g, '_').slice(0, 48) || 'unknown';
}
function ownerLogFile(owner) {
  return path.join(STATE_DIR, 'keepalive-' + ownerSafeName(owner) + '.log');
}
function ownerViewerPortFile(owner) {
  return path.join(STATE_DIR, 'keepalive-' + ownerSafeName(owner) + '.viewer.port');
}
function newKeepaliveState(owner, rdpPort) {
  return {
    owner: owner, rdpPort: rdpPort, proc: null, state: 'stopped', message: '未开启', startedAt: 0,
    mode: null, width: 0, height: 0, logFile: ownerLogFile(owner),
    viewerPort: null, viewerPortFile: ownerViewerPortFile(owner), viewerPortTimer: null,
    startTimer: null, ttlTimer: null, ownerTimer: null, cpuTimer: null, cleanTimer: null,
    lastRx: null, lastRxT: 0, lastSeenAt: 0
  };
}
function clearKeepaliveTimers(k) {
  for (const n of ['startTimer', 'ttlTimer', 'ownerTimer', 'cpuTimer', 'cleanTimer', 'viewerPortTimer']) {
    if (k[n]) { clearTimeout(k[n]); k[n] = null; }
  }
}
// 停止/重启 keeper 时清理 viewer 端口记录（端口文件由 keeper 写，这里兜底删除）
function resetViewerPort(k) {
  if (k.viewerPortTimer) { clearTimeout(k.viewerPortTimer); k.viewerPortTimer = null; }
  k.viewerPort = null;
  if (k.viewerPortFile) { try { fs.unlinkSync(k.viewerPortFile); } catch (e) {} }
}
// keeper 在 guacd ready 后开 viewer ws 服务并把随机端口写入 viewerPortFile；这里轮询读取（最多 60s）
function startViewerPortPoll(k, proc) {
  const deadline = Date.now() + 60_000;
  k.viewerPortTimer = setInterval(() => {
    if (k.proc !== proc || Date.now() > deadline) {
      clearTimeout(k.viewerPortTimer); k.viewerPortTimer = null;
      return;
    }
    let raw = '';
    try { raw = fs.readFileSync(k.viewerPortFile, 'utf8').trim(); } catch (e) { return; }
    const p = Number(raw);
    if (Number.isInteger(p) && p > 0 && p < 65536) {
      clearTimeout(k.viewerPortTimer); k.viewerPortTimer = null;
      k.viewerPort = p;
      appendCapped(DIAG_LOG, new Date().toISOString() + ' keepalive viewer port owner=' + k.owner + ' port=' + p);
    }
  }, 150);
  k.viewerPortTimer.unref();
}
function killProc(proc) {
  if (!proc) return;
  try { process.kill(-proc.pid, 'SIGTERM'); } catch (e) { try { proc.kill('SIGTERM'); } catch (_) {} }
  const t = setTimeout(() => {
    try { process.kill(-proc.pid, 'SIGKILL'); } catch (e) { try { proc.kill('SIGKILL'); } catch (_) {} }
  }, 2000);
  t.unref();
}
function scheduleTerminalCleanup(k) {
  // 进程自行退出后的终态条目保留一段时间供 status 查询，之后清理，避免 Map 无限增长
  if (k.cleanTimer) clearTimeout(k.cleanTimer);
  k.cleanTimer = setTimeout(() => {
    k.cleanTimer = null;
    if (KEEPALIVES.get(k.owner) === k && !k.proc) KEEPALIVES.delete(k.owner);
  }, KEEPALIVE_TERMINAL_KEEP_MS);
  k.cleanTimer.unref();
}
// 显式/自动停止：杀掉进程并从 Map 移除，同时记录 lastStopped 以兼容旧版无 owner 的 status
function stopKeepalive(owner, reason) {
  const k = KEEPALIVES.get(owner);
  if (!k) {
    lastStopped = { owner: owner, message: reason || '已停止', rdpPort: null, at: Date.now() };
    return false;
  }
  clearKeepaliveTimers(k);
  resetViewerPort(k);
  const proc = k.proc;
  k.proc = null; k.startedAt = 0; k.width = 0; k.height = 0; k.mode = null;
  killProc(proc);
  k.state = 'stopped';
  k.message = reason || '已停止';
  lastStopped = { owner: owner, message: k.message, rdpPort: k.rdpPort || null, at: Date.now() };
  KEEPALIVES.delete(owner);
  appendCapped(DIAG_LOG, new Date().toISOString() + ' keepalive stopped owner=' + owner + ': ' + k.message);
  return true;
}
function stopAllKeepalives(reason) {
  for (const owner of Array.from(KEEPALIVES.keys())) stopKeepalive(owner, reason || '信令服务退出');
}
// 新会话启动前清掉其他 owner 的终态残留（无进程的条目）
function pruneTerminalSessions(exceptOwner) {
  for (const [o, k] of Array.from(KEEPALIVES.entries())) {
    if (o !== exceptOwner && !k.proc) { clearKeepaliveTimers(k); KEEPALIVES.delete(o); }
  }
}
function parseRdpPort(v) {
  if (v === undefined || v === null || v === '') return DEFAULT_RDP_PORT;
  const n = Number(v);
  if (!Number.isInteger(n) || n < RDP_PORT_MIN || n > RDP_PORT_MAX) return null;
  return n;
}
function startKeepalive(user, password, owner, width, height, rdpPort) {
  pruneTerminalSessions(owner);
  let k = KEEPALIVES.get(owner);
  if (!k) { k = newKeepaliveState(owner, rdpPort); KEEPALIVES.set(owner, k); }
  // 同一 owner 重新 start：先结束旧进程，再复用该 owner 的状态对象
  clearKeepaliveTimers(k);
  resetViewerPort(k);
  if (k.proc) killProc(k.proc);
  k.proc = null; k.startedAt = 0;

  const w = Math.max(1280, Math.min(2560, Number(width) || 1920)) & ~1;
  const h = Math.max(720, Math.min(1600, Number(height) || 1080)) & ~1;
  const mode = (process.env.XK_KEEPALIVE_MODE || 'guacd').toLowerCase() === 'xfreerdp' ? 'xfreerdp' : 'guacd';
  const port = rdpPort || DEFAULT_RDP_PORT;
  const spawnEnv = Object.assign({}, process.env, {
    HOME: process.env.HOME || '/root',
    PATH: process.env.PATH || '/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin'
  });
  // 查看画面（guacd 模式）：keeper 在 guacd ready 后开 viewer ws 服务，并把随机端口写入该文件供这里读取
  spawnEnv.XK_VIEWER_PORT_FILE = k.viewerPortFile;
  spawnEnv.XK_VIEWER_OWNER = owner;
  let cmd, cargs;
  if (mode === 'xfreerdp') {
    const args = [
      '-a', '-s', `-screen 0 ${w}x${h}x16`,
      '/usr/bin/xfreerdp',
      `/v:127.0.0.1:${port}`,
      `/u:${user}`, `/p:${password}`,
      '/sec:nla', '/cert:ignore', `/size:${w}x${h}`, '/bpp:16',
      '-suppress-output', '-gfx', '/frame-ack:16',
      '/network:lan', '/audio-mode:2', '/log-level:WARN',
      '+auto-reconnect', '/auto-reconnect-max-retries:3'
    ];
    cmd = '/usr/bin/nice'; cargs = ['-n', '-10', '/usr/bin/xvfb-run'].concat(args);
  } else {
    spawnEnv.XK_GUAC_USER = user;
    spawnEnv.XK_GUAC_PASS = password;
    spawnEnv.XK_GUAC_W = String(w);
    spawnEnv.XK_GUAC_H = String(h);
    spawnEnv.XK_GUAC_RDP_HOST = '127.0.0.1';
    spawnEnv.XK_GUAC_RDP_PORT = String(port);
    cmd = process.execPath;
    cargs = [path.join(__dirname, 'guac_keeper.js')];
  }
  let fd = null;
  try {
    try { fs.writeFileSync(k.logFile, '', { mode: 0o600 }); } catch (e) {}
    fd = fs.openSync(k.logFile, 'w');
    const proc = spawn(cmd, cargs, { detached: true, env: spawnEnv, stdio: ['ignore', fd, fd] });
    try { fs.closeSync(fd); fd = null; } catch (e) {}
    k.proc = proc; k.state = 'starting'; k.message = '正在建立 RDP 保活会话…';
    k.startedAt = Date.now(); k.width = w; k.height = h; k.mode = mode; k.rdpPort = port;
    k.lastRx = null; k.lastRxT = 0; k.lastSeenAt = Date.now();
    if (mode === 'guacd') startViewerPortPoll(k, proc); // 仅 guacd 模式有画面桥；xfreerdp 没有查看器
    appendCapped(DIAG_LOG, new Date().toISOString() + ' keepalive start mode=' + mode + ' owner=' + owner + ' rdpPort=' + port + ' user=' + user + ' ' + w + 'x' + h + ' pid=' + proc.pid);
    const failState = (tail, code) => {
      const ge = tail.match(/guacd_error:\s*(.*)/);
      const gd = tail.match(/guacd_disconnect:\s*(.*)/);
      const em = tail.match(/\berror:\s*(.+)/);
      const authRe = /LOGON_FAILURE|ERRCONNECT_LOGON_FAILURE|Authentication failure|ERRCONNECT_AUTHENTICATION_FAILED|STATUS_LOGON_FAILURE|Authentication failed|authentication failure|logon failure|invalid credentials|auth.*fail/i;
      if (ge) {
        const tt = ge[1].trim();
        if (authRe.test(tt)) return { state: 'failed', message: 'RDP 认证失败（账号/密码不对或该账号不允许远程登录）' };
        return { state: 'failed', message: ('保活失败：' + tt.replace(/\d+\./g, ' ').trim()).slice(0, 240) };
      }
      if (gd) {
        const tt = gd[1].trim();
        if (authRe.test(tt)) return { state: 'failed', message: 'RDP 认证失败（账号/密码不对或该账号不允许远程登录）' };
        return { state: 'failed', message: ('保活连接被断开（认证失败或 RDP 不可用）' + (tt ? '：' + tt : '')).slice(0, 240) };
      }
      if (em) return { state: 'failed', message: ('保活失败：' + em[1]).slice(0, 240) };
      if (authRe.test(tail)) return { state: 'failed', message: 'RDP 认证失败（账号/密码不对或该账号不允许远程登录）' };
      return { state: 'stopped', message: '保活连接已断开 (exit=' + code + ')' };
    };
    proc.on('error', (err) => {
      if (k.proc !== proc) return;
      clearKeepaliveTimers(k);
      resetViewerPort(k);
      k.proc = null; k.startedAt = 0; k.width = 0; k.height = 0; k.mode = null;
      k.state = 'failed'; k.message = '无法启动保活进程: ' + err.message;
      scheduleTerminalCleanup(k);
    });
    proc.on('exit', (code, signal) => {
      if (k.proc !== proc) return;
      const tail = tailFile(k.logFile, 4000);
      clearKeepaliveTimers(k);
      resetViewerPort(k);
      k.proc = null; k.startedAt = 0; k.width = 0; k.height = 0; k.mode = null;
      const fs2 = failState(tail, code);
      k.state = fs2.state; k.message = fs2.message;
      lastStopped = { owner: owner, message: k.message, rdpPort: k.rdpPort || null, at: Date.now() };
      appendCapped(DIAG_LOG, new Date().toISOString() + ' keepalive exit code=' + code + ' owner=' + owner + ' state=' + k.state + ' msg=' + k.message);
      scheduleTerminalCleanup(k);
    });
    k.startTimer = setTimeout(() => {
      k.startTimer = null;
      if (k.proc !== proc) return;
      const tail = tailFile(k.logFile, 2000);
      if (/LOGON_FAILURE|ERRCONNECT_LOGON_FAILURE|Authentication failure|guacd_error|guacd_disconnect/i.test(tail)) return;
      k.state = 'running';
      k.message = mode === 'guacd' ? '保活会话运行中（guacd 通道）' : '保活会话运行中';
      k.lastSeenAt = Date.now();
      appendCapped(DIAG_LOG, new Date().toISOString() + ' keepalive running mode=' + mode + ' owner=' + owner);
    }, KEEPALIVE_START_DELAY_MS);
    k.ttlTimer = setTimeout(() => {
      if (k.proc === proc && KEEPALIVES.get(owner) === k) stopKeepalive(owner, '保活超时（6 小时）自动结束');
    }, KEEPALIVE_TTL_MS);
    k.ttlTimer.unref();
    k.cpuTimer = setInterval(() => {
      if (k.proc !== proc) return;
      k.lastSeenAt = Date.now();
      try {
        const { execFileSync } = require('child_process');
        const cpu = (n) => { try { return execFileSync('/bin/ps', ['-C', n, '-o', '%cpu=', '--no-headers']).toString().trim().replace(/\s+/g, ' '); } catch (e) { return ''; } };
        appendCapped(DIAG_LOG, new Date().toISOString() + ' keepalive cpu owner=' + owner + ' xfreerdp=' + cpu('xfreerdp') + ' xvfb=' + cpu('Xvfb') + ' guacd=' + cpu('guacd'));
        let iface = null;
        try {
          const routes = fs.readFileSync('/proc/net/route', 'utf8').split('\n').slice(1);
          for (const l of routes) {
            const pr = l.trim().split(/\s+/);
            if (pr.length >= 8 && pr[1] === '00000000' && pr[7] === '00000000') { iface = pr[0]; break; }
          }
        } catch (e) {}
        if (!iface) return;
        const dev = fs.readFileSync('/proc/net/dev', 'utf8').split('\n').find((l) => l.trim().startsWith(iface + ':'));
        if (dev) {
          const fields = dev.split(':')[1].trim().split(/\s+/);
          const rx = Number(fields[0]); const now = Date.now();
          if (k.lastRx !== null && now > k.lastRxT) {
            const kbps = Math.round((rx - k.lastRx) * 8 / (now - k.lastRxT));
            appendCapped(DIAG_LOG, new Date().toISOString() + ' keepalive net ' + iface + '_rx_kbps=' + kbps + ' owner=' + owner);
          }
          k.lastRx = rx; k.lastRxT = now;
        }
      } catch (e) {}
    }, 10000);
    k.cpuTimer.unref();
  } catch (e) {
    if (fd !== null) { try { fs.closeSync(fd); } catch (_) {} }
    k.state = 'failed'; k.message = '启动保活失败: ' + e.message;
    scheduleTerminalCleanup(k);
  }
  return k;
}

function idleStatus(owner) {
  return { state: 'stopped', message: '未开启', owner: owner || null, rdpPort: null, startedAt: 0, width: 0, height: 0, mode: null };
}
function statusOf(k) {
  return {
    state: k.state, message: k.message, owner: k.owner, rdpPort: k.rdpPort, startedAt: k.startedAt,
    width: k.width, height: k.height, mode: k.mode,
    logTail: k.state === 'failed' ? tailFile(k.logFile, 500).slice(-300) : undefined
  };
}
// owner 指定：返回该 owner 的状态（不存在时回落到最近一次 lastStopped 的提示，再否则 idle）
// owner 为空：旧版单对象兼容 —— 0 个会话返回最近停止/idle；1 个会话返回该会话；多个会话返回 null（调用方回 409）
function keepaliveStatus(owner, allowLegacy = true) {
  const o = String(owner || '').trim();
  if (o) {
    const k = KEEPALIVES.get(o);
    if (k) return statusOf(k);
    if (lastStopped && lastStopped.owner === o) {
      return { state: 'stopped', message: lastStopped.message, owner: o, rdpPort: lastStopped.rdpPort, startedAt: 0, width: 0, height: 0, mode: null };
    }
    return idleStatus(o);
  }
  if (!allowLegacy) return null;
  if (KEEPALIVES.size === 0) {
    if (lastStopped) {
      return { state: 'stopped', message: lastStopped.message, owner: null, rdpPort: lastStopped.rdpPort, startedAt: 0, width: 0, height: 0, mode: null };
    }
    return idleStatus(null);
  }
  if (KEEPALIVES.size === 1) return statusOf(KEEPALIVES.values().next().value);
  return null;
}
// 供 yanyud 超管后台展示的全部 owner 会话（含进程已退出但保留的终态条目）
function keepaliveSnapshots() {
  const items = [];
  for (const k of KEEPALIVES.values()) {
    items.push({
      owner: k.owner,
      state: k.state,
      pid: k.proc && k.proc.pid ? k.proc.pid : null,
      mode: k.mode,
      rdpPort: k.rdpPort,
      width: k.width,
      height: k.height,
      startedAt: k.startedAt,
      lastSeen: k.lastSeenAt ? new Date(k.lastSeenAt).toISOString() : null,
      message: k.message,
      viewerPort: k.viewerPort || null
    });
  }
  return items;
}
function scheduleOwnerOfflineStop(ownerId) {
  if (!ownerId) return;
  const k = KEEPALIVES.get(ownerId);
  if (!k) return;
  if (k.ownerTimer) clearTimeout(k.ownerTimer);
  k.ownerTimer = setTimeout(() => {
    k.ownerTimer = null;
    const cur = KEEPALIVES.get(ownerId);
    if (cur === k && k.proc && !conns.has(ownerId)) stopKeepalive(ownerId, '控制端已离线，保活自动结束');
  }, KEEPALIVE_OWNER_GRACE_MS);
}

let saveTimer = null;
function saveDevices() {
  if (saveTimer) return;
  saveTimer = setTimeout(() => {
    saveTimer = null;
    try {
      const tmp = DEV_FILE + '.tmp';
      fs.writeFileSync(tmp, JSON.stringify(devices), { mode: 0o600 });
      fs.renameSync(tmp, DEV_FILE);
    } catch (e) { console.error('[signal] save failed', e.message); }
  }, 500);
}

const conns = new Map(); // deviceId -> ws

function send(ws, obj) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    try { ws.send(JSON.stringify(obj)); } catch (e) {}
  }
}

function readJsonBody(req, limit = 65536) {
  return new Promise((resolve, reject) => {
    let raw = '';
    req.on('data', (c) => { raw += c; if (raw.length > limit) { reject(new Error('too_large')); req.destroy(); } });
    req.on('end', () => { try { resolve(raw ? JSON.parse(raw) : {}); } catch (e) { reject(new Error('bad_json')); } });
    req.on('error', reject);
  });
}

const server = http.createServer((req, res) => {
  if (req.url === '/signal/health') {
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify({ ok: true, online: conns.size, keepalives: KEEPALIVES.size }));
    return;
  }
  if (req.method === 'GET' && req.url.split('?')[0] === '/signal/internal/keepalive') {
    const json = (code, obj) => {
      const s = JSON.stringify(obj);
      res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', 'Content-Length': Buffer.byteLength(s) });
      res.end(s);
    };
    if (!isLoopbackAddr(req.socket.remoteAddress)) return json(403, { ok: false, error: 'forbidden', message: '仅允许本机访问' });
    if (!internalTokenOk(req.headers['x-yanyu-internal'])) return json(401, { ok: false, error: 'unauthorized', message: '内部接口令牌无效' });
    return json(200, { ok: true, items: keepaliveSnapshots() });
  }
  if (req.method === 'GET' && req.url.split('?')[0] === '/signal/internal/keepalive/view') {
    const json = (code, obj) => {
      const s = JSON.stringify(obj);
      res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', 'Content-Length': Buffer.byteLength(s) });
      res.end(s);
    };
    if (!isLoopbackAddr(req.socket.remoteAddress)) return json(403, { ok: false, error: 'forbidden', message: '仅允许本机访问' });
    if (!internalTokenOk(req.headers['x-yanyu-internal'])) return json(401, { ok: false, error: 'unauthorized', message: '内部接口令牌无效' });
    const q = new URLSearchParams(req.url.split('?')[1] || '');
    const owner = String(q.get('owner') || '').trim();
    if (!owner) return json(400, { ok: false, error: 'bad_request', message: '缺少 owner 参数' });
    const k = KEEPALIVES.get(owner);
    if (!k) return json(404, { ok: false, error: 'not_found', message: '该 owner 没有保活会话' });
    return json(200, {
      ok: true, owner: k.owner, state: k.state, pid: k.proc ? k.proc.pid : null,
      mode: k.mode || null, rdpPort: k.rdpPort || null, wsPort: k.viewerPort || null, hasProcess: !!k.proc
    });
  }
  if (req.method === 'POST' && req.url === '/signal/diag') {
    let body = '';
    req.on('data', (c) => { body += c; if (body.length > 65536) req.destroy(); });
    req.on('end', () => {
      const ip = req.headers['x-real-ip'] || (req.socket.remoteAddress || '');
      appendCapped(DIAG_LOG, new Date().toISOString() + ' ' + ip + ' ' + body.slice(0, 4000).replace(/\s+/g, ' '));
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*' });
      res.end('{"ok":true}');
    });
    return;
  }
  if (req.url.startsWith('/signal/keepalive/')) {
    handleKeepaliveHttp(req, res).catch((e) => {
      try { res.writeHead(500, { 'Content-Type': 'application/json; charset=utf-8' }); res.end(JSON.stringify({ error: 'internal', message: e.message })); } catch (_) {}
    });
    return;
  }
  if ((req.method === 'GET' || req.method === 'HEAD') && req.url.startsWith('/signal/download/')) {
    try {
      const rawName = decodeURIComponent(req.url.slice('/signal/download/'.length).split('?')[0]);
      if (!/^[A-Za-z0-9._-]+$/.test(rawName) || rawName.includes('..')) { res.writeHead(404); res.end('not found'); return; }
      const fp = path.join(STATE_DIR, 'downloads', rawName);
      fs.stat(fp, (err, st) => {
        if (err || !st.isFile()) { res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }); res.end('not found'); return; }
        let ct = 'application/octet-stream';
        if (rawName.endsWith('.apk')) ct = 'application/vnd.android.package-archive';
        else if (rawName.endsWith('.zip')) ct = 'application/zip';
        else if (rawName.endsWith('.md') || rawName.endsWith('.txt')) ct = 'text/plain; charset=utf-8';
        res.writeHead(200, { 'Content-Type': ct, 'Content-Length': st.size, 'Content-Disposition': 'attachment; filename="' + rawName + '"', 'Cache-Control': 'no-store' });
        if (req.method === 'HEAD') { res.end(); return; } // HEAD 只回头（curl -I / 下载器探测），不读文件体
        fs.createReadStream(fp).pipe(res);
      });
    } catch (e) { res.writeHead(404); res.end('not found'); }
    return;
  }
  res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
  res.end('not found');
});

async function handleKeepaliveHttp(req, res) {
  const ip = req.headers['x-real-ip'] || (req.socket.remoteAddress || '');
  const qIdx = req.url.indexOf('?');
  const p = qIdx >= 0 ? req.url.slice(0, qIdx) : req.url;
  const query = new URLSearchParams(qIdx >= 0 ? req.url.slice(qIdx + 1) : '');
  const ownerParam = String(query.get('owner') || '').trim();
  const json = (code, obj) => {
    const s = JSON.stringify(obj);
    res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', 'Content-Length': Buffer.byteLength(s) });
    res.end(s);
  };
  if (req.method === 'GET' && p === '/signal/keepalive/status') {
    const st = keepaliveStatus(ownerParam);
    if (st === null) {
      return json(409, { ok: false, error: 'multiple_owners', message: '当前存在多个保活会话，请使用 ?owner=<deviceId> 查询', owners: Array.from(KEEPALIVES.keys()) });
    }
    return json(200, st);
  }
  if (req.method === 'POST' && p === '/signal/keepalive/start') {
    let body; try { body = await readJsonBody(req); } catch (e) { return json(400, { ok: false, error: e.message }); }
    const user = String(body.user || '').trim();
    const password = String(body.password || '');
    const owner = String(body.owner || '').trim();
    if (!/^[^\r\n]{1,64}$/.test(user) || !password || password.length > 128) return json(400, { ok: false, error: 'bad_credentials' });
    const rdpPort = parseRdpPort(body.rdpPort);
    if (rdpPort === null) return json(400, { ok: false, error: 'bad_rdp_port', message: 'rdpPort 需为 1-65535 的整数' });
    if (!owner || !conns.has(owner)) return json(403, { ok: false, error: 'controller_offline', message: '控制端未连接信令' });
    // 限速按 ip+owner 计：yanyud 代理过来时 ip 都是 127.0.0.1，按 owner 分开计数才不会互相挤占
    if (!rateLimitStart(ip + '|' + owner)) return json(429, { ok: false, error: 'rate_limited', message: '尝试过于频繁，请稍后再试' });
    const k = startKeepalive(user, password, owner, body.width, body.height, rdpPort);
    return json(200, { ok: true, state: k.state, message: k.message, owner: k.owner, rdpPort: k.rdpPort, width: k.width, height: k.height });
  }
  if (req.method === 'POST' && p === '/signal/keepalive/stop') {
    let body = {}; try { body = await readJsonBody(req); } catch (e) {}
    const owner = body.owner ? String(body.owner).trim() : '';
    if (owner) {
      stopKeepalive(owner, '控制端关闭保活');
      return json(200, { ok: true, state: 'stopped', owner });
    }
    // 旧行为（不带 owner）：没有会话 → ok；只有一个 → 停它；多个 → 要求指定 owner，避免误停其他用户
    if (KEEPALIVES.size === 0) return json(200, { ok: true, state: 'stopped' });
    if (KEEPALIVES.size === 1) {
      const only = KEEPALIVES.keys().next().value;
      stopKeepalive(only, '控制端关闭保活');
      return json(200, { ok: true, state: 'stopped' });
    }
    return json(409, { ok: false, error: 'multiple_owners', message: '当前存在多个保活会话，请指定 owner', owners: Array.from(KEEPALIVES.keys()) });
  }
  return json(404, { ok: false, error: 'not_found' });
}

const wss = new WebSocket.Server({ server, path: WS_PATH, maxPayload: 512 * 1024, perMessageDeflate: false });

wss.on('connection', (ws) => {
  ws.isAlive = true;
  ws.deviceId = null;
  ws.msgCount = 0;
  ws.msgWindowStart = Date.now();
  ws.lastPongAt = Date.now();     // 最近一次收到 pong 帧的时间
  ws.lastActivityAt = Date.now(); // 最近一次收到 pong / 客户端 ping 帧 / 任意消息（hello、relay、who、业务 ping…）的时间
  ws.on('pong', () => { ws.lastPongAt = Date.now(); ws.lastActivityAt = Date.now(); ws.isAlive = true; });
  // 客户端主动发来的 ws ping 帧也算活跃（ws 库收到 ping 会自动回 pong）
  ws.on('ping', () => { ws.lastActivityAt = Date.now(); });
  // 连接建立时立刻发一次 ping：尽快验证客户端是否真的可达（半开连接在 ~超时后就会被清掉）
  try { ws.ping(); } catch (e) {}

  ws.on('message', (buf) => {
    // 任意消息都算客户端活跃（用于“不回 pong 的客户端用业务消息保活”的兜底）
    ws.lastActivityAt = Date.now();
    // simple rate limit: 600 messages per 10 seconds
    const now = Date.now();
    if (now - ws.msgWindowStart > 10000) { ws.msgWindowStart = now; ws.msgCount = 0; }
    if (++ws.msgCount > 600) { send(ws, { type: 'error', code: 'rate_limited' }); return; }

    let m;
    try { m = JSON.parse(buf.toString('utf8')); } catch (e) { return send(ws, { type: 'error', code: 'bad_json' }); }
    if (!m || typeof m !== 'object') return;

    if (m.type === 'hello') {
      const id = String(m.id || '');
      const secret = String(m.secret || '');
      if (!/^[0-9]{6,12}$/.test(id)) return send(ws, { type: 'error', code: 'bad_id' });
      if (!/^[0-9a-fA-F]{32,128}$/.test(secret)) return send(ws, { type: 'error', code: 'bad_secret' });
      const rec = devices[id];
      if (rec && String(rec.secret).toLowerCase() !== secret.toLowerCase()) {
        send(ws, { type: 'error', code: 'id_taken' });
        setTimeout(() => { try { ws.close(4001, 'id_taken'); } catch (e) {} }, 50);
        return;
      }
      if (!rec) {
        devices[id] = { secret: secret.toLowerCase(), name: String(m.name || '').slice(0, 40), firstSeen: Date.now(), lastSeen: Date.now() };
      } else {
        rec.lastSeen = Date.now();
        if (m.name) rec.name = String(m.name).slice(0, 40);
      }
      saveDevices();
      const old = conns.get(id);
      if (old && old !== ws) {
        old.deviceId = null; // 让旧连接的 close 处理器忽略（连接代际判断：旧 ws 不再代表该设备）
        send(old, { type: 'error', code: 'replaced' });
        try { old.close(4002, 'replaced'); } catch (e) {}
      }
      conns.set(id, ws);
      ws.deviceId = id;
      const ownerKeepalive = KEEPALIVES.get(id);
      if (ownerKeepalive && ownerKeepalive.ownerTimer) { clearTimeout(ownerKeepalive.ownerTimer); ownerKeepalive.ownerTimer = null; }
      appendCapped(RELAY_LOG, new Date().toISOString() + ' hello ' + id + ' ' + (m.name || ''));
      send(ws, { type: 'welcome', id });
      // 通知 yanyud：设备上线（替换旧连接时这里也会再推一次 online=true，旧连接 close 不会推 false）
      pushDevicePresence(id, true);
      return;
    }

    if (!ws.deviceId) return send(ws, { type: 'error', code: 'not_registered' });

    if (m.type === 'relay') {
      const to = String(m.to || '');
      const dataStr = JSON.stringify(m.data === undefined ? null : m.data);
      if (dataStr.length > MAX_DATA_BYTES) return send(ws, { type: 'error', code: 'too_large' });
      const target = conns.get(to);
      const kind = (m.data && typeof m.data === 'object' && m.data.kind) ? String(m.data.kind) : '';
      const online = !!(target && target.readyState === WebSocket.OPEN);
      appendCapped(RELAY_LOG, new Date().toISOString() + ' ' + ws.deviceId + ' -> ' + to + ' kind=' + kind + ' bytes=' + dataStr.length + ' online=' + online);
      if (!target || target.readyState !== WebSocket.OPEN) {
        send(ws, { type: 'relay_error', to, code: 'offline' });
        return;
      }
      send(target, { type: 'relay', from: ws.deviceId, data: m.data === undefined ? null : m.data });
      return;
    }

    if (m.type === 'who') {
      const id = String(m.id || '');
      send(ws, { type: 'who', id, online: conns.has(id) });
      return;
    }

    if (m.type === 'ping') { send(ws, { type: 'pong' }); return; }
    send(ws, { type: 'error', code: 'unknown_type' });
  });

  ws.on('close', () => {
    // 只有当前这个 ws 仍是该设备的当前连接时才标记离线（被替换的旧 ws 的 deviceId 已被清空，不会走到这里）
    if (ws.deviceId && conns.get(ws.deviceId) === ws) {
      const id = ws.deviceId;
      conns.delete(id);
      scheduleOwnerOfflineStop(id);
      pushDevicePresence(id, false);
    }
  });
  ws.on('error', () => {});
});

// 心跳 watchdog：每个 tick 先判断“是否长时间既没有 pong 也没有任何客户端活动” → 超时 terminate；否则发 ws ping 帧。
//   - 标准客户端（自动回 pong）→ lastPongAt 持续刷新，连接保持；
//   - 不回 pong 的客户端，只要在超时窗口内主动发任意消息（{"type":"ping"}、hello、relay…）→ lastActivityAt 刷新，同样保活；
//   - 半开死连接（既无 pong 也无任何消息，hello 前后都适用）→ 最多 timeout + interval 内被发现并清理：
//     terminate → 'close' 事件 → 从 conns 移除（若是当前连接）→ 推 online=false 给 yanyud。
// 注意：被替换的旧 ws 在 hello 时已被清空 deviceId，它的 close 不会推 online=false（替换逻辑保持不变）。
function heartbeatTick() {
  const now = Date.now();
  for (const ws of wss.clients) {
    const lastAlive = Math.max(ws.lastPongAt || 0, ws.lastActivityAt || 0);
    if (now - lastAlive > WS_PONG_TIMEOUT_MS) {
      appendCapped(DIAG_LOG, new Date().toISOString() + ' ws heartbeat timeout, terminating id=' + (ws.deviceId || '-'));
      try { ws.terminate(); } catch (e) {}
      continue;
    }
    try { ws.ping(); } catch (e) {}
  }
}
let pingTimer = null;
function start() {
  server.listen(PORT, HOST, () => {
    console.log('[xk-signal] listening on', HOST + ':' + server.address().port, 'path', WS_PATH, 'devices:', Object.keys(devices).length,
      'heartbeat:', WS_PING_INTERVAL_MS + 'ms/' + WS_PONG_TIMEOUT_MS + 'ms',
      'internal-token:', INTERNAL.source === 'default' ? 'DEFAULT(请配置 YANYU_INTERNAL_TOKEN / XK_INTERNAL_TOKEN)' : INTERNAL.source);
  });
  pingTimer = setInterval(heartbeatTick, WS_PING_INTERVAL_MS);
}

if (require.main === module) {
  start();
  process.on('SIGTERM', () => {
    try { clearInterval(pingTimer); } catch (e) {}
    // 尽力通知 yanyud 所有在线设备离线，并停掉保活子进程
    for (const id of Array.from(conns.keys())) pushDevicePresence(id, false);
    stopAllKeepalives('信令服务退出');
    try { wss.close(); } catch (e) {}
    try { server.close(); } catch (e) {}
    setTimeout(() => process.exit(0), 300);
  });
}

module.exports = {
  server, wss, start, conns, KEEPALIVES, INTERNAL,
  keepaliveStatus, keepaliveSnapshots, startKeepalive, stopKeepalive, stopAllKeepalives,
  pushDevicePresence, resolveInternalToken, heartbeatTick, WS_PING_INTERVAL_MS, WS_PONG_TIMEOUT_MS
};
