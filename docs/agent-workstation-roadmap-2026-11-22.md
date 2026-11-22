# RokidLab「AI Agent 工作站」路线图（2026-11-22 拍板）

> 决策记录：2026-11-22 用户确认长期方向——把 Lab 从「眼镜伴侣 + 轻量 AI」升级为
> **眼镜 + 手机的 AI Agent 工作站**。本文档是方向级路线图（对标 dsh-Go 全 App 三方对比
> 后产出），各阶段动工前仍需按惯例单独立项、拍板实现方案。
> 现状锚点：phone-app v5.9（本日新增插件中心五项：分类 chips / 详情页 / top-rank 精选 /
> 已装状态 / 信任徽章，2105 单测全绿）；v6.0 路线图（2026-11-15）主题 A/B 并行中。

## 0. 定位与差异化（为什么做、凭什么赢）

**一句话**：agent 常驻手机、以眼镜为眼睛和嘴巴的 AI Agent 工作站。

对标 dsh-Go（DeepSeek Harness 手机壳，自带 PRoot 引擎）的结论：
- **不可复刻它的路**：它赢在引擎自持（Ubuntu+Node ~1GB）+ 手机操控全档位；Lab 照搬等于重写一个引擎，且丢失眼镜生态。
- **Lab 的护城河（dsh-Go 结构性做不到）**：
  1. agent 状态常驻眼镜 HUD——不用掏手机看进度（`glass_hud`/HUD DSL 已有）；
  2. 语音通话走眼镜麦克风/喇叭——免提入口天然成立（CXR-S 8 通道音频已有）；
  3. 手机操控时眼镜是第二屏——审批卡/进度上眼镜确认；
  4. 桌宠精灵图协议 + 插件换装生态（dsh-Go 是 Live2D，路线不同）。
- **路线总纲**：把 proot+node 运行时从「MCP 专用」升级为「Agent 通用执行沙箱」；
  把眼镜从「显示外设」升级为「Agent 感官与交互终端」。

## 1. 现状盘点（2026-11-22，以代码为准）

### 1.1 已有地基（比三方对比时的表更乐观，特此修正）

| 能力 | 现状 | 代码锚点 |
|---|---|---|
| Agent 工具循环 | ✅ 主循环 + 泳道调度 + 快路路由 | `AiConversationService`、`ToolRegistry`、`ChatFastPath`、`QuickActionRouter`、`ToolIntentRouter` |
| 手机操控工具 | ✅ read_screen / press_key / type_text / send_sms / set_phone_volume | `tools/ScreenOpToolProvider`、`tools/PhoneToolProvider` |
| 眼镜 HUD 工具 | ✅ glass_hud / hud_display / hud_image | `tools/GlassHudToolProvider` |
| 视觉/截图 | ✅ look_at_view / capture | `tools/VisionToolProvider`、`ScreenCaptureTools` |
| 审批体系 | ✅ 单入口 + 风险分级（EXTERNAL_SIDE_EFFECT 等） | `approval/ApprovalGate`、`approval/PseudoTools`、ToolRiskMap |
| **效果验证层** | ✅ 首批已落（v6 主题 A1） | `verify/EffectVerifier`（GlassHudEffectChecker / SmsEffectChecker） |
| 上下文压缩 | ✅ 自动压缩 + 收尾策略 | `CompactionPolicy`、`SummaryNudgePolicy`（v6 A2 拆分完成） |
| 会话回放测试 | ✅ SessionLog/SessionProjection | `SessionReplayTest` |
| MCP 体系 | ✅ URL/stdio + proot+node24 桥 + 一键装 | `mcp/McpServerStore`、`McpStdioBridge`、`dsh/McpTarballInstaller` |
| 技能体系 | ✅ SKILL.md + load_skill | `SkillRegistry` |
| 插件市场 | ✅ 多源/缓存/精选/信任徽章/四通道 | `store/PluginCenterPage`、`ai/dsh/*` |
| 眼镜通道 | ✅ LabLink v3 + CXR-S + 镜像/投屏 | v6 主题 B、`RokidLink` |
| 设计系统/i18n/测试 | ✅ Brew* + 双写门禁 + 2105 单测 | `design/`、checkI18nKeysSynced |

### 1.2 真实缺口（对标 dsh-Go 后确认缺的）

| 缺口 | 说明 |
|---|---|
| 聊天体验层 | 插话/排队、过程折叠、授权卡三档（允许一次/本轮/始终）+自动允许总控、分叉/重答、@引用 |
| 模型渠道管理 | 测试连接（拉模型列表零成本）、上下文长度/思考档位设置 |
| 内容级安全硬规则 | 密码/支付/验证码交还用户、敏感信息打码（现有审批在工具层，无内容层） |
| 应用黑白名单 | 每 App 三档（不碰/每步确认/照常） |
| 通用执行沙箱 | proot 目前只服务 MCP stdio；无通用 bash/run_code 工具、工作区目录、终端页签 |
| OCR 本地化 | read_screen 的感知通道需确认为本机识别（对标 ML Kit 路线） |
| 语音 | 输入/朗读/通话全缺 |
| 通知 | 完成/出错/等确认/提问四类开关 |
| 不打扰模式 | 后台操控 + 通道跨重启恢复（Shizuku/自连 ADB） |
| 桌宠 App 外显示 | 悬浮窗层 + 气泡 |

## 2. 阶段化路线

### 阶段一「聊天体验层」（快赢，无引擎依赖，可先行开工）

纯 UI/状态机活，全部走既有组件（Brew*、strings 双写、单测覆盖）：

1. **插话/排队**：生成中发送 → 长按三选（插话 / 中断并发送 / 排队）；排队可撤回。
   锚点：`AiConversationService` 工具循环状态机 + `ChatScreen` 输入区。
2. **过程折叠**：回合完成后工具过程折叠成一行，点开回看。
3. **授权卡三档**：ApprovalGate 的 Ask 交互升级为「允许一次 / 本轮允许 / 取消」+
   对话级自动允许总控（顶部可点关）。⚠️ 不动 ApprovalGate 单入口语义，只扩交互档位。
4. **分叉/重答**：从任意消息分叉新对话 + 「返回原对话」；最后一条重答。
5. **@引用**：输入框 @ 文件/其他会话。
6. **通知四类**：完成 / 出错或被停 / 等确认 / 提问。

验收：每项配 JVM 单测（状态机层）；审批交互改造不破坏 SessionReplayTest 全绿。

### 阶段二「Agent 能力补完」

1. **子代理**：主 agent 派生受控子任务（复用泳道调度经验；谱系展示）。
2. **计划模式/长期目标**：`/plan`、`/goal`（压缩已有自动版，补显式计划态）。
3. **可视化回复**：图表/对比卡/可点选项（Brew 组件扩展）。
4. **模型渠道管理**：测试连接（拉模型列表）、上下文长度/思考档位、余额显示。

验收：子代理受 ApprovalGate 管辖（不旁路）；渠道配置改版不破坏 OpenAiService 兼容协议。

### 阶段三「通用执行沙箱」（工作站核心，风险最高，需单独立项评审）

1. **proot 通用化**：`bash`/`run_code` 作为 agent 工具开放（现仅 MCP 内部可用）。
   安全不变式：落盘钳制 filesDir、字节上限、ApprovalGate 每命令确认、
   「不是沙箱」的诚实告知沿用 dsh-Go 表述——PRoot 兼容启动≠隔离保证。
2. **工作区目录**：每对话工作目录、产出文件浏览、SDCard 映射（开关即重启运行时）。
3. **对话内终端**：页签式，命令走阶段三沙箱而非裸 ADB。

验收：路径穿越/资源限额 golden case；与 McpStdioBridge 共存不互踩（proot 实例生命周期）。

### 阶段四「手机操控补完」（衔接 v6 主题 A）

1. **应用黑白名单**：每 App 三档 + 支付银行券商默认不碰。
2. **内容级硬规则**：密码/验证码/支付/系统设置交还用户；银行卡号/证件号先打码再发模型。
3. **OCR 本地化**：read_screen 感知换本机识别（ML Kit 同类），统计可关。
4. **不打扰模式**：Shizuku/自连 ADB 后台操控，通道跨重启恢复；无障碍自动重开（退避重试）。
5. **解除限制**：三项分别开启 + 长按生效 + 免责声明；操作记录密码显示 ••••。

验收：与 v6 A1 expectedEffect 验证层联动（操控类工具全部纳入 EffectVerifier）。

### 阶段五「语音」（独立线，可与任意阶段并行）

输入（识别源可配）→ 朗读（去 markdown，声音可配）→ **语音通话**（停顿即发、
边写边读、开口打断、静音/挂断）→ **眼镜通话形态**（音频走眼镜，见阶段六）。

### 阶段六「眼镜差异化」（护城河收官）

1. **agent 常驻 HUD**：回合进度/状态条上眼镜（HUD DSL 已有，扩 agent 状态协议）。
2. **审批卡上眼镜**：ApprovalGate 的 Ask 事件镜像到眼镜，功能键/触控板确认。
3. **眼镜第一视角**：操控类任务的截图源可切眼镜相机。
4. **桌宠上眼镜**：精灵图协议 → 眼镜侧渲染（通道复用投屏/图片流）。

验收：全部走 LabLink v3.1 对账指标（v6 主题 B 的验收复用）。

## 3. 明确不做（2026-11-22 拍板，再提需重新论证）

- DSH 引擎级兼容（装 Cordos 插件进自家引擎）——插件市场走第三方索引 + 受管通道已够。
- Live2D 桌宠 / 酒馆角色卡 / DS Bot / 群聊——垂直玩法非工作站主线。
- DSH Remote 式 P2P 中继网络——多端连接以 LabLink + ADB 为准。
- 风险扫描 audit / npm 摘要 integrity 的引擎侧实现——Lab 零代码执行边界内无意义。

## 4. 风险与不变式（全阶段生效）

1. **ApprovalGate 单入口不旁路**：任何新工具（沙箱/操控/子代理）必须过 ToolRiskMap 分级。
2. **零代码执行边界的诚实演进**：阶段三把「不执行 JS」改为「只在 PRoot 沙箱内执行」——
   文档与 UI 文案同步改，不静默放宽。
3. **OOM 护栏纪律**：新列表/过滤一律 remember 收口 + Lazy 懒加载（插件中心真机 OOM 实证）。
4. **i18n 门禁**：所有用户可见文本 strings.xml 中英双写，构建期强检。
5. **单测纪律**：纯逻辑抽组件配 JVM 测试；行为变更走 SessionReplayTest 回放。
