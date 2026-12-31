'use strict';
/**
 * XK Access Gateway
 * - Admin login (auto-detects the logged-in client's real IP via Caddy headers)
 * - IP / CIDR whitelist management
 * - Only whitelisted client IPs may reach the tunneled apps (workbench / API gateway / ComfyUI)
 * - Listens on 127.0.0.1 only; Caddy terminates TLS and sets X-Real-IP / X-Forwarded-For
 */
const http = require('http');
const net = require('net');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const URL = require('url').URL;

const CONFIG_PATH = process.env.XK_CONFIG || '/etc/xk-gateway/config.json';
const cfg = JSON.parse(fs.readFileSync(CONFIG_PATH, 'utf8'));
const LISTEN_HOST = cfg.listenHost || '127.0.0.1';
const STATE_DIR = cfg.stateDir || '/var/lib/xk-gateway';
const WL_FILE = path.join(STATE_DIR, 'whitelist.json');
const ADMIN_HTML = fs.readFileSync(path.join(__dirname, 'admin.html'), 'utf8');
const COOKIE_NAME = cfg.cookieName || 'xk_session';

fs.mkdirSync(STATE_DIR, { recursive: true, mode: 0o700 });

/* ------------------------------ state ------------------------------ */
let whitelist = [];
try {
  const raw = JSON.parse(fs.readFileSync(WL_FILE, 'utf8'));
  if (Array.isArray(raw)) whitelist = raw.filter(e => e && typeof e.target === 'string');
} catch (e) { whitelist = []; }
let nextId = whitelist.reduce((m, e) => Math.max(m, Number(e.id) || 0), 0) + 1;

function saveWhitelist() {
  const tmp = WL_FILE + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(whitelist, null, 2), { mode: 0o600 });
  fs.renameSync(tmp, WL_FILE);
}

const blockedLogs = [];
const loginLogs = [];
function addLog(arr, entry, max = 200) {
  arr.unshift(entry);
  if (arr.length > max) arr.length = max;
}

/* --------------------------- IP utilities --------------------------- */
function normalizeIp(raw) {
  let ip = String(raw || '').trim();
  if (!ip) return '';
  if (ip.startsWith('[')) {
    const i = ip.indexOf(']');
    if (i > 0) ip = ip.slice(1, i);
  }
  const pct = ip.indexOf('%');
  if (pct >= 0) ip = ip.slice(0, pct);
  if (/^::ffff:/i.test(ip) && net.isIP(ip.slice(7)) === 4) ip = ip.slice(7);
  return ip;
}

function ipv4ToBig(ip) {
  let v = 0n;
  for (const p of ip.split('.')) v = (v << 8n) | BigInt(Number(p));
  return v;
}

function ipv6ToBig(ip) {
  if (ip.includes('.')) {
    const i = ip.lastIndexOf(':');
    if (i < 0) return null;
    const v4 = ip.slice(i + 1);
    if (net.isIP(v4) !== 4) return null;
    const n = ipv4ToBig(v4);
    ip = ip.slice(0, i + 1) + ((n >> 16n) & 0xffffn).toString(16) + ':' + (n & 0xffffn).toString(16);
  }
  const parts = ip.split('::');
  if (parts.length > 2) return null;
  const head = parts[0] ? parts[0].split(':') : [];
  const tail = parts.length === 2 && parts[1] ? parts[1].split(':') : [];
  const zeros = 8 - head.length - tail.length;
  if (zeros < 0) return null;
  if (parts.length === 1 && zeros !== 0) return null;
  const groups = head.concat(Array(zeros).fill('0'), tail);
  if (groups.length !== 8) return null;
  let v = 0n;
  for (const g of groups) {
    if (!/^[0-9a-fA-F]{1,4}$/.test(g)) return null;
    v = (v << 16n) | BigInt(parseInt(g, 16));
  }
  return v;
}

function parseIp(raw) {
  const ip = normalizeIp(raw);
  const v = net.isIP(ip);
  if (v === 4) return { bits: 32, val: ipv4ToBig(ip), text: ip };
  if (v === 6) {
    const val = ipv6ToBig(ip);
    if (val !== null) return { bits: 128, val, text: ip.toLowerCase() };
  }
  return null;
}

function parseTarget(input) {
  let s = String(input || '').trim();
  if (!s) return null;
  let prefix = null;
  const slash = s.indexOf('/');
  if (slash >= 0) {
    const p = s.slice(slash + 1);
    s = s.slice(0, slash);
    if (!/^\d{1,3}$/.test(p)) return null;
    prefix = Number(p);
  }
  const parsed = parseIp(s);
  if (!parsed) return null;
  if (prefix === null) prefix = parsed.bits;
  if (prefix < 0 || prefix > parsed.bits) return null;
  let mask;
  if (prefix === 0) mask = 0n;
  else mask = ((1n << BigInt(prefix)) - 1n) << BigInt(parsed.bits - prefix);
  return {
    bits: parsed.bits, val: parsed.val, prefix, mask, ip: parsed.text,
    text: prefix === parsed.bits ? parsed.text : parsed.text + '/' + prefix
  };
}

function matches(target, ipParsed) {
  if (!target || !ipParsed || target.bits !== ipParsed.bits) return false;
  return (ipParsed.val & target.mask) === (target.val & target.mask);
}

function isLoopback(ipParsed) {
  if (!ipParsed) return false;
  if (ipParsed.bits === 32) return (ipParsed.val >> 24n) === 127n;
  return ipParsed.val === 1n;
}

function isAllowed(ipText) {
  const parsed = parseIp(ipText);
  if (!parsed) return false;
  if (isLoopback(parsed)) return true;
  for (const e of whitelist) {
    const t = parseTarget(e.target);
    if (t && matches(t, parsed)) return true;
  }
  return false;
}

function clientIp(req) {
  let ip = req.headers['x-real-ip'] || '';
  if (!ip && req.headers['x-forwarded-for']) ip = String(req.headers['x-forwarded-for']).split(',')[0].trim();
  if (!ip) ip = req.socket.remoteAddress || '';
  return normalizeIp(ip);
}

/* --------------------------- admin auth --------------------------- */
function b64url(buf) { return Buffer.from(buf).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); }
function unb64url(s) { return Buffer.from(String(s).replace(/-/g, '+').replace(/_/g, '/'), 'base64'); }
function hmac(data) { return b64url(crypto.createHmac('sha256', cfg.sessionSecret).update(data).digest()); }

function makeToken(user, ip) {
  const now = Math.floor(Date.now() / 1000);
  const payload = b64url(JSON.stringify({ u: user, ip, iat: now, exp: now + Number(cfg.sessionTtlSec || 43200) }));
  return payload + '.' + hmac(payload);
}
function verifyToken(tok) {
  if (!tok || typeof tok !== 'string') return null;
  const i = tok.lastIndexOf('.');
  if (i < 0) return null;
  const payload = tok.slice(0, i), sig = tok.slice(i + 1);
  const expect = hmac(payload);
  if (sig.length !== expect.length) return null;
  if (!crypto.timingSafeEqual(Buffer.from(sig), Buffer.from(expect))) return null;
  try {
    const obj = JSON.parse(unb64url(payload).toString('utf8'));
    if (!obj || typeof obj.exp !== 'number' || obj.exp < Math.floor(Date.now() / 1000)) return null;
    return obj;
  } catch (e) { return null; }
}
function parseCookies(req) {
  const out = {};
  const raw = req.headers.cookie || '';
  for (const part of raw.split(';')) {
    const i = part.indexOf('=');
    if (i > 0) out[part.slice(0, i).trim()] = decodeURIComponent(part.slice(i + 1).trim());
  }
  return out;
}
function getSession(req) {
  const cookies = parseCookies(req);
  return verifyToken(cookies[COOKIE_NAME]);
}
function sessionCookie(token, maxAge) {
  return COOKIE_NAME + '=' + token + '; Path=/; HttpOnly; Secure; SameSite=Lax; Max-Age=' + maxAge;
}

function verifyPassword(pw) {
  try {
    const salt = Buffer.from(cfg.passwordSalt, 'hex');
    const stored = Buffer.from(cfg.passwordHash, 'hex');
    const hash = crypto.scryptSync(String(pw), salt, stored.length);
    return stored.length === hash.length && crypto.timingSafeEqual(stored, hash);
  } catch (e) { return false; }
}

const failBuckets = new Map();
function isLocked(ip) {
  const b = failBuckets.get(ip);
  return !!(b && b.until > Date.now());
}
function recordFail(ip) {
  const now = Date.now();
  if (failBuckets.size > 500) {
    for (const [k, v] of failBuckets) if (!v || v.until <= now) failBuckets.delete(k);
  }
  const b = failBuckets.get(ip) || { count: 0, until: 0 };
  if (b.until && b.until <= now) { b.count = 0; b.until = 0; }
  b.count += 1;
  if (b.count >= 5) { b.count = 0; b.until = now + 10 * 60 * 1000; }
  failBuckets.set(ip, b);
}

/* ----------------------------- helpers ----------------------------- */
function json(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(body)
  });
  res.end(body);
}
function escHtml(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}
function readBody(req, limit = 32768) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', c => {
      size += c.length;
      if (size > limit) { reject(new Error('body_too_large')); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}
function parseJsonBody(raw) {
  try { return JSON.parse(raw || '{}'); } catch (e) { return null; }
}
function safeEqual(a, b) { return a === b; }

/* --------------------------- app gating --------------------------- */
function sendBlocked(req, res, ip, route) {
  const url = String(req.url || '/');
  const accept = String(req.headers.accept || '');
  const wantsJson = route.json || /^\/v1(\/|$)/.test(url) || accept.includes('application/json');
  if (wantsJson) {
    const body = JSON.stringify({
      error: 'ip_not_whitelisted',
      message: '当前 IP 不在白名单中，无法访问该接口',
      ip
    });
    res.writeHead(403, {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
      'X-Client-IP': ip,
      'Content-Length': Buffer.byteLength(body)
    });
    res.end(body);
    return;
  }
  const html = '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">' +
    '<title>访问受限</title><style>body{margin:0;font-family:system-ui,-apple-system,"Segoe UI",sans-serif;background:#0f1419;color:#e6edf3;display:flex;align-items:center;justify-content:center;min-height:100vh}' +
    '.box{max-width:520px;margin:24px;padding:32px;background:#161d26;border:1px solid #2a3441;border-radius:16px}' +
    'h1{font-size:20px;margin:0 0 12px}p{color:#9fb0c3;line-height:1.7;margin:8px 0}code{display:inline-block;padding:4px 10px;background:#0b1016;border:1px solid #2a3441;border-radius:8px;color:#7cc4ff;font-size:16px}' +
    'a{color:#7cc4ff}a.btn{display:inline-block;margin-top:16px;padding:10px 16px;background:#2563eb;color:#fff;border-radius:10px;text-decoration:none}</style></head><body><div class="box">' +
    '<h1>当前 IP 不在白名单</h1>' +
    '<p>后端识别到的访问 IP：</p><p><code>' + escHtml(ip || '未知') + '</code></p>' +
    '<p>该服务只允许白名单中的 IP 访问。请登录管理后台，把上面的 IP 加入白名单后重试。</p>' +
    '<a class="btn" href="' + escHtml(cfg.adminUrl || '#') + '">前往管理后台</a></div></body></html>';
  res.writeHead(403, {
    'Content-Type': 'text/html; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Client-IP': ip,
    'Content-Length': Buffer.byteLength(html)
  });
  res.end(html);
}

function guacSsoPage() {
  const html = '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>正在进入远程桌面…</title>' +
    '<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#0f1419;color:#e6edf3;font-family:system-ui,-apple-system,"Segoe UI",sans-serif}' +
    '.box{padding:28px 34px;border:1px solid #2a3441;border-radius:14px;background:#161d26;color:#9fb0c3;font-size:14px}</style></head>' +
    '<body><div class="box" id="msg">正在进入远程桌面…</div>' +
    '<script>(async function(){try{' +
    'var r=await fetch(\'/guacamole/__sso/token\',{cache:\'no-store\'});' +
    'var d=await r.json();' +
    'if(!r.ok||!d.authToken)throw new Error((d&&(d.message||d.error))||(\'HTTP \'+r.status));' +
    'localStorage.setItem(\'GUAC_AUTH\',JSON.stringify(d));' +
    'location.replace(\'/guacamole/index.html\');' +
    '}catch(e){var m=document.getElementById(\'msg\');m.style.color=\'#f87171\';m.innerHTML=\'自动登录失败：\'+String(e&&e.message||e)+\'。<br><br><a style="color:#7cc4ff" href="/guacamole/">点此进入手动登录页</a>\';}})();</script></body></html>';
  return html;
}

function fetchGuacToken() {
  return new Promise((resolve, reject) => {
    const sso = cfg.guacSso || {};
    if (!sso.username || !sso.password) return reject(new Error('guac_sso_not_configured'));
    const body = 'username=' + encodeURIComponent(sso.username) + '&password=' + encodeURIComponent(sso.password);
    const req2 = http.request({
      host: '127.0.0.1', port: 8080, method: 'POST', path: '/guacamole/api/tokens',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'Content-Length': Buffer.byteLength(body) }
    }, (r) => {
      let data = '';
      r.on('data', c => data += c);
      r.on('end', () => {
        try {
          const j = JSON.parse(data);
          if (r.statusCode === 200 && j.authToken) resolve(j);
          else reject(new Error((j && j.message) || ('HTTP ' + r.statusCode)));
        } catch (e) { reject(e); }
      });
    });
    req2.on('error', reject);
    req2.end(body);
  });
}

function proxyHttp(req, res, host, port, client) {
  const headers = Object.assign({}, req.headers);
  headers['x-forwarded-for'] = client;
  headers['x-real-ip'] = client;
  if (!headers['x-forwarded-proto']) headers['x-forwarded-proto'] = 'https';
  const up = http.request({ host, port, method: req.method, path: req.url, headers }, (ur) => {
    res.writeHead(ur.statusCode || 502, ur.headers);
    ur.pipe(res);
  });
  up.on('error', (e) => {
    if (!res.headersSent) {
      res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({ error: 'upstream_unreachable', detail: e.message }));
    } else {
      res.destroy();
    }
  });
  res.on('close', () => { if (!res.writableEnded) up.destroy(); });
  req.pipe(up);
}

function createAppServer(route) {
  const host = route.upstream.split(':')[0];
  const port = Number(route.upstream.split(':')[1]);
  const srv = http.createServer((req, res) => {
    const ip = clientIp(req);
    if (!isAllowed(ip)) {
      addLog(blockedLogs, {
        t: Date.now(), ip, route: route.name, method: req.method,
        path: String(req.url || '').slice(0, 160),
        ua: String(req.headers['user-agent'] || '').slice(0, 100)
      });
      sendBlocked(req, res, ip, route);
      return;
    }
    if (route.guacSso) {
      const pathPart = String(req.url || '').split('?')[0];
      if (req.method === 'GET' && (pathPart === '/guacamole/' || pathPart === '/guacamole')) {
        const page = guacSsoPage();
        res.writeHead(200, {
          'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store',
          'X-Frame-Options': 'DENY', 'Content-Length': Buffer.byteLength(page)
        });
        res.end(page);
        return;
      }
      if (req.method === 'GET' && pathPart === '/guacamole/__sso/token') {
        fetchGuacToken().then(d => json(res, 200, d)).catch(e => json(res, 502, { error: 'guac_sso_failed', message: e.message }));
        return;
      }
    }
    proxyHttp(req, res, host, port, ip);
  });
  srv.on('upgrade', (req, socket, head) => {
    const ip = clientIp(req);
    if (!isAllowed(ip)) {
      addLog(blockedLogs, {
        t: Date.now(), ip, route: route.name, method: req.method,
        path: String(req.url || '').slice(0, 160), ua: String(req.headers['user-agent'] || '').slice(0, 100)
      });
      socket.write('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    socket.setTimeout(0);
    const up = net.connect(port, host, () => {
      up.setTimeout(0);
      const headers = Object.assign({}, req.headers);
      headers['x-forwarded-for'] = ip;
      headers['x-real-ip'] = ip;
      if (!headers['x-forwarded-proto']) headers['x-forwarded-proto'] = 'https';
      let raw = req.method + ' ' + req.url + ' HTTP/' + req.httpVersion + '\r\n';
      for (const k of Object.keys(headers)) {
        const v = headers[k];
        if (v === undefined) continue;
        if (Array.isArray(v)) for (const x of v) raw += k + ': ' + x + '\r\n';
        else raw += k + ': ' + v + '\r\n';
      }
      raw += '\r\n';
      up.write(raw);
      if (head && head.length) up.write(head);
      up.pipe(socket);
      socket.pipe(up);
    });
    up.on('error', () => socket.destroy());
    socket.on('error', () => up.destroy());
  });
  srv.requestTimeout = 0;
  srv.headersTimeout = 65000;
  srv.keepAliveTimeout = 65000;
  srv.listen(Number(route.port), LISTEN_HOST, () => console.log('[app]', route.name, LISTEN_HOST + ':' + route.port, '->', route.upstream));
  return srv;
}

/* --------------------------- admin server --------------------------- */
function requireAdmin(req, res, ip) {
  const s = getSession(req);
  if (!s) { json(res, 401, { error: 'unauthorized', message: '请先登录' }); return null; }
  if (String(s.ip) !== String(ip)) { json(res, 401, { error: 'ip_changed', message: '登录 IP 已变化，请重新登录' }); return null; }
  return s;
}
function requireHeader(req, res) {
  if (String(req.headers['x-requested-with'] || '') !== 'xk-auth') {
    json(res, 403, { error: 'bad_request', message: '缺少 X-Requested-With 头' });
    return false;
  }
  return true;
}

const adminSrv = http.createServer(async (req, res) => {
  const ip = clientIp(req);
  try {
    const pathname = new URL(req.url, 'http://localhost').pathname;

    if (pathname === '/health' && req.method === 'GET') {
      return json(res, 200, { ok: true, service: 'xk-gateway' });
    }

    if (pathname === '/api/login' && req.method === 'POST') {
      if (!requireHeader(req, res)) return;
      if (isLocked(ip)) return json(res, 429, { ok: false, error: 'too_many_attempts', message: '尝试次数过多，请 10 分钟后再试' });
      const raw = await readBody(req);
      const body = parseJsonBody(raw);
      if (!body) return json(res, 400, { ok: false, error: 'bad_json' });
      const user = String(body.username || '');
      const pw = String(body.password || '');
      const ok = safeEqual(user, String(cfg.adminUser)) && verifyPassword(pw);
      const ua = String(req.headers['user-agent'] || '').slice(0, 120);
      if (ok) {
        failBuckets.delete(ip);
        const token = makeToken(cfg.adminUser, ip);
        res.setHeader('Set-Cookie', sessionCookie(token, Number(cfg.sessionTtlSec || 43200)));
        addLog(loginLogs, { t: Date.now(), ip, ok: true, ua });
        return json(res, 200, { ok: true, user: cfg.adminUser, ip });
      }
      recordFail(ip);
      addLog(loginLogs, { t: Date.now(), ip, ok: false, ua });
      return json(res, 401, { ok: false, error: 'invalid_credentials', message: '账号或密码错误' });
    }

    if (pathname === '/api/logout' && req.method === 'POST') {
      if (!requireHeader(req, res)) return;
      res.setHeader('Set-Cookie', COOKIE_NAME + '=; Path=/; HttpOnly; Secure; SameSite=Lax; Max-Age=0');
      return json(res, 200, { ok: true });
    }

    if (pathname === '/api/state' && req.method === 'GET') {
      const s = requireAdmin(req, res, ip);
      if (!s) return;
      return json(res, 200, {
        ok: true, user: s.u, sessionIp: s.ip, currentIp: ip,
        loggedInAt: s.iat, expiresAt: s.exp,
        whitelist, blockedLogs, loginLogs,
        apps: cfg.apps || [], tcpRoutes: cfg.tcpRoutes || [], adminUrl: cfg.adminUrl || ''
      });
    }

    if (pathname === '/api/whitelist' && req.method === 'POST') {
      const s = requireAdmin(req, res, ip);
      if (!s) return;
      if (!requireHeader(req, res)) return;
      const body = parseJsonBody(await readBody(req));
      if (!body) return json(res, 400, { ok: false, error: 'bad_json' });
      const target = parseTarget(body.ip);
      if (!target) return json(res, 400, { ok: false, error: 'invalid_ip', message: '请输入正确的 IP 或 CIDR，例如 1.2.3.4 或 1.2.3.0/24' });
      if (whitelist.some(e => e.target === target.text)) return json(res, 409, { ok: false, error: 'duplicate', message: '该条目已存在' });
      const entry = {
        id: nextId++,
        target: target.text,
        note: String(body.note || '').slice(0, 60),
        createdAt: new Date().toISOString(),
        createdBy: s.u,
        createdIp: ip
      };
      whitelist.push(entry);
      saveWhitelist();
      return json(res, 200, { ok: true, entry, whitelist });
    }

    if (pathname.startsWith('/api/whitelist/') && req.method === 'DELETE') {
      const s = requireAdmin(req, res, ip);
      if (!s) return;
      if (!requireHeader(req, res)) return;
      const id = Number(pathname.slice('/api/whitelist/'.length));
      const idx = whitelist.findIndex(e => Number(e.id) === id);
      if (idx < 0) return json(res, 404, { ok: false, error: 'not_found' });
      const removed = whitelist.splice(idx, 1)[0];
      saveWhitelist();
      return json(res, 200, { ok: true, removed, whitelist });
    }

    if (pathname === '/favicon.ico') { res.writeHead(204); res.end(); return; }

    if (req.method === 'GET') {
      res.writeHead(200, {
        'Content-Type': 'text/html; charset=utf-8',
        'Cache-Control': 'no-store',
        'X-Frame-Options': 'DENY',
        'X-Content-Type-Options': 'nosniff',
        'Referrer-Policy': 'no-referrer',
        'Content-Security-Policy': "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; frame-ancestors 'none'"
      });
      res.end(ADMIN_HTML);
      return;
    }

    json(res, 404, { error: 'not_found' });
  } catch (e) {
    console.error('[admin] error', e && e.message);
    if (!res.headersSent) json(res, 500, { error: 'internal_error' });
    else res.destroy();
  }
});
adminSrv.requestTimeout = 30000;
adminSrv.listen(Number(cfg.adminPort), LISTEN_HOST, () => console.log('[admin] panel on', LISTEN_HOST + ':' + cfg.adminPort, 'url', cfg.adminUrl || ''));

/* --------------------------- tcp gating --------------------------- */
for (const t of (cfg.tcpRoutes || [])) {
  const parts = String(t.upstream || '').split(':');
  const upHost = parts[0];
  const upPort = Number(parts[1]);
  const gate = net.createServer((socket) => {
    const ip = normalizeIp(socket.remoteAddress || '');
    if (!isAllowed(ip)) {
      addLog(blockedLogs, { t: Date.now(), ip, route: t.name || 'TCP', method: 'TCP', path: '', ua: '' });
      socket.destroy();
      return;
    }
    socket.setNoDelay(true);
    socket.setTimeout(0);
    const target = net.connect(upPort, upHost, () => {
      target.setNoDelay(true);
      target.setTimeout(0);
      socket.pipe(target);
      target.pipe(socket);
    });
    target.on('error', () => socket.destroy());
    socket.on('error', () => target.destroy());
    socket.on('close', () => target.destroy());
    target.on('close', () => socket.destroy());
  });
  gate.on('error', (e) => console.error('[tcp]', t.name, e.message));
  gate.listen(Number(t.port), cfg.tcpListenHost || '0.0.0.0', () => console.log('[tcp]', t.name, (cfg.tcpListenHost || '0.0.0.0') + ':' + t.port, '->', t.upstream));
}

/* ----------------------------- startup ----------------------------- */
for (const r of (cfg.routes || [])) createAppServer(r);
console.log('[xk-gateway] started, whitelist entries:', whitelist.length);