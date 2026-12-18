package io.github.hydeath.connhold.transport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Consumer;

/** 客户端 v2 出站字节环形重放缓冲区（8KB 聚合块），保证断线重连后发送流零丢失、按字节偏移续传。 */
final class ClientSendRing {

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
