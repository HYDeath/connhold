package io.github.hydeath.connhold.velocity;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;

import java.util.concurrent.TimeUnit;

/**
 * 包装 Velocity 的 {@code ServerChannelInitializer}（在 {@code PostOrder.LAST} 注入，兼容 Ambassador 等前端插件）。
 * 对正常连接创建 {@link RelayChannel} 交由原初始化器流水线处理；
 * 对以 v2 {@link #MAGIC} 开头的恢复连接直接验证身份并续接既有 {@link HoldSession}。
 */
final class ConnHoldChannelInitializer extends ChannelInitializer<Channel> {

    static final byte[] MAGIC = new byte[]{0x00, (byte) 0xFE, 'C', 'H', 'L', 'D', 0x02, 0x00};
    static final String FRONT_DETECTOR = "connhold-front";
    static final String RESUME_HANDLER = "connhold-resume";
    static final String PHYSICAL_HANDLER = "connhold-physical";

    private static final int MAX_FRAME_LEN = 2 * 1024 * 1024;
    private static final int FRONT_TIMEOUT_SEC = 8;

    private final ChannelInitializer<Channel> delegate;
    private final SessionRegistry registry;
    private final NetworkMonitor monitor;
    private final HoldCoordinator coordinator;
    private final Logger log;

    ConnHoldChannelInitializer(ChannelInitializer<Channel> delegate,
                               SessionRegistry registry,
                               NetworkMonitor monitor,
                               HoldCoordinator coordinator,
                               Logger log) {
        this.delegate = delegate;
        this.registry = registry;
        this.monitor = monitor;
        this.coordinator = coordinator;
        this.log = log;
    }

    @Override
    protected void initChannel(Channel ch) {
        ch.pipeline().addLast(FRONT_DETECTOR, new FrontDetector());
    }

    private final class FrontDetector extends ChannelInboundHandlerAdapter {

        private ByteBuf peek;
        private boolean promoted;
        private ScheduledFuture<?> timeoutFuture;

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            timeoutFuture = ctx.executor().schedule(() -> {
                if (!promoted && ctx.channel().isOpen()) {
                    ctx.close();
                }
            }, FRONT_TIMEOUT_SEC, TimeUnit.SECONDS);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            cancelTimeout();
            if (peek != null) {
                peek.release();
                peek = null;
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf in)) {
                ctx.fireChannelRead(msg);
                return;
            }
            if (promoted) {
                ctx.fireChannelRead(in);
                return;
            }
            if (peek == null) {
                if (!in.isReadable()) {
                    in.release();
                    return;
                }
                if (in.getByte(in.readerIndex()) != MAGIC[0]) {
                    // 绝大部分普通 MC 握手首字节非 0x00，零拷贝直转
                    promoteNormal(ctx, in);
                    return;
                }
                peek = ctx.alloc().buffer(16);
            }
            peek.writeBytes(in);
            in.release();

            int avail = peek.readableBytes();
            int checkLen = Math.min(avail, MAGIC.length);
            int rIdx = peek.readerIndex();
            for (int i = 0; i < checkLen; i++) {
                if (peek.getByte(rIdx + i) != MAGIC[i]) {
                    ByteBuf buf = peek;
                    peek = null;
                    promoteNormal(ctx, buf);
                    return;
                }
            }
            if (avail >= MAGIC.length) {
                peek.skipBytes(MAGIC.length);
                ByteBuf leftover = peek.isReadable() ? peek.readRetainedSlice(peek.readableBytes()) : null;
                peek.release();
                peek = null;
                promoteResume(ctx, leftover);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancelTimeout();
            if (peek != null) {
                peek.release();
                peek = null;
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            cancelTimeout();
            if (peek != null) {
                peek.release();
                peek = null;
            }
            ctx.close();
        }

        private void cancelTimeout() {
            if (timeoutFuture != null) {
                timeoutFuture.cancel(false);
                timeoutFuture = null;
            }
        }

        private void promoteNormal(ChannelHandlerContext ctx, ByteBuf firstBuf) {
            promoted = true;
            cancelTimeout();
            Channel tcpCh = ctx.channel();
            RelayChannel relay = new RelayChannel(tcpCh);
            PhysicalHandler physicalHandler = new PhysicalHandler(false);
            HoldSession session = new HoldSession(relay, tcpCh, physicalHandler, registry, monitor, coordinator, log);
            relay.bindSession(session);
            physicalHandler.bindSession(session);

            // 将原 ServerChannelInitializer（含 Ambassador 等包装）放到 RelayChannel 上初始化
            relay.pipeline().addLast(delegate);
            tcpCh.eventLoop().register(relay);
            relay.markActiveAndFire();

            ctx.pipeline().replace(this, PHYSICAL_HANDLER, physicalHandler);
            if (firstBuf != null && firstBuf.isReadable()) {
                session.onRawInbound(tcpCh, firstBuf);
            } else if (firstBuf != null) {
                firstBuf.release();
            }
        }

        private void promoteResume(ChannelHandlerContext ctx, ByteBuf leftover) {
            promoted = true;
            cancelTimeout();
            ResumeHandler resumeHandler = new ResumeHandler();
            ctx.pipeline().replace(this, RESUME_HANDLER, resumeHandler);
            if (leftover != null && leftover.isReadable()) {
                resumeHandler.feed(ctx, leftover);
            } else if (leftover != null) {
                leftover.release();
            }
        }
    }

    private final class ResumeHandler extends ChannelInboundHandlerAdapter {

        private ByteBuf rx;
        private boolean dispatched;
        private ScheduledFuture<?> timeoutFuture;

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            timeoutFuture = ctx.executor().schedule(() -> {
                if (!dispatched && ctx.channel().isOpen()) {
                    ctx.close();
                }
            }, FRONT_TIMEOUT_SEC, TimeUnit.SECONDS);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            cancelTimeout();
            if (rx != null) {
                rx.release();
                rx = null;
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf in)) {
                ctx.fireChannelRead(msg);
                return;
            }
            feed(ctx, in);
        }

        void feed(ChannelHandlerContext ctx, ByteBuf in) {
            if (dispatched) {
                in.release();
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

            if (rx.readableBytes() < 33) {
                return;
            }
            byte type = rx.readByte();
            if (type != HoldSession.TYPE_RESUME) {
                releaseRx();
                HoldSession.writeErrAndClose(ctx.channel(), (byte) 1);
                return;
            }
            long sessionId = rx.readLong();
            byte[] token = new byte[16];
            rx.readBytes(token);
            long clientAck = rx.readLong();

            HoldSession session = registry.authenticate(sessionId, token);
            if (session == null) {
                releaseRx();
                HoldSession.writeErrAndClose(ctx.channel(), (byte) 2);
                return;
            }

            dispatched = true;
            cancelTimeout();
            ctx.channel().config().setAutoRead(false);
            ByteBuf leftover = rx.isReadable() ? rx.readRetainedSlice(rx.readableBytes()) : null;
            releaseRx();

            PhysicalHandler nextHandler = new PhysicalHandler(true);
            nextHandler.bindSession(session);
            session.eventLoop().execute(() ->
                    session.attachResumedPhysical(ctx.channel(), nextHandler, clientAck, leftover));
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancelTimeout();
            releaseRx();
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            cancelTimeout();
            releaseRx();
            ctx.close();
        }

        private void cancelTimeout() {
            if (timeoutFuture != null) {
                timeoutFuture.cancel(false);
                timeoutFuture = null;
            }
        }

        private void releaseRx() {
            if (rx != null) {
                rx.release();
                rx = null;
            }
        }
    }

    static final class PhysicalHandler extends ChannelInboundHandlerAdapter {

        private volatile HoldSession session;
        private volatile boolean framed;
        private ByteBuf rx;

        PhysicalHandler(boolean framed) {
            this.framed = framed;
        }

        void bindSession(HoldSession session) {
            this.session = session;
        }

        void enableFramed(boolean framed) {
            this.framed = framed;
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            releaseRx();
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            HoldSession s = this.session;
            if (s != null) {
                if (s.eventLoop().inEventLoop()) {
                    s.onPhysicalWritabilityChanged(ctx.channel());
                } else {
                    s.eventLoop().execute(() -> s.onPhysicalWritabilityChanged(ctx.channel()));
                }
            }
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf in)) {
                ctx.fireChannelRead(msg);
                return;
            }
            HoldSession s = this.session;
            if (s == null) {
                in.release();
                return;
            }
            if (!framed) {
                if (s.eventLoop().inEventLoop()) {
                    s.onRawInbound(ctx.channel(), in);
                } else {
                    s.eventLoop().execute(() -> s.onRawInbound(ctx.channel(), in));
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
                switch (type) {
                    case HoldSession.TYPE_DATA -> {
                        if (rx.readableBytes() < 12) {
                            rx.resetReaderIndex();
                            compactIfNeeded();
                            return;
                        }
                        long ack = rx.readLong();
                        int len = rx.readInt();
                        if (len <= 0 || len > MAX_FRAME_LEN) {
                            releaseRx();
                            ctx.close();
                            return;
                        }
                        if (rx.readableBytes() < len) {
                            rx.resetReaderIndex();
                            compactIfNeeded();
                            return;
                        }
                        ByteBuf payload = rx.readRetainedSlice(len);
                        if (s.eventLoop().inEventLoop()) {
                            s.onFramedData(ctx.channel(), ack, payload);
                        } else {
                            s.eventLoop().execute(() -> s.onFramedData(ctx.channel(), ack, payload));
                        }
                    }
                    case HoldSession.TYPE_ACK -> {
                        if (rx.readableBytes() < 8) {
                            rx.resetReaderIndex();
                            compactIfNeeded();
                            return;
                        }
                        long ack = rx.readLong();
                        if (s.eventLoop().inEventLoop()) {
                            s.onFramedAck(ctx.channel(), ack);
                        } else {
                            s.eventLoop().execute(() -> s.onFramedAck(ctx.channel(), ack));
                        }
                    }
                    case HoldSession.TYPE_SYN -> {
                        if (rx.readableBytes() < 8) {
                            rx.resetReaderIndex();
                            compactIfNeeded();
                            return;
                        }
                        long sid = rx.readLong();
                        if (s.eventLoop().inEventLoop()) {
                            s.onFramedSyn(ctx.channel(), sid);
                        } else {
                            s.eventLoop().execute(() -> s.onFramedSyn(ctx.channel(), sid));
                        }
                    }
                    case HoldSession.TYPE_CLOSE -> {
                        if (s.eventLoop().inEventLoop()) {
                            s.onFramedClose(ctx.channel());
                        } else {
                            s.eventLoop().execute(() -> s.onFramedClose(ctx.channel()));
                        }
                    }
                    default -> {
                        releaseRx();
                        ctx.close();
                        return;
                    }
                }
            }
            if (rx != null && !rx.isReadable()) {
                releaseRx();
            }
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

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            releaseRx();
            HoldSession s = this.session;
            if (s != null) {
                if (s.eventLoop().inEventLoop()) {
                    s.onPhysicalInactive(ctx.channel());
                } else {
                    s.eventLoop().execute(() -> s.onPhysicalInactive(ctx.channel()));
                }
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            releaseRx();
            ctx.close();
        }

        private void releaseRx() {
            if (rx != null) {
                rx.release();
                rx = null;
            }
        }
    }
}
