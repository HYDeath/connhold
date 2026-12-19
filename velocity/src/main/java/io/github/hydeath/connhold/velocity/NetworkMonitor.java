package io.github.hydeath.connhold.velocity;

import org.slf4j.Logger;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

/**
 * 断流事件判定 + 保持策略。
 *
 * <p>防活死人的硬性规则全部集中在 {@link #shouldHold}：
 * <ul>
 *   <li>没有事件时永远返回 false（行为与原版完全一致）；</li>
 *   <li>保持时长从"最后一次收到真实客户端数据"开始算，使用单调时钟 {@link System#nanoTime()} 免疫 NTP/宿主机时钟跳变；</li>
 *   <li>事件开始前就已静默的玩家不保持；</li>
 *   <li>网络恢复后限时内没有真实数据的玩家立即释放；</li>
 *   <li>单次事件有总时长熔断。</li>
 * </ul>
 */
final class NetworkMonitor {

    /** 判定"静默"的阈值。原版客户端至少每秒发一次位置包，3 秒无数据即异常。 */
    static final long SILENT_NANOS = TimeUnit.SECONDS.toNanos(3);
    /** 事件开始前多久就已静默的玩家不予保持。 */
    static final long PRE_EVENT_SLACK_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long PROBE_HEALTHY_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(10);
    private static final int RECOVERY_OK_ROUNDS = 5;

    private final Config cfg;
    private final Logger log;
    private final EventLog eventLog;

    // 探测状态（仅 monitor 线程写）
    private static final int WINDOW_SIZE = 6;
    private final boolean[] recentFails = new boolean[WINDOW_SIZE];
    private int windowIdx;
    private int failInWindow;
    private int failRounds;
    private int okRounds;
    private boolean hasFirstFail;
    private long firstFailNanos;
    private boolean hasProbeSuccess;
    private long lastProbeSuccessNanos;

    // 事件状态（monitor 线程写，netty 线程读）
    private volatile boolean active;
    private volatile long eventStartNanos;
    private volatile long eventStartWallMs;
    private volatile boolean hasRecovered;
    private volatile long recoveredNanos;
    private volatile long eventId;

    // 统计
    private int heldThisEvent;
    private int recoveredThisEvent;
    private int droppedThisEvent;

    NetworkMonitor(Config cfg, Logger log, EventLog eventLog) {
        this.cfg = cfg;
        this.log = log;
        this.eventLog = eventLog;
    }

    /** 每秒调用一次（monitor 线程）。 */
    void tick(int probeOk, Collection<PlayerGuard> guards) {
        long now = System.nanoTime();
        long wallNow = System.currentTimeMillis();
        boolean probesAvailable = probeOk >= 0;
        boolean allFail = probesAvailable && probeOk == 0;

        if (probesAvailable && probeOk > 0) {
            hasProbeSuccess = true;
            lastProbeSuccessNanos = now;
        }
        if (probesAvailable) {
            boolean prev = recentFails[windowIdx];
            recentFails[windowIdx] = allFail;
            windowIdx = (windowIdx + 1) % WINDOW_SIZE;
            if (prev != allFail) {
                failInWindow += allFail ? 1 : -1;
            }
        }
        if (allFail) {
            if (failRounds == 0 && failInWindow <= 1) {
                hasFirstFail = true;
                firstFailNanos = now;
            }
            failRounds++;
            okRounds = 0;
        } else {
            okRounds++;
            failRounds = 0;
        }

        int online = 0;
        int silent = 0;
        for (PlayerGuard g : guards) {
            if (!g.isActive()) {
                continue;
            }
            online++;
            if (now - g.lastReadNanos() >= SILENT_NANOS) {
                silent++;
            }
        }

        // 探测目标长期不可达（例如出口限制），视为探测不可用，只靠集体静默判定并提高人数门槛
        boolean probeHealthy = probesAvailable && hasProbeSuccess && now - lastProbeSuccessNanos < PROBE_HEALTHY_WINDOW_NANOS;

        if (!active) {
            boolean start;
            if (probeHealthy) {
                boolean probeOutage = failRounds >= 2 || failInWindow >= 3;
                boolean strongProbeOutage = failRounds >= 4 || failInWindow >= 4;
                boolean massSilent = online >= 2 && silent >= 2 && silent * 2 >= online;
                boolean soloOutage = online == 1 && silent == 1 && (failRounds >= 4 || failInWindow >= 4);
                start = (probeOutage && massSilent) || (strongProbeOutage && online >= 1) || soloOutage;
            } else {
                start = online >= 3 && silent >= 3 && silent * 2 >= online;
            }
            if (start) {
                long startNanos = probeHealthy && hasFirstFail ? firstFailNanos : now - SILENT_NANOS;
                long elapsedSinceStartMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(now - startNanos));
                startEvent(now, wallNow, startNanos, wallNow - elapsedSinceStartMs, online, silent);
            }
            return;
        }

        // 事件进行中：连续 5 轮探测恢复才标记恢复，避免超高延迟+高丢包下因偶发低抖动样本提前放行超时
        boolean recovered = probeHealthy ? okRounds >= RECOVERY_OK_ROUNDS : silent * 2 < Math.max(1, online);
        if (recovered && !hasRecovered) {
            recoveredNanos = now;
            hasRecovered = true;
            log.info("[ConnHold] 网络已恢复，等待被保持的玩家续上（事件 #{}）", eventId);
        } else if (!recovered && hasRecovered && (!probeHealthy || failRounds >= 2 || failInWindow >= 3)) {
            hasRecovered = false; // 再次断流，事件延续
            hasFirstFail = true;
            firstFailNanos = now;
        }
        boolean tailDone = hasRecovered && now - recoveredNanos > TimeUnit.MILLISECONDS.toNanos(cfg.recoveryTailMs);
        boolean hardCap = now - eventStartNanos > TimeUnit.MILLISECONDS.toNanos(cfg.eventMaxMs);
        if (tailDone || hardCap) {
            endEvent(now, wallNow, hardCap ? "达到事件总时长上限" : "恢复");
        }
    }

    private synchronized void startEvent(long nowNanos, long wallNow, long startNanos, long startWallMs, int online, int silent) {
        eventId++;
        eventStartNanos = startNanos;
        eventStartWallMs = startWallMs;
        hasRecovered = false;
        heldThisEvent = 0;
        recoveredThisEvent = 0;
        droppedThisEvent = 0;
        active = true;
        log.warn("[ConnHold] 检测到网络波动断流（事件 #{}），在线 {} 人，静默 {} 人，开始保持", eventId, online, silent);
        eventLog.write("event_start", eventId, startWallMs, wallNow, online, silent, 0, 0, 0);
    }

    private synchronized void endEvent(long nowNanos, long wallNow, String reason) {
        active = false;
        hasRecovered = false;
        hasFirstFail = false;
        long durSec = Math.max(0L, TimeUnit.NANOSECONDS.toSeconds(nowNanos - eventStartNanos));
        log.info("[ConnHold] 断流事件 #{} 结束（{}），保持 {} 人，续上 {} 人，掉线 {} 人，持续 {}s",
                eventId, reason, heldThisEvent, recoveredThisEvent, droppedThisEvent, durSec);
        eventLog.write("event_end", eventId, eventStartWallMs, wallNow, 0, 0, heldThisEvent, recoveredThisEvent, droppedThisEvent);
    }

    /** 保持判定（任意线程调用）。所有防活死人规则都在这里。 */
    boolean shouldHold(PlayerGuard g) {
        return shouldHold(g, System.nanoTime());
    }

    boolean shouldHold(PlayerGuard g, long nowNanos) {
        if (!active) {
            return false;
        }
        long start = eventStartNanos;
        long last = g.lastReadNanos();
        if (last - (start - PRE_EVENT_SLACK_NANOS) < 0) {
            return false; // 事件之前就已经静默
        }
        boolean mod = g.hasMod();
        long idle = nowNanos - last;
        long maxHoldNanos = TimeUnit.MILLISECONDS.toNanos(mod ? cfg.modHoldMs : cfg.vanillaHoldMs);
        if (idle > maxHoldNanos) {
            return false; // 硬上限
        }
        if (hasRecovered) {
            long rec = recoveredNanos;
            long maxRecNanos = TimeUnit.MILLISECONDS.toNanos(mod ? cfg.modRecoverMs : cfg.vanillaRecoverMs);
            if (nowNanos - rec > maxRecNanos) {
                return false; // 网络已恢复但该玩家没回来
            }
        }
        if (nowNanos - start > TimeUnit.MILLISECONDS.toNanos(cfg.eventMaxMs)) {
            return false; // 事件熔断
        }
        return true;
    }

    synchronized void onHoldStart() {
        heldThisEvent++;
    }

    synchronized void onHoldEnd(boolean recovered) {
        if (recovered) {
            recoveredThisEvent++;
        } else {
            droppedThisEvent++;
        }
    }

    boolean isActive() {
        return active;
    }
}
