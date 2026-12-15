// ConnHold 手动测试用"定时断流"代理（只影响经过本代理的连接，不影响本机网络）
//
// 用法：
//   node chaos.js [--listen 25600] [--target 127.0.0.1:25565] [--probe 25674] [--control 0]
//                 [--delay 60] [--duration 30] [--every 180] [--count 5]
//
// 玩家客户端连接 127.0.0.1:<listen>（或本机局域网 IP，需加 --host 0.0.0.0）。
// 断流期间：双向数据全部暂存、不转发、不发断开信号（模拟大网波动）；探测端口关闭。
// 断流结束：自动恢复并一次性放行暂存数据。单次断流最长 120 秒，到点必定恢复。
// 按 Ctrl+C 退出时立即恢复并关闭。也可在控制台输入：
//   o 30   立即断流 30 秒
//   r      立即恢复
'use strict';
const http = require('http');
const net = require('net');
const readline = require('readline');

const args = process.argv.slice(2);
const opt = (k, d) => { const i = args.indexOf('--' + k); return i >= 0 ? args[i + 1] : d; };
const HOST = opt('host', '127.0.0.1');
const LISTEN = +opt('listen', 25600);
const [TH, TP] = opt('target', '127.0.0.1:25565').split(':');
const PROBE = +opt('probe', 25674);
const CONTROL = +opt('control', 0);
const DELAY = +opt('delay', 60);
const DURATION = Math.min(120, +opt('duration', 30));
const EVERY = Math.max(DURATION + 30, +opt('every', 180));
const COUNT = +opt('count', 5);

const t0 = Date.now();
const now = () => new Date().toLocaleTimeString('zh-CN', { hour12: false });
const log = (...a) => console.log(`[${now()}]`, ...a);

let blackhole = false;
let restoreTimer = null;
const pipes = new Set();

function makePipe(client) {
  const server = net.connect(+TP, TH);
  const p = { client, server, qc: [], qs: [], cEnd: false, sEnd: false, cClosed: false, sClosed: false };
  pipes.add(p);
  log(`新连接 ${client.remoteAddress}:${client.remotePort}（当前 ${pipes.size} 条）`);
  const wire = (from, to, queue, endKey, closedKey) => {
    from.on('data', (d) => { if (blackhole) queue.push(d); else to.write(d); });
    from.on('end', () => { p[endKey] = true; if (!blackhole) to.end(); });
    from.on('close', () => { p[closedKey] = true; if (!blackhole) to.destroy(); });
    from.on('error', () => {});
  };
  wire(client, server, p.qc, 'cEnd', 'cClosed');
  wire(server, client, p.qs, 'sEnd', 'sClosed');
  server.on('close', () => { if (!blackhole) { pipes.delete(p); } });
}

function flushAll() {
  let bytes = 0;
  for (const p of [...pipes]) {
    for (const d of p.qc.splice(0)) { bytes += d.length; if (!p.server.destroyed) p.server.write(d); }
    for (const d of p.qs.splice(0)) { bytes += d.length; if (!p.client.destroyed) p.client.write(d); }
    if (p.cEnd) p.server.end();
    if (p.sEnd) p.client.end();
    if (p.cClosed) p.server.destroy();
    if (p.sClosed) p.client.destroy();
    if (p.cClosed && p.sClosed) pipes.delete(p);
  }
  return bytes;
}

let probeServer = null;
function probeOpen() {
  if (probeServer) return;
  probeServer = net.createServer((s) => s.destroy()).listen(PROBE, '127.0.0.1');
}
function probeClose() {
  if (!probeServer) return;
  probeServer.close();
  probeServer = null;
}

function outage(sec) {
  sec = Math.max(1, Math.min(120, sec));
  if (blackhole) return;
  blackhole = true;
  probeClose();
  log(`>>> 断流开始，${sec} 秒后自动恢复（影响 ${pipes.size} 条连接）`);
  restoreTimer = setTimeout(restore, sec * 1000);
}
function restore() {
  if (restoreTimer) { clearTimeout(restoreTimer); restoreTimer = null; }
  if (!blackhole) return;
  blackhole = false;
  probeOpen();
  const b = flushAll();
  log(`<<< 断流结束，放行暂存数据 ${b} 字节`);
}

net.createServer(makePipe).listen(LISTEN, HOST, () => {
  probeOpen();
  log(`定时断流代理已启动：${HOST}:${LISTEN} -> ${TH}:${TP}，探测端口 127.0.0.1:${PROBE}`);
  if (COUNT > 0) log(`计划：${DELAY}s 后首次断流，每次 ${DURATION}s，间隔 ${EVERY}s，共 ${COUNT} 次`);
});

if (CONTROL > 0) {
  http.createServer((req, res) => {
    const u = new URL(req.url, 'http://127.0.0.1');
    res.setHeader('Content-Type', 'application/json; charset=utf-8');
    if (u.pathname === '/outage') {
      const sec = Math.max(1, Math.min(120, +(u.searchParams.get('sec') || DURATION) || DURATION));
      outage(sec);
      res.end(JSON.stringify({ ok: true, blackhole, sec, pipes: pipes.size }));
    } else if (u.pathname === '/restore') {
      restore();
      res.end(JSON.stringify({ ok: true, blackhole, pipes: pipes.size }));
    } else if (u.pathname === '/status') {
      res.end(JSON.stringify({ blackhole, pipes: pipes.size }));
    } else {
      res.statusCode = 404;
      res.end(JSON.stringify({ error: 'not found' }));
    }
  }).listen(CONTROL, '127.0.0.1', () => {
    log(`控制接口已启动：http://127.0.0.1:${CONTROL} (/outage?sec=N, /restore, /status)`);
  });
}

let done = 0;
function schedule(at) {
  setTimeout(() => {
    if (done >= COUNT) return;
    done++;
    log(`第 ${done}/${COUNT} 次计划断流`);
    outage(DURATION);
    if (done < COUNT) schedule(EVERY);
    else setTimeout(() => log('计划断流已全部完成，代理继续正常转发（Ctrl+C 退出）'), DURATION * 1000 + 500);
  }, at * 1000);
}
if (COUNT > 0) schedule(DELAY);

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  const [cmd, n] = line.trim().split(/\s+/);
  if (cmd === 'o') outage(+n || DURATION);
  else if (cmd === 'r') restore();
});

function shutdown() { restore(); log('退出'); process.exit(0); }
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
