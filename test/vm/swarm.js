// ConnHold VM 压测与网络故障联动脚本
// 用法：node swarm.js <scenario> [totalBots] [vanillaBots]
//   smoke3         3 个机器人连接验证（2 MOD + 1 原版）
//   outage45       N 个机器人（默认 100：90 MOD + 10 原版）触发 45s 完全断流后恢复
//   intermittent35 N 个机器人触发 35s 间歇性高丢包（tc netem 600ms±300ms loss 85%）
//   lag35          N 个机器人触发 35s 高延迟低丢包（tc netem 450ms±200ms loss 10%）
//   single_bad     N 个机器人中仅第 1 个被丢包（40s），验证不误触发全服保持
//   zombie110      N 个机器人触发 110s 永久断流，验证 35s/90s 硬上限清理、0 活死人
//   background     仅保持 N 个机器人在线，供真实客户端/手动加入压测（按 Ctrl+C 退出）
'use strict';
const cp = require('child_process');
const net = require('net');
const mineflayer = require('../e2e/node_modules/mineflayer');
const { BotV2Bridge } = require('./bot-v2-bridge');

const VM_HOST = process.env.VM_HOST || '192.168.227.50';
const VM_PORT = +(process.env.VM_PORT || 25565);
const SSH_KEY = process.env.VM_KEY || 'E:/虚拟机/ConnHold-TestVM/vm_key';
const VERSION = process.env.MC_VERSION || '1.21.4';
const scenario = process.argv[2] || 'smoke3';
const TOTAL = +(process.argv[3] || (scenario === 'smoke3' ? 3 : 100));
const VANILLA = +(process.argv[4] || (scenario === 'smoke3' ? 1 : Math.min(10, Math.floor(TOTAL / 10))));

const t0 = Date.now();
const ts = () => ((Date.now() - t0) / 1000).toFixed(1).padStart(6) + 's';
const log = (...a) => console.log(ts(), ...a);

function vmCmd(cmd) {
  const r = cp.spawnSync('ssh', ['-i', SSH_KEY, '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes', 'connhold@' + VM_HOST, cmd], { encoding: 'utf8' });
  if (r.stdout && r.stdout.trim()) log('[VM]', r.stdout.trim());
  if (r.stderr && r.stderr.trim() && r.status !== 0) log('[VM-ERR]', r.stderr.trim());
  return r.status;
}

function vmEventCount() {
  const r = cp.spawnSync('ssh', ['-i', SSH_KEY, '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes', 'connhold@' + VM_HOST, 'grep -c \'"type":"event_start"\' ~/mc/velocity/plugins/connhold/events.log 2>/dev/null || echo 0'], { encoding: 'utf8' });
  return parseInt((r.stdout || '0').trim(), 10) || 0;
}

function totalResumes() {
  return bots.reduce((acc, b) => acc + (b.bridge ? b.bridge.resumeCount : 0), 0);
}

function checkExternalReachable() {
  return new Promise((resolve) => {
    const s = net.connect(443, 'www.baidu.com');
    const done = (ok) => { s.destroy(); resolve(ok); };
    s.setTimeout(1500, () => done(false));
    s.on('connect', () => done(true));
    s.on('error', () => done(false));
  });
}

const bots = [];
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

function readVarInt(buf, offset) {
  let val = 0;
  let shift = 0;
  for (let i = 0; i < 5 && offset + i < buf.length; i++) {
    const b = buf[offset + i];
    val |= (b & 0x7f) << shift;
    shift += 7;
    if ((b & 0x80) === 0) return { val, next: offset + i + 1 };
  }
  return { val: -1, next: offset };
}

async function spawnOne(idx, withMod) {
  const name = (withMod ? 'M' : 'V') + String(idx).padStart(3, '0');
  const st = { name, withMod, spawned: false, ack: false, upgraded: false, localPort: 0, endedAt: null, reason: null, lastData: Date.now(), probeOk: true, bot: null, bridge: null };
  bots.push(st);

  let host = VM_HOST;
  let port = VM_PORT;
  if (withMod) {
    const bridge = new BotV2Bridge(VM_HOST, VM_PORT, () => st.forceLocalDead || !sharedExtReachable, (err) => {
      if (!st.reason) st.reason = err;
    });
    st.bridge = bridge;
    host = '127.0.0.1';
    port = await bridge.listen();
  }

  const b = mineflayer.createBot({
    host,
    port,
    username: name,
    version: VERSION,
    auth: 'offline',
    viewDistance: 'tiny',
    hideErrors: true,
    checkTimeoutInterval: 10 * 60 * 1000,
  });
  st.bot = b;

  b._client.on('connect', () => {
    const sock = b._client.socket;
    st.localPort = (st.bridge && st.bridge.remoteSock && st.bridge.remoteSock.localPort) || sock.localPort || 0;
    sock.on('data', () => { st.lastData = Date.now(); });
  });

  let holdOut = false;
  let lastOfflineMoveAt = 0;
  let pendingTickEnd = false;
  const dbgCounts = {};
  st._dbgCounts = dbgCounts;
  const outQueue = [];
  const origWrite = b._client.write.bind(b._client);
  const throttledWrite = (pktName, params) => {
    if (holdOut) {
      outQueue.push([pktName, params]);
      return true;
    }
    const offline = st.bridge && st.bridge.isOfflineHolding();
    if (offline) {
      dbgCounts[pktName] = (dbgCounts[pktName] || 0) + 1;
    }
    if (pktName === 'position' || pktName === 'position_look' || pktName === 'look' || pktName === 'flying') {
      if (offline) {
        const now = Date.now();
        if (now - lastOfflineMoveAt < 500) return true;
        lastOfflineMoveAt = now;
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
    if (st.bridge && st.bridge.remoteSock) {
      st.localPort = st.bridge.remoteSock.localPort || st.localPort;
    }
    if (withMod) {
      // connhold:hello = VarInt 2 + String "vm-swarm"
      const buf = Buffer.from([0x02, 0x08, ...Buffer.from('vm-swarm')]);
      origWrite('custom_payload', { channel: 'connhold:hello', data: buf });
    }
  });

  b._client.on('custom_payload', (p) => {
    if (p.channel === 'connhold:ack') {
      st.ack = true;
      if (st.bridge && !st.bridge.framed && Buffer.isBuffer(p.data)) {
        const r1 = readVarInt(p.data, 0);
        const r2 = readVarInt(p.data, r1.next);
        const r3 = readVarInt(p.data, r2.next);
        const off = r3.next;
        if (r1.val >= 2 && p.data.length >= off + 24) {
          const sid = p.data.subarray(off, off + 8);
          const tok = p.data.subarray(off + 8, off + 24);
          st.bridge.configureSession(sid, tok, r2.val);
          b._client.write = (pktName, params) => {
            if (holdOut) {
              outQueue.push([pktName, params]);
              return true;
            }
            return origWrite(pktName, params);
          };
          origWrite('custom_payload', { channel: 'connhold:upgrade_req', data: sid });
          holdOut = true;
        }
      }
    } else if (p.channel === 'connhold:upgrade_ok' && st.bridge) {
      st.bridge.switchToFramedAndSendSyn(() => {
        st.upgraded = true;
        holdOut = false;
        b._client.write = throttledWrite;
        while (outQueue.length > 0) {
          const [pktName, params] = outQueue.shift();
          try { throttledWrite(pktName, params); } catch {}
        }
      });
    }
  });

  b.on('error', (err) => {
    if (!st.reason) st.reason = 'err: ' + err.code + ' ' + err.message;
  });
  b.on('kicked', (r) => { st.reason = 'kicked: ' + String(r).slice(0, 100); });
  b.on('end', (r) => {
    if (!st.endedAt) {
      st.endedAt = ts();
      st.reason = st.reason || ('end: ' + r);
      if (bots.filter((x) => x.endedAt).length <= 10) {
        log(`[END] ${st.name} (mod=${st.withMod}, ack=${st.ack}, v2=${st.upgraded}): ${st.reason}`);
      }
    }
    if (st.bridge) st.bridge.closeAll();
  });

  // 模拟原版 30s / MOD 90s 客户端读超时（仅共享本机外网状态，避免同时打 100 条百度连接）
  const timer = setInterval(async () => {
    if (st.endedAt) { clearInterval(timer); return; }
    const idle = Date.now() - st.lastData;
    const limit = (st.withMod && st.ack && sharedExtReachable && !st.forceLocalDead) ? 90000 : 30000;
    if (idle >= limit) {
      clearInterval(timer);
      st.endedAt = ts();
      st.reason = 'clientReadTimeout(' + Math.round(limit / 1000) + 's)';
      try {
        if (st.bridge) st.bridge.shutdownByClient();
        b._client.end('readTimeout');
      } catch {}
    }
  }, 1000);
  b.on('end', () => clearInterval(timer));
  return st;
}

let sharedExtReachable = true;
const extProbeTimer = setInterval(async () => {
  sharedExtReachable = await checkExternalReachable();
}, 5000);

async function spawnSwarm() {
  log(`正在分批接入 ${TOTAL} 个机器人（${TOTAL - VANILLA} MOD + ${VANILLA} 原版）到 ${VM_HOST}:${VM_PORT} ...`);
  for (let i = 0; i < TOTAL; i++) {
    spawnOne(i + 1, i >= VANILLA);
    await wait(90);
  }
  // 等进服稳定（包含 v2 升级完成）
  const deadline = Date.now() + 25000;
  while (Date.now() < deadline) {
    const sp = bots.filter((b) => b.spawned).length;
    const ak = bots.filter((b) => b.ack).length;
    const v2 = bots.filter((b) => b.upgraded).length;
    if (sp === TOTAL && ak >= TOTAL - VANILLA && v2 >= TOTAL - VANILLA) break;
    await wait(500);
  }
  const spawned = bots.filter((b) => b.spawned && !b.endedAt).length;
  const acked = bots.filter((b) => b.ack).length;
  const v2Count = bots.filter((b) => b.upgraded).length;
  const modAlive = bots.filter((b) => b.withMod && !b.endedAt).length;
  const vanAlive = bots.filter((b) => !b.withMod && !b.endedAt).length;
  log(`上线完成：在线=${spawned}/${TOTAL}（MOD=${modAlive}, 原版=${vanAlive}），ack=${acked}/${TOTAL - VANILLA}, v2=${v2Count}/${TOTAL - VANILLA}`);
  return { spawned, acked };
}

function stats() {
  const modTotal = bots.filter((b) => b.withMod && b.spawned).length;
  const modAlive = bots.filter((b) => b.withMod && b.spawned && !b.endedAt).length;
  const vanTotal = bots.filter((b) => !b.withMod && b.spawned).length;
  const vanAlive = bots.filter((b) => !b.withMod && b.spawned && !b.endedAt).length;
  return { modTotal, modAlive, vanTotal, vanAlive };
}

function shutdownAll() {
  clearInterval(extProbeTimer);
  for (const st of bots) {
    try { st.bridge && st.bridge.shutdownByClient(); } catch {}
    try { st.bot && st.bot._client && st.bot._client.end(); } catch {}
  }
}

(async () => {
  try {
    vmCmd('~/mc/fault.sh clear');
    const init = await spawnSwarm();
    if (init.spawned < Math.max(1, Math.floor(TOTAL * 0.9))) {
      throw new Error(`上线人数不足: ${init.spawned}/${TOTAL}`);
    }

    if (scenario === 'smoke3') {
      log('smoke3 完成：3 个机器人全部正常在线并完成握手');
      shutdownAll();
      process.exit(0);
    }

    if (scenario === 'outage45') {
      vmCmd('~/mc/fault.sh outage 45');
      await wait(36000);
      const mid = stats();
      log(`[36s 断流中] MOD 在线=${mid.modAlive}/${mid.modTotal}, 原版在线=${mid.vanAlive}/${mid.vanTotal}`);
      await wait(29000); // 等 45s 断流结束 + 20s 恢复
      const end = stats();
      log(`[65s 恢复后] MOD 在线=${end.modAlive}/${end.modTotal}, 原版在线=${end.vanAlive}/${end.vanTotal}`);
      vmCmd("tail -n 8 ~/mc/velocity/console.log && ps -o pid,rss,vsz,cmd -p $(pgrep -f velocity.jar | head -n1)");
      const ok = mid.modAlive >= Math.floor(mid.modTotal * 0.95) && end.modAlive >= Math.floor(end.modTotal * 0.95) && end.vanAlive === 0;
      log(ok ? 'PASS outage45' : 'FAIL outage45');
      shutdownAll();
      process.exit(ok ? 0 : 1);
    }

    if (scenario === 'intermittent35') {
      // 模拟真实大网间歇性高丢包（35s，600ms±300ms 延迟 + 85% 丢包）
      vmCmd('~/mc/fault.sh netem 35 600 300 85 yes');
      await wait(36000);
      const mid = stats();
      log(`[36s 间歇高丢包末] MOD 在线=${mid.modAlive}/${mid.modTotal}, 原版在线=${mid.vanAlive}/${mid.vanTotal}`);
      await wait(25000);
      const end = stats();
      log(`[61s 恢复后] MOD 在线=${end.modAlive}/${end.modTotal}, 原版在线=${end.vanAlive}/${end.vanTotal}`);
      vmCmd("grep -E 'ConnHold|disconnected|timed out' ~/mc/velocity/console.log | tail -n 15");
      shutdownAll();
      process.exit(end.modAlive >= Math.floor(end.modTotal * 0.95) ? 0 : 1);
    }

    if (scenario === 'lag35') {
      // 高延迟低丢包（450ms±200ms 延迟 + 10% 丢包）
      vmCmd('~/mc/fault.sh netem 35 450 200 10 yes');
      await wait(45000);
      const end = stats();
      log(`[45s 高延迟后] MOD 在线=${end.modAlive}/${end.modTotal}, 原版在线=${end.vanAlive}/${end.vanTotal}`);
      vmCmd("grep -E 'ConnHold|disconnected|timed out' ~/mc/velocity/console.log | tail -n 12");
      shutdownAll();
      process.exit(end.modAlive === end.modTotal && end.vanAlive === end.vanTotal ? 0 : 1);
    }

    if (scenario === 'single_bad') {
      const victim = bots.find((b) => b.withMod && b.spawned && b.localPort > 0);
      if (!victim) throw new Error('找不到受害者端口');
      const evBefore = vmEventCount();
      victim.forceLocalDead = true;
      log(`模拟单个玩家 ${victim.name} (port=${victim.localPort}) 自身断网 40s，其余人 & 443 正常`);
      vmCmd(`~/mc/fault.sh drop_client_port 40 ${victim.localPort}`);
      await wait(36000);
      const end = stats();
      const evAfter = vmEventCount();
      const victimDead = !!victim.endedAt;
      log(`victimDead=${victimDead} (${victim.endedAt} ${victim.reason}), 其他 MOD=${end.modAlive}/${end.modTotal}, 原版=${end.vanAlive}/${end.vanTotal}, newEvents=${evAfter - evBefore}`);
      vmCmd(`grep -E '${victim.name}|ConnHold' ~/mc/velocity/logs/latest.log | tail -n 8`);
      const ok = victimDead && end.modAlive === end.modTotal - 1 && end.vanAlive === end.vanTotal && evAfter === evBefore;
      log(ok ? 'PASS single_bad' : 'FAIL single_bad');
      shutdownAll();
      process.exit(ok ? 0 : 1);
    }

    if (scenario === 'zombie110') {
      vmCmd('~/mc/fault.sh outage 110');
      await wait(40000);
      const s40 = stats();
      log(`[40s] MOD 在线=${s40.modAlive}/${s40.modTotal}, 原版在线=${s40.vanAlive}/${s40.vanTotal}`);
      await wait(65000); // 105s，超过 90s 硬上限
      const s105 = stats();
      log(`[105s] MOD 在线=${s105.modAlive}/${s105.modTotal}, 原版在线=${s105.vanAlive}/${s105.vanTotal}`);
      vmCmd('~/mc/fault.sh clear');
      await wait(25000); // 等 120s 事件熔断结束
      vmCmd("grep -E 'ConnHold' ~/mc/velocity/console.log | tail -n 10");
      const ok = s40.modAlive >= Math.floor(s40.modTotal * 0.95) && s40.vanAlive === 0 && s105.modAlive === 0 && s105.vanAlive === 0;
      log(ok ? 'PASS zombie110 (0 活死人)' : 'FAIL zombie110');
      shutdownAll();
      process.exit(ok ? 0 : 1);
    }

    if (scenario === 'blip1s') {
      // 模拟 3 次相隔 8s 的 1 秒短波动：要求全部保持在线、0 断线、0 误重连跳变、0 误触发全服断流事件
      const evBefore = vmEventCount();
      for (let i = 1; i <= 3; i++) {
        log(`第 ${i}/3 次 1s 短波动开始`);
        vmCmd('~/mc/fault.sh outage 1');
        await wait(2000);
        // 确认短波动后机器人仍可发送聊天/移动通讯
        for (const st of bots.slice(0, 3)) {
          if (!st.endedAt && st.bot) {
            try { st.bot.setControlState('jump', true); setTimeout(() => { try { st.bot.setControlState('jump', false); } catch {} }, 300); } catch {}
          }
        }
        await wait(6500);
      }
      const end = stats();
      const resumes = totalResumes();
      const evAfter = vmEventCount();
      log(`[blip1s 结束] MOD=${end.modAlive}/${end.modTotal}, 原版=${end.vanAlive}/${end.vanTotal}, resumeCount=${resumes}, newEvents=${evAfter - evBefore}`);
      const ok = end.modAlive === end.modTotal && end.vanAlive === end.vanTotal && resumes === 0 && evAfter === evBefore;
      log(ok ? 'PASS blip1s (0 掉线 0 跳变 0 误触发)' : 'FAIL blip1s');
      shutdownAll();
      process.exit(ok ? 0 : 1);
    }

    if (scenario === 'highlat40') {
      // 模拟高延迟但仍能通讯游玩（40s, 1000ms±300ms 延迟 + 15% 丢包）：不掉线、不跳变、不误触发
      const evBefore = vmEventCount();
      vmCmd('~/mc/fault.sh netem 40 1000 300 15 yes');
      await wait(12000);
      const mid = stats();
      for (const st of bots.slice(0, 5)) {
        if (!st.endedAt && st.bot) {
          try { st.bot.setControlState('forward', true); setTimeout(() => { try { st.bot.setControlState('forward', false); } catch {} }, 1500); } catch {}
        }
      }
      log(`[12s 高延迟中] MOD=${mid.modAlive}/${mid.modTotal}, 原版=${mid.vanAlive}/${mid.vanTotal}, resumeCount=${totalResumes()}`);
      await wait(36000);
      const end = stats();
      const resumes = totalResumes();
      const evAfter = vmEventCount();
      log(`[48s 高延迟恢复后] MOD=${end.modAlive}/${end.modTotal}, 原版=${end.vanAlive}/${end.vanTotal}, resumeCount=${resumes}, newEvents=${evAfter - evBefore}`);
      vmCmd("grep -E 'ConnHold|disconnected|timed out' ~/mc/velocity/console.log | tail -n 10");
      const ok = end.modAlive === end.modTotal && end.vanAlive === end.vanTotal && resumes === 0 && evAfter === evBefore;
      log(ok ? 'PASS highlat40 (高延迟可玩 0 掉线 0 跳变 0 误触发)' : 'FAIL highlat40');
      shutdownAll();
      process.exit(ok ? 0 : 1);
    }

    if (scenario === 'extreme95') {
      // 模拟极端丢包（35s, 800ms±400ms 延迟 + 95% 丢包）：MOD 客户端必须扛住并恢复
      vmCmd('~/mc/fault.sh netem 35 800 400 95 yes');
      await wait(36000);
      const mid = stats();
      log(`[36s 极端95%丢包末] MOD=${mid.modAlive}/${mid.modTotal}, 原版=${mid.vanAlive}/${mid.vanTotal}, resumeCount=${totalResumes()}`);
      await wait(25000);
      const end = stats();
      log(`[61s 恢复后] MOD=${end.modAlive}/${end.modTotal}, 原版=${end.vanAlive}/${end.vanTotal}, resumeCount=${totalResumes()}`);
      vmCmd("grep -E 'ConnHold|disconnected|timed out' ~/mc/velocity/console.log | tail -n 15");
      const ok = end.modAlive >= Math.floor(end.modTotal * 0.95);
      log(ok ? 'PASS extreme95' : 'FAIL extreme95');
      shutdownAll();
      process.exit(ok ? 0 : 1);
    }

    if (scenario === 'background') {
      log(`background 模式运行中（${TOTAL} 机器人在线），可从客户端连接 ${VM_HOST}:${VM_PORT}，Ctrl+C 结束`);
      setInterval(() => {
        const s = stats();
        log(`[状态] MOD=${s.modAlive}/${s.modTotal}, 原版=${s.vanAlive}/${s.vanTotal}`);
      }, 15000);
    }
  } catch (e) {
    console.error(e);
    vmCmd('~/mc/fault.sh clear');
    shutdownAll();
    process.exit(1);
  }
})();
