package io.github.hydeath.connhold.velocity;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * 装在后端连接上（minecraft-decoder 之后）。只在对应玩家处于保持状态时，
 * 用相同 ID 直接回复后端发来的 KeepAlive 并吞掉该包；其余时候原样放行。
 */
final class BackendKeepAliveInterceptor extends ChannelInboundHandlerAdapter {

    private final PlayerGuard guard;

    BackendKeepAliveInterceptor(PlayerGuard guard) {
        this.guard = guard;
    }

    PlayerGuard guard() {
        return guard;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (guard.isHolding() && guard.isActive() && VelocityInternals.isKeepAlive(msg)) {
            long id = VelocityInternals.keepAliveId(msg);
            ctx.channel().writeAndFlush(VelocityInternals.newKeepAlive(msg.getClass().getClassLoader(), id));
            return;
        }
        ctx.fireChannelRead(msg);
    }
}
