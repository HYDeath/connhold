package io.github.hydeath.connhold.e2e;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.Connection;

import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class ConnHoldClientE2ETest implements FabricClientGameTest {
	private static final HttpClient HTTP = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(3))
			.build();

	@Override
	public void runTest(ClientGameTestContext context) {
		String serverAddr = env("CONNHOLD_SERVER", "127.0.0.1:25600");
		String controlBase = env("CONNHOLD_CONTROL", "http://127.0.0.1:25673");
		String password = env("CONNHOLD_PASSWORD", "ConnHoldQA123!");
		String scenario = env("CONNHOLD_SCENARIO", "mod45");

		log("开始测试场景=" + scenario + " 服务器=" + serverAddr + " 控制端=" + controlBase);
		httpGet(controlBase + "/restore");
		if ("local_offline".equals(scenario)) {
			overrideConnHoldTargets("127.0.0.1:1");
		}

		try {
			// 1. 连接服务器
			context.runOnClient(client -> {
				ServerData data = new ServerData("ConnHold E2E", serverAddr, ServerData.Type.OTHER);
				data.setResourcePackStatus(ServerData.ServerPackStatus.ENABLED);
				ConnectScreen.startConnecting(new TitleScreen(), client,
						ServerAddress.parseString(data.ip), data, false, null);
			});

			// 2. 等待进服
			context.waitFor(client -> client.level != null && client.player != null, 2400);
			log("已进入世界（等待 YGLogin 与握手完成）");
			context.waitTicks(40); // 2s

			// 3. 发送登录指令
			context.runOnClient(client -> {
				if (client.player != null) {
					client.player.connection.sendCommand("login " + password);
				}
			});
			context.waitTicks(80); // 4s

			boolean connected = context.computeOnClient(ConnHoldClientE2ETest::isStillInGame);
			if (!connected) {
				throw new AssertionError("登录后已掉线，连接状态: " + context.computeOnClient(ConnHoldClientE2ETest::connStatus));
			}

			String timeoutHandler = context.computeOnClient(ConnHoldClientE2ETest::timeoutHandlerClass);
			log("登录后在线正常，当前 pipeline timeout handler = " + timeoutHandler);

			switch (scenario) {
				case "mod45" -> runMod45(context, controlBase, timeoutHandler);
				case "local_offline" -> runLocalOffline(context, controlBase, timeoutHandler);
				case "vanilla45" -> runVanilla45(context, controlBase, timeoutHandler);
				case "forever" -> runForever(context, controlBase, timeoutHandler);
				default -> throw new IllegalArgumentException("未知场景: " + scenario);
			}

			log("场景 " + scenario + " 断言全部通过！");
		} finally {
			try {
				httpGet(controlBase + "/restore");
			} catch (Throwable ignored) {
			}
			try {
				context.runOnClient(client -> {
					if (client.level != null || client.getConnection() != null) {
						client.disconnect(new TitleScreen(), false);
					}
				});
				context.waitFor(client -> client.level == null && client.getConnection() == null, 200);
			} catch (Throwable ignored) {
			}
		}
	}

	private static void runMod45(ClientGameTestContext context, String controlBase, String timeoutHandler) {
		assertEquals("io.github.hydeath.connhold.timeout.HoldTimeoutHandler", timeoutHandler, "mod45 应已替换 timeout handler");

		long t0 = System.currentTimeMillis();
		log("触发 45s 断流: " + httpGet(controlBase + "/outage?sec=45"));

		// 等待 35s（超过原版 30s 超时）
		waitWallSeconds(context, 35, true);
		boolean aliveAt35 = context.computeOnClient(ConnHoldClientE2ETest::isStillInGame);
		if (!aliveAt35) {
			throw new AssertionError("mod45 在 35s 时掉线了！" + context.computeOnClient(ConnHoldClientE2ETest::connStatus));
		}
		log("35s 检查通过：仍在线（已扛过原版 30s 超时）");

		// 再等 25s（总共 60s，覆盖 45s 断流结束 + 15s 恢复期）
		waitWallSeconds(context, 25, true);
		boolean aliveAt60 = context.computeOnClient(ConnHoldClientE2ETest::isStillInGame);
		if (!aliveAt60) {
			throw new AssertionError("mod45 在恢复后（60s）掉线了！" + context.computeOnClient(ConnHoldClientE2ETest::connStatus));
		}
		// 恢复后发送一次指令验证双向通道恢复
		context.runOnClient(client -> {
			if (client.player != null) {
				client.player.connection.sendCommand("help");
			}
		});
		context.waitTicks(40);
		if (!context.computeOnClient(ConnHoldClientE2ETest::isStillInGame)) {
			throw new AssertionError("mod45 恢复后发指令掉线");
		}
		log("60s 检查通过（总耗时 " + ((System.currentTimeMillis() - t0) / 1000) + "s）：已恢复正常通信");
	}

	private static void runLocalOffline(ClientGameTestContext context, String controlBase, String timeoutHandler) {
		assertEquals("io.github.hydeath.connhold.timeout.HoldTimeoutHandler", timeoutHandler, "local_offline 应已替换 timeout handler");

		long t0 = System.currentTimeMillis();
		log("触发 45s 断流（本地探测配置为必失败 127.0.0.1:1）: " + httpGet(controlBase + "/outage?sec=45"));
		double disconnectedAt = waitUntilDisconnected(context, 42);
		if (disconnectedAt < 0) {
			throw new AssertionError("local_offline 未按原版 30s 断开，误触发保持！");
		}
		log(String.format("local_offline 在 %.1fs 时断开", disconnectedAt));
		if (disconnectedAt < 27.0 || disconnectedAt > 36.0) {
			throw new AssertionError("local_offline 断开时间不在预期 27-36s 范围内: " + disconnectedAt);
		}
		log("local_offline 检查通过（总耗时 " + ((System.currentTimeMillis() - t0) / 1000) + "s）");
	}

	private static void runVanilla45(ClientGameTestContext context, String controlBase, String timeoutHandler) {
		assertEquals("io.netty.handler.timeout.ReadTimeoutHandler", timeoutHandler, "vanilla45 不应加载 ConnHold");

		long t0 = System.currentTimeMillis();
		log("触发 45s 断流（无 MOD 原版对照组）: " + httpGet(controlBase + "/outage?sec=45"));
		double disconnectedAt = waitUntilDisconnected(context, 42);
		if (disconnectedAt < 0) {
			throw new AssertionError("vanilla45 居然在 42s 内没有断开");
		}
		log(String.format("vanilla45 在 %.1fs 时断开", disconnectedAt));
		if (disconnectedAt < 27.0 || disconnectedAt > 36.0) {
			throw new AssertionError("vanilla45 断开时间不在预期 27-36s 范围内: " + disconnectedAt);
		}
		log("vanilla45 对照检查通过（总耗时 " + ((System.currentTimeMillis() - t0) / 1000) + "s）");
	}

	private static void runForever(ClientGameTestContext context, String controlBase, String timeoutHandler) {
		assertEquals("io.github.hydeath.connhold.timeout.HoldTimeoutHandler", timeoutHandler, "forever 应已替换 timeout handler");

		long t0 = System.currentTimeMillis();
		log("触发 110s 长断流（验证 90s 硬上限，防活死人）: " + httpGet(controlBase + "/outage?sec=110"));

		// 35s 应仍在线
		waitWallSeconds(context, 35, true);
		if (!context.computeOnClient(ConnHoldClientE2ETest::isStillInGame)) {
			throw new AssertionError("forever 在 35s 就提前断开了");
		}
		log("forever 35s 仍在保持中，继续等待 90s 硬上限...");

		double extra = waitUntilDisconnected(context, 70);
		if (extra < 0) {
			throw new AssertionError("forever 在 105s 内仍未断开，存在活死人风险！");
		}
		double totalSec = (System.currentTimeMillis() - t0) / 1000.0;
		log(String.format("forever 在 %.1fs 时触发硬上限断开", totalSec));
		if (totalSec < 85.0 || totalSec > 100.0) {
			throw new AssertionError("forever 硬上限断开时间不在预期 85-100s 范围内: " + totalSec);
		}
	}

	private static void waitWallSeconds(ClientGameTestContext context, int seconds, boolean failFastIfDisconnected) {
		long deadline = System.currentTimeMillis() + seconds * 1000L;
		while (System.currentTimeMillis() < deadline) {
			context.waitTicks(10); // 约 0.5s
			if (failFastIfDisconnected && !context.computeOnClient(ConnHoldClientE2ETest::isStillInGame)) {
				return;
			}
		}
	}

	/** @return 经过的秒数；若超时仍未断开返回 -1 */
	private static double waitUntilDisconnected(ClientGameTestContext context, int maxWaitSeconds) {
		long start = System.currentTimeMillis();
		long deadline = start + maxWaitSeconds * 1000L;
		while (System.currentTimeMillis() < deadline) {
			context.waitTicks(5);
			if (!context.computeOnClient(ConnHoldClientE2ETest::isStillInGame)) {
				return (System.currentTimeMillis() - start) / 1000.0;
			}
		}
		return -1;
	}

	private static boolean isStillInGame(Minecraft mc) {
		if (mc.level == null || mc.player == null) {
			return false;
		}
		ClientPacketListener listener = mc.getConnection();
		if (listener == null) {
			return false;
		}
		Channel ch = getChannel(listener.getConnection());
		return ch != null && ch.isOpen();
	}

	private static String connStatus(Minecraft mc) {
		ClientPacketListener l = mc.getConnection();
		Channel ch = l == null ? null : getChannel(l.getConnection());
		return "level=" + (mc.level != null) + ", player=" + (mc.player != null)
				+ ", conn=" + (l != null) + ", open=" + (ch != null && ch.isOpen());
	}

	private static String timeoutHandlerClass(Minecraft mc) {
		ClientPacketListener listener = mc.getConnection();
		if (listener == null) {
			return "no-listener";
		}
		Channel ch = getChannel(listener.getConnection());
		if (ch == null) {
			return "no-channel";
		}
		ChannelHandler h = ch.pipeline().get("timeout");
		return h == null ? "null" : h.getClass().getName();
	}

	private static Channel getChannel(Connection conn) {
		try {
			Field f = Connection.class.getDeclaredField("channel");
			f.setAccessible(true);
			return (Channel) f.get(conn);
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}

	private static void overrideConnHoldTargets(String target) {
		try {
			var cfgFile = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("connhold.json");
			java.nio.file.Files.createDirectories(cfgFile.getParent());
			java.nio.file.Files.writeString(cfgFile,
					"{\"probeEnabled\":true,\"probeTargets\":[\"" + target + "\"]}\n",
					java.nio.charset.StandardCharsets.UTF_8);
			Class.forName("io.github.hydeath.connhold.ConnHoldConfig").getMethod("load").invoke(null);
			log("已重写并重载配置 " + cfgFile + " -> " + target);
		} catch (Exception e) {
			throw new RuntimeException("覆盖 ConnHoldConfig 失败", e);
		}
	}

	private static String httpGet(String url) {
		try {
			HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build();
			return HTTP.send(req, HttpResponse.BodyHandlers.ofString()).body();
		} catch (Exception e) {
			throw new RuntimeException("HTTP 请求失败: " + url, e);
		}
	}

	private static void assertEquals(String expected, String actual, String msg) {
		if (!expected.equals(actual)) {
			throw new AssertionError(msg + "：期望=" + expected + " 实际=" + actual);
		}
	}

	private static String env(String k, String def) {
		String v = System.getenv(k);
		return v == null || v.isBlank() ? def : v.trim();
	}

	private static void log(String msg) {
		System.out.println("[ConnHold-E2E] " + msg);
	}
}
