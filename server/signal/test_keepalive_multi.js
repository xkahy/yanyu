'use strict';
/**
 * 本地 mock 测试（不需要真实 guacd / yanyud / systemd）：
 *   node test_keepalive_multi.js        （需要可 require 的 ws 模块，例如设置 NODE_PATH）
 *
 * 覆盖：
 *   - hello / close / 替换旧连接 → 推送到 mock yanyud 的在线状态（X-Yanyu-Internal 令牌、旧连接 close 不误标离线）
 *   - 多 owner 保活：独立进程、独立 rdpPort（经 env XK_GUAC_RDP_PORT 传给 guac_keeper，由 mock guacd 收到的 connect 参数验证）
 *   - start/status/stop 的 owner 隔离；无 owner 的旧单对象兼容（单会话返回对象，多会话 409）
 *   - 默认 rdpPort=13489 兼容；同一 owner 重复 start 只保留一个会话
 *   - GET /signal/internal/keepalive 内部列表接口（回环 + 内部 token 校验）
 */
const http = require('http');
const net = require('net');
const fs = require('fs');
const os = require('os');
const path = require('path');

let warned = false;
try { require.resolve('ws'); } catch (e) {
  console.error('需要 ws 模块：请设置 NODE_PATH 指向含 ws 的 node_modules（VPS 上 /opt/xk-signal/node_modules 已有）');
  process.exit(2);
}

const WS = require('ws');
const TEST_TOKEN = 'node-test-internal-token';

let passed = 0;
let failed = 0;
function check(name, cond, detail) {
  if (cond) { passed++; console.log('PASS  ' + name); }
  else { failed++; console.log('FAIL  ' + name + (detail !== undefined ? '  ' + JSON.stringify(detail) : '')); }
}
function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }
async function waitFor(fn, timeoutMs, stepMs) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    const v = await fn();
    if (v) return v;
    await sleep(stepMs || 50);
  }
  return null;
}

function jsonRequest(port, method, urlPath, bodyObj, headers) {
  return new Promise((resolve, reject) => {
    const payload = bodyObj === undefined ? null : Buffer.from(JSON.stringify(bodyObj));
    const h = Object.assign({}, headers || {});
    if (payload) { h['Content-Type'] = 'application/json'; h['Content-Length'] = payload.length; }
    const req = http.request({ host: '127.0.0.1', port, path: urlPath, method, headers: h, timeout: 5000 }, (res) => {
      let raw = '';
      res.on('data', (c) => { raw += c; });
      res.on('end', () => {
        let json = null;
        try { json = raw ? JSON.parse(raw) : null; } catch (e) {}
        resolve({ status: res.statusCode, json, raw });
      });
    });
    req.on('timeout', () => req.destroy(new Error('timeout')));
    req.on('error', reject);
    if (payload) req.write(payload);
    req.end();
  });
}

const INSTR = (parts) => parts.map((v) => String(v).length + '.' + String(v)).join(',') + ';';

async function main() {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'xk-signal-test-'));

  /* ---------- mock yanyud: 接收设备在线状态推送（可按 deviceId 注入 500 / 挂起超时） ---------- */
  const presenceEvents = [];
  const presenceCtl = { failCount: 0, failed: 0, hangCount: 0, hung: 0 };
  const mockYanyud = http.createServer((req, res) => {
    let raw = '';
    req.on('data', (c) => { raw += c; });
    req.on('end', () => {
      if (req.method === 'POST' && req.url === '/api/internal/signal/device') {
        let body = null;
        try { body = JSON.parse(raw); } catch (e) {}
        if (body && body.deviceId === '777777' && presenceCtl.failed < presenceCtl.failCount) {
          presenceCtl.failed++;
          res.writeHead(500, { 'Content-Type': 'application/json' });
          res.end('{"ok":false,"error":"injected"}');
          return;
        }
        if (body && body.deviceId === '888888' && presenceCtl.hung < presenceCtl.hangCount) {
          presenceCtl.hung++;
          return; // 故意不响应：让 xk-signal 侧 2s 超时
        }
        presenceEvents.push({ header: req.headers['x-yanyu-internal'] || '', body });
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end('{"ok":true,"updated":true}');
      } else {
        res.writeHead(404); res.end('not found');
      }
    });
  });
  await new Promise((r) => mockYanyud.listen(0, '127.0.0.1', r));
  const yanyudPort = mockYanyud.address().port;

  /* ---------- mock guacd: 接受 guac_keeper 的连接，记录 connect 参数并回 ready；ready 后下发模拟画面 ---------- */
  const connectStreams = [];
  const guacdSockets = [];
  const guacdInbox = []; // ready 之后 guacd 收到的一切文本（查看者输入转发用）
  const S_SIZE = INSTR(['size', '0', '800', '600']);
  const S_IMG = INSTR(['img', '1', '0', '0', 'image/png', '0', '0']);
  const S_BLOB = INSTR(['blob', '1', 'AAA']);
  const S_END = INSTR(['end', '1']);
  const S_SYNC1 = INSTR(['sync', '1']);
  const S_AUDIO = INSTR(['audio', '2', 'audio/L16']);
  const S_ABLOB = INSTR(['blob', '2', 'AUDIO']);
  const S_AEND = INSTR(['end', '2']);
  const guacdInitial = [S_SIZE, S_IMG, S_BLOB, S_END, S_AUDIO, S_ABLOB, S_AEND, S_SYNC1];
  function guacdBroadcast(raw) { for (const s of guacdSockets) { try { s.write(raw); } catch (e) {} } }
  const guacd = net.createServer((sock) => {
    let buf = '';
    let sentArgs = false;
    let sentReady = false;
    sock.on('data', (chunk) => {
      const text = chunk.toString('utf8');
      if (sentReady) guacdInbox.push(text);
      buf += text;
      if (!sentArgs && buf.includes('select')) {
        sentArgs = true;
        const names = ['hostname', 'port', 'username', 'password', 'width', 'height', 'security', 'ignore-cert', 'resize-method', 'enable-drive', 'domain'];
        sock.write(INSTR(['args', 'VERSION_1_1'].concat(names)));
      }
      if (sentArgs && !sentReady && buf.includes('connect')) {
        sentReady = true;
        connectStreams.push(buf);
        guacdSockets.push(sock);
        sock.write(INSTR(['ready']));
        sock.write(guacdInitial.join(''));
      }
    });
    sock.on('close', () => { const i = guacdSockets.indexOf(sock); if (i >= 0) guacdSockets.splice(i, 1); });
    sock.on('error', () => {});
  });
  await new Promise((r) => guacd.listen(0, '127.0.0.1', r));
  const guacdPort = guacd.address().port;

  /* ---------- 环境变量必须在 require('./server.js') 之前设置 ---------- */
  process.env.XK_SIGNAL_PORT = '0';
  process.env.XK_SIGNAL_HOST = '127.0.0.1';
  process.env.XK_SIGNAL_STATE = stateDir;
  process.env.YANYU_INTERNAL_URL = 'http://127.0.0.1:' + yanyudPort + '/api/internal/signal/device';
  process.env.YANYU_INTERNAL_TOKEN = TEST_TOKEN;
  process.env.XK_KEEPALIVE_MODE = 'guacd';
  process.env.XK_GUACD_HOST = '127.0.0.1';
  process.env.XK_GUACD_PORT = String(guacdPort);
  process.env.XK_VIEWER_REPLAY_MAX = '4096'; // 小上限，便于测试回放缓存裁剪

  const sig = require('./server.js');
  sig.start();
  const listening = await waitFor(() => (sig.server.listening ? true : null), 3000);
  if (!listening) throw new Error('signal server did not start');
  const port = sig.server.address().port;

  const clients = [];
  function connectDevice(id, name) {
    return new Promise((resolve, reject) => {
      const ws = new WS('ws://127.0.0.1:' + port + '/signal/ws');
      clients.push(ws);
      let welcomed = false;
      const timer = setTimeout(() => reject(new Error('welcome timeout for ' + id)), 3000);
      ws.on('open', () => {
        ws.send(JSON.stringify({ type: 'hello', id, secret: 'a'.repeat(32), name: name || ('dev-' + id) }));
      });
      ws.on('message', (buf) => {
        let m; try { m = JSON.parse(buf.toString('utf8')); } catch (e) { return; }
        if (m.type === 'welcome' && !welcomed) {
          welcomed = true;
          clearTimeout(timer);
          resolve(ws);
        }
      });
      ws.on('error', (e) => { if (!welcomed) { clearTimeout(timer); reject(e); } });
    });
  }
  const presenceFor = (id) => presenceEvents.filter((e) => e.body && e.body.deviceId === id);

  try {
    /* ---------- 1. hello → 设备上线推送 ---------- */
    const wsA = await connectDevice('123456', 'A');
    const wsB = await connectDevice('654321', 'B');
    check('hello 后推送 online=true（A）', await waitFor(() => presenceFor('123456').some((e) => e.body.online === true), 2000));
    check('hello 后推送 online=true（B）', await waitFor(() => presenceFor('654321').some((e) => e.body.online === true), 2000));
    check('推送带 X-Yanyu-Internal 令牌与 at 时间戳',
      presenceEvents.every((e) => e.header === TEST_TOKEN && typeof e.body.at === 'number' && e.body.at > 0),
      presenceEvents.map((e) => ({ h: e.header, b: e.body })));

    /* ---------- 1b. 推送失败 / 超时：退避重试，且不影响 ws 连接 ---------- */
    presenceCtl.failCount = 2; presenceCtl.failed = 0;
    const tFail = Date.now();
    const wsRetry = await connectDevice('777777', 'retry-dev');
    check('yanyud 返回 500 时 hello 仍立即得到 welcome（<1s，不受推送失败影响）', Date.now() - tFail < 1000, Date.now() - tFail);
    check('推送失败后按当前最新状态退避重试，最终送达 online=true（共 3 次尝试：失败2次+成功1次）',
      await waitFor(() => presenceFor('777777').some((e) => e.body.online === true), 6000, 100) && presenceCtl.failed === 2, { failed: presenceCtl.failed });
    const pongOk = await new Promise((resolve) => {
      const onMsg = (buf) => {
        try { const m = JSON.parse(buf.toString('utf8')); if (m.type === 'pong') { wsRetry.off('message', onMsg); resolve(true); } } catch (e) {}
      };
      wsRetry.on('message', onMsg);
      wsRetry.send(JSON.stringify({ type: 'ping' }));
      setTimeout(() => { wsRetry.off('message', onMsg); resolve(false); }, 2000);
    });
    check('重试期间 ws 连接仍可正常收发（ping→pong）', pongOk);
    presenceCtl.failCount = 0;

    presenceCtl.hangCount = 1; presenceCtl.hung = 0;
    const tHang = Date.now();
    const wsHang = await connectDevice('888888', 'hang-dev');
    check('yanyud 不响应（2s 超时）时 hello 仍立即得到 welcome（<1s）', Date.now() - tHang < 1000, Date.now() - tHang);
    check('推送超时后重试送达 online=true（超时只写 diag 日志，不抛错）',
      await waitFor(() => presenceFor('888888').some((e) => e.body.online === true), 7000, 100) && presenceCtl.hung === 1, { hung: presenceCtl.hung });
    presenceCtl.hangCount = 0;
    wsRetry.close();
    wsHang.close();

    /* ---------- 2. 多 owner start ---------- */
    let r = await jsonRequest(port, 'POST', '/signal/keepalive/start', { user: 'u1', password: 'p1', owner: '123456', rdpPort: 15001, width: 1600, height: 900 });
    check('owner A start → 200, state=starting, rdpPort=15001', r.status === 200 && r.json && r.json.ok === true && r.json.state === 'starting' && r.json.rdpPort === 15001, r.json);
    r = await jsonRequest(port, 'POST', '/signal/keepalive/start', { user: 'u2', password: 'p2', owner: '654321', rdpPort: 15002 });
    check('owner B start → 200, rdpPort=15002', r.status === 200 && r.json && r.json.ok === true && r.json.rdpPort === 15002, r.json);

    r = await jsonRequest(port, 'POST', '/signal/keepalive/start', { user: 'u1', password: 'p1', owner: '123456', rdpPort: 70000 });
    check('非法 rdpPort → 400 bad_rdp_port', r.status === 400 && r.json && r.json.error === 'bad_rdp_port', r.json);
    r = await jsonRequest(port, 'POST', '/signal/keepalive/start', { user: 'u1', password: 'p1', owner: '000000', rdpPort: 15001 });
    check('未连接信令的 owner → 403 controller_offline', r.status === 403 && r.json && r.json.error === 'controller_offline', r.json);
    r = await jsonRequest(port, 'POST', '/signal/keepalive/start', { user: 'u1', owner: '123456' });
    check('缺少 password → 400 bad_credentials', r.status === 400 && r.json && r.json.error === 'bad_credentials', r.json);

    /* ---------- 3. status：按 owner / 无 owner 旧形态 ---------- */
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=123456');
    check('status?owner=123456 → 200，rdpPort=15001', r.status === 200 && r.json && r.json.owner === '123456' && r.json.rdpPort === 15001, r.json);
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=000000');
    check('未知 owner status → 200 state=stopped/未开启', r.status === 200 && r.json && r.json.state === 'stopped', r.json);
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status');
    check('无 owner 且多会话 → 409 multiple_owners（含 owners 列表）', r.status === 409 && r.json && r.json.error === 'multiple_owners' && Array.isArray(r.json.owners) && r.json.owners.length === 2, r.json);

    /* ---------- 4. 每个 owner 独立 keeper 进程 + rdpPort 通过 env 传给 guac_keeper ---------- */
    const gotPorts = await waitFor(() => {
      const has = (p) => connectStreams.some((s) => s.includes('7.connect') && s.includes('.' + p + ','));
      return has(15001) && has(15002) ? true : null;
    }, 4000);
    check('两个 owner 各自启动 keeper，mock guacd 收到 connect 参数含 15001 / 15002（XK_GUAC_RDP_PORT 生效）', !!gotPorts, connectStreams.map((s) => s.slice(-200)));
    const hasUser = connectStreams.some((s) => s.includes('2.u1,')) && connectStreams.some((s) => s.includes('2.u2,'));
    check('每个 keeper 拿到各自的用户名（u1 / u2）', hasUser);

    const runningA = await waitFor(async () => {
      const x = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=123456');
      return x.json && x.json.state === 'running' ? x.json : null;
    }, 8000, 200);
    const runningB = await waitFor(async () => {
      const x = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=654321');
      return x.json && x.json.state === 'running' ? x.json : null;
    }, 8000, 200);
    check('5s 后两个会话都进入 running', !!runningA && !!runningB, { runningA, runningB });

    /* ---------- 4b. 画面查看桥（keeper ws viewer）：初始回放 / 输入转发 / 多查看者 / 断开不影响保活 / 回放上限 ---------- */
    const inboxText = () => guacdInbox.join('');
    const viewReq = (owner, tok) => jsonRequest(port, 'GET', '/signal/internal/keepalive/view?owner=' + encodeURIComponent(owner), undefined, tok === undefined ? {} : { 'X-Yanyu-Internal': tok });
    let vr = await viewReq('123456');
    check('内部 view 接口：无 token → 401', vr.status === 401, vr.status);
    vr = await viewReq('123456', TEST_TOKEN);
    check('内部 view 接口：owner=123456 → 200，state=running mode=guacd rdpPort=15001', vr.status === 200 && vr.json && vr.json.state === 'running' && vr.json.mode === 'guacd' && vr.json.rdpPort === 15001, vr.json);
    const wsPortA = await waitFor(async () => {
      const x = await viewReq('123456', TEST_TOKEN);
      return x.status === 200 && x.json && Number.isInteger(x.json.wsPort) && x.json.wsPort > 0 ? x.json.wsPort : null;
    }, 5000, 100);
    check('keeper 上报 viewer 端口（viewerPort 文件 → xk-signal 记录 → view 接口返回）', Number.isInteger(wsPortA) && wsPortA > 1024, wsPortA);
    vr = await viewReq('000000', TEST_TOKEN);
    check('内部 view 接口：不存在的 owner → 404', vr.status === 404, vr.status);
    const snap1 = await jsonRequest(port, 'GET', '/signal/internal/keepalive', undefined, { 'X-Yanyu-Internal': TEST_TOKEN });
    const sA = snap1.json && Array.isArray(snap1.json.items) ? snap1.json.items.find((x) => x.owner === '123456') : null;
    check('内部列表快照包含 viewerPort', snap1.status === 200 && sA && sA.viewerPort === wsPortA, sA);

    function openViewer(portNum) {
      return new Promise((resolve, reject) => {
        const ws = new WS('ws://127.0.0.1:' + portNum + '/', 'guacamole');
        const msgs = [];
        ws.on('message', (b) => msgs.push(b.toString('utf8')));
        const timer = setTimeout(() => reject(new Error('viewer connect timeout')), 3000);
        ws.on('open', () => { clearTimeout(timer); resolve({ ws, msgs }); });
        ws.on('error', (e) => { clearTimeout(timer); reject(e); });
      });
    }

    // 初始回放
    const v1 = await openViewer(wsPortA);
    check('viewer WebSocket 子协议协商为 guacamole', v1.ws.protocol === 'guacamole', v1.ws.protocol);
    const v1Replay = await waitFor(() => {
      const j = v1.msgs.join('');
      return j.includes(S_SIZE) && j.includes(S_SYNC1) ? j : null;
    }, 3000, 50);
    check('新查看者立即收到初始回放，size→img→blob→end→sync 顺序完整', !!v1Replay &&
      v1Replay.indexOf(S_IMG) > v1Replay.indexOf(S_SIZE) && v1Replay.indexOf(S_BLOB) > v1Replay.indexOf(S_IMG) &&
      v1Replay.indexOf(S_END) > v1Replay.indexOf(S_BLOB) && v1Replay.indexOf(S_SYNC1) > v1Replay.indexOf(S_END), v1Replay);
    check('回放不下发 audio 流（audio 及其 blob/end 均被丢弃）',
      !v1.msgs.join('').includes('audio/L16') && !v1.msgs.join('').includes(S_AUDIO) && !v1.msgs.join('').includes(S_ABLOB), v1.msgs.join(''));

    // 查看者 → guacd 输入转发
    const VIEW_KEY = INSTR(['key', '65', '1']);
    const VIEW_SIZE = INSTR(['size', '800', '600']);
    v1.ws.send(VIEW_KEY);
    check('查看者输入 key 转发到 guacd', await waitFor(() => inboxText().includes(VIEW_KEY), 2000));
    v1.ws.send(VIEW_SIZE);
    check('查看者输入 size 转发到 guacd', await waitFor(() => inboxText().includes(VIEW_SIZE), 2000));
    v1.ws.send('11.disconnect;');
    await sleep(250);
    check('查看者的 disconnect 被过滤，不会结束保活会话', !inboxText().includes('11.disconnect;'));
    const PING = INSTR(['', 'ping', '1700000000000']);
    v1.ws.send(PING);
    check('tunnel 内部 ping 原样回显给该查看者、不转发 guacd',
      await waitFor(() => v1.msgs.some((m) => m === PING), 2000) && !inboxText().includes('ping'));

    // 实时广播 + 第二个查看者
    const S_IMG3 = INSTR(['img', '3', '0', '0', 'image/png', '0', '0']);
    const S_SYNC2 = INSTR(['sync', '2']);
    guacdBroadcast(S_IMG3 + INSTR(['blob', '3', 'BBB']) + INSTR(['end', '3']) + S_SYNC2);
    check('实时画面广播给已连接的查看者（sync,2）', await waitFor(() => v1.msgs.some((m) => m === S_SYNC2), 2000), v1.msgs.slice(-3));
    const v2 = await openViewer(wsPortA);
    const v2Replay = await waitFor(() => {
      const j = v2.msgs.join('');
      return j.includes(S_SYNC2) ? j : null;
    }, 3000, 50);
    check('第二个查看者接入：回放包含接入前的实时画面（img3→sync,2），顺序正确',
      !!v2Replay && v2Replay.indexOf(S_IMG3) >= 0 && v2Replay.indexOf(S_IMG3) < v2Replay.indexOf(S_SYNC2) && v2Replay.indexOf(S_SIZE) >= 0, v2Replay);
    const S_SYNC3 = INSTR(['sync', '3']);
    guacdBroadcast(S_SYNC3);
    check('多查看者：两个查看者都收到实时 sync,3',
      await waitFor(() => v1.msgs.some((m) => m === S_SYNC3) && v2.msgs.some((m) => m === S_SYNC3), 2000));
    v1.ws.close();
    await sleep(300);
    const stStill = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=123456');
    check('查看者断开不影响保活（status?owner=123456 仍为 running）', stStill.status === 200 && stStill.json && stStill.json.state === 'running', stStill.json);
    const S_SYNC4 = INSTR(['sync', '4']);
    guacdBroadcast(S_SYNC4);
    check('查看者1断开后查看者2仍能收到实时画面', await waitFor(() => v2.msgs.some((m) => m === S_SYNC4), 2000));

    // 回放缓存上限（4096B）：裁剪后新查看者从最近内容开始，且补发最近一次 size
    for (let i = 0; i < 500; i++) guacdBroadcast(INSTR(['sync', String(1000 + i)]));
    await sleep(300);
    const v3 = await openViewer(wsPortA);
    const S_LAST = INSTR(['sync', '1499']);
    await waitFor(() => v3.msgs.some((m) => m === S_LAST), 3000, 50);
    const v3j = v3.msgs.join('');
    const v3bytes = Buffer.byteLength(v3j, 'utf8');
    check('回放缓存超限后裁剪：新查看者回放 ≤ 上限+少量补发，仍含最新 sync,1499，丢弃最早的 img',
      v3bytes <= 4096 + 64 && v3j.includes(S_LAST) && !v3j.includes(S_IMG), { v3bytes });
    check('裁剪后先补发最近一次 size 指令（避免新查看者没有画布尺寸）', v3j.indexOf(S_SIZE) === 0, v3j.slice(0, 80));
    v3.ws.close();
    v2.ws.close();
    await sleep(200);

    /* ---------- 5. 内部列表接口（回环 + token） ---------- */
    r = await jsonRequest(port, 'GET', '/signal/internal/keepalive');
    check('内部列表：无 token → 401', r.status === 401, r.status);
    r = await jsonRequest(port, 'GET', '/signal/internal/keepalive', undefined, { 'X-Yanyu-Internal': 'wrong' });
    check('内部列表：错 token → 401', r.status === 401, r.status);
    r = await jsonRequest(port, 'GET', '/signal/internal/keepalive', undefined, { 'X-Yanyu-Internal': TEST_TOKEN });
    const items = r.json && r.json.items;
    const aItem = Array.isArray(items) && items.find((x) => x.owner === '123456');
    const bItem = Array.isArray(items) && items.find((x) => x.owner === '654321');
    check('内部列表：正确 token → 200，2 个会话', r.status === 200 && Array.isArray(items) && items.length === 2, r.json);
    check('内部列表：owner A 字段齐全（state/pid/mode/rdpPort/width/height/startedAt/message）',
      aItem && aItem.state === 'running' && Number.isInteger(aItem.pid) && aItem.pid > 0 && aItem.mode === 'guacd' &&
      aItem.rdpPort === 15001 && aItem.width === 1600 && aItem.height === 900 && aItem.startedAt > 0 && typeof aItem.message === 'string' && aItem.lastSeen,
      aItem);
    check('内部列表：owner B rdpPort=15002，pid 与 A 不同',
      bItem && bItem.rdpPort === 15002 && bItem.pid !== aItem.pid, bItem);

    /* ---------- 6. 停 owner A：只停 A；查看者连接被关闭、view 接口 404、端口文件清理 ---------- */
    const v4 = await openViewer(wsPortA);
    const v4closed = new Promise((resolve) => {
      v4.ws.on('close', () => resolve(true));
      setTimeout(() => resolve(false), 5000);
    });
    r = await jsonRequest(port, 'POST', '/signal/keepalive/stop', { owner: '123456' });
    check('stop owner A → 200 {ok:true}', r.status === 200 && r.json && r.json.ok === true, r.json);
    check('保活停止 → keeper 退出 → 查看者 WS 连接被关闭', await v4closed);
    vr = await viewReq('123456', TEST_TOKEN);
    check('停止后内部 view 接口 → 404（端口记录已清理）', vr.status === 404, vr.status);
    await sleep(200);
    check('停止后 viewer 端口文件已清理', !fs.existsSync(path.join(stateDir, 'keepalive-123456.viewer.port')));
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=123456');
    check('A 停止后 status?owner=123456 → stopped', r.status === 200 && r.json && r.json.state === 'stopped', r.json);
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=654321');
    check('停 A 不影响 B：owner B 仍 running', r.status === 200 && r.json && r.json.state === 'running', r.json);
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status');
    check('无 owner 且只剩一个会话 → 返回旧单对象形态（owner=B, running）', r.status === 200 && r.json && r.json.owner === '654321' && r.json.state === 'running', r.json);
    r = await jsonRequest(port, 'GET', '/signal/internal/keepalive', undefined, { 'X-Yanyu-Internal': TEST_TOKEN });
    check('内部列表只剩 1 个会话（已停的 A 被移除）', r.status === 200 && r.json.items.length === 1 && r.json.items[0].owner === '654321', r.json);

    /* ---------- 7. 无 owner 旧 stop：只有一个会话时停它 ---------- */
    r = await jsonRequest(port, 'POST', '/signal/keepalive/stop', {});
    check('旧 stop（不带 owner，单会话）→ 200', r.status === 200 && r.json && r.json.ok === true, r.json);
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status');
    check('全部停止后无 owner status → 旧单对象形态（state=stopped，带最后停止消息）', r.status === 200 && r.json && r.json.state === 'stopped' && typeof r.json.message === 'string' && r.json.message.length > 0, r.json);
    r = await jsonRequest(port, 'GET', '/signal/keepalive/status?owner=654321');
    check('B 停止后 status?owner=654321 → stopped（保留最后原因）', r.status === 200 && r.json && r.json.state === 'stopped', r.json);

    /* ---------- 8. 默认 rdpPort=13489 兼容（不传 rdpPort） ---------- */
    r = await jsonRequest(port, 'POST', '/signal/keepalive/start', { user: 'u1', password: 'p1', owner: '123456' });
    check('不传 rdpPort → 默认 13489', r.status === 200 && r.json && r.json.rdpPort === 13489, r.json);
    await waitFor(() => connectStreams.some((s) => s.includes('.13489,')), 3000);
    check('mock guacd 收到 13489（默认端口）', connectStreams.some((s) => s.includes('.13489,')));

    /* ---------- 9. 同一 owner 重复 start：只保留一个会话、新端口替换旧端口 ---------- */
    r = await jsonRequest(port, 'POST', '/signal/keepalive/start', { user: 'u1', password: 'p1', owner: '123456', rdpPort: 15003 });
    check('同一 owner 再次 start → 200, rdpPort=15003', r.status === 200 && r.json && r.json.rdpPort === 15003, r.json);
    r = await jsonRequest(port, 'GET', '/signal/internal/keepalive', undefined, { 'X-Yanyu-Internal': TEST_TOKEN });
    const aItems = r.json.items.filter((x) => x.owner === '123456');
    check('重复 start 后内部列表只有一个 owner A 条目，rdpPort=15003', aItems.length === 1 && aItems[0].rdpPort === 15003, r.json.items);
    r = await jsonRequest(port, 'POST', '/signal/keepalive/stop', { owner: '123456' });
    check('stop 最后一次 owner A → 200', r.status === 200, r.json);

    /* ---------- 10. ws close → online=false；替换旧连接不误标离线 ---------- */
    wsA.close();
    check('ws close 后推送 online=false（A）', await waitFor(() => presenceFor('123456').some((e) => e.body.online === false), 2500));

    const wsC1 = await connectDevice('123456', 'A2');
    check('A 重新上线 → online=true', await waitFor(() => presenceFor('123456').filter((e) => e.body.online === true).length >= 2, 2000));
    const beforeReplace = presenceFor('123456').length;
    const closedOld = new Promise((resolve) => { wsC1.on('close', () => resolve(true)); });
    const wsC2 = await connectDevice('123456', 'A3');
    await closedOld;
    await sleep(500);
    const after = presenceFor('123456').slice(beforeReplace);
    check('替换旧连接：新 hello 推 online=true，旧 ws close 不推 online=false',
      after.length >= 1 && after.every((e) => e.body.online === true) && after.some((e) => e.body.online === true),
      after.map((e) => e.body));
    const onlineNow = await jsonRequest(port, 'GET', '/signal/health');
    check('/signal/health 仍正常，online 反映当前连接数', onlineNow.status === 200 && onlineNow.json && onlineNow.json.ok === true && onlineNow.json.online >= 2, onlineNow.json);

    // B 关闭 → offline 推送
    wsB.close();
    check('ws close 后推送 online=false（B）', await waitFor(() => presenceFor('654321').some((e) => e.body.online === false), 2500));
    wsC2.close();
  } finally {
    try { sig.stopAllKeepalives('test cleanup'); } catch (e) {}
    for (const c of clients) { try { c.terminate(); } catch (e) {} }
    await sleep(200);
    try { sig.wss.close(); } catch (e) {}
    await new Promise((r) => sig.server.close(r));
    guacd.close();
    mockYanyud.close();
    await sleep(200);
    try { fs.rmSync(stateDir, { recursive: true, force: true }); } catch (e) {}
  }

  console.log('\n== node mock 测试结果：PASS ' + passed + ' / FAIL ' + failed + ' ==');
  process.exit(failed > 0 ? 1 : 0);
}

main().catch((e) => {
  console.error('node mock test error:', e);
  process.exit(1);
});
