package io.github.hydeath.connhold.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** 26.2+：Gui#hud → Hud#setOverlayMessage。必须在客户端主线程调用。 */
public final class HudCompat {
	private HudCompat() {
	}

	public static void showOverlay(Minecraft mc, Component text) {
		if (mc.gui != null && mc.gui.hud != null) {
			mc.gui.hud.setOverlayMessage(text, false);
		}
	}
}
