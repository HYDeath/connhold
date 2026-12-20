package io.github.hydeath.connhold.velocity;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.EventLoop;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

/**
 * 单个玩家的可恢复传输会话（绑定在 {@link RelayChannel} 的 EventLoop 上串行推进状态）。
 * 未升级时（vanilla / v1 客户端）完全直通，升级到 v2 后才启用帧号、重放环与断线续传。
 */
final class HoldSession {

    static final byte TYPE_DATA = 0x01;
    static final byte TYPE_ACK = 0x02;
    static final byte TYPE_RESUME = 0x03;
    static final byte TYPE_RESUME_OK = 0x04;
    static final byte TYPE_RESUME_ERR = 0x05;
    static final byte TYPE_SYN = 0x06;
    static final byte TYPE_CLOSE = 0x07;

    private static final int ACK_BATCH_BYTES = 32 * 1024;
    private static final int SYN_TIMEOUT_SEC = 5;

    enum Mode {
        RAW,
        AWAITING_SYN,
        FRAMED,
        CLOSED
    }

    private final RelayChannel relay;
    private final SessionRegistry registry;
    private final NetworkMonitor monitor;
    private final HoldCoordinator coordinator;
    private final Logger log;

    private final SendRing sendRing = new SendRing();
    private final Queue<ByteBuf> preUpgradeQueue = new ArrayDeque<>();

    private volatile Channel physical;
    private volatile ConnHoldChannelInitializer.PhysicalHandler physicalHandler;
    private volatile PlayerGuard guard;
    private volatile boolean modClient;
    private volatile Mode mode = Mode.RAW;

    private long sessionId;
    private byte[] token;
    private long clientBytesReceived;
    private long unackedRecvBytes;
    private ScheduledFuture<?> synTimeoutFuture;
    private ScheduledFuture<?> idleAckFuture;

    HoldSession(RelayChannel relay,
                Channel initialPhysical,
                ConnHoldChannelInitializer.PhysicalHandler initialHandler,
                SessionRegistry registry,
                NetworkMonitor monitor,
                HoldCoordinator coordinator,
                Logger log) {
        this.relay = relay;
        this.physical = initialPhysical;
        this.physicalHandler = initialHandler;
        this.registry = registry;
        this.monitor = monitor;
        this.coordinator = coordinator;
        this.log = log;
    }

    EventLoop eventLoop() {
        return relay.eventLoop();
    }

    RelayChannel relay() {
        return relay;
    }

    void attachGuard(PlayerGuard guard) {
        this.guard = guard;
        if (guard != null) {
            guard.attachSession(this);
            if (modClient) {
                guard.markHasMod();
            }
        }
    }

    void markModClient() {
        this.modClient = true;
        PlayerGuard g = this.guard;
        if (g != null) {
            g.markHasMod();
        }
    }

    void assignCredentials(long sessionId, byte[] token) {
        this.sessionId = sessionId;
        this.token = token;
    }

    long sessionId() {
        return sessionId;
    }

    byte[] token() {
        return token;
    }

    boolean isResumable() {
        return mode == Mode.FRAMED && relay.isActive() && sessionId != 0 && token != null;
    }

    boolean hasPhysical() {
        Channel ch = this.physical;
        return ch != null && ch.isActive();
    }

    long bufferedBytes() {
        return sendRing.bufferedBytes();
    }

    /** 检查无物理连接时是否仍允许保持；超限则立刻关闭会话，防止活死人。 */
    void checkDetachedHoldExpiry() {
        relay.eventLoop().execute(() -> {
            if (mode == Mode.CLOSED || !relay.isActive()) {
                return;
            }
            if (physical == null) {
                PlayerGuard g = this.guard;
                if (g == null || !monitor.shouldHold(g)) {
                    closeFromTimeoutOrError("断流保持已到期，释放离线会话");
                }
            }
        });
    }

    void onRelayBeginRead() {
        Channel ch = this.physical;
        if (ch != null && ch.isActive() && mode == Mode.RAW) {
            ch.config().setAutoRead(true);
        }
    }

    void onPhysicalWritabilityChanged(Channel src) {
        if (src == this.physical && relay.isActive() && mode == Mode.RAW) {
            relay.pipeline().fireChannelWritabilityChanged();
        }
    }

    void onRawInbound(Channel src, ByteBuf buf) {
        if (src != this.physical || mode != Mode.RAW || !relay.isActive()) {
            buf.release();
            return;
        }
        relay.deliverInbound(buf);
    }

    void enterAwaitingSyn() {
        if (mode != Mode.RAW || !relay.isActive()) {
            return;
        }
        mode = Mode.AWAITING_SYN;
        ConnHoldChannelInitializer.PhysicalHandler h = this.physicalHandler;
        if (h != null) {
            h.enableFramed(true);
        }
        synTimeoutFuture = relay.eventLoop().schedule(() -> {
            if (mode == Mode.AWAITING_SYN && relay.isActive()) {
                closeFromTimeoutOrError("v2 升级握手超时");
            }
        }, SYN_TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    void onFramedSyn(Channel src, long synSessionId) {
        if (src != this.physical || mode != Mode.AWAITING_SYN || synSessionId != this.sessionId) {
            if (src == this.physical) {
                closeFromTimeoutOrError("v2 SYN 会话不匹配");
            }
            return;
        }
        if (synTimeoutFuture != null) {
            synTimeoutFuture.cancel(false);
            synTimeoutFuture = null;
        }
        mode = Mode.FRAMED;
        idleAckFuture = relay.eventLoop().scheduleAtFixedRate(this::sendPeriodicAck, 1, 1, TimeUnit.SECONDS);

        while (!preUpgradeQueue.isEmpty()) {
            ByteBuf queued = preUpgradeQueue.poll();
            sendFramedOutbound(queued);
        }
        flushPhysical();
    }

    void onFramedData(Channel src, long peerAck, ByteBuf payload) {
        if (src != this.physical || mode != Mode.FRAMED || !relay.isActive()) {
            payload.release();
            return;
        }
        sendRing.ack(peerAck);
        int len = payload.readableBytes();
        clientBytesReceived += len;
        unackedRecvBytes += len;
        relay.deliverInbound(payload);

        if (unackedRecvBytes >= ACK_BATCH_BYTES) {
            writeAckFrame(src, clientBytesReceived);
            unackedRecvBytes = 0;
        }
    }

    void onFramedAck(Channel src, long peerAck) {
        if (src != this.physical || mode != Mode.FRAMED || !relay.isActive()) {
            return;
        }
        sendRing.ack(peerAck);
        PlayerGuard g = this.guard;
        if (g != null) {
            g.onSessionAlive();
        }
    }

    void onFramedClose(Channel src) {
        if (src != this.physical || mode == Mode.CLOSED) {
            return;
        }
        closeFromTimeoutOrError(null);
    }

    void onPhysicalInactive(Channel dead) {
        if (dead != this.physical || mode == Mode.CLOSED) {
            return;
        }
        this.physical = null;
        this.physicalHandler = null;

        if (mode != Mode.FRAMED) {
            closeFromTimeoutOrError(null);
            return;
        }
        PlayerGuard g = this.guard;
        if (g == null || !monitor.shouldHold(g)) {
            closeFromTimeoutOrError(null);
        }
    }

    void attachResumedPhysical(Channel newTcp, ConnHoldChannelInitializer.PhysicalHandler newHandler,
                               long clientAck, ByteBuf leftover) {
        if (!isResumable() || !newTcp.isActive()) {
            if (leftover != null) {
                leftover.release();
            }
            writeErrAndClose(newTcp, (byte) 2);
            return;
        }

        // 先校验 clientAck 是否落在重放窗内，不破坏当前状态
        if (clientAck < sendRing.baseSeq() || clientAck > sendRing.nextSeq()) {
            if (leftover != null) {
                leftover.release();
            }
            writeErrAndClose(newTcp, (byte) 3);
            return;
        }

        Channel old = this.physical;
        this.physical = newTcp;
        this.physicalHandler = newHandler;
        if (old != null && old != newTcp) {
            old.close();
        }

        long serverAck = this.clientBytesReceived;
        Runnable installAndAck = () -> {
            if (newTcp != this.physical || !newTcp.isActive()) {
                relay.eventLoop().execute(() -> onPhysicalInactive(newTcp));
                return;
            }
            newTcp.pipeline().replace(ConnHoldChannelInitializer.RESUME_HANDLER,
                    ConnHoldChannelInitializer.PHYSICAL_HANDLER, newHandler);

            // 写回 FRAME_RESUME_OK(serverAck)
            ByteBuf ok = newTcp.alloc().buffer(9);
            ok.writeByte(TYPE_RESUME_OK);
            ok.writeLong(serverAck);
            newTcp.write(ok);
            newTcp.flush();
        };
        if (newTcp.eventLoop().inEventLoop()) {
            installAndAck.run();
        } else {
            newTcp.eventLoop().execute(installAndAck);
        }

        // 在 relay.eventLoop() 按当前 SendRing 内容生成重放帧并发送给新物理连接（严格排在 TYPE_RESUME_OK 之后）
        sendRing.replayFrom(clientAck, relay.alloc(), slice -> {
            writeFrameTo(newTcp, clientBytesReceived, slice);
        });
        unackedRecvBytes = 0;
        flushPhysical();

        // 等重放帧刷出后再开启读取并消化 leftover，避免新上行包引发的回复插队到重放数据之前
        newTcp.eventLoop().execute(() -> {
            if (newTcp != this.physical || !newTcp.isActive()) {
                if (leftover != null) {
                    leftover.release();
                }
                return;
            }
            newTcp.config().setAutoRead(true);
            if (leftover != null && leftover.isReadable()) {
                try {
                    newHandler.channelRead(newTcp.pipeline().context(newHandler), leftover);
                } catch (Exception e) {
                    leftover.release();
                }
            } else if (leftover != null) {
                leftover.release();
            }
        });

        PlayerGuard g = this.guard;
        if (g != null) {
            g.onSessionAlive();
        }
    }

    void onRelayOutbound(ByteBuf buf) {
        if (mode == Mode.CLOSED || !relay.isActive()) {
            buf.release();
            return;
        }
        if (mode == Mode.RAW) {
            Channel ch = this.physical;
            if (ch != null && ch.isActive()) {
                writeRawTo(ch, buf);
            } else {
                buf.release();
            }
            return;
        }
        if (mode == Mode.AWAITING_SYN) {
            preUpgradeQueue.add(buf);
            return;
        }
        // FRAMED
        sendFramedOutbound(buf);
    }

    private void sendFramedOutbound(ByteBuf buf) {
        int len = buf.readableBytes();
        if (len == 0) {
            buf.release();
            return;
        }
        byte[] bytes = new byte[len];
        buf.readBytes(bytes);
        buf.release();

        long limit = Math.max(coordinator.perPlayerLimit(), 512 * 1024L);
        if (!sendRing.append(bytes, limit)) {
            closeFromTimeoutOrError("断流缓存超出单人上限");
            return;
        }
        Channel ch = this.physical;
        if (ch != null && ch.isActive()) {
            ByteBuf out = relay.alloc().buffer(len);
            out.writeBytes(bytes);
            writeFrameTo(ch, clientBytesReceived, out);
            unackedRecvBytes = 0;
        }
    }

    void flushPhysical() {
        Channel ch = this.physical;
        if (ch == null || !ch.isActive()) {
            return;
        }
        if (ch.eventLoop().inEventLoop()) {
            ch.flush();
        } else {
            ch.eventLoop().execute(ch::flush);
        }
    }

    void onRelayClosed() {
        if (mode == Mode.CLOSED) {
            return;
        }
        mode = Mode.CLOSED;
        cleanupTimersAndBuffers();
        Channel ch = this.physical;
        this.physical = null;
        this.physicalHandler = null;
        if (ch != null) {
            closePhysicalGracefully(ch);
        }
    }

    private void closeFromTimeoutOrError(String reason) {
        if (reason != null) {
            log.debug("[ConnHold] 会话 {} 结束：{}", sessionId, reason);
        }
        if (relay.isOpen()) {
            relay.close();
        } else {
            onRelayClosed();
        }
    }

    private void cleanupTimersAndBuffers() {
        if (sessionId != 0) {
            registry.remove(sessionId, this);
        }
        if (synTimeoutFuture != null) {
            synTimeoutFuture.cancel(false);
            synTimeoutFuture = null;
        }
        if (idleAckFuture != null) {
            idleAckFuture.cancel(false);
            idleAckFuture = null;
        }
        while (!preUpgradeQueue.isEmpty()) {
            preUpgradeQueue.poll().release();
        }
        sendRing.clear();
    }

    private void sendPeriodicAck() {
        if (mode != Mode.FRAMED || !relay.isActive()) {
            return;
        }
        Channel ch = this.physical;
        if (ch != null && ch.isActive() && unackedRecvBytes > 0) {
            writeAckFrame(ch, clientBytesReceived);
            unackedRecvBytes = 0;
        }
    }

    private static void writeRawTo(Channel ch, ByteBuf buf) {
        if (ch.eventLoop().inEventLoop()) {
            ch.write(buf, ch.voidPromise());
        } else {
            ch.eventLoop().execute(() -> {
                if (ch.isActive()) {
                    ch.write(buf, ch.voidPromise());
                } else {
                    buf.release();
                }
            });
        }
    }

    private static void writeFrameTo(Channel ch, long ack, ByteBuf payload) {
        int len = payload.readableBytes();
        if (len == 0) {
            payload.release();
            return;
        }
        if (ch.eventLoop().inEventLoop()) {
            ByteBuf hdr = ch.alloc().buffer(13);
            hdr.writeByte(TYPE_DATA);
            hdr.writeLong(ack);
            hdr.writeInt(len);
            ch.write(hdr, ch.voidPromise());
            ch.write(payload, ch.voidPromise());
        } else {
            ch.eventLoop().execute(() -> {
                if (!ch.isActive()) {
                    payload.release();
                    return;
                }
                ByteBuf hdr = ch.alloc().buffer(13);
                hdr.writeByte(TYPE_DATA);
                hdr.writeLong(ack);
                hdr.writeInt(len);
                ch.write(hdr, ch.voidPromise());
                ch.write(payload, ch.voidPromise());
            });
        }
    }

    private static void writeAckFrame(Channel ch, long ack) {
        if (ch.eventLoop().inEventLoop()) {
            ByteBuf b = ch.alloc().buffer(9);
            b.writeByte(TYPE_ACK);
            b.writeLong(ack);
            ch.writeAndFlush(b, ch.voidPromise());
        } else {
            ch.eventLoop().execute(() -> {
                if (!ch.isActive()) {
                    return;
                }
                ByteBuf b = ch.alloc().buffer(9);
                b.writeByte(TYPE_ACK);
                b.writeLong(ack);
                ch.writeAndFlush(b, ch.voidPromise());
            });
        }
    }

    private static void closePhysicalGracefully(Channel ch) {
        if (ch.eventLoop().inEventLoop()) {
            if (ch.isActive()) {
                ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            } else {
                ch.close();
            }
        } else {
            ch.eventLoop().execute(() -> {
                if (ch.isActive()) {
                    ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
                } else {
                    ch.close();
                }
            });
        }
    }

    static void writeErrAndClose(Channel ch, byte reason) {
        Runnable task = () -> {
            if (ch.isActive()) {
                ByteBuf b = ch.alloc().buffer(2);
                b.writeByte(TYPE_RESUME_ERR);
                b.writeByte(reason);
                ch.writeAndFlush(b).addListener(ChannelFutureListener.CLOSE);
            } else {
                ch.close();
            }
        };
        if (ch.eventLoop().inEventLoop()) {
            task.run();
        } else {
            ch.eventLoop().execute(task);
        }
    }
}
