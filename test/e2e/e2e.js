// ConnHold 端到端测试：混沌代理 + mineflayer 机器人
// 用法：node e2e.js <scenario>
//   vanilla25   3 个原版机器人，断流 25s 后恢复，预期全部不掉线（无插件时大概率被后端踢）
//   mod60       3 个"装 MOD"机器人（发送 hello、客户端超时 120s），断流 60s 后恢复，预期全部不掉线
//   forever     2 个原版 + 1 个 MOD 机器人，断流后永不恢复，预期原版约 35s、MOD 约 90s 被 VC 清理（活死人测试）
//   idle        3 个机器人无断流运行 90s，预期无任何异常（无波动时不干预）
'use strict';
const net = require('net');
const mineflayer = require('mineflayer');

const VELOCITY_PORT = 25677;  // Velocity 实际监听
const CHAOS_PORT = 25676;     // 机器人连这里
const PROBE_PORT = 25675;     // 插件探测目标（断流时关闭）
const VERSION = process.env.MC_VERSION || '1.21.4';
const scenario = process.argv[2] || 'vanilla25';

const t0 = Date.now();
const ts = () => ((Date.now() - t0) / 1000).toFixed(1).padStart(6) + 's';
const log = (...a) => console.log(ts(), ...a);

// ---------------- 混沌代理：断流时双向暂停转发（缓存数据、不发 FIN），恢复时一次性放行 ----------------
let blackhole = false;
const pipes = new Set();
function makePipe(client) {
  const server = net.connect(VELOCITY_PORT, '127.0.0.1');
  const p = { client, server, qc: [], qs: [], cEnd: false, sEnd: false };
  pipes.add(p);
  const fwd = (from, to, queue, endKey) => {
    from.on('data', (d) => { if (blackhole) queue.push(d); else to.write(d); });
    from.on('end', () => { p[endKey] = true; if (!blackhole) to.end(); });
    from.on('error', () => {});
  };
  fwd(client, server, p.qc, 'cEnd');
  fwd(server, client, p.qs, 'sEnd');
  client.on('close', () => { if (!blackhole) server.destroy(); });
  server.on('close', () => { if (!blackhole) client.destroy(); pipes.delete(p); });
}
function flush() {
  for (const p of pipes) {
    for (const d of p.qc.splice(0)) p.server.write(d);
    for (const d of p.qs.splice(0)) p.client.write(d);
    if (p.cEnd) p.server.end();
    if (p.sEnd) p.client.end();
    if (p.client.destroyed) p.server.destroy();
    if (p.server.destroyed) p.client.destroy();
  }
}
net.createServer(makePipe).listen(CHAOS_PORT, '127.0.0.1');

// 探测端口：平时接受连接，断流时关闭
let probeServer = null;
function probeOpen() {
  if (probeServer) return;
  probeServer = net.createServer((s) => s.destroy()).listen(PROBE_PORT, '127.0.0.1');
}
function probeClose() {
  if (!probeServer) return;
  probeServer.close();
  probeServer = null;
}
probeOpen();

function outageStart() { blackhole = true; probeClose(); log('>>> 断流开始'); }
function outageEnd() { blackhole = false; probeOpen(); flush(); log('<<< 断流结束'); }

// ---------------- 机器人 ----------------
const results = {};
function bot(name, withMod) {
  const b = mineflayer.createBot({
    host: '127.0.0.1', port: CHAOS_PORT, username: name, version: VERSION, auth: 'offline',
    checkTimeoutInterval: 10 * 60 * 1000, // 关闭 mineflayer 自带的"只认 keep_alive"超时，改用下面与原版一致的读超时
  });
  // 与原版 ReadTimeoutHandler 一致：任意字节都重置计时；原版 30s，MOD 客户端按 90s 上限
  const limit = withMod ? 90 * 1000 : 30 * 1000;
  let lastData = Date.now();
  b._client.on('connect', () => b._client.socket.on('data', () => { lastData = Date.now(); }));
  const timer = setInterval(() => {
    if (Date.now() - lastData >= limit) { clearInterval(timer); results[name].reason = 'readTimeout'; b._client.end('readTimeout'); }
  }, 500);
  b.on('end', () => clearInterval(timer));
  results[name] = { withMod, spawned: false, endedAt: null, reason: null };
  b.once('spawn', () => {
    results[name].spawned = true;
    log(`${name} 进服（${withMod ? 'MOD' : '原版'}）`);
    if (withMod) {
      // connhold:hello = VarInt 1 + String "e2e"
      const payload = Buffer.from([0x01, 0x03, 0x65, 0x32, 0x65]);
      b._client.write('custom_payload', { channel: 'connhold:hello', data: payload });
    }
  });
  b._client.on('custom_payload', (p) => {
    if (p.channel === 'connhold:ack') log(`${name} 收到 ack: ${p.data.toString('hex')}`);
  });
  b.on('kicked', (r) => { results[name].reason = 'kicked: ' + JSON.stringify(r).slice(0, 160); });
  b.on('end', (r) => {
    results[name].endedAt = ts();
    results[name].reason = results[name].reason || 'end: ' + r;
    log(`${name} 断开：${results[name].reason}`);
  });
  b.on('error', (e) => log(`${name} error: ${e.message}`));
  return b;
}

function finish(expectAlive) {
  log('==== 结果 ====');
  let ok = true;
  for (const [n, r] of Object.entries(results)) {
    const alive = r.spawned && !r.endedAt;
    const pass = expectAlive(n, r, alive);
    if (!pass) ok = false;
    log(`${pass ? 'PASS' : 'FAIL'} ${n} mod=${r.withMod} alive=${alive} ${r.endedAt || ''} ${r.reason || ''}`);
  }
  log(ok ? '全部通过' : '存在失败');
  process.exit(ok ? 0 : 1);
}

const wait = (s) => new Promise((r) => setTimeout(r, s * 1000));

(async () => {
  if (scenario === 'vanilla25') {
    ['v1', 'v2', 'v3'].forEach((n) => bot(n, false));
    await wait(20); outageStart(); await wait(25); outageEnd(); await wait(40);
    finish((n, r, alive) => alive);
  } else if (scenario === 'mod60') {
    ['m1', 'm2', 'm3'].forEach((n) => bot(n, true));
    await wait(20); outageStart(); await wait(60); outageEnd(); await wait(40);
    finish((n, r, alive) => alive);
  } else if (scenario === 'forever') {
    bot('z1', false); bot('z2', false); bot('zm', true);
    await wait(20); outageStart(); await wait(130);
    // 永不恢复：观察 Velocity 日志中这些玩家的断开时间（原版约 35s、MOD 约 90s）
    log('观察 Velocity 日志确认清理时间；结束');
    process.exit(0);
  } else if (scenario === 'idle') {
    ['i1', 'i2', 'i3'].forEach((n) => bot(n, false));
    await wait(90);
    finish((n, r, alive) => alive);
  }
})();
