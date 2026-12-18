package io.github.hydeath.connhold.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import io.netty.channel.Channel;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 协调保持开始 / 结束时对后端连接的处理，以及内存预算。 */
final class HoldCoordinator {

    static final String INTERCEPTOR = "connhold-keepalive";
    private static final long MAX_PENDING_AGE_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long STALE_KEEPALIVE_NANOS = TimeUnit.SECONDS.toNanos(12);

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
            if (backend == null || !backend.isActive()) {
                return;
            }
            ClassLoader loader = p.get().getClass().getClassLoader();
            backend.eventLoop().execute(() -> {
                if (!g.isHolding() || !g.isActive() || !backend.isActive()) {
                    return;
                }
                BackendKeepAliveInterceptor interceptor = ensureInterceptor(backend, g);
                answerPendingInOrder(server, backend, loader);
                if (interceptor != null) {
                    interceptor.setIntercepting(true);
                }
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
            if (backend == null || !backend.isActive()) {
                return;
            }
            backend.eventLoop().execute(() -> {
                BackendKeepAliveInterceptor interceptor =
                        (BackendKeepAliveInterceptor) backend.pipeline().get(INTERCEPTOR);
                if (interceptor != null) {
                    interceptor.setIntercepting(false);
                }
            });
        } catch (RuntimeException e) {
            log.debug("[ConnHold] 保持结束时关闭拦截器失败：{}", e.toString());
        }
    }

    /**
     * 按发送时间从老到新（FIFO）依次回复并移除 30 秒内的待回复 KeepAlive。
     * Paper / Folia 1.21+ 严格要求按发出顺序回复，跳过旧 ID 会立即触发 out-of-order 踢出；
     * 从 pendingPings 移除后，恢复时客户端补发的旧回复会被 Velocity 自动丢弃，不会重复发送。
     * 注：Velocity BackendPlaySessionHandler 写入 pendingPings 的时间戳是 System.nanoTime()。
     */
    private void answerPendingInOrder(Object server, Channel backend, ClassLoader loader) {
        Map<Long, Long> pending = VelocityInternals.pendingPings(server);
        if (pending == null || pending.isEmpty()) {
            return;
        }
        long nowNanos = System.nanoTime();
        List<Map.Entry<Long, Long>> list = new ArrayList<>();
        for (Map.Entry<Long, Long> e : pending.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && nowNanos - e.getValue() <= MAX_PENDING_AGE_NANOS) {
                list.add(e);
            }
        }
        if (list.isEmpty()) {
            return;
        }
        list.sort(Comparator.comparingLong(Map.Entry::getValue));
        boolean wrote = false;
        for (Map.Entry<Long, Long> e : list) {
            if (pending.remove(e.getKey()) != null) {
                backend.write(VelocityInternals.newKeepAlive(loader, e.getKey()));
                wrote = true;
            }
        }
        if (wrote) {
            backend.flush();
        }
    }

    /** 在主动断流事件期间保护间歇丢包玩家：若后端 KeepAlive 超过 12s 未得回音且玩家仍在保持预算内，提前按序代答。 */
    void protectStaleKeepAlive(Player player, PlayerGuard g) {
        if (monitor == null || !monitor.isActive() || !g.isActive() || !monitor.shouldHold(g, System.currentTimeMillis())) {
            return;
        }
        try {
            Object server = VelocityInternals.connectedServer(player);
            if (server == null) {
                return;
            }
            Channel backend = VelocityInternals.backendChannel(server);
            if (backend == null || !backend.isActive()) {
                return;
            }
            Map<Long, Long> pending = VelocityInternals.pendingPings(server);
            if (pending == null || pending.isEmpty()) {
                return;
            }
            long nowNanos = System.nanoTime();
            boolean hasStale = false;
            for (Long sentAt : pending.values()) {
                if (sentAt != null && nowNanos - sentAt >= STALE_KEEPALIVE_NANOS) {
                    hasStale = true;
                    break;
                }
            }
            if (!hasStale) {
                return;
            }
            ClassLoader loader = player.getClass().getClassLoader();
            backend.eventLoop().execute(() -> {
                if (g.isActive() && backend.isActive() && monitor.shouldHold(g, System.currentTimeMillis())) {
                    answerPendingInOrder(server, backend, loader);
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    /** 在后端连接上安装 KeepAlive 代答处理器（幂等）。 */
    BackendKeepAliveInterceptor ensureInterceptor(Channel backend, PlayerGuard g) {
        if (backend == null || !backend.isActive()) {
            return null;
        }
        var pipe = backend.pipeline();
        BackendKeepAliveInterceptor existing = (BackendKeepAliveInterceptor) pipe.get(INTERCEPTOR);
        if (existing != null) {
            if (existing.guard() == g) {
                return existing;
            }
            try {
                pipe.remove(INTERCEPTOR);
            } catch (RuntimeException ignored) {
                // 已被移除
            }
        }
        if (pipe.get(VelocityInternals.MINECRAFT_DECODER) == null) {
            return null;
        }
        BackendKeepAliveInterceptor created = new BackendKeepAliveInterceptor(g);
        try {
            pipe.addAfter(VelocityInternals.MINECRAFT_DECODER, INTERCEPTOR, created);
            return created;
        } catch (IllegalArgumentException ignored) {
            // 并发重复添加
            return (BackendKeepAliveInterceptor) pipe.get(INTERCEPTOR);
        }
    }
}
