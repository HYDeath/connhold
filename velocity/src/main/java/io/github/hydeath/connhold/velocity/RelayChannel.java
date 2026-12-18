package io.github.hydeath.connhold.velocity;

import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.util.ReferenceCountUtil;

import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;

/**
 * 绑定在玩家原始连接 EventLoop 上的持久虚拟通道。
 * Velocity 的 {@code MinecraftConnection} 持有该通道而非物理 SocketChannel，
 * 因此物理 TCP 在网络波动期间重置（ECONNRESET）并由 v2 {@code RESUME} 重连替换时，
 * 加密流状态、压缩状态与玩家在线会话保持完全连续。
 */
final class RelayChannel extends AbstractChannel {

    private static final ChannelMetadata METADATA = new ChannelMetadata(false);

    private final ChannelConfig config = new DefaultChannelConfig(this);
    private final SocketAddress localAddr;
    private final SocketAddress remoteAddr;
    private final EventLoop boundEventLoop;
    private volatile HoldSession session;
    private volatile boolean open = true;
    private volatile boolean active;

    RelayChannel(Channel physical) {
        super(physical.parent());
        this.localAddr = physical.localAddress();
        this.remoteAddr = physical.remoteAddress();
        this.boundEventLoop = physical.eventLoop();
    }

    void bindSession(HoldSession session) {
        this.session = session;
    }

    HoldSession session() {
        return session;
    }

    void markActiveAndFire() {
        if (!open || active) {
            return;
        }
        active = true;
        pipeline().fireChannelActive();
    }

    void deliverInbound(ByteBuf data) {
        if (!isActive()) {
            data.release();
            return;
        }
        pipeline().fireChannelRead(data);
        pipeline().fireChannelReadComplete();
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public boolean isActive() {
        return open && active;
    }

    @Override
    public ChannelMetadata metadata() {
        return METADATA;
    }

    @Override
    protected AbstractUnsafe newUnsafe() {
        return new RelayUnsafe();
    }

    @Override
    protected boolean isCompatible(EventLoop loop) {
        return loop == boundEventLoop;
    }

    @Override
    protected SocketAddress localAddress0() {
        return localAddr;
    }

    @Override
    protected SocketAddress remoteAddress0() {
        return remoteAddr;
    }

    @Override
    protected void doBind(SocketAddress localAddress) {
    }

    @Override
    protected void doDisconnect() {
        doClose();
    }

    @Override
    protected void doClose() {
        open = false;
        active = false;
        HoldSession s = this.session;
        if (s != null) {
            s.onRelayClosed();
        }
    }

    @Override
    protected void doBeginRead() {
        HoldSession s = this.session;
        if (s != null) {
            s.onRelayBeginRead();
        }
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) {
        HoldSession s = this.session;
        boolean wrote = false;
        for (;;) {
            Object msg = in.current();
            if (msg == null) {
                break;
            }
            if (!open || s == null) {
                in.remove(new ClosedChannelException());
                continue;
            }
            if (!(msg instanceof ByteBuf buf)) {
                in.remove(new UnsupportedOperationException("RelayChannel only supports ByteBuf"));
                continue;
            }
            int readable = buf.readableBytes();
            if (readable == 0) {
                in.remove();
                continue;
            }
            ByteBuf copy = buf.retainedDuplicate();
            boolean last = in.size() <= 1;
            s.onRelayOutbound(copy);
            if (last) {
                // 在 remove() 触发诸如 ChannelFutureListener.CLOSE 的回调前先刷出，避免踢人包未发先关
                s.flushPhysical();
                wrote = false;
            } else {
                wrote = true;
            }
            in.remove();
        }
        if (wrote && s != null) {
            s.flushPhysical();
        }
    }

    private final class RelayUnsafe extends AbstractUnsafe {
        @Override
        public void connect(SocketAddress remoteAddress, SocketAddress localAddress, ChannelPromise promise) {
            safeSetSuccess(promise);
        }
    }
}
