# 眼镜 suspend 期间蓝牙入站唤醒能力实验方案

> 状态：**已执行完毕（2026-12-16）——结论：方案不可行（判定矩阵 ❌❌ 分支），维持现状**
> 实验记录与证据见文末「§11 实验结果」。
> 动机：见 `power-saving-design.md` §十一之后的讨论 —— 在线会话内功耗已接近地板，
> 剩余最大的优化空间是「手机离场时会话不收口」：眼镜只要展开，即使手机离线几小时，
> `KeyButtonService::WakeLock`（PARTIAL）仍全程阻止 CPU suspend。
> 若「入站蓝牙流量能唤醒 suspend 中的 host」成立，眼镜就可以在无人/无手机时休眠，
> 手机回来时靠入站连接/数据自然唤醒。本实验只验证能力，不改任何业务行为。

## 0. 命题澄清

- 睡眠方 = **眼镜**（被唤醒的 host）；发起方 = 手机（入站 RFCOMM 连接 / 已建链路上的数据）。
- ROM 背景：实测眼镜 suspend 后蓝牙 RFCOMM 全断（2025-12 16:02 全断事故，是
  WakeLock 常驻的由来）。本实验验证的是「反过来」：让眼镜主动睡，看能不能被唤醒。

## 1. 待验证命题（两个都要测，缺一不可）

| 编号 | 命题 | 决定的设计形态 |
|---|---|---|
| **E1** | suspend 期间，**已建立** RFCOMM 链路上到达的数据（如手机端 5s PING）能否唤醒 host | 若成立：手机 App 活着时眼镜根本睡不着（PING 每 5s 打一次）——眼镜休眠必须以「手机也离场」为前提，且手机端 ping 节奏要改成「空闲拉长」 |
| **E2** | suspend 期间，**全新**入站 RFCOMM 连接（手机 connect 到眼镜 SPP/LabLink SCN）能否唤醒 host 并完成 accept | 若成立：断链后手机可主动重连唤醒；若失败：休眠方案整体不可行 |

隐含问题（实验中顺带回答）：
- Q1：suspend 后既有 RFCOMM 链路是立刻断、还是保持到第一次流量？（决定休眠前要不要优雅断链）
- Q2：唤醒延迟多少？（手机端 `BT_CONNECT_TIMEOUT_MS = 8s`，若唤醒+accept 超过 8s，手机端要为「睡醒模式」放宽超时）
- Q3：唤醒成功率（≥10 次重复统计）与唤醒风暴（连续小流量是否把眼镜打成假睡）。

## 2. 判据定义

**「眼镜处于 suspend」**（任选二，交叉印证）：
- `dumpsys batterystats` history 出现 `-running`（醒着的标记消失）；再次唤醒后出现 `+running`。
- `/proc/uptime` 两次读数之差 < 墙钟时间差（uptime 在 suspend 期间冻结）。
- logcat 时间戳出现 >30s 的空洞（kernel 时间戳 suspend 期间不推进）。

**「唤醒成功」**：
- 手机端发起后 10s 内 connect 成功（或已建链路收到回包）；
- 且眼镜侧 logcat 出现对应活动（`BtTunnelServer: Tunnel client connected` /
  `LabLink tunnel client connected` / LabLink frame rate 恢复跳动）；
- 且 batterystats history 出现 `-running → +running` 跳变。

**「唤醒失败」**：手机端 connect 超时（现有 8s / 长超时 30s 都失败），眼镜 history 仍 `-running`。

**辅助证据**：唤醒后立刻抓 `/sys/kernel/wakeup_reasons`（或 `dmesg | grep -iE "wake|suspend"`），
确认唤醒源是不是蓝牙（Qualcomm 平台常见 `bt_wake` / SSC 相关 reason）。这一步很重要：
即使功能上「连上了」，也要确认是蓝牙唤醒的还是恰逢别的唤醒源（闹钟/watchdog），
否则成功率会虚高。

## 3. 环境与前提

1. **拔掉 USB 线**。当前眼镜 adb 走 USB（`dumpsys battery` 显示 USB powered），
   USB/adbd 连接很可能阻止 suspend 或改变 suspend 行为 → 阶段 1 先验证这一点。
   拔线后失去实时 adb 观察通道，观察改为**事后回读**：
   batterystats history（时间戳持久化）+ logcat 缓冲（拔线期间不清）+ 手机端日志。
2. **眼镜保持展开、屏幕熄灭**（展开但息屏是既定的「会话保持」态，别折叠——
   折叠会触发 IdleExitGuard 把服务停掉，实验对象就没了）。
3. **电池供电**做最终结论轮：插电状态的 suspend 策略可能不同。
4. 手机 App 正常运行（用它当发起方，代码零改动）。
5. 实验前记一轮基线：`dumpsys batterystats` 全量、`/sys/kernel/wakeup_reasons` 清单。

## 4. 阶段 1：基线 —— 不装机，先证明「眼镜能睡」

目的：确认 suspend 通道本身通、USB 是否构成障碍，并确立观察手段。

| 步骤 | 操作 | 观察点 |
|---|---|---|
| 1.1 | 插着 USB：`am force-stop com.rokidlab.rokidlink`（释放锁） | batterystats 是否出现 `-running`？若仍 `+running`，记录是谁在挡（`dumpsys power` 看剩余锁） |
| 1.2 | 拔 USB，静置 10 分钟，期间手机不连 | 回插后回读：这段时间是否 suspend；adbd/adb 链路断没断 |
| 1.3 | 记录 suspend 后既有 RFCOMM 是否掉线（Q1）：手机端保持 LabLink 连接，眼镜 force-stop 前先不停服务、只想办法锁释放（借阶段 2 的开关也行） | 手机端下一次 PING 是否 EOF/reset；眼镜唤醒后链路还在不在 |

阶段 1 不改任何代码（1.1/1.2 用 force-stop 走极端路径即可）。

## 5. 阶段 2：制造「服务活着、锁不持有」的状态

实验态既不能 force-stop（服务要活着监听），又不能持锁。需要**一次性调试开关**：

- 改 `KeepAliveManager`：
  - 系统属性 `persist.debug.lab.idle_wakelock`（默认 0）= 1 时：
    `acquireWakeLock()` 直接 no-op（打一条 I 日志），
    且心跳里的 `if (wakeLock?.isHeld != true) re-acquire` 分支同样被开关短路。
  - ⚠️ 两个点必须同关：只跳过 acquire 没用，30s 心跳会把锁补回来（`KeepAliveManager.kt:251`）。
- 确认这是全设备唯一 PARTIAL 锁（当前 dumpsys 证实只有这一把），开关打开后设备应能 suspend。
- 该开关走系统属性，装机一次后实验全程免重装；实验结束置 0 即恢复正式行为。
  是否合入正式版（作为开发者开关放 DeveloperModeScreen）实验后再决定。

## 6. 阶段 3：核心实验（E1 / E2 / 对照）

每组先：打开开关 → 确认 `+running → -running`（真的睡了）→ 执行唤醒动作 → 记录结果。

### E1：已建链路上的入站数据唤醒
1. 手机 App 在前台保持 LabLink 连接（PING 5s 一次）。
2. 打开开关让眼镜入睡，观察：
   - 下一次 PING 到达时眼镜是否被唤醒（batterystats `-running → +running`）？
   - 还是不唤醒、链路直接死（手机端 PING 报错）？
3. 若被唤醒 → 结论「手机 App 活着 = 眼镜无法深睡」，休眠前提必须是手机也离场；
   并记录「每 5s 一次唤醒」的功耗意义（等于假睡，方案里手机端 ping 必须同步改）。

### E2：全新入站连接唤醒（主命题）
1. 先把手机端既有连接全部断开（App 侧断开或 force-stop 手机 App），眼镜确认 suspend。
2. 手机发起一次全新 RFCOMM connect：
   - 用现有功能触发（如打开手机端某个走 BtTunnelClient 的入口），或临时用 `adb shell am start`
     拉起手机 App 的连接入口；
   - 记录 connect 结果（成功/超时）与耗时。
3. 眼镜侧回读：是否 `+running`、`Tunnel client connected` 出现在唤醒后的第几毫秒、
   `wakeup_reasons` 是否蓝牙。
4. **重复 ≥10 次**（每次都确认睡实了再发起），统计成功率与延迟分布（Q2/Q3）。

### 对照组（E2 失败时缩小归因，成功时可跳过）
- V1：连 LabLink 专用 SCN（区分 SPP SCN 与专用 SCN 的 wakeup 行为差异）。
- V3：经典 profile 入站（如从另一台 BT 设备发起 A2DP/GATT 连接）能否唤醒
  ——若 V3 成功而 E2 失败，说明 SPP 服务注册未参与 wakeup，属系统/栈侧限制，
  可整理证据反馈官方。
- V4：检查 suspend 瞬间 BT 栈是否把既有连接主动 disconnect（bt_stack 日志），
  确认 Q1 的机制层解释。

## 7. 阶段 4：链路恢复与可靠性（仅 E2 成功后做）

1. 唤醒后功能恢复：LabLink 会话、隧道转发、AsrPushServer 是否自动恢复；
   BtTunnelService 看门狗 / ResidentWatchdog 是否需要介入（日志证据）。
2. 唤醒风暴测试：手机端以 1s 间隔连发 20 次连接，观察是否有唤醒丢失/栈异常。
3. 长时间挂机：开关打开 + 手机离场 30 分钟，确认眼镜持续 suspend（没有被
   ResidentWatchdog 的 RTC_WAKEUP 或其他组件反复拉起/拉活）。
   ⚠️ `ResidentWatchdog` 用 RTC_WAKEUP 定期自愈，若它在会唤醒设备——
   它本身就是一个内置唤醒源，数据里要把它的影响剥出来（必要时临时停掉）。

## 8. 判定矩阵与结论分支

| E1 | E2 | 结论 | 方案走向 |
|---|---|---|---|
| ✅ | ✅ | 最优：可自由休眠且链路可保活/可唤醒 | 眼镜「无人/手机离场 → 睡」+ 手机端 ping 改事件驱动；改动集中在眼镜收口 + 手机 ping 节奏 |
| ❌ | ✅ | 可行但休眠=断链 | 休眠前优雅断链 + 手机端检测断链按需重连（重连靠 E2 唤醒）；手机端超时放宽 |
| ✅ | ❌ | 理论反直觉，基本排除（E1 成功意味着 BT 通路可唤醒 host，E2 应同样可行）；若真出现，先怀疑实验态不纯 | 重做实验态 |
| ❌ | ❌ | 本方案不可行 | 维持现状（锁=会话边界），整理 wakeup_reasons/bt 栈证据反馈 Rokid 官方 |

## 9. 改动清单

| 改动 | 端 | 说明 |
|---|---|---|
| `KeepAliveManager` 调试开关（sysprop 门控 acquire + 心跳重取） | 眼镜 | 唯一代码改动，默认关闭；实验后再定去留 |
| 手机端 / 协议 | 无 | 零改动，全部用现有连接能力发起 |

## 10. 风险与恢复

- 开关忘记关 → 眼镜在正常使用中可能睡死断链：属性默认 0，实验后立即置 0 并用
  `getprop` 复核；开关日志在 acquire 路径打点，肉眼可查。
- 拔 USB 期间失联：所有观察均为持久化回读（batterystats/logcat/手机端），不依赖实时通道。
- ResidentWatchdog 的 RTC_WAKEUP 是内置唤醒源，会污染「持续 suspend」结论，阶段 4.3 单独剥。
- 实验不影响正式用户路径：开关关闭时行为与线上完全一致。

## 11. 实验结果（2026-12-16 实测，RG_glasses，5.10.209-perf 内核）

### 11.1 结论先行

| 命题 | 结果 | 依据 |
|---|---|---|
| E1 已建链路数据能否唤醒 | **不成立** | 两次 suspend 窗口内所有唤醒源均为 `hs_uart_wakeup`（眼镜 MCU UART），无一条蓝牙唤醒；链路能穿透浅睡循环是「MCU 每 ~4s 把 host 醒一次」的副产品 |
| E2 全新入站连接能否唤醒 | **无法成立（不可测）** | 两次构造实验态（含拔线静默 3 分钟、探针取证）刺激时刻 host 均不在 suspend；连「可靠进入 suspend」都做不到，休眠方向无工程价值 |
| 总判定 | **❌❌ → 方案不可行** | 维持现状：锁=会话边界；证据可整理反馈 Rokid 官方 |

### 11.2 关键事实

1. **眼镜能睡，但只在「爆发窗口」里睡**。dmesg 全程仅两个 suspend（s2idle）窗口：
   boot+38s~170s（07:40~07:43，App 未运行）与 boot+3035s~3148s（08:30:06~08:31:58，
   App 运行中、手机连着、每 5s ping）。每次 suspend 仅 0.15~0.3s，随后被
   `hs_uart_wakeup`（IRQ 278）唤醒，构成 ~4s 周期的微睡循环。**两窗口结束后 ROM 再无
   任何 suspend 尝试**（连尝试痕迹都没有），与用户态锁（size=0）、内核锁
   （/sys/power/wake_lock 空）、wakefulness=Asleep 均无关；灭屏事件（08:32:39、
   08:59:52 adb 按电源键）也不能再次触发。触发与停止的规律不明，**ROM 行为，不可控**。
2. **微睡循环杀不死链路**。08:30~08:31:58 循环期间手机 5s ping 照常到达
   （`Received ping` 连续、LabLink PING rx/tx 正常）——BT 栈在 08:30:01 已把 RFCOMM
   置为 sniff 低功耗模式，0.15s 级微 suspend 不掉链。与 16:02「深睡全断」不矛盾：
   那次是长时间 suspend，本轮从未出现长 suspend。
3. **USB 不挡 suspend**（两个窗口均插线）；活跃 adb 轮询疑似有影响但非根因
   （拔线静默窗口同样无 suspend）。
4. **方法论修正**：该内核 `/proc/uptime` 基于 CLOCK_BOOTTIME（含 suspend 时间），
   「uptime 冻结」判据在本机无效；可靠判据是 dmesg `suspend entry/exit`、
   `pm_system_irq_wakeup` 与 rt600 驱动的 `suspended=0/1` 打点。`/proc/wakeup_sources`
   与 `/sys/kernel/wakeup_reasons` 均不存在。
5. **内核唤醒源清单**（本轮全部出现过的）：`hs_uart_wakeup`（278，每 ~4s，主力）、
   `psoc-tp-right`（287，右镜腿触摸）、`pm8xxx_rtc_alarm`（275）。**没有任何蓝牙类
   唤醒源**——BT 芯片（QTI wcnss）未配置为 host wakeup 源，这是 E1/E2 失败的根因，
   属系统/驱动侧配置，App 无法改变。

### 11.3 实验执行记录

- 阶段 2 调试开关已实现并装机：`KeepAliveManager.DEBUG_IDLE_WAKELOCK_PROP
  = persist.debug.lab.idle_wakelock`（门控 acquireWakeLock 单点，心跳重取分支同走
  此函数即两点同关；置 1 时主动释放已持锁）。实验后已置 0，锁 22s 内由心跳补回，
  行为恢复正式路径。开关保留在代码中（默认关），供官方复测/后续实验复用。
- 观察手段：dmesg 回读（内核环形缓冲区足够容纳全程）、/sdcard 探针文件
  （1s 时间戳+uptime，suspend 会造成空洞）、batterystats history。
- E2 两次刺激（08:43:41 手机 RFCOMM connect 52~130ms 成功、08:58:02 同样成功）
  均落在 host 清醒态，不能作为「唤醒成功」证据，已按不成立处理。

### 11.4 给官方的反馈素材（如需提交）

- 现象：RG_glasses（Android 5.10.209-perf）只在开机后与息屏后出现两个短促的
  s2idle 窗口（各 1~2 分钟，之后永久停止 suspend 尝试，用户态/内核锁均为空）。
- 问题 1：蓝牙芯片是否未配置为 host wakeup 源？（`pm_system_irq_wakeup` 从未出现
  BT 相关 IRQ；suspend 期间入站 RFCOMM 无法唤醒 host，实测见本文档）
- 问题 2：suspend 窗口自动停止的机制是什么？设备长期处于「不睡但锁空」的中间态。
