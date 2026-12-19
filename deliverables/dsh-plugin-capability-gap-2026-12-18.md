# DSH 插件 × RokidLab 全盘能力对照（2026-12-18，代码事实版）

> 用户问：dsh 插件里哪些 Lab 其实能用但没接、或可通过翻译/加简单方法实现？用户反复强调：**举例（知识库、装饰）只是例子，要全盘看；不要从印象/市场描述判断，要读代码。**
>
> **本版推翻前一版的口径**。前一版用「功能主题关键词」扫市场描述，把 `supports dark theme` 这类叙述误判成主题包——`PluginClassifier.kt:199` 的代码注释正是这个反例。本版只用两类事实：
> 1. **Lab 侧**：`scripts/check_tool_wiring.py` 权威输出（33 provider / 148 工具）+ 逐文件读过的实现（`DshThemeImporter` / `DshWallpaperImporter` / `DshPetSkinImporter` / `PluginClassifier` / `compaction/` / `RoleDispatch` …）。
> 2. **dsh 侧**：市场索引 `.workbuddy/dsh_research/idx.json`（15380 条）里**作者声明的 category + 中英文 description + star**，以及 star TOP30 的逐条 README（免 key 模型那条已联网核实）。
>
> 精确「可装数」本版**不给**：Lab 的判据 `PluginClassifier.fromFacts()` 只读插件 package.json 作者声明字段，那份缓存存在手机 `filesDir/dsh_meta_cache.json`（`DshPluginMetaCache.kt:37,43,73`），本地没有；代码自己在 `DshChannelSupport.kt:35-36` 称计数为「当前已知下限」、UI 用 `~` 标注。

---

## 0. 全盘第一结论：dsh 用户真正追捧的不是知识库、不是装饰

官方 16 类的 **star 总量**（不是数量）才是热度真相：

| 类 | 插件数 | star 总量 | 平均 | 解读 |
|:---|---:|---:|---:|:---|
| **ai（模型与智能体）** | 1174 | **108637** | **92** | 🔥 断层第一，是第二名的 3.3 倍 |
| knowledge | 2243 | 32986 | 14 | 数量大但热度一般 |
| appearance | 1446 | 23530 | 16 | 热度集中在个别爆款 |
| web | 1315 | 17739 | 13 | |
| office | 1539 | 16619 | 10 | |
| 其余 11 类 | — | 均 < 1 万 | 3~21 | |

**star TOP10 里 7 个是 ai/模型类**：`dsh-our-free-model`(80566)、`ds-bot`(8455)、`billion-context`(7921)、`dsh-purge`(5514)、`dsh-context`(5284)、`dsh-infinite-gen-3`(4549)、`dsh-our-free-model` 同类。用户真正想问「为什么 Lab 不能用」的，是这个热度中心——**不是我前几轮围绕的知识库和装饰**。

---

## 1. 逐域全盘对照（按 dsh 热度排，每个都给代码锚点）

判据四档：🟢 Lab 已等价 ｜ 🟡 加薄工具即可 ｜ 🟠 需适配层 ｜ 🔴 真缺口/不该做。

### ① ai 模型与智能体（热度第一，star 108637）

| dsh 高热插件 | 它真正在做的事 | Lab 代码事实 | 档 |
|:---|:---|:---|:---:|
| `dsh-our-free-model`(80566) | 本地网关把请求转发到第三方免密网关（OpenCode/Kilo/自建 EAC）；README 明说 Kilo 可能记录 prompt、EAC 运营方可见正文 | `LlmRegistry` 27 provider + 用户自带 key（AndroidKeyStore 不落盘）；**不能蹭公共网关** | 🔴 不接，也不模仿 |
| `ds-bot`(8455) | 长期运行的机器人团队 + 群聊 | `RoleDispatch.kt`（只读/写派单两个独立工具）+ `SubagentSlots`(封顶2同步) + `ChatGroupStore`（分组=独立 agent 配置，数据隔离）；**无真群聊/多角色并发** | 🟠 已知缺口，形态不同别硬套 |
| `billion-context`(7921)、`dsh-context`(5284)、`dsh-live-compact`(309) | 上下文压缩/仪表盘/原位压缩 | `ai/compaction/` 六件套：`CompactionPolicy`（token 预算 + `forWindow` 双向推导 + `MAX_TOKENS_CEIL`）、`TokenMeter`、`BasicCompactionEngine`；`DshStatusProjections` 折 tokenUsage/contextPressure 投影 | 🟢 已等价且更细 |
| `dsh-purge`(5514)、`dsh-infinite-gen-3`(4549) | 「破甲」/越狱提示词稳定化 | Lab 有 approval guard 全序 + 未信任 MCP 必 Deny（`ToolGuards.default()`）；**安全档不可放宽** | 🔴 不做，违反安全契约 |
| `@vshulcz/deja-vu`(1622)、`dsh-mnemon`(1042) | 索引历史会话 / 本地记忆系统 | `LongTermMemoryManager`（SQLite + 词法/向量 RRF + mem0 评分 + `ProactiveRecall`）+ `search_past_conversations`/`list_sessions`/`read_session`/`session_trace`；**LTM 只自动注入 system，无显式工具出口** | 🟡 `manage_memory` 薄工具 |

### ② knowledge 记忆与知识（star 32986）

主体是「上下文压缩 + 记忆 + 知识库」的混合大杂烩（严格 `category=knowledge` 2243 条；关键词严筛只有 ~20 个真自带垂类语料，7 个小垂类）。Lab 的 `KnowledgeBase` + 3 个知识库工具 + `KbManageDialog` 导入 UI + LTM 已等价。**唯一薄缺口仍是 `manage_memory` 工具出口**（同上）。

### ③ appearance/interface/desktop/client 装饰四类（合计 2104 条，star 39949）

**这一大类 Lab 已经真接了**，不是"直接排除"——我前几轮的说法错了。真接的证据（不是同名功能，是从真包提取）：

- `DshWallpaperImporter.importFromNpm()`(:160)：拉包→解 tar→`pickWallpapers()`(-narrow/竖版/96KB 地板)→落盘→`setActive()`
- `DshThemeImporter.importFromNpm()`(:299)：**一次导入就把配色+壁纸+立绘+开机动画+多皮肤+图标全提了**（CSS→17 槽位 :327；隐藏壁纸 :350；隐藏立绘 :375；cinema.js/voice.js/splash.html 整套 :409-520；多皮肤 :398）
- `DshPetSkinImporter.importFromNpm()`(:717)：提素材 + 解 JS 内嵌 base64（40 个 wav 藏配置 JS 的实证）
- 安装分派 `DshPluginToolProvider.kt:523-548`：`when(route.target)` 七通道逐个接提取器
- 三者共同边界：**只搬资产/解析文本，绝不执行包内 JS/Cordis 代码**

按形态归类（**仅作规模参考，不是覆盖率**——严格可装数要清单缓存）：主题/皮肤 582、对话导航/侧栏 345、壁纸 130、桌宠 112、开机动画 68 → 都落在已接通道。剩余一个新形态：**余额/用量挂件 87**（`dsh-whale-widget`7305）——`DshStatusProjections` 已折 tokenUsage，但 `StatusToolProvider` 的 `get_agent_status` 只报模型/眼镜连接/知识库条数，不报余额费用；且 Lab 事件流缺 per-request usage（该文件头注释：补要同步 5 处，D45.5）。🟡 需先补字段，不是纯薄工具。

### ④ web 联网与搜索（star 17739）

`dsh-free-search`(1398, DuckDuckGo 免 key)、`dsh-pocket`(3040)/`ds-harness-remote`(3294, 手机扫码/P2P 远程访问 PC)。Lab：`search_web`/`fetch_webpage`/`http_request` + `BrowserToolProvider`（带登录态和确认闸）→ 🟢 已等价。远程访问 PC 是「手机反过来控桌面」，与 Lab「手机+眼镜执行端」方向相反 → 🔴 不做。

### ⑤ office 办公与文档（star 16619）

`modlens`(5026)、`dsh-vision-router`(1286) 给纯文本模型加视觉/OCR/裁剪；`dsh-image-gen`(1625) 多供应商生图；`dsh-univer-office`(737) Office 解析。Lab：`LocalOcr`+`look_at_view`+`capture_screen`/`read_screen`+`VisionToolProvider` 双路径、`parse_document`+proot。**生图是真缺口**：无工具、无图像模型（`show_image` 只显示不生成），且强依赖 Gemini/OpenAI/Seedream key → 🔴 独立决策，别为它上引擎。其余 🟢。

### ⑥ connect 连接与集成（star 8874）

`@xmanrui/dsh-im`(3700) 飞书/微信/钉钉/企微/QQ 机器人接入；`dsh-qqbot`(611)。Lab 有 `send_sms` 但无 IM bot 网关 → 🟡/🟠 少数名副其实的缺口，但要长期在线挂机器人，手机/眼镜场景价值低。MCP 连接器（`dsh-mcp-connector`137）Lab 有 `McpRegistry.publish()`+未信任 BLOCK → 🟢。

### ⑦ dev/runtime/security（合计 star ~1.5 万）

`dsh-ops`(5932, Windows bash/PS7+Rust)、`cc-safety-net`(2077, 执行前拦截)。Lab：proot Ubuntu 24.04（`useLegacyPackaging=true`）、`ApprovalGate.preExecute`+`ToolGuards.default()` 全序+CONFIRM_BLOCK 12 工具 → 🟢 等价且更严。Windows 专属工具、桌面 cua/forge/lsp → 🔴 手机不成立。

### ⑧ creator/client/life/finance（合计 star ~2.3 万）

Blender/视频工作台/自媒体工作台/游戏工作室/发票下载/基金研报——全是桌面专业软件或垂类业务，手机生态无对应 → 🔴 不追。

---

## 2. 全盘结论（一句话版）

1. **热度中心是 ai 模型/智能体，不是知识库和装饰**；Lab 在压缩、MCP、安全、视觉、搜索、文件上都已等价，在装饰上已真接（从包提资产）。
2. **真正值得做的薄工具只有三个**：`manage_memory`（LTM 只自动注入、无工具出口）、`translate_text`（156 个翻译插件需求，LLM 零依赖代做）、`speak_text`（系统 TTS 在、缺主动朗读出口，与 `stop_tts` 成对）——加上「余额/用量面板」需先补 per-request usage 字段。
3. **不该做的**：蹭公共免密网关（安全/隐私）、破甲越狱（违反 guard）、桌面专属/生图（为单个插件上引擎违反终局）。
4. **可见性才是真痛点**：用户觉得「知识库/装饰插件用不了」，实际是不知道 Lab 原生入口在哪——应在插件中心写清「Lab 原生能力 ↔ dsh 插件」对应，而不是接插件。

## 3. 数据口径与证据

- Lab：33 provider / 148 工具（`scripts/check_tool_wiring.py`）；18 域（`ai/ToolRegistry.kt:41-155`）；七通道（`ai/dsh/DshChannelSupport.kt:49-57`）；判据 `PluginClassifier.fromFacts()`(:210-309)。
- dsh：`.workbuddy/dsh_research/idx.json` 15380 条（作者声明 category + description + stars）。
- 逐文件读过：`DshThemeImporter`(780行) / `DshWallpaperImporter`(245行) / `DshPetSkinImporter` / `PluginClassifier`(460行) / `CompactionPolicy` / `RoleDispatch` / `DshStatusProjections` / `DshPluginToolProvider`。
- 全程只读核查：未改代码、未打包、未装机、未做设备实测。本轮唯一写入是记忆规则（用户明确要求记住「举例≠范围」）。
