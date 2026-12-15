package io.github.hydeath.connhold.compat;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** 1.21 – 1.21.10：Mojang 映射中的 ResourceLocation。 */
public final class Ids {
	private Ids() {
	}

	public static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> payloadType(String namespace, String path) {
		return new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(namespace, path));
	}
}
