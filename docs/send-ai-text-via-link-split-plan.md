# `sendAiTextViaLink` 巨型函数拆分方案

> 状态：Step 0/1/2a/2b/2c 已落地（契约测试 + 辅助函数外提 + `prepareAgentTurn` 装配段 + `runAgentLoop` 主循环 + `deliverGlassesResult` 下行段）。2026-12-05。
> 对象：`phone-app/.../domain/AiConversationService.kt:2389-5874`，3486 行单函数。
> 类规模：6008 行；该函数零直接单测。

## 0. 先定性：该慌哪一头

按 `kotlin-godclass-split` 的判据分开看：

| 维度 | 判定 | 依据 |
|---|---|---|
| **开发性（真问题）** | 🔴 严重 | 3486 行内 10 个局部 fun、20+ 参数、7 个提前退出点、隐式捕获 8 个类成员；改任何分支都要通读全函数；零单测直接覆盖 |
| **运行时（未必）** | 🟡 中等 | 有代际/链路失效/预算/超时多重兜底，历史上出过 bug 但都能定位修掉；不是"随时会崩"，是"改一次坏一次" |

**病根是"改不动"，不是"会崩"。** 拆分目标是可测性与可维护性，不是修运行时 bug。所以严禁"顺手优化"——每一刀都必须是**逐字搬运 + 行为零变更**。

## 1. 函数结构地图（实测）

```
2389-2470  签名（20+ 参数，含 4 个回调 onResult/onReply/onDelta/onTrace）
            + synchronized(aiSendLock) + 抢占校验 + onBusyChanged(true)
2470-2514  共享变量声明区（reply / asrResult / localLightMode / replyRef /
            visionRejectedRef / pauseHitRef …）← 两泳道通信面
2515-       步骤-1 打断官方会话（runOfficialInterrupt，含 Thread.sleep(300)）
2540-       步骤3：launchAiGeneration(generation) { … }  ★ 生成泳道（约 2900 行）
  ├ 2560-   try 内：配置/凭证保鲜/消息装配/工具装配（10 个局部 fun 在此段）
  ├ 3588-   for (round in 0 until loopCeiling)  ★ agent 主循环（约 1800 行）
  │          ├ callModel(roundEffortOverride) 局部 fun（:3725）
  │          ├ runToolWorker(idx) 局部 fun（:4295）
  │          ├ 工具执行 executeToolWithApproval（成员方法，已抽出）
  │          ├ 预算/token/续做/自动续做/UPSERT 事件流
  │          └ runSummaryPhase(deps, st, …)  ★ 已抽出的先例（:5201）
  ├ 5575-   while (!heartbeatStop.get()) 心跳保活（下行帧，不进会话）
  └ catch:  3 类失败收尾（superseded / 网络 / 4xx 图像拒绝）
5450-       生成体结束，回到主线程
5460-5478  步骤-1b 官方文案抢占（全角空格占位）
5484-5610  步骤0+1+2 KeyDown / ASR_Result / ASR_End + 心跳线程
5610-5770  等待 deepSeekJob + 5 处提前 return（暂停/失败/图像拒绝…）
5770-5860  步骤4 TTS_Result 发送 + 重试 + 步骤4.5 播报
5858-5874  收尾 onResult / onBusyChanged(false)
```

### 关键约束（决定切法）

1. **两泳道并行**：`launchAiGeneration` 在后台生成，主线程同时做下行显示，靠 `replyRef` / `visionRejectedRef` / `pauseHitRef` / `heartbeatStop` 通信。**共享变量声明区（2470-2514）是所有切片的交界，最后动。**
2. **7 个 `return@launchAiGeneration`**（:2746 / 3656 / 3691 / 5230 / 5417 / 5449 + catch 分支）散落各处——抽取时必须保留标签语义，不能用普通 `return`。
3. **隐式捕获类成员仅 8 个**（实测）：`pickedToolHistory`(9) / `aiGenSeq`(5) / `lastTurnDomains`(2) / `lastTurnHadToolCalls`(2) / `activeGenFromGlasses` / `aiScope` / `aiSendLock` / `lastAiReply` —— 都能转显式依赖，量可控。
4. **已有成功先例**：`runSummaryPhase`（2055-2130）用 `deps`/`st`/`outcome` 三个参数包把隐式捕获转显式，2026-11-15 逐字搬迁、行为零变更。**照抄这个模式，不另起炉灶。**

## 2. 前置条件：先补行为快照（🔴 不可跳过）

`SessionReplayTest` 测的是"事件流 → UI 投影"，**不覆盖主循环本身**。当前拆分 = 无网兜底走钢丝。

**Step 0（独立 commit）**：新建 `AiMainLoopContractTest`，钉住三类不变量：

- **语义标记计数**（拆分前后逐个相等，基线见 §5 全源集列）：覆盖 12 个标记，含 `[NEED_TOOLS]`、`isSuperseded`、`onTrace?.invoke`、`onResult?.invoke`、`agentTurn?.finish`、`sendCustomCmd`、`visionRejectedRef`、`pauseHitRef`、`heartbeatStop`、`readOnlyTools`、`runSummaryPhase`、`ToolRepetitionTracker`。
- **公共 API 名集合快照**：宿主类成员函数名集合，拆分后差集为空（允许新增，不允许丢失）；另钉住 `sendAiTextViaLink` 的 19 个参数名及顺序（大量位置调用点，错位是静默的）。
- **关键控制流锚点存在性**：10 个局部 fun 名 + `for (round in)` / `runSummaryPhase` / 心跳 `while` / `synchronized(aiSendLock)`。

> 🔴 **计数口径修正（Step 0 落地时实测）**：方案初稿的基线来自函数体 2389-5874 切片，但 Step 1/2 会把局部 fun 搬到新 object、把阶段体搬成成员方法，**函数体切片计数必然下降**，那属于合法搬家而非裁切。因此契约测试改为统计**整个 `phone-app/src/main` 源集**的原文计数（含注释——注释随代码逐字搬运，整块裁切也会带走注释）；跨文件搬家后总数不变，才是真正的不变量。§5 同时保留两份基线，勿混用。
>
> 7 个提前退出点（6 处字面 `return@launchAiGeneration` + catch 分支）只作 Step 0 人工快照：抽成成员方法后标签语义会改写成普通 `return`，不适合做跨步骤自动断言；退出语义由 `visionRejectedRef` / `pauseHitRef` / `heartbeatStop` / `isSuperseded` 的计数间接兜底。

> 这类"结构契约测试"看似笨，但正是技能里强调的"关键链路标记计数 diff"的自动化版——它抓的是**静默裁切**（编译绿、单测绿、功能少一块）。

## 3. 三层切法（按风险从低到高）

### 第一层：辅助函数外提（低风险，✅ Step 1 已落地）

把下面 4 个局部 fun 提到 `object AiMainLoopPure` 新文件（`AiMainLoopPure.kt`）。
🔴 **依赖列经 Step 1 实测修正**：初稿把它写成"零依赖纯函数"是误判——4 个里只有 `codeFileTargetOf` 真正零依赖；其余把捕获的 `messages` / `activeTools.size` / `Log` / `session.appContext` 全部转成显式参数（用户拍板"4 个全提，依赖显式化"），函数体逐字搬运、行为零变更。

| 局部 fun | 原行号 | **实测依赖** | 处置 |
|---|---|---|---|
| `neutralizeMenuTail` | :3379 | 捕获 `messages`（可变 JSONArray）、`activeTools.size`、`Log.i(TAG)` | 转显式参数 `messages/toolCount/log` → `object`，补单测 |
| `codeFileTargetOf` | :3467 | 入参 tc（唯一真纯函数，包装 `AiToolParamRepair.codeFileTarget`） | → `object`，补单测 |
| `artifactBaseDirOf` | :3475 | 捕获 `session.appContext` | 转显式参数 `context` → `object` |
| `saveCodeArtifact` | :3489 | 捕获 `session.appContext`（只解析路径，**不写文件**，初稿"有 IO"判定不准） | 转显式参数 `context` → `object` |
| `residentNames` | :3127 | `pickedToolHistory` 成员 | 转显式参数 → 第二层 |
| `projectRules` | :3240 | 缓存字段 + companion | 留第二层 |
| `callModel` | :3725 | 大量捕获（cfg/messages/onTrace…） | 留第三层 |
| `runToolWorker` | :4295 | 大量捕获 + 下标并行写 | 留第三层 |
| `sendTtsPlay` / `sendTtsPlayWithRetry` | :5793/:5808 | link + 共享变量 | 留第二层（下行段一起抽） |

**Step 1 单测边界**：`neutralizeMenuTail` / `codeFileTargetOf` 有真实 JVM 行为单测（9 条）；
`artifactBaseDirOf` / `saveCodeArtifact` 依赖 Android Context，本工程 test 依赖只有 junit + org.json
（无 Robolectric / mock 框架），造不出 Context —— 其搬运正确性由 `AiMainLoopContractTest` 的
结构不变量 + 编译保证，行为验证仍属真机那一环。不为凑覆盖率造假 Context 假装测过。

⚠️ **并发取证先做**：`runToolWorker` 按下标写 `results[idx]` / `lookImages[idx]`，技能里明确这类"分槽数组互不重叠"**不需要加锁**——不要看多线程就加 `@Volatile`/锁，那会掩盖真实共享面。在 KDoc 写明"若挪到工作线程必须补同步"即可。

### 第二层：阶段方法抽取（中风险，逐段搬）

复用 `runSummaryPhase` 的 `deps`/`st` 模式，按自然段切出 4 个成员方法，**每次只搬一个 + 编译 + 跑契约测试**：

| 新方法 | 覆盖原行 | 依赖包 | 风险点 |
|---|---|---|---|
| `runOfficialInterrupt` | 2515-2539 | 无（已是成员） | 已抽，仅是确认 |
| `prepareAgentTurn` | ✅ 实际 2572-3406（835 行，到 `execCtx` 构造为止） | `AgentTurnPrepareDeps` 15 项（入口参数 + replyRef/agentTurn/isSuperseded/turnSurface）；`AgentTurnPreparation` 28 项回传（含 `route`/`execCtx`，调用方按原 val/var 抄回） | `residentNames` 局部 fun 因主循环 4643 仍调用，提升为成员；快路命中返回 null 由调用点 `?: return@launchAiGeneration` 承接；**别顺手改装配顺序** |
| `runAgentLoop` | ✅ 实际 3670-5252（1583 行 for 循环） | `AgentLoopDeps` 34 项只读；`AgentLoopState` 34 项 var 进出（writeBackState 回填）；callModel/runToolWorker 随体搬迁 | 循环内实际仅 2 处退出（抢占/暂停），改写为 `AgentLoopOutcome(exitTurn=true)`；分槽数组写保持不加锁 |
| `deliverGlassesResult` | ✅ 实际 5859-6276（418 行尾段） | `AiReplyDeliverDeps` 14 项；reply/asrResult/endResult/glassSpoken/cloudPcm 五个共享变量**只在下行段使用，声明搬入方法** | 实测仅 7 处独立提前 return + 5 处 `if (...) return` 守卫；尾段 return 语义与原「return 出函数」等价，无需 outcome；外层 try 的 catch 复制为 AI 泳道 + 方法内同款两份 |

**切法铁律**（技能 §操作规程）：
- 每步 `cp AiConversationService.kt .workbuddy/...-backup`，Python 脚本按行号切除 + `assert` 边界行内容 + 括号配平；
- 同一文件多处改动**写进一个 Python 脚本一次执行**（多 Edit 会互相覆盖）；
- 先规范化 CRLF/LF，写入时还原；
- 只搬运、不改逻辑、不重排、不重格式化；
- 每切一段 `compileDebugKotlin` 一次（不 assemble），跑契约测试。

### 第三层：主循环状态机（高风险，最后单独决策）

`runAgentLoop` 抽完后仍有 ~1800 行，内含预算分账、续做、ATTEMPT 事件流、工具重试。这里是历史 bug 高发地，**不建议在一轮内继续拆**。可选后续方向：

- 把 `for (round)` 的**每轮体**抽成 `runAgentRound(roundState): RoundOutcome`，用状态对象承载 20+ 局部变量；
- 或按关注点拆出 `ToolBudgetLedger`（预算）、`ContinuationPolicy`（续做/自动续做）、`AttemptRecorder`（事件流）——这三块**相对内聚**，可独立补单测。

**判据**：只有当第一、二层完成且契约测试稳定绿 2 周以上，才启动第三层。

## 4. 每步验证清单（编译绿 ≠ 功能没丢）

技能要求的收尾语义审计，做成脚本固化：

1. **公共 API 集合 diff**：`grep "^    (fun|suspend fun)" backup` vs 新文件，丢失项逐个解释。
2. **标记计数 diff**：§2 基线表逐项相等（自动化在契约测试里）。
3. **行数/复杂度对比**：搬出的逻辑行数应与原区间基本持平（±5%），骤降 = 裁切。
4. **可见性扫描**：新文件引用的宿主 `private` 成员必须翻 `internal`；扫 `session.session.` / `$session.` 防前缀误伤。
5. **自递归扫描**：`fun X(...) = X(` 形式一行门面 —— 编译器和 lint 都不报，运行期 StackOverflow。
6. **能力闸门审计**：`grep "supports(\|enabled = "` 逐个人工确认没有关掉主路径（技能里 AVRCP 事故）。
7. **全量单测**：`:phone-app:testDebugUnitTest`（2887 条）+ `:RokidLink:testDebugUnitTest`（86 条）。

## 5. 语义标记基线（2026-12-05 HEAD 实测）

| 标记 | 函数体快照 2389-5874 | **全源集不变量（契约测试用）** |
|---|---:|---:|
| `[NEED_TOOLS]` | 22 | **54** |
| `isSuperseded` | 14 | **41**（2a/2b/2c 各 +5：显式依赖接线） |
| `onTrace?.invoke` | 24 | **38** |
| `onResult?.invoke` | 10 | **31**（Step 2c +1：下行 catch 复制成两份同款） |
| `agentTurn?.finish` | 6 | **8** |
| `sendCustomCmd` | 20 | **106**（Step 2c +1：catch 注释随复制 +1） |
| `visionRejectedRef` | 5 | **10**（Step 2c +5：显式依赖接线） |
| `pauseHitRef` | 3 | **13**（2b/2c 各 +5：显式依赖接线） |
| `heartbeatStop` | 4 | **4** |
| `readOnlyTools` | 22 | **62**（2a/2b 各 +5：显式依赖接线） |
| `runSummaryPhase` | 2 | **4** |
| `ToolRepetitionTracker` | 5 | **7** |

> 左列是 Step 0 当时的函数体快照（历史参考，拆分后会自然变小，**不要拿它当断言**）；右列才是 `AiMainLoopContractTest` 钉住的跨拆分不变量。
>
> 若后续正常功能改动增减了某标记，需同步更新契约测试的基线并写明理由——**基线与代码必须同频**。

## 6. 明确不做的事（被否掉的原计划）

- ❌ **不一次性重写/重排 3486 行**。历史证明这里每改一处都可能引入新 bug，必须逐字搬运。
- ❌ **不在这一步补"能力位闸门"之类的新逻辑**。拆分只搬运，开关/策略变更另立 commit。
- ❌ **不把共享变量声明区（2470-2514）提前拆**。它是两泳道的通信面，最后动；先拆会制造跨泳道竞态。
- ❌ **不给 `runToolWorker` 的分槽数组加锁**。已取证是按下标写、互不重叠（技能明确的反模式）。
- ❌ **不在这个 commit 里顺带修任何"看不顺眼"的逻辑**。发现疑点单独记录，另立 commit。

## 7. 工时与提交节奏建议

| 阶段 | 内容 | 提交 |
|---|---|---|
| Step 0 | 契约测试 + 基线 | ✅ `0faf3ce` |
| Step 1 | 4 个辅助函数外提 + 单测（依赖显式化） | ✅ `fa4c71c` |
| Step 2a | `prepareAgentTurn` 抽取（装配段 835 行 + 28 个装配结果回传） | ✅ `8494e64` |
| Step 2b | `runAgentLoop` 抽取（主循环 1583 行，34 依赖 + 34 状态） | ✅ `72b5c59` |
| Step 2c | `deliverGlassesResult` 抽取（下行段 418 行 + 14 依赖 + 5 共享变量搬入，无需 outcome） | 1 个 commit |
| Step 2c | `deliverGlassesResult` 抽取 | 1 个 commit |
| Step 3 | 状态机细分（**先真机验证，观察期结束后再动**） | 待定 |

### ✅ 收束状态（2026-12-05）

- Step 0 → 2c 全部落地，提交链：`0227f37`（bug 清理）→ `0faf3ce`（Step 0）→ `fa4c71c`（Step 1）→ `8494e64`（2a）→ `72b5c59`（2b）→ `a393f22`（2c）。
- 每步均通过 `compileDebugKotlin` + 全量单测（phone-app 2903 / RokidLink 86 绿）+ 契约测试；`sendAiTextViaLink` 由 3486 行降至骨架 + 3 个阶段方法 + `AiMainLoopPure`。
- **当前进入观察期**：真机验证（对话/工具轮/打断/下行到眼镜/会话恢复）至少 2 周，期间发现回归先回滚对应 commit，不叠加修复。
- Step 3（主循环状态机细分）冻结，待观察期无回归后再启动。

每个 commit 单独编译 + 全量单测；目标是把 3486 行降到主体 <600 行 + 4 个 200~700 行的阶段方法 + 若干 object，且**外部调用点零改动**（签名不变）。

---

**一句话**：用项目已验证的 `runSummaryPhase` 模式，先补结构契约测试兜底，再按"纯函数 → 阶段方法 → 状态机"三层逐字搬运；每一刀只搬不改，每刀编译 + 契约测试；共享变量区最后动，状态机观察两周后再说。
