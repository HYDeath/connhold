# ConnHold v2 可恢复传输协议规范（CDN / 直连复用指南）

本文档精确定义 ConnHold v2 的字节级协议与状态机，便于 **CDN 边缘↔源机保活通道** 或第三方代理/网关直接复用同一套会话续传机制。

## 1. 设计目标与边界

- **复用原有 TCP 端口（默认 `25565`）**：无需额外开放端口，也不依赖 UDP；兼容仅转发 TCP 的 CDN / 高防。
- **不触碰任何登录与验证逻辑**：v2 帧层工作在 MC 加密与压缩字节流之下，原样透传 MC 握手、正版验证、登录插件与转发数据。
- **零活死人保证**：仅当真实客户端数据（或合法续传帧）到达时刷新活跃计时；所有超时与重连判断均采用单调时钟（`System.nanoTime()`）。
- **保留玩家真实 IP**：服务端在 `ServerChannelInitializer` 最前端使用持久虚拟通道 `RelayChannel` 包装物理连接，透传初始连接来源 `InetSocketAddress`，无需开启全局 `haproxy-protocol`。

---

## 2. 阶段一：MC Play 通道协商（Plugin Messaging）

玩家正常完成 MC 握手、登录与进服后，在 `play` 阶段通过自定义通道协商：

| 通道 ID | 方向 | 负载格式 | 说明 |
|---|---|---|---|
| `connhold:hello` | C → S | `VarInt protocolVersion(=2)` + `String modVersion`（UTF-8，VarInt 长度前缀） | 客户端进服后发送；服务端消费，绝不转发后端 |
| `connhold:ack` | S → C | `VarInt protocolVersion` + `VarInt holdSeconds` + `VarInt recoverSeconds` +（若 `protocolVersion >= 2`）`int64 sessionId`（BE）+ `bytes[16] token` | 服务端下发保持上限、恢复窗口与 v2 凭证 |
| `connhold:upgrade_req` | C → S | `int64 sessionId`（BE） | 客户端发出前通过出站闸门暂停后续 MC 出站包，请求切入帧模式 |
| `connhold:upgrade_ok` | S → C | `int64 sessionId`（BE） | 服务端写完该包后将下行切换至 `AWAITING_SYN`，暂存后续原始字节 |

> 向下兼容：若服务端仅支持 v1（`ack.protocolVersion == 1`），客户端不发送 `upgrade_req`，仅启用 v1 读超时保持；若服务端未安装 ConnHold，忽略 `hello`，客户端保持 100% 原版行为。

---

## 3. 阶段二：v2 帧流切换（RAW → FRAMED）

1. 客户端收到 `connhold:upgrade_ok` 后，本地传输桥（`LoopbackBridge`）将远端物理连接切换为帧模式，向服务端发送 `TYPE_SYN`（9 字节），随后释放出站闸门。
2. 服务端 `HoldSession` 在 `AWAITING_SYN` 状态（超时 5 秒）校验 `TYPE_SYN` 中的 `sessionId` 一致后切换为 `FRAMED`，将切换瞬间暂存的 `preUpgradeQueue` 按帧封装刷出。
3. 切入 `FRAMED` 后，双向所有 MC 加密字节流均以字节偏移序号封装在 `TYPE_DATA` 中，并由双方 `SendRing`（8KB 聚合块有界环）按偏移缓存未确认字节。

---

## 4. 帧格式定义（大端序 Big-Endian）

### 4.1 重连魔数（仅用于新建立的续传 TCP 连接开头）

```text
MAGIC (8 bytes): 0x00 0xFE 0x43 0x48 0x4C 0x44 0x02 0x00   ("\0\xFECHLD\2\0")
```

- 普通 MC 握手包首字节为包长 VarInt（绝不会以 `0x00 0xFE 'C' 'H' 'L' 'D' 0x02 0x00` 开头）。
- 服务端 `FrontDetector` 在新 TCP 连接建立后（超时 8 秒）读取前缀：
  - 非 `MAGIC` → 创建 `RelayChannel` 并原样交由原 Velocity `ServerChannelInitializer`（兼容 Ambassador 等包装器）。
  - 匹配 `MAGIC` → 切入 `ResumeHandler` 处理无损续传，不进入 MC 握手/登录流程。

### 4.2 帧类型一览

| Type | 常量名 | 方向 | 结构 | 说明 |
|---|---|---|---|---|
| `0x01` | `TYPE_DATA` | 双向 | `u8(0x01)` + `i64 peerAck` + `i32 len` + `bytes[len]` | 携带 MC 字节流分片与对端累积已收字节确认位移；`0 < len <= 2MiB` |
| `0x02` | `TYPE_ACK` | 双向 | `u8(0x02)` + `i64 peerAck` | 独立确认帧；每累积收满 `32KiB` 立即回 ACK，另有 `1s` 周期性空闲 ACK |
| `0x03` | `TYPE_RESUME` | C → S | `MAGIC(8B)` + `u8(0x03)` + `i64 sessionId` + `bytes[16] token` + `i64 clientAck` | 在新 TCP 连接开头发送，使用常量时间校验 `(sessionId, token)` |
| `0x04` | `TYPE_RESUME_OK` | S → C | `u8(0x04)` + `i64 serverAck` | 续传校验通过；随后服务端严格按序重放 `sendRing` 中 `[clientAck, nextSeq)` 的 `TYPE_DATA` |
| `0x05` | `TYPE_RESUME_ERR` | S → C | `u8(0x05)` + `u8 reason` | 续传拒绝并立即关闭该物理连接：`1`=非法帧类型，`2`=会话不存在/已关闭/令牌错误，`3`=位移越出重放窗 |
| `0x06` | `TYPE_SYN` | C → S | `u8(0x06)` + `i64 sessionId` | RAW → FRAMED 切流同步帧 |
| `0x07` | `TYPE_CLOSE` | C → S | `u8(0x07)` | 客户端主动退出通知，服务端收到后立即关闭会话，不进入保持 |

---

## 5. 续传、去重与重拨规则

- **触发重拨**：
  1. 物理 TCP 断开（如 Windows ~19s `ECONNRESET`）：立即按 `1.2s` 间隔重拨（单次建连超时 `3.5s`，发完 `RESUME` 后 `4s` 应答超时）。
  2. 主动探测性续传（覆盖 Android FCL / Linux / macOS 等不会在 19s RST 的系统）：当本地外网自诊断正常且连续 `10s` 未收到任何下行字节（含服务端每秒 `TYPE_ACK`）时，启动后台候选连接重拨。
- **滞后候选容错**：若旧物理连接仍在缓慢推进导致候选连接携带的 `clientAck` 落后于服务端 `sendRing.baseSeq()`，服务端返回 `TYPE_RESUME_ERR(3)`；客户端校验若 `serverBytesRecv > resumeAtSeq`，仅丢弃该过期候选连接，不中断健康会话。
- **字节级去重**：客户端维护 `replayPos` 与 `serverBytesRecv`，对新连接重放区间中已交付本地 MC 的重叠字节自动跳过，保证上层解密流与压缩流零错位。
- **离线移动/TickEnd 节流**：客户端断流期间在 `ClientOutboundGate` 内按 `500ms` 成对放行 `ServerboundMovePlayerPacket` 与 `minecraft:client_tick_end`（全周期跟踪 `pendingTickEnd`），防止恢复瞬间重放触发服务端超频或 `invalid_player_movement` 踢出。

---

## 6. CDN 复用与集成建议

1. **直接复用（L4 透传场景）**：
   - CDN / 高防仅做 TCP 四层转发时，**无需新增端口或修改转发协议**，直接透传 `25565` 即可兼容 v2。
   - 建议将 CDN 边缘与回源空闲超时统一设为 `>= 120s`，避免代理早于 ConnHold 保持上限（默认 `90s`）主动掐断长连接。
2. **边缘↔源机二次复用（CDN 自建保活隧道）**：
   - 可直接复刻本协议的 `MAGIC + TYPE_DATA / TYPE_ACK / TYPE_RESUME / TYPE_RESUME_OK / TYPE_RESUME_ERR / TYPE_CLOSE` 帧层与 8KB 聚合 `SendRing`，在 CDN 边缘节点与源机之间建立可续接 TCP 隧道，将客户端无感知保活扩展到 **未安装 MOD 的原版玩家**。
   - 源机侧若部署相同协议栈，复用 `SessionRegistry` 的 `(sessionId, token16)` 常量时间校验与单调时钟硬上限熔断规则，即可保证同样 **0 活死人**。
