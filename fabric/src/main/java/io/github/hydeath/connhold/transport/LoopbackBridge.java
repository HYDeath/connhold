package io.github.hydeath.connhold.transport;

import io.github.hydeath.connhold.ConnHoldConfig;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 客户端本地回环传输桥：{@code MC Connection <-> 127.0.0.1:ephemeralPort <-> remoteTcpCh}。
 *
 * <p>在服务端确认升级 v2 之前完全透传原始字节；升级完成后转为带字节偏移序号的帧流：
 * <ul>
 *   <li>当物理 TCP 在系统黑洞超时后发生 {@code ECONNRESET} 或长时间无下行响应时，本地 {@code 127.0.0.1} 连接保持不断；</li>
 *   <li>后台每 ~1.2 秒用新 TCP 连接发送 {@code MAGIC + FRAME_RESUME} 重连，并在收到 {@code FRAME_RESUME_OK} 后毫秒级无损续传；</li>
 *   <li>玩家主动断开或本地网络真断线时发送 {@code FRAME_CLOSE} 并停止重拨，绝不产生活死人。</li>
 * </ul>
 */
public final class LoopbackBridge {

	private static final Logger LOG = LoggerFactory.getLogger("ConnHold");

	private static final byte[] MAGIC = new byte[]{0x00, (byte) 0xFE, 'C', 'H', 'L', 'D', 0x02, 0x00};
	private static final byte TYPE_DATA = 0x01;
	private static final byte TYPE_ACK = 0x02;
	private static final byte TYPE_RESUME = 0x03;
	private static final byte TYPE_RESUME_OK = 0x04;
	private static final byte TYPE_RESUME_ERR = 0x05;
	private static final byte TYPE_SYN = 0x06;
	private static final byte TYPE_CLOSE = 0x07;

	private static final int MAX_FRAME_LEN = 2 * 1024 * 1024;
	private static final long MAX_BUFFER_BYTES = 4L * 1024L * 1024L;
	private static final int ACK_BATCH_BYTES = 32 * 1024;
	private static final long SPECULATIVE_IDLE_NANOS = TimeUnit.SECONDS.toNanos(10);
	private static final long OFFLINE_HOLD_IDLE_NANOS = TimeUnit.SECONDS.toNanos(3);
	private static final long REDIAL_INTERVAL_MS = 1200L;
	private static final long RESUME_ACK_TIMEOUT_MS = 4000L;

	private static final NioEventLoopGroup GROUP = new NioEventLoopGroup(2, r -> {
		Thread t = new Thread(r, "connhold-bridge");
		t.setDaemon(true);
		return t;
	});
	private static final Map<Integer, LoopbackBridge> BY_LOCAL_PORT = new ConcurrentHashMap<>();

	private final InetSocketAddress realTarget;
	private final EventLoop bridgeLoop = GROUP.next();
	private final ClientSendRing sendRing = new ClientSendRing();

	private Channel serverCh;
	private int localPort;
	private Channel localCh;
	private Channel remoteCh;
	private Channel candidateCh;

	private volatile boolean framed;
	private boolean userClosed;
	private long sessionId;
	private byte[] token;
	private long holdMs = 90_000L;

	private long serverBytesRecv;
	private long unackedRecvBytes;
	private long lastRemoteReadNanos = System.nanoTime();
	private boolean outageActive;
	private long outageStartedNanos;

	private volatile boolean localNetDead;
	private Runnable onResumedListener;
	private ScheduledFuture<?> tickFuture;
	private ScheduledFuture<?> redialFuture;

	private LoopbackBridge(InetSocketAddress realTarget) {
		this.realTarget = realTarget;
	}

	/** 拦截 {@code Connection.connect}，将目标地址转向本地回环端口。 */
	public static InetSocketAddress interceptConnect(InetSocketAddress realTarget) {
		if (realTarget == null || realTarget.isUnresolved()) {
			return realTarget;
		}
		try {
			LoopbackBridge bridge = new LoopbackBridge(realTarget);
			bridge.bindLocal();
			return new InetSocketAddress(InetAddress.getLoopbackAddress(), bridge.localPort);
		} catch (Throwable t) {
			LOG.warn("[ConnHold] 创建本地传输桥失败，回退直连：{}", t.toString());
			return realTarget;
		}
	}

	public static LoopbackBridge forLocalChannel(Channel mcChannel) {
		if (mcChannel == null || !(mcChannel.remoteAddress() instanceof InetSocketAddress addr)) {
			return null;
		}
		return BY_LOCAL_PORT.get(addr.getPort());
	}

	private void bindLocal() {
		ServerBootstrap sb = new ServerBootstrap()
				.group(bridgeLoop)
				.channel(NioServerSocketChannel.class)
				.childOption(ChannelOption.TCP_NODELAY, true)
				.childHandler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						onLocalAccepted(ch);
					}
				});
		this.serverCh = sb.bind(InetAddress.getLoopbackAddress(), 0).syncUninterruptibly().channel();
		this.localPort = ((InetSocketAddress) serverCh.localAddress()).getPort();
		BY_LOCAL_PORT.put(localPort, this);

		bridgeLoop.schedule(() -> {
			if (localCh == null && serverCh != null && serverCh.isOpen()) {
				closeBridge();
			}
		}, 15, TimeUnit.SECONDS);
	}

	private void onLocalAccepted(SocketChannel ch) {
		if (localCh != null || userClosed) {
			ch.close();
			return;
		}
		this.localCh = ch;
		if (serverCh != null) {
			serverCh.close();
			serverCh = null;
		}
		ch.config().setAutoRead(false);
		ch.pipeline().addLast("local-handler", new LocalHandler());
		dialInitialRemote();
	}

	private void dialInitialRemote() {
		Bootstrap b = new Bootstrap()
				.group(bridgeLoop)
				.channel(NioSocketChannel.class)
				.option(ChannelOption.TCP_NODELAY, true)
				.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
				.handler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						ch.pipeline().addLast("remote-handler", new RemoteHandler(false, 0));
					}
				});
		b.connect(realTarget.getAddress(), realTarget.getPort()).addListener((ChannelFuture f) -> {
			if (!f.isSuccess() || userClosed) {
				if (f.channel() != null) {
					f.channel().close();
				}
				closeBridge();
				return;
			}
			this.remoteCh = f.channel();
			this.lastRemoteReadNanos = System.nanoTime();
			if (localCh != null && localCh.isActive()) {
				localCh.config().setAutoRead(true);
			}
		});
	}

	public void configureSession(long sessionId, byte[] token, int holdSeconds, Runnable onResumed) {
		bridgeLoop.execute(() -> {
			this.sessionId = sessionId;
			this.token = token;
			this.holdMs = Math.max(31_000L, holdSeconds * 1000L);
			this.onResumedListener = onResumed;
		});
	}

	public void setLocalNetDead(boolean dead) {
		this.localNetDead = dead;
	}

	public boolean isFramed() {
		return framed;
	}

	public boolean isOfflineHolding() {
		return framed && !userClosed
				&& (remoteCh == null || !remoteCh.isActive() || System.nanoTime() - lastRemoteReadNanos >= OFFLINE_HOLD_IDLE_NANOS);
	}

	public void updateSessionCallbacks(int holdSeconds, Runnable onResumed) {
		bridgeLoop.execute(() -> {
			this.holdMs = Math.max(31_000L, holdSeconds * 1000L);
			this.onResumedListener = onResumed;
		});
	}

	public void switchToFramedAndSendSyn(ClientOutboundGate gate) {
		bridgeLoop.execute(() -> {
			if (userClosed || framed || sessionId == 0 || token == null || remoteCh == null || !remoteCh.isActive()) {
				if (gate != null) {
					gate.release();
				}
				return;
			}
			framed = true;
			sendRing.clear();
			serverBytesRecv = 0;
			unackedRecvBytes = 0;
			lastRemoteReadNanos = System.nanoTime();

			ByteBuf syn = remoteCh.alloc().buffer(9);
			syn.writeByte(TYPE_SYN);
			syn.writeLong(sessionId);
			remoteCh.writeAndFlush(syn).addListener((ChannelFutureListener) fut -> {
				if (gate != null) {
					gate.release();
				}
			});

			tickFuture = bridgeLoop.scheduleAtFixedRate(this::onTick, 1, 1, TimeUnit.SECONDS);
		});
	}

	/** 供外部（如玩家触发主动断开）立即终止所有重连与传输。 */
	public void shutdownByClient() {
		bridgeLoop.execute(() -> {
			if (!userClosed) {
				userClosed = true;
				sendCloseFrameIfPossible();
				closeBridge();
			}
		});
	}

	private void onTick() {
		if (userClosed || !framed) {
			return;
		}
		long now = System.nanoTime();
		if (remoteCh != null && remoteCh.isActive() && unackedRecvBytes > 0) {
			writeAckFrame(remoteCh, serverBytesRecv);
			unackedRecvBytes = 0;
		}
		// 若本地网络正常但超过 10s 未见任何下行数据（含服务端每秒 ACK），主动建立新连接做无损续传探测
		// （覆盖 Android/Linux/macOS 等 TCP 不会在 19s 触发 ECONNRESET 的系统）
		if (!localNetDead && now - lastRemoteReadNanos >= SPECULATIVE_IDLE_NANOS
				&& candidateCh == null && redialFuture == null) {
			if (!outageActive) {
				outageActive = true;
				outageStartedNanos = lastRemoteReadNanos;
			}
			scheduleRedial(0);
		}
	}

	private void startOutageRedial() {
		if (userClosed || !framed) {
			return;
		}
		if (!outageActive) {
			outageActive = true;
			outageStartedNanos = System.nanoTime();
		}
		if (redialFuture == null) {
			scheduleRedial(0);
		}
	}

	private void scheduleRedial(long delayMs) {
		if (userClosed || !framed) {
			return;
		}
		if (redialFuture != null && !redialFuture.isDone()) {
			return;
		}
		redialFuture = bridgeLoop.schedule(this::attemptResumeConnect, delayMs, TimeUnit.MILLISECONDS);
	}

	private void attemptResumeConnect() {
		redialFuture = null;
		if (userClosed || !framed) {
			return;
		}
		if (outageActive && System.nanoTime() - outageStartedNanos > TimeUnit.MILLISECONDS.toNanos(holdMs + 3000L)) {
			closeBridge();
			return;
		}
		if (localNetDead) {
			scheduleRedial(REDIAL_INTERVAL_MS);
			return;
		}
		if (candidateCh != null && candidateCh.isActive()) {
			return;
		}

		long snapshotAck = this.serverBytesRecv;
		Bootstrap b = new Bootstrap()
				.group(bridgeLoop)
				.channel(NioSocketChannel.class)
				.option(ChannelOption.TCP_NODELAY, true)
				.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3500)
				.handler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						ch.pipeline().addLast("remote-handler", new RemoteHandler(true, snapshotAck));
					}
				});

		ChannelFuture cf = b.connect(realTarget.getAddress(), realTarget.getPort());
		candidateCh = cf.channel();
		cf.addListener((ChannelFuture f) -> {
			if (!f.isSuccess() || userClosed) {
				if (candidateCh == f.channel()) {
					candidateCh = null;
				}
				if (f.channel() != null) {
					f.channel().close();
				}
				if (!userClosed && framed && (remoteCh == null || !remoteCh.isActive()
						|| System.nanoTime() - lastRemoteReadNanos >= SPECULATIVE_IDLE_NANOS)) {
					scheduleRedial(REDIAL_INTERVAL_MS);
				}
				return;
			}
			Channel ch = f.channel();
			ByteBuf req = ch.alloc().buffer(8 + 1 + 8 + 16 + 8);
			req.writeBytes(MAGIC);
			req.writeByte(TYPE_RESUME);
			req.writeLong(sessionId);
			req.writeBytes(token, 0, 16);
			req.writeLong(snapshotAck);
			ch.writeAndFlush(req);
			// 若握手后网络立刻再次黑洞导致收不到 RESUME_OK，4s 后关闭候选连接释放重拨
			bridgeLoop.schedule(() -> {
				if (candidateCh == ch && ch.isActive()) {
					ch.close();
				}
			}, RESUME_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
		});
	}

	private void onResumeSuccess(Channel ch, long serverAck, long resumeAtSeq, RemoteHandler handler) {
		if (userClosed) {
			ch.close();
			return;
		}
		if (serverAck < sendRing.baseSeq() || serverAck > sendRing.nextSeq()) {
			LOG.warn("[ConnHold] 续传位移越界（serverAck={}, 窗口=[{}, {}]），断开连接",
					serverAck, sendRing.baseSeq(), sendRing.nextSeq());
			userClosed = true;
			ch.close();
			closeBridge();
			return;
		}

		Channel prevRemote = this.remoteCh;
		this.remoteCh = ch;
		if (this.candidateCh == ch) {
			this.candidateCh = null;
		}
		if (prevRemote != null && prevRemote != ch) {
			prevRemote.close();
		}
		if (redialFuture != null) {
			redialFuture.cancel(false);
			redialFuture = null;
		}
		outageActive = false;
		lastRemoteReadNanos = System.nanoTime();
		handler.promoteToActive(resumeAtSeq);

		sendRing.ack(serverAck);
		sendRing.replayFrom(serverAck, ch.alloc(), slice -> writeDataFrame(ch, serverBytesRecv, slice));
		unackedRecvBytes = 0;
		ch.flush();

		if (onResumedListener != null) {
			onResumedListener.run();
		}
	}

	private void sendCloseFrameIfPossible() {
		Channel ch = this.remoteCh;
		if (ch != null && ch.isActive() && framed) {
			ByteBuf b = ch.alloc().buffer(1);
			b.writeByte(TYPE_CLOSE);
			ch.writeAndFlush(b).addListener(ChannelFutureListener.CLOSE);
		}
	}

	private void closeBridge() {
		userClosed = true;
		BY_LOCAL_PORT.remove(localPort, this);
		if (tickFuture != null) {
			tickFuture.cancel(false);
			tickFuture = null;
		}
		if (redialFuture != null) {
			redialFuture.cancel(false);
			redialFuture = null;
		}
		if (serverCh != null) {
			serverCh.close();
			serverCh = null;
		}
		if (candidateCh != null) {
			candidateCh.close();
			candidateCh = null;
		}
		if (remoteCh != null) {
			remoteCh.close();
			remoteCh = null;
		}
		if (localCh != null) {
			localCh.close();
			localCh = null;
		}
		sendRing.clear();
	}

	private static void writeDataFrame(Channel ch, long ack, ByteBuf payload) {
		int len = payload.readableBytes();
		if (len == 0) {
			payload.release();
			return;
		}
		ByteBuf hdr = ch.alloc().buffer(13);
		hdr.writeByte(TYPE_DATA);
		hdr.writeLong(ack);
		hdr.writeInt(len);
		ch.write(hdr, ch.voidPromise());
		ch.write(payload, ch.voidPromise());
	}

	private static void writeAckFrame(Channel ch, long ack) {
		ByteBuf b = ch.alloc().buffer(9);
		b.writeByte(TYPE_ACK);
		b.writeLong(ack);
		ch.writeAndFlush(b, ch.voidPromise());
	}

	private final class LocalHandler extends ChannelInboundHandlerAdapter {

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			if (!(msg instanceof ByteBuf in)) {
				ctx.fireChannelRead(msg);
				return;
			}
			if (userClosed) {
				in.release();
				return;
			}
			if (!framed) {
				Channel r = remoteCh;
				if (r != null && r.isActive()) {
					r.write(in, r.voidPromise());
				} else {
					in.release();
				}
				return;
			}

			int len = in.readableBytes();
			if (len == 0) {
				in.release();
				return;
			}
			byte[] bytes = new byte[len];
			in.readBytes(bytes);
			in.release();

			if (!sendRing.append(bytes, MAX_BUFFER_BYTES)) {
				LOG.warn("[ConnHold] 客户端上行断流缓存超过 4MB 上限，断开重来");
				closeBridge();
				return;
			}
			Channel r = remoteCh;
			if (r != null && r.isActive()) {
				ByteBuf out = r.alloc().buffer(len);
				out.writeBytes(bytes);
				writeDataFrame(r, serverBytesRecv, out);
				unackedRecvBytes = 0;
			}
		}

		@Override
		public void channelReadComplete(ChannelHandlerContext ctx) {
			Channel r = remoteCh;
			if (r != null && r.isActive()) {
				r.flush();
			}
		}

		@Override
		public void channelInactive(ChannelHandlerContext ctx) {
			shutdownByClient();
		}

		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			shutdownByClient();
		}
	}

	private final class RemoteHandler extends ChannelInboundHandlerAdapter {

		private boolean waitingResumeAck;
		private final long resumeAtSeq;
		private long replayPos;
		private ByteBuf rx;

		RemoteHandler(boolean waitingResumeAck, long resumeAtSeq) {
			this.waitingResumeAck = waitingResumeAck;
			this.resumeAtSeq = resumeAtSeq;
			this.replayPos = resumeAtSeq;
		}

		void promoteToActive(long seq) {
			this.waitingResumeAck = false;
			this.replayPos = seq;
		}

		@Override
		public void handlerRemoved(ChannelHandlerContext ctx) {
			releaseRx();
		}

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			if (!(msg instanceof ByteBuf in)) {
				ctx.fireChannelRead(msg);
				return;
			}
			Channel ch = ctx.channel();
			if (userClosed) {
				in.release();
				return;
			}
			if (!framed && !waitingResumeAck) {
				if (ch != remoteCh) {
					in.release();
					return;
				}
				lastRemoteReadNanos = System.nanoTime();
				if (localCh != null && localCh.isActive()) {
					localCh.write(in, localCh.voidPromise());
				} else {
					in.release();
				}
				return;
			}

			if (rx == null) {
				rx = in;
			} else {
				ByteBuf combined = ctx.alloc().buffer(rx.readableBytes() + in.readableBytes());
				combined.writeBytes(rx);
				combined.writeBytes(in);
				rx.release();
				in.release();
				rx = combined;
			}

			while (rx != null && rx.isReadable()) {
				rx.markReaderIndex();
				byte type = rx.readByte();
				if (waitingResumeAck) {
					if (type == TYPE_RESUME_OK) {
						if (rx.readableBytes() < 8) {
							rx.resetReaderIndex();
							return;
						}
						long serverAck = rx.readLong();
						onResumeSuccess(ch, serverAck, resumeAtSeq, this);
						continue;
					}
					if (type == TYPE_RESUME_ERR) {
						if (rx.readableBytes() < 1) {
							rx.resetReaderIndex();
							return;
						}
						byte errCode = rx.readByte();
						releaseRx();
						// 若因旧物理连接仍在推进导致快照 ack 落后（reason=3 且当前已收字节已越过快照），
						// 仅丢弃本次过期候选连接，不误杀健康会话；若旧连接已断则立即以最新位移重拨。
						if (errCode == 3 && serverBytesRecv > resumeAtSeq) {
							if (candidateCh == ch) {
								candidateCh = null;
							}
							ch.close();
							if (remoteCh == null || !remoteCh.isActive()) {
								scheduleRedial(0);
							}
							return;
						}
						userClosed = true;
						ch.close();
						closeBridge();
						return;
					}
					releaseRx();
					ch.close();
					return;
				}

				if (ch != remoteCh) {
					releaseRx();
					ch.close();
					return;
				}

				switch (type) {
					case TYPE_DATA -> {
						if (rx.readableBytes() < 12) {
							rx.resetReaderIndex();
							compactIfNeeded();
							return;
						}
						long ack = rx.readLong();
						int len = rx.readInt();
						if (len <= 0 || len > MAX_FRAME_LEN) {
							releaseRx();
							ch.close();
							return;
						}
						if (rx.readableBytes() < len) {
							rx.resetReaderIndex();
							compactIfNeeded();
							return;
						}
						lastRemoteReadNanos = System.nanoTime();
						outageActive = false;
						sendRing.ack(ack);

						ByteBuf payload = rx.readRetainedSlice(len);
						deliverDeduplicated(payload);
						if (unackedRecvBytes >= ACK_BATCH_BYTES) {
							writeAckFrame(ch, serverBytesRecv);
							unackedRecvBytes = 0;
						}
					}
					case TYPE_ACK -> {
						if (rx.readableBytes() < 8) {
							rx.resetReaderIndex();
							compactIfNeeded();
							return;
						}
						long ack = rx.readLong();
						lastRemoteReadNanos = System.nanoTime();
						outageActive = false;
						sendRing.ack(ack);
					}
					default -> {
						releaseRx();
						ch.close();
						return;
					}
				}
			}
			if (rx != null && !rx.isReadable()) {
				releaseRx();
			}
		}

		private void deliverDeduplicated(ByteBuf payload) {
			int len = payload.readableBytes();
			if (replayPos < serverBytesRecv) {
				long overlap = serverBytesRecv - replayPos;
				replayPos += len;
				if (overlap >= len) {
					payload.release();
					return;
				}
				payload.skipBytes((int) overlap);
			} else {
				replayPos += len;
			}
			int netLen = payload.readableBytes();
			serverBytesRecv += netLen;
			unackedRecvBytes += netLen;
			if (localCh != null && localCh.isActive()) {
				localCh.write(payload, localCh.voidPromise());
			} else {
				payload.release();
			}
		}

		@Override
		public void channelReadComplete(ChannelHandlerContext ctx) {
			if (localCh != null && localCh.isActive() && ctx.channel() == remoteCh) {
				localCh.flush();
			}
		}

		@Override
		public void channelInactive(ChannelHandlerContext ctx) {
			releaseRx();
			Channel ch = ctx.channel();
			if (waitingResumeAck) {
				if (candidateCh == ch) {
					candidateCh = null;
				}
				if (!userClosed && framed && (remoteCh == null || !remoteCh.isActive()
						|| System.nanoTime() - lastRemoteReadNanos >= SPECULATIVE_IDLE_NANOS)) {
					scheduleRedial(REDIAL_INTERVAL_MS);
				}
				return;
			}
			if (ch != remoteCh) {
				return;
			}
			remoteCh = null;
			if (userClosed) {
				return;
			}
			if (!framed) {
				closeBridge();
				return;
			}
			// v2 已启用：物理 TCP 断开时保持 localCh 不关，立即进入重连循环
			startOutageRedial();
		}

		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			ctx.close();
		}

		private void compactIfNeeded() {
			if (rx != null && rx.readerIndex() > 0 && rx.readerIndex() > rx.capacity() / 2) {
				int remLen = rx.readableBytes();
				ByteBuf next = rx.alloc().buffer(Math.max(256, remLen));
				next.writeBytes(rx);
				rx.release();
				rx = next;
			}
		}

		private void releaseRx() {
			if (rx != null) {
				rx.release();
				rx = null;
			}
		}
	}
}
