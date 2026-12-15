package io.github.hydeath.connhold.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import io.netty.channel.Channel;
import org.slf4j.Logger;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/** 协调保持开始 / 结束时对后端连接的处理，以及内存预算。 */
final class HoldCoordinator {

    static final String INTERCEPTOR = "connhold-keepalive";

    private final ProxyServer proxy;
    private final Config cfg;
    private final Logger log;
    private NetworkMonitor monitor;
    private final AtomicInteger held = new AtomicInteger();

    HoldCoordinator(ProxyServer proxy, Config cfg, Logger log) {
        this.proxy = proxy;
        this.cfg = cfg;
        this.log = log;
    }

    void setMonitor(NetworkMonitor monitor) {
        this.monitor = monitor;
    }

    long perPlayerLimit() {
        int n = Math.max(1, held.get());
        return Math.min(cfg.maxPerPlayerBytes, cfg.budgetBytes() / n);
    }

    int heldCount() {
        return held.get();
    }

    void holdStarted(PlayerGuard g) {
        held.incrementAndGet();
        monitor.onHoldStart();
        Optional<Player> p = proxy.getPlayer(g.uuid);
        if (p.isEmpty()) {
            return;
        }
        try {
            Object server = VelocityInternals.connectedServer(p.get());
            if (server == null) {
                return;
            }
            Channel backend = VelocityInternals.backendChannel(server);
            if (backend == null) {
                return;
            }
            ensureInterceptor(backend, g);
            ClassLoader loader = p.get().getClass().getClassLoader();
            backend.eventLoop().execute(() -> {
                answerLatestPending(server, backend, loader);
                // Velocity 可能已因客户端不可写而暂停读取后端，这里恢复读取以便代答 KeepAlive
                backend.config().setAutoRead(true);
            });
        } catch (RuntimeException e) {
            log.warn("[ConnHold] 保持开始时处理后端连接失败：{}", e.toString());
        }
    }

    void holdEnded(PlayerGuard g, boolean recovered) {
        held.decrementAndGet();
        monitor.onHoldEnd(recovered);
    }

    /**
     * 只回复"最近一次、30 秒内"发出且尚未回复的 KeepAlive。
     * 后端（原版逻辑）只接受当前挑战 ID，回复旧 ID 会直接把玩家踢掉，所以不能全量回复。
     * 回复后从 Velocity 的待回复表移除，客户端之后补发的同 ID 回复会被 Velocity 丢弃，不会重复。
     */
    private void answerLatestPending(Object server, Channel backend, ClassLoader loader) {
        Map<Long, Long> pending = VelocityInternals.pendingPings(server);
        if (pending == null || pending.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long bestId = null;
        long bestTime = Long.MIN_VALUE;
        for (Map.Entry<Long, Long> e : pending.entrySet()) {
            long t = e.getValue() == null ? 0 : e.getValue();
            if (t > bestTime) {
                bestTime = t;
                bestId = e.getKey();
            }
        }
        if (bestId == null || now - bestTime > 30_000L) {
            return;
        }
        if (pending.remove(bestId) != null) {
            backend.writeAndFlush(VelocityInternals.newKeepAlive(loader, bestId));
        }
    }

    /** 在后端连接上安装 KeepAlive 代答处理器（幂等）。 */
    void ensureInterceptor(Channel backend, PlayerGuard g) {
        if (backend == null || !backend.isActive()) {
            return;
        }
        var pipe = backend.pipeline();
        BackendKeepAliveInterceptor existing = (BackendKeepAliveInterceptor) pipe.get(INTERCEPTOR);
        if (existing != null) {
            if (existing.guard() == g) {
                return;
            }
            try {
                pipe.remove(INTERCEPTOR);
            } catch (RuntimeException ignored) {
                // 已被移除
            }
        }
        if (pipe.get(VelocityInternals.MINECRAFT_DECODER) == null) {
            return;
        }
        try {
            pipe.addAfter(VelocityInternals.MINECRAFT_DECODER, INTERCEPTOR, new BackendKeepAliveInterceptor(g));
        } catch (IllegalArgumentException ignored) {
            // 并发重复添加
        }
    }
}
