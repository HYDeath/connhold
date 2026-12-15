# ConnHold 交接记录（HANDOFF）

> **任何 AI / 会话接手前先读本文件和 `docs/PLAN.md`。每完成一步就更新"进度"一节并提交。**
> 本仓库与 GitHub 上其他项目（He、YGLogin、openysm 等）无关，不要跨仓库改动。

## 项目一句话
网络波动断流（最长约 30s）时，让 Fabric 玩家不掉线；同时保证**任何时候都不会产生活死人**。开源，计划上架 Modrinth。

## 已锁定的决策（用户确认过，不要改）
| 项 | 决策 |
|---|---|
| 范围 | Fabric 客户端 MOD（1.21 – 26.x）+ Velocity 插件（2026 年初至最新：3.4.0 → 3.5.x → 4.0 – 4.4） |
| 授权/验证 | **禁止触碰**：登录、正版验证、转发密钥、客户自带验证插件、velocity.toml 都不改 |
| 强制安装 | 不强制装 MOD；**不发任何安装提示** |
| Tab / 显示 | **不在 Tab 显示任何标记**，保持简单 |
| 措辞 | 一律写"网络波动"，禁止出现"机房" |
| 监控 | 公开版不内置内部节点、不上报；只写本地日志。默认探测 `www.baidu.com:443`、`cloud.tencent.com:443` |
| 开源 | 是（协议待定，建议 MIT） |
| 源机系统 | Windows / Debian 12 / Ubuntu 20–26，插件只用纯 Java |
| 活死人 | 绝对不允许：无波动时行为必须与原版完全一致；波动时保持时长有硬上限，只有真实客户端数据能续命 |
| CC | 被 CC 时要优先保住已在线玩家（优先通道），见 PLAN 的 CC 一节 |

## 架构（第一里程碑：基础版，TCP 保持）
- **VC 插件 `velocity/`**
  - 替换每个玩家连接上的 `read-timeout`：未判定保持时，到点行为与原版完全一致。
  - 在客户端连接最前面挂活动计时器：只有客户端发来的真实字节才刷新"最后活动时间"。
  - 判定保持期间，代答后端发来的 KeepAlive；客户端补回的旧 KeepAlive 由 Velocity 自身按未知 ID 丢弃。
  - 事件判定：两个外部探测目标都失败 ≥2s，且 ≥50% 在线玩家（至少 2 人）同时静默 ≥3s；只有 1 人在线时，探测失败 ≥5s 也算。
  - 保持上限：装 MOD 的 90s，没装的 35s；事件总时长熔断 120s；网络恢复后，装 MOD 的 10s、没装的 20s 内无真实数据就踢掉；收到 FIN/RST 立即按正常下线处理。
- **Fabric MOD `fabric/`**（只装客户端）
  - 替换客户端连接里的 `timeout` 处理器：只有服务端回过 ack（说明服务端装了插件），且自诊断判断为服务器侧问题（百度和腾讯云能连通），才延长到服务端下发的上限；否则与原版一样 30s 断开。
  - 保持期间用 actionbar 提示"网络波动，正在保持连接 Xs / Ys"。

## 双端协议（v1）
| 通道 | 方向 | 内容 |
|---|---|---|
| `connhold:hello` | C→S | `VarInt protocolVersion(=1)` + `String modVersion`（UTF-8，VarInt 长度前缀） |
| `connhold:ack` | S→C | `VarInt protocolVersion(=1)` + `VarInt holdSeconds` + `VarInt recoverSeconds` |

- 客户端在进入游戏（play 阶段）后发 hello；插件消费 hello，不转发给后端，然后回 ack。
- 没收到 ack 时，客户端行为与原版完全一致。

## 进度
- [x] 方案（docs/PLAN.md）
- [x] 仓库初始化（本地独立 git 仓库，已加入父仓库的 `.git/info/exclude`）
- [x] 核对 Velocity 3.4 / 4.4 内部类名（两版一致：`read-timeout`、`minecraft-decoder`、KeepAlivePacket#getRandomId/setRandomId、ConnectedPlayer#getConnection/getConnectedServer、VelocityServerConnection#getConnection/getPendingPings；客户端不可写时 Velocity 会暂停读取后端）
- [x] VC 插件 v0.1.0 代码：PlayerGuard（替换 read-timeout）、BackendKeepAliveInterceptor、HoldCoordinator（内存预算、只代答最近一次 30s 内的 KeepAlive）、NetworkMonitor（事件判定 + shouldHold）、EgressProbe、EventLog、握手；`gradle build` 通过
- [ ] VC：在 Velocity 3.4.0 / 4.4.0 上实际加载冒烟测试
- [ ] VC：真实断流测试（Fabric 后端 + 客户端 + 防火墙规则制造断流）
- [ ] Fabric MOD 骨架（Mojang 映射，先做 1.21.11）
- [ ] Fabric：超时替换 / 自诊断 / actionbar / 握手
- [ ] 多版本构建（1.21–26.x）
- [ ] 测试：tc / 防火墙模拟断流、活死人用例、100 人压测
- [ ] 第二里程碑：可续接会话（TCP 复用端口）、CC 优先通道、带宽/波动分类日志

## 接手注意
- 路径含中文，`gradlew.bat` 会失败；直接用本机 `gradle`（9.2.1）。VC 插件：`cd velocity; gradle build`。
- 关键风险点：后端只接受当前 KeepAlive ID，回复旧 ID 会被踢。所以保持开始时只代答 pendingPings 里最新的一个。
- CC 优先通道的设计在 docs/PLAN.md 第 7 节（第二里程碑）。
- 不要把 `.tools/` 下的 jar 提交到仓库（已写进 .gitignore）。
- GitHub 远端：待用户确认后再创建（建议 `HYDeath/connhold`，先设私有，发布时再公开）。
