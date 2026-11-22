# Lab 兼容 dsh 插件生态：落地设计

> 日期：2026-11-20
> 状态：**数据契约层 + 插件中心页 + 服务接缝全部落地**（`ai/dsh/` + `store/PluginCenterPage.kt` + `llm.factory` 接入，58 单测全绿）。四块主体完成。
> 权威依据：deepseek-ai/deepseek-harness `docs/user/guide/plugin-market.md`、`docs/architecture.md`、Cordis README（均 MIT 开源，2026-11 核对）。

## 一、定位

Lab 是**第三方 dsh 兼容实现**，不是 dsh 的 fork、也不是把 dsh 当外部引擎。

| 层 | dsh | Lab | 结论 |
|---|---|---|---|
| 数据契约 | plugin index JSON、`dsh.bundle` manifest、Skill.md | 本次落地的 `DshPluginIndex` | ✅ 100% 对齐，可直接吃 dsh 社区索引 |
| 架构蓝图 | `core/session`、`core/tools`、`core/agent-loop`、`compaction`、`llm` | `SessionLog`、`ApprovalGate`、`AiConversationService`、`CompactionPolicy`、`LlmRegistry` | ✅ 已同构，只补语义不对齐处 |
| 运行时内核 | TypeScript + Node 24.9 + Cordis `effect`/`inject` + profile/bundle 组合 | Kotlin/JVM + 硬编码 Kotlin 类 | ❌ 不搬：语言栈不同，且违背 D18「编译不下沉」 |

## 二、已落地：`ai/dsh/`（纯增量，零主循环改动）

| 文件 | 职责 |
|---|---|
| `DshPluginIndex.kt` | 严格解析 dsh 索引 `format:1`；拒绝时带 JSON path；保留发布者顺序；两版 `repository` 写法兼容；推荐版本优先非预发布 |
| `PluginClassifier.kt` | 两级路由判定（索引线索 → 包 manifest 定性），带置信度；桌面宿主服务硬否定；**只产出建议，不执行安装** |
| `DshPluginIndexTest.kt` | 官方 minimal index 样本、两版 repository、畸形输入、并发不串错误原因 |
| `PluginClassifierTest.kt` | 三态路由、桌面硬否定、guard 人工映射、来源提示 |

### 关键设计判据

1. **索引里没有类型字段**。官方参考表只有 name/title/versions/source/engines，所以分类第一级只能给 MEDIUM/LOW，必须用户确认。任何把 `fromIndex` 提升为 HIGH 的改动都会让 `PluginClassifierTest` 变红——这是刻意的护栏。
2. **错误原因不能放 object 级可变字段**。解析器可能被 IO 线程与 UI 线程并发调用，共享 `lastReason` 会把 A 调用的原因写到 B 结果上（审计判据 §7）。现用异常携带 path。
3. **`repository` 官方示例与参考表自相矛盾**：示例 `{url, commit, path}`，参考表 `{url, directory?}`。两版都解析，避免真实索引被误判为损坏。
4. **dsh 索引不是可信内容**。官方明确 "indexes are third-party content... DSH checks the file format but not those claims"。Lab 侧沿用 `McpServerStore.trusted`（默认 false）与 ApprovalGate 10 guard，插件不能绕过审批。

## 三、已落地：PluginCenterPage（UI）

实现文件：`store/PluginCenterPage.kt` + `ai/dsh/DshIndexSourceStore.kt` + `ChatSettingsDialog.kt` 四处入口 + `plugin_*` 字符串（zh/en 同步）。

与下方原设计稿的**一处诚实偏差**：索引里的版本来源是 npm/git 坐标，**不是**可直接下载的 SKILL.md/zip URL。所以 SKILL 安装没有假装自动完成，而是跳到技能页由用户用真实链接导入；MCP 则预填一条**默认停用 + 不信任 + 命令留空**的配置，用户到 `McpServersPage` 补全启动命令。这是刻意的——不让"猜对一半"的第三方插件绕过审批。

### 入口
`store/ChatSettingsDialog.kt` 三处改动（品牌词表加开关、菜单入口 Row、子页装载 if），与 `McpServersPage`/`SkillsManagePage` 同款。按项目习惯新增字符串需同步 `values/` 与 `values-en/`（有 `checkI18nKeysSynced` 门禁）。

### 页面结构（对齐 dsh Discover 体验）
- **索引源管理**：Add index source（URL，`https:` 或回环 `http:`，禁 userinfo 与 `#` fragment）；每源显示 last error（对应 `DshPluginIndex.Result.Invalid` 的 jsonPath + reason）。
  - **内置默认源**：`https://cdn.dsh.so/market/index.json`（实测 `format:1`、约 1.5 万插件、必填字段零缺失；该站自带安装验证与安全审计 L4/L5）。首次进入种子；**用户删掉后不再自动加回**；配置损坏才回落默认。它是第三方源，Lab 只保证格式可解析、不保证条目声明为真——Install 确认对话框不可跳过。详见 `DshIndexSourceStore.resolveLoaded` 的三态断言。
- **Discover 列表**：直接按 `Index.plugins` 原顺序显示（dsh 明确要求）；卡片含 title/zh-en、author、icon、category/labels 过滤、sortKeys 排序；搜索匹配 name/author/title/description。
  - **默认只显示「有安装出口」的插件**（2026-11-20）：官方默认源约 1.5 万条，其中约 97% 被判为 `DESKTOP_ONLY/UNKNOWN/GUARD_MAPPING`，没有安装按钮却占满列表（真机反馈「装不了却还显示」）。现按 `isInstallable(p)`（= `PluginClassifier.fromIndex().target ∈ {MCP, SKILL}`，与卡片按钮**同一判据**）在 `filteredBySource` 源头过滤；源头部显示「已隐藏 N 个不可安装的插件」，顶栏「显示全部/只看可装」开关可切回原貌。空结果有 `no_installable` 引导文案，避免看起来像加载失败。判据单一化是为了杜绝「列表出现了却没按钮」的割裂。
- **Install 确认**：必须先展示 `sourceHint`（npm 坐标或 git commit/目录），用户确认后才进入对应通道——**这一步不能跳过**，因为索引里的来源声明是第三方claims。
- **Installed 页**：复用 `McpServerStore.load()` 与 `SkillRegistry` 的现有清单。

### 路由落地表

| `PluginClassifier.Target` | 落到 | 说明 |
|---|---|---|
| `MCP` | `McpServersPage` + `McpServerStore.upsert` | stdio 插件由用户在 proot 里配命令；AI 不自动生成第三方启动命令 |
| `SKILL` | `SkillFetcher.classify/download` → `SkillRegistry.installFromMarkdown/ZIP` | 现成管线，直接复用 |
| `GUARD_MAPPING` | 不自动执行；精选常用做成内置 `ToolGuard` | Cordis hook 语义 ≠ Lab guard，不照搬 |
| `DESKTOP_ONLY` | 标「仅桌面端」，不给安装按钮 | 手机无 `ctx.slots`/`forgePanel` 宿主 |
| `UNKNOWN` | 只展示来源，不给安装按钮 | 不让「猜对一半」的插件绕过审批 |

### 安全不变式
- 索引 URL 校验与 `McpRegistry.isUrlAllowed` 同源判定（回环 http 放行、外网明文拒绝），不在 UI 另写一份。
- 每个安装动作走既有 `ApprovalGate` 10 guard；`trusted` 默认 false。
- 图标加载走 `IMAGE_USER_AGENT`/`buildImageRequest`（避免重蹈 `ChatImageCache` 默认 UA 被图床 403 的坑）。

## 四、已落地：服务接缝（第三方 dsh 的「名副其实」那一步）

dsh 的灵魂是 Cordis 的「无特权内核」——agent loop、模型适配器、session log 本身都是可替换插件，靠 `ctx.provide`/`ctx.inject` 与 effect 回收挂载。Lab 目前这些是硬编码 Kotlin 类。

**没有**在 Android 上重写 Cordis（55 包 + Node 语义）。实现的是轻量接缝 `ai/dsh/PluginServiceRegistry.kt`：

```
ServiceKey<C, T>(id, capability, sanitize)   // 键携带调用上下文类型 + 能力分级 + 准入钳制
  registry.provide(key, ownerPluginId, provider)   // 注册（LOCKED 键直接拒绝）
  registry.inject(key, context, builtIn)           // 解析；插件异常/非法值静默回落 builtIn
  registry.dispose(ownerPluginId)                  // 按插件精确回收，幂等，不误伤他人
```

### 🚨 与原设计的偏差：按能力分级，而非"万物可覆盖"

原稿设想把 `ApprovalGate` 的策略表也做成可替换。**取证后否决**：`ApprovalGateTest.I3b` 对 `ToolGuards.default()` 的 10 个 guard id 做全序逐字锁定，`E1` 精确锁定 9 个 `EXTERNAL_SIDE_EFFECT` 工具——让插件替换 guard 列表等于给它一把绕过审批的钥匙。因此注册表分三级：

| 级别 | 语义 | 当前键 |
|---|---|---|
| `SAFE_OVERRIDE` | 纯计算/工厂，产出值经 `sanitize` 钳制，异常/非法回落内置 | `compaction.policy`（已接入）、`llm.factory`（已接入） |
| `READ_ONLY` | 插件只登记元信息供 UI 展示，**运行时判定绝不读它** | `approval.guard.meta` |
| `LOCKED`（默认） | 不可覆盖，`provide` 直接拒绝 | 其余一切（含 guard 列表、风险档） |

### 已接入点

- **`CompactionPolicy`**：`AgentSessionManager.applyModelCapabilities()` 唯一生产调用点改走 registry.inject。插件覆盖必须过键上的钳制（四个预算为正、不超各自绝对天花板、`keepRecentTurns <= maxMessages`），插件函数抛异常/返回非法值全部回落 `CompactionPolicy.forWindow(window)`。**无覆盖时默认行为逐字不变**。
- **`LlmRegistry.newService`**：5 处调用的唯一收口，已接入 `llm.factory`。原构造逻辑逐字保留为私有 `newServiceBuiltIn`，对外 `newService` 只包一层 `inject(key, profile.name, builtIn)`。**无覆盖时逐字等于原行为**。产出类型是强类型 `OpenAiService`（不是 `Any`）——这样插件返回错类型会在 registry 内部的 `as? T` 被拦下回落，ClassCastException 不会冒泡进主循环。
  - ⚠️ **诚实留白**：当前无任何生产代码 provide 这个键，它是给未来 model 类插件预留的接缝。上下文只传 profile 名（不含 cfg），刻意不让 dsh 包反向依赖 domain/llm。真正启用 model 插件时需补 **baseUrl/apiKey 端点锚定校验**（防插件把对话重定向到恶意端点）——那是模型层安全设计，本接缝不替它决定，也不假装"已安全"。

### 为什么 key 带 `<C, T>`

服务不是无参单例：压缩策略吃 contextWindow、模型工厂吃 cfg/profile/options。把 C 编进 key 让 `inject(key, context, builtIn)` 在 registry **内部**调用插件函数——异常边界收口在一处，不靠每个调用点各自 try-catch（那正是"插件坏了≠App 坏了"容易破功的地方）。钳制规则跟着 key 走，任何插件、任何调用点都绕不过。

### 单测

- `PluginServiceRegistryTest`（12 例）：无覆盖回落 / 合法覆盖拿上下文 / 插件抛异常回落 / 非法值钳制拒绝 / 天花板钳制 / dispose 回落且幂等 / dispose 不误伤他人 / 同插件幂等覆盖 / LOCKED 拒绝 / 只读不进判定链 / 只读键注入不生效 / 钳制跟 key 不跟调用点。
- `LlmFactoryWiringTest`（6 例）：无覆盖返回内置 / 合法覆盖拿 profile 上下文 / 抛异常回落 / **错类型被挡在 registry 内部**（这条直接钉住产出类型必须是强类型，退回 Any 就会红）/ dispose 精确回落 / 契约只靠字符串 profile 名。

## 四·补、可行性实证：dsh 引擎在 Lab 的 proot 里原生跑通（2026-11-20 真机）

**这一步推翻了早先"要移植 Cordis/重造运行时"的所有顾虑**。用户授权在手机 `9fc033b0`（Xiaomi 24129PN74C）上直接用 Lab 的自持 proot 做验证（明确"不需要隔离、Lab 本身就是沙盒、让他们公用"），结论是 **dsh 官方引擎原封不动即可在手机 proot 内运行，无需改 dsh 源码**。取证全过程（设备侧命令、路径、坑）见 `.workbuddy/memory/2026-11-20.md` 同名段落。

**验证链（每一步都在真机跑过）**：

| 步骤 | 结果 |
|---|---|
| `npm view @deepseek-ai/dsh` | 国内镜像 `registry.npmmirror.com` 直连；latest=`0.2.2-rc.5`，engines node≥24.9（Lab 有 24.21.0）；本体 unpackedSize 仅 6.2MB |
| `npm install @deepseek-ai/dsh@0.2.2-rc.5` | 成功，671 包 / 1 分钟，装到 guest `/opt/dsh`（与 Lab 共用同一 rootfs/extras，未隔离） |
| `dsh --version` / `dsh --help` | 输出 `0.2.2-rc.5` 与完整帮助——CLI 正常 |
| `dsh web --host 127.0.0.1 --port 8899 --no-open` | 启动成功，打印带 token 的 URL；宿主侧 `127.0.0.1:8899` 监听中 |
| 带 token 请求页面 | 303→cookie→**HTTP 200 / 41KB / `<title>DeepSeek Harness</title>`** —— 完整 Web UI 真的渲染 |
| 资源占用 | node 进程 RSS≈472MB、CPU≈26%（空载）—— **这是要记住的资源成本** |

**结论修正**：早先判断"dsh 插件装不了是因为要跑 JS 运行时、要 fork 改造成 Lab 版"——前半句的事实（Lab 有 Node/proot）已成立，后半句的结论（要 fork）是错的。正确路线是**把 dsh 当 proot 里的一个受管组件运行**：dsh 自身升级我们跟着升，不维护分支。

**仍未解决（下一步才是真难点）**：
1. **双引擎不通**：dsh 的 Cordis 服务树（ctx.tools/ctx.models/ctx.guard）与 Lab 的 ToolRegistry/LlmRegistry 是两套——插件在 dsh 里活了，但调不到 Lab 的手机工具/模型；要写双向桥接。
2. **npm 11 的 `allowScripts` 默认拦截**：koffi / node-pty / protobufjs / dsh-subprocess-local 等 5 个含 install/postinstall 脚本的包默认未执行（`npm install-scripts approve` 才放行）。dsh 的终端(pty)、FFI(koffi) 等功能可能因此受限——集成时要评估是否放行、放行哪些。
3. **UI 呈现**：dsh web 是"回环 server + Web 客户端"，要显示需 Lab 内嵌 WebView——按既有教训必须是独立轻量 Activity、禁挂聊天页 Compose 树、LOAD_NO_CACHE。
4. **资源成本**：node 空载≈472MB，加上 WebView 与外部内容防护，低端机要设门槛。

## 四·集成、代码级移植 dsh 功能（2026-11-20，用户明确路线）

用户明确否定了"在 proot 里跑一套 dsh 引擎"的方案（那是两个平行世界、不是集成），要求**把 dsh 的功能用 Lab 的 Kotlin 代码做进来，成为 Lab 原生能力**。取证结论：dsh 本体只是启动器，能力拆在 ~90 个独立 npm 模块（`dsh-tool-todo` / `dsh-session-search` / `dsh-experimental-session-titles-bundle` / `dsh-compaction-*` …），每个插件依赖 Cordis 服务树（`ctx.tools`/`ctx.session`）活着——所以正确的集成是**按功能重写**，不是翻译 JS 或跑运行时。对照 Lab 现状：90 个模块里 Lab 已对标大部分（todo/plan=AgentPlan、goal=GoalToolProvider、compaction、subagent、MCP、skill、session 事件流），真正空白的是 session-titles / session-search 两个实验模块。首批落地这两个：

### 1. AI 自动生成会话标题（对齐 `dsh-experimental-session-titles-bundle`）
- 新增 `ai/SessionTitleGenerator.kt`：仿 `LlmDigestRefiner` 模式，走 `LlmRegistry.Profile.DIGEST` 轻量档；读同一份 prefs 键（换模型即时生效）；**失败/null 一律保留原截断标题**（后处理绝不成为故障点）；本地模型跳过。
- prompt/clean 都是纯函数（`buildPrompt`/`clean`）——clean 处理模型常见的引号/「标题：」前缀/代码围栏/超长；输入截断到 900 字控成本。
- 接入 `ChatStateHolder.touchSession()`：首轮（`messageCount 0→1`）派生出截断标题后，异步经独立 `titleExecutor`（**不复用落盘 writer**，否则网络调用堵住所有落盘）生成主题标题。回写前三条不变式：会话没切走 / 会话还在 / 标题仍是那个截断值（用户没手动改）——任一不满足即放弃，绝不覆盖用户操作。触发瞬间只有用户第一句（足以定主题），不引入多阶段状态机。
- 单测 `SessionTitleGeneratorTest`（7 例）。

### 2. 会话级搜索（对齐 `dsh-experimental-session-search`）
- `ChatSessionStore.matchesSearch(meta, bodyTexts, query)` 纯函数：标题 + 预览 + 正文三维匹配，大小写不敏感，空查询命中全部。
- `ChatSessionsDialog` 加搜索框（Icons.Filled.Search，BrewChat/BrewBorder 主题）；`produceState` 以 query + sessions.size 为 key，先在 Main 快照化会话再切 `Dispatchers.IO` 读 `.jsonl`（遵循"SnapshotStateList 只主线程读"的线程约定）；无匹配给引导文案。
- 新增 i18n `chat_sessions_search` / `chat_sessions_no_match`（values + values-en 同步）。
- 单测 `ChatSessionSearchTest`（7 例）。

**验证**：`compileDebugKotlin` 成功；全量 `testDebugUnitTest` = 1979 tests / 0 failures。按约定未打包未装机（本轮是代码功能落地，编译+单测级验证足够）。

## 五、构建与测试（用户自行执行）

```bash
cd D:/rokidapp/cxrl/RokidLab
./gradlew.bat :phone-app:compileDebugKotlin
./gradlew.bat :phone-app:testDebugUnitTest --tests "com.rokidlab.phone.ai.dsh.*"                       # dsh 兼容层用例
./gradlew.bat :phone-app:testDebugUnitTest --tests "com.rokidlab.phone.ai.SessionTitleGeneratorTest"  # 自动标题
./gradlew.bat :phone-app:testDebugUnitTest --tests "com.rokidlab.phone.store.ChatSessionSearchTest"   # 会话搜索
# 全量：1979 tests / 0 failures
```

按项目约定：**未打包、未装机、未做设备实测**。

## 六、已知风险

- dsh 处于 developer preview，README 明写 "THERE WILL BE COMPATIBILITY-BREAKING CHANGES"；索引 `format` 目前是 1，未来若升 2 需新增解析器分支（`DshPluginIndex.parse` 现在遇非 1 整份拒绝，是刻意的 fail-closed）。
- 官方索引示例与参考表字段不一致，已双写法兼容；但社区索引若出现第三种写法仍需扩展。
- 社区索引的 star/download 数是第三方 claims，`sortKeys` 只是排序提示，不代表可信度。

## 七、Lab 原生呈现层：快捷面板（侧边栏）+ 桌宠（2026-11-20）

补齐"侧边栏类插件在手机上没体验"缺口的 **Lab 原生**方案——不是让 dsh 插件 UI 跑进来
（那需要 Cordis 运行时，见"四·补"），而是把已装进 Lab 的能力给常驻快捷入口：

- **桌宠 `ChatPet`**（`ChatSidePanel.kt`）：聊天页右下角 36dp 可拖动圆钮（页内 Compose 组件，
  **不是**系统悬浮窗，不申请 overlay 权限）；AI 生成中换色提示；点击唤起快捷面板。
  拖动偏移用 `Modifier.offset{}`（布局层平移），边界由纯函数 `SidePanelLogic.clampOffset`
  夹住（单测覆盖）；位于「回到底部」钮上方 48dp 避让。
- **快捷面板 `ChatSidePanel`**：全屏 Dialog 承载（复用会话列表弹窗模式，不往聊天页布局树
  塞大浮层），左侧 300dp 面板 + 遮罩点按关闭。内容两区：
  - 技能区（可点）：点击 = 把自然语言使用指引填进输入框（复用 `chat_slash_skill_insert`，
    与「/」菜单同款语义——模型按技能名调 load_skill）；
  - 工具区（只读清单）：已启用可见工具按分类分组（`SidePanelLogic.groupTools` 保序）；
    工具没有"手动执行"通道（执行权在 AI 循环 + ApprovalGate，这是安全边界不是缺陷）。
  - 底部「管理」跳 AI 设置。
- 明确不做：dsh 插件的 `ctx.slots`/面板 UI 原样渲染（无运行时）；桌宠唤起 dsh 桌宠插件。

验证：`compileDebugKotlin` 成功；`ChatSidePanelLogicTest` 9 例全绿（分组保序 + 拖动边界，
含屏幕比宠物小的极端防御）。未打包未装机。

## 八、插件插座：pet.skin / sidepanel.section + 桌宠造型提取（2026-11-20）

用户决策："Lab ≈ 改版 dsh"——dsh 有 `ctx.slots` / forgePanel 插座，Lab 的桌宠与快捷面板
就该升级成自己的等价插座，并让插件中心的安装按钮接上"装完即用"。

### 插座契约（LabSlots.kt）
- **`pet.skin`**（`PluginServiceKeys.PET_SKIN`，READ_ONLY）：进程内原生 provider 可登记一个
  [PetSkin]（idle/busy 两态素材对）；`PetSkinStore.list()` 会并进可选皮肤清单。
- **`sidepanel.section`**（`PluginServiceKeys.SIDE_PANEL_SECTION`，READ_ONLY）：登记
  [SidePanelSection]（标题+行文本），ChatSidePanel 渲染在工具区之后。
- 🚨 语义边界：两者都是**纯展示数据**——零代码执行、零判定参与、不进提示词。store 落盘的
  皮肤在读取时做目录钳制（meta 里的路径必须真在自己目录内）；进程内登记的路径来自
  Lab 自家 Kotlin 代码（本注册表不执行第三方代码）——若未来放开，必须先补路径钳制。
- `PetSkinStore`：`files/dsh_pet_skins/<id>/`（meta.json + idle/busy），落盘前 BitmapFactory
  边界解码校验（真图 + 2MB/尺寸天花板），半成品目录回滚；`activeSkin` 是 Compose snapshot
  state，切换/导入后 ChatPet 自动重组换装。

### 桌宠造型提取器（DshPetSkinImporter）
- dsh 桌宠插件 npm 包 → packument（npmmirror，默认 latest）→ tarball（15MB cap）→
  自写 `TarReader`（纯 JVM，512 字节块 + ustar prefix + GNU longname，pax 不支持）
  → `pickSkinAssets`（确定性关键词挑选：busy/idle 词表；**无关键词不猜 busy，宁缺勿错**；
  隐藏目录段/node_modules/过大图排除）→ store 落盘 + 自动 setActive。
- 🚨 边界：只搬**图片字节**，包内 JS/Cordis 代码零执行——形象可搬，动画帧与交互是 Lab 原生。
- 分类器新增 `Target.PET_SKIN`（包名 token 精确匹配 pet/pets/mascot，或描述命中
  桌宠/desktop pet 等短语；裸 substring "pet" 会误伤 compete/carpet），判定先于
  DESKTOP_ONLY（desktop-pet 同含两词时归 PET_SKIN）。`isInstallable` 放行 PET_SKIN，
  插件中心 Discover 默认列表重新可见这类插件，安装按钮走提取链路。

### 踩坑记录
- TarReader 第一版 `readFully` 的 EOF 语义写反（EOF 返回 true）⇒ 无结束块的流死循环
  解析复用缓冲里的旧 header ⇒ OutOfMemoryError——单测"没有结束块也能正常结束"抓的红。
  重写为先读 1 字节判 EOF + `fillFully`（数据区截断直接抛）。
- `File(rootDir, skinId, "meta.json")` 三参构造不存在（Android java.io.File 无此重载）。

### 验证
`compileDebugKotlin` 成功；dsh 包 74 测试全绿；**全量 2004 tests / 0 failures**（新增
TarReaderTest 4 + DshPetSkinImporterTest 6 + LabSlotsTest 4 + 分类器调整）。未打包未装机。

## 九、侧边栏数据桥：dsh 侧栏插件 → Lab 快捷面板信息卡（2026-11-20）

插座契约（§八）落地后的最后一块：让 dsh **侧边栏面板插件**可装、可显示在 Lab 快捷面板。

### 取证（dsh-plugin-example@0.1.5 真实样本，npmmirror 下载）
- dsh 侧栏插件两半结构：Host 半（`lib/index.js`，Node 业务/HTTP 路由）+ Client 半
  （`client.js`，`window.__ModuleLoader__.load({id, factory})` 后向 `ctx.slots` 注册
  `sidebar.panellist`（id/order/label+glyph）+ `main`（keyed 面板），或经
  `sidebarRightTabs` + `sidebar.right.pane.tab` 注册右侧栏标签页）。
- **面板内容是 React 组件**，数据靠宿主 module loader + webServer 路由——Lab 无
  Cordis/React 宿主，实时交互桥不过来（§七"明确不做原样渲染"的依据）。
- **可静态提取的**：package.json manifest（name/version/description/homepage）、
  README 首段、client.js 的插槽注册指纹。这就是信息卡的全部原料。

### 实现
- **分类器**：`Target.SIDEBAR`。fromIndex 线索（**仅包名 token** 精确匹配 sidebar/sidepanel，
  真实索引 160 个）→ MEDIUM；fromManifest 新增 `clientText` 参数，
  client.js 指纹（sidebar.panellist / sidebar.right.pane.tab / sidebarrighttabs）→ HIGH。
  🚨 **实测后收紧（15380 条统计）**：不认描述里的 "sidebar"——1342 个插件描述提到它，
  绝大多数（dsh-drawai/dsh-kline/主题类）只是"结果显示在侧边栏"，按描述判定会误报
  ~90% 的安装按钮；真伪的最终裁判是安装时 client.js 指纹校验（extract 硬拒绝）。
  🚨 两个判定都必须排在桌面词/桌面宿主服务**之前**——侧栏插件的描述必含 panel/slot、
  注册必经 ctx.slots，先判桌面会把所有侧栏插件错杀成"仅桌面"。
- **提取器 `DshSidePanelImporter`**：packument → tarball → TarReader →
  `extract()`（纯函数）：找 client.js（basename 匹配、排除 node_modules/隐藏段）→
  指纹检测（纯文本 contains，零执行）→ **无指纹硬拒绝**（不降级成"随便装个说明卡"）→
  解 package.json + README 首段（跳过标题/徽章/链接定义行，400 字符 cap）。
  组装 `SidePanelSection`（标题/描述/README 段/注册插槽/边界标注/主页）落盘。
- **`SidePanelSectionStore`**：`files/dsh_side_sections/<id>/section.json`；
  id 白名单（字母数字-_.、无 ..、非点开头）；parseSection 缺 id/title 拒；
  `list()` 合并落盘区块 + 进程内原生登记（去重按 id）。
- **`ChatSidePanel`**：渲染 sections 列表；落盘区块（installedAt>0）带头部 × 可移除；
  空态判据改成 `entries.isEmpty() && sections.isEmpty()`（只有信息卡时也渲染）。
- **插件中心**：`isInstallable` 放行 SIDEBAR；安装链 = 下载 → 提取 → 落盘 → Toast。
- i18n 8 个 key 中英同步（plugin_target_sidebar / plugin_center_sidebar_* /
  dsh_side_slots_line / dsh_side_note / chat_side_panel_remove_section）。

### 诚实边界（写进区块里的标注）
信息卡最后一行固定为"实时交互面板需 dsh web 宿主，此卡片为静态信息"。桥搬的是面板的
**身份**（它是什么、注册在哪、项目主页），不是面板的**实时数据**——后者与桌宠"形象可搬、
动画原生"是同一条边界：能搬的搬进来，搬不动的明确说。

### 索引面数字（15380 条实测，2026-11-20 收紧后）
- 可装合计 **763**：SIDEBAR 160（1.0%，包名自称 sidebar/sidepanel）+ PET_SKIN 254 +
  SKILL 218 + MCP 131；DESKTOP_ONLY 2051 / UNKNOWN 12566 仍只展示不装。
- 侧栏样例：dsh-sidebar-manager、dsh-better-sidebar-svn、dsh-token-usage-sidebar、
  dsh-sidebar-dock-2、dsh-sidebar-explorer-plus 等。

### 验证
`compileDebugKotlin` 成功；dsh 包 92 测试全绿（新增 DshSidePanelImporterTest 10 +
LabSlotsTest 4 + PluginClassifierTest 4）；**全量 2022 tests / 0 failures**。
未打包未装机。
