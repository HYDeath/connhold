package io.github.hydeath.connhold.velocity;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 对外部公共地址做 TCP 连接测试。DNS 结果缓存，避免断流时 DNS 失败干扰判断。 */
final class EgressProbe {

    private static final long DNS_REFRESH_NANOS = TimeUnit.MINUTES.toNanos(10);

    private final List<InetSocketAddress> targets;
    private final int timeoutMs;
    private final ExecutorService pool;
    private final ConcurrentHashMap<String, InetAddress> dnsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> dnsTime = new ConcurrentHashMap<>();

    EgressProbe(List<InetSocketAddress> targets, int timeoutMs) {
        this.targets = targets;
        this.timeoutMs = timeoutMs;
        this.pool = Executors.newFixedThreadPool(Math.max(1, targets.size()), r -> {
            Thread t = new Thread(r, "connhold-probe");
            t.setDaemon(true);
            return t;
        });
    }

    /** @return 成功连通的目标数量；targets 为空时返回 -1（表示探测不可用）。 */
    int probeOnce() {
        if (targets.isEmpty()) {
            return -1;
        }
        @SuppressWarnings("unchecked")
        Future<Boolean>[] fs = new Future[targets.size()];
        for (int i = 0; i < targets.size(); i++) {
            InetSocketAddress t = targets.get(i);
            fs[i] = pool.submit(() -> connect(t));
        }
        int ok = 0;
        for (Future<Boolean> f : fs) {
            try {
                if (Boolean.TRUE.equals(f.get(timeoutMs + 500L, TimeUnit.MILLISECONDS))) {
                    ok++;
                }
            } catch (Exception ignored) {
                f.cancel(true);
            }
        }
        return ok;
    }

    private boolean connect(InetSocketAddress t) {
        InetAddress addr = resolve(t.getHostString());
        if (addr == null) {
            return false;
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(addr, t.getPort()), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private InetAddress resolve(String host) {
        long now = System.nanoTime();
        InetAddress cached = dnsCache.get(host);
        Long at = dnsTime.get(host);
        if (cached != null && at != null && now - at < DNS_REFRESH_NANOS) {
            return cached;
        }
        try {
            InetAddress a = InetAddress.getByName(host);
            dnsCache.put(host, a);
            dnsTime.put(host, now);
            return a;
        } catch (IOException e) {
            return cached; // 解析失败时沿用旧结果
        }
    }

    void shutdown() {
        pool.shutdownNow();
    }
}
