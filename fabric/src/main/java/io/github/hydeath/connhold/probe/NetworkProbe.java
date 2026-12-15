package io.github.hydeath.connhold.probe;

import io.github.hydeath.connhold.ConnHoldClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 自诊断：对配置的外部目标做 TCP 连接测试（只建立连接后立刻关闭，不发送任何数据）。
 * 所有阻塞操作（DNS、connect）都在独立的 daemon 线程上执行，绝不占用 netty / 渲染线程。
 */
public final class NetworkProbe {
	public static final int CONNECT_TIMEOUT_MS = 2000;

	private static final AtomicInteger THREAD_ID = new AtomicInteger();
	private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "ConnHold-Probe-" + THREAD_ID.incrementAndGet());
		t.setDaemon(true);
		return t;
	});

	/** host → 最近一次成功解析的地址。断网时 DNS 会失败，这时用缓存地址照样能测出"连不通"。 */
	private static final Map<String, Cached> DNS_CACHE = new ConcurrentHashMap<>();
	private static final long DNS_TTL_NANOS = 10L * 60 * 1_000_000_000L;

	private record Cached(InetAddress[] addrs, long atNanos) {
	}

	private NetworkProbe() {
	}

	public record Target(String host, int port) {
		public static Target parse(String s) {
			if (s == null) {
				return null;
			}
			String v = s.trim();
			int idx = v.lastIndexOf(':');
			if (idx <= 0 || idx == v.length() - 1) {
				return null;
			}
			String host = v.substring(0, idx);
			if (host.startsWith("[") && host.endsWith("]")) {
				host = host.substring(1, host.length() - 1);
			}
			try {
				int port = Integer.parseInt(v.substring(idx + 1));
				if (port <= 0 || port > 65535) {
					return null;
				}
				return new Target(host, port);
			} catch (NumberFormatException e) {
				return null;
			}
		}

		@Override
		public String toString() {
			return host + ":" + port;
		}
	}

	public static List<Target> parseTargets(List<String> raw) {
		List<Target> out = new ArrayList<>();
		if (raw != null) {
			for (String s : raw) {
				Target t = Target.parse(s);
				if (t != null) {
					out.add(t);
				} else {
					ConnHoldClient.LOGGER.warn("[ConnHold] 忽略无效的探测目标：{}", s);
				}
			}
		}
		return out;
	}

	/** 预热 DNS 缓存（收到 ack 时调用）。 */
	public static void warmUp(List<Target> targets) {
		for (Target t : targets) {
			EXECUTOR.execute(() -> resolve(t.host()));
		}
	}

	/**
	 * 并行探测所有目标：任意一个在 {@link #CONNECT_TIMEOUT_MS} 内连通即完成为 {@code true}；
	 * 全部失败则完成为 {@code false}。目标列表为空时视为不通。
	 */
	public static CompletableFuture<Boolean> probeAny(List<Target> targets) {
		CompletableFuture<Boolean> result = new CompletableFuture<>();
		if (targets.isEmpty()) {
			result.complete(false);
			return result;
		}
		AtomicInteger remaining = new AtomicInteger(targets.size());
		for (Target t : targets) {
			EXECUTOR.execute(() -> {
				boolean ok = false;
				try {
					ok = tcpConnect(t);
				} catch (Throwable ignored) {
					// 任何异常都视为不通
				}
				if (ok) {
					result.complete(true);
				} else if (remaining.decrementAndGet() == 0) {
					result.complete(false);
				}
			});
		}
		return result;
	}

	private static boolean tcpConnect(Target t) {
		InetAddress[] addrs = resolve(t.host());
		if (addrs == null || addrs.length == 0) {
			return false;
		}
		// 只测第一个地址，保证单目标耗时有上限（≈ CONNECT_TIMEOUT_MS）
		try (Socket s = new Socket()) {
			s.connect(new InetSocketAddress(addrs[0], t.port()), CONNECT_TIMEOUT_MS);
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	/** 缓存优先（TTL 10 分钟），避免断网时卡在 DNS 上；解析失败时回落到过期缓存。 */
	private static InetAddress[] resolve(String host) {
		Cached c = DNS_CACHE.get(host);
		if (c != null && System.nanoTime() - c.atNanos() < DNS_TTL_NANOS) {
			return c.addrs();
		}
		try {
			InetAddress[] a = InetAddress.getAllByName(host);
			if (a != null && a.length > 0) {
				DNS_CACHE.put(host, new Cached(a, System.nanoTime()));
				return a;
			}
		} catch (UnknownHostException | SecurityException ignored) {
			// 回落到缓存
		}
		return c != null ? c.addrs() : null;
	}
}
