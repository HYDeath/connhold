// 把本地 HTTP /outage?sec=N 和 /restore 转成虚拟机内的 ~/mc/fault.sh 调用，供 Client GameTest 联动真断网测试
'use strict';
const http = require('http');
const cp = require('child_process');

const VM = process.env.VM_HOST || '192.168.227.50';
const KEY = process.env.VM_KEY || 'E:/虚拟机/ConnHold-TestVM/vm_key';
const PORT = +(process.env.BRIDGE_PORT || 25679);

function runVm(cmd) {
  const r = cp.spawnSync('ssh', ['-i', KEY, '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes', 'connhold@' + VM, cmd], { encoding: 'utf8' });
  console.log('[VM]', cmd, '->', (r.stdout || r.stderr || '').trim());
  return { ok: r.status === 0, out: (r.stdout || '').trim() };
}

http.createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  if (u.pathname === '/outage') {
    const sec = Math.max(1, Math.min(120, +(u.searchParams.get('sec') || 35) || 35));
    res.end(JSON.stringify(runVm(`~/mc/fault.sh outage ${sec}`)));
  } else if (u.pathname === '/netem') {
    const sec = Math.max(1, Math.min(120, +(u.searchParams.get('sec') || 35) || 35));
    const delay = +(u.searchParams.get('delay') || 600);
    const jitter = +(u.searchParams.get('jitter') || 300);
    const loss = +(u.searchParams.get('loss') || 85);
    res.end(JSON.stringify(runVm(`~/mc/fault.sh netem ${sec} ${delay} ${jitter} ${loss} yes`)));
  } else if (u.pathname === '/restore') {
    res.end(JSON.stringify(runVm('~/mc/fault.sh clear')));
  } else {
    res.end(JSON.stringify({ ok: true }));
  }
}).listen(PORT, '127.0.0.1', () => {
  console.log(`VM fault bridge listening on http://127.0.0.1:${PORT} -> ${VM}`);
});
