'use strict';
const net = require('net');

const MAGIC = Buffer.from([0x00, 0xfe, 0x43, 0x48, 0x4c, 0x44, 0x02, 0x00]); // \0\xFECHLD\2\0
const TYPE_DATA = 0x01;
const TYPE_ACK = 0x02;
const TYPE_RESUME = 0x03;
const TYPE_RESUME_OK = 0x04;
const TYPE_RESUME_ERR = 0x05;
const TYPE_SYN = 0x06;
const TYPE_CLOSE = 0x07;

const MAX_BUFFER_BYTES = 4 * 1024 * 1024;
const ACK_BATCH_BYTES = 32 * 1024;

class SendRing {
  constructor() {
    this.chunks = [];
    this.baseSeq = 0n;
    this.nextSeq = 0n;
    this.bufferedBytes = 0;
  }

  append(buf) {
    if (!buf.length) return true;
    if (this.bufferedBytes + buf.length > MAX_BUFFER_BYTES) return false;
    this.chunks.push({ start: this.nextSeq, data: buf });
    this.nextSeq += BigInt(buf.length);
    this.bufferedBytes += buf.length;
    return true;
  }

  ack(ackSeq) {
    const target = ackSeq < this.nextSeq ? ackSeq : this.nextSeq;
    if (target <= this.baseSeq) return;
    while (this.chunks.length > 0) {
      const head = this.chunks[0];
      const end = head.start + BigInt(head.data.length);
      if (end <= target) {
        this.chunks.shift();
        this.bufferedBytes -= head.data.length;
      } else {
        break;
      }
    }
    this.baseSeq = target;
  }

  replayFrom(fromSeq, sink) {
    if (fromSeq < this.baseSeq || fromSeq > this.nextSeq) return false;
    for (const c of this.chunks) {
      const end = c.start + BigInt(c.data.length);
      if (end <= fromSeq) continue;
      const off = fromSeq > c.start ? Number(fromSeq - c.start) : 0;
      const slice = off > 0 ? c.data.subarray(off) : c.data;
      if (slice.length > 0) sink(slice);
    }
    return true;
  }

  clear() {
    this.chunks.length = 0;
    this.bufferedBytes = 0;
  }
}

function encodeDataFrame(ackSeq, payload) {
  const hdr = Buffer.allocUnsafe(13);
  hdr[0] = TYPE_DATA;
  hdr.writeBigUInt64BE(ackSeq, 1);
  hdr.writeInt32BE(payload.length, 9);
  return Buffer.concat([hdr, payload]);
}

function encodeAckFrame(ackSeq) {
  const b = Buffer.allocUnsafe(9);
  b[0] = TYPE_ACK;
  b.writeBigUInt64BE(ackSeq, 1);
  return b;
}

class BotV2Bridge {
  constructor(realHost, realPort, getLocalNetDead, onFatal) {
    this.realHost = realHost;
    this.realPort = realPort;
    this.getLocalNetDead = getLocalNetDead || (() => false);
    this.onFatal = onFatal || (() => {});

    this.server = null;
    this.localSock = null;
    this.remoteSock = null;
    this.candidateSock = null;
    this.framed = false;
    this.closed = false;

    this.sessionId = null; // Buffer(8)
    this.token = null; // Buffer(16)
    this.holdMs = 90000;
    this.sendRing = new SendRing();
    this.serverBytesRecv = 0n;
    this.unackedRecv = 0;
    this.lastRemoteReadAt = Date.now();
    this.lastClientSendAt = Date.now();
    this.outageStartedAt = 0;
    this.redialTimer = null;
    this.tickTimer = null;
    this.resumeCount = 0;
  }

  listen() {
    return new Promise((resolve, reject) => {
      this.server = net.createServer((sock) => this.onLocalAccepted(sock));
      this.server.once('error', reject);
      this.server.listen(0, '127.0.0.1', () => {
        resolve(this.server.address().port);
      });
    });
  }

  onLocalAccepted(sock) {
    if (this.localSock || this.closed) {
      sock.destroy();
      return;
    }
    this.localSock = sock;
    sock.setNoDelay(true);
    try { this.server.close(); } catch {}
    this.server = null;

    sock.pause();
    const remote = net.createConnection({ host: this.realHost, port: this.realPort });
    remote.setNoDelay(true);
    remote.once('connect', () => {
      if (this.closed) {
        remote.destroy();
        return;
      }
      this.remoteSock = remote;
      this.lastRemoteReadAt = Date.now();
      this.attachRemoteHandlers(remote, false, 0n);
      sock.resume();
    });
    remote.once('error', () => {
      if (!this.remoteSock && !this.closed) this.closeAll();
    });

    sock.on('data', (chunk) => {
      if (this.closed) return;
      this.lastClientSendAt = Date.now();
      if (!this.framed) {
        if (this.remoteSock && !this.remoteSock.destroyed) {
          this.remoteSock.write(chunk);
        }
        return;
      }
      if (!this.sendRing.append(chunk)) {
        this.closeAll();
        return;
      }
      if (this.remoteSock && !this.remoteSock.destroyed && this.remoteSock.writable) {
        this.remoteSock.write(encodeDataFrame(this.serverBytesRecv, chunk));
        this.unackedRecv = 0;
      }
    });

    sock.on('close', () => this.shutdownByClient('local_close'));
    sock.on('error', () => this.shutdownByClient('local_error'));
  }

  configureSession(sessionIdBuf, tokenBuf, holdSeconds) {
    this.sessionId = Buffer.from(sessionIdBuf);
    this.token = Buffer.from(tokenBuf);
    this.holdMs = Math.max(31000, holdSeconds * 1000);
  }

  isOfflineHolding() {
    return this.framed && !this.closed
      && (!this.remoteSock || this.remoteSock.destroyed || Date.now() - this.lastRemoteReadAt >= 3000);
  }

  switchToFramedAndSendSyn(onSynFlushed) {
    if (this.closed || this.framed || !this.sessionId || !this.remoteSock || this.remoteSock.destroyed) {
      if (onSynFlushed) onSynFlushed();
      return;
    }
    this.framed = true;
    this.sendRing.clear();
    this.serverBytesRecv = 0n;
    this.unackedRecv = 0;
    this.lastRemoteReadAt = Date.now();

    const syn = Buffer.allocUnsafe(9);
    syn[0] = TYPE_SYN;
    this.sessionId.copy(syn, 1, 0, 8);
    this.remoteSock.write(syn, () => {
      if (onSynFlushed) onSynFlushed();
    });

    this.tickTimer = setInterval(() => this.onTick(), 1000);
  }

  onTick() {
    if (this.closed || !this.framed) return;
    const now = Date.now();
    if (this.remoteSock && !this.remoteSock.destroyed && this.unackedRecv > 0) {
      this.remoteSock.write(encodeAckFrame(this.serverBytesRecv));
      this.unackedRecv = 0;
    }
    if (!this.getLocalNetDead() && now - this.lastRemoteReadAt >= 10000
        && !this.candidateSock && !this.redialTimer) {
      if (this.outageStartedAt === 0) this.outageStartedAt = this.lastRemoteReadAt;
      this.scheduleRedial(0);
    }
  }

  scheduleRedial(delayMs) {
    if (this.closed || !this.framed || this.redialTimer) return;
    this.redialTimer = setTimeout(() => {
      this.redialTimer = null;
      this.attemptResume();
    }, delayMs);
  }

  attemptResume() {
    if (this.closed || !this.framed) return;
    if (Date.now() - this.outageStartedAt > this.holdMs + 3000) {
      this.closeAll();
      return;
    }
    if (this.getLocalNetDead()) {
      this.scheduleRedial(1200);
      return;
    }
    if (this.candidateSock && !this.candidateSock.destroyed) return;

    const snapshotAck = this.serverBytesRecv;
    const cand = net.createConnection({ host: this.realHost, port: this.realPort });
    cand.setNoDelay(true);
    this.candidateSock = cand;

    const connTimeout = setTimeout(() => {
      try { cand.destroy(); } catch {}
    }, 3500);

    cand.once('connect', () => {
      clearTimeout(connTimeout);
      if (this.closed) { cand.destroy(); return; }
      this.attachRemoteHandlers(cand, true, snapshotAck);
      const req = Buffer.allocUnsafe(8 + 1 + 8 + 16 + 8);
      MAGIC.copy(req, 0);
      req[8] = TYPE_RESUME;
      this.sessionId.copy(req, 9, 0, 8);
      this.token.copy(req, 17, 0, 16);
      req.writeBigUInt64BE(snapshotAck, 33);
      cand.write(req);
      const ackTimeout = setTimeout(() => {
        if (this.candidateSock === cand && !cand.destroyed) {
          try { cand.destroy(); } catch {}
        }
      }, 4000);
      cand.once('close', () => clearTimeout(ackTimeout));
    });

    cand.once('error', () => {
      clearTimeout(connTimeout);
    });

    cand.once('close', () => {
      clearTimeout(connTimeout);
      if (this.candidateSock === cand) this.candidateSock = null;
      if (!this.closed && this.framed && (!this.remoteSock || this.remoteSock.destroyed
          || Date.now() - this.lastRemoteReadAt >= 10000)) {
        this.scheduleRedial(1200);
      }
    });
  }

  attachRemoteHandlers(sock, waitingResumeAck, resumeAtSeq) {
    let rx = Buffer.alloc(0);
    let replayPos = resumeAtSeq;
    let isWaiting = waitingResumeAck;

    sock.on('data', (chunk) => {
      if (this.closed) return;
      if (!this.framed && !isWaiting) {
        if (sock !== this.remoteSock) return;
        this.lastRemoteReadAt = Date.now();
        if (this.localSock && !this.localSock.destroyed) this.localSock.write(chunk);
        return;
      }

      rx = rx.length === 0 ? chunk : Buffer.concat([rx, chunk]);
      let off = 0;

      while (off < rx.length) {
        const type = rx[off];
        if (isWaiting) {
          if (type === TYPE_RESUME_OK) {
            if (rx.length - off < 9) break;
            const serverAck = rx.readBigUInt64BE(off + 1);
            off += 9;
            isWaiting = false;
            replayPos = resumeAtSeq;
            if (!this.onResumeSuccess(sock, serverAck)) return;
            continue;
          }
          if (type === TYPE_RESUME_ERR) {
            if (rx.length - off < 2) break;
            const errCode = rx[off + 1];
            off += 2;
            if (errCode === 3 && this.serverBytesRecv > resumeAtSeq) {
              if (this.candidateSock === sock) this.candidateSock = null;
              sock.destroy();
              if (!this.remoteSock || this.remoteSock.destroyed) {
                this.scheduleRedial(0);
              }
              return;
            }
            this.onFatal('resume_err_' + errCode);
            this.closeAll('resume_err_' + errCode);
            return;
          }
          sock.destroy();
          return;
        }

        if (sock !== this.remoteSock) {
          sock.destroy();
          return;
        }

        if (type === TYPE_DATA) {
          if (rx.length - off < 13) break;
          const ack = rx.readBigUInt64BE(off + 1);
          const len = rx.readInt32BE(off + 9);
          if (len <= 0 || len > 2 * 1024 * 1024) {
            sock.destroy();
            return;
          }
          if (rx.length - off < 13 + len) break;
          const payload = rx.subarray(off + 13, off + 13 + len);
          off += 13 + len;

          this.lastRemoteReadAt = Date.now();
          this.outageStartedAt = 0;
          this.sendRing.ack(ack);

          if (replayPos < this.serverBytesRecv) {
            const overlap = Number(this.serverBytesRecv - replayPos);
            replayPos += BigInt(len);
            if (overlap < len) {
              const netSlice = payload.subarray(overlap);
              this.serverBytesRecv += BigInt(netSlice.length);
              this.unackedRecv += netSlice.length;
              if (this.localSock && !this.localSock.destroyed) this.localSock.write(netSlice);
            }
          } else {
            replayPos += BigInt(len);
            this.serverBytesRecv += BigInt(len);
            this.unackedRecv += len;
            if (this.localSock && !this.localSock.destroyed) this.localSock.write(payload);
          }

          if (this.unackedRecv >= ACK_BATCH_BYTES) {
            sock.write(encodeAckFrame(this.serverBytesRecv));
            this.unackedRecv = 0;
          }
        } else if (type === TYPE_ACK) {
          if (rx.length - off < 9) break;
          const ack = rx.readBigUInt64BE(off + 1);
          off += 9;
          this.lastRemoteReadAt = Date.now();
          this.outageStartedAt = 0;
          this.sendRing.ack(ack);
        } else {
          sock.destroy();
          return;
        }
      }

      rx = off === 0 ? rx : (off >= rx.length ? Buffer.alloc(0) : Buffer.from(rx.subarray(off)));
    });

    if (!waitingResumeAck) {
      sock.on('close', () => {
        if (sock !== this.remoteSock) return;
        this.remoteSock = null;
        if (this.closed) return;
        if (!this.framed) {
          this.closeAll();
          return;
        }
        if (this.outageStartedAt === 0) this.outageStartedAt = Date.now();
        this.scheduleRedial(0);
      });
      sock.on('error', () => {
        try { sock.destroy(); } catch {}
      });
    }
  }

  onResumeSuccess(sock, serverAck) {
    if (this.closed) { sock.destroy(); return false; }
    if (serverAck < this.sendRing.baseSeq || serverAck > this.sendRing.nextSeq) {
      this.onFatal('replay_out_of_window');
      this.closeAll();
      return false;
    }
    const prev = this.remoteSock;
    this.remoteSock = sock;
    if (this.candidateSock === sock) this.candidateSock = null;
    if (prev && prev !== sock) {
      try { prev.destroy(); } catch {}
    }
    if (this.redialTimer) {
      clearTimeout(this.redialTimer);
      this.redialTimer = null;
    }
    this.outageStartedAt = 0;
    this.lastRemoteReadAt = Date.now();
    this.resumeCount++;

    // 重新绑定普通 close 监听，接替原 remoteSock 角色
    sock.on('close', () => {
      if (sock !== this.remoteSock) return;
      this.remoteSock = null;
      if (this.closed || !this.framed) {
        if (!this.closed) this.closeAll();
        return;
      }
      if (this.outageStartedAt === 0) this.outageStartedAt = Date.now();
      this.scheduleRedial(0);
    });

    this.sendRing.ack(serverAck);
    this.sendRing.replayFrom(serverAck, (slice) => {
      sock.write(encodeDataFrame(this.serverBytesRecv, slice));
    });
    this.unackedRecv = 0;
    return true;
  }

  shutdownByClient(why) {
    if (this.closed) return;
    if (why && !this.closeReason) this.closeReason = why;
    if (this.remoteSock && !this.remoteSock.destroyed && this.framed) {
      try {
        this.remoteSock.write(Buffer.from([TYPE_CLOSE]), () => this.closeAll(why));
        return;
      } catch {}
    }
    this.closeAll(why);
  }

  closeAll(why) {
    if (this.closed) return;
    if (why && !this.closeReason) this.closeReason = why;
    this.closed = true;
    if (this.tickTimer) { clearInterval(this.tickTimer); this.tickTimer = null; }
    if (this.redialTimer) { clearTimeout(this.redialTimer); this.redialTimer = null; }
    if (this.server) { try { this.server.close(); } catch {} this.server = null; }
    if (this.candidateSock) { try { this.candidateSock.destroy(); } catch {} this.candidateSock = null; }
    if (this.remoteSock) { try { this.remoteSock.destroy(); } catch {} this.remoteSock = null; }
    if (this.localSock) { try { this.localSock.destroy(); } catch {} this.localSock = null; }
    this.sendRing.clear();
  }
}

module.exports = { BotV2Bridge };
