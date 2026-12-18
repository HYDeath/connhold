package io.github.hydeath.connhold.net;

import io.github.hydeath.connhold.compat.Ids;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** S→C {@code connhold:ack}：v1 为 3 个 VarInt；v2 追加 sessionId(8B) + token(16B)。 */
public record AckPayload(int protocolVersion, int holdSeconds, int recoverSeconds, long sessionId, byte[] token)
		implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<AckPayload> TYPE = Ids.payloadType("connhold", "ack");

	public static final StreamCodec<FriendlyByteBuf, AckPayload> CODEC = StreamCodec.of(
			(buf, p) -> {
				buf.writeVarInt(p.protocolVersion());
				buf.writeVarInt(p.holdSeconds());
				buf.writeVarInt(p.recoverSeconds());
				if (p.protocolVersion() >= 2 && p.token() != null) {
					buf.writeLong(p.sessionId());
					buf.writeBytes(p.token(), 0, 16);
				}
			},
			buf -> {
				int proto = buf.readVarInt();
				int hold = buf.readVarInt();
				int rec = buf.readVarInt();
				long sid = 0;
				byte[] tok = null;
				if (proto >= 2 && buf.readableBytes() >= 24) {
					sid = buf.readLong();
					tok = new byte[16];
					buf.readBytes(tok);
				}
				return new AckPayload(proto, hold, rec, sid, tok);
			});

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
