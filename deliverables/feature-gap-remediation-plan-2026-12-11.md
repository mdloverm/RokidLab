# RokidLab 功能落差整改方案（全量）

> 2026-12-11 · 基于 README 宣称逐条追到实现末行（读降级分支与常量，不以 grep 命中下结论）
> **执行结果见文末 §6**：第 1、2 批已实施并通过全量编译/单测/门禁；第 3 批经双边取证建议砍掉；第 4 批 A/B 经核实代码本就存在。全程未打包、未装机、未设备实测。

---

## 0. 判据与结论

**核心判断**：Agent 内核（RAG 的 BM25/idf+RRF、MCP OAuth 全套 RFC、12 道审批 guard、效果核验、jtokkit 真 BPE）是真做进去了，不是空壳。落差集中在**用户可感知的 7 个点**——它们共同造成"抄概念、细节差"的印象，因为恰好都是用户会碰到或读到的地方。

整改原则（按此排序，不平均用力）：

1. **先修"客观错误"**（数字、名不副实的宣称）——零风险、立竿见影。
2. **再修"降级静默"**（用户不知道功能没生效）——小改动、解决"RAG 没用"的核心投诉。
3. **然后补"真缺口"**（多模型分工、检索质量）——中等工程、能力真实增长。
4. **最后处理"大坑"**（AIUI 规则见底、OCR 16KB）——分阶段，避免一次掀桌。

**明确不做（YAGNI）**：不引入 ANN/向量数据库（暴力点积在个人库规模下够用）；不做 mem0 式实体关系图记忆（工程量大、收益不明确）；不引入真中文分词库（体积与维护税高，2-gram+长度归一化已够）；不接外部引擎/Shizuku（已拍板）。

---

## 1. 优先级矩阵

| 编号 | 问题 | 分档 | 优先级 | 改动量 | 风险 | 用户感知 |
|---|---|---|---|---|---|---|
| P0-1 | README 数字过期 | 🔴 | **P0** | 极小 | 无 | 高（客观错误） |
| P0-2 | 向量降级静默 / 默认不可用 | 🟡 | **P0** | 小 | 低 | 高（"RAG 没用"） |
| P1-1 | BM25 缺长度归一化 | 🟡 | P1 | 小 | 低 | 中（检索质量） |
| P1-2 | 无多模型分工 | 🟡 | P1 | 中 | 中（配置迁移） | 中（真缺口） |
| P1-3 | AIUI 靠文档规则+静态闸门兜底 | 🔴 | P1 | 大（分阶段） | 中 | 高（体验最差） |
| P2-1 | OCR "完全离线"名不副实 + 16KB 崩溃 | 🔴 | P2 | 中 | 中（依赖升级） | 中 |
| P2-2 | "mem0 式记忆"措辞 | 🟡 | P2 | 极小 | 无 | 低 |

---

## 2. 逐条整改方案

### P0-1　README 数字与措辞对账

**现状证据**（`README.md`，已逐行核实）：
- "内置 12 家供应商预设" → 实际 `ProviderCatalog.PRESETS` 有 **14** 家（原 12 家 + WorkBuddy + Trae 两个 OAuth 原生供应商）
- "100+ 个工具 / 18 个域" → `check_tool_wiring.py` 实测 **132** 个声明工具（另 1 个动态 provider）
- "10 个 ToolGuard" → `ToolGuards.default()` 实际 **12** 道
- "完全离线"OCR → 首次需从 Gitee 下载 3 个 onnx 共约 15.4 MiB

> ⚠️ **数字陷阱（2026-12-11 开工时修正）**：初版审计把供应商预设误报成 29——那是 `check_tool_wiring.py` 的**工具 provider 数**，恰好与 `ModelPresets.kt` 规则数都是 29，与"LLM 供应商预设"无关。三者含义不同，门禁必须各读各的源：`ProviderCatalog.PRESETS`（供应商=14）/ `check_tool_wiring`（工具=132）/ `ToolGuards.default()`（guard=12）。

**改法**：
1. 直接改三处数字为 14 / 132 / 12，OCR 措辞改为"首次联网下载模型，之后离线可用"。
2. **根治**：把数字变成派生值而非手写。给 `check_tool_wiring.py` 增加 `--check-readme` 模式（或新增 `scripts/check_readme_counts.py`）：从 `tools()` / `ToolGuards.default()` / `ModelPresets` 派生出数量常量，正则比对 README 对应句子，对不上即以非零码退出，挂到 `preBuild`（与现有 `checkReadmeVersionSynced` 并列）。
3. 措辞同步："mem0 式评分淘汰"→"价值评分淘汰（importance + 访问热度 + 新近度）"；"BM25 + 向量语义双路召回"→如实注明"语义通道需配置嵌入模型后启用"。

**影响面**：`README.md`、`scripts/check_tool_wiring.py`（或新脚本）、`build.gradle.kts` 的 preBuild 依赖。

**验收**：`python scripts/check_tool_wiring.py --check-readme` 返回 0；故意改错一个数字应返回非零（验证门禁真的生效，不是假绿）。

**风险**：无。这一步纯文档+脚本，不动运行时代码。

---

### P0-2　向量检索"默认不可用 + 降级静默"

**现状证据**（`KnowledgeBase.kt`）：
- `vectorCandidates()` 首句 `if (!snap.ready) return emptyList()` —— `EmbeddingSettings` 未配 baseUrl/apiKey/model 时语义通道整条缺席，用户无需任何提示就退回纯 BM25。
- 块数 `> VECTOR_SCAN_MAX_CHUNKS(6000)` 时仅 `Log.w` 后返回空列表，**UI 无任何提示**。
- 每次检索远程嵌入一次，网络失败被 `searchHits` 的 `runCatching` 吞掉，同样静默降级。

这就是"我配了知识库，RAG 怎么跟关键词搜索一样"的根因。

**改法**（三步，渐进）：

1. **降级可见化**（必须先做，最小改动）：
   - 新增 `enum class VectorChannelStatus { READY, NOT_CONFIGURED, MODEL_MISSING, OVER_LIMIT, EMBED_FAILED, BACKFILL_NEEDED }`。
   - `vectorCandidates()` 返回 `VectorResult(candidates, status)` 或暴露一个 `KnowledgeBase.lastVectorStatus(context)`；`searchHits` 无论走哪条路都写状态。
   - 知识库设置页/检索结果处显示当前状态，例如"语义检索：未配置嵌入模型（点此配置）""语义检索：块数 7200 超 6000 上限，已临时降级为关键词检索"。
   - **判据**：用户任何一次检索都能回答"语义通道这次到底生效没有"。

2. **一键启用**：
   - 复用主对话 LLM 配置作为 embedding 默认来源——若已配置的 OpenAI 兼容端点支持 `/embeddings`，自动探测（发一个 1 字探针）并预填 `EmbeddingSettings`，用户只需点一次"启用并重建索引"。
   - 一键触发 `backfillEmbeddings()`，带进度与失败重试；完成后状态自动变 `READY`。

3. **抬高上限（可选）**：
   - 6000 块暴力点积的瓶颈是内存（约 24MB 临时 BLOB），不是算力。改为流式分批点积（每批 500 块，内存降到约 2MB），上限可从 6000 提到 ~30000，覆盖绝大多数个人库。
   - 不引入 ANN，保持"简单可审计"。

**影响面**：`KnowledgeBase.kt`、`EmbeddingSettings.kt`、知识库设置页 Compose、`KbHit`/检索结果数据结构（若携带状态）。

**验收**：
- 未配置模型时检索，UI 明确显示降级原因；
- 配置+backfill 后，同一查询命中语义专属结果（可用一篇"只有语义相近、无关键词重合"的测试文档验证）；
- 造 6500 块库，确认提示超限而非静默。

**风险**：低。状态位是加法，不改检索结果排序语义；`backfill` 注意遵守"迁移绝不删库"的既有约定。

---

### P1-1　BM25 补长度归一化

**现状证据**（`KnowledgeBase.kt` `scoreTextHybrid`）：
评分为 `Σ idf(t) × tf·(k1+1)/(tf+k1)`，只有 k1 饱和项，缺标准 BM25 的长度归一因子 `(1−b+b·dl/avgdl)`。后果：长块因词多虚高、短块精确命中被压低；中文 `tokenize` 固定 2-gram，专有名词/长文档检索精度低于正牌实现。

**改法**：
1. 加常量 `BM25_B = 0.75`，评分式改为
   `idf × [tf·(k1+1)/(tf + k1·(1−b+b·dl/avgdl))]`（或等价的乘性归一，选一种并写单测锁定）。
2. `dl`（块长）与 `avgdl`（库平均块长）从 SQL 直接聚合：`SELECT AVG(LENGTH(text)) FROM chunks` —— **不改 schema**。df 统计查询顺带带出 avgdl，零额外往返。
3. 中文 2-gram 保持（不引入分词库），但阻断一个已知缺陷：查单字（1 个汉字）时 2-gram 切不出任何 token → 词法通道空。补一条"查询仅 1 汉字时降级为单字 token"，让"查'猫'"这类输入能命中。
4. 写纯函数单测（`internal` 可测），锁定 idf/长度归一/大小写不敏感三处口径。

**影响面**：`KnowledgeBase.kt`（`scoreTextHybrid`、df 聚合查询）、对应单测文件。

**验收**：造"长块堆词 vs 短块精确命中"用例，确认短块不再被长块压过；单字查询能命中；全量单测绿。

**风险**：低。评分公式变化会重排结果，建议改后跑一遍现有检索回归用例对比，确认无大面积退化。

---

### P1-2　真·多模型分工

**现状证据**（`LlmRegistry.kt`）：
`Profile` 四档 `CHAT / BACKGROUND / SUBAGENT / DIGEST`，`newServiceBuiltIn` 四个分支都从同一个 `cfg` 取 `baseUrl/model`，差异**只有超时与思考档位**。这正是 memory 里记的"没有按任务指派不同模型"的真缺口。

**改法**：
1. `AiConfig` 增加 `profileOverrides: Map<Profile, ModelOverride>`，`ModelOverride(baseUrl?, apiKey?, model?)`；缺省为空 Map 时行为逐字等于现状（向后兼容）。
2. `newServiceBuiltIn(cfg, profile, options)`：优先取 `cfg.profileOverrides[profile]` 覆盖 baseUrl/apiKey/model，无覆盖回落 `cfg`。**所有 `OpenAiService` 的 new 仍只走 `LlmRegistry.newService`** 这一条入口（memory 硬规则）。
3. UI：设置页增"按任务选模型"——后台任务（定时解析）与摘要（DIGEST）默认建议小模型；`CHAT` 主对话保持强模型（DeepSeek 官方 reasoner 不吃图/无 function calling，主链路不能降级为它）。
4. 配置持久化与迁移：新字段给默认值空 Map，旧配置反序列化不炸。

**影响面**：`AiConfig`（数据类+持久化）、`LlmRegistry.kt`、设置页 Compose、可能的配置版本号。

**验收**：
- 不设 override 时四档仍用同一模型（回归）；
- 给 BACKGROUND 设小模型后，定时任务日志显示走的确实是新模型；
- CHAT 链路不受影响。

**风险**：中。配置反序列化与"唯一入口"约束要守住；改前先读 `MEMORY.md` 的 `llm` 条目（DeepSeek 能力矩阵、Trae 端点特例）。

---

### P1-3　AIUI：从"规则堆叠"转向"编译器约束"

**现状证据**：
`lab-runtime.md` 已达 **21942 字符**（约 22000 上限，`2026-12-07` 一天改 7 版：methods 包裹、假时钟、双击语义、`ink:elif` 不刷新、读回执写回文件…）。最终靠 `validateInkContent()`（在 `AiuiProject.kt` / `WebTools.kt`）静态闸门兜底。这是最典型的"概念很美、细节靠补丁"——文档规则这条路已见底。

**改法**（分三阶段，每阶段独立可交付）：

- **阶段 A · compiler-in-the-loop（优先）**：把 `validateInkContent` 从"事后校验"改为"写路径即时校验 + 结构化反馈自动重试"。在模型写 AIUI 内容的工具入口校验，失败时把**具体错误（哪个块缺 onReady、颜色 token 非法、height 未 100%）**结构化回喂模型，让它当轮自修，而不是等用户看到空白页。判据：常见结构错误在生成轮内被消化，不再需要人工反馈。
- **阶段 B · 规则可执行化**：把 `lab-runtime.md` 里"反复机器可判"的条目（四个必需块、onReady 存在、颜色 token 白名单、居中 height:100%、单击/双击 300ms 窗口）从自然语言规则提取为 `validateInkContent` 的检查项；文档只保留"为什么"与语义解释，删掉格式清单。目标：规则文件降到 ~1 万字以下。
- **阶段 C · 骨架模板**：AIUI 生成改为"填空骨架"起步——预置包含四块+onReady+正确配色的模板，模型只填业务内容，从源头砍掉自由度。同时补一个本地渲染自检工具（手机 WebView 渲染 + 截图），生成后自动比对。

**影响面**：`AiuiProject.kt`、`WebTools.kt`、`lab-runtime.md`、`aiui-dev` 技能的 13 个官方文件（**禁改**，只能改 Lab 自己的 `lab-runtime.md`，见 D24）。

**验收**：构造一份"典型错误 ink"，确认阶段 A 的单测能捕获并给出结构化错误文案；阶段 B 后统计规则文件字符数下降。

**风险**：中。阶段 C 会改变生成范式，需先小范围验证；全程不碰官方 13 文件。

---

### P2-1　OCR "完全离线"名不副实 + 16KB 页面崩溃

**现状证据**（`LocalOcr.kt:17-21`）：
模型不打包，首次从 Gitee Release 下 3 个 onnx（共约 15.4 MiB）到 `noBackupFilesDir`；失败进 60s 退避；`nativeUnavailable` 在 16KB 页面设备（onnxruntime/opencv 无法 dlopen）永久置位、不再重试。代码注释自己就写着"完全离线"与实际下载行为矛盾。

**改法**：
1. **文案先改**（零风险）：README 与 UI 提示改为"首次需联网下载模型（约 15MB），之后完全离线"。
2. **16KB 兼容**：升级 onnxruntime-android / opencv 到支持 16KB page 的版本（Android 15 起 Google Play 强制要求，2025-11 后新 AAR 应已支持）。升级后移除 `nativeUnavailable` 的"永久置位"，改为"本次会话不再重试"并给出明确降级提示（转云端 OCR 或提示用户）。
3. **真离线选项（可选，需权衡）**：提供"打包模型进 assets"的高级开关，勾选后 APK 增大约 15MB。鉴于项目对体积敏感（有 `apk-size-audit` 技能），默认不打包、按需下载更合理——所以重点是**如实描述**，而非硬塞进包。

**影响面**：`LocalOcr.kt`、`build.gradle.kts`（AAR 版本）、README、OCR 降级 UI 文案。

**验收**：升 AAR 后 `:phone-app:compileDebugKotlin` 通过；16KB 页面设备上 `nativeUnavailable` 不再因 dlopen 永久失败（**设备实测由用户执行**，我只出步骤）。

**风险**：中。依赖升级可能带来 API 变化，需编译验证；不动设备。

---

### P2-2　"mem0 式记忆"措辞

**现状证据**（`LongTermMemoryManager.kt`）：
已有 importance（模型 1-10 归一化 0.1-1.0）+ access_count + last_accessed + 新近度衰减 + `addOrMerge` 冲突合并 + 教训 dedup key + 向量混合检索（RRF k=60）。去重、冲突消解、热度都有——**缺的是 mem0 的实体/关系图记忆和从对话自动抽取**。

**改法**：
1. README 改为"价值评分记忆（importance + 访问热度 + 新近度 + 冲突合并）+ 词法/向量混合检索"，去掉"mem0 式"这个会引发对标预期的说法。
2. **可选小幅补强**（低成本高确定性）：称呼/偏好类记忆的 importance 由规则给固定高分，不让模型乱评——避免"模型把'我叫张三'评成 2 分导致被淘汰"。这是比"追平 mem0"更实在的收益。

**影响面**：README、`LongTermMemoryManager.add` 的 importance 来源（可选）。

**验收**：文案对账脚本（P0-1）覆盖；偏好类记忆不再被低分淘汰。

**风险**：极低。

---

## 3. 实施顺序（建议批次）

| 批次 | 内容 | 为什么这个顺序 |
|---|---|---|
| **第 1 批** | P0-1（README+门禁）、P0-2 步骤 1（降级可见化） | 零/低风险，直接解决"数字错 + RAG 没用"两个最刺眼的印象 |
| **第 2 批** | P1-1（BM25 归一）、P0-2 步骤 2（一键启用语义） | 检索质量与可用性一起上，形成"RAG 真的变好"的整体感知 |
| **第 3 批** | P1-2（多模型分工） | 真缺口，需仔细处理配置迁移，单独一批便于回滚 |
| **第 4 批** | P1-3 阶段 A→B（AIUI 编译器化） | 体验最差但工程最大，分阶段、每阶段独立验收 |
| **第 5 批** | P2-1（OCR 依赖升级+文案）、P2-2（记忆文案）、P0-2 步骤 3（抬上限） | 收尾项，可并行 |

---

## 4. 验证与构建约定

- 每批改完**只做编译验证**：`./gradlew.bat :phone-app:compileDebugKotlin`（用户明确约定，未经许可不打 APK、不装机）。
- 涉及 RAG/记忆的改动优先写 **JVM 纯函数单测**（`internal` 可见性），不依赖 Android Context。
- **设备实测（OCR 16KB、AIUI 渲染、语义检索端到端）由用户自行执行**，我只输出测试步骤，不代跑。
- 门禁校验必须做"反向验证"：故意改错数字/制造降级，确认门禁真能拦住，避免假绿。

---

## 5. 一句话总结

内核不虚，落差全在**边角**：先用两批低风险改动把"数字错、降级静默、检索质量"扳回来，用户感知会立刻反转；多模型与 AIUI 是两个真缺口/真大坑，分阶段吃；OCR 和记忆主要是**如实描述**而非硬追平大厂。全程守住"改得少、可回滚、不碰官方文件、不替用户实测"四条线。

---

## 6. 执行结果对账（2026-12-11 收尾）

> 方案落地后的真实状态。前文 §1–§5 是**设计时的判断**，本节是**实施后经代码复核的事实**；两者不一致处以本节为准。

### 6.1 逐条状态

| 编号 | 设计时判定 | 实际结果 | 证据 |
|---|---|---|---|
| P0-1 README 对账 | 待做 | ✅ **已做** | 中英 README 数字改 14/132/12；OCR/记忆/RAG 措辞如实化；`check_tool_wiring.py` 加第 8 节数字门禁并反向验证（改错数字 exit=1） |
| P0-2-1 降级可见化 | 待做 | ✅ **已做** | 发现已有 `vectorStatus`，真缺口是超 6000 块静默降级却显示"已就绪"；加 `KbVectorStatus.overScanLimit` + UI 提示 + 2 例边界单测 |
| P0-2-2 一键启用语义 | 待做 | ⏭️ **本就存在，未改** | `KbManageDialog.detectAndEnable()` 已是完整链路（读主 LLM 端点→probeModel 真探测→保存→全量重建），方案基于审计时未追到实现的信息写的 |
| P1-1 BM25 长度归一 | 待做 | ✅ **已做** | `BM25_B=0.75` 标准式，`AVG(LENGTH(text))` 一次聚合带出 avgdl、不改 schema；5 例 JVM 纯函数单测锁定口径 |
| P1-2 单字查询兜底 | 待做 | ✅ **已做** | 新增 `queryTokens()` 只在查询侧兜底，刻意不动 `tokenize`/`tooSimilar`，避免共享单字的块被误判重复 |
| P1-2 多模型分工 | 待做 | ⛔ **建议砍掉** | 双边取证：大厂官方支持"静态指派"但默认是 `inherit`+effort 优先；Lab 已用 effort 分档+本地 Ollama 全局槽位覆盖实质。属能力取舍而非宣称落差，收益前提（简单任务量大）在单机个人应用不成立 |
| P1-3-A AIUI 写路径回喂 | 待做 | ⏭️ **本就存在，未改** | `WebTools.kt:680-685` 写 `.ink` 即调 `validateInkContent`，结构化错误当场回喂模型自修，HTML/Vue 绕道等均已堵 |
| P1-3-B AIUI 规则可执行化 | 待做 | ⏭️ **大部分本就存在** | 12-07 七版事故中 5 类已做成静态检查项；仅剩颜色 token / height:100% / 300ms 三项未做，属语义性规则、机器判定易误杀，建议不做 |
| P1-3-C 骨架模板 | 待做 | ⛔ **建议不做** | 改变生成范式高风险，D24 禁改官方 13 文件 |
| P2-1 OCR 文案 + 16KB | 待做 | 🟡 **文案已改 / 依赖升级待定** | README 文案已如实化；升 onnxruntime AAR 需改依赖 + **用户真机实测**，本轮不动 |
| P2-2 mem0 措辞 | 待做 | ✅ **已做** | 中英 README 去掉"mem0 式"，改"价值评分（importance + 访问热度 + 新近度）" |
| P0-2-3 抬上限 30000 | 可选 | ⏸ **未做** | 个人库几乎到不了 6000 块，性价比低；超限时已有显式提示 |

### 6.2 最终验证记录

| 验证项 | 结果 |
|---|---|
| `:phone-app:testDebugUnitTest` 全量单测 | ✅ BUILD SUCCESSFUL |
| `:phone-app:compileDebugKotlin` + `compileDebugUnitTestKotlin` | ✅ BUILD SUCCESSFUL |
| i18n 2659 条 key 双语对齐 | ✅ |
| README 版本同步 | ✅ |
| 工具接线 + README 数字对账（14/132/12） | ✅ |

### 6.3 留给用户的决策/实测项

1. **OCR 升 onnxruntime AAR 支持 16KB 页**——需改依赖版本，且必须由用户在真机验证；AI 不代跑。
2. **第 5 批向量上限抬到 30000**——个人库规模下收益可忽略，建议不做。
3. 工作区中一批未提交改动（OpenAiService / PtcEngine / ChatScreen 等）是本次开工前既有，**非本次所为**，未触碰。

### 6.4 过程教训（已写入工作日志）

实施中三次出现"方案基于旧信息、代码早已实现"（一键启用、AIUI 阶段 A、AIUI 阶段 B）。沉淀判据：

- **"grep 命中不算数，读到实现才算"**——判能力有无必须追到降级分支与持久化。
- **"大厂有某功能 ≠ 该抄"**——必须分清静态配置与运行时自动路由，并落到**官方原文 + Lab 代码**双侧取证，缺一边就是想当然。
