# 眼镜端 + 手机端省电方案设计（v1，2026-10-28）

> 目标：在不牺牲「对话可用性」的前提下，把息屏待机功耗从「AP 永不休眠」降到「可控的分级唤醒」。
>
> 本文所有结论都标注了**证据等级**：
> - 【实证】= 代码可读到 + 项目历史注释里有真机实测记录
> - 【推断】= 代码结构推出，逻辑必然，但未单独实测
> - 【待验】= 需要真机探针实验，**未验证前不得作为实现依据**

---

## 一、功耗账本：钱花在哪

### 1.1 眼镜端（RokidLink）

| # | 唤醒源 | 位置 | 息屏时 | 等级 |
|---|---|---|---|---|
| ① | `PARTIAL_WAKE_LOCK` 永久持有 | `KeepAliveManager.kt:225-240` | **持续** | 实证（注释记录了放弃超时的原因） |
| ② | FGS `connectedDevice` ×2 | `KeyButtonService` / `BtTunnelService` | 持续 | 实证 |
| ③ | 30s Handler 心跳 ×2 | `KeepAliveManager.kt:243` / `BtTunnelService.kt:150` | 持续 | 实证 |
| ④ | 60s 下行观测 | `CxrBridgeCoordinator.kt:635` | 持续（bridge 连着就武装） | 实证 |
| ⑤ | 5min Alarm 心跳 | `ResidentWatchdog.kt:96` | 持续 | 实证 |
| ⑥ | RFCOMM listen socket ×2 | `AsrPushServer.kt:199` / `BtTunnelServer.kt` | 阻塞 accept，不耗 CPU，**但依赖 host 醒** | 推断 |
| ⑦ | `HeadImuService` 20Hz | `HeadImuService.kt` | 息屏 2min 后停 | 实证 |
| ⑧ | `AssistantPageWatcher` 2s | `AssistantPageWatcher.kt:86` | 息屏停 | 实证 |
| ⑨ | HUD 动画 ticker | `HudOverlayController.kt:1090` | 息屏 cancel | 实证 |
| ⑩ | **HUD 头部 GRV 50Hz** | `HudOverlayController.kt:1191` | **不停（缺口）** | 实证 |

**①是唯一的大头。** ③④⑤合计 ≈ 7488 次/天，每次只做判空/setter，日累计 CPU < 1s，可忽略。

### 1.2 手机端（phone-app）

| # | 唤醒源 | 位置 | 息屏时 | 等级 |
|---|---|---|---|---|
| ① | `PARTIAL_WAKE_LOCK` 永久持有，**默认开启** | `LabKeepAliveService.kt:146-157` | **持续** | 实证（`LabApplication.kt:138` 默认 true） |
| ② | **`MotionRuleEngine` 120ms tick** | `MotionRuleEngine.kt:184` | **持续（72 万次/天）** | 实证 |
| ③ | ASR 兜底轮询 5s（退避上限仅 30s） | `AsrBridgeCoordinator.kt:89` | push 断开时持续 | 实证 |
| ④ | ASR push 重连 3s | `AsrPushClient.kt:68` | 断线时持续 | 实证 |
| ⑤ | 会话存活探针 60s | `CxrLHiRokidSession.kt:148` | 持续 | 实证 |
| ⑥ | ADB 心跳 8s | `AppConfig.kt:94` | 隧道活着时持续 | 实证 |
| ⑦ | 本地模型探针 10s | `LocalOllamaManager.kt:614` | 开了本地模型时 | 实证 |
| ⑧ | `MobileMotionTracker` 50Hz 加速度计 | `MobileMotionTracker.kt:54` | **无屏幕态门控** | 实证 |
| ⑨ | `HudDataHub` 60s tick + GPS/计步 | `HudDataHub.kt:150` | HUD 空闲 10min 后停 | 实证 |

**手机端的 ①+② 比眼镜端更值得先动**：手机是全天随身设备，而且 ② 是我这次新发现的——`MotionRuleEngine.start()` 在会话就绪时无条件启动（`CxrLHiRokidSession.kt:1361/1613`、`GlassToolConfirmChannel.kt:228`），而 IMU 流默认不开（`HeadImuService` 默认关），所以 tick 每 120ms 都走到 `MotionBuffer.newestAgeMs() > DATA_STALE_MS` 这一行返回。**这是一个 72 万次/天的纯空转。**

---

## 二、必须先验证的三个物理前提

**在这三个问题上得到答案之前，任何"释放 WakeLock"的改动都是赌博。**

### 前提 A：AP suspend 时，用户按眼镜功能键，能否拉起我们的进程？

这是「按需唤醒」的地基。如果用户按功能键（用户主动意图）就能唤醒，那么"不按就是不耗电"成立——这是最理想的省电模型，因为它把唤醒权交给用户。

现在的实现是**动态注册**的 receiver（`KeyRouteCoordinator.registerKeyReceiver()`，priority=100 + abortBroadcast）。动态 receiver 只在进程活着时有效。

**探针实验：**
```bash
# 1. 临时释放 WakeLock（改代码或加 debug 开关），确认设备真的进了 suspend
adb shell dumpsys power | grep -E "mWakefulness=|mHoldingWakeLockSuspendBlocker"

# 2. 锁屏，等 3 分钟，确认 suspend 计数在涨
adb shell dumpsys power | grep "Suspend Blockers"

# 3. 按一下眼镜功能键，看进程是否被拉起
adb shell ps -A | grep rokidlink
adb logcat -d -s KeyButtonService:* | tail -30
```

**判定：** 若进程被拉起且按键事件到达 → 前提 A 成立，方案走「用户按键唤醒」主线。
若进程未拉起 → 必须保留「最低限度常醒」，只能做 §3 的确定性优化。

> 备注：manifest 里 `BootReceiver` 是静态的，说明静态 receiver 能收系统广播。但按键是 ROM 自定义事件（`KeyEvent` 分发），能否触发静态 receiver 拉起进程，取决于 ROM 是否用普通广播下发。**这一点必须实测，不能推断。**

### 前提 B：AP suspend 时，CXR（BLE）下行消息能否唤醒 host？

**这一条决定"手机主动叫醒眼镜"是否可能。**

从反编译记录看，`CXRService.apk` 是纯传输层（BLE / BT socket / MFI）。BLE 的链路层连接由控制器维持，host 可以 sleep。标准 Android 的 GATT notification 到达时，若 host 在 suspend，控制器会发 wake-up 中断唤醒 AP 处理。

**但 Rokid 的 ROM 是否配置了这个唤醒路径，未知。**

**探针实验：**
```bash
# 眼镜端：确认 BLE 在 suspend 时的行为
adb shell dumpsys bluetooth_manager | grep -A3 -i "ble\|gatt"
adb shell cat /sys/kernel/debug/bluetooth/hci0/* 2>/dev/null | head -20

# 关键实验：眼镜端释放 WakeLock 进 suspend 后，
# 手机端发一条 CXR 消息（如 hello_req），看眼镜端日志是否立刻有反应、多久
adb -s <phone> shell am broadcast ...   # 触发一次 CXR 下行
adb -s <glasses> logcat -d -s CxrBridgeCoordinator:* | tail -20
# 测量：从发送到眼镜端 onMessage 回调的延迟
```

**判定：** 延迟 < 2s 且无需用户操作 → 前提 B 成立，可以放心让 AP suspend。
延迟 > 30s 或完全收不到 → 前提 B 不成立，必须换唤醒通道（见 §4 备选）。

### 前提 C：纯蓝牙场景下，ADB 隧道能否穿透 suspend？

`ensureGlassesLinkRunning`（`ToolRegistry.kt:1321`）是「眼镜端被 force-stop 后的唯一复活路径」，它依赖 `adbClient` = ADB 隧道。

- **WiFi 场景**：WiFi 芯片天然支持 wake-on-wlan，TCP SYN 大概率能唤醒 host → 【推断】可行
- **纯蓝牙场景**：RFCOMM 是 host 协议栈上的 socket，host suspend 意味着 socket 阻塞、数据不投递 → 【推断】**不可行**

项目历史注释已经印证过这一点：`KeepAliveManager.kt:222` 记录的「16:02 眼镜 suspend 后全断」，就是纯蓝牙场景。

**结论：这是当前永久 WakeLock 的真正原因，不是疏忽。** 方案必须承认它，不能假装能绕过。

---

## 三、四档「响应预算」设计

核心思想：把「随时可达」从一个**二进制事实**（永远是/永远不是）变成一个**用户可选的预算**。

### 档位定义

| 档 | 名称 | 息屏后行为 | WakeLock | RFCOMM | 唤醒通道 | 适用场景 |
|---|---|---|---|---|---|---|
| **S0** | 常醒（现状） | 全通道保持 | 永久 | 保持 | — | 调试 / 演示 |
| **S1** | 智能降载（默认） | 息屏 5min 后释放 | 息屏 5min 释放 | **主动断开** | 按键 + CXR(BLE) | 日常佩戴、用户会主动按键 |
| **S2** | 深度省电 | 息屏 30s 后释放 | 息屏 30s 释放 | 断开 | 按键 / WiFi | 长时间不用 |
| **S3** | 仅前台 | 息屏立即释放+进程可被回收 | 立即 | 断开 | 用户打开 App | 出差/不戴 |

**关键设计：S1/S2 下主动断开 RFCOMM。** 不断开的话，WakeLock 释放毫无意义——socket 会立刻卡死，重连反而更耗。断开是「承认现实」：省电档下放弃 ADB 隧道，需要时重建（用户打开手机 App 或按键触发）。

### 状态机（眼镜端）

```
        亮屏 / 手机连上 / 按键
              ↓
        ┌─────────────┐
        │  ACTIVE     │  WakeLock 持有，RFCOMM 保持，全订阅
        └─────┬───────┘
              │ 息屏 且 无活动 ≥ GRACE_MS
              ↓
        ┌─────────────┐
        │  DROWSY     │  释放 WakeLock，断 RFCOMM，保留 CXR 订阅
        └─────┬───────┘  （此态允许 AP suspend）
   手机断连      │      CXR/按键唤醒
   ≥ IDLE_MS     ↓            │
        ┌─────────────┐         │
        │  DORMANT    │  Alarm 兜底（15min 一次），
        └─────┬───────┘  检查是否该彻底退场
              │ 手机不在 ≥ 30min
              ↓
        ┌─────────────┐
        │  OFFLINE    │  stopSelf()，只留 BootReceiver + Alarm
        └─────────────┘
```

**为什么 DORMANT 不直接 stopSelf：** 进程被回收后，静态 `BootReceiver` 的 `MY_PACKAGE_REPLACED` 收不到（注释已记录 stopped=true 的坑），只能靠 Alarm + ADB 外部拉起。而 OFFLINE 态连 ADB 都没有（RFCOMM 已断）→ **不可逆**。

所以 OFFLINE 必须有一个「手机在场」的硬前提，且退场前**必须**先确保能把 WakeLock 还回来。这条链很脆，建议 v1 不实现 OFFLINE，先做 S1/S2。

### 手机端分档

| 档 | `LabKeepAliveService` | `MotionRuleEngine` | ASR 轮询 |
|---|---|---|---|
| 标准 | 持锁 | 120ms，但 IMU 无数据时降到 2s | 5s→30s |
| 省电 | **息屏 5min 释放** | IMU 无数据时**停表**，靠 `MotionBuffer` 写入事件驱动 | 断线 60s，且只在屏幕亮时轮询 |
| 极致 | 息屏即释放 | 同上 | 息屏不轮询，仅 push |

---

## 四、立即能做的确定性改动（不依赖任何验证）

按「收益/风险」排序，全部是**行为不变**的优化。

### P0-1 修 HUD 头部 IMU 缺屏幕门控

`HudOverlayController.kt:1339-1346`：`startTicker` 判了 `isScreenOn`，`startHeadTracker` 没判。

改法：在 `init` 的 `ScreenStateHub.addListener` 里给 head tracker 加同样的暂停/恢复逻辑，或在 `show()` 里按屏幕态决定是否挂。

收益：消除一条息屏后 50Hz 的数据流 + 每帧两次 `String.format` + 无效 `invalidate()`。
风险：零（纯补门控）。

### P0-2 `MotionRuleEngine` 空转治理

`MotionRuleEngine.kt:184` 的 120ms 固定 tick，在 IMU 无数据（`newestAgeMs() > DATA_STALE_MS`）时完全白跑。

改法（两选一，推荐 a）：
- **a. 事件驱动**：`MotionBuffer` 写入时 `signal()` 唤醒判定，无数据时 tick 线程 `wait()` 不占 CPU
- **b. 自适应间隔**：连续 N 次 stale 后把间隔从 120ms 拉到 2000ms，有新数据立即回 120ms

收益：手机端 72 万次/天 → 接近 0（IMU 流没开时）。
风险：低（a 需要改 `MotionBuffer` 加信号量；b 是纯参数调整，改动更小）。

**建议先做 b**（5 行代码，先止血），再做 a。

### P0-3 手机端保活锁加「息屏释放」开关

`LabKeepAliveService` 现在是「开启即永久持锁」，没有任何降档空间。

改法：`acquireWakeLock(timeout = 5min)` + 监听 `ACTION_SCREEN_OFF` 后不再续期；`ACTION_SCREEN_ON` 重新获取。同时**设置页明确写「保活 = 持续耗电」**（项目自己的审计文档 `docs/compatibility-assessment-2026-09-26.md:70` 已经提过这条建议）。

收益：手机待机功耗可能降数倍（idle-active → suspend 的量级差通常是 3–10 倍）。
风险：**中**——后台能力（ASR 推送、蓝牙 HID、定时任务）在息屏期间会迟钝。必须做成用户可见的开关，不能默认改。

### P1-1 ASR 轮询退避拉深

`AsrBridgeCoordinator.kt:89`：断开时 5s 起，退避上限 30s。

改法：上限拉到 5min；且**只在 push 通道确实断开时轮询**，屏幕灭 + 手机不在蓝牙范围内时直接停（此时轮询毫无意义）。

收益：眼镜不在身边时，省掉 17280 次/天的无效唤醒。
风险：低（push 恢复时有 `catchUpRequested` 立即补读，注释已论证不漏字）。

### P1-2 `MobileMotionTracker` 加屏幕门控

`MobileMotionTracker.kt:54` 用 `SENSOR_DELAY_GAME`，无屏幕态判断。

改法：息屏时 `unregisterListener`，亮屏恢复；或降档到 `SENSOR_DELAY_NORMAL`（判断「在移动」不需要 50Hz）。

收益：注释自估 0.5mA 级，实际 50Hz 档应更高。
风险：低（`isMoving` 的判定窗口是 65s，降频不影响语义）。

### P2 眼镜端定时器合并

`KeepAliveManager` 30s + `BtTunnelService` 30s + `CxrBridgeCoordinator` 60s + `ResidentWatchdog` 5min，共 4 条链。

改法：合并成单条 30s 心跳（各自注册 callback），减少 Handler 队列项与唤醒抖动。

收益：**很小**（现在总共 < 1s/天 CPU）。**建议不做**——4 条链各有独立的故障域，合并会牺牲可观测性。列在这里是为了说明「不要在这里花时间」。

---

## 五、架构级：真正能省一个数量级的方案

### 方案 M1：把「随时可达」降级为「按键触发」（推荐主线）

前提：**验证前提 A 成立**。

思路：用户不按功能键 = 不需要 Lab 在后台待命。这是最诚实的省电模型——把唤醒权交还用户。

- 息屏后进 DROWSY：释放 WakeLock、断 RFCOMM、保留 CXR 订阅
- 用户按功能键 → 系统拉起进程（若前提 A 成立）→ 重连 → 全功能
- 代价：**首按延迟**（进程冷启动 + 重连，估 1–3s）

体验上这不算倒退：现在用户按键本来就是「启动某个 App」的动作，多 1–2s 可接受；而语音路径（官方 ASR）不依赖我们常醒。

### 方案 M2：换下行通道为 BLE GATT（收益最大，风险最高）

前提：**验证前提 B 成立 + ROM 允许第三方 GATT 服务**。

RFCOMM 是 host 协议栈上的 socket，必须在 host 醒着时维持——这是当前一切问题的总根源。BLE GATT 的连接由控制器维持，host 可以 sleep，通知到达时硬件发 wake-up 中断。

若可行，收益是**质变**：眼镜端可以真正 suspend，待机从「idle-active」降到「suspend」，通常是 3–10 倍差距。

风险：
- ROM 是否允许第三方 App 注册 GATT 服务（需要 `BLUETOOTH_CONNECT` 已有，但 GATT server 权限/后台限制未知）
- 手机端要同时维护 CXR + 自有 GATT 两条 BLE 连接，后者可能与 CXR 的链路冲突
- 工作量：眼镜端 GATT server + 手机端 GATT client + 协议重写 + 全部下行 topic 迁移

**建议：先做前提 B 的探针实验。如果 CXR 本身就能唤醒，M2 完全不必做——直接用 CXR 当唤醒通道即可（那是 M1 的加强版）。**

### 方案 M3：利用官方 ASR 作为唤醒源（零成本，值得一试）

眼镜端官方语音助手是 ROM 常驻服务。当用户说话激活官方 ASR 时，官方服务一定是醒的——**那一刻它会向手机推 ASR 文字，也就意味着我们的进程会被拉起或至少 CXR 通道活跃**。

若这条成立，则「用户说话 → 官方 ASR → 我们被唤醒 → 接管」是零额外功耗的唤醒路径，且覆盖了最主要的交互入口。

需要验证：官方 ASR 触发时，RokidLink 的 `AiTakeoverCoordinator` 是否能在不常醒的前提下收到（现在靠 CXR 订阅，若前提 B 成立则自动满足）。

---

## 五·五、实测结果（2026-10-28 13:23–13:58，真机 RG_glasses + 24129PN74C）

### A. 锁是否真的阻断休眠 —— ⚠️ 【原结论已推翻，见 A2】

初次结论（**错误，已废弃**）：13:38:58→13:41:28 共 150s，suspend 675 零增长 ⇒ 判定锁剥夺休眠。

### A2. 归因修正（2026-10-28 14:11–14:25，force-stop 实验后）

**发现混淆变量：USB 供电。**

`dmesg` 中 `PM: suspend` 记录最后一条在 `uptime=10835s`（约 3.4 小时前 / 10:53），
而**应用 12:41 才首次启动**。也就是说：

> 10:53 – 12:41 这 1 小时 48 分里，**我们的 App 根本没跑，设备同样零 suspend。**

因此"150s 零增长"**不能归因于我们的 WakeLock**。

`dmesg` USB 事件：
```
[18747] USB_STATE=CONNECTED → mp2724-charger: in charging
[20076] USB_STATE=DISCONNECTED
[20078] USB_STATE=CONNECTED
```
设备长期 USB 供电（`mIsPowered=true mPlugType=2 mBatteryLevel=100`）。
**最可能：USB 连接阻止 s2idle**（USB PHY / gadget 需保持），与 App 无关。

> ✅ **诚实的当前状态**：无法在本机 USB 供电条件下用 suspend 计数区分"有锁/无锁"。
> 要得到可信结论，**必须拔掉 USB 后用 batterystats 或 suspend 计数重测**。这是 §7 的前置条件。

### A3. 官方息屏行为 —— 【实证，本次 force-stop 实验的直接产出】

force-stop 应用后（官方裸奔状态）：

```
Wake Locks: size=0
Suspend Blockers: size=4
  PowerManagerService.WakeLocks: ref count=0
  PowerManagerService.Display:    ref count=0
  PowerManagerService.Broadcasts: ref count=0
  PowerManagerService.WirelessChargerDetector: ref count=0
```

**官方设计：息屏时一把锁都不持，4 个 blocker 全部 0 引用 —— 把 suspend 决定权完全交给系统。**

历史 suspend 形态（dmesg，`s2idle` 浅睡）：
```
[10824.70] PM: suspend entry (s2idle)
[10825.09] PM: suspend exit        ← 只睡 0.4s 就退
[10828.14] PM: suspend entry       ← 3s 后又进
```
`suspend_stats`：`success=675`，`fail=47`（其中 `failed_freeze=26`，
`last_failed_dev=alarmtimer.1.auto`，`last_failed_errno=-16 EBUSY`）。
⇒ 官方用的是**高频浅睡**（每 3–4 秒一次、每次 0.2–0.4s），不是长时深睡。

**这印证了方案的判断方向**：官方姿态是"不持锁、允许随时 suspend、靠高频浅睡快速响应"；
我们的永久 WakeLock 与之**直接冲突**。但"冲突的实际功耗代价"仍待拔 USB 后量化。

### A4. 🆕 副产品：force-stop + 息屏 ⇒ 复活链彻底失效（实证"不可逆"）

force-stop 后观察 10 分钟，手机端持续尝试恢复：

```
14:21:00  AdbShellClient.doHandshake  异常
14:21:31  同上（+31s）
14:22:03  同上（+32s）
14:22:35  同上（+32s）
14:23:07  同上（+32s）
```

**全部失败，App 始终未起来**（`pidof` 空 10 分钟）。

原因链：force-stop 杀掉 `BtTunnelService` ⇒ RFCOMM 隧道服务端消失 ⇒ 手机端 ADB 握不上 ⇒
`ensureGlassesLinkRunning` 无法执行 ⇒ 死锁。

> ⚠️ 这实证了 §3 里 OFFLINE 档的"不可逆"判断，**并且暴露一个新问题**：
> 手机端在失败后**每 31–32 秒无条件重试一次握手，永不退避**。
> 这是一个持续的无效唤醒源（原以为 `ADB_VERIFY_BACKOFF_MS` 会节流，实测未生效或只覆盖部分路径）。
> ⇒ 应列入 §4 优化清单：**握手失败必须指数退避，且眼镜不在场时应退到分钟级。**

### A5. 唯一不受 USB 变量影响的对比：整机 CPU

| 状态 | 整机 CPU（息屏，60s 采样） |
|---|---|
| 我们的 App 运行中（持锁） | **4.84%** |
| App force-stop（官方裸奔） | **3.51%** |
| 差值 | **1.33 个百分点** |

与 App 自身 CPU 1.15% 基本吻合（差额为少量内核开销）。
⇒ **这是本次唯一干净可用的量化结论**：息屏下我们的 App 稳定吃掉约 1.3% 整机 CPU。
但它**不含**"阻止 suspend"的代价 —— 那部分仍需拔 USB 才能测。

---

### B. ~~释放锁之后会发生什么~~ → 已被 A4 覆盖（并升级为"复活链失效"实证）

原记录（保留备查）：13:42:09.208 `REL` → 13:42:44.022 `ACQ`，35 秒后锁自动回来。
后续实验（14:11 force-stop）显示：当 force-stop 同时杀掉 BtTunnelService 时，
复活链**完全失效**（10 分钟拉不起来）。两者差异在于 ADB 隧道是否还有服务端。
⇒ 结论不变：**降档必须双端协商**；但"35 秒必被拉回"只在隧道尚通时成立。

---

### C. CPU 实测 —— 【实证，口径已修正】

| 指标 | 实测值 | 方法 |
|---|---|---|
| 眼镜端系统 CPU（息屏+持锁） | **4.84%** | `/proc/stat` 60s 增量 |
| 眼镜端本应用 CPU | **1.15%** | `/proc/<pid>/stat` 60s 增量 |
| 手机端本应用 CPU | **0.91%** | 同上 |
| 手机端 `motion-rule-eng` 单线程 | **0.333%**（200ms/60s） | `/proc/<pid>/task/<tid>/stat` |

手机端 `motion-rule-eng` 那 0.333% 是在 **IMU 无数据**下纯空转烧掉的，验证了 §1.2 ② 的判断。
折算：24h 累计约 4.8 分钟 CPU + **72 万次唤醒**（每次唤醒本身的固定开销未计入 CPU 时间）。

### D. 🚨 新发现：IMU 省电优化被自己的探针完全抵消 —— 【实证，最高优先级】

眼镜端日志（息屏期间）：

```
13:48:15  screen state -> OFF
13:50:15  imu auto-stop: screen off > 120000ms, releasing sensors
13:51:27  imu stream started (20Hz, batch=500ms)      ← 手机端又开
13:53:27  imu auto-stop
13:54:39  imu stream started
13:56:39  imu auto-stop
```

手机端对应日志（**决定性**）：

```
13:57:51.095  DeviceControlService: sendImuControl(start=true) -> 0
13:57:51.096  CxrLHiRokidSession: probe: imu stale 71944ms, re-armed -> 0
```

**根因**：`CxrLHiRokidSession.kt:1616-1624`，每 60 秒的会话探针里——
IMU 缓冲 stale > 15s 就补发 `imu_start`。而眼镜端息屏 120s 后停流 ⇒ 缓冲必然 stale ⇒ 探针必然重开。

**循环**：跑 120s → 停 → 探针在 60s 内重开 → 再跑 120s …
**占空比 = 120s / 192s ≈ 62.5%**：息屏期间 IMU 三分之二的时间在 20Hz 采样三传感器。

> 这是本次测试最有价值的发现：**眼镜端那套「息屏 2 分钟停流」的省电优化，实际上几乎没生效。**
> 而且它不会被"再调宽限时长"治好——把 120s 改成 300s，探针照样会在 stale 时重开，只是循环变长。

**修法（推荐，改动最小且免疫手机端任何重发）**：
把屏幕态门控下沉到**物理层**。`HeadImuService.start()` 在 `ScreenStateHub.isScreenOn == false` 时
只置 `userEnabled = true`（记下"手机想要流"），**不注册传感器**；亮屏时由现有 `ScreenStateHub` 监听
按 `userEnabled` 恢复。这样手机端重发多少次 `imu_start` 都只更新一个布尔值。

⚠️ 唯一需要产品确认的：**灭屏时"点头确认"（审批手势）还要不要工作**。若要，就不能全禁，
应改为"灭屏时降档为单加速度计低频采样"而不是完全停。这条必须先问清楚再动手。

### E. 环境事实 —— 【实证，修正前述假设】

- 眼镜 `wlan0` 状态 **DOWN**（WiFi 关闭）⇒ 当前是**纯蓝牙**模式，前提 C 的担忧是当下的现实而非假设。
- 眼镜 `mIsPowered=true`（USB 供电中），`current_now` 恒 0 ⇒ **插电时无法测电流**（见 §F 已改为拔线测）。
- 按键事件确认为 **ROM 广播**：`com.android.action.ACTION_SPRITE_BUTTON_DOWN / _UP / _CLICK /
  _LONG_PRESS / _DOUBLE_CLICK` + 手势系列（`KeyRouteCoordinator.kt:301-317`，priority=9999）。
  ⇒ 前提 A 从"未知"升级为"**有希望通过静态 receiver 实现**"——但静态 receiver 能否收到 ROM 自定义隐式广播
  （Android 8+ 隐含广播限制）仍需构建验证，见 §6 第 3 步。

---

### F. 🔋 拔 USB 后的电流实测（2026-10-28 14:31–15:16）—— 【实证，本方案唯一的功耗绝对值】

#### F0. 测量方法（以及为什么要这么麻烦）

眼镜的 `current_now` 在 USB 供电时恒为 0，**必须拔线才能读到放电电流**。但拔线后 USB adb 断开，
且眼镜 `wlan0` 原本是 DOWN。开 WiFi 会引入约 30mA 的干扰项——**实测发现它把 Lab 的增量完全盖住**
（首轮带 WiFi 的两组各约 -33mA / -34.6mA，差 < 2mA，落在噪声内）。

更关键：**开 WiFi 会让设备彻底不 suspend**，恰好毁掉要测的东西。

⇒ 最终方法：**设备端本地记录 + 测量期间关 WiFi**。
`/data/local/tmp/pwr.sh` 关 WiFi → 每 10s 采样 `current_now` → 结束后自动重开 WiFi（带 3 次重试）。
读数为负数（放电），下文均取绝对值。

#### F1. 结果

| 组 | 状态 | 点数 | 平均电流 | 标准差 |
|---|---|---|---|---|
| **B** | Lab 全停（眼镜 force-stop + 手机 `pm disable-user`）、WiFi 关 | 18 | **28.9 mA** | 7.9 |
| **A** | Lab 运行（两端正常、WiFi 关、IMU 在跑） | 18 | **36.9 mA** | 9.1 |
| | **差值** | | **+8.0 mA（+27.6%）** | SE≈2.8 ⇒ ~2.8σ |

各组 3 分钟、10s 一点。A 组期间 IMU 确认在跑
（日志：`15:06:39 start` → `15:09:55 auto-stop` → `15:10:10` 被手机探针**重新拉起**）。

#### F2. 怎么解读这 8mA

✅ **可信的部分**：
- Lab 在"两端都在跑、息屏"状态下，**额外消耗约 8mA，相对基线 +28%**。这是本次唯一可直接用于估算的绝对值。
- 量级与 CPU 实测（差 1.33pp）并不矛盾——1.33% 的 CPU 占用在低功耗 SoC 上确实对应几 mA。

⚠️ **必须说清的三个限定**：

1. **噪声不小**：sd≈8–9mA，n=18，差值约 2.8σ。真实值大概率在 **5–10mA** 区间，不能当成精密值。
2. **两组都没 suspend**（`suspend=675` 恒定，A/B 都一样）。
   ⇒ **这 8mA 是"醒着 vs 醒着"的差，完全不包含"阻止 suspend"的代价。**
3. **B 组不是纯粹孤岛**：手机 App 被禁用，但眼镜与手机的**蓝牙链路仍在**（BLE/CXR 由系统服务维持）。
   所以"仍然不 suspend"很可能是**蓝牙连接本身**造成的，而非任何 Lab 代码。

#### F3. 🔍 由此产生的一个重要反直觉推论

既然**关掉 Lab、关掉 WiFi 之后设备依然不 suspend**（suspend 675 恒不变），那么：

> **在当前这套硬件/ROM 上，"我们持锁导致无法 suspend"这个指控很可能是不成立的**
> —— 设备在无 Lab 状态下同样不休眠。

这反过来是**好消息**：说明永久 WakeLock 的实际增量代价可能接近零，
真正付钱的只是 §F1 那 8mA 的活跃工作开销。

⇒ **§5.5-A/A2 的"锁剥夺休眠"结论，应降级为"未证实"。**
要证实它，需要一次更干净的实验：**把眼镜移到蓝牙范围外（或关掉手机蓝牙）**，再对比有无 Lab 的 suspend 计数。
这条已列入 §7 待办。

---

## 六、实施顺序（建议）

| 阶段 | 内容 | 前置 | 预期收益 |
|---|---|---|---|
| **第 1 步** | **P0-0：IMU 重开循环治理**（见 §5.5-D） | 产品确认「灭屏是否要保留点头确认」 | 息屏 IMU 占空比 62.5% → 0（或降档到单轴低频） |
| **第 2 步** | P0-1 / P0-2b / P1-1 | 无 | 确定性小幅收益，先把「白耗」止住 |
| **第 3 步** | 静态 receiver 收按键广播的可行性验证 | 需一次构建 | 决定前提 A，进而决定走 M1 还是保守方案 |
| **第 4 步** | 双端降档协商（眼镜降档前先通知手机端停探针） | 第 3 步 | 量级收益 |
| **第 5 步** | P0-3 / P1-2 做成用户开关 | 第 4 步 | 手机端收益 |

**不要跳过第 2 步。** 这套系统有 9 处互相影响的唤醒源，改一处不测，无法判断是否真的变好了。

> ⚠️ 从实测（§5.5-B）得到的硬约束：**降档必须是双端协商，不能是眼镜单方面释放锁**。
> 手机端 `probeGlassesResidentServiceOnce` 每 60s 一次，35 秒内就能把眼镜打回常醒态。

---

## 七、测量基线（怎么做才可信）

### 7.1 电流法（最直接）

```bash
# 眼镜端（需 root 或系统权限；无权限则跳过本节用 7.2）
adb shell cat /sys/class/power_supply/battery/current_now   # µA，负=放电

# 标准化测法：同一亮度、同一 WiFi 状态、息屏静置 30min
# 三组：A=现状  B=释放 WakeLock  C=释放+断 RFCOMM
```

### 7.2 batterystats 归因法（无需 root）

```bash
adb shell dumpsys batterystats --reset
# 息屏静置 30min（期间不碰设备）
adb shell dumpsys batterystats | sed -n '/Estimated power use/,/^$/p'
adb shell dumpsys batterystats | grep -E "rokidlink|rokidlab"
```

看 `sensors` / `cpu` / `bluetooth` 三项，与项目历史记录里的 `sensors=5.55mAh` 对比（那次是 IMU 单项归因，可作为校准点）。

### 7.3 WakeLock 审计法（最快，无需静置）

```bash
adb shell dumpsys power | grep -A2 "Wake Locks"
# 应看到：KeyButtonService::WakeLock / RokidLab:keepalive
# 释放后这一节应为空
```

### 7.4 验收标准（建议写进 PR 检查项）

| 指标 | 现状 | 目标（S1 档） |
|---|---|---|
| 眼镜端 WakeLock 持有率（息屏期间） | 100% | < 10% |
| 手机端 WakeLock 持有率（息屏期间） | 100% | < 20% |
| `MotionRuleEngine` tick 次数/天 | 720,000 | < 5,000 |
| 息屏 8h 掉电 | 实测取值 | 下降 ≥ 40% |

---

## 八、风险与回退

| 风险 | 影响 | 回退 |
|---|---|---|
| 前提 A 不成立（按键拉不起进程） | S1/S2 档不可用 | 保留 S0，只做 §4 确定性优化 |
| 前提 B 不成立（CXR 唤不醒） | 手机无法叫醒眼镜 | 降级为「只有按键能唤醒」，或在 WiFi 场景才降档 |
| RFCOMM 断开后重连失败 | 提取/ADB 工具不可用 | 保留 `ResidentWatchdog` + 手机端 `ensureGlassesLinkRunning` 双兜底；重连失败要有可见告警 |
| 手机端释放锁后后台能力迟钝 | ASR 推送延迟、定时任务漂移 | 做成开关，默认保守（见 P0-3） |
| 分档逻辑本身引入状态机 bug | 功能静默失效 | 档位切换必须有日志 + 单测（参考 `SessionReplayTest` 的判据思路） |

**铁律（沿用项目既有约定）：** 档位切换的所有路径都必须有可观测日志。这套系统已经有太多「静默失效」的历史（路由 stale、receiver 丢失、门禁不通），省电逻辑一旦静默，排查成本极高。

---

## 九、落地记录（2026-10-28 已实现）

本节记录**已经写进代码**的部分，与上面的规划区分开。

### 9.1 抬头唤醒（抬头显）—— 新增功能

| 层 | 文件 | 职责 |
|---|---|---|
| 眼镜端 | `RokidLink/.../HeadUpController.kt`（新） | 息屏 10Hz 姿态检测 → 亮屏 / 开助手 / 开应用；零点校准 |
| 眼镜端 | `KeyButtonService.kt` | 新增 `HEADUP_TOPIC` / `KEY_HEADUP_*`、装配与 `isHeadUpReady/applyHeadUpConfig/calibrateHeadUp` 守卫入口 |
| 眼镜端 | `ConfigHandlers.handleHeadUpConfig` | 配置落 prefs + 重放 + 可选校准 |
| 眼镜端 | `CxrBridgeCoordinator` | 订阅 `rokidlab_headup_cfg` |
| 协议 | `AiChannel.kt`（双端同源） | `TOPIC_HEADUP_CFG` / `encodeHeadUpConfig` / `decodeHeadUpConfig` / `HeadUpPayload` |
| 手机端 | `DeviceControlService.sendHeadUpConfig` | 轻量直发（不走全链路重建），本地先过同源护栏 |
| 手机端 | `glasses/HeadUpConfig.kt`（新） | 四元配置单源 + 眼镜应用列表（ADB `pm list packages -3`） |
| 手机端 | `CxrLHiRokidSession` | `sendHeadUpConfig` / `calibrateHeadUp` + HELLO 世代补推（`headUpSynced` 签名比对） |
| 手机端 | `settings/HeadUpScreen.kt`（新） | 开关 / 动作三选 / 应用选择 / 角度滑块 / 校准 |
| 手机端 | `settings/SettingsScreen.kt` | 二级页入口 |
| i18n | `values` + `values-en` | 22 条，双份同键 |

**省电设计要点（改动前必须读 `HeadUpController` 类注释）：**
1. **只在息屏时挂传感器** —— 亮屏时用户已在看屏幕，检测零收益。活跃使用期间零传感器开销。
2. **10Hz** 而非 50Hz（HUD 眼动那套 50Hz 是为了跟手，抬头是秒级宏观动作）。
3. **只挂 `TYPE_GAME_ROTATION_VECTOR`** —— 姿态融合已含加速度+陀螺，不重复采样。
4. 姿态口径与 `HudOverlayController.headListener` **逐行同源**（`asin(Fz)`，低=正），
   否则「抬头 20°」在 HUD 视差里会与用户直觉冲突。

**零点校准为何不走协议**：零点必须由眼镜端传感器现场采样（手机端没有眼镜 IMU）。
手机端只下 `headup_cal` 指令。若把手机端记的值发过去，一次「保存设置」就会覆盖用户刚做的校准。
另用独立布尔 `headup_zero_set` 而非「offset != 0」判断是否已校准 ——
校准值恰为 0.0° 合法，拿 0 当哨兵会让那次校准被下一帧采样覆盖。

### 9.2 已修的省电缺陷

| 项 | 改动 | 依据 |
|---|---|---|
| **IMU 息屏降频** | `HeadImuService`：新增 `SAMPLE_PERIOD_OFF_US = 200ms`（5Hz），息屏自动换档、亮屏回 20Hz；`start()` 也按屏幕态选档 | 实测「停流被手机端探针周期性重开」形成 62.5% 占空比。降频比加宽限有效：等效 62.5%×5Hz≈3.1Hz，仍满足 `DATA_STALE_MS=2000` |
| **HUD 头部 IMU 门控** | `HudOverlayController`：新增 `headTracking` / `screenPausedHead`，息屏反注册、亮屏按 `needsHead` 恢复；`show()` 在息屏时**延迟**挂载 | 原来只给 ticker 加了门控，head tracker 息屏后仍 50Hz + 每帧两次 `String.format` |
| **服务在息屏中被拉起时的初始化缺口** | `KeyButtonService.onCreate`：`registerScreenStateReceiver()` 之后显式 `headUp.applyConfig()` | `ScreenStateHub.initState` 是**静默**写入（刻意不回调），而 `headUp` 在其之前构造、读到的是默认「屏幕亮」⇒ 息屏拉活后抬头唤醒永远不激活，直到下一次真实灭屏 |

### 9.3 验证状态

- ✅ `:RokidLink:compileDebugKotlin` / `:phone-app:compileDebugKotlin` 全绿（`--rerun-tasks` 强编）
- ✅ `checkProtocolSynced` 通过（双端 `AiChannel.kt` 逐字节同源）
- ✅ `checkI18nKeysSynced` 通过（中英 22 条同键）
- ✅ `AiChannelTest` 36 项全过；并做过**变异测试**证实「未知 action 必须拒绝」这条能真的抓住护栏被移除（变异后恰好该 1 条失败）
- ⬜ **未打包、未装机、未真机验证**（按约定等用户指令）

### 9.4 待真机确认（实现时无法静态验证的点）

1. **`ACTION_SPRITE_BUTTON_*` 之外，`ACQUIRE_CAUSES_WAKEUP` 在眼镜上是否真能点亮波导**
   —— 答题链路已有同样手法（`KeyRouteCoordinator.wakeScreenForQuiz`），大概率可行，但抬头发起时无官方 AI 会话托底。
2. **`GRV` 俯仰角与真实抬头角度的线性度**：只取 `asin(Fz)`，接近 ±90° 时灵敏度骤降。
   若用户习惯大角度抬头，可能需要改用量化角度而非纯 Fz。
3. **10Hz 下的判决延迟**：`HOLD_MS=350ms` + 100ms 采样周期 ⇒ 最坏 ~450ms 才触发，属可接受但需人体验证。
4. **息屏 5Hz 对运动规则（走/停）精度的影响**：采样从 46–50Hz 原始降到 5Hz，
   「走」判定（幅值方差）应仍可用，但快速手势（点头/摇头确认）在息屏态不再可靠 ——
   审批弹窗出现时屏幕必然亮着，故实际影响应有限，需实测确认。

---

## 十、真机试运行后的四轮修复（2026-10-28 16:17–16:40）

首版装机后用户实测反馈「AI 助手没有被正确打开」。查日志（`headup:` 全量）发现**触发与亮屏都正常**，
问题全在动作实现与判决状态机上 —— 共 4 个真问题，全部有日志实证。

### 10.1 🚨 `assistant` 动作打开的是「桌面」，不是 AI 助手

**日志表象**（看起来完全成功）：
```
16:15:07.078 headup: TRIGGER up=27.3° >= 20.0°
16:15:07.093 headup: screen wake requested (8000ms)
16:15:07.137 headup: assistant launched (com.rokid.os.sprite.launcher/com.rokid.os.sprite.launcher.main.SpriteMainActivity)
```
**用户视角：毫无反应。**

**根因**（`cmd package resolve-activity --brief com.rokid.os.sprite.launcher` 实证）：
```
priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true
com.rokid.os.sprite.launcher/.main.SpriteMainActivity
```
`SpriteMainActivity` 是 **launcher 的默认入口（桌面表盘页）**。`startActivity` 过去只是把桌面
放回前台；用户本来就在桌面时视觉上零变化。

而且 **AI 助手根本不是 Activity**，是 CXR **场景** `ai_assist`。

### 10.2 🚨 架构纠正：必须「眼镜推标记 → 手机下发入站帧」

第一轮修复想用眼镜端本机 `AiTakeoverCoordinator.openAiSession()`（`KeyDown_Client` → `open`）。
**这是错的**，而且项目里早就写明了教训
（`AiTakeoverCoordinator.requestOfficialContinueListening` 注释）：

> ⚠️⚠️ 这一帧绝不能在眼镜端本机 `sendAi` 发出（v1 试过，实测 21:07:32 官方毫无反应）：
> `AudioFinishedHandler` 只被 `[wire] recv cmd=Ai`（**入站**）触发；眼镜本机 `sendAi` 是
> **出站**帧，官方自己的分发器收不到（**同理 `KeyDown_Client`/`open` 也不会进官方链路**）。

**最终实现**（沿用 `MARKER_CONTINUE_DIALOG` 的既有范式）：
```
HeadUpController.fire(action=assistant)
  → wakeScreen()                                   ← 先点亮（不依赖手机）
  → KeyButtonService.requestOpenAiAssistant()
      → AsrPushServer.pushControl(MARKER_OPEN_AI)  ← 独立写线程，不阻塞传感器回调
           ↓ RFCOMM
手机 AsrBridgeCoordinator.onOpenAi（后台线程）
  → CxrLHiRokidSession.requestGlassesOpenAi()
      → AiConversationService 下发**入站** Ai 频道 KeyDown_Client(privacy_level=2)
           ↓
官方 AIPhoneOpenHandler 约 500ms 自开 ai_assist 场景
```

**只发 `KeyDown_Client`，不发 `open`**：官方收到 KeyDown 会自己开场景，补发 `open` 会竞态
导致 `startNewTalk` 跑两次（双气泡，2026-09-17 实测教训）。抬头唤醒只要界面出现，不写文字。

**固有限制**：手机 App 不在跑时，标记无人接收 ⇒ 只亮屏。已在日志里如实区分
（`assistant open FAILED: RFCOMM push unavailable (phone not connected?)`）。

### 10.3 🚨 保持抬头会每 9 秒无限重复触发

**日志表象**：
```
16:23:09.504 sensor on
16:23:10.160 TRIGGER up=42.3° >= 30.0°     ← 传感器开启仅 0.65s 就触发
16:23:18.294 sensor on
16:23:19.025 TRIGGER                        ← 又是 0.7s
...（16:22–16:24 每 9 秒一次，用户始终抬着头）
```

**根因**：`ScreenStateHub` 的亮灭联动调 `applyConfig()`，而它开头调 `resetState()`
把 `armed` 重置为 `true`。链路：
```
触发 → armed=false → 亮屏（WAKE_LOCK 8s）→ 屏灭 → applyConfig → armed=true
→ 用户仍抬头 → 立即再触发  ⇒ 无限循环
```

**修法**：拆成三个语义不同的复位：
| 方法 | 用于 | 重置 armed/lastFireMs |
|---|---|---|
| `resetState()` | 首次装配 / 校准完成（用户姿态已平视） | ✅ |
| `resetDetectionOnly()` | 传感器因屏幕亮灭重开（姿态序列是新的，但"是否还在触发姿态"没变） | ❌ |
| `applyConfig()` | 只按「开关+屏幕态」启停传感器 | ❌ |

`startSensor()` 里调 `resetDetectionOnly()`：`overSinceMs` 归零（重新计时），
但 `armed`/`lastFireMs` 延续 —— 用户保持抬头只触发一次，必须先回落再抬头才会再触发。

### 10.4 🚨 校准采到的是「低头看手机」的姿态

**日志表象**：两次校准得到**不同**零点，且值偏大：
```
16:15:25.062 calibrated zero = 27.9° (n=16)
16:15:28.196 calibrated zero = 32.7° (n=14)
```
之后 `offset=32.68°`，触发时 `up=42°` ⇒ 实际 pitch ≈ -9.6°（抬头近 10°）。

**根因**：用户点「校准」时**必然在低头看手机**（设置页在手机上）。原实现点了立刻采 1.5 秒，
采到的就是低头姿态。两次点击时机不同 ⇒ 两个不同零点。

**修法**：校准改三段式 `WAITING_STABLE → SAMPLING → 落盘`：
- `WAITING_STABLE`：相邻帧 pitch 变化 < 0.8° 连续保持 400ms 才认为"用户已放下手机、姿态稳定"；
- `SAMPLING`：稳定后采 1.5 秒取均值；
- 超时 15 秒未稳定 ⇒ 放弃并告警，**不动已有点零**（宁可留旧值，不写坏值）。

用户交互因此变成：点一下 → 放下手机 → 抬头平视 → 约 2 秒自动完成。手机端文案已同步改。

### 10.5 🚨 校准期间屏幕亮灭会把校准打断

**根因**（静态推演，同一处代码的连锁）：校准必须临时挂传感器（用户亮屏看手机）。
若期间 `ScreenStateHub` 发来 `SCREEN_ON/OFF`，原实现会 `stopSensor()` 或走
`applyConfig()→startSensor()→resetDetectionOnly()→cancelCalibration()`
⇒ 采样中断，而 `finishCalibration` 依赖采样帧推进 ⇒ **校准永远不完成，静默失败**。

**修法**（两处保护）：
- `ScreenStateHub` 监听里：`calibPhase != IDLE` 时不动传感器（校准自己负责收尾）；
- `applyConfig()` 里：校准中只允许"关闭开关"生效，其余变更延后。

### 10.6 本轮验证

- ✅ 双端 `compileDebugKotlin` + `checkProtocolSynced` + `checkI18nKeysSynced` 全绿
- ✅ 装机核验：已装 `base.apk` 字节数与构建产物逐字节一致（眼镜 13867327 / 手机 125998784）
- ⬜ 待用户复测：抬头 → 是否真的打开 AI 助手对话界面（而非桌面）
- ⬜ 待用户复测：校准一次后再校准，零点是否稳定（不应再出现 27.9/32.7 这种漂移）

---

## 十一、IMU lease 改造（2026-12-15）

**背景**：审查发现 IMU 单例流被 8 个入口各自直发 `imu_ctrl` 操控，probe 用「数据新鲜」当
「有常驻消费者」的代理指标，交互手势期间会被误停（H1）；keepAlive 时手机失联没有兜底（M2）。
方案与落地细节见 `docs/imu-stream-lease-refactor-plan.md`。

**手机端（P1~P4）**：
- 新增 `ImuStreamLease` 仲裁器：显式租约（owner + kind + TTL），`reconcile()` 是唯一发帧点，
  期望态不变时零发送；8 个入口全部收敛，`sendImuControl` 全项目只剩 lease 的 sender 一处出口。
- 分级 TTL：确认 40s / 选择题 125s / 头动查询 10s / 头动订阅 60s；常驻开关 = RESIDENT 租约无期限。
- probe 删除主动 stop 权（H1 根因），改为仅在 `imuLease.hasActive()` 且流陈旧时 `reconcile(force=true)`。
- keepAlive 不再由各入口各自算布尔快照：由 RESIDENT 租约自动派生（消除降级漂移源）。

**眼镜端（P5）**：
- `HeadImuService` 新增 keepAlive 看门狗：每 5s 检查 `IdleExitGuard.phoneSilentMs()`，
  连续 20s 无手机存活信号 → stop 并清 keepAlive（手机强杀/半开会话时不再 5Hz 空转）。
- 复用既有判活信号（推送在线 / 下行 ping），不新增心跳；`IdleExitGuard` 只加了只读查询接口。

**验证**：手机端全量单测 3113 绿（含 lease 19 用例）；`checkProtocolSynced` 绿。
待真机验证：① 三开关全关下确认手势跨 probe 轮仍响应（H1）；② 常驻开息屏 5Hz 持续无死窗；
③ 手机强杀后眼镜 20s 内停流。
