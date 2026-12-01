# DSH → Lab 完整对照评估（2026-11-29）

> 边界：这是**借鉴判据与代码模式**的评估，**不是重新接 DSH 桥**（11/28 停融合终局不变）。
> 本地代码快照两份：`C:\Users\Administrator\workbuddy-to-dsh`（桥/插件/控制台）、
> `D:\dsh-src`（宿主核心 16 文件：agent-loop/tools/interaction/compaction/guard/llm-retry/scope/session）。
> 本次只读，未改任何 Lab 代码。

---

## 0. 两个必须先说的纠偏（与预期相反）

**纠偏①：本地这两份代码里，没有你印象中的那些"富 UI 卡片"。**

| 你以为能抄的 | 本地代码实际是什么 |
|---|---|
| 过程卡片（工具调用参数/结果/耗时/折叠） | `dsh-src` 只有**数据事件**（`tool/call` + `tool/result`），UI 在 DSH 宿主里、本地无源码 |
| 对话卡片（markdown/代码/图片/链接卡） | 插件控制台是**纯文本气泡**（`white-space:pre-wrap` + `textContent`），全域无 react-markdown / `dangerouslySetInnerHTML` |
| 选择卡片 / 审批卡 | `dsh-src/interaction/user-approval.ts` 是**后端 approval seam**：只有 `reason/displayReason`，**没有 options 数组、没有 UI 状态机、没有眼镜 TTS** |
| 内置工具卡片 | `tools.mjs` 10 个工具全部 `textTool()` → `{type:'text'}` 纯文本块（`role:'tool'` content 只能是字符串） |

**纠偏②：这几块 Lab 反而明显强于 DSH，不建议反向抄。**

- 选择卡片 `ask_user`：Lab 有 2~6 项 / 多选 / 自由输入 / 120s 超时 / 眼镜 TTS；DSH 快照里没有。
- 确认卡片：Lab 有眼镜+手机双通道、`PROCEED/BLOCK` 分流、写前日志、cbId 去重；DSH 只有四态 outcome 且一律 fail-closed。
- 过程卡片 UI：Lab 有 10 类 AgentStep / 5 态 / 锚点制 / 命令卡 / 着色 diff / 产物芯片；DSH 只有"渲染意图"声明。
- 对话卡片：Lab 有零依赖 markdown、5 种可运行代码卡、公式/Mermaid/echarts、事件流回溯；DSH 控制台是纯文本。

**真正值得抄的是 DSH 的"数据契约 + AI 状态机 + 工具流水线"，不是它的 UI 长相。**

---

## 1. 逐块对照总表

| 块 | DSH 怎么做 | Lab 现状 | 判定 |
|---|---|---|---|
| 过程卡片 | `tool/call`+`tool/result` 事件，`sourceEventSeqs` 配对，`presentCall/presentResult/presentationMeta` 由工具声明卡片意图 | `AgentStep` 10 类/5 态、锚点制、命令卡/diff/产物芯片；但参数可见性靠**硬编码白名单** | **Lab UI 强 / DSH 契约强** |
| 对话卡片 | 纯文本气泡 + 五态文案 + 跟底≤48px + 思考只显字数徽章 + 元信息不猜 0 | markdown/代码运行/富媒体全支持；五态靠多信号拼、气泡内不显「（半截）」、反馈入口已删 | **Lab 渲染强 / DSH 状态纪律强** |
| 内置工具 | 五段流水线 + 单调 guard + scope restriction 交集 + output schema 强校验 + 并行有界池 | 125 工具/27 provider、ApprovalGate 10 guard、ToolGateway cbId 去重；无统一 waterfall、无运行时输出校验 | **DSH 契约强 / Lab 规模与护栏强** |
| 选择/审批卡 | 后端 seam，无选项 UI | ask_user 全链路 + 双通道审批 + 可恢复 | **Lab 完胜** |
| AI 核心 | 流完整性、tool_use 状态机、会话指纹、错误分类、历史自愈、8 段压缩 checkpoint | `SseStreamAccumulator` 健全但流内 error 帧缺；`TokenMeter` 真实 BPE；无 conversation_id | **DSH 多处领先** |

---

## 2. 过程卡片：抄数据契约，不抄 UI

### DSH 的机制（值得抄）
- **事件配对**：`tools/tool-calls.ts:269-290` `appendToolResult()` 用 `sourceEventSeqs:[callSeq]` 把结果→调用可回放配对；`meta` 工具私有展示载荷随 `tool/result` 持久化 → 重放时由工具**重建卡片**，UI 侧不用写死工具名。
- **abort 补合成结果**：`:238-243,250-260` 给所有未启动调用补 `ABORTED_BEFORE_DISPATCH`，保证回放时"每个 call 都有 result"，不留半截会话。
- **有序提交 + 动态屏障**：`:122-247` 有界滚动池（默认 10），`commitReady()` 只提交**连续 model-order 槽位**；`fillPool()` 每次启动后重读 mode，parallel 组内遇 exclusive 立刻 break；结果严格按模型顺序落盘。
- **非法参数原样保留**：`:105-111` 空串→`{}`，非法 JSON 保留字符串不吞不改写成 `{}`。

### Lab 现状
`AgentStep.kt:155-270`（10 类 Kind / 5 态 State）、`ChatBubble.kt:434-887`（TraceBlock/TraceStepRow/CommandStepCard/DiffBlock）、锚点制 `ChatStateHolder.kt:100-122`、跨轮 `upsertDetachedTrace`。UI 体验远超 DSH。

**缺口**：`AgentStep.kt:592-625` 用 `COMMAND_TOOLS`/`CONTENT_TOOLS` 等硬编码白名单决定"哪些参数不进过程卡"，新增工具漏登记就漏显示（注释自己承认）。

### 结论
抄 **`presentCall/presentResult/presentationMeta` 的声明式卡片契约**：让工具自己声明 pending/completed 渲染意图，替代白名单。Lab 的 Compose UI 不用动，只换"过程卡该显示什么"的数据来源。

---

## 3. 对话卡片：抄状态纪律，不抄渲染

### DSH 五态（`ChatPlaygroundPanel.tsx:201-204,258-335`）
等待首字（meta='等待首字节…'）→生成中（逐 token + 方块光标 + 停止键）→完成（复制按钮 + `输入x/输出y · 扣分z · Ns`）→手动停止（**保留已生成内容**、不猜 token/扣分）→失败（红行、无复制、原文不回填输入框）。

### 可直接抄的纪律
1. **跟底仅在距底 ≤48px**（`TSX:167-176`；`client.js:9796-9801`）——Lab 已有 `followRevision` + 手势改写 `pinnedToBottom`，机制等价，不必重做。
2. **思考只显示字符数徽章，不入历史**（`TSX:648-653`；`client.js:9811-9813`）——Lab 有思考全文展开，信息更足；但应确保 reasoning 不回灌模型。
3. **元信息不猜 0**：上游未回报扣分写 `—（上游未回报）`（`index.html:8972-8986`）；`credits:null` 被 `Number(null)===0` 显示成"免费"是自相矛盾的 bug（`client.js:9981-9990`）。Lab `usageCostText` 已"全空显示用量未知"，同构。
4. **失败/空回答回滚历史、保留部分输出**（`TSX:278,315-326`）——Lab 有 `partial` + `TurnEndReason`，但**气泡内不显「（半截）」**（只在诊断弹层），可补一个轻量标记。
5. **中文输入法 Enter 保护 + 发送闸门**（`client.js:10054-10062,9751`）——手机端同样需要。
6. **反馈入口**：Lab 的 `ChatMsg.feedback` + JSONL `fb` 持久化 + `setFeedback` 全在，只缺 UI 入口——成本极低的补齐项。

### 不适用
纯文本气泡样式、i18n `data-i18n-skip` 机制、桌面日志抽屉、hover intent、View Transitions。

---

## 4. 内置工具：DSH 契约领先，抄五段流水线

### DSH 强项（按价值排序）
1. **五段执行流水线**（`tools/index.ts:1501-1722`）：`prepare → dispatch → finalize → finish → notify`，任何 listener 失败归一化为 `isError` 结果不外泄；`notifyResult()` 逐个 try/catch + 深冻结后交观察者。Lab 的 `ApprovalGate.compose()` / `ToolGateway` / 过程卡三处各写一遍口径。
2. **`isConcurrencySafe` fail-closed 分类**（`:1311-1320`）：只有严格 `=== true` 才 parallel；未知/隐藏/抛错/参数非法全部 exclusive。Lab 双泳道按"有无副作用"静态二分，无运行时重分类。
3. **输出 schema 强校验 vs replay 软校验分离**（`schema.ts:597-630`；`tools/index.ts:1840-1870`）：成功返回值必须命中 `output.schema`，否则 `INVALID_TOOL_OUTPUT`；presenters 在历史重放上软失败降级、**永不抛**（注释明确"display-only 且可能在旧 schema 重放上执行"）。Lab `ToolSchemaValidator` 只校验声明形状、不校验运行时输出。
4. **PTC 模式**（`tools/index.ts:671-695,879-936`）：整组工具编成 TS/Python SDK 让模型写 `run_code`；`collapses()` 提示与执行共用同一谓词。**Lab 每轮固定开销约 33k token（120 工具 schema 约 28.6k），PTC 是该量级问题的结构性解法。**
5. **scope restriction 交集 + 自身豁免**（`:1186-1227`）：本 scope 注册的工具豁免过滤，注释记录了"把豁免集误读成全局层导致子工具过滤失效"的事故。
6. **单调 guard**（`:732,1152-1162`）：先全局后 scope 链，任何一条返回 reason 即拒绝，没有 allow 结果——listener 顺序无法翻转拒绝。Lab guard 全序已类似。

### 工具结果展示（DSH 的反面教训）
`tools.mjs` 10 个工具全返回纯文本，根因是 `role:'tool'` content 只能是字符串（`docs/dsh-llm-adapter-contract.md:1023`、`TROUBLESHOOTING.md:642`）。**Compose 无此限制——Lab 可以直接做富卡片，这是优势不是缺口。**

### 提交类工具防重复（值得抄的四层）
1. 工具 description 反复写"同一需求只提交一次"；
2. 错误话术表 `mediaFailureText()`（`tools.mjs:173-237`）：429 submit→"任务可能已创建，先查已有任务"；429 status→"重试查询即可，不要重新提交"；`_KEY_RATE_LIMITED`→"尚未提交、不会计费，可直接重试"；提交 429/5xx **不自动重试**；
3. 桥层幂等键 `Idempotency-Key = sha256(kind|account|raw)` + 10min 窗口 + 并发共享 pending Promise（`bridge:5470-5502`）；
4. UI `setBusy` + `finally` 复位 + inFlight 排队补发。
> 注：tools.mjs 实际**没传**幂等 header——这是 DSH 自己没接上的一环，Lab 抄的时候要接上。Lab 已有 cbId 60s 去重，机制等价，主要补"错误话术表"。

---

## 5. 选择卡片 / 审批：Lab 完胜，只抄三条后端纪律

`dsh-src/interaction/user-approval.ts` 可借鉴的三点（都不是 UI）：
1. **策略持久化**：`ApprovalPolicy` 切换追加 `approval/policy` 事件，折叠取最后一条（`:100-105,243-259`）；Lab `ApprovalGate.audit()` 只写 logcat，策略切换没进模型上下文。
2. **审计对强制 turn 包裹**：`approval/asked` → `approval/decided` 必须在 open turn 内，否则重载时被当崩溃尾垃圾丢弃（`:77-92,217-223`）。
3. **system prompt 缓存前缀**：策略句子放 retained history **之后**（`:160-174`），切换策略不破坏缓存前缀；切换时主动注入一条 user message 告知模型（`:184-195`）。

**不要抄它的 UI**——它没有 UI。Lab 的 `AskUserActivity`（选项/多选/自由输入/眼镜 TTS/超时自关）和 `ToolConfirmActivity`（等宽原文块、双通道、PROCEED/BLOCK）已经更完整。

---

## 6. AI 能力：DSH 确实领先的 8 条（核心）

| # | 机制 | DSH 出处 | Lab 缺口 | 影响 |
|---|---|---|---|---|
| P0-1 | **流完整性当契约**：`parsed===0` 判非 SSE；流内 `error` 帧在 choices 判断**之前**接住；断流发 `error/response.failed` 且**不发**正常结束信号；`EMPTY_RESPONSE` 分类 | `bridge:7910,8841,9013`；`adapter.mjs:316,663,750` | `SseStreamAccumulator` 健全但标准路径未显式处理流内 error 帧 | 半截回答伪装成成功 |
| P0-2 | **并行 tool_use 状态机**：按 index 独立开槽、工具名累加后**延迟 content_block_start 到第一个 arguments 分片**、收尾按 index 升序补 stop、`max-tokens` 丢弃截断的 tool 块 | `bridge:8727-8965`；contract §4.2 | `SseStreamAccumulator` 有 index 拼接，无"名字收齐再 start"/丢弃截断块 | 并行工具 input 变空 |
| P0-3 | **统一错误分类**：`classifyUpstreamFailure` 单一纯函数，一码多义按措辞分（11140 审核/限流/账号；6000 模型级/账号级；6004 有重置 vs 14018 无重置），输出 `{kind,action,retryable,resetAt}` + `x-should-retry:false` + `ERROR_HINTS` | `bridge:7526-7620,7733`；`adapter.mjs:78-153` | 错误归因散落，无单一判据源 | 无脑 2 次重试、提示不可操作 |
| P0-4 | **conversation_id 会话指纹**：`SHA256(first system + first user + model)` 前 32 位，**同时写 header 和 body**；上游拒收则自动关 body 注入重试 | `bridge:5096,7661` | 无（请求体无 conversation_id） | **实测成本差 26 倍、首字 14.8s→5.9s** |
| P1-5 | **多轮历史自愈**：tool_call/result 配对修补、空 assistant 轮剔除、assistant reasoning 剥离（11151）、身份句中和（11128） | `bridge:4845-5065` | 有 InternalMarkerGuard 等，但出站归一化不集中 | 第 N 轮突然 400 难查 |
| P1-6 | **token/缓存量化闭环**：`ceil(ascii/4)+wide`、图片常数 1200、递归认 image/data URL/base64；cachedTokens 取同义字段**最大值**（0 不是 nullish）；喂给客户端自动压缩 | `bridge:8249-8405,8011` | `TokenMeter` 用 cl100k_base 真实 BPE（更准），但图片独立常数与 cachedTokens 三桶语义缺 | 缓存命中不算钱 |
| P1-7 | **8 段结构化压缩 checkpoint + KV cache 前缀复用**：摘要指令作为**最后一条 user** 追加在原会话前缀后；`compactionRetries`/溢出计数生命周期 | `compaction/summarizer.ts:32-67,144-162`；`compaction/index.ts:269-347` | `BasicCompactionEngine` 各取首句截断 60/72 字；LLM 精炼可选且失败静默 | 长会话信息损失 |
| P1-8 | **重试持久化状态 + always 模式**：retry 计数是 session projection，跨步骤稳定；尊重服务端 `Retry-After`，> maxDelay 时 normal 放弃、always 回退本地退避 | `llm-retry.ts:112-145,194-241` | `BackoffPolicy` 进程内计数，明确不抄持久化 | 恢复点后重试额度重置 |

**次优先**：scope 链（`scope/index.ts:158-185`）、busy/tps 事实型选模型信号（`lib/busy.mjs`、`lib/tps.mjs`）、促销 schedule 带时区和过期隐藏（`bridge/promotions.mjs`）、注册/路由并发 hygiene（撞名退避+fallback、单飞、seq 防乱序）。

---

## 7. 落地清单（按优先级，均不动主循环）

**P0（静默错数据 / 多花钱）**
1. `OpenAiService.kt` `SseStreamAccumulator`：流内 `error` 帧提前接住 + `sawDone/finish_reason` 双信号 + 断流不发成功。
2. 同文件：并行 tool_call 按 index 独立槽、名字收齐再 start、max-tokens 丢弃截断块。
3. 新建 `ai/ErrorClassifier.kt`：单一纯函数，一码多义按措辞分，输出动作码 + 是否重试 + 可操作文案。
4. `OpenAiService.kt` + `LlmRegistry.kt`：加 `conversation_id` 指纹（header + body 双写，支持上游拒收降级）。

**P1**
5. `AgentStep.kt`：把参数可见性白名单换成工具声明式 `presentCall/presentResult`（可增量：先给高频 10 个工具加声明）。
6. `ai/llm/`（新）：输出 schema 运行时校验 + presenters 重放软失败分离。
7. `compaction/summarizer`：8 段 checkpoint 模板 + 摘要请求复用原前缀。
8. `ChatBubble.kt`：气泡内半截标记 + 恢复反馈入口（数据通道已有）。

**P2**
9. PTC 模式（大工程，单独评估：33k→几 k token 的结构性解法）。
10. 事实型 busy/tps 信号、促销 schedule、scope 链。

---

## 8. Lab 已强于 DSH —— 不要重复造

选择卡片 ask_user 全链路 · 审批双通道与 PROCEED/BLOCK · 轮次预算与自动续做（DSH 无步数上限）· AgentStep 过程 UI 与锚点制 · `SessionLog` 事件流（DSH 对应文件是 0 字节空文件）· 参数自愈与未知工具纠错（DSH 非法 JSON 原样传）· cbId 幂等去重（DSH 快照无）· 窗口推导压缩预算 + 本地首遍兜底 · 用户可见等待反馈（`onAwaitConfirm`、AWAITING_CONFIRM）· 动态工具集版本化缓存 · 失败降级工程化 · PromptGuardrails/UntrustedContent 注入隔离 · markdown + 5 语言可运行代码卡。

## 9. 明确不适用（桌面/宿主专有）

命令面板 ⌘K · 账号列表拖拽惯性 · hover intent · `registerAdapter`/`emitAdaptersUpdated` cordis 契约 · AtRest 解密 · 本机回环与"凭据不出机器"假设 · DSH 计费控制台语义的积分胶囊 · 一键写 Claude Code/Codex 配置文件 · View Transitions。

## 10. 方法论沉淀（本次新增判据）

- **「逆向/快照里没有的东西不能当成可抄项」**：评估前先确认代码快照的覆盖范围；UI 声称不等于 UI 源码在本地。
- **「数据契约强 ≠ UI 强」**：DSH 强在 tool/call 事件配对与声明式渲染意图，Lab 强在 Compose 卡片与锚点制；对照要分层，别按"谁看着花哨"判断。
- **「声明优于白名单」**：过程卡该显示什么应由工具声明，而非 UI 侧硬编码工具名白名单（新增工具必漏）。
- **「重放路径必须软失败」**：展示层可能在旧 schema 的历史数据上执行，永不抛；执行路径才硬校验。
