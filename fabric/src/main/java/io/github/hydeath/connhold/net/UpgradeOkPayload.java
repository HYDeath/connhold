package io.github.hydeath.connhold.net;

import io.github.hydeath.connhold.compat.Ids;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 服务端确认暂停下行原始发送并等待客户端发送 v2 FRAME_SYN。 */
public record UpgradeOkPayload(long sessionId) implements CustomPacketPayload {

	public static final Type<UpgradeOkPayload> TYPE = Ids.payloadType("connhold", "upgrade_ok");
	public static final StreamCodec<FriendlyByteBuf, UpgradeOkPayload> CODEC = StreamCodec.of(
			(buf, p) -> buf.writeLong(p.sessionId()),
			buf -> new UpgradeOkPayload(buf.readLong())
	);

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
