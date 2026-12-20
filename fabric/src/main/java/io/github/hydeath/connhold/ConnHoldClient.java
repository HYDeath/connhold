package io.github.hydeath.connhold;

import io.github.hydeath.connhold.net.AckPayload;
import io.github.hydeath.connhold.net.HelloPayload;
import io.github.hydeath.connhold.net.UpgradeOkPayload;
import io.github.hydeath.connhold.net.UpgradeReqPayload;
import io.github.hydeath.connhold.probe.NetworkProbe;
import io.github.hydeath.connhold.timeout.HoldTimeoutHandler;
import io.github.hydeath.connhold.transport.ClientOutboundGate;
import io.github.hydeath.connhold.transport.LoopbackBridge;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.timeout.ReadTimeoutHandler;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class ConnHoldClient implements ClientModInitializer {
	public static final String MOD_ID = "connhold";
	public static final int PROTOCOL_VERSION = 2;
	public static final Logger LOGGER = LoggerFactory.getLogger("ConnHold");

	private static String modVersion = "unknown";
	private static volatile LoopbackBridge pendingBridge;
	private static volatile ClientOutboundGate pendingGate;
	private static volatile long pendingSessionId;

	@Override
	public void onInitializeClient() {
		ConnHoldConfig.load();
		modVersion = FabricLoader.getInstance().getModContainer(MOD_ID)
				.map(c -> c.getMetadata().getVersion().getFriendlyString())
				.orElse("unknown");

		io.github.hydeath.connhold.compat.NetCompat.registerPayloads();

		ClientPlayNetworking.registerGlobalReceiver(AckPayload.TYPE, (payload, context) -> onAck(payload));
		ClientPlayNetworking.registerGlobalReceiver(UpgradeOkPayload.TYPE, (payload, context) -> onUpgradeOk(payload));

		// 进入 play 阶段后发送 hello。服务端没装插件时，原版/Paper 会直接忽略未知的自定义负载。
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) ->
				sender.sendPacket(new HelloPayload(PROTOCOL_VERSION, modVersion)));

		// 断开（含经代理切服时离开 play 阶段）：清空状态，若连接仍在则恢复原版超时 handler。
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> resetToVanilla(handler));
	}

	private static void onAck(AckPayload ack) {
		if (ack.protocolVersion() < 1 || ack.protocolVersion() > PROTOCOL_VERSION) {
			LOGGER.info("[ConnHold] 服务端协议版本 {} 与本地 {} 不兼容，保持原版行为", ack.protocolVersion(), PROTOCOL_VERSION);
			return;
		}
		ClientPacketListener listener = net.minecraft.client.Minecraft.getInstance().getConnection();
		if (listener == null) {
			return;
		}
		Connection connection = listener.getConnection();
		if (connection.isMemoryConnection()) {
			return; // 单人游戏 / 局域网内存连接没有超时 handler
		}
		Channel channel = ((io.github.hydeath.connhold.mixin.ConnectionAccessor) connection).connhold$getChannel();
		if (channel == null || !channel.isOpen()) {
			return;
		}

		ConnHoldConfig cfg = ConnHoldConfig.get();
		boolean probeEnabled = cfg.probeEnabled;
		List<NetworkProbe.Target> targets = NetworkProbe.parseTargets(cfg.probeTargets);
		if (probeEnabled) {
			NetworkProbe.warmUp(targets);
		}
		int hold = ack.holdSeconds();
		int recover = ack.recoverSeconds();
		LoopbackBridge bridge = LoopbackBridge.forLocalChannel(channel);

		channel.eventLoop().execute(() -> {
			if (!channel.isOpen()) {
				return;
			}
			ChannelPipeline pipeline = channel.pipeline();
			ChannelHandler current = pipeline.get(HoldTimeoutHandler.HANDLER_NAME);
			HoldTimeoutHandler activeHandler = null;
			if (current instanceof HoldTimeoutHandler mine) {
				mine.updateAck(hold, recover);
				mine.setBridge(bridge);
				activeHandler = mine;
				LOGGER.info("[ConnHold] 已更新服务端参数：保持上限 {}s，恢复窗口 {}s", mine.holdSeconds(), recover);
			} else if (current instanceof ReadTimeoutHandler) {
				HoldTimeoutHandler mine = new HoldTimeoutHandler(hold, recover, probeEnabled, targets);
				mine.setBridge(bridge);
				pipeline.replace(HoldTimeoutHandler.HANDLER_NAME, HoldTimeoutHandler.HANDLER_NAME, mine);
				activeHandler = mine;
				LOGGER.info("[ConnHold] 服务端已启用 ConnHold v{}：保持上限 {}s，恢复窗口 {}s，自诊断{}",
						ack.protocolVersion(), mine.holdSeconds(), recover, probeEnabled ? "开启 " + targets : "关闭");
			} else {
				// 没有原版 timeout handler，或已被其他 MOD 替换：不介入，保持现状
				LOGGER.warn("[ConnHold] 未找到原版 timeout handler（当前：{}），不启用保持",
						current == null ? "无" : current.getClass().getName());
				return;
			}

			if (ack.protocolVersion() >= 2 && ack.token() != null && bridge != null) {
				final HoldTimeoutHandler hRef = activeHandler;
				if (bridge.isFramed()) {
					bridge.updateSessionCallbacks(hold, hRef::onSessionResumed);
					if (pipeline.get("packet_handler") != null && pipeline.get("connhold-gate") == null) {
						ClientOutboundGate gate = new ClientOutboundGate(bridge);
						gate.release();
						pipeline.addBefore("packet_handler", "connhold-gate", gate);
					}
					return;
				}
				if (pipeline.get("packet_handler") == null) {
					return;
				}
				bridge.configureSession(ack.sessionId(), ack.token(), hold, hRef::onSessionResumed);
				ClientOutboundGate gate = new ClientOutboundGate(bridge);
				gate.armOnNextUpgradeReq();
				if (pipeline.get("connhold-gate") != null) {
					pipeline.remove("connhold-gate");
				}
				pipeline.addBefore("packet_handler", "connhold-gate", gate);
				pendingBridge = bridge;
				pendingGate = gate;
				pendingSessionId = ack.sessionId();
				ClientPlayNetworking.send(new UpgradeReqPayload(ack.sessionId()));
			}
		});
	}

	private static void onUpgradeOk(UpgradeOkPayload ok) {
		LoopbackBridge bridge = pendingBridge;
		ClientOutboundGate gate = pendingGate;
		long sid = pendingSessionId;
		pendingBridge = null;
		pendingGate = null;
		pendingSessionId = 0L;
		if (bridge != null && ok.sessionId() == sid) {
			bridge.switchToFramedAndSendSyn(gate);
			LOGGER.info("[ConnHold] 已升级至 v2 可恢复会话（sessionId={}）", sid);
		} else if (gate != null) {
			gate.release();
		}
	}

	private static void resetToVanilla(ClientPacketListener handler) {
		if (pendingGate != null) {
			pendingGate.release();
			pendingGate = null;
		}
		pendingBridge = null;
		pendingSessionId = 0L;
		Connection connection = handler.getConnection();
		if (connection == null || connection.isMemoryConnection()) {
			return;
		}
		Channel channel = ((io.github.hydeath.connhold.mixin.ConnectionAccessor) connection).connhold$getChannel();
		if (channel == null || !channel.isOpen()) {
			return;
		}
		channel.eventLoop().execute(() -> {
			if (!channel.isOpen()) {
				return;
			}
			ChannelPipeline pipeline = channel.pipeline();
			if (pipeline.get(HoldTimeoutHandler.HANDLER_NAME) instanceof HoldTimeoutHandler) {
				pipeline.replace(HoldTimeoutHandler.HANDLER_NAME, HoldTimeoutHandler.HANDLER_NAME,
						new ReadTimeoutHandler(HoldTimeoutHandler.VANILLA_TIMEOUT_SECONDS));
				LOGGER.info("[ConnHold] 已离开 play 阶段，恢复原版超时");
			}
		});
	}
}
