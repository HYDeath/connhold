package io.github.hydeath.connhold.net;

import io.github.hydeath.connhold.compat.Ids;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 客户端请求升级到 v2 可恢复传输通道。 */
public record UpgradeReqPayload(long sessionId) implements CustomPacketPayload {

	public static final Type<UpgradeReqPayload> TYPE = Ids.payloadType("connhold", "upgrade_req");
	public static final StreamCodec<FriendlyByteBuf, UpgradeReqPayload> CODEC = StreamCodec.of(
			(buf, p) -> buf.writeLong(p.sessionId()),
			buf -> new UpgradeReqPayload(buf.readLong())
	);

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
