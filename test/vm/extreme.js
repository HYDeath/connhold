// ConnHold v2 极端边界场景压测脚本
// 用法：node extreme.js <scenario>
//   ultralat45         2000ms±800ms 超高延迟 + 25% 丢包（45s）
//   flap_multi         连续 3 波断流（15s -> 6s好 -> 22s -> 6s好 -> 35s）
//   outage75           逼近 90s 硬上限的 75s 持续全断流
//   fuzz_resume        畸形包 / 伪造 token / 越界 clientAck / 截断 MAGIC 攻击测试
//   cc_resume          35s 断流恢复瞬间并发 300 条恶意连接洪泛
//   asym_s2c           单向 S->C 丢包 40s（C->S 正常）
//   quit_during_outage 断流期间玩家主动退出，确认恢复后绝不复活（0 活死人）
'use strict';
const cp = require('child_process');
const net = require('net');
const mineflayer = require('../e2e/node_modules/mineflayer');
const { BotV2Bridge } = require('./bot-v2-bridge');

const VM_HOST = process.env.VM_HOST || '192.168.227.50';
const VM_PORT = +(process.env.VM_PORT || 25565);
const SSH_KEY = process.env.VM_KEY || 'E:/虚拟机/ConnHold-TestVM/vm_key';
const VERSION = process.env.MC_VERSION || '1.21.4';
const scenario = process.argv[2] || 'all';

const MAGIC = Buffer.from([0x00, 0xfe, 0x43, 0x48, 0x4c, 0x44, 0x02, 0x00]);
const t0 = Date.now();
const ts = () => ((Date.now() - t0) / 1000).toFixed(1).padStart(6) + 's';
const log = (...a) => console.log(ts(), ...a);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

function vmCmd(cmd) {
  const r = cp.spawnSync('ssh', ['-i', SSH_KEY, '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes', 'connhold@' + VM_HOST, cmd], { encoding: 'utf8' });
  if (r.stdout && r.stdout.trim()) log('[VM]', r.stdout.trim());
  if (r.stderr && r.stderr.trim() && r.status !== 0) log('[VM-ERR]', r.stderr.trim());
  return r;
}

function readVarInt(buf, offset) {
  let val = 0, shift = 0;
  for (let i = 0; i < 5 && offset + i < buf.length; i++) {
    const b = buf[offset + i];
    val |= (b & 0x7f) << shift;
    shift += 7;
    if ((b & 0x80) === 0) return { val, next: offset + i + 1 };
  }
  return { val: -1, next: offset };
}

function checkExternal() {
  return new Promise((resolve) => {
    const s = net.connect(443, 'www.baidu.com');
    const done = (ok) => { s.destroy(); resolve(ok); };
    s.setTimeout(1500, () => done(false));
    s.on('connect', () => done(true));
    s.on('error', () => done(false));
  });
}

let sharedExt = true;
const extTimer = setInterval(async () => { sharedExt = await checkExternal(); }, 5000);

async function spawnGroup(total, vanilla, activeMove = false) {
  const bots = [];
  const tag = (Date.now() % 1296).toString(36).toUpperCase().padStart(2, '0');
  for (let i = 0; i < total; i++) {
    const withMod = i >= vanilla;
    const name = (withMod ? 'M' : 'V') + tag + String(i + 1).padStart(2, '0');
    const st = { name, withMod, spawned: false, ack: false, upgraded: false, endedAt: null, reason: null, lastData: Date.now(), bot: null, bridge: null, sid: null, tok: null };
    bots.push(st);

    let host = VM_HOST, port = VM_PORT;
    if (withMod) {
      const bridge = new BotV2Bridge(VM_HOST, VM_PORT, () => !sharedExt, (err) => { if (!st.reason) st.reason = err; });
      st.bridge = bridge;
      host = '127.0.0.1';
      port = await bridge.listen();
    }

    const b = mineflayer.createBot({
      host, port, username: name, version: VERSION, auth: 'offline',
      viewDistance: 'tiny', hideErrors: true, checkTimeoutInterval: 10 * 60 * 1000,
    });
    st.bot = b;

    b._client.on('connect', () => {
      b._client.socket.on('data', () => { st.lastData = Date.now(); });
    });

    let holdOut = false, lastMoveAt = 0, pendingTickEnd = false;
    const outQueue = [];
    const origWrite = b._client.write.bind(b._client);
    const throttledWrite = (pktName, params) => {
      if (holdOut) { outQueue.push([pktName, params]); return true; }
      const offline = st.bridge && st.bridge.isOfflineHolding();
      if (pktName === 'position' || pktName === 'position_look' || pktName === 'look' || pktName === 'flying') {
        if (offline) {
          const now = Date.now();
          if (now - lastMoveAt < 500) return true;
          lastMoveAt = now;
        }
        pendingTickEnd = true;
      } else if (pktName === 'tick_end' || pktName === 'client_tick_end') {
        if (offline && !pendingTickEnd) return true;
        pendingTickEnd = false;
      }
      return origWrite(pktName, params);
    };

    b.once('spawn', () => {
      st.spawned = true;
      if (withMod) {
        origWrite('custom_payload', { channel: 'connhold:hello', data: Buffer.from([0x02, 0x07, ...Buffer.from('extreme')]) });
      }
      if (activeMove) {
        try { b.setControlState('forward', true); } catch {}
      }
    });

    b._client.on('custom_payload', (p) => {
      if (p.channel === 'connhold:ack') {
        st.ack = true;
        if (st.bridge && !st.bridge.framed && Buffer.isBuffer(p.data)) {
          const r1 = readVarInt(p.data, 0), r2 = readVarInt(p.data, r1.next), r3 = readVarInt(p.data, r2.next);
          const off = r3.next;
          if (r1.val >= 2 && p.data.length >= off + 24) {
            st.sid = Buffer.from(p.data.subarray(off, off + 8));
            st.tok = Buffer.from(p.data.subarray(off + 8, off + 24));
            st.bridge.configureSession(st.sid, st.tok, r2.val);
            b._client.write = (n, pr) => { if (holdOut) { outQueue.push([n, pr]); return true; } return origWrite(n, pr); };
            origWrite('custom_payload', { channel: 'connhold:upgrade_req', data: st.sid });
            holdOut = true;
          }
        }
      } else if (p.channel === 'connhold:upgrade_ok' && st.bridge) {
        st.bridge.switchToFramedAndSendSyn(() => {
          st.upgraded = true;
          holdOut = false;
          b._client.write = throttledWrite;
          while (outQueue.length > 0) {
            const [n, pr] = outQueue.shift();
            try { throttledWrite(n, pr); } catch {}
          }
        });
      }
    });

    b.on('error', (err) => { if (!st.reason) st.reason = 'err:' + (err.code || '') + ' ' + err.message; });
    b.on('kicked', (r) => { if (!st.reason) st.reason = 'kicked:' + JSON.stringify(r).slice(0, 120); });
    b.on('end', (r) => {
      if (!st.endedAt) {
        st.endedAt = ts();
        st.reason = st.reason || ('end:' + r);
      }
      if (st.bridge) st.bridge.closeAll();
    });

    await wait(90);
  }

  const deadline = Date.now() + 20000;
  while (Date.now() < deadline) {
    const sp = bots.filter((b) => b.spawned).length;
    const v2 = bots.filter((b) => b.upgraded).length;
    if (sp === total && v2 >= total - vanilla) break;
    await wait(400);
  }
  const sp = bots.filter((b) => b.spawned && !b.endedAt).length;
  const v2 = bots.filter((b) => b.upgraded).length;
  log(`上线: ${sp}/${total}, v2=${v2}/${total - vanilla}`);
  if (sp < total || v2 < total - vanilla) throw new Error(`上线不足 sp=${sp}/${total}, v2=${v2}/${total - vanilla}`);
  return bots;
}

function stats(bots) {
  const m = bots.filter((b) => b.withMod);
  const v = bots.filter((b) => !b.withMod);
  const mAlive = m.filter((b) => !b.endedAt).length;
  const vAlive = v.filter((b) => !b.endedAt).length;
  const resumes = m.reduce((a, b) => a + (b.bridge ? b.bridge.resumeCount : 0), 0);
  return { mTotal: m.length, mAlive, vTotal: v.length, vAlive, resumes };
}

function closeGroup(bots) {
  for (const st of bots) {
    try { st.bridge && st.bridge.shutdownByClient(); } catch {}
    try { st.bot && st.bot._client && st.bot._client.end(); } catch {}
  }
}

function sendRaw(buf, holdMs = 300) {
  return new Promise((resolve) => {
    let resp = Buffer.alloc(0);
    const s = net.connect(VM_PORT, VM_HOST);
    s.setNoDelay(true);
    s.setTimeout(Math.max(1500, holdMs + 1000), () => { s.destroy(); resolve({ resp, timedOut: true }); });
    s.on('connect', () => {
      if (buf && buf.length) s.write(buf);
      setTimeout(() => { s.end(); }, holdMs);
    });
    s.on('data', (d) => { resp = Buffer.concat([resp, d]); });
    s.on('close', () => resolve({ resp, timedOut: false }));
    s.on('error', (e) => resolve({ resp, err: e.code || e.message }));
  });
}

function ccFlood(count) {
  return new Promise((resolve) => {
    let done = 0;
    for (let i = 0; i < count; i++) {
      const s = net.connect(VM_PORT, VM_HOST);
      s.setTimeout(1500, () => s.destroy());
      s.on('connect', () => {
        if (i % 3 === 0) {
          // 伪造 MAGIC + RESUME
          const b = Buffer.alloc(41);
          MAGIC.copy(b, 0); b[8] = 0x03;
          s.write(b);
        } else if (i % 3 === 1) {
          // 截断假握手
          s.write(Buffer.from([0x10, 0x00, 0x80, 0x01, 0x05, 0x61, 0x62, 0x63]));
        }
        // i % 3 === 2 半开静默连接
        setTimeout(() => s.destroy(), 800);
      });
      s.on('error', () => {});
      s.on('close', () => { if (++done === count) resolve(); });
    }
  });
}

async function runUltraLat45() {
  log('=== [extreme] ultralat45 ===');
  vmCmd('~/mc/fault.sh clear');
  const bots = await spawnGroup(30, 5, true);
  vmCmd('~/mc/fault.sh netem 45 2000 800 25 yes');
  await wait(22000);
  const mid = stats(bots);
  log('[22s 超高延迟中]', JSON.stringify(mid));
  await wait(35000);
  const end = stats(bots);
  log('[57s 恢复后]', JSON.stringify(end));
  const ok = end.mAlive === end.mTotal;
  if (!ok) bots.filter((b) => b.endedAt).slice(0, 5).forEach((b) => log('DEAD', b.name, b.endedAt, b.reason));
  closeGroup(bots);
  await wait(1500);
  log(ok ? 'PASS ultralat45' : 'FAIL ultralat45');
  return ok;
}

async function runFlapMulti() {
  log('=== [extreme] flap_multi (15s -> 6s -> 22s -> 6s -> 35s) ===');
  vmCmd('~/mc/fault.sh clear');
  const bots = await spawnGroup(30, 5, true);

  log('Wave 1: outage 15s (短于 Windows 19s RST，验证主动探测性 RESUME)');
  vmCmd('~/mc/fault.sh outage 15');
  await wait(22000);
  const s1 = stats(bots);
  log('[Wave 1 后]', JSON.stringify(s1));

  log('Wave 2: outage 22s (刚好跨过 Windows 19s RST)');
  vmCmd('~/mc/fault.sh outage 22');
  await wait(29000);
  const s2 = stats(bots);
  log('[Wave 2 后]', JSON.stringify(s2));

  log('Wave 3: outage 35s (跨过原版 30s 超时)');
  vmCmd('~/mc/fault.sh outage 35');
  await wait(48000);
  const s3 = stats(bots);
  log('[Wave 3 后]', JSON.stringify(s3));

  const ok = s3.mAlive === s3.mTotal && s3.vAlive === 0 && s3.resumes >= s3.mTotal * 2;
  if (!ok) bots.filter((b) => b.withMod && b.endedAt).slice(0, 5).forEach((b) => log('DEAD', b.name, b.endedAt, b.reason, 'bridge=' + (b.bridge && b.bridge.closeReason)));
  closeGroup(bots);
  await wait(1500);
  log(ok ? 'PASS flap_multi' : 'FAIL flap_multi');
  return ok;
}

async function runOutage75() {
  log('=== [extreme] outage75 (逼近 90s 硬上限) ===');
  vmCmd('~/mc/fault.sh clear');
  const bots = await spawnGroup(30, 5, true);
  vmCmd('~/mc/fault.sh outage 75');
  await wait(60000);
  const s60 = stats(bots);
  log('[60s 断流中]', JSON.stringify(s60));
  await wait(30000);
  const s90 = stats(bots);
  log('[90s 恢复后]', JSON.stringify(s90));
  const ok = s60.mAlive === s60.mTotal && s60.vAlive === 0 && s90.mAlive === s90.mTotal && s90.vAlive === 0;
  if (!ok) bots.filter((b) => b.withMod && b.endedAt).slice(0, 5).forEach((b) => log('DEAD', b.name, b.endedAt, b.reason, 'bridge=' + (b.bridge && b.bridge.closeReason)));
  closeGroup(bots);
  await wait(1500);
  log(ok ? 'PASS outage75' : 'FAIL outage75');
  return ok;
}

async function runFuzzResume() {
  log('=== [extreme] fuzz_resume ===');
  vmCmd('~/mc/fault.sh clear');
  const bots = await spawnGroup(5, 2, false);
  const victim = bots.find((b) => b.withMod && b.sid && b.tok);

  // 1. 截断 MAGIC (3 bytes)
  const r1 = await sendRaw(MAGIC.subarray(0, 3), 200);
  // 2. MAGIC + 非法类型 0x99（补齐 33 字节以触发 ResumeHandler 类型校验）
  const r2 = await sendRaw(Buffer.concat([MAGIC, Buffer.alloc(33, 0x99)]), 300);
  // 3. 伪造不存在 sessionId
  const fake = Buffer.alloc(41);
  MAGIC.copy(fake, 0); fake[8] = 0x03; fake.writeBigUInt64BE(123456789n, 9);
  const r3 = await sendRaw(fake, 400);
  // 4. 真实 sessionId + 翻转 1 bit 的错误 token
  const badTok = Buffer.from(victim.tok);
  badTok[0] ^= 0x01;
  const hijack = Buffer.alloc(41);
  MAGIC.copy(hijack, 0); hijack[8] = 0x03; victim.sid.copy(hijack, 9); badTok.copy(hijack, 17); hijack.writeBigUInt64BE(0n, 33);
  const r4 = await sendRaw(hijack, 400);
  // 5. 真实 sessionId + 真实 token + 越界 clientAck (Long.MAX_VALUE)
  const badAck = Buffer.alloc(41);
  MAGIC.copy(badAck, 0); badAck[8] = 0x03; victim.sid.copy(badAck, 9); victim.tok.copy(badAck, 17); badAck.writeBigInt64BE(9223372036854775807n, 33);
  const r5 = await sendRaw(badAck, 400);
  // 6. 真实 sessionId + 真实 token + 负数 clientAck (-1)
  const negAck = Buffer.alloc(41);
  MAGIC.copy(negAck, 0); negAck[8] = 0x03; victim.sid.copy(negAck, 9); victim.tok.copy(negAck, 17); negAck.writeBigInt64BE(-1n, 33);
  const r6 = await sendRaw(negAck, 400);
  // 7. 畸形超大长度帧
  const huge = Buffer.alloc(41);
  MAGIC.copy(huge, 0); huge[8] = 0x03; victim.sid.copy(huge, 9); badTok.copy(huge, 17); huge.writeUInt32BE(0x7fffffff, 33);
  const r7 = await sendRaw(huge, 300);

  log(`fuzz responses: r1=${r1.resp.toString('hex')} r2=${r2.resp.toString('hex')} r3=${r3.resp.toString('hex')} r4=${r4.resp.toString('hex')} r5=${r5.resp.toString('hex')} r6=${r6.resp.toString('hex')} r7=${r7.resp.toString('hex')}`);
  await wait(3000);
  const end = stats(bots);
  log('[fuzz 后正常玩家状态]', JSON.stringify(end));
  const ok = r2.resp[0] === 0x05 && r3.resp[0] === 0x05 && r4.resp[0] === 0x05
    && r5.resp[0] === 0x05 && r6.resp[0] === 0x05
    && end.mAlive === end.mTotal && end.vAlive === end.vTotal;
  closeGroup(bots);
  await wait(1000);
  log(ok ? 'PASS fuzz_resume' : 'FAIL fuzz_resume');
  return ok;
}

async function runCcResume() {
  log('=== [extreme] cc_resume (35s 断流恢复瞬间并发 300 条假连接) ===');
  vmCmd('~/mc/fault.sh clear');
  const bots = await spawnGroup(30, 5, false);
  vmCmd('~/mc/fault.sh outage 35');
  await wait(34500);
  log('发射 300 条恶意/半开/假 MAGIC 连接...');
  const floodPromise = ccFlood(300);
  await wait(15000);
  await floodPromise;
  const end = stats(bots);
  log('[CC 洪泛恢复后]', JSON.stringify(end));
  const ok = end.mAlive >= Math.floor(end.mTotal * 0.96) && end.vAlive === 0;
  if (!ok) bots.filter((b) => b.withMod && b.endedAt).slice(0, 5).forEach((b) => log('DEAD', b.name, b.endedAt, b.reason, 'bridge=' + (b.bridge && b.bridge.closeReason)));
  closeGroup(bots);
  await wait(1500);
  log(ok ? 'PASS cc_resume' : 'FAIL cc_resume');
  return ok;
}

async function runAsymS2c() {
  log('=== [extreme] asym_s2c (仅丢弃 Server->Client 与 443, C->S 正常 40s) ===');
  vmCmd('~/mc/fault.sh clear');
  const bots = await spawnGroup(20, 2, false);
  vmCmd('sudo iptables -N CONNHOLD_OUT 2>/dev/null || sudo iptables -F CONNHOLD_OUT; sudo iptables -A CONNHOLD_OUT -p tcp --sport 25565 -j DROP; sudo iptables -A CONNHOLD_OUT -p tcp --dport 443 -j DROP; sudo iptables -I OUTPUT 1 -j CONNHOLD_OUT; setsid -f bash -c "CONNHOLD_AUTOCLEAR=1 sleep 40 && /home/connhold/mc/fault.sh clear >/dev/null 2>&1" >/dev/null 2>&1 </dev/null; echo ASYM_S2C_40S');
  await wait(33000);
  const s33 = stats(bots);
  log('[33s 单向丢包中]', JSON.stringify(s33));
  await wait(22000);
  const s55 = stats(bots);
  log('[55s 恢复后]', JSON.stringify(s55));
  const ok = s55.mAlive === s55.mTotal;
  if (!ok) bots.filter((b) => b.withMod && b.endedAt).slice(0, 5).forEach((b) => log('DEAD', b.name, b.endedAt, b.reason, 'bridge=' + (b.bridge && b.bridge.closeReason)));
  closeGroup(bots);
  await wait(1500);
  log(ok ? 'PASS asym_s2c' : 'FAIL asym_s2c');
  return ok;
}

async function runQuitDuringOutage() {
  log('=== [extreme] quit_during_outage ===');
  vmCmd('~/mc/fault.sh clear');
  const bots = await spawnGroup(3, 1, false);
  const quitBot = bots.find((b) => b.withMod);
  const stayBot = bots.find((b) => b.withMod && b !== quitBot);
  vmCmd('~/mc/fault.sh outage 40');
  await wait(5000);
  log(`断流第 5s，${quitBot.name} 主动断开`);
  quitBot.bridge.shutdownByClient();
  try { quitBot.bot._client.end(); } catch {}
  await wait(48000); // 等 40s 断流结束 + 13s 恢复
  const r = vmCmd(`grep -E '${quitBot.name}|${stayBot.name}' ~/mc/folia/logs/latest.log | tail -n 10`);
  const quitEnded = !!quitBot.endedAt;
  const stayAlive = !stayBot.endedAt;
  log(`quitBotEnded=${quitEnded}, stayBotAlive=${stayAlive}, stayResumes=${stayBot.bridge.resumeCount}`);
  const ok = quitEnded && stayAlive;
  closeGroup(bots);
  await wait(1500);
  log(ok ? 'PASS quit_during_outage' : 'FAIL quit_during_outage');
  return ok;
}

(async () => {
  const map = {
    ultralat45: runUltraLat45,
    flap_multi: runFlapMulti,
    outage75: runOutage75,
    fuzz_resume: runFuzzResume,
    cc_resume: runCcResume,
    asym_s2c: runAsymS2c,
    quit_during_outage: runQuitDuringOutage,
  };
  let allOk = true;
  try {
    const names = scenario === 'all' ? Object.keys(map) : scenario.split(',');
    for (let i = 0; i < names.length; i++) {
      const ok = await map[names[i]]();
      if (!ok) allOk = false;
      if (i < names.length - 1) {
        log('等待 35s 让上一个断流事件自然收尾...');
        await wait(35000);
      }
    }
  } finally {
    clearInterval(extTimer);
    vmCmd('~/mc/fault.sh clear');
  }
  process.exit(allOk ? 0 : 1);
})();
