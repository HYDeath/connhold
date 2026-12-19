package io.github.hydeath.connhold.velocity;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.concurrent.ScheduledFuture;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 替换 Velocity 客户端连接上的 "read-timeout" 处理器。
 *
 * <p>没有断流事件时，行为与原版 ReadTimeoutHandler 一致：readTimeoutMs 内没有读到任何字节就触发
 * {@link ReadTimeoutException} 并关闭连接。只有 {@link NetworkMonitor#shouldHold} 为 true 时才推迟。
 *
 * <p>位于 pipeline 最前端（在解密之前），因此只有客户端真实发来的字节才会刷新计时；
 * 插件代答的 KeepAlive、服务端发出的数据都不会续命。
 */
final class PlayerGuard extends ChannelDuplexHandler {

    /** 静默多久才进入保持状态。 */
    private static final long HOLD_ENTER_NANOS = TimeUnit.SECONDS.toNanos(3);

    final UUID uuid;
    private final long readTimeoutNanos;
    private final NetworkMonitor monitor;
    private final HoldCoordinator coordinator;

    private volatile long lastReadNanos = System.nanoTime();
    private volatile boolean holding;
    private volatile boolean hasMod;
    private volatile boolean active = true;
    private volatile Channel channel;
    private volatile HoldSession session;
    private volatile ChannelHandlerContext ctx;
    private boolean swallowedWritability;
    private boolean fired;
    private ScheduledFuture<?> tick;

    PlayerGuard(UUID uuid, long readTimeoutMs, NetworkMonitor monitor, HoldCoordinator coordinator) {
        this.uuid = uuid;
        this.readTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(readTimeoutMs);
        this.monitor = monitor;
        this.coordinator = coordinator;
    }

    long lastReadNanos() {
        return lastReadNanos;
    }

    boolean isHolding() {
        return holding;
    }

    boolean hasMod() {
        return hasMod;
    }

    void markHasMod() {
        hasMod = true;
    }

    boolean isActive() {
        return active;
    }

    Channel channel() {
        return channel;
    }

    void attachSession(HoldSession session) {
        this.session = session;
    }

    void onSessionAlive() {
        lastReadNanos = System.nanoTime();
        ChannelHandlerContext c = this.ctx;
        if (holding && c != null && c.channel().isActive()) {
            endHold(c, true);
        }
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
        channel = ctx.channel();
        lastReadNanos = System.nanoTime();
        tick = ctx.executor().scheduleAtFixedRate(() -> check(ctx), 1, 1, TimeUnit.SECONDS);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        this.ctx = null;
        stop();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        stop();
        if (holding) {
            holding = false;
            coordinator.holdEnded(this, false);
        }
        super.channelInactive(ctx);
    }

    private void stop() {
        active = false;
        if (tick != null) {
            tick.cancel(false);
            tick = null;
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        lastReadNanos = System.nanoTime();
        if (holding) {
            endHold(ctx, true);
        }
        ctx.fireChannelRead(msg);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (holding) {
            // 保持期间不让 Velocity 因为客户端不可写而暂停读取后端，
            // 否则后端发出的 KeepAlive 读不到、代答失效。积压由内存预算兜底。
            swallowedWritability = true;
            return;
        }
        super.channelWritabilityChanged(ctx);
    }

    private void check(ChannelHandlerContext ctx) {
        if (fired || !ctx.channel().isActive()) {
            return;
        }
        long now = System.nanoTime();
        long idle = now - lastReadNanos;
        boolean should = monitor.shouldHold(this, now);

        if (!holding && should && idle >= HOLD_ENTER_NANOS) {
            holding = true;
            coordinator.holdStarted(this);
        } else if (holding && !should) {
            endHold(ctx, false);
        }

        HoldSession s = this.session;
        if (!should && s != null && !s.hasPhysical()) {
            fire(ctx);
            return;
        }

        if (holding) {
            long pending = pendingBytes(ctx.channel(), s);
            if (pending > coordinator.perPlayerLimit()) {
                endHold(ctx, false);
                fire(ctx);
            }
            return;
        }
        if (idle >= readTimeoutNanos) {
            fire(ctx);
        }
    }

    private void endHold(ChannelHandlerContext ctx, boolean recovered) {
        if (!holding) {
            return;
        }
        holding = false;
        coordinator.holdEnded(this, recovered);
        if (swallowedWritability) {
            swallowedWritability = false;
            // 让 Velocity 按当前可写状态重新同步后端读取
            ctx.fireChannelWritabilityChanged();
        }
    }

    /** 与 netty ReadTimeoutHandler 相同：抛出 ReadTimeoutException 并关闭连接。 */
    private void fire(ChannelHandlerContext ctx) {
        if (fired) {
            return;
        }
        fired = true;
        ctx.fireExceptionCaught(ReadTimeoutException.INSTANCE);
        ctx.close();
    }

    static long pendingBytes(Channel ch, HoldSession s) {
        ChannelOutboundBuffer ob = ch.unsafe().outboundBuffer();
        long obPending = ob == null ? 0 : ob.totalPendingWriteBytes();
        long ringPending = s == null ? 0 : s.bufferedBytes();
        return Math.max(obPending, ringPending);
    }
}
