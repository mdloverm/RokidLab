# RokidLab Agent 能力评估与对标大厂（2026-12-16）

> 目的：回答两个问题——① Lab 现有 Agent 能力处在什么水平；② 对标 2026 年底一线 Agent 框架，差距到底在哪、值不值得追。
> 证据：phone-app 源码快照 + `check_tool_wiring.py` 实跑 + 12-16 工作日志 + Anthropic/Cursor/OpenAI 官方文档联网调研。
> 关系：本报告**取代** `agent-lab-benchmark-2026-12-06.md`（那份对标的是国内企业级平台，坐标系不同，见 §5）。

---

## 0. 一句话结论

**框架层：Lab 已落地大厂分层 harness 六层中的五层（Rules / Skills / Subagents / MCP / 确定性护栏），唯独缺第 6 层「Agent Team 真并发/群聊」；端侧能力和"对抗幻觉"的可信机制甚至严于一线框架。差距不在"缺功能名词"，而在"缺企业级运维层"和"几个高 ROI 的 harness 机制"。2026 年的赢家路线是「删东西 + 给模型目标与边界」，这条 Lab 已经走对了——别再追着加 agent 名词。**

---

## 1. Lab 现有能力盘点（以代码为准）

### 1.1 硬数字

| 指标 | 实测值 | 来源 |
|:---|:---|:---|
| 声明工具 | **136** + 1 个动态 MCP provider | `check_tool_wiring.py` 实跑（接线完整 ✅） |
| 模型供应商 | 31（14 预设 + 自定义/WorkBuddy/Trae 等） | `ProviderCatalog.kt` + wiring 脚本 |
| 工具风险护栏 | **12** 个 ToolGuard，全序 `ToolGuards.default()` | README 对账通过 |
| 副作用工具 | 73 有副作用 / 49 只读准入 / 5 问不到即拒 | wiring 派生表 |
| 内置技能文件 | **107**（aiui-dev 等，渐进披露） | `assets/skills` 实测 |
| 长期记忆 | SQLite + 词法/向量 RRF 混合检索 + mem0 价值评分 | `LongTermMemoryManager.kt`（1231 行） |
| 主循环 | `AiConversationService` 3433 行（编排胶水，策略已抽组件） | 源码 wc |
| 效果核验器 | **33** 个 checker，三态回报（Verified/Unverified/Failed）；覆盖 33/73 副作用工具≈45% | `EffectVerifier.kt` |

### 1.2 六层 harness 落地情况（对标 Anthropic 分层架构）

| 层 | 大厂做法（2026 基线） | Lab 现状 | 判定 |
|:---|:---|:---|:---|
| **① Rules/常驻上下文** | CLAUDE.md + path-scoped rules，`<200 行` | system 按 `has(工具名)` 闸门装配，`buildChatOnlySystemMessage` 闲聊精简档；实测闲聊 1944 字符、代码手册关键词全 N | ✅ 已落地且**有闸门**（12-16 实测翻案：闸门一直工作） |
| **② Skills 渐进披露** | 元数据常驻→SKILL.md 触发加载→资源按需；脚本在沙箱执行仅输出入上下文 | `SkillRegistry` 三级（skillsContext→load_skill→load_skill_section），107 文件，zip 防 zipslip，对话内 install/list/delete，在线同步不重发版 | ✅ 已落地；⚠️ 差异见 §3.1 |
| **③ Subagents 子代理** | 独立上下文窗口、可换模型/工具集、可嵌套最多 5 层 | `ReadOnlySubagent`/`WriteSubagent`，`SubagentSlots` 上限 2、90s 硬超时、同一审批链、ThreadLocal 防串味、双泳道按副作用静态二分 | ✅ 已落地；⚠️ 无嵌套、并发上限 2 |
| **④ MCP 外连** | 延迟加载为默认（工具检索、schema 按需） | URL/stdio + proot+node24 桥 + 一键装 + OAuth；未信任 = BLOCK | ✅ 已落地；⚠️ 工具全量下发，靠 PTC 模式压缩而非 tool-search |
| **⑤ 确定性护栏/Hook** | 模型循环外运行的 shell/HTTP handler，占 0 上下文、绕过压缩、确定性强制（"别改 .env" 写 prompt 是请求，放 hook 才是保证） | ApprovalGate 单入口 + 12 ToolGuard 全序 + 注入隔离（PromptGuardrails/UntrustedContent）+ 敏感信息交还用户 + 四态确认闭环 | 🔶 **半落地**：有强审批护栏，但**无用户可编排的事件型 Hook 层** |
| **⑥ Agent Team 真并发** | 共享任务列表 + agent 间信箱 + lead 编排（实验特性）；或运行时自组织（SQL 表协作） | 多角色派单 `dispatch_role_task`/`dispatch_write_role_task` 已落地；双泳道并行 | ❌ **真缺口**：无群聊/同会话多角色真并发/运行时协作协议 |

### 1.3 Lab 独有的、大厂框架结构性做不到的

- **眼镜联动**：agent 状态常驻 HUD、审批卡上眼镜确认、语音走眼镜麦克风/喇叭、眼镜第一视角截图、桌宠上眼镜。这是 dsh-Go / Claude Code / Cursor / Manus 都不具备的形态。
- **端侧执行闭环**：proot Ubuntu 24.04 arm64 + PTC 模式（33k schema→几 k token）+ 手机操控（read_screen/press_key/type_text 等 136 工具）——大厂 Agent 普遍是云端 VM，Lab 是真机端侧。
- **对抗幻觉的结构化防线**：效果验证层（动作后状态断言、三态如实回报、不自动重试）比多数一线框架的"模型自报成功"更严。
- **隐私与权限**：角色专属模型 key 走 AndroidKeyStore 不落盘；写派单与只读派单拆成两个独立工具，防并行泳道+重试导致重复副作用（这个坑大厂也常踩）。

---

## 2. 对标一线 Agent 框架（逐维度）

对标对象：Claude Code、OpenAI Codex、Cursor 3、Devin、Manus 2.0、Google Antigravity（原 Jules）。星级为该维度成熟度，非绝对分数。

| 维度 | Claude Code | Codex | Cursor | Devin | Manus | Antigravity | **Lab** |
|:---|:---:|:---:|:---:|:---:|:---:|:---:|:---:|
| 指令/规则分层 | ★★★ | ★★★ | ★★★ | ★★ | ★★ | ★★★ | **★★** |
| Skills 渐进披露 | ★★★ | ★★★ | ★★ | ★★ | ★★★ | ★★ | **★★** |
| Subagent | ★★★ 嵌套5层 | ★★★ 继承沙箱 | ★★★ 独立VM | ★★ | ★★ | ★★★ | **★★** 上限2 |
| 多角色/团队编排 | ★★★ Agent Teams | ★★ | ★★ | ★★ | ★★ Cue | ★★★ Swarm | **★★** 派单有/群聊无 |
| MCP | ★★★ tool search | ★★ | ★★★ 延迟加载 | ★★ | ★★ | ★★★ 延迟默认 | **★★** PTC压缩 |
| Hooks 事件层 | ★★★ 5类handler | ★★★ PreModelRequest | ★★★ 三类 | ？ | ？ | ★★ | **★** 无用户编排hook |
| 权限审批 | ★★★ 7模式+分类器auto | ★★★ 沙箱×审批双轴 | ★★★ Auto-review分类器 | ★★ | ★★ | ★★★ Deny>Ask>Allow | **★★★** 12 guard全序+四态 |
| 执行沙箱 | ★★ 非安全边界 | ★★★ OS原生进程树 | ★★★ 域名白名单 | ★★ 云VM | ★★ 隔离VM | ★★★ OS容器 | **★★** proot非隔离 |
| 效果验证层 | ★ 靠模型自报 | ★ | ★ | ★★ Review | ★ | ★ | **★★★** 33 checker三态 |
| 上下文/记忆 | ★★★ 自动压缩+重注入 | ★★★ Memories+计划 | ★★★ 上下文用量拆分 | ★★ Memory | ★★★ KV-cache工程 | ★★★ 135k压缩 | **★★** RRF混合检索 |
| 可观测/回放 | ★★★ /rewind文件回滚 | ★★ | ★★★ | ★ | ★ | ★★ | **★★** JSONL+SessionReplay |
| 眼镜/端侧形态 | ✗ | ✗ | ✗ | ✗ | ✗ | ✗ | **★★★** 独一档 |

**读表方式**：Lab 在「权限审批 / 效果验证 / 端侧形态」三项达到或超过一线；在「Hooks / 团队编排 / 上下文工程精细化」落后；其余多项处于"有实现但深度不足"的 ★★ 区间。

---

## 3. 名词对齐但实质不同（重点甄别）

这一节是给"要不要照着大厂加某个功能"的决策依据——很多名词 Lab 有，但机制深度不同，别被名字骗了。

### 3.1 Skill：Lab 是"文本型",大厂是"可执行资源型"
- 大厂 Level 3 资源是**在沙箱里跑脚本，只有输出进上下文**（pdf skill 里 `fill_form.py` 直接执行）。
- Lab 的 load_skill_section 读的是**纯 Markdown 文本**，没有"脚本在 proot 执行、输出回灌"的契约。proot 已有 `run_shell`，接上只是工程量，但要注意审批链和路径钳制。
- ⚠️ 12-16 审计确认：技能文本**无 `has(工具名)` 闸门**——这正是不能把代码手册下沉进 skill 的原因（工具关掉仍会引导调用）。**别为了"对齐大厂"把 system 手册搬进 skill，会重新引入已修的缺陷。**

### 3.2 Subagent：Lab 是"受控派单",大厂是"隔离工作单元"
- 大厂子代理在独立上下文窗口跑，正文不进主上下文，可嵌套、可换模型/工具集。
- Lab 子代理复用同一审批链和槽位，安全边界更严（这是优点），但**并发上限 2、无嵌套、无独立工作区**。
- 关键认知修正（12-16）：并发瓶颈**不在手机算力**（端侧只拼 JSON），在 API 配额/token 成本/主循环同步阻塞/审批/可排查性。提高并发上限是负收益。

### 3.3 Hook：Lab 有"确定性护栏",但没有"用户可编排的事件层"
- 大厂 Hook 是模型循环外的 shell/HTTP handler，绕压缩、占 0 上下文，且**确定性优先于提示词**。
- Lab 的确定性强制做在**工具登记期**（12 ToolGuard 全序、sideEffect 静态字段、风险二分泳道）——这比 prompt 强，但粒度是"工具级"，不是"事件级"（没有 PreToolUse/PostToolUse/SessionStart 这类可编排点）。
- 这是 §1.2 里唯一标"半落地"的一层。判断见 §4。

### 3.4 记忆：Lab 检索机制强,但"用得好不好是模型能力"
- Lab 有 RRF 混合检索 + mem0 价值评分 + 事实/教训分离 + ProactiveRecall，机制比多数框架完整。
- 但 2026 前沿结论：CL-bench 上记忆收益随模型代际跃升（Sonnet 4.6 几乎无收益→Opus 5.5 明显），即**记忆质量天花板在模型侧**；"dreaming"（事后反思纠正记忆）是新前沿。Lab 暂无反思/纠错层。

---

## 4. 差距的价值判断（哪些值得追，哪些别追）

| 候选差距 | 追不追 | 理由 |
|:---|:---:|:---|
| **Agent Team 真并发/群聊** | 🔴 暂不追 | 唯一真缺口，但是大工程：消息体无 speaker 字段、无轮次调度、无角色间通信、跨角色派活审批归属未定。核心收益是体验（教育辩论/红蓝对抗）非能力。除非出现非做不可的场景，否则不启动。 |
| **用户可编排 Hook 事件层** | 🟡 观望 | 大厂 2026 强推，但 Lab 的确定性护栏已在工具级生效。只有当用户真的需要"模型循环外的自定义 shell 脚本强制"时才有价值，端侧场景目前无强需求。 |
| **tool search 延迟加载** | 🟢 已有替代 | Lab 用 PTC 模式压缩 33k→几 k，效果类似。实测 cache 命中率 82.3%，固定开销不是纯全价。不要为对齐名词引入新分类逻辑。 |
| **文件级 checkpoint / rewind** | 🟢 低 ROI | Claude Code 有，但只跟踪 Write/Edit、不跟踪 Bash 和子代理编辑。Lab 有 JSONL 事件流 + SessionReplay，端侧收益有限。 |
| **Skill 内容沉淀** | 🟢 **值得做** | 机制已成熟，107 文件多是 aiui-dev。真正缺的是各领域的优质 skill 内容——零风险、纯增量。 |
| **EffectVerifier 覆盖扩面** | 🟢 **已推进** | 11→33 checker / 73 副作用工具，覆盖不到 20%→约 45%（文件写入 7 + 日历删改 2 + 脚本/目标/开关/任务 4 已补）。判据：成功文本明确×状态可同步探测×假成功风险真实，不以高频为门槛；读不回状态的（如 uninstall/open_app）不硬加。剩余基本为眼镜端工具与外部 UI 动作，状态回传不可靠暂不覆盖。 |
| **自动审批分类器（auto mode）** | 🟡 谨慎 | 大厂用分类器降提示疲劳，但 Lab 的十二 guard 全序是安全底线，分类器只能"预筛"不能"取代"，且误放率是不可接受的（记忆：误放率才是 KPI，不是覆盖率）。 |
| **企业级运维/AB/监控平台** | 🔴 接受差距 | 端侧个人 App 场景结构性不需要，大厂护城河，不追。 |

### 2026 趋势校准（重要）

大厂今年两次方向性发声，和 Lab 今天的结论**完全一致**：
1. **减法（Unhobbling）**：Claude Code 为 Opus 5 删掉 80%+ 系统提示词，编码评测无可测损失；第三方 Freehand 把 harness 砍到 ~200 词反而高 5.1%、成本低 49%。要拆的是"替模型思考"的结构，**不是"替机构守规矩"的结构**（红线工具、人工审批、硬限额必须留）。
2. **自组织**：Anthropic 1000 agent 用 SQL 表自建任务分配/共享笔记，token 降到 1/3——协作协议在运行时由 lead 生成，而非写死代码。

Lab 的对应判断（12-16 已拍板）：
- 减法审计实测翻案——闸门本就工作，"问时间也付费"立论错误，继续删是负收益 ⇒ **Lab 的减法已被现有闸门实现**。
- SQL 自组织不可移植、无场景 ⇒ 不做。
- 真正可做只剩：**Skill 内容沉淀 + EffectVerifier 扩面**；第 4 级协作是"有场景才做"的大工程。

---

## 5. 两个坐标系别混淆

| 对标对象 | Lab 位置 | 说明 |
|:---|:---|:---|
| **一线 Agent 框架**（Claude Code/Codex/Cursor/Manus/Antigravity） | harness 六层落地五层，核心编排能力约 **85%**；权限审批与效果验证**反超**；Hooks 与团队编排落后 | 本报告主坐标系 |
| **国内企业级平台**（百度伐谋/Coze Pro/通义灵码） | 综合约 **8.45/10**（见 12-06 报告） | 差距在企业运维/监控/AB 那一整层，端侧场景结构性不需要 |

---

## 6. 给你的三条落地建议（按 ROI 排序）

1. **Skill 内容沉淀**：把高频工作流（代码开发、AIUI 调试、知识检索）写成带资源文件的优质 skill，复用已有渐进披露机制，零机制改动。
2. **EffectVerifier 从 11 → 高频副作用工具**：优先 install_aiui_project / open_phone_app / manage_calendar / set_phone_alarm 这类"宣称成功但可能业务失败"的工具，直接压幻觉型成功。
3. **明确不做清单写进 RULES**：不加 Shizuku、不做群聊式多角色、不追 tool-search 名词、不下沉代码手册到 skill——把这些"拍板过的坑"固化，防止后续会话反复论证。

---

*生成时间：2026-12-16 | 证据：源码快照 + wiring 实跑 + 官方文档调研 | 未改任何产品代码*
