package io.github.hydeath.connhold.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * 访问 Velocity 内部实现（3.4.0 – 4.4.x 已核对类名与方法签名一致）。
 * 只读取连接对象与 KeepAlive 包，不接触任何登录 / 验证 / 转发逻辑。
 */
final class VelocityInternals {

    static final String KEEP_ALIVE_CLASS = "com.velocitypowered.proxy.protocol.packet.KeepAlivePacket";
    static final String READ_TIMEOUT = "read-timeout";
    static final String MINECRAFT_DECODER = "minecraft-decoder";

    private static final Map<String, Method> CACHE = new ConcurrentHashMap<>();
    private static volatile Class<?> keepAliveClass;
    private static volatile Method keepAliveGetId;
    private static volatile Method keepAliveSetId;

    private VelocityInternals() {
    }

    private static Object call(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            String key = target.getClass().getName() + "#" + name;
            Method m = CACHE.get(key);
            if (m == null) {
                m = findPublic(target.getClass(), name);
                CACHE.put(key, m);
            }
            return m.invoke(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Velocity 内部接口不兼容: " + name, e);
        }
    }

    private static Method findPublic(Class<?> c, String name) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Method m = k.getMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // 继续向上找
            }
        }
        throw new NoSuchMethodException(c.getName() + "#" + name);
    }

    /** 玩家（客户端侧）的 netty Channel。 */
    static Channel playerChannel(Player player) {
        Object mc = call(player, "getConnection");
        return (Channel) call(mc, "getChannel");
    }

    /** 玩家当前连接的后端（VelocityServerConnection），可能为 null。 */
    static Object connectedServer(Player player) {
        return call(player, "getConnectedServer");
    }

    /** 后端连接的 netty Channel，可能为 null。 */
    static Channel backendChannel(Object serverConnection) {
        Object mc = call(serverConnection, "getConnection");
        return mc == null ? null : (Channel) call(mc, "getChannel");
    }

    @SuppressWarnings("unchecked")
    static Map<Long, Long> pendingPings(Object serverConnection) {
        return (Map<Long, Long>) call(serverConnection, "getPendingPings");
    }

    static boolean isKeepAlive(Object msg) {
        return msg != null && msg.getClass().getName().equals(KEEP_ALIVE_CLASS);
    }

    static long keepAliveId(Object msg) {
        try {
            ensureKeepAlive(msg.getClass().getClassLoader());
            return (long) keepAliveGetId.invoke(msg);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static Object newKeepAlive(ClassLoader proxyLoader, long id) {
        try {
            ensureKeepAlive(proxyLoader);
            Object p = keepAliveClass.getConstructor().newInstance();
            keepAliveSetId.invoke(p, id);
            return p;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void ensureKeepAlive(ClassLoader loader) throws ReflectiveOperationException {
        if (keepAliveClass == null) {
            Class<?> c = Class.forName(KEEP_ALIVE_CLASS, true, loader);
            keepAliveGetId = c.getMethod("getRandomId");
            keepAliveSetId = c.getMethod("setRandomId", long.class);
            keepAliveClass = c;
        }
    }

    /** 启动时自检：确认当前 Velocity 版本的内部接口可用。 */
    static void selfCheck(ClassLoader proxyLoader) throws ReflectiveOperationException {
        ensureKeepAlive(proxyLoader);
        Class<?> player = Class.forName("com.velocitypowered.proxy.connection.client.ConnectedPlayer", false, proxyLoader);
        player.getMethod("getConnection");
        player.getMethod("getConnectedServer");
        Class<?> mc = Class.forName("com.velocitypowered.proxy.connection.MinecraftConnection", false, proxyLoader);
        mc.getMethod("getChannel");
        Class<?> vsc = Class.forName("com.velocitypowered.proxy.connection.backend.VelocityServerConnection", false, proxyLoader);
        vsc.getMethod("getConnection");
        vsc.getMethod("getPendingPings");
        Class<?> vs = Class.forName("com.velocitypowered.proxy.VelocityServer", false, proxyLoader);
        vs.getDeclaredField("cm");
        Class<?> cm = Class.forName("com.velocitypowered.proxy.network.ConnectionManager", false, proxyLoader);
        cm.getMethod("getServerChannelInitializer");
        Class<?> holder = Class.forName("com.velocitypowered.proxy.network.ServerChannelInitializerHolder", false, proxyLoader);
        holder.getMethod("get");
        holder.getMethod("set", ChannelInitializer.class);
    }

    /** 包装 Velocity 的客户端入站 ChannelInitializer，保留已有包装器（如 Ambassador）。 */
    @SuppressWarnings("unchecked")
    static ChannelInitializer<Channel> wrapServerInitializer(
            ProxyServer proxy,
            UnaryOperator<ChannelInitializer<Channel>> wrapper) throws ReflectiveOperationException {
        Field cmField = proxy.getClass().getDeclaredField("cm");
        cmField.setAccessible(true);
        Object cm = cmField.get(proxy);
        Object holder = cm.getClass().getMethod("getServerChannelInitializer").invoke(cm);
        Method get = holder.getClass().getMethod("get");
        Method set = holder.getClass().getMethod("set", ChannelInitializer.class);
        ChannelInitializer<Channel> prev = (ChannelInitializer<Channel>) get.invoke(holder);
        ChannelInitializer<Channel> next = wrapper.apply(prev);
        set.invoke(holder, next);
        return prev;
    }
}
