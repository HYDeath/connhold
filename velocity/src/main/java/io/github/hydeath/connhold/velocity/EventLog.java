package io.github.hydeath.connhold.velocity;

import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/** 事件日志：只写服务器本地文件，不外发。 */
final class EventLog {

    private final Path file;
    private final boolean enabled;
    private final Logger log;

    EventLog(Path dir, boolean enabled, Logger log) {
        this.file = dir.resolve("events.log");
        this.enabled = enabled;
        this.log = log;
    }

    synchronized void write(String type, long id, long start, long now, int online, int silent,
                            int held, int recovered, int dropped) {
        if (!enabled) {
            return;
        }
        String line = String.format(
                "{\"time\":\"%s\",\"type\":\"%s\",\"event\":%d,\"start\":\"%s\",\"durationMs\":%d,"
                        + "\"online\":%d,\"silent\":%d,\"held\":%d,\"recovered\":%d,\"dropped\":%d}%n",
                Instant.ofEpochMilli(now), type, id, Instant.ofEpochMilli(start), now - start,
                online, silent, held, recovered, dropped);
        try {
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.debug("[ConnHold] 写事件日志失败", e);
        }
    }
}
