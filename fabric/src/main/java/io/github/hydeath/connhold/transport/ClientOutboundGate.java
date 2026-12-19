package io.github.hydeath.connhold.transport;

import io.github.hydeath.connhold.net.UpgradeReqPayload;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

/**
 * 位于 MC Connection {@code packet_handler} 之前的出站闸门：
 * 1. v2 升级瞬间短暂缓冲后续包，保证生流向帧流切换零竞态；
 * 2. 断流离线保持期间将高频移动/TickEnd 节流至 4 pps，避免恢复重放瞬间触发服务端超频踢人。
 */
public final class ClientOutboundGate extends ChannelOutboundHandlerAdapter {

	private static final long OFFLINE_MOVE_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(500L);

	private record Pending(Object msg, ChannelPromise promise) {
	}

	private final Queue<Pending> queue = new ArrayDeque<>();
	private final LoopbackBridge bridge;
	private volatile boolean armed;
	private volatile boolean holding;
	private volatile boolean released;
	private ChannelHandlerContext ctx;
	private boolean hasOfflineMove;
	private long lastOfflineMoveNanos;
	private boolean pendingTickEnd;

	public ClientOutboundGate(LoopbackBridge bridge) {
		this.bridge = bridge;
	}

	public void armOnNextUpgradeReq() {
		this.armed = true;
	}

	@Override
	public void handlerAdded(ChannelHandlerContext ctx) {
		this.ctx = ctx;
	}

	@Override
	public void handlerRemoved(ChannelHandlerContext ctx) {
		clearQueue(ctx);
		this.ctx = null;
	}

	@Override
	public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
		if (released) {
			boolean offline = bridge != null && bridge.isOfflineHolding();
			if (msg instanceof ServerboundMovePlayerPacket) {
				if (offline) {
					long now = System.nanoTime();
					if (hasOfflineMove && now - lastOfflineMoveNanos < OFFLINE_MOVE_INTERVAL_NANOS) {
						ReferenceCountUtil.release(msg);
						promise.trySuccess();
						return;
					}
					hasOfflineMove = true;
					lastOfflineMoveNanos = now;
				}
				pendingTickEnd = true;
			} else if (isClientTickEnd(msg)) {
				if (offline && !pendingTickEnd) {
					ReferenceCountUtil.release(msg);
					promise.trySuccess();
					return;
				}
				pendingTickEnd = false;
			}
			super.write(ctx, msg, promise);
			return;
		}
		if (holding) {
			queue.add(new Pending(msg, promise));
			return;
		}
		if (armed && msg instanceof ServerboundCustomPayloadPacket pkt && pkt.payload() instanceof UpgradeReqPayload) {
			armed = false;
			super.write(ctx, msg, promise);
			ctx.flush();
			holding = true;
			return;
		}
		super.write(ctx, msg, promise);
	}

	private static boolean isClientTickEnd(Object msg) {
		if (msg instanceof Packet<?> pkt) {
			return "minecraft:client_tick_end".equals(pkt.type().id().toString());
		}
		return false;
	}

	public void release() {
		ChannelHandlerContext c = this.ctx;
		if (c == null || !c.channel().isActive()) {
			released = true;
			holding = false;
			return;
		}
		Runnable r = () -> {
			holding = false;
			released = true;
			while (!queue.isEmpty()) {
				Pending p = queue.poll();
				c.write(p.msg(), p.promise());
			}
			c.flush();
		};
		if (c.executor().inEventLoop()) {
			r.run();
		} else {
			c.executor().execute(r);
		}
	}

	private void clearQueue(ChannelHandlerContext c) {
		while (!queue.isEmpty()) {
			Pending p = queue.poll();
			if (!p.promise().isDone()) {
				p.promise().tryFailure(new java.nio.channels.ClosedChannelException());
			}
			ReferenceCountUtil.release(p.msg());
		}
	}
}
