# 主循环门面委派 — 逐行通读复核报告

> 2026-12-13。应要求对 `runAgentLoop`（`AiConversationService.kt:3548-5308`，1761 行）**逐行通读**，
> 复核上一版评估里"5 种字段 / 16 次引用"的脚本统计，并对每处共享状态访问标注**读/写**与**线程归属**。
> 结论：**上一版数字有误（16 次里 9 次是注释），真实代码耦合更低，但漏报了 `session`（30 处）和两条间接路径。裁决不变，但风险点换了。**

---

## 一、线程基准（判定"跨线程"的前提）

| 执行体 | 线程 | 依据 |
|---|---|---|
| `runAgentLoop` 主体 | `Dispatchers.IO` 池线程（生成线程） | `launchAiGeneration` → `aiScope.launch { runInterruptible { block() } }`，:592-600 |
| 并行工具泳道 `runToolWorker` | **每条一根专属守护线程** | `launchDedicatedLane("ai-turn-worker-${idx}")`，:540-558 / :4745 |
| 串行工具泳道 `runToolWorker` | 生成线程内联 | `serialIdx.forEach { runToolWorker(idx) }`，:4758-4783 |
| 工具池提交者 | `aiScope.launch`，IO 池**另一根**线程 | :4711，代际取消不波及它 |
| `requestPause()` 写入方 | 调用方线程（UI） | `pauseRequested` 是 `@Volatile`，:6640-6646 |

---

## 二、逐处共享状态访问（代码行，逐条标注）

### 2.1 直接字段引用 —— 真实只有 **7 处**（不是 16 处）

上一版脚本把注释行也算进去了。区分后：

| 行 | 字段 | 读/写 | 线程 | 性质与风险 |
|---|---|---|---|---|
| 3693 | `aiGenSeq` | **读** | 生成线程 | 仅 `Log.i` 打印 `latest=$aiGenSeq`。**不参与判定**（判定走 `isSuperseded()` 闭包），纯观测，外提零风险 |
| 3741 | `pauseRequested` | **读** | 生成线程（轮边界） | `if (pauseRequested)`。`@Volatile` 跨线程读，写入方是 UI 的 `requestPause()` |
| 3742 | `pauseRequested` | **写** | 生成线程 | `= false` 消费位。`@Volatile` 写，UI 侧并发写 true 时存在 check-then-set 竞态（现状即有，非拆分引入） |
| 4017 | `pickedToolHistory` | **读** | 生成线程 | 装配 `routed = wanted + TIER0 + pickedToolHistory`。`LinkedHashSet`，仅生成线程访问 |
| 4711 | `aiScope` | **读** | 生成线程 | 仅用于 `launch(提交者协程)`。作用域对象不被改写，注入一个等价 `CoroutineScope` 即可 |
| 4815 | `pickedToolHistory` | **读** | 生成线程 | `.filter { it !in pickedToolHistory }`，`expand_domain` 去重 |
| 4816 | `pickedToolHistory` | **写** | 生成线程 | `.addAll(markers)`。与 4017 同线程，无锁必要 |

**注释里被误计的 9 处**：`aiSendLock`×2（3691/5014）、`aiScope`×4（4356/4709/4732/4784）、`pickedToolHistory`×2（4010/4804）、`pauseRequested`×1（3736）。全部是解释性文字，不构成耦合。

### 2.2 上一版漏报：`session`（构造参数，**20 处真实代码引用**）

`session` 是主构造参数 `private val session: CxrLHiRokidSession`（:59），**只读**（对象本身不重新赋值）。上一版脚本只扫 `private val/var` 的类体字段，漏掉了构造参数。

| 用途 | 行 | 读/写 | 线程 | 说明 |
|---|---|---|---|---|
| `session.appContext` | 3709/3755/4110/4154/4440/4442/4490/4556/4561/4591/4596/4848/4880/5145/5172/5205/5244/5294 | **读** | 生成线程为主 | 取 Android Context，纯读取 |
| `session.sendTtsToGlass(opener)` | 4319 | **读+调用** | 生成线程 | 开场白播报 |
| `session.appContext as? Activity` + `runOnUiThread{Toast}` | 4322/4324 | **读** | 生成线程切主线程 | 已显式切 UI 线程，拆分时不能丢 `runOnUiThread` |
| `session.appContext` | 4440/4442/4490/4556/4561/4591/4596/4848/4880 | **读** | **可能在并行专属线程** | 这些在 `runToolWorker` 内（:4385-4692），并行泳道跑在专属线程；`appContext` 是线程安全的 Context 读取 |

**判定**：`session` 是只读依赖，注入成本极低（Deps 加一个字段即可）。但它出现在 `runToolWorker` 里，意味着**注入后仍要保持"专属线程执行"这一前提**——不是因为 `session` 本身，而是因为同处的 ThreadLocal 产出（见 2.4）。

### 2.3 上一版漏报：间接写共享状态的类方法（**2 条**）

字段扫描看不到"方法调用改了字段"：

| 行 | 调用 | 实际效果 | 线程 | 风险 |
|---|---|---|---|---|
| 4011 | `rememberPickedTools(wanted)` (:346) | 写 `pickedToolHistory`（`PickedToolHistory.addWithinCap`） | 生成线程 | 与 4816 的 `addAll` **共用同一个集合**，两处写必须指向同一实例，不能各持一份 |
| 4818/4826 | `residentNames()` (:3441) | 读 `pickedToolHistory`（两处） | 生成线程 | 同上，读的必须是 4011/4816 写过的那份 |

> 另：`syncPickedHistorySession()`（:363）在入口段写 `pickedToolHistory.clear()` + `pickedHistorySessionId`，同样必须在拆分后指向同一实例——它不在 `runAgentLoop` 区间内，但在入口外提（Step 3）时会遇到。

### 2.4 闭包捕获（`isSuperseded`）——**最需要小心的一处**

`isSuperseded` 在入口 :5926 定义：

```kotlin
val isSuperseded: () -> Boolean = {
    generation != aiGenSeq || (link != null && session.cxrLink == null)
}
```

它捕获了三个东西：`generation`（局部）、`aiGenSeq`（类 `@Volatile` 字段）、`session`（构造参数）。这个闭包通过 `AgentLoopDeps.isSuperseded` 注入，在 **生成线程**（:3692/:4770）和**工具池提交者线程**（:4716 `shouldSkip`）两处被调用。

**风险**：外提时若把这个闭包"顺手"改成读 `deps.aiGenSeq` 的快照值，提交者协程拿到的就是**陈旧代际**，抢占后仍会发射本该跳过的工具——这正是上一版评估里担心的事，逐行确认后**坐实了**：这是唯一一处真正的跨线程共享读，且它藏在闭包里而非字段引用里。

**正确做法**：保持闭包原样注入（捕获实时 `aiGenSeq`），或显式注入 `() -> aiGenSeq` supplier；**不可**把 `aiGenSeq` 拍平成构造期快照。

---

## 三、ThreadLocal 产出（决定"能否换线程"的硬约束）

`runToolWorker` 内有 4 组"写入与读取必须同线程"的 ThreadLocal 通道：

| 通道 | 写 | 读 | 兜底清理 |
|---|---|---|---|
| `VisionToolProvider.takePendingImage` | 工具执行线程 | :4544（runToolWorker 内，同线程） | :4675 `clearPendingImage` |
| `ReadOnlySubagent` 用户原话 / group scope | 工具执行线程 | 子代理 execute 时 | :4676/:4679 |
| `WriteSubagent.setSubStepSink` | :4478（runToolWorker 内） | 子代理 execute 时 | :4682/:4683 |
| `ShellToolProvider.setLiveOutputSink` | :4509（runToolWorker 内） | Shell 工具执行时 | :4536 |
| `ProducedFileSink` | 工具执行时 | :4547（同线程） | :4686 |

:e4666-4691 的注释已明确：兜底必须挂在 `runToolWorker` 自己的 finally，**不能**挂在泳道 launcher 上——因为串行泳道（`capture_screen` 等）恰好是 launcher 覆盖不到的那条。

**判定**：这是"拆分时不能改变线程拓扑"的硬约束，与 `aiScope` 字段注入无关。只要 `launchDedicatedLane` 和 `serialIdx.forEach` 两条路径原样保留，就没有风险；若顺手把它们统一成 `aiScope.launch`，会重现"上一个用户画面注入本次对话"的事故。

---

## 四、修正后的耦合清单（逐行复核版）

| 类别 | 上一版报告 | 逐行复核后 | 说明 |
|---|---|---|---|
| 直接字段引用 | 5 种 / 16 次 | **4 种 / 7 处代码**（+9 处注释） | `aiSendLock` 实际 0 处代码引用 |
| `session` 构造参数 | 漏报 | **20 处只读引用** | 其中 10 处在 runToolWorker（专属线程） |
| 间接写共享状态 | 漏报 | **3 个方法**（rememberPickedTools / residentNames / syncPickedHistorySession） | 共用 `pickedToolHistory` 实例 |
| 闭包捕获 | 漏报 | **`isSuperseded` 1 个** | 跨线程调用，唯一需防"拍平快照"的点 |
| ThreadLocal 通道 | 提及 1 条 | **5 组** | 全在 runToolWorker，必须保留线程拓扑 |
| companion 常量 | 未计 | **TAG 36 处 + 8 个阈值常量** | 编译期常量，零状态，不构成耦合 |

---

## 五、裁决（维持，但风险点更新）

**维持"有条件 P2"结论**——逐行复核没有推翻可行性判断，反而让难度更低（真耦合更少）。但**最该防的风险从"字段注入遗漏"改成了三条具体的**：

1. **`isSuperseded` 闭包**：不得把 `aiGenSeq` 拍平成快照（跨线程陈旧读 → 抢占后漏发工具事件）；
2. **`pickedToolHistory` 实例同一性**：4011 / 4816 / `residentNames` / `syncPickedHistorySession` 四处必须指向同一个集合，不能因拆分各持一份；
3. **ThreadLocal 线程拓扑**：`launchDedicatedLane` + `serialIdx.forEach` 两条路径原样保留，兜底留在 `runToolWorker.finally`。

`pauseRequested` 的 check-then-set 竞态是**现状已有**问题（UI 写 true / 生成线程写 false，虽 `@Volatile` 但非原子），与本次拆分无关，不建议在重构中顺手改——一次只改一件事。

**前置护栏仍是硬阻断**：现有 `AiMainLoopContractTest` 是文本计数，无法验证上面三条行为。先写纯 JVM 事件流断言（工具成对、抢占补合成结果、ThreadLocal 同线程取），再拆文件。

> **✅ 2026-12-13 更新：执行序列第 1 步已落地**。超代补偿（1c 不变式）已抽为唯一实现
> `AiMainLoopPure.emitSupersededSkipPair` / `supersededSkipResult`（主循环并行池 onSkipped 与串行
> 泳道两条路径改调，行为零变更），行为断言见 `AiMainLoopEventFlowTest`（7 用例）。
> 变异验证双闭环：删 `toolResult` 行 ⇒ 行为断言+函数体契约 2 例红；删串行调用点 ⇒ 调用点契约红
> （第一版契约被"注释掉仍含标记串"绕过，已加 `codeOnly` 剔注释修复——变异验证抓出护栏自身漏洞，
> 这正是"删一处 emit 会红"验收的意义）。`compileDebugKotlin` + 全量单测 3015 @Test（+7）0 失败。
> 拆文件（第 2/3 步）仍待独立排期；本步未动任何行为语义。
>
> **✅ 2026-12-13 更新 2：Step 3（入口剩余段外提）已落地**。生成体内联的四处逻辑按同款模式外提：
> ① codeGen 收敛+文件卡 → `AiMainLoopPure.finalizeCodeGenTurn`（纯函数，appContext 可空使空 map
> 路径 JVM 可测）；② **模型可见文本唯一出口**（标记清洗→sanitize→空串兜底→预算收尾，链序有真机
> 事故背书不得重排）→ `AiMainLoopPure.finalizeTurnReply`（纯函数 + 5 条链序单测；`markerLeakSeenBefore`
> 参数保住"累计泄漏位参与兜底判定"的原语义——外提时差点被拍平成本轮局部值，逐字核对抓住）；③ 终态
> 落账+finish+settle → 成员 `settleTurnOutcome`；④ catch 三分支仪式 → 成员 `handleGenerationException`
> （返回 Boolean 承接 `return@launchAiGeneration` 控制流）。入口 775→628 行。
> 契约测试按其自身规则更新基线并写明理由：`isSuperseded` 41→45、`visionRejectedRef` 10→14
> （闭包捕获→参数传递的合法计数增长，非语义变更）。全量 3026 @Test（+8）/执行 3041/0 失败。
>
> **✅ 2026-12-13 更新 3：Step 4（物理拆文件，宿主只留门面）已落地**。
> 按技能库《Kotlin 巨型类安全拆分法》**策略 B（扩展函数搬运）** 拆出三簇，行为零变更：
>
> | 新文件 | 承载 | 行数 |
> |---|---|---|
> | `AiTurnPreparation.kt` | `prepareAgentTurn` + `AgentTurnPrepareDeps` + `AgentTurnPreparation` | 996 |
> | `AiMainLoopRunner.kt` | `runAgentLoop` + `AgentLoopDeps` + `AgentLoopState` + `AgentLoopOutcome` | 1916 |
> | `AiGlassesDelivery.kt` | `deliverGlassesResult` + `AiReplyDeliverDeps` | 525 |
>
> 宿主 **6723 → 3433 行（-49%）**，只剩入口 `sendAiTextViaLink` + 31 个成员方法（20 internal / 11 private）。
> 三个大函数以 `internal fun AiConversationService.xxx(...)` 形态承载，宿主类内裸调用照旧解析，
> **外部调用点零改动**。
>
> 关键操作纪律与结果：
> - **搬运前先升级护栏**：三条高危护栏从"扫服务单文件"改为"扫全 main 源集"——
>   否则代码搬走、护栏变瞎。升级时立刻抓到一个真实事实：`ApprovalGate.kt:467` 有一处
>   **先于护栏存在**的同文案字面量（审批拒绝路径，语义独立），故字面量护栏口径收窄为
>   "domain 包内除 Pure 外 0 处"，不把既有事实误判成漂移。
> - **逐字保真校验**：三簇函数体与 deps 类逐行比对备份，**唯一差异是声明行**
>   （`private fun x(` → `internal fun AiConversationService.x(`）。绝不顺手重格式化，
>   新文件保留原类体 4 空格缩进（Kotlin 缩进不敏感，dedent 会破坏 raw string 内容风险）。
> - **可见性翻转清单脚本化**（每处断言恰好 1 处）：`session`、`companion object`、
>   `EchoMark`、`TurnExecContext`、`aiGenSeq`、`lastAiReply` + 各簇引用的 private 成员
>   （prepare 11 项 / loop 10 项 / deliver 2 项）。两次踩到 KDoc 提及导致的**误翻**
>   （`launchAiGeneration`），已回退——翻转清单必须只看代码行，不能只按 token 出现判。
> - **嵌套类型跨包必须显式 import**：`TurnExecContext` / `EchoMark` 漏 import 会报
>   Unresolved（扩展函数体内裸类名不在作用域）。
> - **语义审计四件套**：① API 快照 diff 丢失 **0**；② `MARK_COUNTS` 全源集计数**零漂移**
>   （"只搬家不裁切"最强证据）；③ 行数持平（总增 147 行 = 3 个文件头）；④ 自递归扫描 **0 处**。
> - **护栏变红抽查**：拍平 `isSuperseded` 闭包 ⇒ 护栏①精确 1 例红，恢复后全绿。
>
> 契约测试按其自身规则同步（不是删断言）：`AiMainLoopContractTest` 的 4 处声明锚点改读新文件、
> `ANCHORS` 三项改为扩展函数形态、`宿主类成员函数名集合不缩小` 升级为
> **成员函数 ∪ 同包扩展函数**（语义更强：防"搬走后既没留成员又没建扩展 ⇒ 调用点断链"）。
> 全量 `compileDebugKotlin` + `testDebugUnitTest` **BUILD SUCCESSFUL**，3026 @Test / 执行 3041 / **0 失败**。
> 未打包、未装机（按约定）。

---

## 六、诚实边界

- 本次**逐行读了 `:3548-5308` 全部 1761 行**，但 `runToolWorker` 内部调用的 `runToolInTurn`（:2073）、`executeToolWithApproval`（:1617）等**未逐行通读**——它们是独立函数，按"已有护栏"处理，不在本次门面委派范围。
- `session.appContext` 的 20 处引用按"只读且线程安全"判定，依据是 Android Context 的常规语义，未逐处验证具体调用（如 `getString` 在专属线程是否安全——实践中安全，但严格说属于外部依赖行为）。
- 未运行任何测试（行为断言不存在），未真机实测。判断基于静态逐行阅读。
