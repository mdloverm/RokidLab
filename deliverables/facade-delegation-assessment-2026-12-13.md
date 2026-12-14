# 主循环门面委派 — 专项评估

> 2026-12-13，代码审查专家视角。回答一个问题：**这项 P2 工作现在值不值得做、难度多大、怎么做才不翻车。**
> 结论先行：**技术上比预估简单（隐式耦合极低），但护栏缺口是真实阻断项——不先补事件流行为断言，拆文件就是制造无护栏重构。建议降级为「有条件的 P2」，不做 P1。**
> ⚠️ **本报告的字段引用统计已被逐行复核修正**：见 `facade-delegation-linereview-2026-12-13.md`。修正点：原「5 种/16 次」把 9 处注释算进去了（真实 7 处代码），且漏报了 `session`（20 处）+ 间接写（`rememberPickedTools` 等）+ `isSuperseded` 闭包。**裁决不变，但风险点更新——以逐行复核版为准。**

---

## 一、评估依据（事实，均来自本轮实读代码）

| 观测 | 数据 | 出处 |
|---|---|---|
| 主循环文件规模 | 6,697 行 | `domain/AiConversationService.kt` |
| 已外提函数 | `prepareAgentTurn` 894 行 / `runAgentLoop` 1,764 行 / `deliverGlassesResult` 454 行 | :2548 / :3548 / :5338 |
| 外提质量 | Deps/State/Outcome 三类容器，逐字段别名 + writeBack 回填；迁移注释声明「行为零变更」 | :3454-3550 |
| **隐式耦合（关键，已修正）** | `runAgentLoop` 直接字段引用仅 **4 种 / 7 处代码**（`pickedToolHistory`3、`pauseRequested`2、`aiScope`1、`aiGenSeq`1；另 9 处是注释）；原「5 种/16 次」口径含注释，已作废 | 逐行复核版 §2.1 |
| 漏报的隐式耦合 | `session` 构造参数 **20 处只读引用**、间接写 3 个方法、`isSuperseded` 闭包（跨线程调用） | 逐行复核版 §2.2-2.4 |
| 其他函数隐式耦合 | `prepareAgentTurn` 3 种/9 次；`deliverGlassesResult` 2 种/2 次；入口 `sendAiTextViaLink` 7 种/12 次（均含注释，未逐行复核） | 脚本统计 |
| 事件流写入点 | `onTrace?.invoke` **42 处**（MARK_COUNTS 计数）；另有全局 `traceSink` 汇聚 4 条入口 | `AiMainLoopContractTest.kt:230`、服务 :612-845 |
| 现有主循环护栏 | `AiMainLoopPureTest` 6 个纯函数测试；`AiMainLoopContractTest` 6 个契约测试（**基于源文件文本锚点与计数**，非行为断言） | 两测试文件 |
| 事件流单测 | `SessionTraceTest` 10 个（测 `AgentStep` 数据结构本身）；`AgentStepTest` / `FailedStepRetryTest` 等 | test 目录扫描 |

### 关键判断 ①：技术难度被高估了

外提函数对类实例字段的隐式依赖**极低**——最大的 `runAgentLoop`（1,764 行）只碰 5 种字段，其中 `aiScope` / `aiSendLock` 是并发基础设施，`pauseRequested` / `aiGenSeq` 是代际抢占状态。这些**都能像现有 Deps 一样显式注入**，没有任何一处是"必须留在宿主类里"的硬约束。

所以"6,697 行拆不动"是错觉：真正剩下的工作是把 `sendAiTextViaLink`（777 行，7 种字段引用）按同样模式再抽 2~3 个函数，然后把 4 个 Deps/State 容器连同函数搬进独立文件，宿主只留门面。**机械劳动为主，非创造性设计。**

### 关键判断 ②：但护栏缺口是真的，而且现有"绿"会骗人

现有 `AiMainLoopContractTest` 的 6 个契约测试**全部是源码文本断言**——数 `isSuperseded` 出现 41 次、`onTrace?.invoke` 42 次、`sendCustomCmd` 106 次，锚点字符串还在不在。这类测试能防"搬家时漏抄一行"，但**完全不能验证行为**：

- "抢占后工具结果成对事件是否真写入"——文本计数不关心 `toolCall`/`toolResult` 是否配对；
- "串行泳道 sink 是否在同线程取到"——文本计数看不出 ThreadLocal 在池线程上失效（这正是 :4732 注释记录的历史事故）；
- `SessionTraceTest` 测的是 `AgentStep` 数据结构，不是主循环是否真的 emit 了正确序列。

**结论：现在的 2,998+ 单测全绿，与主循环行为是否正确，是两件独立的事。** 在这个状态下拆 6,697 行文件 = 在安全网没铺好的时候走钢丝。

### 关键判断 ③：最大风险不是编译，是"语义静默漂移"（逐行复核后已坐实到三条）

这类重构的编译期几乎不会失败（Kotlin 类型系统会兜住 Deps 字段遗漏），危险的是**编译绿但行为变了**。逐行通读后，风险从"泛泛担心字段遗漏"收敛为三条具体的：

1. **`isSuperseded` 闭包不得拍平**：它在 :5926 捕获实时 `aiGenSeq`，被生成线程（:3692/:4770）和工具池提交者线程（:4716 `shouldSkip`）两处调用。若外提时改成 `deps.aiGenSeq` 快照，提交者拿到陈旧代际 → 抢占后仍发射本该跳过的工具 → 补不回 call/result 事件。**唯一真正的跨线程共享读，且藏在闭包里**。
2. **`pickedToolHistory` 必须单例同一性**：4011 `rememberPickedTools`（间接写）、4017/4815 读、4816 `addAll`（直接写）、`residentNames()`（间接读）、入口 `syncPickedHistorySession()`（间接 clear）——五处指向同一 `LinkedHashSet`，拆类时不能各持一份。
3. **ThreadLocal 线程拓扑不能换**：`launchDedicatedLane("ai-turn-worker-${idx}")`（:4745）和 `serialIdx.forEach`（:4758）两条路径原样保留，5 组 ThreadLocal 通道的兜底留在 `runToolWorker.finally`（:4666-4691）。顺手统一成 `aiScope.launch` 会重现"上一个用户画面注入本次对话"。

详见逐行复核报告 `facade-delegation-linereview-2026-12-13.md`（含每处读/写/线程标注）。这三条正是 m-1 说的"高危分支"，也是必须先写行为断言再动文件的原因。

---

## 二、裁决

| 维度 | 评级 | 说明 |
|---|---|---|
| 技术可行性 | 🟢 高 | 隐式耦合低，模式已验证（Step 2a/2b/2c 零行为变更迁移） |
| 收益 | 🟡 中 | 降回归半径、提升可测性；但**不直接改善任何用户可感知指标** |
| 风险 | 🟠 中-高 | 语义静默漂移；现有文本契约测试无法兜底 |
| 前置依赖 | 🔴 硬阻断 | 事件流行为断言（纯 JVM 可跑）必须先落地 |
| 优先级建议 | **有条件的 P2** | 不升 P1；不外溢到 HudDsl 三份同源文件 |

**一句话**：可做，且比想象中好做；但**顺序不能错**——先补行为断言，再拆文件。反过来做，等于把现有 3 个已验证的零差异迁移（2a/2b/2c）积累的信任一次性赌掉。

---

## 三、如果决定做，执行序列（每步可独立验证）

1. **前置护栏（必须先做，独立可验收）**
   - 给 `AgentTurn` 的事件流加纯 JVM 行为断言：工具 call/result 成对、抢占跳过补合成结果、子代理 `runSub` 配对、半截回复标记。
   - 判据：这些断言在**当前未拆分的源码上能跑通**（否则是错误断言），且故意删掉一处 emit 时会红。
2. **Step 3：`sendAiTextViaLink` 剩余段外提**（777 行 → 门面）
   - 按 2a/2b/2c 同款模式：Deps/State 容器 + 逐字段别名 + writeBack + 契约计数基线调整。
   - 判据：`compileDebugKotlin` 绿 + 步骤 1 的行为断言仍绿 + 契约计数按真实增量调整（不手改数字蒙混）。
3. **Step 4：物理拆文件**
   - 4 个 Deps/State 容器连同函数搬入 `ai/loop/` 独立文件；宿主 `AiConversationService` 只留入口 / abort / 回调注册 / 字段别名装配。
   - 判据：同上；额外跑 `checkProtocolSynced`（HudDsl 三份同源禁拆）。
4. **禁区**：`HudDsl.kt` / `HudRenderer.kt` / `HudOverlayController.kt` 不做同款拆分——受 EXPR-SYNC/PARSE-SYNC 逐行同源门禁约束，拆必断构建。

---

## 四、诚实的保留意见

- 本报告未运行主循环行为测试（不存在），也未做真机实测——所有判断基于静态代码阅读与现有测试文本。**如与真机表现冲突，以真机为准。**
- "隐式耦合低"是从字段引用计数推出的；`aiScope` / `aiSendLock` / 专属单线程的**时序语义**是否能在注入后完全保持，必须靠步骤 1 的行为断言 + 真机回归双重确认，不能只靠代码审查签字。
- 收益是工程性的（可维护性/可测性），不是产品性的。若 v6.2 有时间压力，把这项留在 P2 独立排期是合理选择，不是技术债失控。
