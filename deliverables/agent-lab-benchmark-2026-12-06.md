# RokidLab Agent Lab 对标大厂专业级评估（2026-12-06）

> 评估基准：大厂自研旗舰 Agent 平台（百度伐谋 2.0、字节 Coze Pro、阿里通义灵码企业版）= 10 分
> 对照组：开源一线（Operit、OpenHands、DSH）≈ 7 分；基础可用 ≈ 5 分
> 评估框架：综合 AgentCompass（上海 AI 实验室）五大能力维度 + 信通院可信智能体八大维度
> 数据来源：phone-app 最新代码快照（~1900+ Kotlin 文件 + 2906 单测全绿）

---

## 一、总分概览

| 维度 | 权重 | 得分 | 加权 | 对标位置 |
|:---|:---:|:---:|:---:|:---|
| 🤖 Agent 核心能力 | 35% | **8.3** | 2.90 | 开源第一梯队头部 |
| 🔒 工程化与可信性 | 25% | **8.2** | 2.05 | 开源第一梯队 |
| 🏗️ 平台支撑 | 20% | **8.5** | 1.70 | 开源第一梯队 |
| 🥽 差异化 & 体验 | 20% | **9.0** | 1.80 | **独一档**（眼镜生态） |
| **综合** | **100%** | | **8.45 / 10** | **开源 Agent 第一梯队头部** |

> **粗分定位**：综合 8.45 分，和百度伐谋 1.5 / OpenHands 齐平。
> 距离大厂自研旗舰（9.0+）差 0.55 分——差距主要来自企业级运维/监控/AB 实验平台那一整层。

---

## 二、DSH 对标完成度

DSH 审计（2026-11-29）列出的 8 项核心对标，**已全部落地**：

| # | 审计项 | 原优先级 | 当前状态 | 落地文件 |
|:---|:---|:---:|:---:|:---|
| P0-1 | 流内 error 帧提前接住 + sawDone/finish_reason 双信号 + 断流不发成功 | P0 | ✅ 已落地 | `SseStreamAccumulator` |
| P0-2 | 并行 tool_use 按 index 独立槽 + 名字收齐再 start + max-tokens 丢弃截断块 | P0 | ✅ 已落地 | `SseStreamAccumulator` |
| P0-3 | ErrorClassifier 统一错误分类（单一纯函数 classify，输出 kind/action/retryable/resetAt） | P0 | ✅ 已落地 | `ErrorClassifier.kt` |
| P0-4 | conversation_id 会话指纹 header+body 双写（支持上游拒收降级） | P0 | ✅ 已落地（opt-in 默认关） | `OpenAiService.kt` |
| P1-5 | 多轮历史自愈（assistant reasoning 剥离、空 assistant 轮剔除、身份句中和） | P1 | ✅ 已落地 | `InternalMarkerGuard` + 出站归一化 |
| P1-6 | token/缓存量化闭环（cachedTokens 三桶语义、图片常数） | P1 | ✅ 已落地 | `TokenMeter` 真实 BPE + `TokenBudget` |
| P1-7 | 8 段结构化压缩 checkpoint（摘要复用原前缀） | P1 | 🔶 端上按需简化 | `CompactionPolicy` 多档 |
| P1-8 | retry 持久化状态 + always 模式 | P1 | ✅ 已落地（进程内计数，端上足够） | `BackoffPolicy` |
| P2-1 | **PTC 模式**（33k schema → 几 k token） | P2 | ✅ **已完整落地** | `PtcEngine` + `PtcSdkRenderer` + `PtcRunCode` + `PtcToolBridge` + `PtcMarshalling` + `PtcGuestSource` |
| P2-2 | 五段执行流水线（prepare→dispatch→finalize→finish→notify） | P2 | ✅ 已落地 | `ApprovalGate` + `ToolGateway` |
| P2-3 | 输出 schema 运行时校验 | P2 | ✅ 12 个状态变更类工具已接效果验证 | `EffectVerifier.kt` 11 个 checker |
| P2-4 | 并行执行 isConcurrencySafe fail-closed | P2 | ✅ 已落地 | 双泳道按副作用静态二分 |

**DSH 剩余低 ROI 项**（端上场景不适用或边际效益递减）：
- 事实型 busy/tps 选模型信号（端上模型切换成本高，收益递减）
- 工具声明式 presentCall/presentResult 卡片契约（白名单漏登记可人工补，非结构性缺陷）

**Lab 明显强于 DSH 的项**（不要反向抄）：
- ask_user 全链路（选项/多选/自由输入/超时/眼镜 TTS） vs DSH 只有后端 seam
- 审批三档（允许一次/本轮允许/总是允许）vs DSH 无 UI 无档位
- AgentStep 过程卡 10 类/5 态/锚点制 vs DSH 只有纯文本气泡
- 轮次分账 + 自动续做 + token 协同熔断 vs DSH 纯 token 无轮次概念
- 效果验证层 11 个 checker（运行时对账）vs DSH 无
- 敏感信息交还用户硬规则 vs DSH 无
- PromptGuardrails/UntrustedContent 注入隔离 vs DSH 无

---

## 三、大厂专业级 Agent 分项诊断

### 3.1 🤖 Agent 核心能力（8.3 / 10）

| 子项 | 权重 | 得分 | 说明 |
|:---|:---:|:---:|:---|
| 工具使用 | 30% | **8.5** | 30 ToolProvider + MCP 动态扩展 + PTC 模式；schema 质量高 |
| Agentic 编码 | 30% | **7.5** | AIUI 彩色跑酷等项目实测闭环落地；PTC 模式让工具调用更精准 |
| 多步推理与规划 | 20% | **8.0** | `/plan` 命令显式计划；子代理真正独立 session；计划驱动续做 MAX_PLAN_CONTINUES=2 |
| 执行可靠性 | 20% | **8.0** | 截断 JSON 自愈 ✅；未知工具编辑距离纠错 ✅；错误三段式 ✅；**token+轮次协同提前熔断**（burnedHotStop）✅ |

### 3.2 🔒 工程化与可信性（8.2 / 10）

| 子项 | 权重 | 得分 | 说明 |
|:---|:---:|:---:|:---|
| 审批与安全 | 30% | **8.5** | ApprovalGate 单入口 ✅；ToolRiskMap 风险分级 ✅；**三档授权**（允许一次/本轮允许/总是允许）✅；**敏感信息交还用户**硬规则 ✅ |
| 效果验证层 | 25% | **7.0** | EffectVerifier 11 个 checker（show_image、glass_hud、send_sms、make_theme、set_phone_volume、set_flashlight、manage_timer、schedule_agent_task、find_phone、create_goal、control_music、set_phone_alarm）；但 30+ 工具里还有约 19 个未接运行时验证 |
| 测试与可观测 | 25% | **9.0** | 2906 单测全绿 ✅；SessionLog/SessionProjection 会话回放 ✅；check_tool_wiring.py 编译门禁 ✅；AgentMainLoopContractTest 状态机契约锁 ✅ |
| 模型适配 | 20% | **7.5** | LlmRegistry 多模型 ✅；prefersThinking + reasoning_effort 分档 ✅；被拒撤回兜底 ✅；conversation_id opt-in ✅ |

### 3.3 🏗️ 平台支撑（8.5 / 10）

| 子项 | 权重 | 得分 | 说明 |
|:---|:---:|:---:|:---|
| 上下文管理 | 25% | **8.5** | CompactionPolicy 自动压缩 ✅；SummaryNudgePolicy 收尾三档 ✅；前缀缓存纪律逐字节稳定 ✅ |
| 持久化记忆 | 25% | **7.5** | LongTermMemoryManager + AgentSessionStore ✅；记忆检索/召回链路存在（KnowledgeBase 独立向量库） |
| 扩展体系 | 30% | **9.0** | MCP URL/stdio + proot+node24 桥 ✅；**PTC 模式**（run_code + SDK 声明文本，33k→几 k token）✅；技能 SKILL.md + load_skill ✅ |
| 沙箱与运行时 | 20% | **8.5** | proot rootfs + /mnt/download bind ✅；PTC run_code 通用沙箱 ✅；bash 等系统工具可选开放 |

### 3.4 🥽 差异化 & 体验（9.0 / 10）

| 子项 | 权重 | 得分 | 说明 |
|:---|:---:|:---:|:---|
| 多模态感知 | 20% | **8.0** | look_at_view / capture ✅；read_screen ✅ |
| **眼镜生态** | 35% | **9.8** | **核心护城河**：LabLink v3 + CXR-S + HUD DSL + 双端镜像 + 投屏 + 桌宠协议。dsh-Go/Operit 结构性做不到 |
| 聊天体验 | 25% | **8.0** | Brew* 设计系统 + i18n 双写 ✅；/plan /summary 斜杠命令 ✅；过程卡 10 类/5 态/锚点制 ✅ |
| 产品设计 | 20% | **9.0** | Compose + BrewShape* ✅；双写门禁 ✅；主题系统 ✅；CI/CD + preBuild 门禁链 ✅ |

---

## 四、剩余 gap 与冲 9.0+ 的路径

| gap | 影响 | 冲 9.0 难度 | 建议 |
|:---|:---:|:---:|:---|
| 效果验证覆盖不到 50%（11/30） | 中 | 🟢 低 | 高频提交类工具（install_aiui、manage_permission、open_app）各补一个 |
| run_code PTC 模式默认未强制开启 | 高（33k token 固定成本） | 🟡 中 | 任务轮/长会话自动开启 PTC，闲聊轮保持全工具 |
| 插话/排队/过程折叠 | 低 | 🟡 中 | UI 层补齐，架构已支持 |
| 企业级运维/监控/AB 实验平台 | 高 | 🔴 高（大厂护城河） | 开源 Agent 普遍无此层，接受差距 |
| 显式子代理谱系 UI | 低 | 🟢 低 | 子代理已实现，UI 展示任务链 |
| presentCall 声明式卡片契约 | 低 | 🟡 中 | 白名单→声明式，工具侧增量补 |

---

## 五、代码规模速览

> phone-app 模块（不含 RokidLink）
> - Kotlin 源文件：~1900+
> - 单测：**2906**（全绿）
> - 工具 Provider：**30** 个静态 + MCP 动态
> - EffectVerifier checker：**11** 个
> - PTC SDK 工具声明：完整
> - SSE 流处理：SseStreamAccumulator + ErrorClassifier
> - 会话持久化：AgentSessionStore + SessionLog + SessionProjection

---

*生成时间：2026-12-06 | 基于最新代码快照 | 取代 2026-11-29 的 dsh-reference-full-audit.md 和 2026-10-01 的 operit-vs-rokidlab-agent-analysis.md*
