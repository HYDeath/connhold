package io.github.hydeath.connhold.velocity;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Consumer;

/**
 * 按字节偏移量索引的有界重放环形队列，仅在 v2 帧模式升级后使用。
 * 使用 8KB 聚合块合并小包，避免百人断流期间大量小对象放大堆内存。
 */
final class SendRing {

    private static final int SLAB_SIZE = 8192;

    private static final class Block {
        final long startSeq;
        final byte[] buf;
        int len;

        Block(long startSeq, int cap) {
            this.startSeq = startSeq;
            this.buf = new byte[cap];
        }

        long endSeq() {
            return startSeq + len;
        }
    }

    private final Deque<Block> blocks = new ArrayDeque<>();
    private long baseSeq;
    private long nextSeq;
    private long bufferedBytes;

    long baseSeq() {
        return baseSeq;
    }

    long nextSeq() {
        return nextSeq;
    }

    long bufferedBytes() {
        return bufferedBytes;
    }

    /** 将一段待发送字节追加到重放队列；若超过上限返回 false（不写入）。 */
    boolean append(byte[] data, long maxBytes) {
        if (data.length == 0) {
            return true;
        }
        if (bufferedBytes + data.length > maxBytes) {
            return false;
        }
        int off = 0;
        while (off < data.length) {
            Block tail = blocks.peekLast();
            if (tail == null || tail.len == tail.buf.length) {
                int cap = Math.max(SLAB_SIZE, Math.min(65536, data.length - off));
                if (bufferedBytes + cap > maxBytes) {
                    cap = Math.max(data.length - off, (int) (maxBytes - bufferedBytes));
                    if (cap < data.length - off) {
                        return false;
                    }
                }
                tail = new Block(nextSeq, cap);
                blocks.addLast(tail);
                bufferedBytes += cap;
            }
            int n = Math.min(data.length - off, tail.buf.length - tail.len);
            System.arraycopy(data, off, tail.buf, tail.len, n);
            tail.len += n;
            off += n;
            nextSeq += n;
        }
        return true;
    }

    /** 对端确认已收到 {@code ackSeq} 之前的所有字节，释放已确认块。 */
    void ack(long ackSeq) {
        long target = Math.min(ackSeq, nextSeq);
        if (target <= baseSeq) {
            return;
        }
        while (!blocks.isEmpty()) {
            Block head = blocks.peekFirst();
            if (head.endSeq() <= target) {
                blocks.removeFirst();
                bufferedBytes -= head.buf.length;
            } else {
                break;
            }
        }
        baseSeq = target;
    }

    /**
     * 从 {@code fromSeq} 开始依次生成待重放数据分片。
     * 若 {@code fromSeq} 超出已保留窗口（小于 {@link #baseSeq} 或大于 {@link #nextSeq}），返回 false。
     */
    boolean replayFrom(long fromSeq, ByteBufAllocator alloc, Consumer<ByteBuf> sink) {
        if (fromSeq < baseSeq || fromSeq > nextSeq) {
            return false;
        }
        for (Block b : blocks) {
            long end = b.endSeq();
            if (end <= fromSeq) {
                continue;
            }
            int offset = fromSeq > b.startSeq ? (int) (fromSeq - b.startSeq) : 0;
            int len = b.len - offset;
            if (len > 0) {
                ByteBuf slice = alloc.buffer(len);
                slice.writeBytes(b.buf, offset, len);
                sink.accept(slice);
            }
        }
        return true;
    }

    void clear() {
        blocks.clear();
        bufferedBytes = 0;
    }
}
