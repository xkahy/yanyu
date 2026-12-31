'use strict';
// Headless Guacamole protocol client used as an RDP keep-alive: logs into Windows through guacd,
// keeps the session active/unlocked AND acts as a bidirectional viewing bridge:
//   - every keep-alive session opens a loopback-only WebSocket server (random port, ws dependency)
//   - guacd -> viewers : display instructions are broadcast (audio/video streams are dropped)
//   - viewers -> guacd : only input instructions (key/mouse/size/sync/clipboard/nop/ack) are forwarded;
//                        internal tunnel pings (empty opcode) are echoed back to the sender only;
//                        `disconnect` and other instructions from viewers are filtered out (a viewer can
//                        never end the keep-alive session)
//   - new viewers get a replay of the recorded display instructions first (in order, byte-capped at
//     XK_VIEWER_REPLAY_MAX, default 64MB) and then the live stream; no viewers => keep-alive unchanged
//   - the chosen port is written to XK_VIEWER_PORT_FILE (atomic) for xk-signal to read; removed on exit
const net = require('net');
const fs = require('fs');
const { StringDecoder } = require('string_decoder');
const WebSocket = require('ws');

const USER = process.env.XK_GUAC_USER || '';
const PASS = process.env.XK_GUAC_PASS || '';
const W = parseInt(process.env.XK_GUAC_W || '1920', 10);
const H = parseInt(process.env.XK_GUAC_H || '1080', 10);
const RDP_HOST = process.env.XK_GUAC_RDP_HOST || '127.0.0.1';
const RDP_PORT = process.env.XK_GUAC_RDP_PORT || '13489';
const GUACD_HOST = process.env.XK_GUACD_HOST || '127.0.0.1';
const GUACD_PORT = parseInt(process.env.XK_GUACD_PORT || '4822', 10);

const VIEWER_PORT_FILE = String(process.env.XK_VIEWER_PORT_FILE || '').trim();
const VIEWER_REPLAY_MAX = Math.max(1024, parseInt(process.env.XK_VIEWER_REPLAY_MAX || '', 10) || 64 * 1024 * 1024);
const VIEWER_MAX_BUFFERED = 16 * 1024 * 1024; // 单个慢查看者的发送缓冲上限，超出直接断开它（不影响其他人/保活）
const VIEWER_ALLOWED_OPS = new Set(['key', 'mouse', 'size', 'sync', 'clipboard', 'nop', 'ack']);
const VIEWER_NEVER_BROADCAST = new Set(['audio', 'video', 'args', 'ready', 'required', 'error', 'disconnect', 'ack']);

function log() {
  try { console.error(new Date().toISOString(), ...Array.from(arguments)); } catch (e) {}
}
function encInstr(parts) {
  let s = '';
  for (let i = 0; i < parts.length; i++) {
    const v = String(parts[i] == null ? '' : parts[i]);
    if (i) s += ',';
    s += v.length + '.' + v;
  }
  return s + ';';
}

let ready = false;
let handshakeDone = false;
let exitNow = false;
let buf = '';
const decoder = new StringDecoder('utf8');

const sock = net.connect({ host: GUACD_HOST, port: GUACD_PORT }, () => {
  log('connected to guacd');
  sock.write(encInstr(['select', 'rdp']));
});
try { sock.setNoDelay(true); } catch (e) {}

/* ---------- viewer bridge state ---------- */
let viewerWss = null;
let viewerPort = 0;
let viewerSeq = 0;
const viewers = new Set();
const skipStreams = new Set(); // guacd -> client 的 audio/video 流：只跳过它们的指令流（start/blob/end）
// 初始画面回放缓存（按原顺序保存 guacd 广播过的显示指令）
const replay = { chunks: [], bytes: 0, needSizePrefix: false, lastSizeRaw: '' };

function cleanupViewerPortFile() {
  if (!VIEWER_PORT_FILE) return;
  try { fs.unlinkSync(VIEWER_PORT_FILE); } catch (e) {}
}
process.on('exit', cleanupViewerPortFile);

function recordReplay(raw, op) {
  if (op === 'size') {
    replay.lastSizeRaw = raw;
    replay.needSizePrefix = false;
  }
  replay.chunks.push({ raw: raw, op: op });
  replay.bytes += Buffer.byteLength(raw, 'utf8');
  if (replay.bytes > VIEWER_REPLAY_MAX) trimReplay();
}

// 回放缓存超过上限时的策略：
//   - 丢弃最旧的指令，直到剩余字节 <= 上限的 75%（留出 hysteresis）；
//   - 尽量把保留起点对齐到一条 `img` 指令（新查看者从一整帧开始）；找不到时按字节数直接截断；
//   - 如果被丢掉的区间里有最新的 `size` 指令，回放时先补发最近一次的 size（避免新查看者拿不到画布尺寸）；
//   - 现代 guacamole-common-js 对未知 stream index 的 blob/end 是静默忽略的，所以从中间截断不会破坏协议解析。
function trimReplay() {
  const target = Math.floor(VIEWER_REPLAY_MAX * 0.75);
  const n = replay.chunks.length;
  if (n <= 1) return;
  let removed = 0;
  let i = 0;
  while (i < n - 1 && replay.bytes - removed > target) {
    removed += Buffer.byteLength(replay.chunks[i].raw, 'utf8');
    i++;
  }
  let cut = i;
  for (let j = i; j < n; j++) {
    if (replay.chunks[j].op === 'img') { cut = j; break; }
  }
  if (cut <= 0) return;
  for (let k = 0; k < cut; k++) {
    if (replay.chunks[k].op === 'size') replay.needSizePrefix = true;
  }
  replay.chunks = replay.chunks.slice(cut);
  let bytes = 0;
  for (const c of replay.chunks) bytes += Buffer.byteLength(c.raw, 'utf8');
  replay.bytes = bytes;
}

function broadcastToViewers(raw) {
  for (const ws of Array.from(viewers)) {
    if (ws.readyState !== WebSocket.OPEN) { viewers.delete(ws); continue; }
    if (ws.bufferedAmount > VIEWER_MAX_BUFFERED) {
      // 太慢的查看者：断开它，避免拖垮保活进程/其他人
      log('viewer too slow, terminating; owner uid=' + (ws._viewerId || '?'));
      try { ws.terminate(); } catch (e) {}
      viewers.delete(ws);
      continue;
    }
    try { ws.send(raw); } catch (e) {}
  }
}

/* ---------- viewer -> guacd ---------- */
function splitInstructions(s) {
  const out = [];
  let pos = 0;
  while (pos < s.length) {
    const start = pos;
    while (true) {
      const dot = s.indexOf('.', pos);
      if (dot < 0) return null;
      const lenStr = s.slice(pos, dot);
      if (!/^\d+$/.test(lenStr)) return null;
      const len = Number(lenStr);
      const st = dot + 1;
      if (st + len >= s.length) return null;
      const sep = s[st + len];
      if (sep !== ',' && sep !== ';') return null;
      pos = st + len + 1;
      if (sep === ';') { out.push(s.slice(start, pos)); break; }
    }
  }
  return out;
}
function opcodeOf(raw) {
  const dot = raw.indexOf('.');
  if (dot < 0) return null;
  const len = parseInt(raw.slice(0, dot), 10);
  if (!Number.isFinite(len) || len < 0) return null;
  return raw.slice(dot + 1, dot + 1 + len);
}

function handleViewerMessage(ws, data) {
  if (exitNow) return;
  let text;
  try {
    if (typeof data === 'string') text = data;
    else if (Buffer.isBuffer(data)) text = data.toString('utf8');
    else if (Array.isArray(data)) text = Buffer.concat(data).toString('utf8');
    else text = String(data);
  } catch (e) { return; }
  const instrs = splitInstructions(text);
  if (!instrs) return; // 不完整/非法帧：直接丢弃
  for (const ins of instrs) {
    const op = opcodeOf(ins);
    if (op === null) continue;
    if (op === '') {
      // guacamole-common-js WebSocketTunnel 的稳定性内部指令（0.,4.ping,<ts>;）：
      // 只回显给发送它的查看者，不转发给 guacd（guacd 不认识它）
      try { if (ws.readyState === WebSocket.OPEN) ws.send(ins); } catch (e) {}
      continue;
    }
    if (!VIEWER_ALLOWED_OPS.has(op)) continue; // 过滤 disconnect/connect/args 等：查看者不能结束/干扰保活会话
    try { if (!sock.destroyed) sock.write(ins); } catch (e) {}
  }
}

function startViewerBridge() {
  if (viewerWss) return;
  try {
    viewerWss = new WebSocket.Server({
      host: '127.0.0.1',
      port: 0,
      perMessageDeflate: false,
      maxPayload: 4 * 1024 * 1024,
      handleProtocols: (protocols) => {
        if (protocols.has('guacamole')) return 'guacamole';
        const first = protocols.values().next().value;
        return first || false;
      }
    });
  } catch (e) {
    log('viewer ws server create failed:', e.message);
    return;
  }
  viewerWss.on('listening', () => {
    try { viewerPort = viewerWss.address().port; } catch (e) { viewerPort = 0; }
    log('viewer ws listening on 127.0.0.1:' + viewerPort);
    if (VIEWER_PORT_FILE) {
      try {
        const tmp = VIEWER_PORT_FILE + '.tmp';
        fs.writeFileSync(tmp, String(viewerPort) + '\n', { mode: 0o600 });
        fs.renameSync(tmp, VIEWER_PORT_FILE);
      } catch (e) { log('write viewer port file failed:', e.message); }
    }
  });
  viewerWss.on('connection', (ws) => {
    ws._viewerId = ++viewerSeq;
    // 先回放缓存（同一事件循环 tick 内完成），再加入实时集合：
    // 之后到达的 guacd 指令只会在下一轮事件循环广播，查看者一定能按“回放 → 实时”的顺序收到，不丢不乱序
    try {
      if (ws.readyState === WebSocket.OPEN) {
        if (replay.needSizePrefix && replay.lastSizeRaw) ws.send(replay.lastSizeRaw);
        for (const c of replay.chunks) {
          if (ws.readyState !== WebSocket.OPEN) break;
          ws.send(c.raw);
        }
      }
    } catch (e) {}
    if (ws.readyState !== WebSocket.OPEN) { try { ws.terminate(); } catch (e) {} return; }
    viewers.add(ws);
    log('viewer connected, viewers=' + viewers.size + ' replay_chunks=' + replay.chunks.length + ' replay_bytes=' + replay.bytes);
    ws.on('message', (data) => handleViewerMessage(ws, data));
    ws.on('close', () => { viewers.delete(ws); log('viewer disconnected, viewers=' + viewers.size); });
    ws.on('error', () => { viewers.delete(ws); try { ws.terminate(); } catch (e) {} });
  });
  viewerWss.on('error', (e) => log('viewer ws server error:', e.message));
}

function closeViewerBridge() {
  for (const ws of Array.from(viewers)) { try { ws.terminate(); } catch (e) {} }
  viewers.clear();
  if (viewerWss) { try { viewerWss.close(); } catch (e) {} viewerWss = null; }
  cleanupViewerPortFile();
}

/* ---------- guacd parsing ---------- */
function onInstruction(parts, raw) {
  const op = parts[0];
  if (op === 'args' && !handshakeDone) {
    handshakeDone = true;
    const version = parts[1] || 'VERSION_1_1_0';
    const names = parts.slice(2);
    const values = [version];
    for (const name of names) {
      let v = '';
      switch (name) {
        case 'hostname': v = RDP_HOST; break;
        case 'port': v = RDP_PORT; break;
        case 'username': v = USER; break;
        case 'password': v = PASS; break;
        case 'width': v = String(W); break;
        case 'height': v = String(H); break;
        case 'security': v = 'nla'; break;
        case 'ignore-cert': v = 'true'; break;
        case 'resize-method': v = 'display-update'; break;
        case 'enable-drive': v = 'false'; break;
        case 'domain': v = ''; break;
        default: v = '';
      }
      values.push(v);
    }
    // Advertise audio/L16 so guacd negotiates RDP audio redirection: Windows then exposes the
    // "remote audio" endpoint in the session, which is required for WASAPI loopback capture.
    const out = encInstr(['size', W, H, 96]) +
      encInstr(['audio', 'audio/L16']) + encInstr(['video']) +
      encInstr(['image', 'image/png', 'image/jpeg']) +
      encInstr(['timezone', 'UTC']) + encInstr(['name', 'XKKeeper']) +
      encInstr(['connect'].concat(values));
    sock.write(out);
    log('handshake sent, version=' + version + ' params=' + names.length);
    return;
  }
  if (op === 'ready') {
    ready = true;
    log('guacd ready ' + (parts[1] || ''));
    const hb = setInterval(() => { try { sock.write(encInstr(['nop'])); } catch (e) {} }, 5000);
    hb.unref();
    startViewerBridge(); // guacd 就绪后才开放查看端口（此时才有画面可看）
    return;
  }
  if (op === 'required') {
    const t = parts.slice(1).join(' | ');
    if (!ready) { log('required:', t); return; }
    return;
  }
  if (op === 'error') {
    log('guacd_error:', parts.slice(1).join(' | '));
    exitNow = true;
    try { sock.end(); } catch (e) {}
    setTimeout(() => process.exit(2), 100);
    return;
  }
  if (op === 'disconnect') {
    log('guacd_disconnect:', parts.slice(1).join(' | '));
    exitNow = true;
    try { sock.end(); } catch (e) {}
    setTimeout(() => process.exit(3), 100);
    return;
  }
  if (!ready) { log('instr:', op, parts.slice(1, 4).join(',')); return; }

  /* ---- 保活期间的画面广播（guacd → viewers） ---- */
  if (VIEWER_NEVER_BROADCAST.has(op)) {
    // audio/video 是流：把该流 index 记下来，随后属于它的 blob/end 也一并丢弃（不下发音频/视频）
    if (op === 'audio' || op === 'video') {
      const idx = parts[1];
      if (idx !== undefined) skipStreams.add(String(idx));
    }
    return;
  }
  if (op === 'blob' || op === 'end') {
    const idx = parts[1];
    if (idx !== undefined && skipStreams.has(String(idx))) {
      if (op === 'end') skipStreams.delete(String(idx));
      return;
    }
  }
  recordReplay(raw, op);
  broadcastToViewers(raw);
}

function parseOne(s) {
  let pos = 0;
  const parts = [];
  while (true) {
    const dot = s.indexOf('.', pos);
    if (dot < 0) return { needMore: true };
    const lenStr = s.slice(pos, dot);
    if (!/^\d+$/.test(lenStr)) {
      const semi = s.indexOf(';', pos);
      return semi < 0 ? { needMore: true } : { bad: true, consumed: semi + 1 };
    }
    const len = Number(lenStr);
    const st = dot + 1;
    if (st + len >= s.length) return { needMore: true };
    const sep = s[st + len];
    if (sep !== ',' && sep !== ';') {
      const semi = s.indexOf(';', st + len);
      return semi < 0 ? { needMore: true } : { bad: true, consumed: semi + 1 };
    }
    parts.push(s.slice(st, st + len));
    pos = st + len + 1;
    if (sep === ';') return { parts, consumed: pos };
  }
}

function pump() {
  while (!exitNow) {
    const r = parseOne(buf);
    if (r.needMore) return;
    const raw = buf.slice(0, r.consumed);
    buf = buf.slice(r.consumed);
    if (r.bad) continue;
    if (r.parts && r.parts.length) {
      onInstruction(r.parts, raw);
      if (exitNow) return;
    }
  }
}

sock.on('data', (chunk) => {
  buf += decoder.write(chunk);
  if (buf.length > 8 * 1024 * 1024) { // safety: drop the backlog (should never grow this large)
    const semi = buf.lastIndexOf(';');
    buf = semi >= 0 ? buf.slice(semi + 1) : '';
  }
  pump();
});
sock.on('close', () => { log('socket closed'); closeViewerBridge(); if (!ready) process.exit(1); else process.exit(3); });
sock.on('error', (e) => { log('socket error:', e.message); });
process.on('SIGTERM', () => { closeViewerBridge(); try { sock.end(encInstr(['disconnect'])); } catch (e) {} process.exit(0); });
setTimeout(() => { if (!ready) { log('handshake timeout'); process.exit(4); } }, 20000);
