package io.github.hydeath.connhold.velocity;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 维护所有活跃的 v2 可续传会话，支持按 {@code (sessionId, token)} 常量时间校验恢复请求。
 */
final class SessionRegistry {

    private final SecureRandom rng = new SecureRandom();
    private final Map<Long, HoldSession> byId = new ConcurrentHashMap<>();

    HoldSession issueCredentials(HoldSession session) {
        long id;
        byte[] token = new byte[16];
        rng.nextBytes(token);
        do {
            id = rng.nextLong();
        } while (id == 0 || byId.putIfAbsent(id, session) != null);
        session.assignCredentials(id, token);
        return session;
    }

    HoldSession authenticate(long sessionId, byte[] token) {
        if (sessionId == 0 || token == null || token.length != 16) {
            return null;
        }
        HoldSession s = byId.get(sessionId);
        if (s == null || !s.isResumable()) {
            return null;
        }
        if (!MessageDigest.isEqual(token, s.token())) {
            return null;
        }
        return s;
    }

    void remove(long sessionId, HoldSession expected) {
        if (sessionId != 0) {
            byId.remove(sessionId, expected);
        }
    }

    Collection<HoldSession> all() {
        return byId.values();
    }
}
