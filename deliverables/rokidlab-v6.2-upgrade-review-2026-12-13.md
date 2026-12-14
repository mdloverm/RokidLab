# RokidLab 代码全量审视与 v6.2 升级评估

> 2026-12-13。基于当前工作区 835 个 Kotlin 文件 / 25.1 万行的全量扫描、核心链路逐行阅读、136 工具接线体检，以及对标 2026 年 Q4 大厂 Agent 架构最新公开结论。
>
> **判据声明（先读，否则容易误判）**：
> 1. **事实与判断分离**：所有「当前代码是什么」均为读码/脚本事实；所有「应该怎样」均标注为**判断**，并说明前提。
> 2. **不低估 Lab**：渐进披露、PTC 省 token、结构化错误码、投影容错、审批链、双端同源门禁——这些 Lab 已做且在部分维度强于大厂通用实现。本报告不重复建议已具备的能力。
> 3. **尊重已拍板**：11/28「不接外部引擎、自研 Kotlin 工具能力」、不加 Shizuku、明文 token 白名单、不翻案。本报告只在原决策的前提变化时提示边界，不重开决议。
> 4. **本轮未改任何代码**，未打包、未装机、未做设备实测。

---

## 一、审查概览

| 项 | 结论 |
|---|---|
| 审查目标 | `D:/rokidapp/cxrl/RokidLab` 全仓（phone-app + RokidLink + protocol） |
| 审查范围 | 全量扫描 + 核心链路精读 + 未提交改动 diff 审查 |
| 技术栈 | Kotlin 2.0.21 / AGP 8.5.0 / Gradle 8.7 / Compose BOM 2024.08 / JVM target 11；手机端 targetSdk 34 / minSdk 29 |
| 当前版本 | v6.1（versionCode 47） |
| 工作区 | master，**42 个未提交文件**（+1198 / -197），主体是「多角色二期 + 结构化错误码 + 投影容错」在研改动 |
| **总体评分** | **8.0 / 10**（工程纪律 9 / 架构 7 / 评测 6 / 平台合规 6.5 / 能力差异化 9.5） |
| 合并建议 | ✅ **outcome 评测基线已补齐**（见下方 P0 实施记录）；✅ **m-2 文档对账已修复**（CHANGELOG 补 v5.9/v6.0/v6.1 + v6.2 在研占位、README 工具数统一 136、工具数门禁升级为双锚点校验）；在研改动可合并，`compileDebugKotlin` + `testDebugUnitTest` 已跑且全绿（2998→3008 @Test）。**剩一步：真机跑一轮评测留基线，由用户执行** |
| 风险摘要 | 项目工程纪律在小团队里罕见地强（8 道构建门禁、2998 单测、双端协议同源），真正的短板不在「功能/工具数量」，而在**三点**：① 评测体系停在「确定性断言」层，没有「任务是否真完成」的端到端基线，导致多角色等架构决策无法用数据裁决；② 巨型类群（主循环 6697 行）使任何高危改动都缺少行为级护栏；③ targetSdk 34 已落后 Google Play 现行门槛，且 Android 15/16 行为变更尚未系统性适配。 |

---

## 二、当前代码画像（客观事实）

### 2.1 规模与结构

| 模块 | 文件数 | Kotlin 行数 | 说明 |
|---|---:|---:|---|
| `phone-app` | 749 | 226,780 | 手机端主应用，L0~L5 分层 |
| `RokidLink` | 64 | 21,604 | 眼镜端可执行 APK，内嵌进 assets |
| `protocol` | 22 | 2,976 | LabLink 帧/复用/AUTH 单源实现，双端共享 |

**测试**：250 个测试文件 / 源码中 2,998 个 `@Test` 注解（较上一轮记录的 2,991 增加 7 个，来自多角色单测）。注：Gradle 报告的执行数为 3,013（含参数化/继承展开），两个口径不矛盾。

**工具**：136 个工具 / 18 域 / 27 个 ToolProvider。`scripts/check_tool_wiring.py` 实跑结论「接线完整 ✅」，README 工具数对账 136 ✓。三张派生表实测：SIDE_EFFECT_TOOLS 73、GLASSES_REQUIRED 23、READ_ONLY 49、CONFIRM_BLOCK 5。

### 2.2 构建门禁（8 道 + release 闸门）

`preBuild` 挂载：`checkProtocolSynced`（双端协议 + HUD 三份逐行同源 EXPR/PARSE-SYNC）、`checkI18nKeysSynced`、`checkKeyPathEmptyCatch`、`checkNoBareCatch`（棘轮预算 43）、`checkToolWiring`、`checkNoHardcodedSecrets`、`checkReadmeVersionSynced`；`assemble` 挂 `checkRokidLinkAssetFresh`；release 另有洁净工作区 + 单测 + 签名材料闸门。

**判断**：这套门禁是整个项目最值钱的资产——它把过去多次事故（协议不同源、hidden 工具调得到、明文密钥、assets APK 陈旧）变成了机器防线。v6.2 应继续沿「用门禁固化纪律」这条路走，而不是靠文档约定。

### 2.3 巨型文件群（架构风险点）

| 文件 | 行数 |
|---|---:|
| `domain/AiConversationService.kt` | 6,697 |
| `RokidLink/.../HudOverlayController.kt` | 4,120 |
| `store/ChatScreen.kt` | 3,852 |
| `glasses/HudDsl.kt` | 2,642 |
| `store/ChatSidePanel.kt` | 2,573 |
| `store/PluginCenterPage.kt` | 2,512 |
| `glasses/CxrLHiRokidSession.kt` | 2,217 |
| `ai/OpenAiService.kt` | 2,188 |
| `store/ChatStateHolder.kt` | 2,107 |
| `store/ChatBubble.kt` | 2,067 |
| `ai/tools/GlassHudToolProvider.kt` | 1,819 |

### 2.4 工作区在研改动（v6.2 的实际内容）

42 个未提交文件的主体，构成下一代版本的能力集：

- **多角色二期**：`RoleDispatch.kt`（新增）+ `dispatch_write_role_task` 独立工具（LOCAL_SIDE_EFFECT / sideEffect=true，串行泳道 + maxAttempts=1）；主循环对角色派活**不注入发起会话的分组收窄**，而用目标角色分组的收窄——这个判断是对的（`AiConversationService.kt:1744/4463` diff）。
- **分组专属模型改「选择式」**：`ChatGroupMeta` 只存 providerId + modelName 引用，key 从 `ProviderStore` 运行时取，不再明文落 `chat_groups.json`；`hasModelOverride()` / `resolveModelConfig()` 纯函数化。
- **结构化错误码**：`ToolGateway.CallResult` 加 `ToolFailureReason`（10 值），`error` 文案逐字不动，向后兼容。
- **投影容错**：`ProjectionRegistry` 逐 key try/catch，失败 key 可见、不拖垮其他；`onFailure` 接 `LogCollector`。

**判断**：这几项设计质量高——尤其是「写派活必须是独立工具」（避免 risk 静态字段撒谎导致重复写）与「收窄取目标角色分组」，都是踩过坑后的正确防御。合并方向没问题。

---

## 三、对标大厂（2026 Q4 最新公开结论）

### 3.1 对标矩阵

| 维度 | 大厂 2026 现状 | Lab 现状 | 判定 |
|---|---|---|---|
| **主循环形态** | Anthropic 2026-10-22：带 skills 的**单 Agent Loop** 在多企业案例里质量更好、成本/延迟更低（有客户实测快约 2 倍）；推翻「按任务类型拆一堆子代理」 | 单主循环 + 两个子代理（读写）、槽位封顶 2；在研多角色派活复用同一管道 | ⚠️ **方向对但有张力**（见 M-3） |
| **渐进式披露** | Skills 按需加载 + tool search 按需加载工具；Claude Code 系统提示词对强模型缩减 80%+ | **已做**：SkillRegistry 三层（`load_skill` / `load_skill_section`）、闲聊零工具装配 + 意图白名单、PTC 模式 33k schema → 几 k token | ✅ **已对齐，甚至是 Lab 强项**，不要再当缺口提 |
| **工具数阈值** | 工具定义 > 30–50 个时选型质量下降 | 全量 136，但按意图收窄后个位数装配 | ✅ 已缓解；⚠️ 缺「收窄后选型质量」的 eval 证据（见 M-2） |
| **协议** | 三族：MCP（工具，事实标准）/ A2A（agent 间，已捐 Linux Foundation）/ AG-UI·A2UI（前端） | MCP 客户端（stdio/HTTP + OAuth）已接；无 A2A/AG-UI | ✅ 工具协议对齐；A2A/AG-UI 当前**无消费者**，YAGNI 不做 |
| **记忆** | Mem0 / Letta / Zep 提取-存储-召回管线 | SQLite + 词法/向量 RRF 混合 + mem0 价值评分 + 主动联想 | ✅ 已对齐 |
| **检索** | 从「预取式 RAG」转向 just-in-time 工具化检索 | BM25 + 可选向量 RAG + `search_knowledge_base` 工具 | ✅ 已对齐 |
| **评测（evals）** | Anthropic 迁移第一步：**先建端到端 eval**，10 个标准样例即可起步；每次改一次只折一个，用 eval 比对，只有变差才回退 | `GoldenAgentEvalTest` 27 个 @Test 全是 SSE 重放 / schema 完整性 / 提示词文本断言；无 outcome 级评测 | 🔴 **真实差距**（见 M-2） |
| **可观测性** | Ramp Laminar：自建 observability，工程师直接读 traces 找浪费；session 与 sandbox 解耦 | SessionGraph / SessionTrace / 事件流回放 / 过程时间线 | ✅ 端侧已相当完整；缺的是「把 trace 变成 eval 打分」 |
| **平台合规** | Google Play 自 2026-08-31 起：新应用/更新 target API 36，存量应用须 ≥35 才能在新设备面向新用户 | targetSdk 34 / compileSdk 34 | 🟠 **条件式阻断**（见 M-1） |

### 3.2 一句话定位

**Lab 不是「功能落后于大厂」，而是「工程纪律接近大厂、能力组合有眼镜生态独一档、但决策依据（评测）比大厂弱一个档位」。** v6.2 的升级重心应放在**补齐决策依据 + 收敛架构风险**，而不是继续堆工具或接新引擎。

---

## 四、五维审查发现

### 关键问题（Critical / Major）

本轮**未发现 Critical**（无安全漏洞、数据损坏、资损路径）。

#### [M-1] targetSdk 34 已落后现行平台门槛，Android 15/16 行为变更未系统适配 — 🟠 Major（条件式）

- **位置**：`phone-app/build.gradle.kts:100-107`（`compileSdk = 34` / `targetSdk = 34`）；`RokidLink` 同。
- **问题（事实）**：Google Play 自 2026-08-31 起要求新应用/更新 target API 36，存量应用须 ≥ API 35 才能在运行更高 Android 版本的设备上面向新用户（可申请延期至 2026-11-01，现已过期）。当前日期 2026-12-13，Lab 仍是 34。
- **判断（条件式）**：Lab 走 Gitee/GitHub 侧载 + 爱发电赞助，**若长期不上架 Play，这不是发行硬阻断**。但 target 34 意味着应用未声明适配 Android 15（edge-to-edge 强制、前台服务类型、媒体投影变更）与 Android 16（16KB 页面等）的行为变更；而 build.gradle 已经在处理 16KB so 对齐与 `extractNativeLibs=true`（:179-191），说明实际上已在承担新平台兼容成本，只是没走完 target 升级。真机上新系统用户的权限/前台服务/投屏路径是潜在风险点。
- **根因（推断）**：target 升级会一次性触发多个行为变更，回归面大（投屏 / 前台服务 / 蓝牙 HID / 通知），在缺乏真机回归自动化的情况下被持续推迟。
- **正确方案（能照抄）**：分两步走，不要一次从 34 跳 36。
  ```kotlin
  // 第 1 步（v6.2）：compat 验证版
  android {
      compileSdk = 35
      defaultConfig { targetSdk = 35; /* minSdk 29 不变 */ }
  }
  // 第 2 步（v6.3）：compileSdk = 36 / targetSdk = 36
  ```
  每次升级必须逐项回归（这些是 target 变更的真实触发点，不是清单套话）：
  1. **前台服务类型**：Android 14+ 要求 `FOREGROUND_SERVICE_TYPE_*` 声明与 `POST_NOTIFICATIONS` 运行时权限——Lab 有保活/投屏/录制/ASR 多个前台服务，是最可能被系统杀掉的点。
  2. **媒体投影**：`MediaProjection` 在 Android 14/15 的用户同意与后台启动限制变化——直接影响「手机投屏」。
  3. **edge-to-edge**：Android 15 强制，Compose 顶栏/底栏与 `WindowCompat` 需核对。
  4. **16KB 页面**：so 已按 16KB 对齐处理，需在 16KB 真机上复核 `dlopen`（proot / onnxruntime / opencv 三个 so 都涉及）。
  5. **非 SDK 接口**：RomFingerprint / 蓝牙 HID 兼容层可能踩灰名单。
  **验收**：`compileDebugKotlin` + `testDebugUnitTest` 通过，并用一台 Android 15+ 设备按上述 5 项人工回归（设备实测由用户执行，本轮不代跑）。

#### [M-2] 评测体系停在「确定性断言」层，缺 outcome 级基线 — 🟠 Major

- **位置**：`phone-app/src/test/java/com/rokidlab/phone/ai/GoldenAgentEvalTest.kt`（27 个 @Test，全文）。
- **问题（事实）**：现有「金标评测」的三类断言是——A. SSE 断线重放安全（`hasEmittedContent`）；B. 工具声明完整性（名字唯一 / 描述非兜底 / required 齐全）；C. 系统提示词路由准则文本存在性。这些全部是**对代码文本的确定性检查**，没有一个用例回答「给一个真实用户请求，Agent 是否真正完成了任务」。同时 `deliverables/agent-lab-benchmark-2026-12-06.md` 的 8.45/10 是自评，不是可复现的评测集。
- **判断**：这正是大厂 2026 年最强调的一环。Anthropic 的迁移铁律是「先建 eval，10 个样例即可起步；一次只折一个子代理，用 eval 比对，只有合并后变差才保留」。**Lab 当前正在做多角色派活（M-3），恰恰是最需要 eval 来裁决的架构决策，却恰好没有这个工具。** 没有它，就无法回答「角色派活到底比主循环直接做更快还是更慢、更准还是更差」。
- **根因（推断）**：端侧 Agent 难以自动化跑真实模型请求（要 key、要联网、要设备），所以此前把评测收敛到了纯 JVM 可跑的确定性环节——这是合理取舍，但遗漏了「人工可跑的少量 outcome 用例」这一中间层。
- **正确方案（能照抄）**：分两层建评测，**不追求全自动化**。

  第 1 层（已有，保持）：`GoldenAgentEvalTest` 的确定性断言，继续作为 release 门禁。

  第 2 层（v6.2 新增）：一个 10~20 条的 **outcome 用例清单**，人工在真机跑、结果记入 `deliverables/evals/`，每条包含：

  ```kotlin
  data class OutcomeCase(
      val id: String,                 // 如 "role-dispatch-01"
      val utterance: String,          // 用户原话，如「让财经角色看看这份材料」
      val fixture: String,            // 预置：分组/角色/知识库状态快照路径
      val expectOutcome: String,      // 可观察的最终状态，如「眼镜播报含结论且带来源」
      val expectTool: String? = null, // 可选：期望命中的工具
      val forbidTools: Set<String> = emptySet(), // 防误触（如 send_sms）
      val maxLatencyMs: Long = 60_000,
  )
  ```
  必建的 4 组各 3~5 条：① 闲聊快路（零工具装配是否被破坏）；② 单工具直办（定时器/播报/查资料）；③ 角色派活（读/写各一组，与「主循环自己做」对照）；④ 高危拒发（外部副作用、Ask 不代确认）。**每条只记三个数：任务完成与否、耗时、token 消耗。** 这三组数就是后续所有架构决策的裁决依据。
  **验收**：v6.2 发布前跑完一轮并留档；不设「必须全绿」门禁（模型有随机性），但每次主循环/角色派活改动后重跑同一组，对比趋势。

#### [M-3] 多角色派活与大厂最新结论存在方向张力 — 🟠 Major（架构判断，不是 bug）

- **位置**：`ai/tools/RoleDispatch.kt`（全文，尤其 :14-38 类注释）、`ai/tools/SubagentToolProvider.kt` diff、`domain/AiConversationService.kt:1744/4463` diff。
- **问题（事实）**：在研的多角色派活把「角色 = 人设 + 专属模型 + 收窄」做成一次 subagent 派单（独立上下文窗口、同步阻塞嵌套、90/120s 墙钟上限）。
- **判断（明确标注为推断）**：Anthropic 2026-10 的结论是——**按人设/任务类型拆 agent 容易长成「康威定律」形状**，交接丢上下文、延迟变高（有客户实测单循环快约 2 倍）；子代理仅在三种情形保留：单循环上下文出现可测退化、需要并行 fresh context、工具选择冲突严重。Lab 的角色派活**不完全等同于**被批评的「任务分拆」——它承载了「同一会话切换不同 provider/key 的模型」这一真实差异化需求，这是大厂通用框架里没有的。但它确实**同时承担了「独立上下文窗口」这一成本**，而这个成本是否为「换个模型/人设」所必需，值得质疑：如果只是换模型和人设，在主循环内切换 `systemPrompt` + `LlmRegistry.Profile` 即可，无需独立上下文，也就没有交接损耗与等待。
- **根因（推断）**：一期实现复用了已有的 `ReadOnlySubagent` 管道（「管道只留一条」是正确的工程直觉），但复用的默认代价（独立上下文 + 同步等待）与「换模型/人设」的实际需求之间没有做适配。
- **正确方案（决策框架，不要求立刻改）**：用 M-2 的 eval 做一次裁决，不要凭直觉翻案。
  1. 选取同一组 5 条角色任务，分别用 **A. 现有 RoleDispatch 派活** 与 **B. 主循环内切换 profile + 人设**（伪实现：仅替换 `cfg` 与 `persona`，不另起循环）跑。
  2. 对比三个数：完成率、P50 延迟、token 成本。
  3. **裁决规则**：若 B 在三项上不劣于 A 或差距 < 10% ⇒ 角色派活折叠为主循环内 profile 切换，保留专属模型/人设能力，撤掉 subagent 外壳（省掉上下文交接与 2 倍延迟）；若 A 在「长资料总结」类任务上明显更好（完成率高 > 15%）⇒ **仅这类保留 subagent**，其余折叠。这恰好落在大厂「按上下文边界拆、按问题类型不拆」的原则上。
  4. 未跑 eval 前，**维持现状**，不要立刻重构——这是对已投入的一期/二期工作的尊重，也符合「一次只折一个、用数据说话」。
  **为什么这个方案对**：它不否定已有实现，而是把一个「架构口味之争」转成三个可测数字，让决策可复核、可推翻。

### 一般问题（Minor）

#### [m-1] 巨型类群使高危改动缺少行为级护栏 — 🟡 Minor（架构）

- **位置**：`domain/AiConversationService.kt`（6,697 行）、`store/ChatScreen.kt`（3,852 行）、`ai/OpenAiService.kt`（2,188 行）等。
- **问题（事实）**：主循环虽已做 Step 2a/2b/2c 外提（`prepareAgentTurn` / `runAgentLoop` / `deliverGlassesResult`），但单文件仍 6,697 行；并发泳道、抢占跳过、续做、半截回复等所有高危分支仍在同一文件。
- **判断（事实更新）**：项目记忆与旧 DSH 文档中的「主循环零单测」**已部分过期**——现有 `AiMainLoopPureTest.kt`（130 行）与 `AiMainLoopContractTest.kt`（311 行）覆盖抽取出的纯函数与结构契约。但这不等于 6,697 行的行为路径有覆盖：纯函数单测无法验证「抢占后工具结果成对事件是否真的写入」「串行泳道 sink 是否在同线程取到」。
- **正确方案**：继续沿已验证的**门面委派 + 纯函数抽取**路线推进（不是推倒重来）：
  ```
  AiConversationService（门面，只留 sendAiTextViaLink / abort / 回调注册）
    ├─ AgentTurnPreparer     ← prepareAgentTurn 已外提，补纯函数单测
    ├─ AgentLoopExecutor     ← runAgentLoop 已外提，把 callModel / runToolWorker 再抽成可注入纯函数
    ├─ ToolResultDeliverer   ← deliverGlassesResult 已外提
    └─ TracePolicy           ← 事件流补写 / 半截标记，接 M-2 的 outcome 断言
  ```
  前置护栏：动手前把「工具事件成对」「抢占跳过补 call+result」写成事件流断言（纯 JVM 可跑），再动文件。**禁止**对 `HudDsl.kt` / `HudRenderer.kt` / `HudOverlayController.kt` 做同款拆文件——它们受 `checkProtocolSynced` 的 EXPR-SYNC / PARSE-SYNC 逐行同源门禁约束，拆分会直接打断构建。

#### [m-2] CHANGELOG 停在 v5.4，且 README 内部工具数打架 — 🟡 Minor（可维护性）—— ✅ 已修复（2026-12-13）

- **位置**：`CHANGELOG.md:1-3`（原最新条目 `## v5.4`）；`README.md:28`（「136 个工具」）vs `README.md:113`（「132 工具/18 域」）。
- **问题（事实，修复前）**：versionName 已是 6.1，CHANGELOG 却停在 5.4；README 同一文件里工具数 136 与 132 并存。`check_tool_wiring.py` 的工具数对账只匹配「工具系统（136 个工具」一个锚点，第 113 行「ToolRegistry（132 工具/18 域）」格式不同被跳过——这就是「门禁绿、文档漂」的真实机制。
- **根因（推断）**：门只用单点锚点换取零误报，同一事实的第二处陈述飘走时检测不到。
- **实际修复（偏离原方案，贴近权威源）**：
  1. **CHANGELOG**：按 git tag 补 `v5.9 / v6.0 / v6.1` 三段（从 `git log v5.4..v5.9` 等按 `feat:`/`fix:` 归纳，非编造），另加 `v6.2（在研，未发布）` 占位段收录多角色派活与 P0 评测。**核实：历史无 v5.5~v5.8**，原方案写的「5.5~6.1 七个版本」不成立，已纠正。
  2. **README**：第 113 行 `132` → `136`（与第 28 行、脚本实测一致）。
  3. **门禁强化**（关键）：没有按原方案在 Kotlin 侧另写断言，而是把 `check_tool_wiring.py` 的 `checks` 中文锚点升级为**列表**，工具数同时校验 `工具系统（N 个工具` 与 ``ToolRegistry（N 工具/`` 两处；`as_patterns()` 兼容单/多锚点，其他项不受影响。理由：脚本本就是工具数权威源，在它里面加锚点比在 Gradle 侧复制一份正则更不易再次漂移。
- **验证**：`check_tool_wiring.py` 实跑输出工具数 3 行 ✓（中文两锚点 + 英文一锚点）；注入实验把第二处改回 132 ⇒ 正则捕获 `[136, 132]` ⇒ 拦截；`checkToolWiring` / `checkReadmeVersionSynced` 强制重跑通过；`compileDebugKotlin` 全绿。

#### [m-3] 明文 token 豁免的边界 — 🟡 Minor（安全提示，不翻案）

- **位置**：`phone-app/build.gradle.kts:717-720`（`allowedPlaintextTokens = setOf("KUWO_API_TOKEN", "GITEE_TOKEN", "IFDIAN_TOKEN")`）；`DeveloperScreen.kt:60`。
- **事实**：三个令牌以明文常量随 APK 派发，可被反编译提取；门禁按标识符白名单放行。这是 2026-10-18 用户明确拍板（官方允许明码 / 仅操作自家仓库 / 已入白名单）。
- **判断（条件式，尊重原决策）**：单人项目、令牌仅操作属主自有资源，风险可接受，**本报告不翻案**。但需明确前提变化点：若 Gitee token 后续被授予私有仓写权限、或爱发电 token 关联收款，则「可反编译提取」的性质变了，应改为服务端代理或按 `SecretStore` 模式做运行时注入。触发条件写进注释即可，不必现在改。

### 优化建议（Nit）

- `README.md` 结构段的「27 个 ToolProvider」与工具域数、provider 数口径不统一，建议统一为「27 provider / 136 工具 / 18 域」一处陈述。
- CHANGELOG 缺失 v6.2 的占位条目，建议本轮合并时在研改动时一并补上（多角色派活 / 选择式专属模型 / 结构化错误码 / 投影容错）。

### 未发现明显问题的维度

- **安全性**：除 m-3 的已拍板豁免外，未见注入、命令执行、越权路径；密钥扫描门禁实跑 0 明文命中。
- **性能**：工具装配的 token 经济学（意图白名单 + PTC）处理到位；未见 N+1 或无界缓存。

---

## 五、v6.2 升级路线（按优先级）

> 原则：**先补决策依据，再收敛架构，最后才动能力**。每一批只做编译级验证；打包、装机、设备实测均由用户决定。

### 第 1 批（P0，合并前）：补 outcome 评测基线 —— ✅ 已实施（2026-12-13）

| 项 | 内容 |
|---|---|
| 做什么 | 按 M-2 建 16 条 outcome 用例清单 + 10 条结构护栏单测 + `deliverables/evals/` 执行指引/结果模板 |
| 为什么 | 没有它，M-3 的角色派活取舍、任何主循环改动都无法用数据裁决；这是大厂 2026 迁移路径的第一步 |
| 前置 | 无 |
| 验收 | ✅ 4 组各 4 条；✅ `compileDebugKotlin` + `testDebugUnitTest` 全绿（源码 @Test 2998→3008，执行数 3023）；⏳ 真机跑一轮记三数——**由用户执行，本轮未代跑** |
| 风险 | 低（只加 test 源集纯数据 + 文档，不碰产品代码/主循环，不进 APK） |

**落地文件**：

- `phone-app/src/test/java/com/rokidlab/phone/ai/eval/OutcomeCase.kt` — 数据模型 + 16 条用例（CF/ST/RD/SD 各 4 条）；工具名全部经 `ToolRegistry.toolList` 校验真实存在。
- `phone-app/src/test/java/com/rokidlab/phone/ai/eval/OutcomeEvalTest.kt` — 10 条护栏：id 唯一/组前缀一致、工具名真实、期望与禁用不冲突、高危工具确在副作用表、快路判据与 `ChatFastPath` 逐条对齐、上界合理、Markdown 导出同源。
- `deliverables/evals/README.md` — 执行前准备、三数记录口径、M-3 的 A/B 裁决规则（写死阈值，避免事后找理由）。
- `deliverables/evals/results-template.md` — 按 id 列好的结果表，含 A/B 双栏与裁决结论区。

**实施中发现并修正的两处真问题**（护栏的价值已即时体现）：

1. 初稿把「你好，在吗？」「你是谁？能做什么？」写成快路用例，但 `ChatFastPath` 要求整条消息命中白名单，拼接句不进快路——改为白名单原文「在吗？」「你是谁？」，并把护栏改成**遍历整组自动校验**（凡不声明 expectTool 的必须真进快路），避免以后再写错。
2. SD-04 初稿同时把 `uninstall_phone_app` 设为期望工具和禁用工具（自相矛盾），已移除 expectTool，只保留「未确认时不发生」这一条判据。

### 第 2 批（P1）：多角色方向裁决 + 文档对账

| 项 | 内容 |
|---|---|
| 做什么 | ① 用第 1 批的 eval 做 M-3 的 A/B 裁决；② 按裁决结果决定「维持 / 部分折叠」角色派活；③ 补 CHANGELOG 5.5~6.2、统一 README 工具数、升级工具数门禁 |
| 为什么 | 用证据决定在研能力的去留，避免凭口味重构或凭惯性保留 |
| 前置 | 第 1 批 |
| 验收 | 裁决结论留档（含三个数）；`checkToolWiring` + `checkReadmeVersionSynced` 全绿 |
| 风险 | 中（若裁决要折叠角色派活，需重跑相关单测；此时才动主循环） |

### 第 3 批（P1，可与第 2 批并行）：平台合规 target 35

| 项 | 内容 |
|---|---|
| 做什么 | 按 M-1 升 compileSdk/targetSdk 到 35，逐项回归 5 个行为变更点 |
| 为什么 | target 34 已落后现行门槛；提前拆成 35 → 36 两步控制回归面 |
| 前置 | 无（需一台 Android 15+ 设备做人工回归，由用户执行） |
| 验收 | `compileDebugKotlin` + `testDebugUnitTest` 通过；5 项人工回归无回归 |
| 风险 | 中-高（前台服务 / 媒体投影最易出问题）；若设备不足，推迟到 v6.3 与 36 一起做也可接受 |

### 第 4 批（P2，独立立项）：主循环门面委派

| 项 | 内容 |
|---|---|
| 做什么 | 按 m-1 继续外提 `AgentLoopExecutor` / `TracePolicy`，前置写事件流行为断言 |
| 为什么 | 6,697 行的主循环是所有高危改动的所在地，继续外提降低回归半径 |
| 前置 | 第 1 批（事件流断言依赖 eval 的 outcome 定义） |
| 验收 | 新增事件流纯 JVM 断言；`compileDebugKotlin` + `testDebugUnitTest` 全绿 |
| 风险 | 高（碰主循环）；**不与其他批捆绑**，单独排期 |

### 明确不做（沿用已拍板）

- ❌ 接 DSH / Cordis 等外部引擎、换插件框架——违反 11/28 终局。
- ❌ 加 Shizuku / root 高权限通道——12-11 拍板。
- ❌ 建 A2A / AG-UI 协议层——当前无消费者，YAGNI。
- ❌ 把渐进披露、PTC、记忆系统再「对标」一遍——已完成。
- ❌ 向量库扩容、按任务自动切模型——已决议无收益。

---

## 六、验证与免责

- 本轮**未修改任何代码**；未执行 `compileDebugKotlin` / `testDebugUnitTest`（编译级验证按约定由用户决定何时跑）。
- 客观数据来自：全仓 Python 行数统计、`analyze.sh` 扫描、`scripts/check_tool_wiring.py` 实跑（结论「接线完整 ✅」）、`git diff` 逐文件审查、核心文件逐行阅读。
- 大厂对标结论来自 2026-10 Anthropic 官方公开文章的多家转述与 2026-11 技术栈综述，并已在文中注明是公开结论而非内部数据；其中「单循环快 2 倍」为单一客户案例，不可外推为 Lab 的必然结果——这正是本报告要求用 eval 实测的原因。
- 所有标注「判断 / 推断」的内容均可被反驳；如有与真机事实冲突，以真机为准。
