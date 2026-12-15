package io.github.hydeath.connhold.net;

import io.github.hydeath.connhold.compat.Ids;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** S→C {@code connhold:ack}：VarInt protocolVersion + VarInt holdSeconds + VarInt recoverSeconds。 */
public record AckPayload(int protocolVersion, int holdSeconds, int recoverSeconds) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<AckPayload> TYPE = Ids.payloadType("connhold", "ack");

	public static final StreamCodec<ByteBuf, AckPayload> CODEC = StreamCodec.composite(
			ByteBufCodecs.VAR_INT, AckPayload::protocolVersion,
			ByteBufCodecs.VAR_INT, AckPayload::holdSeconds,
			ByteBufCodecs.VAR_INT, AckPayload::recoverSeconds,
			AckPayload::new);

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
