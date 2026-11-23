# dsh 主题 / 壁纸 / 桌面类插件可用性评估报告

> 2026-11-23 · 全量数据实证 + 包体解包分析 · 结论：**壁纸资产类可立即解锁（P0），主题 CSS 类不兼容不做，面板/桌面类无宿主数据不可用**

## 一、结论速览

| 类别 | 数量（索引命中） | 真实形态 | Lab 可用性 | 建议 |
|---|---:|---|---|---|
| 壁纸（图片资产型） | ~6 包 / 60+ 张图（npm 源） | 包内 `assets/*.webp/jpg` 素材 | ✅ **可提取为聊天壁纸** | **P0 做** |
| 壁纸（动态：视频/WASM/WebGL） | ~4 包 | `client.js` + `live.mp4` / `quickjs.wasm` | ⚠️ 理论 WebView 可播，依赖 dsh 壁纸切换 API | P2 缓做 |
| 主题（纯 CSS/JS 皮肤） | 绝大多数（192 中 ~180） | OKLCH CSS + `client.js`（356KB 级） | ❌ 目标宿主是 dsh Web GUI 的 DOM，Lab 聊天 UI 是 Compose 原生 | 不做 |
| 主题（含壁纸图库） | ~10 包 | CSS + `assets/` 图片 | ⚠️ 只有图片部分可搬（走壁纸通道） | 随 P0 顺带 |
| 面板 panel | 132（npm 27 抽样全览） | dsh Web 侧栏面板 / host-profile 服务端 `.mjs` | ❌ 壳可渲染（Lab 已有 ModuleLoader 宿主），**宿主数据服务全无**（Files API/Docker/PTY/agent 会话） | 不做 |
| 桌面 desktop | 68 | Windows toast / Tauri 壳 / Wallpaper Engine 桥 / DSH Desktop 增强 | ❌ OS 桌面集成，手机端无对应 | 不做 |
| 槽位 slot | 4 | `ctx.slots` 桌面槽位注入 | ❌ 无宿主 | 不做 |
| git 源（以上各类） | 364 | 与 npm 同构，但拉不到 | ❓ 装时探测（方案 D）可逐个解锁 | 随方案 D |

## 二、评估方法与证据

- **索引**：`cdn.dsh.so/market/index.json`（format:1 审计索引）全量 13832 条；主题/壁纸/面板/桌面/槽位按包名命中 452 条（wallpaper 56 / theme 192 / panel 132 / desktop 68 / slot 4）；npm 源 88 / git 源 364。
- **元数据**：88 个 npm 包全部拉到 registry 描述（PC 网络 100% 可达）；git 源 raw.githubusercontent.com 国内网络 36/40 超时，元数据不可得。
- **包体解包**：47 个 npm 源 theme/wallpaper 包下载解包 33 成功，逐文件统计图片资产与形态；7 个代表性包（含 panel/desktop）人工核对结构。
- **Lab 宿主盘点**：读 [LabSlots.kt](../phone-app/src/main/java/com/rokidlab/phone/ai/dsh/LabSlots.kt)、[DshPluginPanel.kt](../phone-app/src/main/java/com/rokidlab/phone/store/DshPluginPanel.kt)、[BrewThemeManager.kt](../phone-app/src/main/java/com/rokidlab/phone/design/theme/BrewThemeManager.kt)。
- 分析脚本与解包样本：`%TEMP%\dsh-eval\`（中间产物不入库）。

## 三、分域详评

### 3.1 主题（theme 192，npm 47 拉包 33 成功）

**真实形态**（解包实证）：
- `dsh-bloom-theme`：356KB `client.js` + OKLCH CSS 变量，注入 dsh Web GUI 的 DOM（glassmorphism/字体/动效）。
- `dsh-theme-pack`：16 个第三方 CSS 皮肤（catppuccin/dracula/gruvbox…），`previews/*.png` 只是 README 截图。
- `dsh-theme-gallery`：JSON 定义的皮肤集，仍需 dsh web 宿主应用。
- 3 个包 `cordis.patch.yml` 用 `ui-skin-*` 命名空间（皮肤管理器切换开关）。

**为什么不可用**：Lab 聊天/工具 UI 是 **Jetpack Compose 原生**（Brew 色板，仅 2 套内置主题）。dsh 主题的作用对象是 dsh Web GUI 的 DOM/CSS——两个宿主零交集。把 CSS 主题映射成 Brew 色板需要逐主题人工翻译且大量效果（毛玻璃、像素字体、动效）天然丢失，**失真严重、维护成本无底洞**。

**例外**：`dsh-arknights-theme` / `dsh-kimino-theme` / `dsh-theme-whalegirl` / `xiao-ui-theme-ts` 等主题包内**附带真壁纸图片资产**（见 3.2）——主题本身不可用，但其壁纸可搬。

### 3.2 壁纸（wallpaper 56，npm 源真资产 4-6 包）

**真实形态**（解包实证）：
| 包 | 资产 | 说明 |
|---|---|---|
| `dsh-arknights-theme` | **36 组** `assets/<md5>-{narrow,wide,preview}.webp`（7.5MB） | 三尺寸壁纸组，narrow 适配窄高屏 |
| `dsh-wallpaper-bg` | **28 张** `assets/builtin/full-*.webp`（4.3MB） | 「dsh web 与 0.2 桌面端独立壁纸」内置图库 |
| `dsh-kimino-theme` | `assets/current.jpg`（5MB）+ `assets/live.mp4`（796KB） | 静态大图 + 动态视频背景 |
| `dsh-theme-whalegirl` | `assets/background.jpg`（314KB） | 主题背景图 |
| `dsh-plugin-wallpaper-engine` | 54 图全是 README 截图 | 功能是桥接**本机** Wallpaper Engine——无资产 ❌ |
| `dsh-live-wallpaper` / `@dsh-use/wallpaper-engine` | `client.js` + `quickjs.wasm` + Three.js 场景 | Web 渲染动态壁纸，依赖 dsh 壁纸 API ❌ |

**为什么图片资产型可用**：壁纸是**自含素材**，与桌宠皮肤「形象可搬、动画原生」是同一条诚实边界——`DshPetSkinImporter` 已验证这条路的全部工程细节（下载→解包→提取 filesDir→校验）。壁纸提取更简单（无协议、无帧表）。git 源 364 条里大概率还有大量同类（含国内作者做的壁纸包），装时探测可继续扩大池子。

**动态壁纸**：`kimino` 的 `live.mp4` 理论上可由 WebView/VideoView 播——但 dsh 动态壁纸包的主流形态是 WASM/WebGL 场景（wallpaper-engine 桥接），依赖 dsh 宿主的壁纸切换/合成 API，且手机端有内存/耗电代价。**缓做，不值得首批投入**。

### 3.3 面板 panel（132，npm 27 个描述全览）

**真实形态**：三类——
1. **dsh Web 侧栏面板**（多数）：`client.js` 自包含 bundle（ModuleLoader 协议）或 host-profile 服务端 `.mjs`（路由注入 + credentials）。
2. **host-profile 服务端插件**（如 `deepseek-files-panel`）：`cordis.patch.yml` 声明 + `.mjs` 主入口 + 依赖 `webServer`（注册路由）、`credentials`（DEEPSEEK_API_KEY）注入——**跑在 dsh node 服务端**。
3. **重宿主数据面板**：git panel（仓库操作）、compose panel（Docker）、terminal panel（真 PTY）、cron panel（系统 crontab）、usage panel（DSH agent 会话聚合）。

**为什么不可用**：Lab **壳可以渲染**（[DshPluginPanel.kt](../phone-app/src/main/java/com/rokidlab/phone/store/DshPluginPanel.kt) 2026-11-21 已实现 ModuleLoader 宿主，React/slots/locale/settings 服务面齐全，侧栏插件零改动真跑）——**但数据灵魂在 dsh 宿主**：这些面板要读 DeepSeek Files API、Docker daemon、系统 PTY、dsh agent 会话库。Lab 宿主没有这些服务，面板渲染出来是空壳。**个别纯本地型**（如 `dsh-docs-panel` 全局 markdown 笔记）理论上可用，但数量极少且依赖 `dsh-better-sidebar`。结论：不批量解锁；保持现状（侧栏静态信息卡 + 已导入 client.js 真跑）已是诚实上限。

### 3.4 桌面 desktop（68）+ slot（4）

- **OS 桌面集成**（`dsh-desktop-notifications` Windows toast `toast.ps1`、Tauri 壳、`dsh-desktop-launcher`）：手机端无对应宿主 ❌。
- **DSH Desktop 增强**（token-usage dashboard、theme 切换、wallpaper 图库）：图库部分可搬（走壁纸通道）❌/⚠️。
- **Wallpaper Engine 桥**：需要 PC 端 Wallpaper Engine 软件 ❌。
- **slot（4）**：`ctx.slots` 桌面槽位注入，无宿主 ❌。

## 四、Lab 宿主能力盘点（评估基准）

| 能力 | 现状 | 出处 |
|---|---|---|
| dsh 侧栏插件 WebView 宿主 | ✅ 已实现：ModuleLoader 协议 + React UMD + slots/locale/settings 服务，client.js 零改动真跑 | `DshPluginPanel.kt`（2026-11-21） |
| 桌宠皮肤通道 | ✅ 素材提取管线成熟（下载→解包→校验→filesDir→精灵图渲染） | `DshPetSkinImporter` / `PetSkinStore` |
| 侧栏静态信息卡 | ✅ 已实现（READ_ONLY） | `SidePanelSectionStore` |
| 聊天界面背景 | ❌ 纯色 `BrewBg`，无图片背景能力 | `ChatScreen` |
| 主题系统 | ✅ 但仅 2 套内置 Brew 配色，无外部主题加载 | `BrewThemeManager` |
| dsh Web GUI / agent 宿主 | ❌ 不存在（panel/desktop/theme 的作用对象） | — |

## 五、建议路线

- **P0 壁纸资产通道**（新 `DshWallpaperImporter`）：分类器把「包内含真壁纸资产」的 theme/wallpaper 判成新目标 `WALLPAPER`（替代 DESKTOP_ONLY 误判）；详情页给「提取壁纸」按钮；ChatScreen 加图片背景 + 设置页选择。判定特征（解包实证）：`assets/` 下 ≥3 张 webp/jpg 且含 `-narrow`/`-wide`/`full-` 命名，或单张 `background.jpg`/`current.jpg` >300KB 且排除 `previews/`、`readme/`、`about/` 目录。**立即收益：npm 源 4-6 包 / 60+ 张；git 源装时探测后可扩大到数百包**。
- **P1 动态壁纸**（可选）：仅 `*.mp4` 资产型（VideoView 循环播放，亮度降档防耗电）；WASM/WebGL 型不做。
- **不做**：CSS 主题映射（失真+无底洞维护）；panel/desktop/slot 批量解锁（壳无魂）；git 源元数据预拉（网络不可达，全部交给方案 D 装时探测）。

## 六、与插件主评估的关系

本报告覆盖 452/13832（3.3%）的「桌面系」插件；插件主评估（同日）覆盖其余 95%+：可装 647（4.7%）已由方案 A+B 解锁中，UNKNOWN 主体是索引无描述问题（非宿主问题）。两份评估合起来：**dsh 生态在 Lab 上的最终可用面 ≈ 4.7% 安装通道 + ~3% 壁纸资产 + 已跑通的侧栏 client.js**，其余 92% 是真宿主差异（dsh Web GUI/DSH Desktop 专属）或索引无类型字段的历史包袱。

## 七、附：WorkBuddy 生态插件专项（58 个，2026-11-23 解包实证）

索引中 58 个 workbuddy 相关插件（npm 源 9 / git 源 49），本质是**把 WorkBuddy/CodeBuddy 额度当作 LLM 源**的生态（provider 接入、credit 代理、签到、账号池）。解包两个代表：

- **`dsh-llm-workbuddy`**（0.1.27）：依赖本机 `workbuddy2api` 代理（github.com/hawklithm/workbuddy2api）把 WorkBuddy 私有协议转成**标准 OpenAI chat completions**，适配器本身只是 fetch+SSE 客户端。🟢 **对 Lab = AI 设置加「自定义 OpenAI 兼容 provider」即可原生吃掉同款能力**——provider 类插件是协议问题不是宿主问题，凡标准协议（OpenAI 兼容/MCP）对外提供能力的插件，Lab 都能原生接入而不装 dsh 插件本体。
- **`dsh-connect-workbuddy`**（5.31.0，776KB 服务端）：读取**本机 WorkBuddy 桌面 app 的加密凭据**直连（凭据存储/可执行文件探测/多账号池/签到）。🔴 手机端平台错位（无 WorkBuddy 桌面 app），现实走法仍是 PC 跑代理 + 手机连（回到上一种）。
- **其余 56 个**（checkin/credits/pool/2api-panel）：dsh node 服务端签到/账号池脚本 → 基本不可能（同 3.3 host-profile 类）。

**结论增量**：T1 缺口清单新增「Lab AI 设置支持自定义 OpenAI 兼容端点」；「缺口 vs 不可能」总判定修正——provider 类生态整体从「不可用」改判为「Lab 原生能力缺口（T1/T2）」。

## 八、workbuddy2api 接入可行性评估（2026-11-23）

**结论：可行，Lab 侧零代码改动（debug 包今天就能用）；风险在 PC 侧运维与账号合规。**

### 8.1 证据链

- 适配器文档（本地解包 `dsh-llm-workbuddy-wb/README.md`，作者亲写）：代理 = Python（`uv tool install workbuddy2api`），监听 `127.0.0.1:8787`，暴露 `GET /health`、`GET /v1/models`（glm-5.3-flash / glm-5.2 / deepseek-v4-pro…）、`POST /v1/chat/completions`（OpenAI 兼容 + SSE），**无需 API Key**；凭据 = WorkBuddy/CodeBuddy 设备流登录（session.json/JWT，包内 `login_workbuddy.py`）。
- Lab 宿主：`ProviderCatalog` 已有「自定义（OpenAI 兼容）」槽位；`AiConfigService` baseUrl/apiKey 可配；`OpenAiService` 流式 SSE/tool_calls 完整支持（`Authorization: Bearer $apiKey` 无条件发送，空 key 时代理忽略）。
- 网络策略：debug 变体 NSC 全放开明文（`src/debug/res/xml/network_security_config.xml`）；release 白名单仅 localhost + 眼镜 IP，**LAN IP 会被平台拒**。
- 外部情报：WorkBuddy 为腾讯系 AI Agent（workbuddy.cn，Coding Plan 订阅制）；另有更成熟的 Go 网关 **buddy-proxy**（管理台/OAuth 托管/CodeBuddy↔WorkBuddy 切换），同 OpenAI 兼容协议可作备选。

### 8.2 接入路径（用户 PC 侧一次性）

1. PC 装 WorkBuddy/CodeBuddy 并登录（需 Coding Plan 订阅）；
2. `uv tool install workbuddy2api` → 设备流登录 → 启动代理（8787）；
3. 端口暴露：`netsh interface portproxy` 8787→127.0.0.1:8787（或验证代理 `--host` 参数）+ Windows 防火墙放行（建议限源 IP）；
4. Lab：AI 设置 → 自定义 provider → baseUrl 填 `http://<PC-IP>:8787/v1`，key 任意占位。

### 8.3 风险与边界

- **协议失效风险**：逆向私有协议，官方改版即挂（README 自曝源码版本坑；社区项目，npm 无包、GitHub 国内直连被墙）。
- **暴露风险**：`0.0.0.0` 模式下 LAN 内任何人可白嫖额度（`--desensitize` 仅脱敏日志）→ 防火墙限源。
- **合规风险**：Coding Plan 额度转 API 属灰色地带，账号有风控可能。
- **release 包障碍**：NSC 明文白名单不含 LAN IP，需产品决策（静态加条目不可行——IP 不固定；可选：引导走既有 localhost 隧道机制，或 release 侧明确不支持 LAN 自建服务）。

### 8.4 Lab 可选增强（T2 小活）

custom provider 设置页加「局域网代理」提示文案 + 连通性自检按钮（探测 `/health` 返回 `{status, authenticated}` 展示代理状态与登录态）。
