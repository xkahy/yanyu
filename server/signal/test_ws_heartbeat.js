'use strict';
/**
 * WebSocket 服务端心跳测试（mock yanyud，不依赖 guacd / 真实设备）：
 *   NODE_PATH=<含 ws 的 node_modules> node test_ws_heartbeat.js
 * 用很小的超时参数（XK_WS_PING_INTERVAL_MS=250 / XK_WS_PONG_TIMEOUT_MS=600）加速验证。
 *
 * 覆盖：
 *   - 连接建立立即发一次 ws ping（不等第一个周期 tick）
 *   - 自动回 pong 的标准客户端：持续收到 ping、连接保持、业务 ping→pong 正常
 *   - 不回 pong 的客户端（autoPong:false）：超时后被服务端 terminate，online=false 推送、conns 清理（像正常 close）
 *   - 不回 pong 但主动发业务消息（{"type":"ping"}）的客户端：消息算活跃，可保活；停发后被超时清理
 *   - hello 之前就不回 pong 的空连接：超时清理，且不产生 presence 推送
 *   - 连接替换（replaced）逻辑不变：新连接顶替旧连接，旧连接 close 不会推 online=false，新连接靠心跳保持在线
 */
const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');

let WS;
try { WS = require('ws'); } catch (e) { console.error('需要 ws 模块：请设置 NODE_PATH 指向含 ws 的 node_modules'); process.exit(2); }

const TEST_TOKEN = 'hb-test-token';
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
    await sleep(stepMs || 40);
  }
  return null;
}
function httpGetJson(port, urlPath) {
  return new Promise((resolve, reject) => {
    http.get({ host: '127.0.0.1', port, path: urlPath }, (res) => {
      let raw = '';
      res.on('data', (c) => { raw += c; });
      res.on('end', () => { try { resolve(JSON.parse(raw)); } catch (e) { reject(e); } });
    }).on('error', reject);
  });
}

async function main() {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'xk-hb-test-'));
  const presence = [];
  const yanyud = http.createServer((req, res) => {
    let raw = '';
    req.on('data', (c) => { raw += c; });
    req.on('end', () => {
      if (req.method === 'POST' && req.url === '/api/internal/signal/device') {
        let b = null;
        try { b = JSON.parse(raw); } catch (e) {}
        if (b) presence.push({ header: req.headers['x-yanyu-internal'] || '', id: String(b.deviceId), online: !!b.online });
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end('{"ok":true}');
      } else { res.writeHead(404); res.end(); }
    });
  });
  await new Promise((r) => yanyud.listen(0, '127.0.0.1', r));

  // 环境变量必须在 require('./server.js') 之前设置
  process.env.XK_SIGNAL_PORT = '0';
  process.env.XK_SIGNAL_HOST = '127.0.0.1';
  process.env.XK_SIGNAL_STATE = stateDir;
  process.env.YANYU_INTERNAL_URL = 'http://127.0.0.1:' + yanyud.address().port + '/api/internal/signal/device';
  process.env.YANYU_INTERNAL_TOKEN = TEST_TOKEN;
  process.env.XK_WS_PING_INTERVAL_MS = '250';
  process.env.XK_WS_PONG_TIMEOUT_MS = '600';

  const sig = require('./server.js');
  sig.start();
  const listening = await waitFor(() => (sig.server.listening ? true : null), 3000);
  if (!listening) throw new Error('signal server did not start');
  const port = sig.server.address().port;
  const url = 'ws://127.0.0.1:' + port + '/signal/ws';

  const presenceFor = (id) => presence.filter((e) => e.id === id);
  const clients = [];
  function openWs(opts) {
    const ws = new WS(url, opts || {});
    clients.push(ws);
    ws.pings = [];
    ws.texts = [];
    ws.on('ping', () => ws.pings.push(Date.now()));
    ws.on('message', (b) => { try { ws.texts.push(JSON.parse(b.toString('utf8'))); } catch (e) {} });
    return ws;
  }
  function hello(ws, id, name) {
    ws.send(JSON.stringify({ type: 'hello', id, secret: 'a'.repeat(32), name: name || ('dev-' + id) }));
  }
  function waitOpen(ws) {
    return new Promise((resolve, reject) => {
      if (ws.readyState === WS.OPEN) return resolve();
      ws.once('open', resolve);
      ws.once('error', reject);
    });
  }
  function waitClose(ws, timeoutMs) {
    return new Promise((resolve) => {
      if (ws.readyState === WS.CLOSED) return resolve(true);
      let done = false;
      ws.once('close', () => { done = true; resolve(true); });
      setTimeout(() => { if (!done) resolve(false); }, timeoutMs);
    });
  }

  try {
    /* ---------- A. 自动回 pong 的标准客户端 ---------- */
    const a = openWs();
    const tOpenA = Date.now();
    await waitOpen(a);
    const firstPingDelay = await waitFor(() => (a.pings.length ? a.pings[0] - tOpenA : null), 200, 10);
    check('连接建立后立即收到 ws ping（不等第一个周期 tick）', firstPingDelay !== null && firstPingDelay < 200, firstPingDelay);
    hello(a, '111111');
    check('A hello → welcome', await waitFor(() => a.texts.some((m) => m.type === 'welcome'), 1500));
    check('A hello → 推送 online=true（带内部 token）', await waitFor(() => presenceFor('111111').some((e) => e.online && e.header === TEST_TOKEN), 1500));
    await sleep(1500); // > 600ms 超时窗口 + 多次 250ms tick
    check('A（自动回 pong）在多个心跳周期后仍保持连接', a.readyState === WS.OPEN, a.readyState);
    check('A 持续收到服务端 ws ping 帧（≥3 次）', a.pings.length >= 3, a.pings.length);
    a.send(JSON.stringify({ type: 'ping' }));
    check('A 业务 ping → pong 正常', await waitFor(() => a.texts.some((m) => m.type === 'pong'), 1000));
    const health = await httpGetJson(port, '/signal/health');
    check('健康检查显示 A 在线（online≥1）', health && health.online >= 1, health);
    a.close();
    check('A 正常关闭 → 推送 online=false', await waitFor(() => presenceFor('111111').some((e) => !e.online), 1500));
    check('A 的 online=false 只推一次', presenceFor('111111').filter((e) => !e.online).length === 1, presenceFor('111111'));

    /* ---------- B. 不回 pong 的客户端 → 超时 terminate + offline 推送 ---------- */
    const b = openWs({ autoPong: false });
    await waitOpen(b);
    hello(b, '222222');
    check('B（autoPong:false）hello → welcome', await waitFor(() => b.texts.some((m) => m.type === 'welcome'), 1500));
    check('B hello → 推送 online=true', await waitFor(() => presenceFor('222222').some((e) => e.online), 1500));
    const tB0 = Date.now();
    const bClosed = await waitClose(b, 2500);
    const bElapsed = Date.now() - tB0;
    check('B 不回 pong：约 超时+tick 内被服务端 terminate（600~1600ms）', bClosed && bElapsed >= 450 && bElapsed <= 1600, bElapsed);
    check('B 被断开前收到过服务端 ping 帧', b.pings.length >= 1, b.pings.length);
    check('B 被断开 → 推送 online=false（像正常 close 一样清理）', await waitFor(() => presenceFor('222222').some((e) => !e.online), 1500));
    check('B 已被移出 conns', !sig.conns.has('222222'));

    /* ---------- C. 不回 pong 但主动发业务消息 → 以消息作为活跃兜底保活；停发后被清理 ---------- */
    const c = openWs({ autoPong: false });
    await waitOpen(c);
    hello(c, '333333');
    await waitFor(() => c.texts.some((m) => m.type === 'welcome'), 1500);
    await waitFor(() => presenceFor('333333').some((e) => e.online), 1500);
    const cTimer = setInterval(() => { try { if (c.readyState === WS.OPEN) c.send(JSON.stringify({ type: 'ping' })); } catch (e) {} }, 120);
    await sleep(1400); // 远超超时窗口
    check('C 不回 pong 但每 120ms 发业务 ping：超过超时窗口仍保持连接', c.readyState === WS.OPEN, c.readyState);
    check('C 收到业务 pong 回复', c.texts.some((m) => m.type === 'pong'));
    clearInterval(cTimer);
    const cClosed = await waitClose(c, 2500);
    check('C 停止发消息后（也没有 pong）被超时清理', cClosed);
    check('C 被清理 → 推送 online=false', await waitFor(() => presenceFor('333333').some((e) => !e.online), 1500));

    /* ---------- D. hello 之前就不回 pong 的空连接 → 超时清理，不产生 presence ---------- */
    const beforeD = presence.length;
    const d = openWs({ autoPong: false });
    await waitOpen(d);
    const dClosed = await waitClose(d, 2500);
    await sleep(150);
    check('D 未 hello 且不回 pong 的空连接被超时清理', dClosed);
    check('D 未 hello → 不产生任何 presence 推送', presence.length === beforeD, presence.slice(beforeD));

    /* ---------- E. 替换（replaced）逻辑保持不变 ---------- */
    const e1 = openWs();
    await waitOpen(e1);
    hello(e1, '444444', 'E1');
    check('E1 hello → welcome', await waitFor(() => e1.texts.some((m) => m.type === 'welcome'), 1500));
    check('E1 online=true 推送', await waitFor(() => presenceFor('444444').filter((e) => e.online).length === 1, 1500));
    const e2 = openWs();
    await waitOpen(e2);
    hello(e2, '444444', 'E2');
    check('E2 同 id hello → welcome', await waitFor(() => e2.texts.some((m) => m.type === 'welcome'), 1500));
    check('E1 收到 replaced 错误', await waitFor(() => e1.texts.some((m) => m.type === 'error' && m.code === 'replaced'), 1500));
    check('E1 被关闭', await waitClose(e1, 1500));
    await sleep(900); // 超过超时窗口：E2 自动回 pong 应保持在线
    check('替换后 E2 仍在线（自动回 pong 通过心跳）', e2.readyState === WS.OPEN, e2.readyState);
    check('替换时旧连接 close 不会推 online=false（444444 只有 true 事件）', presenceFor('444444').every((e) => e.online), presenceFor('444444'));
    check('E2 仍是该 deviceId 的当前连接（在 conns 中）', sig.conns.has('444444'));
    e2.close();
    check('E2 正常关闭 → 推 online=false', await waitFor(() => presenceFor('444444').some((e) => !e.online), 1500));
  } finally {
    for (const c of clients) { try { c.terminate(); } catch (e) {} }
    await sleep(150);
    try { sig.wss.close(); } catch (e) {}
    await new Promise((r) => sig.server.close(r));
    yanyud.close();
    await sleep(150);
    try { fs.rmSync(stateDir, { recursive: true, force: true }); } catch (e) {}
  }

  console.log('\n== 心跳测试结果：PASS ' + passed + ' / FAIL ' + failed + ' ==');
  process.exit(failed > 0 ? 1 : 0);
}

main().catch((e) => {
  console.error('ws heartbeat test error:', e);
  process.exit(1);
});
