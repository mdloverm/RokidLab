# IMU 流所有权改造方案（lease / 引用计数）

> 状态：方案稿，待评审。日期 2026-12-15。
> 目标：根治 probe 主动停流掐断交互手势（H1）与 keepAlive 失联空转（M2），
> 把「谁在用 IMU 流」从**隐式推测**（数据新鲜度 / 布尔标志）变成**显式登记**（带 TTL 的租约）。

## 1. 背景：为什么当前设计是治标

眼镜 IMU 流是一份**设备级单例资源**（眼镜端 `HeadImuService` 只有一条流），
但手机端有 8 个入口各自操控它，且彼此不知道对方的存在：

| # | 入口 | 类别 | 当前行为 | 归还流？ |
|---|---|---|---|---|
| 1 | `MotionRuleEngine.ensureGestureAlive:245` | 交互（手机通道审批手势） | stale>15s 发 start | 否 |
| 2 | `GlassToolConfirmChannel.ensureApprovalGestureAlive:242` | 交互（眼镜通道审批手势） | stale>15s 发 start | 否 |
| 3 | `AskUserChannel.sendGlassesChoice:194` | 交互（选择题手势） | stale>15s 发 start | 否 |
| 4 | `MotionToolProvider.execControlHeadMotion:317` | 交互（头动订阅） | 无条件发 start | 靠 `stop`→`syncImuStreamWithRules` |
| 5 | `MotionToolProvider.ensureStream:467` | 交互（头动查询重发） | stale>15s 发 start | 否 |
| 6 | `MotionToolProvider.syncImuStreamWithRules:354` | 常驻开关（抬头/摇头/规则） | 按 armed 发 start/stop | 是（switch off） |
| 7 | `CxrLHiRokidSession probe re-arm:1985` | probe 自愈 | stale>15s 发 start(keepAlive=true) | 否 |
| 8 | `CxrLHiRokidSession probe stop:1999` | probe 自愈 | stale<15s 且无常驻消费者 → **发 stop** | — |

问题就出在第 8 个：probe 用「数据新鲜」当「有常驻消费者」的代理指标，但
**交互手势（1~5）本身就会产生新鲜数据**，于是确认窗/选择题/工具查询期间，
probe 会误判成「流活着但没人要」而发 stop，掐断正在等待的手势。

`screenOffKeepAlive` 布尔标志是同一问题的另一个症状：它假设「常驻消费者 = 需要息屏保活」，
但共享流无法表达「多个 owner 中任意一个要保活」，只能传单一布尔，
导致 2/3/4/5 各自 `hasResidentConsumer()` 取值，一旦并发切换开关就快照漂移。

现成的可复用骨架：**`HeadMotionStream` 已经是 owner + deadline 的租约模型**
（`subs: HashMap<String, Sub>`、`LEASE_MS=60_000`、过期清理），
但它只管「给页面投帧」，不管眼镜端流的启停。本方案把它上升为**唯一的流所有权仲裁者**。

## 2. 设计目标与非目标

**目标**
- G1 流的 start/stop 只有一个决策点，任何 owner 都不能绕过去直接发控制帧。
- G2 交互手势在等待期间绝不被 probe 或其他 owner 掐断。
- G3 owner 崩溃/忘记归还 → TTL 到期自动归还，不泄漏。
- G4 手机失联（进程被杀/半开会话）→ 眼镜端独立能停流，不靠手机显式 stop。
- G5 保留全部既有外部行为：亮屏 20Hz / 息屏 5Hz、30s 宽限、HEAD_UP 常驻无死窗。

**非目标**
- 不改 IMU 数据协议（`rokidlab_imu` 上行帧格式不动）。
- 不把 lease 语义做成双端协议（避免双端同源负担与旧端兼容问题）——lease 是**手机端仲裁层**。
- 不重构 `HeadMotionStream` 的投帧逻辑（只复用它的租约模型，接口保持兼容）。

## 3. 核心设计：ImuStreamLease（手机端单例仲裁器）

### 3.1 租约模型

```kotlin
enum class LeaseKind { RESIDENT, INTERACTION }

data class ImuLease(
    val owner: String,        // 稳定 id，见 3.2
    val kind: LeaseKind,
    val deadline: Long,       // elapsedRealtime；RESIDENT = Long.MAX_VALUE
)
```

- `acquire(owner, kind, ttlMs)`: RESIDENT 无期限；INTERACTION 用 TTL（**分级取值，见下表**）。
  重复 acquire 同一 owner = 续租（刷新 deadline）。
- `release(owner)`: 显式归还。**正常路径在回执/超时/作答时立刻 release，流秒停；TTL 只是
  「代码崩了忘还」的保险丝，不参与正常交互时长控制。**
- 每次 `acquire`/`release`/TTL 到期清理后调用 `reconcile()`。

**INTERACTION TTL 分级表**（2026-12-15 产品事实修订：对话先出完、用户看完才跳选择题、
选择很短；一刀切 120s 对多数交互过长）：

| owner | TTL | 依据 |
|---|---|---|
| `interaction:confirm` | 40_000 | 确认窗 35s + 5s 余量，覆盖整个点头等待 |
| `interaction:choice` | 125_000 | 选择题窗口 ~120s；但用户答完即 release，实际秒停 |
| `interaction:query` | 10_000 | 同步短查询，拿首批数据即走 |
| `interaction:headmotion:<owner>` | 60_000 | 与 `HeadMotionStream.LEASE_MS` 保持一致，两套租约同一口径 |

注：TTL 只需 ≥ 对应交互的最大窗口，避免"用户还在答就被收回"；再大就是纯浪费电。

### 3.2 owner 命名（稳定、可枚举、可观测）

| owner | kind | 来源 |
|---|---|---|
| `resident:headup` | RESIDENT | 抬头显开关 |
| `resident:shake` | RESIDENT | 摇头息屏开关 |
| `resident:rules` | RESIDENT | 头动规则非空 |
| `interaction:confirm:<id>` | INTERACTION | 审批手势（P3 修订：手机/眼镜两通道**各带请求 id**，并发确认互不误停；原方案"共用一个 owner"会在两级泳道并发时让先归还者掐断另一路） |
| `interaction:choice:<id>` | INTERACTION | 选择题（同样带 id 隔离） |
| `interaction:headmotion:<owner>` | INTERACTION | 头动订阅（复用页面传来的 owner） |
| `interaction:query` | INTERACTION | 头动查询懒重启（同步单例，无需 id） |

常驻 owner 与 `MotionRuleEngine.hasResidentConsumer()` 的三个判据一一对应，
用 `syncImuStreamWithRules` 作为它们的 acquire/release 驱动点（见 4.1）。

### 3.3 reconcile：唯一决策点

```
active = 所有未过期 lease
wantRun  = active.isNotEmpty()
wantKeep = active.any { it.kind == RESIDENT }

当前下发态 (lastSentRun, lastSentKeep) 与 (wantRun, wantKeep) 比较：
  相同 → 什么都不做（幂等，消除 churn）
  不同 → deviceControl.sendImuControl(wantRun, screenOffKeepAlive = wantKeep)
         成功才更新 lastSent*
```

关键性质：
- **只有期望态变化才发帧** → 8 个入口的重复 start 全部被吸收，帧量骤降。
- keepAlive = 「是否**任意**常驻 owner 在租」，不再是各入口各自算的快照，并发切换开关不会漂移。
- `lastSent*` 只在发送成功时更新，失败保留旧态 → 下次 reconcile 会重试（自愈）。

### 3.4 TTL 到期检测

`HeadMotionStream` 已有 ticker 线程（20ms）；把 lease 过期清理挂到同一个 ticker，
或用一个独立的 `Handler(HandlerThread)` 每 5s 清理一次（省电，分级 TTL 最短 10s，5s 精度足够）。
清理发现 lease 减少 → `reconcile()` → 无 owner 时发 stop。

## 4. 各入口改造映射

### 4.1 常驻开关（入口 6）
`MotionToolProvider.syncImuStreamWithRules` 改为：
```
headUp? acquire("resident:headup") : release(...)   // 三个判据独立 acquire/release
shake?  acquire("resident:shake")
rules?  acquire("resident:rules")
```
不再直接调 `sendImuControl(armed, armed)`——由 reconcile 统一决定。
`HeadUpScreen` / `DeveloperModeScreen` 的开关处理链路不用改（仍调 syncImuStreamWithRules）。

### 4.2 交互手势（入口 1~3、5）
- `ensureGestureAlive` / `ensureApprovalGestureAlive` / `sendGlassesChoice`：
  发确认/选择题**之前**按分级表 `acquire("interaction:confirm", ..., 40_000)` /
  `acquire("interaction:choice", ..., 125_000)`，拿到回执/超时/中断时 `release(owner)`。
- 撤销点挂载到现有回调：`GlassToolConfirmChannel.onResult:252`（已有 pending.remove），
  `AskUserChannel` 的作答/超时清理处。
- `MotionToolProvider.ensureStream`：查询前 `acquire("interaction:query", ..., 30_000)`，
  查询结束 release。

### 4.3 头动订阅（入口 4）
`HeadMotionStream.start(owner)` 内部直接 `ImuStreamLease.acquire("interaction:headmotion:$owner", ...)`，
`stop(owner)` 同步 `release`。现有 `subs` 租约与 lease **二者合一**，
避免两套 TTL 打架（也是本次顺带清理的技术债）。

### 4.4 probe（入口 7、8）—— H1 根治
- **彻底删除 else 分支的主动 stop（入口 8）**。probe 不再有任何 stop 权力。
- re-arm 分支（入口 7）改为：
  ```
  if (ImuStreamLease.hasActive() && MotionBuffer 陈旧) reconcile(force=true)
  ```
  即：只在「确实有 owner 租着、但流断了」时补发 start；
  **无常驻消费者时 probe 一律不发 start、不发 stop**，只打一行 D 日志。
- 消费者显式归还后，流由 reconcile 在最后一次 release 时停掉——
  不再依赖「数据新鲜度」这个会误判的代理指标。

## 5. 眼镜端改造（最小，为了 M2 失联兜底）

眼镜端 `HeadImuService` 不需理解 lease，但要补一条**独立看门狗**：

- 在 `refreshAutoStop()` 里，`keepAlive=true` 不再无脑 `return`；
  改为摆一个 **keepAlive 看门狗**：若连续 `KEEPALIVE_WATCHDOG_MS`（**20s**，
  2026-12-15 修订）没收到任何手机下行（`IdleExitGuard.lastDownlinkAt` 现成信号）→ `stop()`。
- 取 20s 的理由（产品事实）：手机进程被杀后，IMU 流对眼镜已无意义——抬头唤醒本就是
  触发手机功能，手机没了抬头也无用；90s 纯属白耗电。20s = 漏 4 次 5s 心跳，
  既能滤掉偶发抖动，又在手机真死后快速止损。
- 亮屏/常驻期间手机下行 ping 每 5s 一条，看门狗不会误触发；
  偶发重连导致误停是可接受的——手机恢复后 probe/re-arm 会自动重新 acquire → 流重开，
  用户无感。手机进程被杀 / 半开会话时，ping 断 → 20s 后自停，堵住 M2 空转。
- 复用现成 `ScreenStateHub.phonePresent` / `IdleExitGuard` 判活，不新建信号源。
- 兼容：旧手机端发的 keepAlive=true 帧同样受看门狗约束（更保守，不破坏行为）。

`AiChannel.encodeImuControl` **不改协议格式**（仍是 3 字段），双端同源守护不动。

## 6. 状态机与关键时序

```
开关/交互 acquire ─┐
                   ├→ reconcile → (期望态变?) → sendImuControl(start|stop, keep)
TTL 到期 / release ─┘                              │
                                                    └→ 成功更新 lastSent*

眼镜端: handleControl → start/stop(幂等)
        keepAlive 看门狗 ──20s 无手机下行──→ stop（与手机显式 stop 殊途同归，幂等）
```

需要小心的时序：
- **审批窗与 probe 重叠**：改造后 probe 无 stop 权，confirm lease 未被 release 前流必在 → H1 消失。
- **开关在交互中被关**：INTERACTION lease 仍在 → wantRun=true，流继续到交互结束；
  这正是期望行为（手势要用），且 keepAlive 因无 RESIDENT 而 false → 息屏 30s 宽限仍可兜底。
- **手机被杀**：lease 随进程消失；眼镜端看门狗 20s 自停 → M2 消失。

## 7. 测试计划

单测（纯 JVM，clock 注入，仿 `WifiRouteCircuitBreakerTest`）：
1. 单 owner acquire→release：只发一次 start、一次 stop。
2. 多 owner 交错：任意一个 release 不停流，最后一个 release 才停。
3. keepAlive 取「任意 RESIDENT」：RESIDENT+INTERACTION 混租时 keepAlive=true。
4. TTL 到期自动归还并停流。
5. 重复 acquire 续租 + reconcile 幂等（期望态不变时零发送）。
6. probe 在 INTERACTION 租约期间不发 stop（H1 回归护栏）。

集成/真机：
- 确认弹窗 / 选择题期间手动触发一轮 probe，验证手势仍响应、日志无 `imu stop`。
- 全关开关息屏：验证流停、无 6.6fps 残留。
- 常驻开着息屏：验证 5Hz 持续、无死窗。
- 手机强杀：验证眼镜端 20s 内自停（且手机重连后流自动恢复）。

## 8. 落地步骤（分阶段，可逐步回滚）

1. ✅ **P1 新增仲裁器**：`ImuStreamLease.kt`（手机端 glasses 包）+ 9 单测；此时不接任何入口。
2. ✅ **P2 收敛常驻开关**：入口 6 改 acquire/release（挂 session）+ 2 单测；全量单测绿。
3. ✅ **P3 收敛交互入口**：入口 1~5 改 acquire/release（按 id 隔离并发确认）；6 单测，全量 3111 绿。
   - **P3 已提前完成 P6 的 HeadMotionStream 合一**：`start/stop/tick 过期清理` 三处同步 acquire/release，
     两套 60s TTL 同生共死。P6 不再重复此项。
   - 尚未真机验证（lease 与 probe 直发并存期，按约定不中途装机，等 P4 一起验）。
4. ✅ **P4 改 probe**：删主动 stop（H1 根因）、门禁改 `imuLease.hasActive()`、re-arm 用 `reconcile(force=true)`；
   删除死代码 `hasResidentConsumer`；+2 单测，全量 3113 绿、协议门禁绿。
   ✅ 2026-12-15 16:58 双端装机 v6.2（手机 pid 29842 / 眼镜 pid 30822，linkVersion=6.2，服务 subscribe 全 0）。待用户真机跑 H1 回归。
5. ✅ **P5 眼镜端看门狗**（2026-12-15）：`IdleExitGuard.phoneSilentMs()` 读接口（推送在线→0 / 从未存活→-1）+
   `HeadImuService` keepAlive 看门狗（5s 检查，20s 无手机存活信号 → stop 并清 keepAlive）；
   在 `start()` / `handleControl(true)` 武装、`stop()` 取消。待真机验证手机强杀 20s 内自停。
6. ✅ **P6 收尾**（2026-12-15）：`docs/power-saving-design.md` 已补 §十一；
   HeadMotionStream 合一已移至 P3；`checkProtocolSynced` 复跑（本轮仅 tts_play 加了可选 seq 字段，双端逐字同步）。

每阶段独立可回滚；P1~P4 不动协议、不动眼镜端，风险最低，P4 完成即 H1 根治。

## 9. 风险与权衡

- **TTL 选择（2026-12-15 分级修订）**：按交互类型取 10s / 40s / 60s / 125s，
  只要 ≥ 该交互的最大窗口就不会误伤。正常路径靠 release 秒停，TTL 只是忘还时的安全网；
  忘记 release 最多空转到 40s（确认）/125s（选择题），比一刀切 120s 更贴合实际。
- **看门狗 20s vs 省电（2026-12-15 修订）**：手机被杀后流对眼镜无意义，20s 止损；
  偶发误停由手机恢复后的 re-arm 自愈。比原 90s 少耗 70s 空转。
- **`HeadMotionStream` 双租约合一**放 P6，避免 P2~P4 期间同时动太多东西。
- **策略项**：`resident:rules` 与 `interaction:headmotion` 可能语义重叠（规则触发的头动 vs 页面订阅），
  设计上分开租约、reconcile 取并集，行为正确，仅计数口径需文档说明。

## 10. 验收标准

- H1：审批/选择题期间 probe 不掐流，手势 100% 响应。
- H2/M2：无常驻消费者息屏流停；手机强杀 20s 内眼镜自停。
- 帧量：8 入口并发触发下 `imu_ctrl` 发送次数 = 期望态变化次数（远小于当前）。
- 无回归：双端同源守护绿、既有单测全绿、抬头显无死窗、亮屏 20Hz/息屏 5Hz 不变。
