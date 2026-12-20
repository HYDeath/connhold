package io.github.hydeath.connhold.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.PostOrder;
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
    static final MinecraftChannelIdentifier UPGRADE_REQ = MinecraftChannelIdentifier.create("connhold", "upgrade_req");
    static final MinecraftChannelIdentifier UPGRADE_OK = MinecraftChannelIdentifier.create("connhold", "upgrade_ok");
    static final int PROTOCOL = 2;

    private final ProxyServer proxy;
    private final Logger log;
    private final Path dataDir;

    private final Map<UUID, PlayerGuard> guards = new ConcurrentHashMap<>();
    private final SessionRegistry registry = new SessionRegistry();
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

    @Subscribe(order = PostOrder.LAST)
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

        try {
            VelocityInternals.wrapServerInitializer(proxy,
                    prev -> new ConnHoldChannelInitializer(prev, registry, monitor, coordinator, log));
        } catch (ReflectiveOperationException | RuntimeException ex) {
            log.error("[ConnHold] 无法注入网络层入口包装器，插件不启用：{}", ex.toString());
            return;
        }

        proxy.getChannelRegistrar().register(HELLO, ACK, UPGRADE_REQ, UPGRADE_OK);

        loop = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "connhold-monitor");
            t.setDaemon(true);
            return t;
        });
        loop.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
        enabled = true;
        log.info("[ConnHold] 已启用 v{}：装 MOD 保持 {}s，未装 MOD 保持 {}s，探测目标 {}",
                PROTOCOL, cfg.modHoldMs / 1000, cfg.vanillaHoldMs / 1000, cfg.probeTargets);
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
            for (Player online : proxy.getAllPlayers()) {
                if (!guards.containsKey(online.getUniqueId())) {
                    ensureGuardInstalled(online);
                }
            }
            int ok = probe.probeOnce();
            monitor.tick(ok, guards.values());
            for (HoldSession s : registry.all()) {
                s.checkDetachedHoldExpiry();
            }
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
                    coordinator.protectStaleKeepAlive(p.get(), g);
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
        ensureGuardInstalled(e.getPlayer());
    }

    private void ensureGuardInstalled(Player player) {
        try {
            Channel ch = VelocityInternals.playerChannel(player);
            long readTimeout = proxy.getConfiguration().getReadTimeout();
            PlayerGuard guard = new PlayerGuard(player.getUniqueId(), readTimeout, monitor, coordinator);
            ch.eventLoop().execute(() -> {
                if (guards.containsKey(player.getUniqueId())) {
                    return;
                }
                ChannelPipeline pipe = ch.pipeline();
                if (!ch.isActive()) {
                    log.warn("[ConnHold] {} 安装时通道已非活跃，跳过", player.getUsername());
                    return;
                }
                if (pipe.get(VelocityInternals.READ_TIMEOUT) != null) {
                    pipe.replace(VelocityInternals.READ_TIMEOUT, VelocityInternals.READ_TIMEOUT, guard);
                    guards.put(player.getUniqueId(), guard);
                    if (ch instanceof RelayChannel rc && rc.session() != null) {
                        rc.session().attachGuard(guard);
                    }
                } else {
                    log.warn("[ConnHold] {} 的连接上没有 read-timeout（现有 handler: {}），跳过",
                            player.getUsername(), pipe.names());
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
        if (g == null) {
            ensureGuardInstalled(player);
            return;
        }
        if (!g.isActive()) {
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
        MinecraftChannelIdentifier id = e.getIdentifier() instanceof MinecraftChannelIdentifier mci ? mci : null;
        if (id == null || (!id.equals(HELLO) && !id.equals(ACK) && !id.equals(UPGRADE_REQ) && !id.equals(UPGRADE_OK))) {
            return;
        }
        // 本插件的通道一律不转发
        e.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!enabled || !(e.getSource() instanceof Player player)) {
            return; // 后端伪造的消息直接丢弃
        }
        if (id.equals(HELLO)) {
            handleHello(player, e.getData());
        } else if (id.equals(UPGRADE_REQ)) {
            handleUpgradeReq(player, e.getData());
        }
    }

    private void handleHello(Player player, byte[] data) {
        int proto = readVarInt(data);
        if (proto < 1) {
            return;
        }
        PlayerGuard g = guards.get(player.getUniqueId());
        if (g != null) {
            g.markHasMod();
        }
        Channel ch = VelocityInternals.playerChannel(player);
        if (ch instanceof RelayChannel rc && rc.session() != null) {
            rc.session().markModClient();
        }
        if (proto >= 2 && ch instanceof RelayChannel rc && rc.session() != null) {
            HoldSession session = rc.session();
            rc.eventLoop().execute(() -> {
                if (!player.isActive() || !rc.isActive()) {
                    return;
                }
                PlayerGuard g2 = guards.get(player.getUniqueId());
                if (g2 != null) {
                    g2.markHasMod();
                }
                if (session.sessionId() == 0) {
                    registry.issueCredentials(session);
                }
                player.sendPluginMessage(ACK, ackPayloadV2(session.sessionId(), session.token()));
            });
            return;
        }
        player.sendPluginMessage(ACK, ackPayloadV1());
    }

    private void handleUpgradeReq(Player player, byte[] data) {
        if (data.length < 8) {
            return;
        }
        long reqSessionId = readLongBE(data);
        Channel ch = VelocityInternals.playerChannel(player);
        if (!(ch instanceof RelayChannel rc) || rc.session() == null) {
            return;
        }
        HoldSession session = rc.session();
        rc.eventLoop().execute(() -> {
            if (!player.isActive() || !rc.isActive() || session.sessionId() != reqSessionId || session.sessionId() == 0) {
                return;
            }
            player.sendPluginMessage(UPGRADE_OK, writeLongBE(session.sessionId()));
            session.enterAwaitingSyn();
        });
    }

    private byte[] ackPayloadV1() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8);
        writeVarInt(out, 1);
        writeVarInt(out, (int) (cfg.modHoldMs / 1000));
        writeVarInt(out, (int) (cfg.modRecoverMs / 1000));
        return out.toByteArray();
    }

    private byte[] ackPayloadV2(long sessionId, byte[] token16) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32);
        writeVarInt(out, PROTOCOL);
        writeVarInt(out, (int) (cfg.modHoldMs / 1000));
        writeVarInt(out, (int) (cfg.modRecoverMs / 1000));
        byte[] sid = writeLongBE(sessionId);
        out.write(sid, 0, sid.length);
        out.write(token16, 0, 16);
        return out.toByteArray();
    }

    private static byte[] writeLongBE(long v) {
        byte[] b = new byte[8];
        for (int i = 7; i >= 0; i--) {
            b[i] = (byte) (v & 0xFF);
            v >>>= 8;
        }
        return b;
    }

    private static long readLongBE(byte[] b) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (b[i] & 0xFFL);
        }
        return v;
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
