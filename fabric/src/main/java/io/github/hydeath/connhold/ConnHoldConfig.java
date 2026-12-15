package io.github.hydeath.connhold;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code config/connhold.json}。
 * <ul>
 *   <li>{@code probeEnabled}：是否在静默时对 {@code probeTargets} 做 TCP 连接测试（自诊断）。
 *       关闭后：只要服务端回过 ack，就一直保持到服务端下发的上限。</li>
 *   <li>{@code probeTargets}：探测目标 {@code host:port} 列表。</li>
 * </ul>
 */
public final class ConnHoldConfig {
	public static final List<String> DEFAULT_TARGETS = List.of("www.baidu.com:443", "cloud.tencent.com:443");

	public boolean probeEnabled = true;
	public List<String> probeTargets = new ArrayList<>(DEFAULT_TARGETS);

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static volatile ConnHoldConfig instance = new ConnHoldConfig();

	public static ConnHoldConfig get() {
		return instance;
	}

	public static void load() {
		Path file = FabricLoader.getInstance().getConfigDir().resolve("connhold.json");
		ConnHoldConfig cfg = null;
		if (Files.isRegularFile(file)) {
			try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				cfg = GSON.fromJson(r, ConnHoldConfig.class);
			} catch (IOException | JsonParseException e) {
				ConnHoldClient.LOGGER.warn("[ConnHold] 读取 {} 失败，使用默认配置：{}", file, e.toString());
			}
		}
		boolean write = cfg == null;
		if (cfg == null) {
			cfg = new ConnHoldConfig();
		}
		if (cfg.probeTargets == null) {
			cfg.probeTargets = new ArrayList<>(DEFAULT_TARGETS);
			write = true;
		}
		instance = cfg;
		if (write && !Files.exists(file)) {
			try {
				Files.createDirectories(file.getParent());
				try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
					GSON.toJson(cfg, w);
				}
			} catch (IOException e) {
				ConnHoldClient.LOGGER.warn("[ConnHold] 写入默认配置 {} 失败：{}", file, e.toString());
			}
		}
	}
}
