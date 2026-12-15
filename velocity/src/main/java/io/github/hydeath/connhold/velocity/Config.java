package io.github.hydeath.connhold.velocity;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** 插件配置（plugins/connhold/config.properties）。 */
final class Config {

    final List<InetSocketAddress> probeTargets;
    final int probeTimeoutMs;
    final long modHoldMs;
    final long vanillaHoldMs;
    final long modRecoverMs;
    final long vanillaRecoverMs;
    final long eventMaxMs;
    final long recoveryTailMs;
    final int memoryBudgetPercent;
    final long maxPerPlayerBytes;
    final boolean eventLog;

    private Config(Properties p) {
        this.probeTargets = parseTargets(p.getProperty("probe.targets", "www.baidu.com:443,cloud.tencent.com:443"));
        this.probeTimeoutMs = clamp(intOf(p, "probe.timeout-ms", 1500), 300, 5000);
        this.modHoldMs = clamp(intOf(p, "hold.mod-seconds", 90), 31, 300) * 1000L;
        this.vanillaHoldMs = clamp(intOf(p, "hold.vanilla-seconds", 35), 0, 60) * 1000L;
        this.modRecoverMs = clamp(intOf(p, "hold.mod-recover-seconds", 10), 3, 60) * 1000L;
        this.vanillaRecoverMs = clamp(intOf(p, "hold.vanilla-recover-seconds", 20), 3, 60) * 1000L;
        this.eventMaxMs = clamp(intOf(p, "event.max-seconds", 120), 30, 600) * 1000L;
        this.recoveryTailMs = clamp(intOf(p, "event.recovery-tail-seconds", 30), 5, 120) * 1000L;
        this.memoryBudgetPercent = clamp(intOf(p, "memory.budget-percent", 25), 1, 60);
        this.maxPerPlayerBytes = clamp(intOf(p, "memory.max-per-player-mb", 4), 1, 64) * 1024L * 1024L;
        this.eventLog = Boolean.parseBoolean(p.getProperty("log.events", "true").trim());
    }

    static Config load(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve("config.properties");
        if (Files.notExists(file)) {
            try (InputStream in = Config.class.getResourceAsStream("/config.properties")) {
                if (in != null) {
                    Files.copy(in, file);
                }
            }
        }
        Properties p = new Properties();
        if (Files.exists(file)) {
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            }
        }
        return new Config(p);
    }

    long budgetBytes() {
        return Runtime.getRuntime().maxMemory() / 100L * memoryBudgetPercent;
    }

    private static List<InetSocketAddress> parseTargets(String raw) {
        List<InetSocketAddress> out = new ArrayList<>();
        for (String s : raw.split(",")) {
            String t = s.trim();
            if (t.isEmpty()) {
                continue;
            }
            int i = t.lastIndexOf(':');
            String host = i > 0 ? t.substring(0, i) : t;
            int port = i > 0 ? Integer.parseInt(t.substring(i + 1).trim()) : 443;
            out.add(InetSocketAddress.createUnresolved(host, port));
        }
        return List.copyOf(out);
    }

    private static int intOf(Properties p, String k, int def) {
        try {
            return Integer.parseInt(p.getProperty(k, String.valueOf(def)).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
