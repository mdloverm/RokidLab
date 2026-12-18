# Cordis / DSH 插件 × RokidLab：现状盘点、翻译器边界与路线

> 2026-12-16 · v1–v6 只读盘点；v7–v8 已把 P0/P1 落进产品代码；v9 为 P2 宿主翻译器 spike；v10 起 P2 产品化（翻译器随 APK → `assets/dsh_translator/`，Kotlin 运行时已建、**接线未做**）；v11 补承载物之一**分组预设**；v12 补承载物之二**计划模式**；12-17 按真机反馈修三轮（code 50-52：卡死三循环、ask_user 排除、横幅三态+快捷指令图标）
> 触发：B 站视频两个 DSH 插件（`Wz0xx/dsh-background-task-coordinator`、`Wz0xx/dsh-subagent-cleanup`）能否在 Lab 上安装并运行
> 数据来源：DSH 官方仓 `deepseek-ai/deepseek-harness`（master）**生成的 API 目录与子系统文档**；Lab 侧为源码只读核查
> 读法：§0 看结论 → §1–§4 现状与形态 → §5–§8 服务面与逐项判定 → §9–§11 约束、路线与产品建议 → 附录 A 修订记录 / 附录 B 证据锚点

---

## 0. 结论摘要

### 0.1 一页数字

| 项 | 数 | 出处 |
|:---|:---|:---|
| DSH 插件索引 | 16956 个 / 16 个真实分类 | `.workbuddy/tmp/devpull/index2.json` |
| DSH 插件可用 ctx 服务键 | **≈ 60 个**（去重后） | 官方生成目录 + seam 清单（§5.3） |
| 逐服务判定行数 | 60 行：原生 11 / 近似 37 / 不可用 11 / 无需翻 1 | §6 |
| ↳ Host 侧 | 51 行：原生 6 / 近似 35 / 不可用 9 / 无需翻 1 | §6.6 |
| ↳ Client 侧 | 9 行：原生 5 / 近似 2 / 不可用 2（已改「明确拒绝」） | §6.5 |
| Lab 声明工具 | 136 个，其中 73 个带副作用 | `ToolRegistry` |
| Lab 已有的客户端 shim | `assets/dsh_host/host.js` 2752 行 / 127 KB，10 个真服务 + 1 降级 + 2 明确拒绝 | §2.1、§6.5 |
| P2 宿主翻译器 spike（v9） | 翻译器 1248 行 + `@deepseek-ai/*` 壳 208 行；翻 `tools`/`systemPrompt` 2 键；2 个真实 npm 插件、18 条断言全绿 | §5.2「L3 落地口径」 |
| P2 产品化第 1 步（v10） | 翻译器三件套进 `assets/dsh_translator/`（随 APK）；`DshHostTranslatorRuntime`（proot 常驻 + 令牌门回环 HTTP + 4 处 stopAll + 孤儿清扫）+ `DshHostTranslatorState` 解析（单测 4 例）；**无人调用，尚未接入安装/工具体系** | §5.2「L3 落地口径」 |
| 分组预设（v11） | 6 套预置（纯聊天 / 只读顾问 / 查资料 / 文件与写作 / 控设备 / 开发者），覆盖 **132 个**可见非 MCP 工具（46 只读 / 77 本机 / 9 外部）；`GroupToolPresets` 纯函数 + 分组编辑对话框 chip 行 + 单测 11 例 | §11.1 |
| 计划模式（v12） | 会话级只读期模式位（`ChatSessionMeta.planMode`）+ 判据唯一（风险档 == `READ_ONLY`，含伪工具）+ 装配侧收窄（`ToolRegistry` 第 5 条件 + 伪工具门控）+ 执行侧闸门（`PlanModeGuard`，13 个 guard 之一）+ 尾消息提示段 + `/plan` 入口 / 横幅「批准执行 · 退出」；单测 22 例新增，回归 105 例 | §11.1 |

### 0.2 三条结论

1. **桥修了一半**：客户端半（`client.js`）Lab 有 2752 行真 shim 在跑，工具调用经 `ToolGateway(DSH_PLUGIN) → ApprovalGate` 已通；宿主半（`lib/index.js`，Node/Cordis 服务模块）没有通用运行时，只有桌宠 `standalone.js` 一个 proot Node 特例。视频里这两个插件恰是宿主半，所以现在装不上。
2. **通用翻译器的工程量是有限的，能直接从 DSH 源码读出来**：要翻的不是 16956 个插件，而是一套约 60 个 ctx 服务键 + 一层 `@deepseek-ai/*` 模块壳。DSH 官方仓把这份服务面做成了生成物（`gen-cordis-catalog` 产出、`verify-cordis-catalog` 防漂移），不需要扫插件包。
3. **「不可用」比想象中少**：60 行里结构上真正做不到的只有 11 项（桌面专属、主循环不可替换、少数无对应物）；38 项「近似」里，18 组是「能力已在、缺对外接口」（§7）、其余是「要适配层」，因此都不该被拦在安装入口外。反过来，从产品视角看 Lab 自己该补的承载物只有两件优先：**plan mode（只读期 + 退出审阅）**与**分组预设**（§11）—— 现均已进代码（v12 / v11）。

---

## 1. DSH cordis 插件：两半 + 一份清单

### 1.1 三件套

| 组成 | 运行位置 | 作用 |
|:---|:---|:---|
| `client.js` | 浏览器（WebView） | `window.__ModuleLoader__.load({id, factory})` → `apply(ctx)` → 注册 `ctx.slots` / `ctx.settingsScope` / `ctx.locale` / `ctx.theme` / `ctx.commands` 等 |
| `lib/index.js` | **Node（Cordis 运行时）** | 服务模块：`inject` 依赖、`ctx.tools.register`、`ctx.systemPrompt.section`、`ctx.jobs`、`ctx.subagents`、`ctx.on(...)`、`ctx.effect(...)`；可含 `node:sqlite`、`schedule`、`storages/` |
| `package.json` | 索引/安装器读取 | `dsh.capabilities`、`dsh.bundle.patch` → `cordis.patch.yml` 挂载行（插件真正类型的来源） |

DSH 内核 **Cordis** 的核心是 DI + effect 生命周期（`provide/inject/effect/on/dispose`），插件通过 `ctx.*` 拿到的能力全部由内核服务树提供。

### 1.2 `package.json` 的最小契约

真实插件包（`dsh-pet@0.4.14`、`dsh-posterflow-ai@0.1.3`）共同字段：

- `main: lib/index.js` —— 宿主半（cordis 模块：`name/inject/apply(ctx)`）；**所有** DSH 插件都有（或等价 `exports['.']`），因为「一切皆插件」= cordis 服务模块；
- `exports['./client']: lib/client.js` —— 客户端半（部分插件有；`dsh.client: {inject, platform:"web"}` 声明注入依赖与平台）；
- `dsh.bundle.patch → cordis.patch.yml` —— 组合挂载层；
- `dsh.compatibility.dshReleases` —— 逐版本兼容矩阵（开发者预览期，签名精确到 rc 版本）；
- `peerDependencies` 全是 `@deepseek-ai/*` / `dsh-*` —— **由宿主提供、插件不打包**，翻译器必须把这些模块 shim 掉（§5.4）。

---

## 2. Lab 现状：客户端半已桥、宿主半为空

### 2.1 已通的部分（真实实现，非名词对齐）

| 层 | 实现 | 说明 |
|:---|:---|:---|
| WebView 宿主页 | `assets/dsh_host/host.js`（127KB / 2752 行） | 实现 10 个**真服务**：`slots`、`locale`、`projection`、`settingsScope`、`theme`、`configForms`、`commands`、`tools`、`timer`、`layout`；`sessions` 降级（只读 `list`）、`uiWorkspace`/`workspaces` 明确拒绝；另有 `provide/get/inject/on/effect` 生命周期 + LIFO dispose |
| 未知服务降级 | `serviceStubFor`（带 `__dshEvidence=UNVERIFIED`） | 吃下 `@deepseek-ai/*` 等宿主专有探测不崩，**明确标 stub 非真实现**（上报 `DshServiceBus`） |
| AI 三座位 | `DshCtxServiceBridge` | `currentSelectionJson` / `resolveCredentialJson` / `llmStreamJson` 真接 Lab `LlmRegistry` 与配置 |
| 工具桥 | `LabHost.callTool` → `ToolGateway(DSH_PLUGIN)` → `ApprovalGate` | `DshToolScope` 按 `dsh.capabilities` 逐工具白名单；`DshCapabilities` 表 11 项能力：GRANTED 1 / WIRED 6 / PARTIAL 1 / GATED 3 |
| 沙箱 | `DshSandbox` | 出站按 `network:egress` 声明放开；Debug 才开调试；file:// 互读恒关 |
| 表面 | `DshPluginPanel` / `DshPetOverlay` / `DshSeatHost` | panel / overlay / seat（品牌位、顶栏、input dock、turnTail 等）三类 WebView |

**客户端半结论**：`client.js` 类插件（侧栏、桌宠、主题、配置页）在 Lab 已经能装、能跑；`host.js` 还带 `slots` 往返、投影值仓、`config` 模式。

### 2.2 宿主半状态

| Host 能力 | Lab 现状 | 依据 |
|:---|:---|:---|
| `lib/index.js` 执行 | ❌ 无通用 Cordis/Node 宿主；仅 `DshPetHostRuntime` 特例跑 proot Node 的桌宠 `standalone.js` | `DshPetHostRuntime.kt` |
| `ctx.tools.register` | ✅ **宿主半已接线（2026-12-17 第 2 步 A/B）**：`ctx.tools.register` → 容器内翻译器 → `DshHostToolRegistry` → `ToolRegistry` 动态 provider（`DOMAIN_DSH`，默认关、`RiskApprovalGuard` EXTERNAL 一律 Ask）；`DOMAIN_DSH` 不对 AIUI 页面开放。client 半仍未接线 | `DshHostToolRegistry` / `DshCapabilities` tools:register（WIRED） |
| `ctx.systemPrompt.section` | ✅ **宿主半已接线（2026-12-17 第 2 步 A）**：插件段走尾消息 `<plugin_prompts>`（不塞 system 头部、不破缓存前缀）；client 半的 PromptGuardrails 文件通道仍未对插件开放 | `DshHostToolRegistry.promptText` / `OpenAiService.buildContextTailMessage` |
| `ctx.jobs` / 后台任务台账 | ❌ 无该服务；Lab 有 `AgentTaskStore` / `schedule_agent_task` 但未映射 | host.js 无 `jobs` 内核服务 |
| `ctx.subagents` | ⚠️ 部分：Lab 有 `SubagentSlots`（封顶 2、深度 1）+ `dispatch_role_task`，无 `listDescendants` 等契约 | `DshToolScope` / RoleDispatch |
| `sessionProjections` / `ProjectionValueStore` | 客户端侧有 `projection`；宿主侧 apply 链未跑 | host.js `projection` |
| `node:sqlite` / `storages/` | 只在 proot Node 可见，但无宿主进程 | — |
| `global-hook` | ⚠️ PARTIAL：事件流 + `DshEventPush` 只观察不能拦 | `DshCapabilities` |

**路由层**：`PluginCenterPage.isInstallable` 只放行 6 类（MCP / SKILL / PET_SKIN / SIDEBAR / WALLPAPER / THEME）；cordis 宿主类插件被判 `DESKTOP_ONLY` / `GUARD_MAPPING` / `UNKNOWN`，默认列表直接隐藏。

---

## 3. 两个视频插件逐项对照

### 3.1 `dsh-background-task-coordinator`（宿主半，cordis 插件）

| 它要的 | Lab 有没有对应 | 能否接 |
|:---|:---|:---|
| 往系统提示注入 ~15 行（`ctx.systemPrompt.section`） | `PromptGuardrails` 有注入点，但未对插件开放 | 可开（需过审） |
| `ctx.jobs` 任务台账、中途追加指令、重启判 lost | `AgentTaskStore` + `InteractiveRunManager` 有近似物 | 需写适配器 |
| `ctx.subagents` 观察子代理 | `SubagentSlots` 有状态 | 可读，契约不同 |
| `node:sqlite`（Node ≥22.16） | proot 有 Node 24 | 容器内可满足 |
| `cordis.patch.yml` 组合挂载、`@deepseek-ai/dsh-tool-jobs` | 无 cordis 装载器/组合层 | ❌ 缺整半座桥 |
| `inject.ps1` 写 `package.json` 等 | 桌面脚本，Lab 侧不适用 | — |

### 3.2 `dsh-subagent-cleanup`（宿主半 + 设置 UI）

| 它要的 | Lab 对应 | 能否接 |
|:---|:---|:---|
| `sessionProjections` 内存 cell + `ProjectionValueStore` | 客户端有 `projection`；宿主 apply 链无 | 缺 |
| `ctx.subagents.listDescendants`、原生 `schedule` 服务 | 无对应树结构；Lab 子代理并发 2、深度 1 | ❌ 场景本身在 Lab 不成立 |
| `storages/` 目录、`install.ps1` | 桌面路径 | — |

### 3.3 小结

两个插件都是宿主半，且都依赖「宿主 Node 运行时 + `cordis.patch.yml` 装载层」这两样 Lab 现在没有的东西；`dsh-subagent-cleanup` 的「清理子孙代理」在 Lab 的并发 2 / 深度 1 模型下没有对象可清。

---

## 4. 形态三选（决策记录）

```
  插件包 (tarball)
   ├── client.js ──→ [已有] WebView host.js ──→ LabHost ──→ Kotlin (ToolGateway/UI)
   └── lib/index.js ─→ [缺]  Host 轮（Node/Cordis）──→ ??? ──→ Kotlin 服务
```

| 形态 | 做法 | 成本 | 天花板 / 风险 | 状态 |
|:---|:---|:---|:---|:---|
| **A 只补客户端 shim** | 扩 host.js 真服务面、加强 stub 覆盖（现况继续） | 低 | 宿主半插件永远跑不了 | 只适合修客户端插件兼容 bug |
| **B 窄桥：proot Node 跑「Lab 版 Cordis 宿主轮」** | 最小 `ctx` 原语 + 服务经回环 HTTP + 一次性 token 回 Kotlin；白名单服务集：`tools.call`→已有 `ToolGateway(DSH_PLUGIN)`、`systemPrompt.section`→`PromptGuardrails`、`jobs`→`AgentTaskStore`/定时、`subagents`→`SubagentSlots`（只读）、`storage`→proot 内 sqlite | 中高 | 每个服务都要写契约适配；DSH 升级要重核（11-28 记过 4 个静默失效接缝）；**头号风险**：宿主插件是任意 Node 代码，能直接读写 `/mnt/lab` 共享盘，绕过 `ApprovalGate` 文件审批 | 用户已把目标升级为「所有 DSH 插件的通用翻译器」，形态 B 具体化为 §5 的 L3 宿主翻译，接口缺口与成本由 §6/§7 量化 |
| **C proot 跑完整 DSH 引擎**（原「DSH 融合」） | 直接跑官方引擎 | 高 | 424MB+ 资源、版本破坏性变更多、两套服务树双向桥 | **2026-11-28 已拍板停止**；重开条件：出现必须运行的宿主半插件集群、且用户明确接受资源与维护成本 |

**早期结论（在「要不要为通用桥立项」前提下成立，仍有效）**：不为「通用 cordis 桥」单独立项；这两个视频插件的价值建议用 Kotlin 原生重做（后台任务台账接 `AgentTaskStore` / `InteractiveRunManager`；子代理清理在并发 2、深度 1 下不成立）；插件中心对 cordis-host 类插件做**诚实标注**而不是静默隐藏（⚠️ 此条已被 v7 用户拍板推翻：不支持的插件**不展示**，只保留支持项的诚实标注——详情页「清单判定」区块）。上述「不立项」不对应「不做翻译器」——用户澄清目标后，路线改为 §10 的 P0→P3（先补识别与接口，再按实测扩）。

---

## 5. 翻译器：要翻的不是 16956 个插件

### 5.1 索引侧数据（16956 插件，16 类）

categories：knowledge 2437 / office 1746 / files 1707 / connect 1588 / appearance 1569 / ai 1537 / creator 1399 / web 1233 / dev 1143 / security 552 / runtime 548 / interface 431 / finance 399 / client 309 / life 275 / desktop 83。

描述关键词粗估（非精确分类，仅看需求面）：侧栏/sidebar 1777、UI 面板 1696、技能/skill 886、主题/配色 782、桌面 739、搜索 728、记忆 621、MCP 494、语音 311、桌宠 297、子代理 251、图表 154、翻译 137、sqlite 114、后台任务 80。

### 5.2 四层翻译器（每层负责一类插件，可独立验收）

| 层 | 做什么 | 现状 | 覆盖的插件 |
|:---|:---|:---|:---|
| **L0 清单翻译** | 读 `package.json` 的 `dsh.*` / `peerDependencies` 做真实分类（非猜名），输出「可运行 / 仅客户端 / 需宿主 / 桌面专用」标签 | ✅ **已做（v7，2026-12-16）**：`DshManifest.parse` 读成结构化事实 → `PluginClassifier.fromFacts` 判定 → `DshPluginCenterSupport.supportOf` 唯一入口；插件中心**不支持的不展示**（判据见下） | 全部 16956（仅识别，不运行） |
| **L1 资产翻译** | 主题 / 桌宠 / 壁纸 / 侧栏 / MCP / 技能 六类导入器 | ✅ 已有（`ai/dsh/*Importer.kt`） | 素材型、MCP、技能 |
| **L2 客户端翻译** | `client.js` 在 WebView 跑：host.js 真服务 10 个 + 1 降级（sessions）+ 2 明确拒绝（uiWorkspace/workspaces）+ 未知 stub | ✅ **已扩面（v8，2026-12-16）**：四档分级，不再静默 UNVERIFIED（口径见下） | 客户端插件（侧栏/桌宠/主题/配置页） |
| **L3 宿主翻译** | proot Node 里一个「cordis 最小内核 + ctx 服务翻译器」，把 `ctx.*` 翻成对 Kotlin 的回环 RPC | 🧪 **spike 已做（v9）＋运行时已建（v10，2026-12-16）**：翻译器三件套进 `assets/dsh_translator/`（随 APK，只翻 `tools`/`systemPrompt` 两键 + `attachments` 占位，2 个真实 npm 插件 18 条断言全绿）；Kotlin `DshHostTranslatorRuntime` + `DshHostTranslatorState` 已建（proot 常驻 + 令牌门 HTTP + 生命周期接线 + 快照解析单测）；**尚未接入安装通道与工具体系**（口径见下） | 宿主半插件（工具注册/提示词注入/后台任务/存储） |

**L0 落地口径（v7，2026-12-16，已提交进代码）**

- 事实层：`ai/dsh/DshManifest.kt` —— `parse(packageJson)` 输出 `Facts`（19 字段 + 派生 `hostModules` / `hasHostEntry` / `hasClientEntry` / `isWebClient` / `skillFileDeclared` / `usesMcpSdk`）。形状差异都在解析时抹平：`exports` 条件对象取 `default>import>require>node>browser`、`exports` 整块字符串等价 `"."`、`bin` 字符串按 npm 语义取包名、`dsh.client.platform` 兼容字符串/数组、`dsh.compatibility.dshReleases` 兼容对象/数组。非法 JSON → `null`（按「无清单」处理，不当「无信号」）。
- 判定层：`PluginClassifier.fromFacts` —— **只读清单字段**，顺序沿用既有优先级（桌宠 → 侧栏 → 壁纸 → 主题 → MCP → 技能 → 未命中）。三处刻意收紧：
  - **侧栏**：`dsh.client.inject` 含 `sidebar` → HIGH（结构性依赖，如 `dsh-better-sidebar` 注入 `@deepseek-ai/dsh-client-ui-sidebar-right`）；包名 token / keywords 命中 → MEDIUM。
  - **MCP**：只认 `bin` 带 mcp / 包名 `-mcp` 或含 `mcp-server` / 依赖 `@modelcontextprotocol/` 系；**keywords 里的 mcp 不算**（`dsh-skill-mcp-market` 这类市场插件会误报）。
  - **技能**：只认清单随包声明了 `SKILL.md`（`files` / `exports`）；**keywords 里的 skill/skills 不算**（`@michengai/dsh-skills-manager` 是技能管理器）。
  - 文本短语只用于**清单自己写的 description**；索引描述（聚合站文案）与 `descriptionHint` 在有清单时一律不作数——否则又回到「描述写 supports dark theme 就被当主题包」。
  - 未命中且 `bundlePatch || hasClientEntry` → 直接给 `UNKNOWN`（明确结论，不再退回索引猜）；无 `dsh.*` 的普通 npm 包才退回 `fromIndex`。
- 支持面：`DshPluginCenterSupport.supportOf(plugin, meta)` 是**唯一判定入口**，返回 `Support(supported, route, basis)`，`basis ∈ {MANIFEST, INDEX}`；`INSTALLABLE_TARGETS` 六通道（MCP / SKILL / PET_SKIN / SIDEBAR / WALLPAPER / THEME）只定义一次；UI 层原先那份 `isInstallable` 六连白名单已删除，列表 / 精选 / 卡片 / 详情页全部走 `supportOf`。
- 展示策略（用户拍板）：**插件中心里不支持的插件不展示**——删掉「显示全部」开关、每源隐藏计数、chip 尾部入口；某源可装数为 0 时显示「该索引源当前没有可安装的插件」。详情页新增「清单判定」区块（依据 = 清单/索引、客户端半 Web 或仅宿主、宿主依赖数），让结论有据可查。
- 性能：`factsOf` 按 `identityHashCode(packageJson) + length` 缓存 `Facts`（上限 8192 清空），1.5 万条索引 × 多轮 `metaTick` 不重复解析。
- 验证：`DshManifestTest`（8）/ `PluginClassifierTest`（+7）/ `DshPluginCenterSupportTest`（+7，含「六通道判据只有一份」「无 showUninstallable」「列表过滤走 supportOf」三条源码断言）；`:phone-app:testDebugUnitTest --tests "*Dsh*" --tests "*Plugin*" --tests "*Mcp*"` 44 类 548 用例 0 失败。

**L2 落地口径（v8，2026-12-16，已提交进代码）**

- 四档分级（`assets/dsh_host/host.js`）：
  - **真服务（10）**：`slots` / `locale` / `theme` / `commands` / `tools` / `projection` / `settingsScope` / `configForms` + 新增 **`timer`**（`timeout(cb,delay)` / `timeout(delay)→Promise` / `interval(cb,delay)` / `interval(delay)→AsyncIterableIterator` / `throttle` / `debounce` 六个 helper 全实现，按 `INHERITED_CTX_API` 直接混在 ctx 上，全部归插件 fiber 清理：dispose 时清定时器、挂起的 `timeout(delay)` Promise 以 `Disposed` reject）+ 新增 **`layout`**（最小真实现：`beginNavigation()` 返回真 `AbortSignal` 且新导航 abort 旧的；`selectPanel` 遵循契约——`null` 回默认、已注册槽 no-op、未注册 key 抛错；`toggleSidebar` / `openRightbar` / `closeRightbar` 记录调用留痕不伪造效果；清理登记**懒挂**，不调用不多占 fiber 资源）。
  - **降级（DEGRADED，1）**：`sessions` —— 只提供 Lab 扩展的只读 `list` store（Kotlin 轮询灌入），契约 8 方法（`retain` / `using` / `retainInfo` / `refreshProjections` / `search` / `fork` / `scope` / `binding`）全部返回明确 reject 的函数。
  - **明确拒绝（UNSUPPORTED，2）**：`uiWorkspace` / `workspaces` —— 返回拒绝代理：任何成员访问得到同一个「调用即 reject」的函数（消息含 `not available in Lab` + 原因），带 `__dshUnsupported` 标记与 `__dshEvidence`，经台账 `unsupported` 上报，不再假装成功。
  - **未知 stub（UNVERIFIED）**：其余未实现服务保持原 stub，证据级别仍是 `UNVERIFIED / lab-host-stub`。
- 事件：`slots/changed` 真实发出（含 `slotMeta`，bridge 缺席也发）；`theme/change` 由 document CustomEvent 桥进 `ctx.on`；`locale/change`、`connection/reset` 不伪造。
- 证据与台账：`__dshDebug()` 新增 `refused` / `refusedEvidence` / `layout`；`services` 表新增 `real` / `degraded` / `unsupported` 三组；`onServicesChanged` JSON 新增 `unsupported: [...]`。
- Kotlin 台账：`DshServiceBus.Declaration.Kind` 新增 `UNSUPPORTED`；`UnifiedRow` 新增 `unsupportedConsumers`（与 `stubConsumers` 分开，旧 host.js 缺 `unsupported` 键仍兼容）；`RuntimeDiagnostics` 新增 `unsupportedServiceCount`，`summary` 增 `refused=N`，`idle` 计入；插件中心详情页「实验室运行时」新增「明确不提供的服务 N 项」展示（双语）。
- 验证：新建 `scripts/test_dsh_host_client_services.js`（6 块：timer 六 helper + 归 fiber 清理 + dispose 拒挂起 Promise；layout AbortSignal / selectPanel 契约 / 懒注册；拒绝代理与台账上报；sessions 降级；事件）→ `CLIENT SERVICES SMOKE: ALL GREEN`；12 个 `scripts/test_dsh_host_*.js` 全绿；`DshServiceBusTest` +3 改 1、`DshPluginCenterSupportTest` 改 2、`test_dsh_host_evidence.js` 放宽 sessions 为 DEGRADED；`:phone-app:compileDebugKotlin` 通过；`:phone-app:testDebugUnitTest` **全量 261 类 3218 用例 0 失败**。

**L3 落地口径（v9 spike → v10 运行时已建，2026-12-16）**

- 位置：翻译器三件套已挪到 **`phone-app/src/main/assets/dsh_translator/`**（随 APK 分发，唯一事实源）：`host-translator.mjs`（798 行，内核 + 翻译器 + HTTP + CLI）、`mini-yaml.mjs`（204 行，YAML 子集解析，零 npm 依赖）、`module-shells.mjs`（246 行，写出 `@deepseek-ai/*` 三个壳包）；`scripts/dsh_host_spike/run_spike.mjs` 改为**直接 import 资产**做测量/冒烟（测的就是要发出去的东西，不再自带副本）。
- 内核原语（最小 cordis）：`apply` / `Config`（schemastery schema 解析默认值）/ `inject` 门 / `ctx.get` / `provide` / `set` / `effect(fn,label)`（返回值即 disposer）/ `on`/`emit`（事件表）/ `logger.{info,warn,error,debug}` / `inject(deps,cb)`（缺服务记入 `missingInject` 并跳过）/ `dispose()`（逆序清理，删掉该插件注册的工具）。
- 翻译面（只翻两键 + 一占位）：`tools` —— `register`（同名/重复 throw，返回 disposer）/ `guard`（同步谓词，非空字符串即拒绝）/ `restrict({allow?,deny?})`（空 filter、未知工具名 throw）/ `schemas()` / `get(name)`（都只看可见集）；`systemPrompt` —— `section`（`name` 唯一、`order` 有限数、同插件同名 throw、不同层同名后注册遮蔽）/ `context` / `variable`（`/^[a-z][a-z0-9_]*$/`、重复 throw）/ `tools(provider)`；`attachments` —— 占位：`saveImage/saveFile/saveText/get` 调用即抛「spike 未翻译」，不静默成功。
- **明确不翻 `storage`**：实读 `@deepseek-ai/dsh-storage@0.0.1-rc.1` 类型后修正——它不是 KV，是「命名后端注册表 `backend` + 可挂载数据表单 `mount/form`」；spike 不伪造这一层（也说明原计划「三键含 storage」的判断有误）。
- 模块壳（`peerDependencies` 不打包、由宿主提供，必须 shim）：`@deepseek-ai/dsh-tools` 133 行（`defineTool` 编译隐式参数表 → JSON Schema；`execute` 前 `validateJsonSchemaValue`，失败抛 `ToolArgsError{code:"INVALID_ARGS", violations}`；含 `timeoutMs` 到点 abort）、`@deepseek-ai/schemastery` 63 行（链式 schema Proxy + 默认值解析）、`@deepseek-ai/cordis` 12 行（`Service`/`Context` 基类）；写进 `<workDir>/node_modules/@deepseek-ai/<pkg>/`，包体合计 208 行。
- 行加载：读 `package.json` 的 `dsh.bundle.patch` → `cordis.patch.yml`，取 `- insert: [...]` 每行 `{id,name,config}`（`name` 是包名就按本包 `exports`/`main` 解，否则按 `node_modules/<name>` 解）；`Config` 是 function 就 `schema(config ?? {})`。`inject` 含未翻译服务 → 该行记 `skipped-missing-inject` 不 apply（比挂 stub 更诚实）。
- HTTP 常驻（proot 里被 Kotlin 调用的形态）：`serveHost(host,{token,port})` 只绑 `127.0.0.1`；`GET /health` 免鉴权，其余一律要 `x-dsh-host-token`（或 `?token=`）；`GET /state` → 台账/工具/段/日志；`POST /tools/call {name,args}`（走同一套 guard/restrict/校验）；`POST /prompt` → 组装文本；`POST /dispose`。CLI：`node host-translator.mjs --workdir <dir> [--port --token --dsh-home --rows --verbose]`，SIGTERM/SIGINT 逆序 dispose。
- 实测（`node scripts/dsh_host_spike/run_spike.mjs` → `SPIKE: ALL GREEN`，18 条 = A 5 + B 6 + HTTP 7）：
  - `dsh-tool-deny@0.1.2`（82 行 `index.js`；只用 `tools.guard` ×1、`tools.restrict` ×1、`systemPrompt.section` ×1；patch 行是 `[]`，按根行 config `{deny,hide,hideSections}` 挂）：行 applied；`deny:["bash"]` → 调用 bash 返回 `GUARD_DENIED`（透传插件自己的原因文案）；`hide:["web_search"]` → 从可见工具消失（剩 bash / read_file）；`hideSections:["tools"]` → `systemPrompt.section({name:"tools",text:""})` 遮蔽上层段，提示词组装为空。
  - `dsh-tool-image-gen@0.1.0`（354 行 `lib/index.js`；只用 `tools.register` ×2，`inject` 还含 `attachments` 但只在成功拿到图片 URL 后才调）：行 applied；注册出 `image_gen`（5 参数，`required=[prompt]`）/ `image_upload`（1 参数，`required=[filePath]`）；缺参 → `INVALID_ARGS` 且 `violations` 指到字段；`{prompt:"a cat"}` 真的进到插件 `execute`（报插件自己的 `API key not found`，不是翻译器报错）。
  - HTTP 7 条：`/health` 200（免鉴权）/ 无 token 401 / 带 token `/state` 含 `image_gen` / `/prompt` 200 / `/tools/call` 走同一校验（`INVALID_ARGS`）/ 缺 `name` 400 / `/dispose` 200。
- spike 期修掉的两个语义坑（写进契约注脚）：`restrict({deny:[...]})` 未给 `allow` 时，内部存的空 `allow: []` **不能**当白名单（否则一开 restrict 全部工具被滤光）；工具/提示词段的归因要用模块 `export const name`，不是 patch 行的 `id`（否则 `snapshot().rows[].tools` 对不上）。
- 量出来的三条答案（P2 的三个问题）：
  1. **shim 代码量**：翻译器 1248 行 + 壳 208 行 ≈ **1456 行** 覆盖 2 个服务键（60 键里的 2 个）。比 host.js 的单位成本高（多了 YAML、模块解析、JSON Schema 编译、HTTP），但比「pocket 一套 DSH 引擎」低两个数量级。
  2. **插件消耗面极窄**：82 行插件碰 3 个方法、354 行插件碰 1 个方法；两个插件的实际调用面都小于 `inject` 声明面 ⇒ 判定「能不能跑」应按**实调用面**（静态扫 `ctx.x.y(` + 运行时台账），按 `inject` 会偏保守。
  3. **隔离改动**：spike 当时**零 Kotlin 改动**（v10 已补运行时层，见下「产品化第 1 步」）。接进产品要一条 `DshHostTranslatorRuntime`（仿 `DshPetHostRuntime`：工作副本到 `/tmp`、`allocPort`、健康轮询、`stopAll`/`sweepOrphans`）＋ §9 的审批闸门；运行时的「隔离」边界是**回环 + 随机端口 + 一次性令牌 + 只从共享盘插件目录拷工作副本**，工具调用仍必须过 `ToolGateway → ApprovalGate`（v10 还没接工具层，所以这条闸门现在是「未开」而不是「绕过」）。
- 候选修正：原计划的 `dsh-background-task-coordinator` 在 npm registry **404**（只有 GitHub 仓、不是公开包），实测改用上两个公开包；`dsh-global-todo@0.23.9`（16341 行）、`dsh-whale-widget@0.4.3`（4986 行）、`dsh-reminder-notify@0.38.1`（4745 行、Windows PowerShell 宿主）、`dsh-claude-code@0.1.2`（依赖 `@anthropic-ai/claude-agent-sdk`）都太重，留作 P3 目标。

**L3 产品化第 1 步（v10，2026-12-16，已提交进代码——运行时层，尚未接线）**

- `ai/dsh/DshHostTranslatorRuntime.kt`（仿 `DshPetHostRuntime` + `McpStdioBridge`）：
  - 标记 `rl-dshtrans-`（与 `rl-preview-` / `rl-mcp-` / `rl-dshost-` 分开，孤儿清扫互不误杀）；插件落盘目录共享盘 `Download/Lab/dsh-plugins/<id>` ↔ guest `/mnt/lab/dsh-plugins/<id>`；翻译器脚本落到 extras（`files/proot/extras/dsh-translator/` ↔ guest `/opt/extras/dsh-translator`，内容不一致才覆盖）；工作副本 guest `/tmp/dsht-<id>`（**每次 `rm -rf` 重建** —— 上一轮写的 `node_modules/@deepseek-ai` 壳与 `.dsh-home` 可能是旧版本）。
  - `ensureStarted(ctx, pluginId) → Result<Int>`：校验 id 安全字符 → rootfs 已装 → `NodeAddon.isInstalled` → `package.json` 在位 → 写资产 → 分配回环端口 + 随机 32 hex 令牌 → `ProotShell.startResident(script, scopeMarker=SCRIPT_MARKER)`（脚本：`cp -r` 插件到 `/tmp` → 拷三个 `.mjs` → `exec node host-translator.mjs --workdir --port $PREVIEW_PORT --token --dsh-home`）→ **健康检查是 HTTP `GET /health` 200**（比 TCP 可连严一档，HTTP 服务起全了才算好）→ 登记会话；失败全给可读原因（进程立即退出附日志尾部 / 15s 未就绪）。
  - 台账与调用：`state(pluginId)`（`GET /state` → `DshHostTranslatorState.parse`）、`callTool(pluginId, tool, argsJson)`（`POST /tools/call`，读超时放宽到 30s，返回翻译器原始 JSON 应答）、`prompt(pluginId)`（`POST /prompt`）。
  - 生命周期：`stop` / `stopAll(reason)` 已接进 `ProotInstaller` 四处 rootfs 清场点（安装/更新、卸载、快照、恢复）；`sweepOrphans()` 已接进 `LabApplication` 冷启动（与 MCP 桥、桌宠宿主端同一后台线程）。**孤儿认领按脚本文件名**（`/proc/<pid>/cmdline` 里带 `/tmp/rl-dshtrans-…sh`）而不是只比插件 id——命令行里其实只有脚本名，只比 id 会把在册的活进程也当孤儿杀掉。
- `ai/dsh/DshHostTranslatorState.kt`（纯 JVM、零 Android 依赖）：`/state` 快照 → `Snapshot{ok, pluginName, pluginVersion, rows, tools, sections, promptText, servicesUsed, logs}`；派生量 `appliedRows` / `blockers` / `usable`（只有 applied 行且确有工具或段才算有产出）/ `summary`。`org.json` 对 JSON `null` 的 `optString` 会给 `"null"` 字符串，这里显式判空（`error` 是 null → 解析成 null）。
- 单测：`DshHostTranslatorStateTest`（4 例，夹具 `src/test/resources/dsh_translator/snapshot-image-gen.json` 是实跑 `dsh-tool-image-gen@0.1.0` 的 `host.snapshot()` 原样输出，只把开发机路径换成 guest 工作副本形态）：真实快照 → rows/tools/schema（`parametersJson` 可再解析出 5 属性 + `required=[prompt]`）/ logs；`skipped-missing-inject` 与 `failed` 行进 blockers 且带原因；没有 applied 行 → `usable=false`；非法 JSON → null。
- 验证：`:phone-app:compileDebugKotlin` 通过；`DshHostTranslatorStateTest` 4 例 0 失败；`--tests "*Dsh*" "*Plugin*" "*Mcp*"` 回归 **45 类 555 用例 0 失败**；`:phone-app:mergeDebugAssets` 产物里 `dsh_translator/` 三个文件在位；`node scripts/dsh_host_spike/run_spike.mjs` 仍 `SPIKE: ALL GREEN`（18 条）。
- **第 2 步 A（2026-12-17，已完成）**：`state.tools` 接进 `ToolRegistry` 动态 provider（`DshHostToolRegistry` + `DshHostToolProvider`，动态源按 `mcp`/`dsh` 分键合并）；`prompt(pluginId)` 的段走尾消息 `<plugin_prompts>`；工具默认关、`EXTERNAL_SIDE_EFFECT` 走 `RiskApprovalGuard`（问不到拒）。单测 `DshHostToolRegistryTest` 10 例。
- **第 2 步 B（2026-12-17，已完成）**：安装通道（`DshHostTarballInstaller`：npm tarball → 校验 `dsh.bundle.patch`+挂载行+入口 → 原子换入共享盘 `/mnt/lab/dsh-plugins/<id>` → 台账 `DshHostPluginStore`（filesDir）→ `ensureStarted`；卸载=停+删+移出台账）；插件中心宿主通道（`PluginClassifier.Target.HOST` 判据`仅 !hasClientEntry && bundlePatch`、`INSTALLABLE_TARGETS` 加 HOST、`installedState(hostVersions)` 已装/可更新、确认弹窗安装分支、卡片 TypeTag、已装页分组卸载）；冷启动 `startInstalled` 自动拉起；`DshCapabilities` `tools:register` 改 WIRED（宿主半已接）；`PageScope.ALLOWED_DOMAINS = DOMAIN_ALL - DOMAIN_DSH`（宿主插件工具不对 AIUI 页面开放）。
- **仍未做**：client 半（WebView `client.js`）工具注册/提示词段；真机跑「真实 tarball → 安装 → 翻译器拉起 → 工具出现/审批/提示词段」整链（候选 `dsh-tool-image-gen@0.1.0`）；P3 按档扩表。

### 5.3 权威服务面：三个真源（不扫插件）

**结论：DSH 自己就把这份清单做成了生成物**——插件「能用什么」在官方仓里机器可查、还被 CI 防漂移。

| 真源 | 路径 | 生成 / 校验 | 给出什么 |
|:---|:---|:---|:---|
| Host API 目录 | `packages/extensions/cordis-host-runner/src/api-catalog.ts` | `pnpm run gen-cordis-catalog` 生成 | Host 侧 Service / Event / Type 全量 |
| Client API 目录 | `packages/extensions/cordis-client-runner/src/client/api-catalog.ts` | `scripts/gen-cordis-inspect-catalog.ts`，`queryServiceApi(key?, services?)` 可按平台过滤 | Client 侧 Service 8 / Event 4 / Type ≈150 |
| seam + 子系统页 | `docs/capability-seams.zh.md`、`docs/subsystems/*.md` 的「Cordis API」小节 | `pnpm run verify-cordis-catalog` 验不漂移 | seam → `ctx` 键 → 提供方 |

本次实读汇总：Host 目录「a–d」段已见 27 个服务（文件体积大被截断，s–z 段用 seam 清单补齐）；seam 清单 43 条；`packages/core` 7 个 ctx 键；Client 8 个服务。去重后 **≈ 60 个 ctx 服务键**——这就是通用翻译器要翻的全部，比 16956 小三个数量级。

### 5.4 服务面里几个容易搞错的点（已核实）

- **没有 `ctx.mcp`**：MCP 相关只有 `mcpResources` / `mcpManager` / `mcpClientHost` / `mcpAccounts`，MCP 客户端不发布共享服务。
- **`todo` 无 ctx 服务**：只有 `todo_write` 工具 + `todo/write` 事件（整列表替换）；**`plan` 亦无 ctx 服务**：只有 `plan/mode` 事件 + `exit_plan_mode` 工具。
- **`ctx.settings`** 是 `SettingsForms`（另有 `ctx.settingsController`、`ctx.modelController`）；**`ctx.schedule`** 是 `ScheduleService`，7 种时间类型（`after` / `at` / `every` / `daily` / `weekly` / `cron` / `rrule`）+ 事件 `schedule/changed`、`schedule/resolve-agent`。
- **之前漏掉的「模块面」**：插件 `peerDependencies` 是直接 `import` 的（`dsh-pet` 有 10 个：cordis、agent-default-model、client-connection、client-ui-primitives、commands、credentials、home-paths、host-webserver、llm，外加 react/react-dom）。Lab 现在的 stub 只补 `ctx` 服务、不补 ESM 解析；宿主半一旦 `import '@deepseek-ai/dsh-llm'` 就找不到模块。这属于 L3 必写的「模块壳」，与 ctx 表是**两张不同的表**。

---

## 6. 逐服务判定（60 行）

### 6.1 判定口径

- **原生**：Lab 已有等价物，可直接接。
- **近似**：能翻，但需适配层；差异写在该行「Lab 承载」列。
- **不可用**：Lab 结构上无对应物 → 不提供安装入口（符合「降级必须有 Lab 确实做不到的依据」）。
- **无需翻**：DSH 产品面，不属于插件能力。

### 6.2 A. 内核与生命周期（Cordis 继承，非 DSH 服务）

| ctx 键 | DSH 语义 | Lab 承载 | 档 |
|:---|:---|:---|:---|
| `on/once/emit` | 事件注册、同步与并行分发 | host.js 已有 `on/emit` + LIFO dispose | 原生 |
| `parallel/serial/bail/waterfall` | 四种分发；`waterfall` 带 `next()` 链，可拦截改写 | host.js 只有观察型 `on/emit`，不实现链式分发 → 依赖它们的插件逻辑静默失效 | 近似 |
| `provide/get/set/effect/inject` | 服务提供与副作用回收 | host.js 已有（LIFO dispose） | 原生 |
| `extend/isolate/intercept/accessor/mixin` | 作用域隔离、元数据拦截、成员混入 | Lab 无多 realm / 多作用域概念 | 不可用 |
| `logger` / `timer` | 日志 / 定时（归插件 fiber） | logger 有；timer 未见 | 近似 |
| `plugin/loader/registry` | 依赖图、热插拔、子插件装载 | 单插件装载，无 loader 树 | 近似 |

### 6.3 B. 模型与 Agent 内核（`packages/core` + `packages/llm`）

| ctx 键 | DSH 语义 | Lab 承载 | 档 |
|:---|:---|:---|:---|
| `llm` | 模型适配器 seam（注册 provider、流式请求） | DshCtxServiceBridge 已通 llm 座位；适配器契约要转 | 近似 |
| `agentDefaultModel` | 默认模型选择读写 | 已通（座位） | 原生 |
| `systemPrompt` | 提示词分段组装、协作改写 | 拼接块 + `has()` 闸门；只能追加段落，不能删/重建 | 近似 |
| `tools` | 工具注册表：register / get / getAll / schemas / execute | register → ToolGateway(DSH_PLUGIN) 需过 ApprovalGate；沙箱内 `ctx.tools` 现为只读 façade | 近似 |
| `agents`（`inject` / 状态 / 列表） | 向活跃 agent 注入模型可见上下文 | **`AgentInbox.enqueueStep(sessionId, run)` + `takeStepSteering` 就是这套语义**（step 边界注入）；缺给插件的按 session 注入 API | 近似 |
| `agentLoop` | 替换主循环 | 主循环是 AiConversationService 单例，不可被插件替换 | 不可用 |
| `agentPresets` | agent 预设（工具集 + 服务行组合） | **`GroupToolScope` 已是「分组 = 一套独立 agent」的隔离**（排除表，只收窄不放宽）+ `ChatGroupMeta`；缺声明式 preset 组合与按 preset 挂服务行 | 近似 |
| `sessions` / `sessionData` / `sessionQuery` | 会话日志读取、数据 seam、精确查询与全文检索 | **已有 4 个读取工具**：`list_sessions` / `read_session` / `search_past_conversations` / `session_trace` + `SessionLog` / `SessionDump` / `SessionGraph` / `AgentSessionStore`；缺结构化查询（按事件类型、seq 区间）接口 | 近似 |
| `sessionPersistence` | 换会话持久化后端 | 无 | 不可用 |
| `sessionProjections` | 投影注册（注册单元 → 折叠事件 → 快照） | **`ProjectionRegistry` 已是同构实现**：`register(Definition)` 返回带 `stateOf`/`dispose` 的 `Handle`，另有 `snapshot` / `checkpoint` / `onChanged` / `drive(sessionId, event)`；缺 JS 侧投影定义的回调桥 | 近似 |
| `sessionTitle` / `sessionTelemetry` / `fileReferences` | 标题生成、遥测、文件引用 | `SessionTitleGenerator` 已在；后两者无 | 近似 |
| `subagents` | 命名提供方注册（spawn/fork/acp/codex/claude-code） | **已有子代理**：`research_subtask`（只读）/ `write` 子代理 / `RoleDispatch` 两路，`SubagentSlots` 并发 2；缺「插件注册命名提供方」接口 | 近似 |
| `compaction` | 压缩引擎（`compactIfNeeded` / `compactNow` / `compactRegion`） | **`compaction/` 包已实现**：`CompactionEngine` 注释明写「对齐 deepseek-harness 的 ctx.compaction 三入口」（PRESSURE / CONTEXT_OVERFLOW / MANUAL）+ `BasicCompactionEngine` + `CompactionPolicy` + `TokenBudget`；缺暴露成 ctx 的接口 | 近似 |
| `ptcRuntime` | 程序化工具调用（function-body + await 直调） | **`ptc/` 已实现**：`PtcEngine` 用 QuickJs，注释明写「语义对齐 DSH 的 ptc-runtime」，带 memoryLimit / maxStackSize / withTimeout + `PtcToolBridge` 接 ToolRegistry | 近似 |
| `lsp` | LSP 导航 | 无 | 不可用 |
| `skills` | 技能发现优先级与 `skill` 加载 | ScriptStore 是 Lab 自研脚本机制，非 DSH skill 契约 | 近似 |
| `goals` | 持久目标与续跑 | `update_goal` / `manage_proactive` 近似 | 近似 |
| `todo`（无 ctx 服务） | 整列表替换的待办（`todo_write` 工具 + `todo/write` 事件） | 工具级可对，事件投影无 | 近似 |
| `sessionReference` | 跨会话结构化引用 | 无 | 不可用 |

### 6.4 C. 执行与外设 seam

| ctx 键 | DSH 语义 | Lab 承载 | 档 |
|:---|:---|:---|:---|
| `fs` | 文件读写编辑与状态观测 | DshToolScope 已有 FS 白名单 + proot 目录 | 近似 |
| `shell` / `subprocess` | 执行器与子进程 seam | proot 内 Node 可起子进程（桌宠已在跑）；不能借此给 Lab 主进程授权 | 近似 |
| `terminals` | 持久终端会话 | **proot 容器已在跑**（`run_shell` / `install_packages` / `snapshot_container` / `restore_container` + `ShellWorkspace`）；缺持久 PTY 会话表与有界读取接口 | 近似 |
| `sandbox` | 每会话策略、ConfinedArgv | proot 目录隔离可近似，无策略 seam | 近似 |
| `approval` | 一次性用户审批（策略 + answerer） | ApprovalGate 是全序闸门，语义可映射 | 近似 |
| `userQuestions` | 人工问答（options/answer 词汇） | `ask_user` 已是选项卡 | 原生 |
| `settings`（`ctx.settings`） | 分层设置 / 插件配置表单 | host.js 已有 `settingsScope` + `configForms` | 原生 |
| `commands` | 人类命令注册与直接分派 | host.js 已有 `commands` | 原生 |
| `credentials` | 凭据引用解析（引用不含值） | DshCtxServiceBridge 已通；值不过 Kotlin | 近似 |
| `attachments` | 图片/文件附件持久化与校验读 | MediaStore / 附件能力在 | 近似 |
| `jobs` | 后台任务台账与 `job_*` | AgentTaskStore / schedule_agent_task / InteractiveRunManager | 近似 |
| `storage` | 域存储（json / sqlite 后端） | proot 内自足（专用目录），不落 Lab 存储 | 近似 |
| `mcpResources` / `mcpManager` / `mcpClientHost` / `mcpAccounts` | 外部 MCP：资源、管理器、校验挂载、账号 | McpRegistry 动态 provider 单层；无 manager/OAuth | 近似 |
| `web` | 搜索 / 抓取 seam | **三个工具已在**：`search_web` / `fetch_webpage` / `http_request`（`WebTools.kt` + `WebToolProvider`）；缺「注册 provider」接口 | 近似 |
| `schedule`（`ctx.schedule`） | 宿主级定时（7 种时间类型）+ 普通对话交付 | `manage_timer` / `schedule_agent_task` / `set_phone_alarm` / `manage_proactive` 已在（但分散在几条路）；缺统一服务接口与 rrule/cron 求值器 | 近似 |
| `spillStore` | 大输出溢出存储（SpillRef 句柄换全文） | **已有**：`ToolOutputArchive` + `ToolOutputCheckpoint`，注释明写「对齐 DSH 大输出落盘留 digest」+ 头尾预览 + `read_text_file(scope="tool_outputs")` 回读 | 近似 |
| `workflowEngine` / `webhookRuntime` | 工作流、webhook | 无（script + schedule 可拼，非同一 seam） | 不可用 |
| `workingDirectory` / `workspaces` / `worktrees` | 执行目录、工作区注册表、git worktree | Android 无工作目录概念（proot 单点可近似）；worktree 无 | 近似 |
| `plan`（无 ctx 服务） | 计划模式与退出审阅（`plan/mode` 事件 + `exit_plan_mode` 工具） | `update_plan`（AgentPlan：步骤 DAG + 依赖 + `violationsOf`）已在；缺「只读期 + 退出审阅」状态机 | 近似 |
| `deliverables` | 一轮交给用户的产物（PresentedFile 声明） | **已有**：`LabFileOutputs`（执行前后目录 diff 识别产出 → `ProducedFile`，按 `OutputKind` 出文本/图片/音视频卡）+ `ProducedFileSink` + `save_summary_txt` + `show_image` | 近似 |
| `im` / `forge` / `execHosts` | IM 来源、代码托管、远端执行 | 无 | 不可用 |
| `browserUse` / `computerUse` / `directoryPicker` | 注册浏览器 / 计算机操作提供方、原生目录选择 | **能力全在**：`BrowserToolProvider`（`browser_open/snapshot/click/type/scroll/back/close`）、`ScreenOpToolProvider`（`read_screen/tap_screen/swipe_screen/press_key/type_text`，无障碍操屏）+ `capture_screen`/`read_notifications`/`call_phone`、Android SAF（`OpenDocumentTree` 多处已在用）；缺的是「按名注册提供方」接口 | 近似 |
| `cua*` / `sharedTexture` / `appCastOverlays` / `claudeCodeMods` | 桌面专属（macOS 伴随进程、共享纹理、动画浮层、Claude Code 模组） | 手机无对应物 | 不可用 |
| `speechToText` / `textToSpeech` | 语音识别、合成 | `listen_ambient` / `look_at_view` / `stop_tts` / `VoiceNodeAnnouncer` + 系统 TTS·STT 均在；缺服务接口 | 近似 |
| `translation` / `cotTranslation` | 免登录翻译、思维链翻译 | 无对应工具（核实过：无 `translate` 工具）；LLM 可代做但非同一 seam | 不可用 |
| `config` / `configEditor` / `connectors` / `cliAccounts` / `authorization` / `deepseekAccount` | DSH 产品面（配置编辑、连接器、账号、授权） | 不属于插件能力，Lab 用自己的设置页 | 无需翻 |

### 6.5 D. Client 侧（8 服务 + 4 事件）

| ctx 键 | DSH 语义 | Lab 承载 | 档 |
|:---|:---|:---|:---|
| `slots` | 类型化 UI 槽位注册（cardinality/scope） | host.js 已有 + DshSeatMap 唯一映射 | 原生 |
| `locale` | 9 方法多语言 | host.js 已有 | 原生 |
| `theme` | 5 方法配色读写 | host.js 已有 | 原生 |
| `commands` | 5 方法命令面板 | host.js 已有 | 原生 |
| `layout` | 5 方法布局 | host.js 最小真实现：`beginNavigation` 真 AbortSignal / `selectPanel` 按契约抛错或回默认；侧栏与右侧栏调用只留痕不伪造效果（无布局系统） | 近似 |
| `uiWorkspace` / `workspaces` | 10 + 6 方法工作区 | 无（host.js 返回**拒绝代理**，调用即 reject，台账 `unsupported` 上报） | 不可用（明确拒绝） |
| `sessions`（client） | 8 方法客户端会话视图 | host.js 降级：只给 Lab 扩展的只读 `list` store（Compose 会话 UI 数据不外泄），契约 8 方法全部明确 reject；证据级别 `DEGRADED` | 不可用（降级只读） |
| `timer` | 归插件 fiber 的定时 | host.js 真实现：6 个 helper（timeout/interval/throttle/debounce，含 Promise 与 AsyncIterable 重载），归 fiber 清理 | 原生 |
| 事件 `connection/reset`、`locale/change`、`slots/changed`、`theme/change` | 客户端 4 事件 | `slots/changed`（含 slotMeta）与 `theme/change` 真发；`locale/change`、`connection/reset` 不伪造 | 近似 |

### 6.6 统计与读法

按 §6.2–§6.5 逐行计数（一行可包含多个中英文服务键）：**60 行 = 原生 11 / 近似 37 / 不可用 11 / 无需翻 1**（v8 起 `timer` 由近似改为原生）。

- **Client 侧 9 行**：5 原生 / 2 近似 / 2 不可用（`uiWorkspace`/`workspaces` 已改明确拒绝，`sessions` 降级只读）→ 客户端半已基本能跑。
- **Host 侧 51 行**：6 原生 / 35 近似 / 9 不可用 / 1 无需翻 → 「近似」大部分是「能力已在、缺对外接口」（§7），而不是「能力没有」。
- **不可用 11 项**见 §8：`extend/isolate/intercept/accessor/mixin`、`agentLoop`、`sessionPersistence`、`sessionReference`、`lsp`、`workflowEngine`/`webhookRuntime`、`im`/`forge`/`execHosts`、`cua*` 等桌面专属、`translation`/`cotTranslation`、client 的 `uiWorkspace`/`workspaces` 与 `sessions`。

---

## 7. 能做但缺接口：38 个「近似」里的 18 组真相

> 38 个「近似」里，下列 **18 组**属于「能力已在、缺对外接口」；其余近似项属于「要适配层」（`fs`/`sandbox`/`skills`/`llm`/`credentials`/`tools`/`logger`/`plugin-loader` 等，差异见 §6 各行「Lab 承载」列）。

### 7.1 已核实为「已有实现」的四项（常被误判为没有）

| DSH 服务 | Lab 已有实现 | 注释 / 事实 |
|:---|:---|:---|
| `ptcRuntime` | `ptc/PtcEngine`（QuickJs，每次独立实例、memoryLimit / maxStackSize / withTimeout）+ `PtcToolBridge` | 注释原文「语义对齐 DSH 的 ptc-runtime」 |
| `spillStore` | `ToolOutputArchive` + `ToolOutputCheckpoint` | 注释原文「对齐 DSH 大输出落盘留 digest」+ 头尾预览 + `read_text_file(scope="tool_outputs")` 回读 |
| `deliverables` | `LabFileOutputs`（目录 diff 认产出 → `ProducedFile`，按 `OutputKind` 出卡）+ `ProducedFileSink` | 「识别 AI 用容器写出来的文件」 |
| `agentPresets` | `GroupToolScope` + `ChatGroupMeta`（分组 = 一套独立 agent，排除表只收窄不放宽） | 缺的只是「预设包」这层数据 |

### 7.2 缺接口清单（按缺口形状分组）

**通道型（最省：入口已有，只差对外暴露）**

| DSH 服务 | Lab 已有通道 | 缺的那一步 |
|:---|:---|:---|
| `agents.inject` | `AgentInbox.enqueueStep(sessionId, run)` / `takeStepSteering` | 按 session 注入外部文本的入口 |
| `tools.register` | **`ToolRegistry.setDynamicProviders`** 运行期通道（现只有 MCP 在用）+ `refreshTools()` 做缓存失效 | 把 DSH 沙箱里的 `ctx.tools.register` 接到这条通道 |

**调用型（能力在 Kotlin 内部，没暴露成 ctx 方法）**

| DSH 服务 | Lab 已有的承载 | 缺的那个接口 |
|:---|:---|:---|
| `sessions` / `sessionQuery` | `list_sessions`·`read_session`·`search_past_conversations`·`session_trace` + `SessionLog` / `SessionDump` / `SessionGraph` | 结构化查询（按事件类型 / seq 区间） |
| `compaction` | `CompactionEngine` + `BasicCompactionEngine` + `CompactionPolicy` + `TokenBudget`（注释自称对齐 DSH 三入口） | `ctx.compaction` 服务暴露 |
| `schedule` | `manage_timer` / `schedule_agent_task` / `set_phone_alarm` / `manage_proactive` | 统一服务接口 + rrule/cron 求值 |
| `goals` / `todo` / `plan` | `create_goal`·`update_goal`·`list_goals`；`update_plan`（步骤 DAG + 依赖 + `violationsOf`） | 服务接口；plan mode 缺「只读期 + 退出审阅」状态机 |
| `approval` / `userQuestions` | ApprovalGate 全序闸门 + `PhoneToolConfirmChannel` / `GlassToolConfirmChannel`；`ask_user` 选项卡 | 插件侧发起审批的入口 |
| `directoryPicker` | Android SAF（`OpenDocumentTree` 已在 `AiuiManagePage` / `ChatScreen` / `BugReportScreen` 使用） | 向插件暴露选目录能力的调用口 |
| `storage` | Lab 自有 SQLite/文件层 | 给插件开的域存储（现方案是 proot 内自足） |

**注册型（最贵：要先造「命名提供方表」；Lab 全是编译期写死的单一实现）**

| DSH 服务 | Lab 已有的承载 | 缺的那个接口 |
|:---|:---|:---|
| `sessionProjections` | `ProjectionRegistry`（`register` / `Handle.stateOf` / `snapshot` / `checkpoint` / `onChanged` / `drive`） | JS 投影定义 → Kotlin 的回调桥 |
| `subagents` | `research_subtask` / `write` 子代理 / `RoleDispatch` + `SubagentSlots` | 命名提供方注册表（并发 2 是策略，不是能力上限） |
| `computerUse` | `read_screen` / `tap_screen` / `swipe_screen` / `press_key` / `type_text` + `capture_screen` / `read_notifications` / `call_phone` | `ctx.computerUse.register(name, provider)` |
| `browserUse` | `BrowserToolProvider` 七个工具 + `WebPreviewToolProvider` | `ctx.browserUse.register(name, provider)` |
| `shell` / `terminals` | proot 容器（常驻）+ `run_shell` / `install_packages` / `snapshot_container` / `restore_container` | 持久 PTY 会话表 + 有界读取 |
| `web` | `search_web` / `fetch_webpage` / `http_request` | provider 注册 + 统一 `web` 服务 |
| `mcpManager` / `mcpAccounts` | `McpRegistry` 动态 provider + `list_mcp_servers` | manager 的 `register` / `watch` / OAuth |
| `speechToText` / `textToSpeech` | `listen_ambient` / `look_at_view` / `stop_tts` / 系统 TTS·STT | 命名提供方注册 |
| `attachments` | `ProducedFileSink` / `LabFileOutputs` / MediaStore | 附件存储 seam |

### 7.3 三类缺口的修法差异

- **注册型**：要先有「命名提供方表」（`ctx.X.register(name, provider)`），Lab 现在是编译期单一实现——最贵。
- **调用型**：把已有 Kotlin 能力包成 ctx 方法——中等。
- **通道型**：内部队列/注册表已存在（`AgentInbox`、`setDynamicProviders`），只差对外入口——最省。

⇒ 直接后果：**「缺接口」可加接口解决，不该按「不可用」劝退**。真正「结构上无对应物、只剩不提供入口」的只有 §8 的 11 项。

---

## 8. 边界：翻不了的 11 项 + 2 类非服务级卡点

**Host 侧 9 项（结构上无对应物）**

| 项 | 为什么不行 |
|:---|:---|
| `extend/isolate/intercept/accessor/mixin` | Lab 无多 realm / 多作用域概念 |
| `agentLoop` | 主循环是单例，不可被插件替换 |
| `sessionPersistence` | 无换后端需求与 seam |
| `sessionReference` | 无跨会话引用需求 |
| `lsp` | 手机无开发场景 |
| `workflowEngine` / `webhookRuntime` | 无工作流与外部触发 seam（script + schedule 可拼，非同一契约） |
| `im` / `forge` / `execHosts` | 无 IM 来源 / 代码托管 / 远端执行需求 |
| `cua*` / `sharedTexture` / `appCastOverlays` / `claudeCodeMods` | 桌面专属（macOS 伴随、共享纹理、动画浮层、Claude Code 模组） |
| `translation` / `cotTranslation` | 无 translate 工具；LLM 可代做但非同一 seam |

**Client 侧 2 项**：`uiWorkspace` / `workspaces`（无工作区概念）、`sessions`（会话 UI 是 Compose，不给 WebView 插件数据）。

**非服务级卡点（不属于任何 ctx 键，但同样是边界）**

- **hook 拦截改写**（`tools/pre-execute` waterfall、`agent/*` 拦截）：ToolGuards 全序只读观察，不改判——这不是「缺接口」，是**安全模型不允许**（插件能改判就等于能绕过 ApprovalGate，见 §11.3）。
- **`cordis.patch.yml` 组合层**：任意顺序 / 多插件叠层，Lab 只做单插件装载。
- 桌面专属载体（Electron、托盘、全局热键）：Android 无对应物。

---

## 9. 两条硬约束（不解决就是负收益）

1. **翻译 ≠ 放权**：宿主插件是任意 Node 代码，在 proot 里可直接读写 `/mnt/lab`、起子进程、联网——绕过 `ApprovalGate` 的文件/风险审批。通用 L3 必须配隔离：专用工作目录（不 bind 整个 `/mnt/lab`）、回环 + 一次性 token、所有 Lab 能力经 RPC 过审批闸门。否则翻译器就是审批后门。
2. **版本维护税**：DSH 开发者预览期破坏性变更频繁（`dsh.compatibility.dshReleases` 已精确到 rc），需 `DshVersionCompat` 式的基线锁 + 升级重核翻译表。但这次维护的是「一张 API 映射表」，不是「完整引擎」，量级低一个数量级。

---

## 10. 路线（按 ROI 递进，每步可独立交付）

- **P0 清单翻译（便宜，先做）**：读 `package.json` 的 `dsh.*` / `peerDependencies` 做真实分类 + 插件中心诚实标签（可运行 / 仅客户端 / 需宿主 / 桌面专用）。判据直接用 §6 的档位表，不再靠 `PluginClassifier` 猜名。解决「分类像编的 + 找不到安装按钮像坏了」两个已反馈问题。**✅ 已完成（v7，2026-12-16）：口径见 §5.2「L0 落地口径」，另按用户拍板——插件中心不展示不支持的插件（原「显示全部」开关与隐藏计数已删）。**
- **P1 客户端翻译扩面**：把 host.js 里仍是 stub 的服务按 §6.5 补成真服务或明确拒绝（不再静默 UNVERIFIED）。**✅ 已完成（v8，2026-12-16）：口径见 §5.2「L2 落地口径」——timer 真实现、layout 最小真实现、uiWorkspace/workspaces 明确拒绝、sessions 降级（只读 list）、slots/changed 与 theme/change 事件真发；Kotlin 台账与插件中心运行时诊断同步展示 refused 计数。**
- **P2 宿主翻译器 spike**：proot Node + 最小 cordis 内核 + ctx RPC + **`@deepseek-ai/*` 模块壳**，只翻 `tools.register` + `systemPrompt` 追加 + `storage` 三键，拿 `dsh-background-task-coordinator` 或同型插件实测，量「一个宿主插件多少 shim 代码 / 隔离改多少」。**🧪 spike 已做（v9）+ 运行时已建（v10，2026-12-16）**：口径见 §5.2「L3 落地口径 / 产品化第 1 步」——翻译器三件套进 `assets/dsh_translator/`（1248 行）+ 壳 208 行，翻 `tools`/`systemPrompt` 两键（`storage` 实读后确认不是 KV、不翻；`attachments` 占位），`dsh-tool-deny@0.1.2` + `dsh-tool-image-gen@0.1.0` 实测 18 条断言全绿（含 HTTP 7 条）；Kotlin `DshHostTranslatorRuntime`（proot 常驻 + 令牌门 + stopAll/sweepOrphans 接线）+ `DshHostTranslatorState`（单测 4 例）。**尚未接线**：安装通道、`ToolRegistry` 动态工具、系统提示词段、插件中心宿主通道。
- **P3 按档扩表**：以 P2 数据决定 38 个近似项里哪些值得接；11 个结构性缺口（§8）一律标不可用、不提供安装入口。
- **并行便宜项（按 §7.3 三类缺口挑）**：通道型最省——`agents.inject` 接 `AgentInbox.enqueueStep`、`tools.register` 接 `setDynamicProviders`；调用型次之（compaction / sessions / schedule / goals / approval 都是「把已有 Kotlin 能力包成 ctx 方法」）；注册型最贵（先造「命名提供方表」）。

---

## 11. 承载物：哪些「在 Lab 里加」也值得（产品视角，与 DSH 兼容无关）

判据是 Lab 自己的产品价值，不是「能不能翻译插件」。

### 11.1 真没有、值得在 Lab 原生补

| 候选 | 为什么 Lab 该有（手机/眼镜场景） | 成本 | 建议 |
|:---|:---|:---|:---|
| **plan mode（只读期 + 退出审阅）** | Lab 有 73 个副作用工具（拨号/发短信/装应用/改系统设置），当前模型任何一步都能直接动；`update_plan` 只是画 DAG，没有「先只读调研 → 交计划 → 用户批准 → 才放开写」的闸门。**这是唯一一条强烈建议补的** | 中：一个模式位 + 按 `ToolRisk` 过滤工具集 + 一个审阅 UI（ApprovalGate / 灰卡可复用） | ✅ **已做（v12，2026-12-16）**：见下「计划模式落地口径」 |
| **分组预设（`agentPresets` 的 Lab 版）** | 已有分组收窄，但用户要手工一个个排除；做成「查资料」「控设备」「开发者」等预置包，一键切 | 低：纯数据（预置 `disabledTools` 表）+ 已有分组机制 | ✅ **已做（v11，2026-12-16）**：见下「分组预设落地口径」 |
| `workflowEngine`（声明式多步流程） | `save_script` 能存脚本、`schedule_agent_task` 能定时、`subagents` 能派发，缺「带重试/分支的可复用流程定义」 | 中高 | 可缓，先用 script 顶 |
| `translation`（翻译 seam） | 眼镜看外文路牌/菜单/文档是真场景 | 低中 | 看需求，vision/OCR + LLM 已能代 |
| `terminals`（持久 PTY） | 开发者向；`run_shell` 已单次执行 | 低中 | 可缓 |
| `webhookRuntime`（外部触发会话） | 手机上用通知/分享/快捷方式更自然 | — | 不建议 |

**分组预设落地口径（v11，2026-12-16，已进代码，未打包）**

- **数据层**：`ai/GroupToolPresets.kt`（纯 JVM）。规则是「用户视角类别 + 风险档 → 留不留」的纯函数，**不是手抄工具名清单** —— 新工具只要写了必填的 `category`/`risk` 就自动归位，不会漏。生产事实表由 `ToolRegistry.toolList` 派生，作用域与分组编辑对话框的清单**同一口径**（`!hidden && category != MCP`：隐藏的内部机制不被静默砍掉；MCP 走 server 粒度收窄，按 wire name 排除既看不见也留不住）。
- **6 套预设**（按「由紧到松」排序，实测排除/保留数，事实表 132 项）：纯聊天 132/0、只读顾问 86/46、查资料 113/19、文件与写作 99/33、控设备 46/86、开发者 60/72。
- **写入语义**：套用 = `disabledTools = excludedFor(preset)` **整体替换**（不碰 MCP / 技能 / 人设 / 模型）；再点一次已选中的 chip = 清空工具收窄。只产出排除表 ⇒ 结构上不可能放宽全局已关的能力（「只收窄不放宽」）。
- **UI**：`ChatSessionsDialog.GroupEditorDialog` 能力收窄区最上面一排 `PresetChip`（FlowRow，风格对齐 `SessionTraceDialog.FilterChip`）；选中态**纯由 `disabledTools` 推导**（`matched()`），不另存界面状态 —— 手工微调后自动回到「无预设选中」，界面与生效配置不分裂。下方一行说明文字：命中预设时显示该预设简介，否则显示操作提示。
- **文案**：`values/strings.xml` + `values-en/strings.xml` 各 14 条（`chat_groups_preset_*`）。
- **单测**：`GroupToolPresetsTest` 11 例（作用域过滤、6 套预设双面抽样 + 「引用工具名必须存在」防空跑、套用/选中态、喂给 `GroupToolScope`、中英文案齐全）；与 `GroupToolScopeTest`(6) / `ToolRiskMapTest`(6) 同跑 **23 例 0 失败**。

**计划模式落地口径（v12，2026-12-16，已进代码，未打包）**

- **模式位 = 会话级**：`ChatSessionMeta.planMode: Boolean = false`（索引只落 `true`，缺字段 = false；`rebuildIndexFrom` 重建回 false，与 `systemPrompt` / `groupId` 同一留白纪律）；`ChatStateHolder.setSessionPlanMode / sessionPlanMode / currentSessionPlanMode`；`AgentTurnContext.planMode`；`AiConversationService.turnPlanMode(ctx)`（UI 泳道传 null 回退当前会话位，headless 默认 false）。轮首在 `AiTurnPreparation` 冻结一次（`val planMode = !localLight && !readOnlyTools && turnPlanMode(turnContext)`），装配与执行两侧同吃这一位。
- **判据唯一**：`PlanMode.allows(name)` = `risk == ToolRisk.READ_ONLY`，`riskOf = PseudoTools.riskOf(name) ?: ToolRiskMap.riskOf(name)` —— 与 `ApprovalGate.riskOf` 逐字同义（未知名兜底 `EXTERNAL_SIDE_EFFECT` ⇒ 拒绝，fail-closed）。放行：全部只读真实工具 + 只读伪工具 `update_plan` / `ask_user` / `load_skill` / `load_skill_section` / `list_skills`；拒绝：`manage_memory` / `install_skill` / `delete_skill` / `run_code` 及全部本机/外部副作用工具。新工具只要正确登记风险档自动归位。
- **装配侧（只省 schema，不靠它兜底）**：`ToolRegistry.visibleInAssembly` 第 5 个条件 `(!planMode || PlanMode.allows(meta.name))`（与其余四条「与」关系，只收窄不放宽）；`schemasFor` / `toolMenu` 新增 `planMode` 并进 `SchemaCacheKey`（防「刚退模式工具还没回来」的缓存穿帮）；伪工具在 `AiTurnPreparation` 用 `planAllows(name)` 同口径门控（`manage_memory` / `install_skill` / `delete_skill` 排掉，`update_plan` / `ask_user` / `load_skill*` / `list_skills` 保留）。
- **执行侧闸门**：`ToolCallContext.planMode` + `ApprovalGate.preExecute(..., planMode = ctx.planMode)`；新增 `PlanModeGuard`（`id = "plan-mode"`，`sources = {CONVERSATION}`，`Deny(DecisionOrigin.PLAN_MODE)`，只读档不表态）；`ToolGuards.default()` 顺序：… `group-scope` → **`plan-mode`** → `unattended-scope` → `rate-limit` …（纯判定、排在限流与确认之前：被模式拒掉不扣配额也不弹确认；全序已逐字锁定在 `ApprovalGateTest.I3b`）；`AiConversationService` 被模式排掉的伪工具走审批闸门拿 `PLAN_MODE` 精确出路（不回「工具不存在」的误导教学），`nextStep` 新增 `PLAN_MODE` 分支。
- **提示段**：`PlanMode.SYSTEM_SECTION`（流程：只读调研 → `update_plan` 2~6 步 → 简报请审 → 批准前不写）经 `buildContextTailMessage(planModeNote = …)` 追加在**尾消息**（工具菜单之后、预算之前），不进稳定 system 头部（缓存前缀纪律）。
- **互斥/叠加**：计划模式下 `ptcMode` / `fastPathActive` / `QuickActionRouter` 直达快路强制关（`run_code` 是 LOCAL 且 PTC 全量 SDK 声明段会绕开只读收窄）；`localLight` / 无人值守（`readOnlyTools`）下 `planMode` 恒 false；只读分账在计划模式按 COMPLEX 档给足（调研轮吃只读 cap 而非动作 cap）。
- **UI**：`/plan` 与斜杠菜单「/计划模式」（别名 plan 可搜到）都是**切换**当前会话计划模式位（再输入一次/再点一次退出），**不再自动发送固定提示词**（真机反馈：灌提示词在空会话里模型只能回「没说清楚要做什么」）；清空输入框并 toast 提示后由用户直接输入任务；也支持 `/plan 你的任务` 一步开启并发送任务本身。输入区上方 `PlanModeBanner`（会话级观察，不挤 `ChatHeader` 369dp）：`计划模式（只读调研）` → 检测到 `AgentTaskStore.readCard` 有步骤后改 `计划已生成 · 点「批准执行」开始动手`，且**计划落盘后才显示「批准执行」**；2026-12-17 改**三态**（`ChatSessionMeta.planModeSince` 打点 + 任务卡 `updatedAt` 比较）：本模式内新出的计划才显示「计划已生成 · 批准执行」，进入前就存在的未完成旧任务卡改显「上次任务未完成 · 继续（退模式+重发原目标）/ 放弃（清卡）」——修复「刚开模式一句话没说就跳计划已生成」（读到的是上一任务的残留卡）。另：计划模式**禁用 ask_user**（`PlanMode.allows` 唯一例外，提示段明确「信息不足就基于假设出计划」，真机反馈：调研中弹全屏问题卡打断用户）；chip 行新增**快捷指令图标**（Bolt，点击填 "/" 并展开 slash 菜单 + `slashOpenTick` 打点，免手打斜杠）；「批准执行」= 退出模式位 + 非生成中则自动发「按计划执行」提示（生成中则仅提示本轮结束后再发，不打断在途轮）；「退出」= 仅清位。中英各 8 条文案（`chat_plan_mode_*`）。
- **单测**：新增 4 类 **22 例**（`PlanModeTest` 5 / `ToolRegistryPlanFilterTest` 5 / `PlanModeGuardTest` 8 / `ChatSessionPlanModeTest` 4）；回归 `ApprovalGateTest` 79（含 `I3b` 13 道全序）/ `GroupScopeGuardTest` 8 / `ToolRegistryGroupFilterTest` 7 / `ChatStateHolderGroupScopeTest` 11，合计 **127 例 0 失败**；`check_tool_wiring.py` 通过（README 中 ToolGuard 数由 12 改 13）。

### 11.2 已有、只是不对插件开放

见 §7.1 的四项（`ptcRuntime` / `spillStore` / `deliverables` / `agentPresets`）。

### 11.3 不做 / 不该做

- **hook 改判**（`tools/pre-execute` waterfall 让插件改审批判定）：不是「缺接口」，是**安全模型不允许**。Lab 的 ToolGuards 全序只读是对的——插件能改判就等于能绕过 ApprovalGate。要做只能在 Lab 内部挂，不对第三方开放。
- **`lsp`**：手机无开发场景；**`sessionPersistence` / `sessionReference`**：无对应需求；**桌面专属（`cua*` / 托盘 / 热键 / Electron）**：Android 无对应物。

⇒ 两条线别混：**补接口**（§7，便宜，能力大多已在）让更多 DSH 插件能跑；**补承载物**（本节）让 Lab 自己更强，优先级最高的只有 plan mode 与分组预设（后者 v11 已做）。

---

## 12. 待拍板 / 未决

1. ~~是否按 §10 的 **P0** 开工~~ → **已做（v7）**：L0 清单翻译 + 插件中心不展示不支持项。~~P1~~ → **已做（v8）**：客户端服务四档分级（真服务 10 / 降级 1 / 明确拒绝 2 / 未知 stub 兜底）。~~P2~~ → **spike 已做（v9）**：宿主翻译器 1248 行 + 壳 208 行，2 个真实插件 18 条断言全绿；**运行时已建（v10）**：`DshHostTranslatorRuntime` + `DshHostTranslatorState` 已进代码并接线生命周期。~~**待拍板：第 2 步做不做**~~ → **已做（2026-12-17 第 2 步 A/B）**：安装通道（npm tarball → `/mnt/lab/dsh-plugins/<id>`）+ `ToolRegistry` 动态工具（过 `ApprovalGate`）+ 系统提示词段接入 + 插件中心放开宿主通道（七通道）。两项收尾已拍板：`PageScope.ALLOWED_DOMAINS = DOMAIN_ALL - DOMAIN_DSH`（页面不开放宿主插件域）；`DshCapabilities` 的 `tools:register` 改 `WIRED`（宿主半已接线）。**未真机**（待打包装机验证）。
2. ~~是否做 §11.1 的 **plan mode** 与**分组预设**？~~ → **分组预设已做（v11）**：6 套预置 + 对话框 chip 行 + 单测 11 例（口径见 §11.1）。**plan mode 已做（v12）**：会话级只读期模式位 + 风险档判据 + 装配/执行两侧收窄 + 尾消息提示段 + `/plan` 入口与横幅「批准执行 · 退出」，单测 22 例新增、回归 105 例全绿（口径见 §11.1）。**真机待验**（未打包）。
3. ~~P2 宿主翻译器 spike 先拿 `dsh-background-task-coordinator` 还是别的插件？~~ → **已解**：该包 npm 404（只有 GitHub 仓），实测改用 `dsh-tool-deny@0.1.2` + `dsh-tool-image-gen@0.1.0`。
4. （遗留小项）对标报告里「107 技能文件多是 aiui-dev」措辞不准（实际 dsh-doc 45 / aiui-dev 60），是否顺手改。

---

## 附录 A 修订记录（十四轮）

| 轮次 | 起因 | 改动 | 影响 |
|:---|:---|:---|:---|
| **v1** | 两个视频插件能否装 | 三件套、Lab 现状、三形态（A/B/C）、逐项对照 | §1–§4 |
| **v2** | 「不是桥，是翻译器」「目标不是这两个插件，是所有 DSH 插件」 | 升级为四层翻译器；文案改为「所有 DSH 插件」；加索引数据 | §5.1–§5.2 |
| **v3** | 「能不能不全扫描，直接读 DSH 源码？」 | 取官方生成目录（Host/Client catalog + seam 清单）→ 约 60 个 ctx 键；建逐服务判定表（60 行）；发现 `@deepseek-ai/*` 模块面 | §5.3–§5.4、§6、§8 |
| **v4** | 「有没有其实 Lab 能做但缺接口的」 | 核实后修正：`agents`/`sessions`/`sessionProjections`/`compaction`/`subagents`/`computerUse`/`browserUse`/`web`/`schedule`/`plan`/`speechToText`/`directoryPicker`/`terminals` 等从「不可用/待核」改「近似」；新增缺接口清单与三类缺口 | §7；统计从 23/14/4 改为 近似 38 / 不可用 11 / 待核 0（终值见 §6.6） |
| **v5** | 「承载物有那些在 lab 加上也可以吧？」 | 再核出 4 项其实已有（`ptcRuntime`/`spillStore`/`deliverables`/`agentPresets`）；新增产品视角的承载物建议；确定 `ctx.settings`、`ctx.schedule` 键名 | §7.1、§11、§6.4 两处「待核」清除 |
| **v6** | 「整个整理一遍」 | 重排结构：结论摘要独立（§0）；逐服务判定合并为一篇（§6）；重复的边界表压缩为 §8 清单；四层翻译器与真源合到 §5；硬约束/路线/产品建议分到 §9–§11；新增 §12 待拍板、附录 A/B；删除正文里的「上一轮/本轮」对话痕迹 | 本文件 |
| **v7** | 「开工，最后在插件中心里，不支持的就不要显示了」 | **P0 落地**：L0 清单翻译从 ❌ 改 ✅（`DshManifest.parse` 结构化事实 → `PluginClassifier.fromFacts` → `DshPluginCenterSupport.supportOf` 唯一入口）；新增 §5.2「L0 落地口径」（判据收紧 3 处、索引描述不作数、六通道唯一集合）；插件中心删「显示全部」开关与隐藏计数，不支持的不展示；详情页加「清单判定」区块 | §5.2、§10 |
| **v8** | 「继续」 | **P1 落地**：host.js 客户端服务四档分级（timer 真实现 6 helper、layout 最小真实现、uiWorkspace/workspaces 拒绝代理、sessions 降级只读 list、未知 stub 保持 UNVERIFIED、slots/changed 与 theme/change 事件真发）；Kotlin 台账 UNSUPPORTED 分类 + `unsupportedConsumers` + `RuntimeDiagnostics.unsupportedServiceCount`；插件中心运行时诊断展示 refused 计数；新增 `test_dsh_host_client_services.js`（6 块全绿） | §5.2「L2 落地口径」、§6.5、§6.6、§10、§12 |
| **v9** | 「先推进 P2 宿主翻译器 spike」 | **P2 spike**：新增 `scripts/dsh_host_spike/` 夹具（run_spike.mjs）+ 翻译器三件套（host-translator 798 行 / mini-yaml 204 行 / module-shells 246 行），proot Node 常驻 + 最小 cordis 内核 + `tools`/`systemPrompt` 翻译 + `@deepseek-ai/*` 三个壳包（208 行）+ 回环 HTTP（token 门）；`dsh-tool-deny@0.1.2` 与 `dsh-tool-image-gen@0.1.0` 实测 18 条断言全绿（`SPIKE: ALL GREEN`）；订正：`storage` 不是 KV 不翻、`dsh-background-task-coordinator` npm 404 | §0.1、§5.2「L3 落地口径」、§10、§12 |
| **v10** | 「继续」 | **P2 产品化第 1 步（运行时层）**：翻译器三件套挪到 `assets/dsh_translator/`（随 APK，spike 夹具改为 import 资产）；新增 `DshHostTranslatorRuntime`（proot 常驻 Node、随机端口 + 令牌门回环 HTTP、`GET /health` 健康检查、`state/callTool/prompt`、`stopAll` 接进 ProotInstaller 4 处、`sweepOrphans` 接进 LabApplication 冷启动、按脚本名认领在册进程）+ `DshHostTranslatorState`（`/state` 快照解析）+ `DshHostTranslatorStateTest`（4 例，真实快照夹具）。**未接线**：安装通道 / ToolRegistry 动态工具 / 提示词段 / 插件中心宿主通道 | §0.1、§5.2「L3 落地口径」、§10、§12 |
| **v11** | 「做你觉得应该做的」（暂停 P2 第 2 步，先补承载物） | **分组预设落地**：新增 `ai/GroupToolPresets.kt`（6 套预设，规则 = 类别+风险档纯函数；作用域 `!hidden && category != MCP`；产出排除表）；`GroupEditorDialog` 能力收窄区加 `PresetChip` 行（FlowRow；选中态由 `disabledTools` 推导；套用=整体替换，再点清空）；中英 14 条文案；`GroupToolPresetsTest` 11 例。**未打包**（改的是运行时配置 UI，真机可后续随下次打包一起验） | §0.1、§11.1、§12 |
| **v12** | 「下一步」（按上轮推荐做 plan mode） | **计划模式落地**：新增 `ai/PlanMode.kt`（唯一判据 `allows(name)` = 风险档 `READ_ONLY`，伪工具优先）；会话级模式位 `ChatSessionMeta.planMode` + `ChatStateHolder` 三个 API + `AgentTurnContext.planMode` + `turnPlanMode` 回退；装配侧 `ToolRegistry.visibleInAssembly/schemasFor/toolMenu` 加 `planMode` 第 5 条件并进 `SchemaCacheKey`，伪工具 `planAllows` 门控；执行侧 `ToolCallContext.planMode` + `PlanModeGuard`（13 个 guard，插在 `group-scope` 之后）+ `DecisionOrigin.PLAN_MODE` + `nextStep` 分支 + 被排掉伪工具放行到审批闸门；`OpenAiService` 尾消息 `planModeNote` 注入 `PlanMode.SYSTEM_SECTION`；与 PTC / 闲聊快路 / 快捷直办 / 本地轻量 / 无人值守互斥；`/plan` 与斜杠菜单开启模式 + 输入区上方 `PlanModeBanner`（批准执行 / 退出 / 计划已就绪）；中英 8 条文案 + 改写 `chat_slash_plan_prompt`；README 两处 ToolGuard 数 12→13；`ApprovalGateTest.I3b` 全序更新；新增 4 类 22 例单测，回归 105 例全绿（127 例 0 失败），`check_tool_wiring.py` 通过。**v13** | 「眼镜完整联动怎么确认」→「直接用终极形态」→「查看双端日志 不对哦」 | **眼镜计划卡（方案 C）**：新增 `apps/plan-card` ink 页（480×360、纯绿波导调色板、三步徽标 ready/research/exited、6 步槽位 ✓→·、`onKeyDown` Enter=批准 / 双击 Esc=放弃、上行 `Lab.callTool('plan_card_action')`）→ `assets/aiui_apps/plan_card.aix`（2.2KB）；`ai/PlanCardBridge.kt`（onPlanModeChanged 推卡+open 带 launchParams / 退出后 2.5s closeAiuiHost；onPlanCardChanged 走 `msg` 刷新、失败回退重推；onAction approve 需 planReady 且非生成中、1.5s 防抖；discard 退模式+TTS）；接线 4 处：`ChatStateHolder.setSessionPlanMode`、`AgentTaskStore.recordPlan`、`CxrLHiRokidSession.handleAiuiToolCall` 前置拦截（不进审批链）、`AiConversationService.dispatchGlassesAsrText` 语音指令（开启/退出/批准）；`AiConversationService.pushGlassesUserText`。**code 53** 装机后真机无卡：双端日志证实眼镜零收包、手机零 `PlanCard` 日志、`cache/` 无 aix → 根因是 `setSessionPlanMode` 漏调 `onPlanModeChanged`（早先 python 补丁正则只命中旧单行体，`str.replace` 静默未命中）；**code 54** 补接线 + `session()` 兜底 `appSessionProvider` + 无会话 `Log.w`，assembleDebug ✅、装机 12:14:51 无崩溃。**未 deploy 线上**（线上仍 code 52） | §0.1、§11.1、§12 |
| **v14** | 「a➕b 多行支持 + 任务计划也进过程卡 + 行数/滚动设计 + 普通仍单行」→「开工」 | **A+B 终极联动**：**A** 弃 ink 独立卡（删 `apps/plan-card/`、`plan_card.aix`、`PlanCardBridge`，去掉 `plan_card_action` 拦截，`AgentTaskStore`/`ChatStateHolder` 改接新桥）；**B** 过程卡多行：协议尾部第 10 字段 `lines`（`done/now/todo|标题`，不升版旧端空串降级），`GlassesProcessBridge` 放行 PLAN + `encodePlanLines` + `showPlanFrame`（`frameSeq` 防旧延迟 done），`GlassToolConfirmChannel` 加 `confirmPlan`（`pc-` 前缀，超时=NOT_ANSWERED 不放弃）/`resolvePlanConfirm`/`dismissPlanConfirm` + `timedOut` 三态；新增 `PlanModeGlassesBridge`（进退模式帧、轮末 `plan:await` 待批帧、点头批准/摇头放弃/超时回「待批准」常驻、语音批准/放弃、新回合撤销）；眼镜 `ProcessTimelineController` 5 行清单容器 + 自动滚动（首屏 2.5s、每 2s 一行、250ms ease-out、到底 2s 回顶、now 立即居中、确认停滚）+ `parsePlanLines`；中英 11 条 `glasses_plan_*`；versionCode 手机 55 / RokidLink 39；`assembleDebug` ✅（自动同步内置 RokidLink v39，门禁全过），APK 123,927,298 B MD5 `8c9da164…`；**设备均离线未装机**，apk_share 已换 code 55、线上未 deploy | §0.1、§11.1、§12 |
| **v15** | 「查看日志：普通任务没自动生成任务单、眼镜没显示回复内容、说开启计划模式没开启」 | **三项真机问题修复**：① PTC 轮 `ptcSchemas` 原只取 `ToolRegistry` 真实工具，伪工具虽在绑定集但模型看不到声明 ⇒ 把 `pseudoSchemas()` 提为唯一产地供 `buildTools` 与 PTC SDK 段共用；`AiConversationService.runPtcProgram` 嵌套派发拿到 `update_plan` 结果后与顶层共用新出口 `emitPlanUpdate`（PLAN 帧 + `recordPlan`），`PTC_ONLY_INSTRUCTION` 明示先调 `tools.update_plan`。② 长任务中官方 aiapp 提前发 `TTS_AudioFinished` → 眼镜 `startNewTalk` 清掉 `activeTtsItemId`，最终 `TTS_Result` 不 `dispatchTTSToUI`（声音有、文字无）：最终下行前补发带 `AI_REPLY_MARK` 的 ASR_Result/ASR_End 重建索引，RokidLink 对该标记帧不做接管。③ `dispatchGlassesAsrText` 新增 `normalizeGlassesVoiceCommand`（去前导语气词/标点，否定句不误命中）。`GlassesVoiceCommandTest` 4 例 + `PtcRunCodeTest` 新断言，双端 175 例定向单测全绿；契约基线 `sendCustomCmd` 108→110；versionCode 手机 55→56 / RokidLink 39→40；`assembleDebug` ✅，眼镜已装 v40，手机未连电脑（apk_share 已换 code 56、SHA-256 `e2c49802…a0`、线上未 deploy） | 本轮修复 |

---

## 附录 B 关键证据锚点

**DSH 官方仓（`deepseek-ai/deepseek-harness` master）**

- `packages/extensions/cordis-host-runner/src/api-catalog.ts`（生成：`pnpm run gen-cordis-catalog`）
- `packages/extensions/cordis-client-runner/src/client/api-catalog.ts`（生成：`scripts/gen-cordis-inspect-catalog.ts`）
- `docs/capability-seams.zh.md`、`docs/architecture.zh.md`、`docs/subsystems/{settings,schedule,mcp,todo}.zh.md`
- `docs/cordis-api/{context,events}.md`

**Lab 源码（只读核查）**

- DSH 兼容层：`phone-app/src/main/assets/dsh_host/host.js`、`ai/dsh/DshCapabilities.kt`、`DshToolScope.kt`、`DshSandbox.kt`、`DshPetHostRuntime.kt`、`DshServiceBus.kt`、`PluginClassifier.kt`、`store/DshCtxServiceBridge.kt`
- 承载物：`ai/session/{ProjectionRegistry,SessionLog,SessionDump,SessionGraph,AgentSessionStore}.kt`、`ai/compaction/CompactionEngine.kt`、`ai/ptc/PtcEngine.kt`、`ai/subagent/{SubagentSlots,ReadOnlySubagent,WriteSubagent}.kt`、`ai/ToolOutputArchive.kt`、`ai/ToolOutputCheckpoint.kt`、`ai/LabFileOutputs.kt`、`ai/GroupToolScope.kt`、`ai/AgentInbox.kt`、`ai/AgentTaskStore.kt`、`ai/AgentPlan.kt`
- 工具：`ai/ToolRegistry.kt`（`setDynamicProviders` / `refreshTools`）、`ai/tools/{Browser,ScreenOp,Shell,Web,Timer,Goal,Subagent,Media}ToolProvider.kt`、`ai/Tools.kt` 等
- 索引数据：`.workbuddy/tmp/devpull/index2.json`（16956 插件 / 16 分类）
