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
- [x] VC：在 Velocity 3.4.0 / 4.4.0 上实际加载冒烟测试（两版均加载成功）
- [x] VC 修复：0 人在线时误触发事件（soloOutage 改为必须 1 人在线且静默；探测至少成功一次才算可用）
- [x] e2e 测试环境 `test/e2e`（混沌代理 + mineflayer + Paper 1.21.4 + Velocity 3.4.0，端口 25675-25678；本机 25565 被占用）
  - vanilla25（原版、断流 25s）：PASS 3/3
  - mod60（MOD、断流 60s）：PASS 3/3，ack=015a0a
  - forever（永久断流，活死人测试）：PASS。原版玩家静默 35s 时被 VC 清理，MOD 玩家 90s 时清理，事件在 120s 硬上限结束
  - idle（90s 无断流）：PASS，插件不干预
  - 对照组（无插件）：vanilla25 也 PASS（Paper/Velocity 默认 30s，25s 本地断流不会触发踢人）；mod60 FAIL 3/3（Velocity 30s 断开）→ 证明长断流保持依赖插件
  - Velocity 4.4.0 + 插件：mod60 PASS 3/3
  - 结论：未装 MOD 的玩家从插件获得的收益很小（上限仍是原版客户端 30s），真正的保护来自 MOD + 插件组合
  - 注意：mineflayer 自带超时只认 keep_alive 包，比原版严格，e2e.js 已改为与原版一致的"任意字节重置"读超时
- [x] Fabric：9 个 jar（1.21.1 / 1.21.4 / 1.21.8 / 1.21.10 / 1.21.11 / 26.1.2 / 26.2 / 26.3 / 26.4，按 mc_dep 覆盖 1.21–26.4）。编译方式：`subst X: <connhold目录>` 后 `cd X:\fabric; .\gradlew.bat build`（Loom 1.19.7 需要 Gradle 9.9.2 wrapper）
  - 兼容层：`src/compat/{resloc,identifier}`（ResourceLocation→Identifier 改名在 1.21.11）、`src/net/{play,bound}`（26.1+ 网络 API 改名）、`src/hud/{gui,hud}`（26.2+ 动作栏消息在 Gui#hud）
- [x] 无插件对照组、Velocity 4.4.0 上重跑 e2e、idle 场景
- [x] VC：按序排空 `pendingPings` 修复（Paper/Folia 1.21+ 严格按 FIFO 顺序校验 KeepAlive，之前 `answerLatestPending` 跳过旧 ID 且误用 `currentTimeMillis` 对比 `nanoTime`，导致断流第 5 秒被 Folia `out-of-order` 踢出；现改为 `ServerPostConnectEvent` 提前挂载拦截器，进入保持时在 `backend.eventLoop()` 内先按 `txNanos` 升序逐个回复 `pendingPings` 再打开 `intercepting` 标志）
- [x] 真实客户端端到端验证（`test/fabric-client-e2e`：真实 Fabric 26.3 Client GameTest + 用户本机 VC 4.2.1-SNAPSHOT-31 + YGLogin 1.3.9 + Ambassador + Folia shiroha 26.3 `lobby` + `test/chaos/chaos.js` HTTP 控制断流代理）
  - `mod45`（装 MOD，45s 断流）：PASS（成功握手替换为 `HoldTimeoutHandler`，30s 触发保持、35s 仍在线，45s 恢复后 60s `/help` 正常通信，Folia 0 `out-of-order`/踢出）
  - `local_offline`（装 MOD + 探测目标设为必失败 `127.0.0.1:1`，模拟玩家自己断网）：PASS（30.0s 按原版超时断开，不误保持）
  - `vanilla45`（不装 MOD 对照组，45s 断流）：PASS（`ReadTimeoutHandler` 于 30.0s 断开，VC 于 ~35s 清理，0 活死人）
  - `forever`（装 MOD，110s 超长断流）：PASS（35s 仍在保持，90.0s 客户端与 VC/Folia 同步触发硬上限断开，0 活死人）
  - 已清理 `yglogin_local_qa1210` 中的临时 `ConnHoldQA` 账号，停止 `chaos.js` 并恢复 VC 插件 `config.properties` 为默认 `www.baidu.com:443,cloud.tencent.com:443`
- [x] Fabric MOD 骨架（Mojang 映射）
- [x] Fabric：超时替换 / 自诊断 / actionbar / 握手
- [x] 多版本构建（1.21–26.4）
- [x] 测试：混沌代理模拟断流、真实 Fabric 26.3 客户端四场景实测、活死人用例（`tc`/防火墙与 100 人真实并发压测仍待生产级压测）
- [x] 第二里程碑核心：可续接会话（v2，TCP 复用 `25565` 端口，已于独立测试虚拟机完成实测）
  - **VC 插件（`velocity/`）**：`ConnHoldChannelInitializer`（`PostOrder.LAST` 包装 `ServerChannelInitializerHolder`，保留 Ambassador 等插件）、`RelayChannel`（持久虚拟通道，隔离物理 `SocketChannel` 重置并保留真实 `InetSocketAddress`）、`HoldSession`（`RAW → AWAITING_SYN → FRAMED` 无竞态切换、8KB 聚合块 `SendRing` 防堆放大、无物理连接到期释放）、`SessionRegistry`（`sessionId` + 16B token 常量时间校验）、`NetworkMonitor`（6s 滑动探测失败窗 + 强探测失败触发间歇高丢包保持）、`HoldCoordinator.protectStaleKeepAlive`（事件期 12s 未回音提前按序代答 KeepAlive）、`ensureGuardInstalled` 兜底全员挂接。
  - **Fabric 客户端 MOD（`fabric/`）**：`ConnectionConnectMixin` 重定向 `Connection.connect` 至本机回环桥 `LoopbackBridge`（支持黑洞/19s `ECONNRESET` 后每 1.2s 后台 `MAGIC + FRAME_RESUME` 重连，8s 静默探测性重连 + 字节位移去重，3500ms 连接超时）、`ClientSendRing`（8KB 聚合块）、`ClientOutboundGate`（升级瞬时出站闸门 + 离线保持期按 500ms 配对节流 `MovePlayer` 与 `minecraft:client_tick_end`，兼顾 Paper/Folia 超频限制与 `receivedPositionThisTick` 校验）、兼容 v1/v2 服务端。
  - **虚拟机（`E:\虚拟机\ConnHold-TestVM\`，Ubuntu 24.04 + Temurin Java 25 + Folia 26.3 + Velocity 4.4.0）实测矩阵全部通过**：
    - `swarm.js`（1.21.4 via ViaVersion）：`smoke3` (`3/3`)、`outage45 100 10` (`90/90` MOD 存活恢复、`0/10` 原版掉线、0 OOM)、`intermittent35 50 5` (`45/45` MOD 存活恢复)、`lag35 50 5` (`45/45` MOD + `5/5` 原版全在线)、`single_bad 20 2` (仅单玩家 22.4s 释放、0 活死人、其余 19 人不受影响)、`zombie110 50 5` (40s `45/45` MOD、105s `0/45`、120s 熔断释放、0 活死人)、`blip1s 30 5` (`MOD=25/25`, `原版=5/5`, `resumeCount=0`, `newEvents=0`)、`highlat40 30 5` (40s `1000ms±300ms` 15% 丢包：`MOD=25/25`, `原版=5/5`, `resumeCount=0`, `newEvents=0`)、`extreme95 50 5` (35s `800ms±400ms` 95% 丢包：`MOD=45/45` 存活恢复、`原版=0/5`)。
    - 真实 Fabric 26.3 客户端（`test/fabric-client-e2e`）：`mod45`（单端及 20 机器人同服并发：30s 进入保持，45s 断流结束即续传恢复，`/help` 正常）、`intermittent`（35s 85% 丢包：`EXIT=0`）、`blip1s`（3×1s 短波动：`EXIT=0`，无保持无重连）、`highlat40`（40s 高延迟可玩：`EXIT=0`，延迟期间及恢复后 `/help` 均正常返回）、`extreme95`（35s 95% 丢包：`EXIT=0`）、`local_offline`（30.2s 按原版断开：`EXIT=0`）、`vanilla45`（无 MOD 对照组 19.4s 受 Windows TCP `ECONNRESET` 断开：`EXIT=0`）、`forever`（90.5s 硬上限断开：`EXIT=0`，0 活死人）。
  - **已修复的实测问题**：
    1. `rx.discardReadBytes()` 原地覆写未 flush `readRetainedSlice` 导致升级后 `DecoderException` → 改为仅拷贝尾部到新 `ByteBuf`。
    2. `SendRing` 小包单条对象开销导致百人长断流 `-Xmx1G` OOM → 改为 8KB 聚合块。
    3. 离线期间积压大量移动/`tick_end` 包导致恢复瞬间触发 Folia 超频踢人，及单丢 `tick_end` 触发 `invalid_player_movement` → 改为 500ms 成对节流放行（使用 `PacketType` ID 跨混淆版本兼容）。
    4. `fault.sh` 中 `exec -a` 覆盖进程导致定时自动恢复失效 → 修正为 `CONNHOLD_AUTOCLEAR=1 sleep $sec && ...`。
- [x] 极端边界与超高延迟专项压测（`test/vm/extreme.js` + Fabric 26.3 真客户端，全部通过，VM `OutOfMemoryError: 0`，0 活死人）
  - **7 个极端脚本场景（在保留 VM ±29s 时钟跳变下全部 `PASS`）**：
    - `ultralat45`（`45s 2000ms±800ms 25%` 丢包 + 持续行走）：MOD `25/25`、`resumes=17`、原版 `5/5`（`PASS`）
    - `flap_multi`（连续 3 波断流 `15s → 22s → 35s` + 持续行走）：MOD `25/25`、`resumes=25 → 50 → 75`、原版 `0/5`（`PASS`）
    - `outage75`（`75s` 近 90s 硬上限断流 + 持续行走）：60s/90s MOD `25/25`、`resumes=25`、原版 `0/5`（`PASS`）
    - `cc_resume`（`35s` 断流恢复瞬间并发 300 条恶意/半开/假 MAGIC 连接）：MOD `25/25`、`resumes=25`、原版 `0/5`（`PASS`）
    - `fuzz_resume`（截断 MAGIC、非法类型 `0x99`、伪造 `sessionId`、翻转 1bit token、越界 `clientAck` `Long.MAX_VALUE`/`-1`、超大长度帧）：响应 `r1=`(空关)、`r2=0501`、`r3=0502`、`r4=0502`、`r5=0503`、`r6=0503`、`r7=0502`，正常玩家 `MOD 3/3`、`原版 2/2`（`PASS`）
    - `quit_during_outage`（40s 断流第 5s `MZ502` 主动断开）：`MZ503` 恢复续传（`stayResumes=1`）；`MZ502` 恢复后未复活，于恢复期到期由 Velocity `read timed out` 释放、Folia 同步 `lost connection: Disconnected`（`PASS`）
    - `asym_s2c`（仅丢弃 S→C `25565` + 出口 `443` 40s，C→S 正常）：33s MOD `18/18` / 原版 `0/2`，55s 恢复后 MOD `18/18`、`resumes=18` / 原版 `0/2`（`PASS`）
  - **4 个真实 Fabric 26.3 客户端极端场景（`test/fabric-client-e2e`，全部 `EXIT=0`）**：
    - `active_move_outage`（持续行走 `(4.8, -60.0, -7.4)` → `(4.8, -60.0, 126.3)` + 45s 断流）：30s 进入保持，保持 15s 后无损续传，`/help` 正常
    - `flap_multi`（`15s → 22s → 35s` 三波断流）：每波后 `/help` 正常，第 3 波保持 6s 后无损续传
    - `outage75`（75s 近上限断流）：30s 进入保持，保持 45s 后无损续传，`/help` 正常
    - `ultralat45`（`45s 2000ms±800ms 25%` 丢包）：期间与恢复后 `/help` 均正常返回，零掉线
  - **极端压测发现并修复的 4 个真实隐患**：
    1. VM 同时开启 `systemd-timesyncd` 与 `vmware-toolbox-cmd timesync` 导致 ±29s 时钟跳变，击穿 `currentTimeMillis()` 超时判定 → `PlayerGuard`、`NetworkMonitor`、`HoldCoordinator`、`EgressProbe`、`LoopbackBridge`、`ClientOutboundGate` 全部计时改用单调时钟 `System.nanoTime()`（仅保留 `NetworkMonitor` 事件日志人类可读时间戳）。
    2. `HoldSession.attachResumedPhysical` 在同 EventLoop 下 `TYPE_DATA` 可能先于 `TYPE_RESUME_OK` 发出，且 `leftover` 未等待重放帧刷出 → 同步/先行执行 `installAndAck` 并延后处理 `leftover`。
    3. `NetworkMonitor` 高延迟抖动下 `okRounds >= 3` 易提前判定恢复 → 改为 `5` 轮并在 `endEvent` / 再次断流时重置 `firstFailNanos`。
    4. `LoopbackBridge`（及 `bot-v2-bridge.js`）在超高延迟下把滞后候选连接上的 `resume_err_3` 当作致命错误误杀健康会话 → 仅在 `serverBytesRecv > resumeAtSeq` 时丢弃过期候选连接；`ClientOutboundGate` 改为在线/离线全程跟踪 `pendingTickEnd`，避免切换瞬间误丢 `minecraft:client_tick_end` 触发 `invalid_player_movement`。
  - **已重建产物**：Velocity `connhold-velocity-0.1.0.jar`（`61510B`，SHA256 `dbf8340cc51f6f82fe3303f41d8e221c8174d8510e66cfd5622d2cf52af2f48b`，已部署 VM）；Fabric 全部 9 版本（`1.21.1–26.4`）`BUILD SUCCESSFUL in 1m 23s`，`26.1.2`/`26.2`/`26.3` 与 `connhold-velocity-0.1.0.jar` 已同步至 `E:\Minecraft - 服务端\ConnHold-测试\`（注：运行时实测覆盖 Fabric `26.3` 真客户端及 `1.21.4` mineflayer via ViaVersion，其余 7 个版本为编译、Mixin 字节码重映射核对与打包验证）。
- [x] 最终全面复核与 4 项隐患修复 + 全量回归验证（在最新双端 jar 上全部通过，VM `OutOfMemoryError: 0`）：
  - **修复**：(1) `LoopbackBridge`（及 `bot-v2-bridge.js`）移除恒为假的 `now - lastClientSendNanos >= 3s` 条件，改为 `10s` 无下行即主动续传（保障 Android FCL / Linux / macOS 不依赖 Windows 19s `ECONNRESET`），且 `outageStartedNanos` 按最后收包时间起算；(2) `candidateCh` 补充 `4s` 续传应答超时防二次黑洞卡死重拨；(3) `ConnHoldClient` 跨子服切换（`/server`）时通过 `updateSessionCallbacks` 刷新 `onResumedListener` 并确保 `connhold-gate` 在位；(4) `HoldSession` 持久化 `modClient` 标志消除 `HELLO` 早于 `ensureGuardInstalled` 导致的 `hasMod` 漏标竞态。
  - **最新产物全量回归全部 `PASS` / `EXIT=0`**：
    - 机器人套件：`blip1s 30 5`（`25/25`, `resumeCount=0`, `newEvents=0`）、`highlat40 30 5`（`25/25`, `resumeCount=0`, `newEvents=0`）、`single_bad 20 2`（单人断网 30s 内客户端与服务端同步断开，`newEvents=0`，其余 `17/17` MOD + `2/2` 原版正常）、`outage45 100 10`（MOD `90/90`、原版 `0/10`、RSS `452MB`）、`zombie110 50 5`（40s `45/45`、105s `0/45`、120s 熔断，0 活死人）、`extreme.js flap_multi`（`25/25`, `resumes=25→50→75`）、`extreme.js ultralat45`（`25/25`, `resumes=10`, 原版 `5/5`）。
    - 真实 Fabric 26.3 客户端：`blip1s`（`EXIT=0`）、`highlat40`（`EXIT=0`）、`local_offline`（`30.2s` 原版断开，`EXIT=0`）、`forever`（`90.6s` 硬上限断开，0 活死人，`EXIT=0`）、`active_move_outage`（持续行走 `(5.3, -60.0, 737.4)`→`(5.3, -60.0, 873.7)`，保持 16s 后续传，`/help` 正常，`EXIT=0`）、`flap_multi`（`15s/22s/35s` 三波恢复 `/help` 正常，`EXIT=0`）。
- [ ] 待后续：CC 优先通道队列精细化、带宽/波动分类日志、GitHub 远端与 Modrinth 发布准备

## 接手注意
- 路径含中文，`gradlew.bat` 会失败；直接用本机 `gradle`（9.2.1）。VC 插件：`cd velocity; gradle build`。
- 关键风险点：Paper/Folia 1.21+ 按 FIFO 顺序校验 KeepAlive，保持开始时必须在 `backend.eventLoop()` 内先按 `txNanos` 升序排空 `pendingPings` 再开启拦截。
- CC 优先通道的设计在 docs/PLAN.md 第 7 节（第二里程碑）。
- 不要把 `.tools/` 下的 jar 提交到仓库（已写进 .gitignore）。
- GitHub 远端：`https://github.com/HYDeath/connhold`（私有仓，含 `v0.1.0` Release 产物与 `docs/PROTOCOL.md` 供 CDN 复用；对外上架 Modrinth 前再按需清理内部交接信息后公开）。
