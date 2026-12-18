package io.github.hydeath.connhold.timeout;

import io.github.hydeath.connhold.ConnHoldClient;
import io.github.hydeath.connhold.probe.NetworkProbe;
import io.github.hydeath.connhold.transport.LoopbackBridge;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.concurrent.ScheduledFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 替换原版客户端 pipeline 中名为 {@code "timeout"} 的 {@code ReadTimeoutHandler(30)}。
 *
 * <p>只有在收到服务端 {@code connhold:ack} 后才会被装入 pipeline；没收到 ack 时 pipeline 里一直是原版 handler，
 * 行为与原版完全一致。
 *
 * <p>规则：
 * <ul>
 *   <li>任何读到的字节都会重置静默计时。</li>
 *   <li>静默 ≥5s 起，每 5s 在 daemon 线程上异步做一次外部 TCP 连接测试（不阻塞 netty）。</li>
 *   <li>静默 ≥30s：若"探测关闭"或"最近一次探测至少一个目标连通"，则继续保持；否则按原版超时断开。</li>
 *   <li>静默达到 holdSeconds（硬上限）必定按原版超时断开。</li>
 * </ul>
 *
 * <p>线程模型：除 {@link CompletableFuture} 结果外，所有状态只在 channel 的 eventLoop 上读写；
 * 定时检查也跑在 eventLoop 上（最长 1s 一次）。
 */
public final class HoldTimeoutHandler extends ChannelInboundHandlerAdapter {
	public static final String HANDLER_NAME = "timeout";
	public static final int VANILLA_TIMEOUT_SECONDS = 30;
	/** 服务端下发的保持上限再大也不会超过这个值（防御异常数据，杜绝活死人）。 */
	public static final int MAX_HOLD_SECONDS = 300;

	private static final long VANILLA_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(VANILLA_TIMEOUT_SECONDS);
	private static final long PROBE_START_NANOS = TimeUnit.SECONDS.toNanos(5);
	private static final long PROBE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
	private static final long TICK_NANOS = TimeUnit.SECONDS.toNanos(1);
	/** 调度的最小间隔，避免极端情况下的空转。 */
	private static final long MIN_DELAY_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

	// ---- 以下字段只在 eventLoop 上访问 ----
	private ChannelHandlerContext ctx;
	private long lastReadNanos;
	private boolean closed;
	private boolean destroyed;
	private ScheduledFuture<?> tickFuture;

	private int holdSeconds;
	private int recoverSeconds;
	private final boolean probeEnabled;
	private final List<NetworkProbe.Target> targets;

	private CompletableFuture<Boolean> probeFuture;
	private long probeStartedNanos;
	/** 最近一次"已完成"的探测结果；null = 本轮静默中还没有结果。 */
	private Boolean lastProbeResult;

	private boolean holding;
	private long holdStartedNanos;
	private volatile LoopbackBridge bridge;

	public HoldTimeoutHandler(int holdSeconds, int recoverSeconds, boolean probeEnabled, List<NetworkProbe.Target> targets) {
		this.holdSeconds = clampHold(holdSeconds);
		this.recoverSeconds = Math.max(0, recoverSeconds);
		this.probeEnabled = probeEnabled;
		this.targets = List.copyOf(targets);
	}

	public void setBridge(LoopbackBridge bridge) {
		this.bridge = bridge;
	}

	public void onSessionResumed() {
		ChannelHandlerContext c = this.ctx;
		if (c == null || destroyed || closed) {
			return;
		}
		Runnable r = () -> {
			if (destroyed || closed) {
				return;
			}
			lastReadNanos = System.nanoTime();
			if (bridge != null) {
				bridge.setLocalNetDead(false);
			}
			if (holding) {
				holding = false;
				ConnHoldClient.LOGGER.info("[ConnHold] 断流重连续传成功，连接已恢复（保持了 {}s）",
						TimeUnit.NANOSECONDS.toSeconds(lastReadNanos - holdStartedNanos));
			}
		};
		if (c.executor().inEventLoop()) {
			r.run();
		} else {
			c.executor().execute(r);
		}
	}

	private static int clampHold(int s) {
		return Math.max(VANILLA_TIMEOUT_SECONDS, Math.min(MAX_HOLD_SECONDS, s));
	}

	/** 再次收到 ack（例如经代理切服后重新握手）时更新参数。必须在 eventLoop 上调用。 */
	public void updateAck(int holdSeconds, int recoverSeconds) {
		this.holdSeconds = clampHold(holdSeconds);
		this.recoverSeconds = Math.max(0, recoverSeconds);
	}

	public int holdSeconds() {
		return holdSeconds;
	}

	// ------------------------------------------------------------------ 生命周期

	@Override
	public void handlerAdded(ChannelHandlerContext ctx) {
		this.ctx = ctx;
		this.lastReadNanos = System.nanoTime();
		if (ctx.channel().isActive() && ctx.channel().isRegistered()) {
			scheduleTick(TICK_NANOS);
		}
	}

	@Override
	public void channelActive(ChannelHandlerContext ctx) throws Exception {
		if (tickFuture == null && !destroyed) {
			lastReadNanos = System.nanoTime();
			scheduleTick(TICK_NANOS);
		}
		super.channelActive(ctx);
	}

	@Override
	public void handlerRemoved(ChannelHandlerContext ctx) {
		destroy();
	}

	@Override
	public void channelInactive(ChannelHandlerContext ctx) throws Exception {
		destroy();
		super.channelInactive(ctx);
	}

	private void destroy() {
		destroyed = true;
		if (tickFuture != null) {
			tickFuture.cancel(false);
			tickFuture = null;
		}
		if (holding) {
			holding = false;
			ConnHoldClient.LOGGER.info("[ConnHold] 连接已关闭，结束保持");
		}
		probeFuture = null;
		lastProbeResult = null;
	}

	// ------------------------------------------------------------------ 读计时

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
		lastReadNanos = System.nanoTime();
		ctx.fireChannelRead(msg);
	}

	@Override
	public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
		lastReadNanos = System.nanoTime();
		ctx.fireChannelReadComplete();
	}

	// ------------------------------------------------------------------ 定时检查

	private void scheduleTick(long delayNanos) {
		if (destroyed || closed) {
			return;
		}
		tickFuture = ctx.executor().schedule(this::tick, Math.max(MIN_DELAY_NANOS, delayNanos), TimeUnit.NANOSECONDS);
	}

	private void tick() {
		tickFuture = null;
		if (destroyed || closed || !ctx.channel().isOpen()) {
			return;
		}
		long now = System.nanoTime();
		// 不使用 reading 标志延长静默：只看最后一次读到数据的时间，确保硬上限不会被任何标志位卡住
		long idle = now - lastReadNanos;

		// 收集已完成的探测结果
		if (probeFuture != null && probeFuture.isDone()) {
			lastProbeResult = probeFuture.getNow(Boolean.FALSE);
			probeFuture = null;
			if (bridge != null) {
				bridge.setLocalNetDead(!Boolean.TRUE.equals(lastProbeResult));
			}
		}

		if (idle < VANILLA_TIMEOUT_NANOS && holding) {
			holding = false;
			ConnHoldClient.LOGGER.info("[ConnHold] 收到服务器数据，连接已恢复（保持了 {}s）",
					TimeUnit.NANOSECONDS.toSeconds(now - holdStartedNanos));
		}

		if (idle < PROBE_START_NANOS) {
			// 不在静默中：丢弃本轮探测状态（进行中的探测结果会被忽略）
			probeFuture = null;
			lastProbeResult = null;
			probeStartedNanos = 0L;
			if (bridge != null) {
				bridge.setLocalNetDead(false);
			}
		} else if (probeEnabled && probeFuture == null
				&& (probeStartedNanos == 0L || now - probeStartedNanos >= PROBE_INTERVAL_NANOS)) {
			probeStartedNanos = now;
			probeFuture = NetworkProbe.probeAny(targets);
		}

		if (idle >= VANILLA_TIMEOUT_NANOS) {
			long limitNanos = TimeUnit.SECONDS.toNanos(holdSeconds);
			boolean keep;
			String reason;
			if (idle >= limitNanos) {
				keep = false;
				reason = "达到保持上限 " + holdSeconds + "s";
			} else if (!probeEnabled) {
				keep = true;
				reason = "探测已关闭";
			} else if (Boolean.TRUE.equals(lastProbeResult)) {
				keep = true;
				reason = "外部网络可达";
			} else {
				keep = false;
				reason = lastProbeResult == null ? "探测未完成" : "外部网络不可达（本地网络问题）";
			}

			if (!keep) {
				ConnHoldClient.LOGGER.info("[ConnHold] 静默 {}s，按原版超时断开：{}", TimeUnit.NANOSECONDS.toSeconds(idle), reason);
				fireTimeout();
				return;
			}
			if (!holding) {
				holding = true;
				holdStartedNanos = now;
				ConnHoldClient.LOGGER.info("[ConnHold] 静默 {}s，判定为网络波动，开始保持连接（上限 {}s，{}）",
						TimeUnit.NANOSECONDS.toSeconds(idle), holdSeconds, reason);
			}
			showOverlay(TimeUnit.NANOSECONDS.toSeconds(idle), holdSeconds);
			long untilLimit = limitNanos - idle;
			scheduleTick(Math.min(TICK_NANOS, untilLimit));
		} else {
			// 精确在 30s 时刻做判定，与原版 ReadTimeoutHandler 的触发时间一致
			long untilVanilla = VANILLA_TIMEOUT_NANOS - idle;
			scheduleTick(Math.min(TICK_NANOS, untilVanilla));
		}
	}

	/** 与 netty ReadTimeoutHandler#readTimedOut 完全一致：抛 ReadTimeoutException 后关闭连接，交给原版断开流程。 */
	private void fireTimeout() {
		if (!closed) {
			holding = false;
			ctx.fireExceptionCaught(ReadTimeoutException.INSTANCE);
			ctx.close();
			closed = true;
		}
	}

	private static void showOverlay(long elapsedSeconds, int limitSeconds) {
		final String text = "网络波动，正在保持连接 " + elapsedSeconds + "s / " + limitSeconds + "s";
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		mc.execute(() -> {
			io.github.hydeath.connhold.compat.HudCompat.showOverlay(mc, Component.literal(text));
		});
	}
}
