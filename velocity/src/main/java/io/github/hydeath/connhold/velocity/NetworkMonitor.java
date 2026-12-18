package io.github.hydeath.connhold.velocity;

import org.slf4j.Logger;

import java.util.Collection;

/**
 * 断流事件判定 + 保持策略。
 *
 * <p>防活死人的硬性规则全部集中在 {@link #shouldHold}：
 * <ul>
 *   <li>没有事件时永远返回 false（行为与原版完全一致）；</li>
 *   <li>保持时长从"最后一次收到真实客户端数据"开始算，有硬上限；</li>
 *   <li>事件开始前就已静默的玩家不保持；</li>
 *   <li>网络恢复后限时内没有真实数据的玩家立即释放；</li>
 *   <li>单次事件有总时长熔断。</li>
 * </ul>
 */
final class NetworkMonitor {

    /** 判定"静默"的阈值。原版客户端至少每秒发一次位置包，3 秒无数据即异常。 */
    static final long SILENT_MS = 3000;
    /** 事件开始前多久就已静默的玩家不予保持。 */
    static final long PRE_EVENT_SLACK_MS = 5000;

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
    private long firstFailAt;
    private long lastProbeSuccessAt;

    // 事件状态（monitor 线程写，netty 线程读）
    private volatile boolean active;
    private volatile long eventStart;
    private volatile long recoveredAt;
    private volatile long eventId;

    // 统计
    private int heldThisEvent;
    private int recoveredThisEvent;
    private int droppedThisEvent;

    NetworkMonitor(Config cfg, Logger log, EventLog eventLog) {
        this.cfg = cfg;
        this.log = log;
        this.eventLog = eventLog;
        this.lastProbeSuccessAt = 0L; // 探测成功过一次才视为可用
    }

    /** 每秒调用一次（monitor 线程）。 */
    void tick(int probeOk, Collection<PlayerGuard> guards) {
        long now = System.currentTimeMillis();
        boolean probesAvailable = probeOk >= 0;
        boolean allFail = probesAvailable && probeOk == 0;

        if (probesAvailable && probeOk > 0) {
            lastProbeSuccessAt = now;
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
                firstFailAt = now;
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
            if (now - g.lastRead() >= SILENT_MS) {
                silent++;
            }
        }

        // 探测目标长期不可达（例如出口限制），视为探测不可用，只靠集体静默判定并提高人数门槛
        boolean probeHealthy = probesAvailable && now - lastProbeSuccessAt < 10 * 60 * 1000L;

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
                startEvent(now, probeHealthy && firstFailAt > 0 ? firstFailAt : now - SILENT_MS, online, silent);
            }
            return;
        }

        // 事件进行中
        boolean recovered = probeHealthy ? okRounds >= 3 : silent * 2 < Math.max(1, online);
        if (recovered && recoveredAt == 0) {
            recoveredAt = now;
            log.info("[ConnHold] 网络已恢复，等待被保持的玩家续上（事件 #{}）", eventId);
        } else if (!recovered && recoveredAt != 0 && (probeHealthy ? (failRounds >= 2 || failInWindow >= 3) : true)) {
            recoveredAt = 0; // 再次断流，事件延续
        }
        boolean tailDone = recoveredAt != 0 && now - recoveredAt > cfg.recoveryTailMs;
        boolean hardCap = now - eventStart > cfg.eventMaxMs;
        if (tailDone || hardCap) {
            endEvent(now, hardCap ? "达到事件总时长上限" : "恢复");
        }
    }

    private synchronized void startEvent(long now, long start, int online, int silent) {
        eventId++;
        eventStart = start;
        recoveredAt = 0;
        heldThisEvent = 0;
        recoveredThisEvent = 0;
        droppedThisEvent = 0;
        active = true;
        log.warn("[ConnHold] 检测到网络波动断流（事件 #{}），在线 {} 人，静默 {} 人，开始保持", eventId, online, silent);
        eventLog.write("event_start", eventId, start, now, online, silent, 0, 0, 0);
    }

    private synchronized void endEvent(long now, String reason) {
        active = false;
        log.info("[ConnHold] 断流事件 #{} 结束（{}），保持 {} 人，续上 {} 人，掉线 {} 人，持续 {}s",
                eventId, reason, heldThisEvent, recoveredThisEvent, droppedThisEvent, (now - eventStart) / 1000);
        eventLog.write("event_end", eventId, eventStart, now, 0, 0, heldThisEvent, recoveredThisEvent, droppedThisEvent);
        recoveredAt = 0;
    }

    /** 保持判定（任意线程调用）。所有防活死人规则都在这里。 */
    boolean shouldHold(PlayerGuard g, long now) {
        if (!active) {
            return false;
        }
        long start = eventStart;
        long last = g.lastRead();
        if (last < start - PRE_EVENT_SLACK_MS) {
            return false; // 事件之前就已经静默
        }
        boolean mod = g.hasMod();
        long idle = now - last;
        if (idle > (mod ? cfg.modHoldMs : cfg.vanillaHoldMs)) {
            return false; // 硬上限
        }
        long rec = recoveredAt;
        if (rec != 0 && now - rec > (mod ? cfg.modRecoverMs : cfg.vanillaRecoverMs)) {
            return false; // 网络已恢复但该玩家没回来
        }
        if (now - start > cfg.eventMaxMs) {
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
