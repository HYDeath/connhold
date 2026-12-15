package io.github.hydeath.connhold.net;

import io.github.hydeath.connhold.compat.Ids;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** C→S {@code connhold:hello}：VarInt protocolVersion + String modVersion。 */
public record HelloPayload(int protocolVersion, String modVersion) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<HelloPayload> TYPE = Ids.payloadType("connhold", "hello");

	public static final StreamCodec<ByteBuf, HelloPayload> CODEC = StreamCodec.composite(
			ByteBufCodecs.VAR_INT, HelloPayload::protocolVersion,
			ByteBufCodecs.stringUtf8(256), HelloPayload::modVersion,
			HelloPayload::new);

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
