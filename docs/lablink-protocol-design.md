# LabLink 协议设计 v3.1 —— 双端连接的长期架构（对齐业界先行研究）

> 状态：**v3.1 已实现**（2026-11-15 落地于工作区：半开检测、owner 槽、会话生命周期对齐等，
> 见 `LinkEndpoint` / `LabLinkServer` / `LabLinkClient`；真机对账验证待做，见 v6 路线图 B1）
> 日期：2026-11-05（设计）；2026-11-16（状态更新）
> 范围：phone-app ↔ RokidLink 全部数据面与控制面通信的完全重构设计
> 约束：**现有功能与稳定性优先**——迁移全程 caps 灰度、新旧通道并行、每阶段可独立编译验证与回滚

---

## 1. 目标与非目标

### 1.1 目标

1. **单一数据面**：所有业务数据走一条多路复用连接；CXR 控制面只负责发现/拉活/应急。
2. **对齐被大规模验证的协议设计**，不发明已有标准答案的东西（§3）。
3. **长期可维护**：复用层实现放在无 Android 依赖的纯 Kotlin 共享模块，双端同一份代码，JVM 单测；帧格式带版本，行为有规范可对照。
4. **可观测**：RTT、发送丢弃、队列水位、重连次数有计量出口，UI 可渲染链路健康度。
5. **兼容灰度**：老眼镜端/老手机端组合可用，通过能力位渐进迁移，无需双端同步升级。

### 1.2 非目标

- 不替代官方 CXR 唤醒链路（`KeyDown_Client`/`TTS_AudioFinished` 官方交互保留）。
- 不提升蓝牙物理吞吐（RFCOMM 兜底时吞吐不变，只是不再互相挤）。
- 不改眼镜端系统（cxr-service、adbd 用法维持现状）。
- 不引入 UDP（眼镜端链路是 TCP/RFCOMM 字节流；QUIC/KCP/mosh 类 UDP 方案不适用，但借鉴其思想，见 §3）。

---

## 2. 现状问题清单（重构动机）

| # | 问题 | 位置 | 后果 |
|---|------|------|------|
| P1 | 5 条链路各自握手/鉴权/保活，4 套看门狗时序常量散落 | `BtTunnelService`/`KeepAliveManager`/`ResidentWatchdog`/`CxrBridgeCoordinator` | 行为难推理，调参无单一视图 |
| P2 | `sendCustomCmd` 返回 0 ≠ 送达，无应用层确认 | `AsrBridgeCoordinator.kt:530` 实测 27min 静默丢失 | 关键信令丢失只能事后发现 |
| P3 | 眼镜端 180s 零下行即自杀重启，判据依赖 `AsrPushServer.hasClient` | `CxrBridgeCoordinator.kt:48` | 手机被杀但连接残留时误重启 |
| P4 | 单 SCN RFCOMM 多消费方争抢，协作式让路非硬互斥 | `ConnectionRouteManager` | 投屏/文件/ADB 互相挤 |
| P5 | 反射依赖 SDK 混淆字段 `"d"`，失败静默 | `ConnectionService.kt:525` | SDK 升级即断，无告警 |
| P6 | `LinkProtocol.kt`/`AiChannel.kt` 双份逐字节副本靠门禁守护 | 双端各一份 | 改一端漏一端的风险由纪律承担 |
| P7 | 探针与省电乒乓（占空比 62.5% 循环） | `HeadImuService.kt:43` | 费电、行为诡异 |

---

## 3. 先行研究（v3.1 新增：本轮设计的依据，不是拍脑袋）

对五个业界方案做了规范级对比（来源见 §14）：

| 方案 | 定位 | 对本项目的可用性 |
|------|------|------------------|
| **QUIC**（RFC 9000/9002） | UDP 上的全栈传输：多路复用+加密+连接迁移 | 思想来源；UDP 前提不满足，不直接用 |
| **yamux**（hashicorp，spec.md） | 单条可靠字节流上的流复用，12B 帧头 | **直接采用其线格式与语义**作为复用层核心 |
| **smux**（xtaci，kcptun 底座） | 同上，8B 帧头 + v2 逐流滑动窗口 | 借鉴其 keepalive 默认值与接收缓冲设计 |
| **WebRTC SCTP DataChannel**（RFC 8831/8832/8260） | 消息级可调可靠性+优先级调度 | **直接采用其可靠性/优先级语义** |
| **mosh SSP**（USENIX 论文） | UDP 状态同步、幂等 diff、单包漫游 | 借鉴「最新状态」语义，不采用其传输模型 |

### 3.1 对 v3 初稿的三处关键修正

1. **删除线级 ACK/重传**。v3 初稿在帧里放了 seq+ACK+1.5s 重发——这等于在可靠字节流上重造 TCP，业界（yamux/smux）明确把可靠性外包给底层传输（RFCOMM 与 TCP 都是可靠有序字节流）。修正后：线协议只做**切流**；「必须到达」的语义靠**应用层请求-响应关联**（requestId + 应答帧，即现有 TOPIC_TOOL_CONFIRM 模式的推广）实现，只在真正有业务语义的地方加确认。
2. **帧头 20B → 12B，直接对齐 yamux 规范**。RFCOMM 吞吐宝贵（百 KB/s 级），省 40% 头开销；且 12B 格式有海量生产验证（go-plugin、libp2p、各类隧道），互操作参考实现充足。
3. **严格优先级队列 → 加权公平队列（WFQ）**。RFC 8260/8831 用 2 字节优先级 + 加权公平调度（128/256/512/1024 四档）防止低权重流被饿死；v3 初稿的「ctl > asr > …」严格序在 bulk 持续高压时会饿死文件传输。

### 3.2 从各方案吸收的具体设计

- **yamux**：12B 定长帧头（大端）、Data/WindowUpdate/Ping/GoAway 四类帧、SYN/ACK/FIN/RST 标志、流 ID 客户端奇数/服务端偶数/0 保留会话级、无显式 mux 握手（SYN 后可立即发数据）、每流 256KB 窗口。
- **smux**：keepalive 默认值（NOP 10s 间隔 / 30s 超时判死）、会话级接收缓冲上限防内存爆炸、v2 的 cmdUPD（CONSUMED|WINDOW）逐流窗口语义。
- **QUIC**：连接迁移重置拥塞/RTT 估计（迁移不是免费的）→ 我们的传输切换采用「重建会话+应用层重同步」为默认，重放日志只作为可选扩展；认证在复用层**之前**完成（TLS 先于 HTTP/2 的分层共识）。
- **RFC 8831**：可靠性/有序性是**消息级属性**；大消息必须分片（建议 16KB 级）防止独占关联；优先级用 WFQ。
- **RFC 3758 FORWARD-TSN / mosh SSP**：「最新状态就是全部价值」的流量（HUD 场景、投屏帧）应允许**跳过过期帧**，而不是排队等送达——标记 LATEST，发送队列可合并丢弃旧帧。
- **mosh 的反例教训**：字节必须精确到达且有序的流量（文件、日志、事务）不能用状态同步模型——bulk 通道保持可靠流 + md5 校验。

---

## 4. 分层架构

```
┌────────────────────────────────────────────────────────────┐
│ L4 服务层   业务消息（现有 TOPIC_* 逐一映射迁移）            │
│             JSON 载荷 + msgType + 每类消息自带 ver          │
├────────────────────────────────────────────────────────────┤
│ L3 会话层   AUTH 握手(token)/能力协商/BYE                   │
│             keepalive(10s/30s) / 断线恢复(应用层重同步)      │
├────────────────────────────────────────────────────────────┤
│ L2 复用层   yamux 兼容线格式：12B 帧头 / 流ID / 窗口流控     │
│             发送 WFQ 调度（RFC 8260 四档优先级）             │
│             LATEST 帧可合并丢弃（FORWARD-TSN 语义）          │
├────────────────────────────────────────────────────────────┤
│ L1 传输层   WiFi TCP 直连（优选）│ RFCOMM 透传（兜底）       │
│             可靠有序字节流（可靠性在此层，L2 不重做）         │
└────────────────────────────────────────────────────────────┘
        L1~L3 全部在共享模块 :protocol（纯 Kotlin，JVM 可测）
```

**可靠性归属声明**（本设计最重要的一条边界）：WiFi TCP 与蓝牙 RFCOMM 都是可靠有序字节流 → 线上不丢不改序。唯一的数据丢失点是**发送队列拥塞丢弃**（仅 LATEST 帧），有精确计数。不存在「线上静默丢帧」——这是 v3 初稿做不到的可推理性质。

CXR 控制面（不走 LabLink）只保留 3 类消息：

| 消息 | 方向 | 职责 |
|------|------|------|
| `ll_discover` | 手机→眼镜 | 携带 {ip, port, sessionToken, protoVersion}，引导 LabLink 建连 |
| `ll_wake` | 手机→眼镜 | appStart / 探针拉活眼镜端服务 |
| `ll_emergency` | 双向 | LabLink 不可达时的应急信令（如「重建 LabLink」），数量恒定为个位数 |

---

## 5. 线格式（L2，yamux 兼容）

### 5.1 帧头（12 字节定长，大端序）

```
Version(8) | Type(8) | Flags(16) | StreamID(32) | Length(32)
```

| 字段 | 说明 |
|------|------|
| Version | = 3（线格式版本，**兼作重同步魔数锚点**：每帧首字节必为 0x03，配合头部全字段校验把垃圾误对齐概率压到 1/256）。有意偏离 yamux 的恒 0——无魔数的重同步存在「垃圾对齐成合法头」的实证歧义（:protocol 测试 FrameCodecTest 实证）；代价是放弃 Go yamux 字节级互通，双端均为自有实现，无此需求 |
| Type | 0x0 Data / 0x1 WindowUpdate / 0x2 Ping / 0x3 GoAway / 0x4 Ext(需 caps 启用) |
| Flags | 0x1 SYN（开流，可携带首批数据）· 0x2 ACK（流接受）· 0x4 FIN（半关闭）· 0x8 RST（异常复位）· 0x10 LATEST（可合并丢弃的最新状态帧）· 其余必须 0 |
| StreamID | 客户端奇数从 1 起，服务端偶数从 2 起；0 保留会话级（Ping/GoAway 强制用 0） |
| Length | 随 Type 变化：Data=payload 长度；WindowUpdate=窗口增量；Ping=不透明回显值；GoAway=错误码（0 正常 / 1 协议错误 / 2 内部错误）。**仅 DATA 的 Length 受 payload 上限约束**，其余三类的 Length 是值域，解析器不按 payload 等待 |

单帧 payload 上限 32768（bulk 分片与 RFCOMM 缓冲配套，见 §8）。

已实现注记（:protocol 模块已落地，35 项 JVM 单测全绿；`FrameCodecTest`/`AuthTest`/`SendQueueTest`/`MuxLoopbackTest`/`LinkEndpointTest`）：
- 发送调度为标准 DRR：每流一次访问最多发 quantum=priority×256 字节（按 8KB 帧折算 ctl=8 帧/confirm·asr=4/media=2/bulk=1），配额尽或窗口尽即轮转下一流；整圈无可发帧才阻塞等待（有活干绝不 await，防丢信号死锁——实现期实证修正）。
- 发送窗口扣减发生在写线程出队发送时；允许 ≤1 帧短暂透支（帧 ≤32KB，与 yamux 一致）。
- `onStreamOpened` 只通知**入站**流；本地开的流由 `openStream()` 返回值交付（曾实证本地/远端流入混的回调语义 bug）。
- 发送队列高水位背压为阻塞式（非 LATEST 帧）；测试可用 `SendQueue(highWaterBytes=…)` 注入放宽。

### 5.2 会话建立（auth 先于 mux，QUIC/TLS 分层共识）

```
传输建立(TCP/RFCOMM透传)
  → AUTH 阶段（原始字节流上的定长握手，非 yamux 帧）:
      手机→眼镜: {magic "LL3A", version=3, caps, sessionId(16B), token(16B), role}
      眼镜→手机: {magic "LL3A", accepted, version=min, caps=双方按位与}
  → AUTH 通过后启动 yamux 会话
```

- token 引导：手机建会话前生成 sessionToken，经 CXR `ll_discover` 下发（官方配对链路天然鉴权）；眼镜端监听只接受携带该 token 的 AUTH。**同网段任意主机无法挤占**（通用化解决旧 7660 令牌问题）。RFCOMM 路径由配对链路鉴权，token 仍校验（纵深防御）。
- AUTH 失败 3 次 → 眼镜端临时拉黑该来源 60s（防爆破）。

---

## 6. 通道与 QoS（L2/L3，RFC 8831 语义）

### 6.1 静态通道（奇数，客户端方向开流）

| StreamID | 名称 | 优先级(WFQ) | 交付语义 | 典型流量 |
|----------|------|------------|----------|----------|
| 1 | ctl | 1024（extra high） | 可靠（传输层保证） | 配置下发、开关补推、credit |
| 3 | asr | 512（high） | 可靠 | ASR 文字、按键意图、工具调用上行、连续对话标记 |
| 5 | confirm | 512（high） | 可靠 + 应用层 requestId 应答 | 工具确认、录像控制、打断 |
| 7 | media | 256（normal） | 可靠传输 + **LATEST 可合并丢弃** | TTS PCM、投屏帧、HUD 场景、图片 |
| 9 | bulk | 128（below normal） | 可靠流 + 整流 md5 校验 | 文件、.aix 包、mp4 拉取 |
| 11,13,… | 动态 | 开流时声明 | 按需 | 未来扩展 |

- 优先级常量直接沿用 RFC 8831 建议档位（128/256/512/1024），调度器实现加权公平队列（RFC 8260 交错调度语义）：**每个流按权重分得发送带宽，高权重插队但不饿死低权重**。
- 「必须到达」的语义只在 confirm 通道用应用层 requestId 关联实现（请求帧 → 应答帧，2s 超时业务侧重试），这是业务语义确认，不是传输层重传。

### 6.2 LATEST 语义（吸收 mosh SSP / FORWARD-TSN）

- 帧带 LATEST 标志 → 发送队列中**同一流上更新的同业务帧到达时，未发送的旧帧直接丢弃并计数**（如 HUD 场景：新 scene DSL 已排队，旧 scene 就不必发了）。
- 接收方按业务自洽（HUD 本就按 eid 增量解释；投屏只画最新帧）。
- 适用面：media 通道中「状态型」流量；TTS PCM 属「时序型」，标 LATEST 但接收方按时间戳丢弃过期块。

### 6.3 窗口流控（yamux 模型）

- 每流初始窗口 256KB（yamux 默认）；WindowUpdate 帧按消费进度抬升；窗口耗尽该流暂停发送，**其他流不受影响**（消灭 bulk 挤占 ctl 的 P4）。
- 会话级接收缓冲上限 4MB（smux `MaxReceiveBuffer` 语义），防内存爆炸。
- media/bulk 发送队列高水位 64KB / 低水位 16KB；LATEST 帧超高位合并丢弃，非 LATEST 帧超高位暂停发送（不丢）。

---

## 7. L3 会话层

### 7.1 keepalive 与判死（对齐 smux 默认值）

- 双端每 10s 互发 Ping（stream 0，不透明值回显）；**30s 内未收到对端任何帧**（Ping 或 Data）→ 判死。
- 双端对称、各自独立判断 → 不再存在「一端以为在、另一端已死」（消灭 P3 误重启的机制性方案；眼镜端 180s 自杀重启的判据改为依赖本机制）。
- RTT 由 Ping/Pong 回显值直接测得，进 METRIC。

### 7.2 状态机（双端对称，表驱动可测）

```
OFFLINE ──wake──▶ WAKING ──transport──▶ AUTH ──通过──▶ ACTIVE
   ▲                │(超时)                              │
   │                ▼                                   │ 断线
   │             OFFLINE                               ▼
   │                                              RESYNC（应用层重同步）
   └────────── 退避重连（1s→2s→4s…30s 封顶，±20% 抖动）◀────┘
```

- RESYNC = 重连后按现有「HELLO 后配置补推」机制重建业务状态（开关/配对工具/HUD 场景/连续对话真值——手机端本就是真值源，眼镜端 prefs 可能被清，这套补推逻辑已存在并被真机验证）。
- GoAway（0=正常 / 1=协议错误 / 2=内部错误）与 BYE 场景：眼镜端自杀重启/手机端退出前发 GoAway(0)，对端立即置 OFFLINE 不等心跳超时。

### 7.3 传输切换与迁移（诚实借鉴 QUIC）

- WiFi↔RFCOMM 切换 = 传输层重建 + AUTH + RESYNC。QUIC 的 CID 迁移需要端到端重放日志与路径验证，成本高；RFC 9000 自己也明确迁移会重置拥塞窗口与 RTT 估计——**对 glasses 场景，RESYNC（秒级、复用已验证机制）比无缝迁移（新增复杂度）更稳**。
- 可选扩展（caps 位 `RESUME_LOG`，默认关）：客户端保留各流发送日志（字节偏移），重连时发 `Ext(offsetAck)` 补齐缺口。仅当 METRIC 证明 RESYNC 期间业务可感知丢帧时再启用——**先测量，再增加复杂度**。

---

## 8. 时序与缓冲常量单源（:protocol/LinkTiming.kt）

```kotlin
object LinkTiming {
    const val PING_INTERVAL_MS   = 10_000L    // smux KeepAliveInterval 默认
    const val DEAD_AFTER_MS      = 30_000L    // smux KeepAliveTimeout 默认；3×interval
    const val AUTH_TIMEOUT_MS    = 5_000L
    const val WIFI_CONNECT_MS    = 2_000L     // WiFi 直连尝试上限
    const val RECONNECT_BACKOFF_MS = 1_000L   // ×2 递增，30s 封顶，±20% 抖动
    const val CONFIRM_TIMEOUT_MS = 2_000L     // 应用层 requestId 应答超时（业务侧重试）
    const val MAX_FRAME_PAYLOAD  = 32_768
    const val STREAM_WINDOW      = 262_144    // yamux 每流窗口默认
    const val SESSION_RECV_BUFFER = 4_194_304 // smux MaxReceiveBuffer 默认
    const val QUEUE_HIGH_WATER   = 65_536
    const val QUEUE_LOW_WATER    = 16_384
}
```

所有现有看门狗常量迁移后废弃；任何调参只改这一个文件，双端随模块同步。

---

## 9. 可观测性

- METRIC 帧改为 ctl 流上的应用层消息（每 5s 双向）：`{rttMs, txQueueDepths, senderDrops{stream}, latestMerges, goAways, reconnects, resyncs}`。
- 「失败」的精确定义：`senderDrops>0` = 拥塞丢最新帧；`reconnects` 增长 = 断连；`goAways(非0)` = 协议异常；`resyncs` 增长 = 传输切换。**线上不再存在无计数的静默丢失**。
- 手机端 UI 直接渲染链路健康卡；眼镜端把 METRIC 写本地日志供取证。

---

## 10. 代码结构

```
settings.gradle.kts        include(":protocol")
protocol/                  新共享 module，纯 Kotlin（JVM 可测，零 Android 依赖）
  Frame.kt / FrameCodec.kt      12B 帧编解码 + 字节流重同步（对齐 yamux spec）
  MuxSession.kt                 流生命周期（SYN/ACK/FIN/RST）+ 窗口流控
  Scheduler.kt                  WFQ 优先级调度 + LATEST 合并丢弃
  LinkSession.kt                AUTH + keepalive + 状态机（表驱动可测）
  LinkTiming.kt                 全部时序常量（唯一产地）
  Conformance.kt                一致性测试套件（双端共用）
phone-app/src/main/java/com/rokidlab/phone/link/
  LabLinkClient.kt              会话宿主 + 业务回调适配
  transport/WifiTransport.kt
  transport/RfcommTransport.kt  复用现有 BtTunnelClient 透传到 127.0.0.1:7700
RokidLink/src/main/java/com/rokidlab/rokidlink/link/
  LabLinkServer.kt              同一 protocol 模块的 server 侧宿主
```

- `LinkProtocol.kt`/`AiChannel.kt` 双份副本问题（P6）根治：协议核心是共享 module 单份代码；迁移期旧文件保留，`checkProtocolSynced` 门禁继续运行直到退役。
- `CxrLHiRokidSession` 只新增 `ll_discover/ll_wake/ll_emergency` 三个 topic 收发，数据面职责逐步剥离，不一次性大改（规避 3100 行主循环回归风险）。

---

## 11. 测试策略

| 层 | 测试 | 方法 |
|----|------|------|
| L2 | 编解码黄金向量 | yamux spec 帧样例固化为 hex fixture，encode/decode 双向断言 |
| L2 | 重同步 | 随机垃圾注入后必须恢复出后续合法帧（property-based） |
| L2 | 窗口流控 | 窗口耗尽暂停/WindowUpdate 恢复；bulk 高压不饿死 ctl（WFQ 断言） |
| L2 | LATEST 合并 | 同流新帧入队 → 旧未发送帧被丢弃且计数 |
| L3 | 状态机 | 表驱动 (state, event) → 断言新 state + 动作；穷举覆盖 |
| L3 | 心跳对时 | 模拟单端静默，双端须在 DEAD_AFTER 内同时判死 |
| 双端 | 一致性 | `Conformance.kt` 同时被 phone-app 与 RokidLink 的 JVM 单测引用，行为漂移即红 |

原则沿用仓库既有纪律：优化/新路径必须配「新结果 == 旧结果」等价断言；每个测试先确认「真的能红」。

---

## 12. 迁移路线（caps 灰度，双端无需同步升级；现有功能与稳定性优先）

| 阶段 | 内容 | 验收 |
|------|------|------|
| **P0 快赢**（不动架构） | ① confirm 类信令经现有 CXR 通道加 requestId 应答确认（修 P2）；② 手机端经推送通道定期上行心跳帧（修 P3 误判）；③ `LinkTiming` 先落 `LinkProtocol` 内（随同步门禁守护）；④ 大流量 WiFi 可用时强制直连 | 失败率下降可量化 |
| **P1** | `:protocol` module 落地（yamux 兼容复用层+AUTH+测试全套，先行合入未接线）；眼镜端 LabLinkServer 监听 :7700；手机端 LabLinkClient 旁路接入，迁 asr/confirm；caps 新增 `MULTIPLEX_LINK` 位 | 新旧通道并行，METRIC 对比稳定性 |
| **P2** | 迁 media/bulk（TTS PCM、HUD、投屏、文件）；退役第二条 RFCOMM 推送通道与 7660；GoAway/RESYNC 全量启用 | 5 条链路 → 2 条（CXR + LabLink） |
| **P3** | CXR 数据面退役，仅剩 ll_discover/ll_wake/ll_emergency；旧副本删除，门禁下线 | 单数据面 + 极小控制面 |

每阶段可独立编译验证、独立回滚；阶段间以 caps 位与 `LinkTiming` 常量为开关。

---

## 13. 与现有 TOPIC_* 的映射附录（P2 迁移清单）

| 现有 | 迁移去向 |
|------|----------|
| TOPIC_HELLO / HELLO_REQ | AUTH 握手 + ctl 流（processStartAt 语义保留） |
| TOPIC_TOOL_CONFIRM / RESULT / CLOSE | confirm 流（requestId 应答语义内建） |
| MARKER_TOOL_CALL / PHOTO_ASK / ASR_READY / CONTINUE_DIALOG / OPEN_AI | asr 流 |
| TOPIC_TTS_PCM / _CTRL、TOPIC_SHOW_IMAGE、HUD_CTRL、CHART_*、PROCESS_* | media 流（HUD/图表/过程状态帧标 LATEST） |
| .aix 下载（7658）、文件、mp4 拉取、投屏（7654） | bulk 流（C 级流，md5 校验） |
| TOPIC_PING / SELF_HEAL_PING | 内建于 L3 keepalive |
| rokidlab_glasses_ip（GlassesIpReporter） | ll_discover（CXR 控制面） |
| TOPIC_PUSH_RESTART | ll_emergency |
| MARKER_AMBIENT_* / TOPIC_AMBIENT_CTRL / RECORD_* | asr / confirm 流 |

---

## 14. 任务 #4 实施记录：自适应迁移与退役判据（2026-11-06）

> 本节记录实现与 §12/§13 原计划的**有意偏差**。协议即文档：代码怎么跑，这里就怎么写。

### 14.1 实际落地：注册即路由（不改业务载荷、不改 handler）

| 层 | 文件 | 职责 |
|----|------|------|
| L4 消息 | `:protocol/DownlinkMessage.kt` | `[4B topicLen][topic][caps.serialize() 原始字节]`；首字节 0x00 与控制消息硬隔离 |
| L4 控制 | `:protocol/ControlMessage.kt` | ctl 流文本 `LABCTL/1 TOPICS?` / `LABCTL/1 TOPICS a,b,c` |
| 眼镜端 | `RokidLink/LabDownlinkDispatcher.kt` | 33 个 `MsgCallback` 登记表；`registeredTopics()` 是路由白名单唯一真值来源 |
| 眼镜端 | `BtTunnelService.startLabLink()` | 入站消息 → `Caps.fromBytes` → 直接调用**原来那个** `MsgCallback` |
| 手机端 | `phone-app/LabDownlinkRouter.kt` | 三道护栏 + 流分配 + 自动回落 + 一键开关 |
| 唯一插入点 | `CxrLHiRokidSession.rawSendCustomCmd` | 覆盖全部下行大流量；A 路径 `link.sendCustomCmd` 一行未动 |

关键性质：**AiChannel 编解码、31 个 handler、`markDownlink()`/`wakeIfAsleep`/主线程 post 等实测副作用全部零改动**。眼镜端 `subscribeTopic()` 包装只做「多登记一次回调对象」，是 33 处纯机械替换，语义完全等价。

白名单不是双端硬编码，而是眼镜端在 ctl 流上把自己真实订阅过的 topic 通告给手机端。好处：两端不可能漂移；官方频道/自举帧不在通告里 ⇒ 天然永不改道；老眼镜端无会话 ⇒ 手机端收不到通告 ⇒ 全部走 CXR（无需灰度开关）；会话断 ⇒ 白名单清空 ⇒ 自动回落。

三道护栏：`enabled` 总开关 / 会话活跃 / `topic ∈ 通告白名单 且 ∉ ALWAYS_CXR`（两端各守一道纵深防御）。`route()` 只要返回 false，调用方立即继续用原 `sendCustomCmd` —— 不存在「改道后静默丢帧」。流分配：confirm→5、图片/HUD/图表/过程→7、其余→1；LATEST 合并本次**未启用**（同一 media 流上跨 topic 合并会误覆盖，留待按 topic 分键后再开）。

### 14.2 与 §13 原映射表的偏差：这些帧永久留在 CXR

| 原计划 | 实施结论 | 证据 |
|--------|----------|------|
| `Ai` 频道全部并入新数据面 | **永久不可迁移** | `KeyDown_Client` / `TTS_AudioFinished` / `ASR_Result` / `TTS_Result` / `Exit` 必须是**手机→眼镜入站帧**，经 cxr-service 官方 `AiMessageDispatcher` 才开麦开场景；socket 数据面不进这条分发链（`KeyButtonService.kt:171-185`、`AiConversationService.kt:4362`） |
| `ll_discover` → 控制面 | 保留（本就是 CXR） | LabLink 自身靠它拿 16B 令牌，是**自举依赖** |
| `TOPIC_PING` → 内建 keepalive | 保留 CXR | 它驱动眼镜端 `checkDownlinkHealth()` 的「CXR 路由 stale」判据；改道会误判零下行 → 180s 后 Alarm 自杀重启（实测教训） |
| `TOPIC_HELLO_REQ` → AUTH | 保留 CXR | 承载能力位 + 第 4 字段 `processStartAt`（连续对话/按键/抬头配置补推），依赖现有握手时序 |
| `TOPIC_PUSH_RESTART` → `ll_emergency` | 保留 CXR | 「CXR 仍存活时踢活推送服务」的兜底链，语义就是走 CXR |
| PCM / 官方字幕频道 | 保留 CXR | 依赖 `value` 原始字节语义，当前下行消息只承载 Caps |
| 7654 投屏 / 7658 .aix / 8848 WebServer | 本次不动 | 属独立 TCP/HTTP 链路，本来就不在 `sendCustomCmd` 数据面 |

结论：**CXR 数据面不可能收缩为「仅 ll_* 三条消息」**。这是官方 SDK 分发架构决定的硬约束，不是迁移没做完。

### 14.3 为什么没有执行「退役旧数据面」

任务 #4 原描述含「删除第二条 RFCOMM、7660/7654/7658、双份副本、下线门禁」。实施中判定**当前不能做**：

1. 新数据面尚未真机验证（WiFi/蓝牙双路径长稳、Caps 跨端 `serialize`/`fromBytes` 往返、AUTH 重连）。此刻删旧通道＝把唯一回落路径一起删掉，直接违反「保证现有功能跟稳定性」的硬约束。
2. §14.2 的 1~5 项永久依赖 CXR，旧通道不是「临时兼容层」而是主链路的一部分。
3. `LinkProtocol.kt`/`AiChannel.kt` 双份副本仍被全仓 40+ 文件引用，退役需先把常量迁到 `:protocol/Topics.kt` 并逐文件改引用，是独立一轮重构。

### 14.4 可退役项与前置判据（后续独立任务）

| 可退役项 | 必须先满足 |
|----------|------------|
| 第二条 RFCOMM `AsrPushServer`/`AsrPushClient` + 7660 | 真机确认 asr 流在 WiFi/BT 两路径连续 24h 零丢字，且会话重建后自动恢复 |
| 双份副本 + `checkProtocolSynced` | 常量全部迁到 `:protocol`，双端全量测试通过，且无第三方旧端需要兼容 |
| 7654/7658 并入 media/bulk | 先实现 C 级可靠流（分片 + credit + md5），真机吞吐压测不低于现值 |
| 下行 ping | 先把眼镜「手机在场」判据切到 `LabLinkServer.hasActiveSession`，并验证无误自杀重启（P3 遗留项） |

### 14.5 验证结果（本轮）

- `:protocol:test` **51 项**、`:phone-app:testDebugUnitTest` **1712 项**、`:RokidLink:testDebugUnitTest` **39 项**，三端全绿；preBuild 门禁 `checkProtocolSynced` + `checkToolWiring` 均通过。
- 新增：消息编解码 10 项、路由护栏 13 项、ctl 握手端到端 1 项。后者刻意复现「AUTH 一完成就发 `TOPICS?`」的最坏时序，连跑 3 次稳定（TCP 有序保证 SYN 先于 DATA，流必先就绪）。
- 顺手修掉一个既有 flake：`failingPhone` 过早 close socket 让服务端漏记第三次 AUTH 失败（3 次错令牌只记到 2）。
- 按用户约定：**未打包、未装机、未做设备实测**。

### 14.6 真机验证步骤（由用户执行）

1. 自行构建安装后**分端**过滤日志（两端 TAG 不同）：手机端 `LabLinkClient|LabDownlinkRouter|BtTunnel|AsrBridgeCoordinator`，眼镜端 `LabLinkServer|LabLinkBootstrap|BtTunnelServer|KeyButtonService`。
2. **先确认服务端真的在监听**：眼镜端应见 `LabLinkBootstrap: LabLinkServer started: port=7700 (reason=...)`，或 `adb shell ss -ltn | grep 7700`。没有这条后面全是「假绿」——白名单为空会让业务 100% 回落 CXR，功能表现完全正常，但新链路一次都没被用到（§14.7 实测）。
3. **确认走的是 LabLink 专用 SCN**（§14.9）：眼镜端 `LabLink dedicated SCN listening`，手机端 `Tunnel :7701 → :7700 listening (dedicated-LabLink)`。若出现 `LabLink dedicated SCN failed, fallback to shared SPP`，说明眼镜端仍是旧包或蓝牙栈拒绝注册第二个 SDP 服务，此时会退回 §14.9 根因 B 的通道争抢，**不能算通过**。
4. 期望序列（⚠️ **`session up` 不是通过判据**，见 §14.8）：
   `lab_discover: token provisioned` → `session up` → `LabLink topics request sent: true` →
   眼镜端 `LabLink topics announced (N migratable, accepted=true, lablink{tx=… rx=…})` →
   **手机端 `topics announced: N, routable=M` 且 M>0** —— 只有这条出现，下行才算真正改道。
5. **会话重建后必须再次出现第 4 步**：断蓝牙 / 杀眼镜端服务 / 关 WiFi 只留蓝牙，重连后应重新 `topics announced: N, routable=M`。只 `session up` 而白名单恒空、且此后 `ll_discover` 与 `:7701` 日志彻底静默，即为 §14.9 根因 A 复发。
6. 触发图片下发 / HUD / 工具确认，确认眼镜端到达；`LabLink downlink caps decode failed` / `no handler` / `malformed` 应恒为 0（**前提是先满足第 4 步**，否则零覆盖下这个指标不作数）。
7. 杀眼镜端服务 / 重装后观察自愈：应见 `reason=lab_discover` 或 `reason=watchdog` 重建，并在 30s 内重新 `session up`；半开断链应见 `transport half-open (reader|writer)` 并**立即**重连，不再等 30s 判死。
8. 长稳：静置 5–10 分钟确认无 `dead-after`、无反复 `session down`；随后 WiFi↔BT 切换多次与 24h 双路径长稳。
9. 任何异常时把 `LabDownlinkRouter.enabled` 置 `false` 即全量回落 CXR —— ⚠️ 它是**代码里的 var**，需重新编译打包才生效，不能即时止损；运行时回滚开关尚未实现（待办）。

---

### 14.7 真机首轮验证（2026-11-06 09:47–09:55）：全量假绿与启动根因

**现象**：用户测试若干功能均正常，但双端日志显示新链路一次都没建立。手机端每轮
`ll_discover sent` → `WiFi … unavailable` → `fallback RFCOMM tunnel` →
`connect error: AUTH io error: null`；眼镜端 15 次
`lab_discover received but LabLinkServer not running`，`ss -ltn` 只有 7660/5555 无 7700，
`BtTunnelServer: Target port: 7700 → ECONNREFUSED`。设备上眼镜端 base.apk 的 SHA256
与 09:33 构建产物一致，排除装错包。

**假绿机理**：会话未建立 ⇒ ctl 通告不到 ⇒ `LabDownlinkRouter` 白名单为空 ⇒ 下行 100% 回落
CXR、上行 100% 回落 AsrPush。因此 `caps decode failed` / `no handler` 为 0 并不代表解码正确，
而是「一条 LabLink 消息都没到过」。**今后判通过必须先看到 `session up` + 7700 监听。**

**根因（更正此前「服务重启时序」的误判）**：`BtTunnelService.startLabLink()` 首行
`if (labLinkServer?.boundPort != -1) return` —— 字段初值 `null`，Kotlin 中 `null != -1`
恒为 `true`，方法首次调用即 return，`LabLinkServer` 从未被创建。这是必现 bug，与
崩溃/重启无关。`:protocol` 51 + RokidLink 39 项单测全绿却没抓到：所有测试都直接
`new LabLinkServer()` 并手动 `start()`，**没人测「谁把它启动」这一层宿主语义**。

**修复（不碰协议线格式、不碰任何业务 handler）**：

1. 新增 `LabLinkBootstrap`（进程级单例、同一把锁）：幂等判据改为
   `active?.isListening == true`；只有 `start()` 成功才 `setActive`，绑定失败不留死实例。
2. 四个入口共用自愈：`BtTunnelService.onCreate` / `onStartCommand` / 30s `checkHealth` 巡检 /
   CXR `ll_discover` 回调懒启动。服务被停、进程重启、listen 意外死亡都不依赖启动时即可恢复；
   `ll_discover` 本轮即可就地起服务并引导令牌，无需等下一轮。
3. `LabLinkServer` 新增 `isListening`（运行标志 + listen socket 存活 + accept 线程存活）与
   `lastStartError`；`start()` 失败记录原因并关闭半开 socket；`acceptLoop` 异常退出清运行标志，
   使巡检能识别并重建。
4. 下行接线（ctl 通告 / Caps 还原 / dispatch）从 Service 原样搬到
   `LabLinkBootstrap.DownlinkListener`，日志 TAG 统一为 `LabLinkBootstrap`。

**验证**：新增 `LabLinkBootstrapTest` 5 项（冷启动真 bind + TCP 握手、幂等、stop 后重建、
半死实例重建、绑定失败不留 active 且可恢复）；`:RokidLink:testDebugUnitTest` 45 项全绿，
`:protocol:test` 51 / `:phone-app:testDebugUnitTest` 1712 保持不变，四道 preBuild 门禁与
双端 `compileDebugKotlin` 通过。按约定未打包、未装机、未做设备实测。

**教训（补入审计判据）**：「组件自身测试全绿」≠「组件被正确启动」。旁路新建的组件必须有
一条从冷启动到真监听的宿主级断言；否则回落路径会把故障伪装成全绿。

---

### 14.8 真机第二轮验证（2026-11-06 10:28–10:29）：会话建起来了，业务仍在 CXR

**进展**：§14.7 的启动修复生效。眼镜端新进程 `pid 10414` 于 10:28:14.669 加载新包，
`LabLinkBootstrap: LabLinkServer started: port=7700 (reason=service-onCreate)`；
随后 `token provisioned`、`session up (127.0.0.1)` ×3、手机端 `session up via BT-tunnel(:7701→:7700)`、
`LabLink topics request sent: true`。7700 无监听 / `ECONNREFUSED` / `not running` 全部消失。

**两个阻断现象**：

1. **能力通告单向丢失**：眼镜端 `LabLink topics announced (25 migratable)` 三次，
   手机端 `topics announced: N, routable=M` **零次**，连 `topics announce ignored` 都没有。
   白名单为空 ⇒ 下行仍 100% 回落 CXR ⇒ 功能正常依然是假绿，且这次更隐蔽（`session up` 有了）。
2. **会话每 ~40s 判死重建**：`10:28:43 session up` → `10:29:23 dead-after-30000ms` →
   `10:29:26 session up`。40s ≈ 10s 首轮 PING + 30s 判死窗口，说明 keepalive PING 双向都没到达。

**方向判定**：手机→眼镜正常（AUTH 成功、`TOPICS?` 被收到并回复）；眼镜→手机方向在会话
建立后一个字节都没到（ctl 通告与 PING 同源）。不是握手/协议/端口问题。

**隧道层证据（本轮补查）**：`BtTunnel(17314)` 为 5556→5555、7660、7701→7700、8849→8848
等端口各自建立独立 RFCOMM 连接，但**全部共用同一个 SPP UUID**
`00001101-0000-1000-8000-00805F9B34FB`（`ConnectionRouteManager.TUNNEL_UUID` /
`BtTunnelServer.TUNNEL_UUID`），眼镜端单个 `BluetoothServerSocket` 并发 accept。10:28:42–47
日志中反复出现 `RFCOMM create rejected (channel busy)`、`already at opened state`、
`RFCOMM slot_id 863/866/867 not found`、`port_rfc_closed reason=Closed[19]`、
`Tunnel connection closed` —— 多条隧道在同一 SCN 上互相挤占。LabLink 新增的 7701 是
**常驻长连接**（旧 ADB/推送多为短连接或按需重建），把既有争抢进一步放大。

**协议层根因（本轮修复对象）**：`MuxSession.readerLoop()` / `writerLoop()` 在读到 EOF 或写抛
`IOException` 时**静默 return**：会话状态仍是 `ACTIVE`，另一端还能继续把帧写进队列，
keepalive 只能靠 30s 无帧判死。这段空窗里白名单为空、下行全回落，而日志不留任何痕迹。
这是「反向已断、正向还通、40s 后重建」的直接成因，也是 §9 可观测性设计的漏项。

**修复（线格式与 33 个业务 handler 零改动）**：

| 层 | 改动 |
|---|---|
| `:protocol/MuxSession.kt` | `Listener.onTransportDied(direction, cause)`；reader EOF/IOException 与 writer IOException 各自**立即**通知一次（`AtomicBoolean` 去重 + `teardownLocal()`），主动 `close()`/GO_AWAY 不误报 |
| `:protocol/LinkEndpoint.kt` | 新增 `onKeepaliveWarning` 出口：仅 idle > 判死窗口一半或判死当刻回调，带 `tx/rx/pending` 帧计数 —— 正常链路零日志，异常前约 15s 起可区分「PING 没发出」与「发了没收到」 |
| 眼镜端 `LabLinkServer.kt` | 接线 `onTransportDied` → 立即 `closeCurrentSession("transport-reader|writer: …")` + 快照日志；`sendUp` 的 stream 未开 / 写失败 / 拒绝不再静默吞掉，全部留痕；`session down` 日志带 `snapshot()` |
| 眼镜端 `LabLinkBootstrap.kt` | 通告日志改为 `topics announced (N migratable, accepted=<bool>, lablink{tx=… rx=…})` —— 旧版无条件打「已通告」，无法区分「没发」与「发了没到」 |
| 手机端 `LabLinkClient.kt` | 接线 `onTransportDied` → 立即 `closeSession` 触发 1s 快速重连；`session down` 日志带**关闭前**抓取的帧计数快照；`send` 失败留痕 |
| 手机端 `AsrBridgeCoordinator.kt` / `LabDownlinkRouter.kt` | `scheduleTopicsRetry()`：会话建立后白名单为空每 2s 重发 `TOPICS?`（最多 3 次），到达即停；三轮仍空打 W 级告警 `topics announce missing after 3 retries`，把静默假绿变成显式告警 |

**验证（本轮）**：新增 `TransportHalfOpenTest` 4 项（单向 read 死亡即时通知、单向 write 死亡
即时通知、健康空闲 24 个 PING 周期不误报、服务端主动 ctl 通告经 `StreamFramer` 到达客户端），
`LabLinkServerTest` +1（宿主收到 `transport-reader` 并拆会话），`LabLinkClientTest` +1
（眼镜端 ctl 通告到达手机 `onMessage(CTL)`）。前两条半开用例在实现前**确实为红**，修复后转绿。
`:protocol:test` **55** / `:RokidLink:testDebugUnitTest` **46** / `:phone-app:testDebugUnitTest` **1713**
全绿；`checkProtocolSynced` + `checkToolWiring` + 双端 `compileDebugKotlin` 通过。
按约定**未打包、未装机、未做设备实测**。

**后续已在 §14.9 解决**：本轮把「RFCOMM 通道争抢」归为需等 24h 长稳再动的既有架构缺陷，
但第三轮真机证明它会**直接阻断建连**（不是长稳问题）——`Client connected on :5556` 1ms 后
LabLink 侧即 EOF。故 §14.9 已按「LabLink 专用 UUID + 第二个 `ServerSocket`」落地，
既有四条通道零改动。彻底统一成「一条 RFCOMM 承载多目标端口」的隧道层多路复用仍归入 #5
（改动面覆盖 ADB/投屏/推送，需 24h 长稳数据后再动）。

**教训（补入审计判据）**：可靠字节流之上的「会话还活着」不能只看状态机 —— 必须让
**传输层单方向死亡成为一等事件**。回落路径越完善，静默半开越难被发现；
因此可观测性的判据不是「有没有日志」，而是「故障时能不能区分『没发』与『发了没到』」。

### 14.9 真机第三轮验证（2026-11-06 11:10–11:13）：首次真通，暴露两个独立根因

**首次真通（帧层结论：协议修复方向正确）**

```
11:11:24.234  session up via BT-tunnel(:7701→:7700)
11:11:24.341  topics announced: 25, routable=25 (lablink-route{enabled=true up=true topics=25 alwaysCxr=12})
```

AUTH、双向帧、ctl 通告、白名单往返全部成立 —— 前三轮的协议层修复无需再改。
但会话只活了 2.5s，之后功能全部回落 CXR，故本轮**仍不通过**。

**根因 A：静态流读线程依赖全局存活标志（代码 bug）**

`LabLinkClient.authAndActivate()` 先 `openStaticChannels().forEach { attach(it) }`、再置
`hasActiveSession = true`；而 `ActiveSession.attach()` 的读线程条件是
`while (hasActiveSession && !closed)` —— 用的是**全局位**，重建会话时为 false，读线程
`start()` 后判到 false 立即退出，五条静态流全部无消费者。

证据：11:11:30 重连后眼镜端 4 次 `topics announced (25, accepted=true)`、手机端 `rx`
2→6→8（帧确实到达），`onTopics` 却零次；`topics request retry #1..3` 全失败 →
`topics announce missing after 3 retries — downlink stays on CXR`。更隐蔽的次生效应：
PING/PONG 仍刷新 `lastActivityAt`（`activityHook` 挂在 `MuxSession.readerLoop`，收到任意帧即
touch）⇒ 永不判死、`up=true` 永久挂起、`connectLoop` 卡在 `while (hasActiveSession)` ⇒
11:11:36 后 `ll_discover sent`=0、`:7701` 隧道=0，只剩 CXR `downlink ping`。

修复：读线程只看**本会话** `closed`；`ActiveSession.close()` → `endpoint.close()` →
`MuxSession.close()` → `deliverReset()` 会唤醒 `read()` 抛 `IOException`，读线程据此退出，不泄漏。
新增 `attachGate` 测试钩子把「读线程已 start、全局位尚未置位」的窗口撑成确定性时序；
`LabLinkClientTest.static stream readers consume messages before global active flag is set`
在实现前**确实为红**（6 条中仅此条失败，`AssertionError:245`），修复后转绿。

> 判据：**跨会话不得共享全局存活标志**。子组件生命周期必须锚在自己的会话对象上；
> 保活只看「有没有收到任意帧」时，业务通道全死也会被判为健康 —— 完善的回落路径会把这种
> 「假活会话」伪装成功能正常。

**根因 B：RFCOMM 同一 SCN 只允许一条客户端通道（架构）**

5556(adbd) / 7660(推送) / 7701(LabLink) / 8849(WebServer) 共用标准 SPP UUID
`00001101-…`、同一 scn=5 / dlci=10。`BtTunnelClient` 的短退避重试能消化「短连接互相错开」，
但 LabLink 是**常驻长连接**：11:11:26.794 `Client connected on :5556` → 蓝牙栈
`RFCOMM_CreateConnectionWithSecurity: already at opened state 2 … port=14` →
`bta_jv_rfcomm_connect: RFCOMM_CreateConnection failed` → 连带 CLOSE 已存在的
slot 1018（LabLink 那条）`Closed[19]` → 1ms 后 `transport half-open (reader): EOF`。
眼镜端 11:10:06–11:11:36 因此 `session up` → 1~2s `EOF` → `session down` 循环 10+ 次。

修复（**线格式零改动、既有四条通道零改动**）：
- 新增 `:protocol/LinkTransport` 作为双端唯一真值，含 `TUNNEL_UUID`（历史 SPP）、
  `LABLINK_UUID`（专用）、`LABLINK_PORT=7700`、`LABLINK_LOCAL_PORT=7701`。
- 眼镜端 `BtTunnelServer` 用 `LABLINK_UUID` 再起一个 `BluetoothServerSocket`，accept 后
  **复用同一个 `handleConnection()`**（仍读 4B 目标端口）⇒ 无需新协议。注册失败只记日志，
  既有 SPP 隧道照常工作。
- 手机端 `BtTunnelClient.start/handleConnection/openRfcomm` 支持注入 UUID；
  `ConnectionRouteManager.tunnelToLabLink()` 走专用 SCN，`AsrBridgeCoordinator` 改调它。
  专用 SCN 建链失败（眼镜端仍是旧包）时自动回落共享 SPP，并打 W 级日志标记降级。
- `LinkTransportTest` 两条结构性护栏：两个 UUID 不得相同、本地端口须符合既有分配规则。

**附带发现**：① 11:11:09.806 眼镜端 `Canvas: trying to use a recycled bitmap`
（`ImageView.onDraw`）崩溃 → pid 11575 死亡、11:11:10.903 重启 12354，历史 HUD/图片 bug，
会打断长稳，属独立任务；② WiFi 直连 100% `SocketTimeoutException`（眼镜整机无网络），
因此 BT 兜底是唯一路径，正好撞上根因 B；③ 8848 WebServer 持续 ECONNREFUSED。

**验证（本轮）**：`LabLinkClientTest` +1（先红后绿）、`LinkTransportTest` +2。
`:protocol` **57** / `:RokidLink` **46** / `:phone-app` **1714** 全绿；
全部 preBuild 门禁 + 双端 `compileDebugKotlin` 通过。按约定**未打包、未装机、未做设备实测**。
第四轮判据见 §14.6 第 3–5 步（专用 SCN 生效 + 通告到达 + 重建后再次到达）。

### 14.10 真机第五轮验证（2026-11-06 12:58–13:01）：首次全判据通过

> 12:56 只重装手机端（眼镜端二进制 SHA `d6f194af…` 未变，避免 `install -r` 的 force-stop 打断正在跑的 :7700），手机端新进程 27193 自行启动、眼镜端仍是 11:47 的 13239。两端 `logcat -G 16M` 后判据日志完整保留（第四轮被环形缓冲冲掉的坑已解）。

| §14.6 判据 | 证据 | 结论 |
|---|---|---|
| 专用 SCN 生效 | 手机 12:58:20.497 `Tunnel :7701 → :7700 listening (dedicated-LabLink)`；眼镜 12:58:21.025 `LabLink tunnel client connected` → `Target port: 7700`；两端 `fallback to shared SPP` 0 次 | ✅ |
| 白名单双向到达 | 手机 `topics announced: 25, routable=25` ×3；眼镜 `topics announced (25 migratable, accepted=true)` ×3，一一对应 | ✅ |
| **重建后再次到达** | 13:01:16 / 13:01:29 两次断链后，13:01:20.669、13:01:33.884 重新通告（眼镜侧 13:01:20.914 / 13:01:34.129） | ✅ 根因 A 修复实证 |
| 半开即时自愈 | 眼镜 `transport half-open (reader): EOF` → 立即 `session down`；手机 `transport half-open (writer): SocketException: Socket closed` → 2~4s 内重连；无 30s 判死、无永久挂起、无第三轮那种 10+ 次风暴 | ✅ |
| 无解码/路由错误 | 两端 `route failed` / `caps decode failed` / `no handler` / `malformed` 均 0 | ✅ |

**首次证明下行真的改道（不是只有白名单就绪）**：会话活跃窗口 12:58:21–13:01:16 内，CXR 下行只剩 14×`Ai`、3×`tts_stop`、3×`rokidlab_tts_pcm_ctrl`、3×`rokidlab_hello_req`、2×`rokidlab_ping`、1×`tts_play`（全属 §14.2 永久 CXR 项），**`rokidlab_hud_data` / `show_image` / `process_step` 0 条**；同期眼镜端 13:00:00–13:00:18 正常收到 `hud_data: keys=[ai_state]`、`process step: ...`、`Received show_image: base64Len=48300` 并渲染 `image overlay: 177x133`。眼镜端会话 `lablink{tx=117592 rx=117587 latestDropped=0}` ⇒ 3 分钟承载约 117KB 双向业务流量，不是只有 PING/PONG 的空转。窗口外的 5 条 `CxrController: request cmd:rokidlab_hud_data` 全落在「白名单未就绪 / 刚断链」时刻 ⇒ 自动回落 CXR 同样按设计工作。
⚠️ `route()` 成功路径不打日志，改道结论靠「CXR 侧缺席 + 对端 handler 到达 + 字节计数」三方交叉得出；后续应在 `snapshot()` 加改道帧计数，把「没发 / 发了没到」做成一等可观测事实（§9）。

**上行 ASR 也已在新链路**：12:58:41 `ASR via LabLink: __LAB_ASR_READY__` 与用户语音「写一首关于西安的诗，然后配上一张相应的图。」；旧 push 通道并存（未退役，见 §14.3）。

**配图 UA 修复生效**：13:00:01 `show_image queued: https://upload.wikimedia.org/.../Xi%27an_Bell_Tower...jpg`；装机后 `ChatImageCache` 的 `load ... failed` / `fetch ...: HTTP 403` **0 条**（第四轮同一图床必现 403），眼镜端 13:00:17 正常收到 base64 图。仅缺手机气泡的目视确认（成功路径无日志）。

**遗留（本轮新观察）**
- 🚨 13:01:16 手机侧 `RFCOMM connection closed, reason=Closed[19], UUID=0x1101`（scn 6/7、slot 118）⇒ 第三轮根因 B 的**共享 SPP 通道互相踢仍在发生**；但 LabLink 走专用 UUID，表现为 EOF 而非被 `Closed[19]` 直接关闭，且 2~4s 自愈。结论：**LabLink 已隔离，共享 SPP 争抢本身未根治**，既有 5556/7660/8849 仍可能抖动。
- ⚠️ 13:01:31.390 `Long monitor contention with owner lablink-client (6346) at LabLinkClient.connectLoop()(LabLinkClient.kt:196) ... snapshot() for 2.002s`：`synchronized(sessionLock)` 内 `currentSession?.close("reconnect")` 持锁约 2s，主线程 `snapshot()` 被阻塞，有 ANR 风险（waiters=0，尚未造成可见卡顿）。应把 close 移出临界区或异步化。
- 旧项保留：8848 ECONNREFUSED（4 次）、`AiuiProject: delete via 127.0.0.1:8849 failed`、启动竞态 `lateinit property cxrL has not been initialized`、`WebTools` 抓百度百科 403 / Wikimedia 分类页 404（上层工具，不影响链路）；`Canvas: trying to use a recycled bitmap` 本轮 0 次。运行时回滚开关仍是代码里的 `var`（§14.6 第 9 步），未实现。

**结论**：第五轮**通过** —— 专用 SCN、白名单通告、下行改道、断链回落与重建自愈五个环节在真机首次连成闭环。仍不建议据此退役旧数据面（§14.4 的 24h 双路径长稳尚未做）。

### 14.11 第五轮后修复：sessionLock 锁竞争 + 双端改道计数（2026-11-06 13:0x）

**① 锁竞争（§14.10 遗留 2）**：`LabLinkClient.connectLoop()` / `closeSession()` 原先在
`synchronized(sessionLock)` 内调 `ActiveSession.close()`，而 `endpoint.close()` 要 join 读线程 /
flush writer，真机 13:01:31 持锁约 2s，ART 报 `Long monitor contention ... snapshot() for 2.002s`。

不变式：**`synchronized(sessionLock)` 临界区内不许出现任何 IO / join / 回调**。
新增 `releaseSession(reason)`：锁内只做「取出 + 置 null」，`close()` 与测试钩子一律在锁外；
并发的 `closeSession` 与 `connectLoop` 清理只有一个能取到非 null 会话，close 仍只执行一次
（`ActiveSession.close` 自身也有 CAS 幂等）。代价：会话指针会先于 endpoint 关闭被置 null，
清理期间 `snapshot()` 看到 tx/rx=0 属预期；判死硬证据已由 `closeSession` 提前取的 `snap` 保存。
清理线程自己被 close 拖住只会推迟本轮重连，不再拖累主线程。

回归：`LabLinkClientTest.snapshot stays responsive while a dead session is being closed` 用
`closeGate` 把清理窗口撑成确定性时序。**先红后绿已验证**：临时改回「锁内 close」时
7 条中该用例确定失败（`AssertionError:317`），恢复后全绿。

**② 改道计数（§14.10 的可观测性缺口）**：`route()` 成功路径原先零日志，改道只能靠三方反推。
- 手机端 `LabDownlinkRouter`：`routedFrames` / `routedBytes` / `routeFailures` 累计 + `windowRouted`
  按能力通告切窗；`accepts=false`（按设计留 CXR）**不计入失败**，`send=false`/抛异常才计。
  `snapshot()` 输出 `routed=N routedBytes=B failed=M`，`topics announced` 日志追加
  `prevWindowRouted=N`（每次会话重建结算上一窗口），`unbound` 日志也带快照。
- 眼镜端 `LabDownlinkDispatcher`：`deliveredFrames` 只在 `dispatch()` 真正调到 handler 时 +1
  （该方法是 LabLink 下行的唯一入口，CXR 不经过）；`LabLinkBootstrap` 通告日志带
  `delivered=N`，长会话期间每 50 帧补一条 `LabLink downlink delivered=N`。

两端累计数字一对照即可区分「没发」与「发了没到」；⚠️ 窗口边界并不自动对齐（手机端按通告
切窗、眼镜端是进程级累计），跨会话对账仍需人工看增量 —— 未改 `ControlMessage` 线格式，
避免双端必须同步升级。

**验证**：`:protocol` **57** / `:RokidLink` **47** / `:phone-app` **1723** 全绿（新增 6 条），
preBuild 六道门禁 + 双端 `compileDebugKotlin` 通过。按约定**未打包、未安装、未做设备实测、未提交**。
⚠️ 本轮**改了眼镜端源码**（`LabDownlinkDispatcher` / `LabLinkBootstrap`），assets 里的
`RokidLink.apk` 仍是 11:32 那版 ⇒ 下次装机必须 `assembleDebug` **不加 `-x`**，否则眼镜端
`delivered` 计数不会出现在真机日志里。

## 14.12 第六轮装机验证（2026-11-06 13:29 → 15:31）：新字段生效，但双端对账未完成

**结论：不判通过。** 本轮不是链路故障，而是「手机端没有处于可建连的 CXR 状态」+「手机侧判据日志未留存」，导致 §14.11 新增的双端计数无法对账；但眼镜端新字段与锁修复的正面证据成立。

- 构建/装机：`:phone-app:assembleDebug` 未加 `-x`，眼镜 APK SHA `d6f194af…` → `a598027f…`（13:21），assets 逐字节一致；dex 内确认含 `downlink delivered` / `prevWindowRouted` / `lablink-route{`。双端 `install -r` Success（13:29:26 / 13:29:58）。⚠️ 两个 `adb install` 并行发出时各自触发 daemon 启动，手机端报空错误失败，串行重试即成功 ⇒ 双端装机不得并行。
- ✅ 眼镜端新计数生效：14:11:28–14:14:39 共 7 次 `topics announced (25 migratable, accepted=true, delivered=0→4, …)`，专用 SCN 每次自启都成功（`LabLink dedicated SCN listening` ×4，零 `LabLink dedicated SCN failed` / 零 shared-SPP fallback）、`no handler` / `decode failed` / `malformed` / `recycled bitmap` 全 0；14:12:50→14:34:37 会话 `tx=2127725 rx=2127611 latestDropped=0`，是真实业务流量而非空转。
- ✅ 我方锁竞争警告归零：13:29 后 `Long monitor contention` 3 条全部属于微信 / GMS，无一条 `LabLinkClient` / `snapshot()`。⚠️ 但本轮手机端无活跃 LabLink 会话，该「归零」证据强度弱于第五轮，需下轮带流量复验。
- 🚨 **手机端 15:23 后 LabLink 完全没建起来**：`:7701` 未监听、`topics announced` / `prevWindowRouted` / `lablink-route{` / `session up` 全 0，只有 20 条 `ll_discover not delivered, skip connect this round`（15:23:06→15:30:48，退避重试）。根因链：手机端是 **`ensureHeadlessSession()` 恢复**（`onConnectionChanged = {}`、`authLauncher = null`），`HudDataHub … link=disconnected` ⇒ `linkAlive = { cxrlConnected }` 恒 false ⇒ `sendLabDiscover()` 在第 502/503 行静默 `return false`；眼镜端 15:23 后只有 `subscribe(rokidlab_lab_discover) -> 0`、没有 `token provisioned`，与「引导帧根本没发」一致。**不是新代码回归**，是 headless 状态下没有真实 CXR 连接。
- 🚨 **可观测性缺口（待修，见 §7 判据 ⑬）**：`sendLabDiscover()` 的三个早退分支（`linkProvider()==null` / `!linkAlive()` / `labLinkClient==null`）**均无日志**，外部只能看到 `provisionSession()` 返回 false，无法区分「链路为空 / 未连接 / 客户端未就绪」。应给每个分支一条带原因的日志，并给 `ll_discover not delivered` 附上原因；否则每次 headless 启动都要靠翻代码定位。另：headless 会话下 `LabLinkClient` 会持续退避重试刷日志，可考虑在 `cxrlConnected=false` 时不启动客户端、等连接回调再 start。
- ⚠️ **眼镜端常驻服务被系统回收 3 次**：14:38:45 / 15:26:52 / 15:29:58 `Process com.rokidlab.rokidlink … has died: prcp FGS`（无 FATAL EXCEPTION），均由 `BtTunnelService` 自启恢复并重新 `LabLinkServer started (reason=service-onCreate)`；当前 pid 19367、`:7700` LISTEN、`bt-tunnel-lablink-server` / `lablink-accept` 线程在。这是常驻稳定性遗留项，与 LabLink 协议无关。
- ⚠️ 取证陷阱：手机端 main 缓冲 14:00–14:20 我方应用日志 **0 行**（同期系统日志 49063 行），我方应用日志最早仅到 15:14:31 ⇒ 14:11 那次真实会话的**手机侧改道计数已不可考**，无法与眼镜端 `delivered=4` 对账。眼镜端 14:11:26 `AUTH rejected: no session token provisioned`、14:14:39 `AUTH failed: AUTH token mismatch` 属引导竞态，AUTH 保护按设计生效。
- 下轮复测前置条件：**用户手动打开 App 完成一次真实 CXR 连接**（`HudDataHub link=connected`），再触发 `ll_discover sent` → `Tunnel :7701 → :7700 listening (dedicated-LabLink)` → 手机 `topics announced: … prevWindowRouted=N (lablink-route{routed=…})` 与眼镜 `delivered=N` 成对比较；并把手机端 logcat 缓冲按 tag 实时落盘，防止再次被系统日志冲掉。

## 14.13 第六轮补测（2026-11-06 15:31–15:47）：手动连接后判据通过，§14.12 结论翻正

**结论：链路正常，本轮通过。** §14.12 的「不判通过」是 headless 状态造成的，不是代码缺陷；用户手动打开 App 完成真实 CXR 连接后，新链路在 15:40 完整建起并稳定运行到 15:47。

- 自愈顺序：15:40:00 / 01 / 03 仍有 3 次 `ll_discover not delivered`（headless 窗口）→ 15:40:01.915 `HudDataHub … link=connected` → 15:40:02.135 / 04.408 `ll_discover sent` → 15:40:05.899 `Tunnel :7701 → :7700 listening (dedicated-LabLink)` → 15:40:05.959 `session up via BT-tunnel` → `topics request sent: true` → 15:40:06.053 手机 `topics announced: 25, routable=25 prevWindowRouted=0 (lablink-route{enabled=true up=true topics=25 alwaysCxr=12 routed=0 routedBytes=0 failed=0})`，眼镜端 15:40:06.052 `topics announced (25 migratable, accepted=true, delivered=1, …)` 一一对应。**上一轮「重建后白名单必须再次到达」的判据这次也在新进程上成立。**
- ✅ **下行真的改道**（三方交叉）：15:40:06 白名单就绪之后，手机端 CXR 侧 `rokidlab_hud_data` / `rokidlab_process_step` / `show_image` / `process_done` **0 条**，只剩 §14.2 永久项（`Ai`×16、`hello_req`×7、`ping`×6、`tts_stop`×4、`tts_pcm_ctrl`×4、`tts_play`×1 等）；同期眼镜端持续收到 `hud_data: keys=[music|ai_state|gps_speed|battery_phone]` 与 `process step: inject:skills/budget、think:0`，且**不再带 `cxr-service: recv Request` 前缀** ⇒ 这些帧由 LabLink 下行分发到原 MsgCallback。启动期 15:40:01–05 的 4 条 hud_data / 5 条 process_step 都落在白名单就绪之前，是设计内的自动回落 CXR。
- ✅ 上行走新链路：`ASR via LabLink: __LAB_ASR_READY__` + 两句用户语音（15:40:17 / 15:41:03）；当前两端 `:7700` / `:7701` ESTAB 稳定约 7 分钟无断链。
- ✅ 零错误：`fallback to shared SPP` 0、本会话 `session down` / `half-open` / `dead-after` 0、`route failed` / `caps decode failed` / `no handler`（我方）/ `malformed` / `recycled bitmap` / `AUTH failed` 全 0。手机端 `no handler` 13 条全部是系统 `MultiTaskingTransitionHandler: startAnimation no handler`（误命中）。
- ✅ **锁竞争修复在带流量场景下也成立**：`Long monitor contention` 2 条全部属于抖音（`droid.ugc.aweme`），我方 `LabLinkClient` / `snapshot()` 0 条 —— 比 §14.12 的「无会话归零」证据更硬。
- ✅ 半开自愈：15:32:58 曾有一次 WiFi 直连会话（192.168.1.124），15:34:30 `transport half-open (reader): SocketException: Software caused connection abort` → 立即 `session down`（tx=98257 rx=98253），无 30s 判死、无假活；15:40 改走 BT 专用 SCN 后稳定。
- 🚨 **计数器仍未能数字对账（新的可观测性欠账）**：手机端 `lablink-route{…}` 只在 `unbound` / `topics announced` 打快照，通告时刻 `routed=0` 之后再无输出（`route()` 成功路径不打日志）；眼镜端 `deliveredCount()` 只在通告与每 50 帧打一条，本轮下行不足 50 帧 ⇒ `downlink delivered` 0 条。所以 `routed` 与 `delivered` 的**增量对账仍靠 CXR 缺席 + 对端 handler 到达推断**，§14.11 加的计数没在真机日志里体现增长。建议：手机端按固定帧数/时间窗或 `session down` 时输出一次 snapshot，眼镜端把 50 帧阈值调低或按时间补打；与 §14.12 的 `sendLabDiscover()` 早退分支日志一并修。
- ⚠️ 启动期噪声（非链路问题，每轮复现）：`lateinit property cxrL has not been initialized`（`AiuiProject.ensureGlassesWebServer` 竞态）、`CXRLink: 断开服务连接失败 / Service not registered`（cleanup 重复 unbind）、`AsrBridgeCoordinator: start: ignored re-entrant call within 1500ms`、`AiConfigService: pushAiConfigToGlass error (retry in 1s): null`、A2DP profile 不支持回落。
- 仍未满足 §14.4 的 24h 双路径长稳 ⇒ **继续不建议退役旧数据面**。运行时回滚开关（`LabDownlinkRouter.enabled`）依旧缺失。

### 14.14 第七轮后修复：早退原因可见 + 双端计数可数字对账（2026-11-06 15:5x）

§14.12 与 §14.13 各留下一个可观测性欠账，本轮一起补齐（**只改代码/单测/文档，未装机**）。

**① `ll_discover` 静默早退（判据 ⑬）**

第六轮 headless 恢复时，`sendLabDiscover()` 在 `linkProvider()==null` / `!linkAlive()` /
`labLinkClient==null` 三处静默 `return false`，外部只看到每轮一条
`ll_discover not delivered`（15:23→15:30 共 20 条），分不清「没链路 / 没连上 / 客户端没起来」。

- 新增 `DiscoverReasons`（`NO_LINK` / `LINK_DOWN` / `NO_CLIENT` / `UNKNOWN` /
  `sendRejected(code)` / `sendThrew(msg)`），每个早退与发送失败分支写入
  `lastDiscoverFailure`；成功置 null。`sendRejected` 收 `Int?` —— SDK 返回 null
  本身也是一种失败，不能用 -1 冒充。
- `LabLinkClient` 新增 `provisionFailureReason` 回调，日志改由 `ProvisionFailureLogger`
  统一输出：**同原因只打一条**，重复次数累计进 `suppressed`，原因变化带
  `previous=…, suppressed N repeats`，恢复时打一条 `resuming connect`。
  headless 下不再无限刷同文日志，又不丢「失败持续多久、最后停在哪个原因」。
- ⚠️ 只加观测，不改建连策略：`link=connected` 后原有 3 次失败自动消失的
  自愈路径保持不动（§14.13 已验证）。

**② 计数只有「通告时刻的 0」，做不成数字对账**

| 端 | 新增出口 | 日志 |
|---|---|---|
| 手机 `LabDownlinkRouter` | `route()` 成功路径 `maybeLogProgress()`：每 20 帧或每 15s（且有新帧）打一条；`onSessionDown` 调 `logWindowEnd(reason)` 结算窗口 | `LabLink downlink progress +20 routed=40 windowRouted=40 lastTopic=… (lablink-route{…})`、`LabLink downlink window closed (transport EOF): windowRouted=… (…)` |
| 眼镜 `LabDownlinkDispatcher` / `LabLinkBootstrap` | 周期阈值 50 → **10**（`DELIVERED_LOG_STRIDE` 单一来源）；`WindowLedger` 以「能力通告」为窗口边界输出 `sinceLastAnnounce`；`onSessionDown` 补收尾日志 | `LabLink topics announced (25 migratable, accepted=true, delivered=N, sinceLastAnnounce=M, …)`、`LabLink downlink delivered=N sinceLastAnnounce=M (last topic=…)`、`LabLink downlink window closed (…)` |

`WindowLedger.sinceAnnounce()` 只查询、不推进边界 ⇒ 断链收尾不会让下一次通告丢掉这几帧；
手机端 `logWindowEnd` 同样不清 `windowRouted`，`prevWindowRouted` 仍结算完整上一窗口。
两端窗口边界一致，下一轮真机可以直接比较 `windowRouted` 与 `sinceLastAnnounce` 的增量。
进度日志的时钟与出口做成可注入（`progressClock` / `progressLog`），
「20 帧 / 15s」两个阈值才能纯 JVM 断言，而不是靠真机碰运气。

**先红后绿**：临时改回旧行为（去掉进度日志调用 / 去掉同原因节流 / 阈值退回 50），
手机端 6 条 + 眼镜端 1 条新增用例如期变红；恢复后三端全量
**57 / 49 / 1732 = 1838 条全绿**（新增 11 条），preBuild 六道门禁与双端
`compileDebugKotlin` 全过。

**下一轮装机后的新判据**：除 §14.6 既有判据外，还要看到
① `ll_discover not delivered (CXR link not connected …)` 带具体原因且同原因只出现一次；
② `LabLink downlink progress …` 与 `LabLink downlink delivered=…` 的增量对得上；
③ 断链时两端各一条 `window closed`。
⚠️ 本轮改过眼镜端源码 ⇒ 装机必须 `assembleDebug` **不加 `-x`**，否则 assets 里的
`RokidLink.apk` 还是 13:21 版，眼镜端新日志字段不会出现。

按约定：**未打包、未安装、未做设备实测、未提交**；HEAD 仍 `f559976`。
§14.4 的 24h 双路径长稳与运行时回滚开关仍缺，继续不建议退役旧数据面。

---

### 14.15 WiFi↔BT 回落 churn 定性结论（2026-12-15，对外/官方侧口径）

**结论：链路反复重建（churn）的根因在底层 RFCOMM 批量断连，App 层不可解 ——
`WifiRouteCircuitBreaker` 只是缓解（把每次重连的无谓等待从约 2.13s 压到约 0.13s），
不构成根治，不得记为「已修复」。**

- **现象**：真机对话期间可见 5 次会话重建（churn），间隔 37s~2min41s；每次重建都先
  `connect(WiFi)` 白等 2s 超时才回落蓝牙隧道（`glassesIp` 持久化在
  `LabApplication.glassesIp`，即使实际只走蓝牙，每次仍先试 WiFi）。
- **根因**：底层 RFCOMM 通道被系统/CXR 侧批量关闭（共享 SPP 通道互相争抢等，见
  §14.9 根因 B 与 §14.10 的 `RFCOMM connection closed, reason=Closed[19]` 记录）。
  LabLink 走专用 UUID 已能隔离（表现为 EOF + 2~4s 自愈），但「断连本身」由下层触发，
  App 进程内无法阻止。
- **App 层已做的缓解**：`WifiRouteCircuitBreaker` —— 连续 2 次 WiFi 建连失败 →
  熔断 300s（冷却期内跳过 WiFi 直接走蓝牙），冷却到期放一次探测，成功即清零。
  收益：每次重连不必白等 2s，恢复从 ~2.13s 降到 ~0.13s。
- **不应宣称**：不要把 churn 记为已根治；不要把熔断当作降低 churn 频率的手段
  （它只减少每次 churn 的恢复耗时）。
- **需官方/系统侧解决**：RFCOMM 共享 SPP 通道的争抢/批量断连（本 App 只使用专用
  UUID 的 LabLink 通道；既有 5556/7660/8849 等仍在同一底层上）。

---

## 15. 参考规范

- hashicorp/yamux `spec.md`（12B 帧头、四类帧、窗口流控、SYN 免等待语义）
- xtaci/smux README/spec（8B 帧头、v2 cmdUPD 逐流窗口、keepalive 默认 10s/30s、4MB 会话缓冲）
- RFC 9000 QUIC（连接迁移、双层流控；§7.3 引用其迁移成本结论）
- RFC 8831/8832 WebRTC DataChannel（消息级可靠性/有序性、16KB 分片建议、128/256/512/1024 优先级档位）
- RFC 8260 SCTP 流调度交错（WFQ 优先级调度语义）
- RFC 3758 PR-SCTP FORWARD-TSN（跳过过期帧）
- Winstein & Balakrishnan, *Mosh: An Interactive Remote Shell for Mobile Clients*, USENIX ATC 2012（SSP 状态同步、幂等 diff、单包漫游；其适用边界见 §3.2）

*本文件是实施基准；实现过程中的偏差必须回写本文件（协议即文档，文档即协议）。*
