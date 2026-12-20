# ConnHold

Minecraft 网络波动断流保活工具（**Velocity 插件 + Fabric 客户端 MOD**）：在源机/线路出现短暂网络波动或 30 秒级断流时保持玩家不掉线，同时严格保证 **0 活死人**、**不修改任何登录与验证逻辑**。

## 核心特性

- **双端可恢复 TCP 会话（v2）**：复用原 MC 端口（默认 `25565`），无需开放额外端口，不依赖 UDP；兼容 TCP 四层 CDN / 高防转发，并可直接复用协议至 CDN 边缘↔源机隧道（见 [docs/PROTOCOL.md](docs/PROTOCOL.md)）。
- **零侵入授权与验证**：不触碰正版验证、登录插件、转发密钥或 `velocity.toml`；保留玩家真实来源 IP，兼容 Ambassador 等 `ServerChannelInitializer` 包装插件。
- **严格防活死人**：
  - 无网络波动时与原版行为完全一致；
  - 仅真实客户端数据可刷新活跃计时，全部超时基于单调时钟 `System.nanoTime()`（免疫 NTP/宿主机时钟跳变）；
  - 装 MOD 默认保持上限 `90s`、未装 MOD `35s`、单次事件熔断 `120s`；玩家本地断网自诊断失败时按原版 `30s` 断开；玩家主动退出立即下线。
- **不强制、无打扰**：不强制安装 MOD、不发安装提示、不在 Tab 显示任何标记；默认探测目标为 `www.baidu.com:443`、`cloud.tencent.com:443`，不内置任何私有节点或外发上报。
- **跨平台支持**：支持 PC（Windows / Linux / macOS）与 Android FCL 启动器；服务端纯 Java 支持 Windows / Debian 12 / Ubuntu 20–26。

## 兼容版本

| 组件 | 版本范围 | 说明 |
|---|---|---|
| Velocity 插件 (`velocity/`) | Velocity `3.4.0 – 4.4.x` | 单个 jar 通用，Java 21+ |
| Fabric 客户端 MOD (`fabric/`) | Minecraft `1.21.1 – 26.4` | 9 个构建产物覆盖 `1.21.1`、`1.21.4`、`1.21.8`、`1.21.10`、`1.21.11`、`26.1.2`、`26.2`、`26.3`、`26.4` |

## 目录结构

```text
connhold/
├── velocity/                  # Velocity 插件源码（connhold-velocity-0.1.0.jar）
├── fabric/                    # Fabric 客户端 MOD 多版本工程（1.21.1 – 26.4）
├── docs/
│   ├── PLAN.md                # 架构与总体方案
│   └── PROTOCOL.md            # v2 可恢复 TCP 协议字节级规范（含 CDN 复用指南）
├── test/                      # 混沌代理、虚拟机压测脚本与 Fabric 26.3 真客户端 GameTest
└── HANDOFF.md                 # 研发与测试交接记录
```

## 构建方法

### Velocity 插件

```bash
cd velocity
./gradlew build
# 产物: velocity/build/libs/connhold-velocity-0.1.0.jar
```

### Fabric 客户端 MOD（全部 9 个 MC 版本）

> Windows 若路径含中文，请先 `subst X: <仓库路径>` 再进入 `X:\fabric` 执行构建。

```bash
cd fabric
./gradlew build
# 产物收集目录: fabric/build/libs/connhold-0.1.0+mc<version>.jar
```

## 默认配置

- **Velocity**：`plugins/connhold/config.properties`
  - `probe.targets=www.baidu.com:443,cloud.tencent.com:443`
  - `hold.mod-seconds=90` / `hold.vanilla-seconds=35`
  - `hold.mod-recover-seconds=10` / `hold.vanilla-recover-seconds=20`
  - `event.max-seconds=120` / `event.recovery-tail-seconds=30`
  - `memory.budget-percent=25` / `memory.max-per-player-mb=4`
- **Fabric 客户端**：`config/connhold.json`
  - `probeEnabled`: `true`（可设为 `false` 关闭自诊断）
  - `probeTargets`: `["www.baidu.com:443", "cloud.tencent.com:443"]`

## 许可证

[MIT](LICENSE)
