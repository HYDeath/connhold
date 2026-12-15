package io.github.hydeath.connhold.velocity;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * 装在后端连接上（minecraft-decoder 之后）。
 * 只在 {@link #intercepting} 为 true 且玩家处于活跃状态时，
 * 用相同 ID 直接回复后端发来的 KeepAlive 并吞掉该包；其余时候原样放行。
 *
 * <p>之所以用独立标志而非直接读 PlayerGuard.holding：必须由 backend eventLoop
 * 先按顺序排空 Velocity pendingPings 里的旧 KeepAlive，然后再打开本标志，
 * 避免新 KeepAlive 抢在旧 KeepAlive 之前回复，触发 Paper/Folia 的 out-of-order 踢出。
 */
final class BackendKeepAliveInterceptor extends ChannelInboundHandlerAdapter {

    private final PlayerGuard guard;
    private volatile boolean intercepting;

    BackendKeepAliveInterceptor(PlayerGuard guard) {
        this.guard = guard;
    }

    PlayerGuard guard() {
        return guard;
    }

    void setIntercepting(boolean intercepting) {
        this.intercepting = intercepting;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (intercepting && guard.isActive() && VelocityInternals.isKeepAlive(msg)) {
            long id = VelocityInternals.keepAliveId(msg);
            ctx.channel().writeAndFlush(VelocityInternals.newKeepAlive(msg.getClass().getClassLoader(), id));
            return;
        }
        ctx.fireChannelRead(msg);
    }
}
