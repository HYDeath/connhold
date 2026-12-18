package io.github.hydeath.connhold.compat;

import io.github.hydeath.connhold.net.AckPayload;
import io.github.hydeath.connhold.net.HelloPayload;
import io.github.hydeath.connhold.net.UpgradeOkPayload;
import io.github.hydeath.connhold.net.UpgradeReqPayload;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

/** Fabric API（1.21.x – 26.1.x）：playC2S / playS2C。 */
public final class NetCompat {
	private NetCompat() {
	}

	public static void registerPayloads() {
		PayloadTypeRegistry.playC2S().register(HelloPayload.TYPE, HelloPayload.CODEC);
		PayloadTypeRegistry.playS2C().register(AckPayload.TYPE, AckPayload.CODEC);
		PayloadTypeRegistry.playC2S().register(UpgradeReqPayload.TYPE, UpgradeReqPayload.CODEC);
		PayloadTypeRegistry.playS2C().register(UpgradeOkPayload.TYPE, UpgradeOkPayload.CODEC);
	}
}
