// 子路径 shim 运行时冒烟测试（Node，无需浏览器）：
//   从 subpath.go 提取 subpathShimTemplate，注入前缀 "/operator/gzs"，在 vm 沙箱里用 stub 模拟
//   fetch/XMLHttpRequest/WebSocket/EventSource/navigator.sendBeacon/history，验证前缀化规则：
//   根路径补前缀、保留 query/hash、同源绝对 URL 补前缀、跨域/协议相对/相对路径/已带前缀不动。
// 用法：node subpath_shim_smoke.js
'use strict';
const fs = require('fs');
const vm = require('vm');
const path = require('path');
const src = fs.readFileSync(path.join(__dirname, 'subpath.go'), 'utf8');
const marker = 'const subpathShimTemplate = `';
const start = src.indexOf(marker);
if (start < 0) { console.error('subpathShimTemplate not found'); process.exit(2); }
const rest = src.slice(start + marker.length);
const end = rest.indexOf('`');
let js = rest.slice(0, end).replace('__YANYU_PREFIX__', JSON.stringify('/operator/gzs'));
const calls = [];
const ctx = {
  location: { host: 'remote.example.com', origin: 'https://remote.example.com' },
  navigator: { sendBeacon: (u, d) => { calls.push(['beacon', u]); return true; } },
  history: { pushState: function (s, t, u) { calls.push(['push', u]); }, replaceState: function (s, t, u) { calls.push(['replace', u]); } },
  fetch: function (input, init) { calls.push(['fetch', typeof input === 'string' ? input : input.href || input.url]); return Promise.resolve(); },
  XMLHttpRequest: function () { this.openArgs = null; },
  WebSocket: function (url, proto) { this.url = url; this.protocols = proto; },
  EventSource: function (url) { this.url = url; },
  URL,
  Request: class Request { constructor(input, init) { this.url = typeof input === 'string' ? input : input.url; } },
  console,
};
ctx.XMLHttpRequest.prototype.open = function () { this.openArgs = Array.prototype.slice.call(arguments); };
ctx.WebSocket.CONNECTING = 0; ctx.WebSocket.OPEN = 1; ctx.WebSocket.CLOSING = 2; ctx.WebSocket.CLOSED = 3;
ctx.EventSource.CONNECTING = 0; ctx.EventSource.OPEN = 1; ctx.EventSource.CLOSED = 2;
ctx.window = ctx;
vm.createContext(ctx);
vm.runInContext(js, ctx);
vm.runInContext(js, ctx); // 幂等：重复注入不再包装
let failed = 0;
function check(name, got, want) {
  if (got !== want) { failed++; console.log('FAIL  ' + name + '  got=' + JSON.stringify(got) + ' want=' + JSON.stringify(want)); }
  else { console.log('PASS  ' + name); }
}
const lastFetch = () => calls.filter((c) => c[0] === 'fetch').slice(-1)[0][1];
ctx.fetch('/comfy/system_stats'); check('fetch 根路径', lastFetch(), '/operator/gzs/comfy/system_stats');
ctx.fetch('/prompt?x=1#h'); check('fetch 保留 query/hash', lastFetch(), '/operator/gzs/prompt?x=1#h');
ctx.fetch('https://remote.example.com/upload/image'); check('fetch 同源绝对 URL', lastFetch(), 'https://remote.example.com/operator/gzs/upload/image');
ctx.fetch('https://other.example/x'); check('fetch 跨域不动', lastFetch(), 'https://other.example/x');
ctx.fetch('//cdn.example.com/x'); check('fetch 协议相对不动', lastFetch(), '//cdn.example.com/x');
ctx.fetch('/operator/gzs/already'); check('fetch 已带前缀不重复', lastFetch(), '/operator/gzs/already');
ctx.fetch('https://remote.example.com/operator/gzs/x'); check('fetch 同源已带前缀不重复', lastFetch(), 'https://remote.example.com/operator/gzs/x');
ctx.fetch('relative/x'); check('fetch 相对路径不动', lastFetch(), 'relative/x');
ctx.fetch(new URL('https://remote.example.com/system_stats')); check('fetch URL 对象', lastFetch(), 'https://remote.example.com/operator/gzs/system_stats');
ctx.fetch(new ctx.Request('https://remote.example.com/object_info')); check('fetch Request 对象', lastFetch(), 'https://remote.example.com/operator/gzs/object_info');
const xhr = new ctx.XMLHttpRequest(); xhr.open('GET', '/prompt', true);
check('XHR.open 根路径', xhr.openArgs[1], '/operator/gzs/prompt');
check('XHR.open 保留其他参数', String(xhr.openArgs[2]), 'true');
const w1 = new ctx.WebSocket('wss://remote.example.com/ws?token=1');
check('WebSocket 同源 wss', w1.url, 'wss://remote.example.com/operator/gzs/ws?token=1');
check('WebSocket 无 protocol 参数时保持 undefined', w1.protocols, undefined);
const w2 = new ctx.WebSocket('/ws'); check('WebSocket 根路径', w2.url, '/operator/gzs/ws');
const w3 = new ctx.WebSocket('wss://other.example/ws'); check('WebSocket 跨域不动', w3.url, 'wss://other.example/ws');
check('WebSocket 静态常量保留', ctx.WebSocket.OPEN, 1);
const es = new ctx.EventSource('/comfy/events'); check('EventSource 根路径', es.url, '/operator/gzs/comfy/events');
ctx.navigator.sendBeacon('/upload/image', 'x'); check('sendBeacon 根路径', calls.filter((c) => c[0] === 'beacon').slice(-1)[0][1], '/operator/gzs/upload/image');
ctx.history.pushState({}, '', '/prompt'); check('history.pushState 根路径', calls.filter((c) => c[0] === 'push').slice(-1)[0][1], '/operator/gzs/prompt');
ctx.history.pushState({}, '', 'https://remote.example.com/queue?x=1'); check('history.pushState 同源绝对', calls.filter((c) => c[0] === 'push').slice(-1)[0][1], 'https://remote.example.com/operator/gzs/queue?x=1');
ctx.history.replaceState({}, '', '/operator/gzs/ok'); check('history.replaceState 已带前缀', calls.filter((c) => c[0] === 'replace').slice(-1)[0][1], '/operator/gzs/ok');
ctx.history.replaceState({}, '', new URL('https://remote.example.com/free')); check('history.replaceState URL 对象', calls.filter((c) => c[0] === 'replace').slice(-1)[0][1], 'https://remote.example.com/operator/gzs/free');
ctx.history.pushState({}, '', 'https://other.example/x'); check('history.pushState 跨域不动', calls.filter((c) => c[0] === 'push').slice(-1)[0][1], 'https://other.example/x');
console.log(failed === 0 ? 'SHIM SMOKE: ALL PASS' : 'SHIM SMOKE: ' + failed + ' FAILED');
process.exit(failed ? 1 : 0);
