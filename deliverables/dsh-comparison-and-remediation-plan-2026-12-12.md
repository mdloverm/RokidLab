# DSH 0.3.0 全量对比总结与 Lab 整改计划

> 2026-12-12。基于对 `deepseek-ai/deepseek-harness` v0.3.0-alpha.1 的**四轮只读调研**（增量更新 → 全仓通读 → 能力层功能 → 工程 hardening），与 RokidLab 现状逐条对照后的完整结论与可执行计划。
>
> **总原则（11/28 拍板）**：学设计、学不变量，**不接引擎**。
>
> **执行状态（2026-12-12 19:2x）**：第 1 批（P0-1 + P0-2）**已实施并通过验证**——
> `compileDebugKotlin` BUILD SUCCESSFUL；`testDebugUnitTest` 2991 测试全绿、0 失败。
> 未打包、未装机、未做设备实测。详见文末 §7。
>
> **第 2 批（P1-1 ~ P1-4）经逐条代码核验：四项均已在 Lab 现有代码中实现，本批无新增改动。**
> 详见文末 §8。

## 0. 判据（先看这个，否则容易抄错）

1. **不重复已决议事项**。昨天 `feature-gap-remediation-plan-2026-12-11.md` §6 已把"真·多模型分工"砍掉（大厂默认是 inherit + effort 优先，Lab 已用 effort 分档 + Ollama 全局槽位覆盖）。⇒ DSH 的 `model-selection.ts` 本轮**列入"已决议不做"**，不再当待办。
2. **不低估 Lab**。Lab 有 248 个测试文件、成熟的长期记忆（SQLite + RRF 混合检索）、分组级 agent 配置、proot 执行层。`ToolGateway` 的 cbId 幂等 + 审批失败撤占位 + finally 置位，`TimerScheduler` 的补跑宽限 + 时区不变式，都比 DSH 对应实现更细。这些**保留不动**。
3. **差距的本质是"类型化 + 可回放 vs 字符串 + 一次性"**，不是功能数量，更不是覆盖率。
4. **风险分层**：`domain/AiConversationService.kt`（主循环）零单测，是所有高危改动的所在地。碰它的条目一律排到最后一批，且必须先补事件流单测护栏。
5. **构建约定**：只做 `compileDebugKotlin` / `testDebugUnitTest` 编译验证；**打包、装机、设备实测一律由用户决定**。

## 1. 四轮对比的完整清单

### 1.1 第一轮：0.3.0 增量里的设计（已讲过）

| 机制 | DSH 做法 | Lab 现状 | 判定 |
|---|---|---|---|
| `consumed-work.ts` | 从事件日志单遍折叠出"这轮活干没干"，区分空轮/取消/未运行/完成；不采样 live state | 中断判据散在主循环，aborted/空轮/半截靠状态位 | **值得抄**（P1） |
| `model-selection.ts` | lastUsed/pending 折叠，切模型 pre-step 插说明消息，effort-only 变化不插 | effort 分档已覆盖实质，官方默认 inherit | ⛔ **已决议不做** |
| `client-ui-sidechat/policy.ts` | systemPrompt section 带退休文本，分支出去时显式撤回 | 分组/会话 systemPrompt 切换有旧指令残留 | **值得抄**（P2） |
| `tool-fs-search/search-core.ts` | exit 2 有结果保留 + incomplete 标记；`SEARCH_*` 机读码；`--no-config` 防注入 | 审计判据②③正是这类问题 | **部分已抄**（机读码见 P0-1；部分结果 Lab 侧对应工具需单独核） |
| settings home-patch / session-data 按 key 折叠 / PTC disableNodeApi | 覆盖与继承分离；一个投影 key 出错不拖垮其他；JS 白名单 | 部分已有 | 工程细节，按需挖 |

### 1.2 第二轮：全仓通读的不变量（已讲过）

- **架构**：Cordis 微内核，万物皆插件；seam = Service Definition + Provider + Consumer；`model-visible means logged`。
- **agent-loop**：Phase 状态机 + wakeRequested 闩锁（disposed 永不闩锁）；`max-tokens` sticky；`ToolCallRecovery` 失败补写 tool/result；`interruptedBlocks()` 保留已交付文本；`returnClaims()`；工具列表变化插 developer/message。
- **tools**：`isConcurrencySafe===true` 才并行，abort drain + 合成结果，BatchSettlement 保序；审批四态 `allowed-once/rejected/cancelled/unavailable` 且 fail-closed。
- **session**：JSONL 当前代 + zstd 历史代 + torn-tail 恢复；v0→v4 迁移链，已提交路径永不改名覆盖删除；projection 按 key 独立折叠。
- **安全**：sandbox 三档强制同一 mode+workspace，无法强制则 `SANDBOX_UNAVAILABLE` 而非裸跑；fs read-before-edit + 版本守卫；subprocess 去环境凭据、argv 直传。
- **postmortem 三条**：单测全绿≠入口对；快照刷新≠正确性审查（`UNKNOWN_TOOL` 必须独立断言）；验替代 server 而非自己的页面。

### 1.3 第三轮：能力层功能（已讲过）

按对 Lab 价值排序：`subagent`+`agent-team`（CAS 任务板、depth 预算）→ `plan-mode` → `goal`+`tool-todo` → `repeat-tool-reminder` → `tool-result-pruner`/`spill`/`image-offload` → `session-reference` → `credentials` → `schedule` → `agent-instructions`。

### 1.4 第四轮：工程 hardening（已讲过）

DSH 更成熟五点：机读错误码、嵌套 deadline 信号隔离、不确定性优先于取消、配置 fail-loud、时间源 coalescing/unref/dispose-join。
Lab 反而更细两点：网关幂等/撤占位/finally 置位；调度器补跑宽限/时区不变式/纯函数可测。

### 1.5 本轮新增：此前四轮未单列、但整改时必须落地的三个细节

这三条是从源码里补读出来、直接影响下面 P0/P1 写法的设计纪律：

1. **机读码必须是双层且可路由**。`ToolTimeoutResult` 同时带 model-facing `content` 和 `error.info.code`，同一 code 既做 deadline 分类又做 structured error，使 replay 和外层 retry 插件能按 code 路由（`packages/guard/timeout-policy/src/index.ts`）。⇒ Lab 若引入 code，不能只加个字符串字段了事，要明确"谁消费它"。
2. **失败路径要"补写"而不是"丢弃"**。DSH 在 step 抛错时用 `ToolCallRecovery` 从事件流补写缺失的 `tool/result`，随原始错误一起抛 `AggregateError`；pruner 裁剪时记录 shadowed node 让 replay 能恢复替换输入。⇒ Lab 的"半截回复/过程卡"整改方向是**补事件、不是清状态**。
3. **提醒类注入必须"有界 + 可重置 + 不阻塞"**。`repeat-tool-reminder` 的预览限 500 字但链 key 用完整 canonical 串（deep key-sort 后比对）；`restartCountAfter` 让观察型工具成功调用重置链；新用户消息清零；从不拒绝合法重复调用。⇒ Lab 若做循环提醒，这四条是防误杀的底线。

## 2. 优先级矩阵

| 编号 | 条目 | 收益 | 成本 | 风险 | 批次 |
|---|---|---|---|---|---|
| P0-1 | `CallResult` 加结构化 `reason` code，保留字符串兼容 | 高 | 低 | 低（纯数据类 + 调用点） | 第 1 批 |
| P0-2 | 投影折叠按 key 独立（一个 key 抛错不拖垮其他） | 高 | 低-中 | 低（新增纯逻辑 + 单测） | 第 1 批 |
| P1-1 | 失败时从事件流补写缺失 tool/result（半截回复治理） | 高 | 中 | 中（碰事件流） | 第 2 批 |
| P1-2 | 中断判据改为从事件流折叠，不采样 live state | 高 | 中 | 中（碰主循环判据） | 第 2 批 |
| P1-3 | 工具结果超预算 head/marker/tail 裁剪，原文留日志 | 中-高 | 中 | 中（碰压缩链） | 第 2 批 |
| P1-4 | repeat-tool-reminder（有界、可重置、建议型） | 中 | 中 | 中（碰主循环注入点） | 第 2 批 |
| P2-1 | systemPrompt 条件段 + 显式退休文本 | 中 | 中 | 中（改给模型看的文本，须走 D45） | 第 3 批 |
| P2-2 | subagent + 任务板（CAS 领任务、依赖未完不可领） | 高（唯一补结构性缺口） | 高 | 高（新子系统） | 第 4 批，单独决策 |
| P2-3 | plan-mode / goal / tool-todo | 中 | 中 | 中 | 第 4 批，按需 |
| P2-4 | credentials（key 名引用 + 热轮换） | 中 | 中 | 低 | 第 3 批 |
| ⛔ | model-selection 按任务切模型 | — | — | — | 已决议不做（见 §0.1） |
| ⛔ | 接 DSH 引擎 / 换 Cordis 插件框架 / 端侧 UI 长相 | — | — | — | 违反 11/28 终局 |

## 3. 逐条整改方案

### P0-1　`CallResult` 结构化错误码

**落点**：`phone-app/src/main/java/com/rokidlab/phone/ai/ToolGateway.kt:167` 的 `data class CallResult(ok, name, result, error)` 及全部 `CallResult(false, ...)` 调用点（约 8 处：324/344/419/452/456/463/476 行等）。

**改法**：
- 新增 `enum class ToolFailureReason { DISABLED, UNKNOWN_TOOL, NOT_ALLOWED, DENIED, CONCURRENT, TIMEOUT, RESULT_TOO_LARGE, INVALID_ARGUMENTS, EXECUTION_FAILED }`，字段 `val reason: ToolFailureReason? = null` 加在 `CallResult` 上，`error` 保留原样给人读。
- `toJson()` 增加 `reason` 键（仅非空时写），页面侧旧逻辑读 `error` 不受影响 ⇒ **向后兼容**。
- 明确消费者：写进注释与单测——`reason` 供 AIUI 页面/日志诊断做分支，`error` 只给人看，**不得用 `error` 字符串做逻辑判断**。
- `Precheck.Reject` 当前返回自由文本（`PageScope.rejectReason`），让它同时带 reason，不要在外面再 parse 字符串。

**验收**：新增 JVM 纯函数单测，逐个 reason 断言 `toJson()` 输出；反向断言"改错 reason 则 exit=1"式门禁可选。

### P0-2　投影按 key 独立折叠

**落点**：`phone-app/src/main/java/com/rokidlab/phone/ai/ProjectionRegistry.kt`（已定位），配合 `AgentStep.kt` 的 key 约定（`tool:<call_id>` / `think:<round>` / `kb:auto`）。

**改法**：
- 每个投影 key 单独 try/catch，某 key 抛错只标记该 key 为 failed 并保留可诊断原因，其余 key 继续折叠；late registration 能从日志前缀补折叠。
- **注意**：这与"故障可见"不冲突——失败 key 要在过程面板可见，不能静默吞掉。

**验收**：单测造一个必抛异常的投影 key，断言其它 key 的折叠结果完整、失败 key 可见。

### P1-1　失败时补写 tool/result（半截回复治理）

**落点**：`domain/AiConversationService.kt`（主循环）+ 事件流写入层。

**改法**：step 抛错时，检查事件流里该 tool call 是否缺 result；缺则从已有事件补写一条 result，并把原始错误随聚合异常带出。**不清理已完成步骤的状态**——这正对"半截回复"应打标记而非清空。

**前置**：先补事件流单测护栏（主循环零单测是已知高危）。

### P1-2　中断判据从事件流折叠

**落点**：`domain/AiConversationService.kt` + `AgentStep.kt` 的 state。

**改法**：引入一个纯函数 `foldTurnDisposition(events)`，返回 `EMPTY / CANCELED / ABORTED / INTERRUPTED_PARTIAL / COMPLETED`；判据只读事件日志，不读 live 状态位。取消来源不同但读同一份日志。半截回复用 `interrupted:true` 标记保留已交付文本。

**验收**：纯函数单测覆盖五种 turn/end 形状相同的场景。

### P1-3　工具结果裁剪

**落点**：`phone-app/src/main/java/com/rokidlab/phone/ai/compaction/CompactionPolicy.kt`（已读，token 口径）+ 压缩引擎。

**改法**：超预算 tool result 压成 head + `… middle pruned …` + tail，**原文留 session log** 供精确回放；裁剪不调模型；token meter 判是否解压压力。注意与现有 `maxTokens`/`forWindow` 双向推导共存，别退回字符口径。

### P1-4　循环工具提醒

**落点**：主循环 pre-step 注入点。

**改法**：严格照 §1.5.3 四条纪律——deep key-sort 规范化参数做链 key；3/5/8 渐进提醒；观察型工具成功调用重置链；新用户消息清零；**建议型、从不阻塞**。

### P2-1 / P2-4 / P2-2 / P2-3

- **P2-1** systemPrompt 退休文本：改"给模型看的文本"⇒ **必须走 D45**（事件流加字段同步 5 处）。
- **P2-4** credentials：配置写 key 名不写值；轮换下一请求生效；UI 只报是否设置/来源/可写。
- **P2-2** subagent + 任务板：唯一补"无多角色并发"结构性缺口的一项，**独立决策**，不与前 3 批捆绑。
- **P2-3** plan-mode / goal / todo：等功能真出问题再上。

## 4. 实施顺序

| 批次 | 内容 | 前置 | 验证 |
|---|---|---|---|
| 第 1 批 | P0-1 + P0-2 | 无 | `compileDebugKotlin` + `testDebugUnitTest` |
| 第 2 批 | P1-1 ~ P1-4（先补事件流护栏再动主循环） | 第 1 批 | 同上；主循环改动须逐条过审计判据 |
| 第 3 批 | P2-1 + P2-4 | 第 2 批 | 同上；D45 同步检查 |
| 第 4 批 | P2-2 subagent（单独决策）/ P2-3 按需 | 用户明确拍板 | 单独评估 |

每批完成只报编译/单测结果；**不打包、不装机、不代跑设备实测**。

## 5. 已决议不做（勿再列为待办）

- 按任务自动切模型（`model-selection.ts`）—— 2026-12-11 双边取证后砍掉，effort 分档 + Ollama 槽位已覆盖。
- 接 DSH / Cordis 引擎、换插件框架 —— 违反 11/28 终局。
- AIUI 骨架模板 / 改官方 13 文件 —— D24 禁令。
- 向量库上限抬到 30000 —— 个人库规模收益可忽略。
- HA / CIMD / Tailscale 远程方案 —— 12-12 用户拍板搁置。

## 6. 一句话总结

**先做"类型化错误码"和"投影容错"这两件低风险高收益的纯增量，再动主循环的事件流判据与失败补写；结构性多 agent 能力单独立项，按 11/28 终局自研、不接引擎。**

## 7. 第 1 批实施记录（2026-12-12）

### 7.1 P0-1　`CallResult` 结构化 reason

**实际改动**（`ai/ToolGateway.kt`）：
- 新增 `ToolFailureReason` 枚举（10 个值：DISABLED / EMPTY_NAME / UNKNOWN_TOOL / NOT_ALLOWED / INVALID_ARGUMENTS / DENIED / CONCURRENT / TIMEOUT / RESULT_TOO_LARGE / EXECUTION_FAILED）。
- `CallResult` 加 `reason: ToolFailureReason? = null`，`toJson()` 仅在非空时写 `"reason": <枚举名>`；**`error` 文案逐字未动**，页面按文案分支的逻辑不受影响（向后兼容）。
- `Precheck.Reject` 加 `reason`（默认 UNKNOWN_TOOL 仅为兼容既有测试构造；生产路径全部显式传值，单测反向锁定）。
- 审批拒绝的 reason 走 `denyReasonOf(decision)`，判据是 `ToolDecision.Deny.origin` **类型**而非 reason 文案——复用 Lab 已有的 2026-10-13 审计修成果。
- 所有失败点（disabled / precheck / deny / concurrent / timeout / execution / too-large）都带 reason，无遗漏。

**与计划的偏差**：无。唯一取舍是 reason 枚举值比计划草稿多两个（EMPTY_NAME、INVALID_ARGUMENTS 单列），因为 precheck 的两类失败在语义上确实不同，合并到 UNKNOWN_TOOL 会丢失诊断信息。

### 7.2 P0-2　投影按 key 独立折叠

**实际改动**（`ai/session/ProjectionRegistry.kt` + `ai/dsh/DshStatusProjections.kt`）：
- `Cell` 加粘性 `failure` 字段（对齐官方 0.3.0 `StateCell.failure`）；`drive()` 改为逐 key try/catch，**不再中断后续单元、不再上抛 apply 异常**，返回 `List<Failure>`。
- `Handle.stateOf()` 读失败 cell 时抛回原始异常——失败可见，不拿旧值冒充。
- `restore()` 同样按 key 隔离：某 key 折叠失败只记清单、水位停在失败点之前（下次重试），结构性错误（日志缺口 / usable 行不可用）仍整体抛错。
- `DshStatusDriver` 新增可选 `onFailure` 回调（默认 no-op 不破坏既有调用方），把失败清单报出去；`onRecord`/`coldReplay` 已改为消费返回值。

**与计划的偏差**：原计划写"late registration 能从日志前缀补折叠"——这项**未在本批实现**（`restore` 的冷读路径当前仍不回填 cells，且 Lab 没有对应 prepared-session 概念，是已在类注释中如实声明的既有差异）。本批只做"按 key 独立 + 失败可见"，不产假接口。

### 7.3 验证记录

| 验证项 | 结果 |
|---|---|
| `:phone-app:compileDebugKotlin` | ✅ BUILD SUCCESSFUL（2 warning 为既有代码，非本批引入） |
| `:phone-app:testDebugUnitTest` | ✅ **2991 tests / 0 failures / 0 skipped** |
| 新增用例 | 6 个 reason 单测 + 1 个隔离单测（`unit throw is isolated to its key and later units still advance`）均执行通过 |
| 打包 / 装机 / 设备实测 | 均未做（按用户约定） |

### 7.4 遗留决策

- `onFailure` 在生产装配处目前用默认 no-op——**失败只在内存里可见，未接日志面板**。如需在 App 日志里看到投影失败，下一步要把 `DshStatusDriver` 的构造点接上 `LogCollector`。这不影响正确性（其它 key 已不受拖累），但影响可观测性。
- 第 2 批（P1：主循环事件流判据、失败补写、工具结果裁剪、循环提醒）尚未开始；按计划须先补事件流单测护栏。

## 8. 第 2 批核验记录（2026-12-12 19:2x）—— 四项均已具备，无需改动

用户「做下一批」后逐条读码核验，发现**计划写于调研时，Lab 已在 11 月底～12 月初把这些 DSH 机制全部对齐过**。为避免重复造轮子 / 无谓改动零单测主循环，本批不新增代码。逐条证据：

| 条目 | 计划假设 | 代码实况（文件:行） | 结论 |
|---|---|---|---|
| P1-1 失败补写 tool/result | 待做 | `domain/AiConversationService.kt`：`runToolInTurn` catch 分支补合成 result（:2068-2080）；抢占跳过补 call+result 成对事件（:2375-2379 收尾轮、:4757-4764 串行泳道，注释明写「对齐 DSH appendSkippedToolCall / ABORTED_BEFORE_DISPATCH」）；`AgentTurn.orphanToolCalls()` 检测孤儿 | **已具备**（2026-10-17 审计修） |
| P1-2 中断判据事件流折叠 | 待做、碰主循环 | `ai/session/SessionEvent.kt` `TurnEndReason` 全套 reason + `MAX_TOKENS` sticky（:163-216，注释对齐 DSH agent-loop）；`AgentSessionStore.finishTurn`（:527-573）partial 半截保留 + `INTERRUPTED_PLACEHOLDER`；进程中断加载时补记 TurnEnd(INTERRUPTED)（:221-222）；`truncatedThisTurn` 轮级粘滞位 | **主体已具备**；缺的只是 DSH「从日志事后 fold 出 disposition」的纯函数，但 Lab 是事中决定 reason 并落事件、无事后判据消费者，强加即 §8.1 的「假接口」。真出现 replay 需求再补 |
| P1-3 工具结果 head/marker/tail 裁剪 | 待做 | `ai/ToolOutputCheckpoint.kt`：head 1500 + tail 240 + 截断标记 + 全文存档 + 回读指引，纯 JVM 可测；调用点 `AiConversationService.kt:4885`（主循环统一出口）、`:2020`（PTC spill）、两个 subagent | **已具备**（2026-12-01，比计划更完整：全文落盘 + 模型可回读） |
| P1-4 循环工具提醒 | 待做 | `ai/ToolRepetitionTracker.kt`：fingerprint 做 deep key-sort + 剔除易变字段 + 值宽松化（:83-100）；3/5/8 渐进（:66-81）；`reset()` 跨轮清零（:118）；`isReminderAt` 只三档命中、建议型不阻塞；主循环注入点 `:4950-4989`（Reflect 落盘 + 过程可见 + 拼在 untrusted 包装之外） | **已具备且超计划**（2026-12-01 对齐 DSH repeat-tool-reminder，另多剔除 volatile 字段） |

### 8.1 为什么不停下等确认也要如实记录

计划的每一项都写在「调研时 Lab 尚未实现」的假设上；实际读码发现假设已过期。硬按计划改会造成：重复实现已存在的能力、给零单测主循环制造无谓回归面、产出一个没有消费者的 fold 纯函数（正是 §7 上一轮回答里批判的「假接口」）。按用户长期约定「YAGNI / 别低估 Lab」，选择核验后不改，并把证据留档。

### 8.2 验证

本批**未改任何代码**；工作区中 `DesignComponents.kt` / `ChatHeader.kt` / `ConfirmClearChatDialog.kt` 的改动非本批所为，未触碰。第 1 批的改动与 2991 测试全绿状态保持不变。未编译（无改动无需）、未打包、未装机、未实测。

### 8.3 剩余真实缺口（如需推进请用户点名）

- ~~`onFailure` 生产装配仍是 no-op~~ → **已补（2026-12-12 19:27）**：`store/DshStatusPush.kt` 的构造点接上 `LogCollector.w`（含 throwable）+ `Log.w` 双写；回调在串行执行器线程触发，`LogCollector.record` 自带同步。验证：`compileDebugKotlin` BUILD SUCCESSFUL；`testDebugUnitTest` 2991/0/0。未打包、未装机。
- ~~第 3 批 P2-1（systemPrompt 退休文本）、P2-4（credentials）尚未核验~~ → **已核验（2026-12-12 19:35），两项均无需改动**：
  - **P2-1 问题域不存在，不补**。Lab 的 systemPrompt 是**每轮实时组装**：`buildSystemMessage()` 在请求构造时重建（主循环 3272 行），`AgentTurnContext.combinePrompts` 纯函数合并分组人设 + 会话附加提示词；全仓无任何持久 prompt section 状态（搜 `var.*systemPrompt/cachedPrompt` 零命中，命中的 promptCacheHitTokens 是服务端前缀缓存统计）。DSH 退休文本解决的是「sidechat fork 后 `origin:'side'` 的 prompt section 作为长驻监听器状态在错误作用域继续生效」——Lab 没有 fork、没有 prompt section 监听器，切换分组/改 sessionPrompt 后下一轮直接用新文本，旧文本只在历史 assistant 消息里体现为已发生的回复（物理事实非 bug）。DSH 退休文本的另一半（切模型插「上面的回复由 X 生成」）属 model-selection，12-11 已决议不做。且 Lab 已有对应实践：sessionPrompt 注释明说「追加而非替换 + 优先级语义写进提示词」——正是条件段的正确姿势。与 prepared-session 同判定：无消费者接口。
  - **P2-4 已实现且比 DSH 更符合移动端场景**。DSH 三条语义逐条对：①配置不存明文 → Lab 走 `SecretStore`（AndroidKeyStore AES/GCM，prefs 只存 `enc:v1:` 密文，硬件-backed，安全属性强于 DSH 的 env/进程变量）；②轮换下个请求生效不重启 → `setDeepSeekApiKey` 立即更新内存+落盘，WorkBuddy/Trae OAuth `cachedAccessToken()` 每次请求取刷新后最新值（LlmRegistry 注释明说）；③UI 不暴露值 → `ProviderManagePage.kt` 用 `SkKeyVisualTransformation(masked=!keyFocused)` 遮罩显示、聚焦才可见——比 DSH 的「从不显示」更实用。唯一明文例外 `GITEE_TOKEN`（DeveloperScreen:60）是 **2026-10-18 用户拍板的有意决策**（官方允许明码、仅操作自家仓库、已入 checkNoHardcodedSecrets 白名单、12-06 起服务问题反馈页）——不是缺口，不翻案。
- ~~第 4 批 P2-2（subagent + CAS 任务板）「无多角色并发」缺口判定需重新核实~~ → **已核验（2026-12-12 19:40），调研结论过时，无需改动**：
  - **Lab 已有轻量版多角色并发**：`ai/subagent/`（904 行 + 8 个单测）——`research_subtask`（只读调研，ReadOnlySubagent）+ `execute_subtask`（本机执行，WriteSubagent），2026-10-02 建立、10-06~10-12 持续审计加固。对照 DSH subagent 四要素：①准入 ✅（装配层按风险档摘除外部副作用 + BLOCKED_DOMAINS 摘 shell/screen/research 域 + 执行层双保险再拒 + Ask 一律拒（不代替用户确认，fail-closed）+ 分组工具收窄同源叠加）；②深度预算 ✅（恒为 1，两子代理互摘对方防套娃——比 DSH 的 depth 数字预算更保守，契合手机资源）；③取消语义 ✅（墙上时钟 90s/120s 硬上限 + 轮次预算 4/6、6/8 + 超时带已有结论如实返回；DSH 的「持久化不确定性优先于取消」问题域不存在——Lab 子代理是同步阻塞嵌套调用、无持久状态）；④进度可见 ✅（`sub:` 前缀 AgentStep 内层逐工具上报 RUNNING/终态带结果，比 DSH 对手机场景考虑更细）。并发上限 2（SubagentSlots Semaphore 读写共用，满员不排队由主代理决定重派）。
  - **CAS 任务板：无消费者接口，不补**。DSH 任务板治「多个独立长生命周期 agent 协作分工」（CAS 领任务/依赖门禁/owner 权限）；Lab 子代理是主循环内同步嵌套调用，主代理自己就是协调者（update_plan + 轮次预算承担任务分解），不存在「成员」。真要团队得先有持久多 agent（并发模型请求/token/限流代价，SubagentSlots 注释已论证封顶 2 的理由），当前无场景。
  - 「按任务指派不同模型」：`LlmRegistry.Profile.SUBAGENT` 已是独立档位（超时/思考档位），模型共用与 12-11 已决议砍掉的「多模型分工」同范围，不翻案。
  - **四批核验的统一经验**：判「DSH 机制 Lab 缺不缺」先问**问题域是否成立**——fold 判据（第 2 批）、退休文本（第 3 批）、hydrate（prepared-session）、CAS 任务板（第 4 批）四连，全是「DSH 特有生命周期/状态模型才需要的东西」。DSH 值得抄的防御性纪律（错误类型化/失败补写/裁剪/循环提醒）Lab 在 10 月~12 月初已全部对齐。
