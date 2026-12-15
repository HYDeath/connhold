package io.github.hydeath.connhold.compat;

import io.github.hydeath.connhold.net.AckPayload;
import io.github.hydeath.connhold.net.HelloPayload;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

/** Fabric API（26.x 新版）：serverboundPlay / clientboundPlay。 */
public final class NetCompat {
	private NetCompat() {
	}

	public static void registerPayloads() {
		PayloadTypeRegistry.serverboundPlay().register(HelloPayload.TYPE, HelloPayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(AckPayload.TYPE, AckPayload.CODEC);
	}
}
