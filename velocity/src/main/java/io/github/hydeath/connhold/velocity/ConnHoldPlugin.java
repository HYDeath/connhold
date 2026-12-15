package io.github.hydeath.connhold.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Plugin(
        id = "connhold",
        name = "ConnHold",
        version = "0.1.0",
        description = "网络波动断流时保持玩家不掉线；不修改任何登录与验证逻辑。",
        authors = {"HYDeath"}
)
public final class ConnHoldPlugin {

    static final MinecraftChannelIdentifier HELLO = MinecraftChannelIdentifier.create("connhold", "hello");
    static final MinecraftChannelIdentifier ACK = MinecraftChannelIdentifier.create("connhold", "ack");
    static final int PROTOCOL = 1;

    private final ProxyServer proxy;
    private final Logger log;
    private final Path dataDir;

    private final Map<UUID, PlayerGuard> guards = new ConcurrentHashMap<>();
    private Config cfg;
    private NetworkMonitor monitor;
    private HoldCoordinator coordinator;
    private EgressProbe probe;
    private ScheduledExecutorService loop;
    private volatile boolean enabled;

    @Inject
    public ConnHoldPlugin(ProxyServer proxy, Logger log, @DataDirectory Path dataDir) {
        this.proxy = proxy;
        this.log = log;
        this.dataDir = dataDir;
    }

    @Subscribe
    public void onInit(ProxyInitializeEvent e) {
        try {
            VelocityInternals.selfCheck(proxy.getClass().getClassLoader());
        } catch (ReflectiveOperationException | RuntimeException ex) {
            log.error("[ConnHold] 当前 Velocity 版本内部接口不兼容，插件不启用（玩家行为保持原版）：{}", ex.toString());
            return;
        }
        try {
            cfg = Config.load(dataDir);
        } catch (Exception ex) {
            log.error("[ConnHold] 读取配置失败，插件不启用", ex);
            return;
        }
        EventLog eventLog = new EventLog(dataDir, cfg.eventLog, log);
        coordinator = new HoldCoordinator(proxy, cfg, log);
        monitor = new NetworkMonitor(cfg, log, eventLog);
        coordinator.setMonitor(monitor);
        probe = new EgressProbe(cfg.probeTargets, cfg.probeTimeoutMs);

        proxy.getChannelRegistrar().register(HELLO, ACK);

        loop = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "connhold-monitor");
            t.setDaemon(true);
            return t;
        });
        loop.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
        enabled = true;
        log.info("[ConnHold] 已启用：装 MOD 保持 {}s，未装 MOD 保持 {}s，探测目标 {}",
                cfg.modHoldMs / 1000, cfg.vanillaHoldMs / 1000, cfg.probeTargets);
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent e) {
        enabled = false;
        if (loop != null) {
            loop.shutdownNow();
        }
        if (probe != null) {
            probe.shutdown();
        }
    }

    private void tick() {
        try {
            int ok = probe.probeOnce();
            monitor.tick(ok, guards.values());
            // 为每个玩家当前的后端连接补装 KeepAlive 代答处理器（切服后会换新连接）
            for (PlayerGuard g : guards.values()) {
                if (!g.isActive()) {
                    continue;
                }
                Optional<Player> p = proxy.getPlayer(g.uuid);
                if (p.isEmpty()) {
                    continue;
                }
                Object server = VelocityInternals.connectedServer(p.get());
                if (server != null) {
                    coordinator.ensureInterceptor(VelocityInternals.backendChannel(server), g);
                }
            }
        } catch (Throwable t) {
            log.warn("[ConnHold] 监测循环异常：{}", t.toString());
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent e) {
        if (!enabled) {
            return;
        }
        Player player = e.getPlayer();
        try {
            Channel ch = VelocityInternals.playerChannel(player);
            long readTimeout = proxy.getConfiguration().getReadTimeout();
            PlayerGuard guard = new PlayerGuard(player.getUniqueId(), readTimeout, monitor, coordinator);
            ch.eventLoop().execute(() -> {
                ChannelPipeline pipe = ch.pipeline();
                if (!ch.isActive()) {
                    return;
                }
                if (pipe.get(VelocityInternals.READ_TIMEOUT) != null) {
                    pipe.replace(VelocityInternals.READ_TIMEOUT, VelocityInternals.READ_TIMEOUT, guard);
                    guards.put(player.getUniqueId(), guard);
                } else {
                    log.debug("[ConnHold] {} 的连接上没有 read-timeout，跳过", player.getUsername());
                }
            });
        } catch (RuntimeException ex) {
            log.warn("[ConnHold] 为 {} 安装保持处理器失败，该玩家按原版处理：{}", player.getUsername(), ex.toString());
        }
    }

    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent e) {
        if (!enabled) {
            return;
        }
        Player player = e.getPlayer();
        PlayerGuard g = guards.get(player.getUniqueId());
        if (g == null || !g.isActive()) {
            return;
        }
        try {
            Object server = VelocityInternals.connectedServer(player);
            if (server != null) {
                coordinator.ensureInterceptor(VelocityInternals.backendChannel(server), g);
            }
        } catch (RuntimeException ignored) {
        }
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent e) {
        guards.remove(e.getPlayer().getUniqueId());
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent e) {
        if (!e.getIdentifier().equals(HELLO) && !e.getIdentifier().equals(ACK)) {
            return;
        }
        // 本插件的通道一律不转发
        e.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!enabled || !(e.getSource() instanceof Player player) || !e.getIdentifier().equals(HELLO)) {
            return; // 后端伪造的消息直接丢弃
        }
        int proto = readVarInt(e.getData());
        if (proto < 1) {
            return;
        }
        PlayerGuard g = guards.get(player.getUniqueId());
        if (g != null) {
            g.markHasMod();
        }
        player.sendPluginMessage(ACK, ackPayload());
    }

    private byte[] ackPayload() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8);
        writeVarInt(out, PROTOCOL);
        writeVarInt(out, (int) (cfg.modHoldMs / 1000));
        writeVarInt(out, (int) (cfg.modRecoverMs / 1000));
        return out.toByteArray();
    }

    static int readVarInt(byte[] data) {
        int value = 0;
        for (int i = 0; i < Math.min(5, data.length); i++) {
            byte b = data[i];
            value |= (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        return -1;
    }

    static void writeVarInt(ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }
}
