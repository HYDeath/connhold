package io.github.hydeath.connhold.compat;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** 1.21.11+ / 26.x：Mojang 映射中的 Identifier。 */
public final class Ids {
	private Ids() {
	}

	public static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> payloadType(String namespace, String path) {
		return new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath(namespace, path));
	}
}
