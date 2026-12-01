# Lab 跑真 DSH 引擎 — 可行性验证报告

> 2026-11-27，讨论阶段产出。目标：把 Lab 做成"手机上的第三方 DSH"，完整使用 DSH 插件。
> 结论先行：**GO**。真引擎路线在本机静态验证与 Lab 基础设施盘点两面都成立，没有发现架构性阻塞。
> 唯一需要修正的旧判断是 Node 版本门槛（见 §2.1）。本文不动代码、未装机、未真机实测。

---

## 0. 验证方法与证据层级

三路一手核实，不依赖反推：

1. **官方源码**：`D:/rokidapp/.tmp_dsh/deepseek-harness`（264M，MIT，`4b399c39`，dsh `0.2.3-alpha.2`）。
2. **published 引擎包**：`npm pack @deepseek-ai/dsh@0.2.2-rc.5`（本机实测可下载，2.2MB，已编译）。
3. **Lab 代码库**：`phone-app/src/main/java/...` 全量盘点（后台 Explore 报告）。
4. **真实桌面 profile**：`~/.dsh/profiles/desktop/`（bundle 清单 + 19KB `cordis.patch.yml`）。

本机动态启动未完成（Node 22.22.2 < 引擎要求 24.9；`npm install` 91 依赖 180s 超时），
但启动入口、依赖结构、装载机制均为静态可判定项，已逐项确认。真机运行属用户实测范畴。

---

## 1. GO 结论与四个决定性发现

| # | 发现 | 意义 |
|---|---|---|
| 1 | npm registry 有 **published 可运行引擎** `@deepseek-ai/dsh@0.2.2-rc.5`，`bin/lib/bin.js`，91 个依赖全部钉死同版本 | 不必从源码编译 61 包；一条 `npm install` 拿到完整引擎栈 |
| 2 | `bin.js` 是纯 Node 入口（无 Electron、无 node 版本硬校验、`import.meta.main` 直跑）；桌面 profile 里 `cordis.patch.yml` 与平台无关 | 引擎可脱离桌面壳，在 proot 里原样装载 |
| 3 | 桌面 App 实际运行版本 = `0.2.2-rc.5` + **node 24.21.0**；Lab proot 恰好也是 **NodeAddon.VERSION=24.21.0** | 引擎与 Lab 运行时版本天然对齐，**无需升级 Node**（推翻旧判断） |
| 4 | Lab 已有 `ProotShell.startResident` + 三套常驻进程管理器 + `ToolBridge` + `DshCtxServiceBridge` | L3 宿主桥不是从零造，是"把现有门面从 WebView 通道换成 loopback 通道" |

---

## 2. 修正旧判断

### 2.1 Node 版本门槛 —— 不成立（重要）

`docs/dsh-full-compat-gap-analysis.md` 与本轮早期讨论曾记"引擎要求 Node ^24.22.3，Lab 24.21.0 需升级"。
该数字来自**源码仓库 HEAD（0.2.3-alpha.2）的 `package.json`**，但：

- published 可安装引擎是 `0.2.2-rc.5`，`engines.node = >=24.9.0`；
- 桌面 App 实际运行的就是 `0.2.2-rc.5` + node 24.21.0（本机 profile 与 electron 目录佐证）；
- Lab `NodeAddon.VERSION = 24.21.0`，与之**完全一致**。

→ **结论：按 published 引擎路线，Node 无需改动。** 若将来跟源码 HEAD 到 0.2.3-alpha.2，才需要升到 ≥24.22.3，届时按 `NodeAddon.VERSION` + sha256 单点升级即可。

### 2.2 "完全兼容"的现实边界 —— 用户已选字面全部，给出可达性判定

用户明确选择"字面意义的全部"。逐类判定见 §5；一句话：**引擎与装载层能做到字面 100%，但凭据型插件的凭据来源在手机上物理缺失**，这不是引擎兼容问题，是凭据供应链问题，须单独决策（§5.4）。

---

## 3. 真引擎启动形态（两条，对应 Lab 两种融合模式）

官方 CLI 帮助（`apps/cli/src/args.ts`）确认：

- `dsh web` = Node 服务端（HTTP + WS）+ 浏览器前端。`dsh-web-app` bundle patch 的桌面专属行用
  `disabled: !!js "ctx.get('profileContext')?.name !== 'desktop'"` 按 profile 名关闭，手机 profile 不叫 desktop 即自动降级。
  → **Lab 用 WebView 承载官方前端**（L4 最快路径）。
- `dsh headless` = 纯 CLI，无端口无浏览器，`--json` 按行事件流 + `--session-id` 续接。
  → **Lab 用作 agent 后端**：把引擎当"另一个 agent 引擎"，与现有 `AiConversationService` 并存。
- `dsh plugin --profile <name> add <pkg>` 装插件；`dsh --profile <name> --dump-config` 可无启动打印组合树（适合做安装前静态校验）。

---

## 4. L2 最小移植清单（proot Ubuntu arm64）

### 4.1 引擎侧（一条命令拿到）

```
npm install @deepseek-ai/dsh@0.2.2-rc.5
```
- 91 个 `@deepseek-ai/dsh-*` 依赖全部钉 `0.2.2-rc.5`（原子单元，不会出现版本错配）；
- cordis `~4.1.0`、schemastery `~3.19.0`、commander ^15、js-yaml ^4.3；
- 原生依赖 `@deepseek-ai/node-addon-system`：预编译二进制（landlock-run + flock，Linux arm64 glibc/musl 均提供），消费方不编译 —— proot 可直接用；
- 体积：tarball 2.2MB；整包展开预计数十 MB，远低于 rootfs 300MB 门槛。

### 4.2 profile 骨架（复刻桌面 profile，与平台无关）

```
files/proot/dsh-home/profiles/lab/
  package.json          # dsh.profile.bundles = [dsh-base, dsh-web-app, <插件...>]
  cordis.yml            # []  —— 空根，全靠 patch 层叠
  cordis.patch.yml      # 用户层覆盖（可选）
  node_modules/         # dsh plugin add 落的插件包
  pnpm-lock.yaml
```
装载顺序：`dsh.profile.bundles` 逐个 bundle 的 patch → 用户 `cordis.patch.yml` → `--patch` overlay。
`dsh plugin add` 底层是 `runProfilePnpm`（`apps/cli/src/plugin.ts`），proot 需备 pnpm + registry 网络；
离线场景可用 `DshPackageSource` 现成的 tarball 下载 + 手工落 `node_modules` + 改 `package.json` 绕过 pnpm。

### 4.3 Lab 侧可 100% 复用（无需重写）

- 运行时：`ProotShell.exec/runScript/startResident`、`ProotInstaller`、`NodeAddon`；
- 常驻进程管理器三套（模式可直接照搬）：`WebPreviewManager`（`allocPort`/`killTree`/`sweepOrphans`）、
  `McpStdioBridge`（per-serverId 锁 + 双重检查）、`DshPetHostRuntime`（稳定端口 39000–39499、`reviveIfDead`）；
- 数据面：`DshPluginIndex` / `DshPackageSource` / `DshIndexCache` / `DshPluginMetaCache` / `DshPluginCenterSupport` /
  6 个导入器 / `DshCapabilities` / `DshToolScope` / `DshVersionCompat`；
- 工具与审批：`ToolGateway.call` / `ToolBridge.callBlocking` / `ApprovalGate` / `ToolRegistry`（125 工具 / 27 provider）；
- 模型与凭据：`LlmRegistry` / `ProviderCatalog` / `ProviderStore` / `SecretStore`（Keystore AES-256-GCM）；
- LLM shim 半成品：`DshCtxServiceBridge`（`currentSelectionJson` / `resolveCredentialJson` / `llmStreamJson`）。

### 4.4 需改造/替代

| 组件 | 处置 |
|---|---|
| `host.js`（1800 行 stub 宿主） | 真引擎 cordis 替代；仅保留 client.js 渲染壳 |
| `DshHostBridge` / `DshPetHostBridge` / `DshSlotLedger` / `DshServiceBus` / `DshCommandLedger` | `@JavascriptInterface` 通道换 loopback JSON-RPC；渲染/台账语义保留 |
| `PluginServiceRegistry` / `PluginServiceKeys` | 进程内 provide/inject 改 RPC 注册；保留 `LOCKED`/`SAFE_OVERRIDE`/`READ_ONLY` 分级与 sanitize |
| `DshPetHostRuntime` | 真引擎 host 半边可替代 standalone.js，或降级为兼容模式 |
| `DshSandbox` | 收紧 `allowUniversalAccessFromFileURLs=true` 与 `setWebContentsDebuggingEnabled(true)` |

---

## 5. 逐类插件兼容性判定（"字面全部"逐类过）

| 类别 | 代表 | 真引擎可装载 | 运行所需桥 | 判定 |
|---|---|---|---|---|
| provider / LLM 适配 | `dsh-llm-workbuddy`, custom provider | ✅ | custom provider → `DshCtxServiceBridge` loopback shim | 🟢 可用（协议问题，Lab custom provider 已同构） |
| MCP bundle | `@deepseek-ai/dsh-mcp-client` 配置行 | ✅ | 无（走引擎自带 MCP client / Lab `McpStdioBridge`） | 🟢 可用 |
| skill / 工具 | `dsh-skill-*`, `dsh-tool-*` | ✅ | 工具调用走 `ToolBridge`→`ToolGateway` | 🟢 可用（引擎自带工具 + Lab 125 工具桥） |
| 主题 / 壁纸 | `dsh-theme-holo` 等 | ✅ | `ctx.theme.*` → `ThemeStore` | 🟢 可用（阶段 A 令牌层已落地） |
| 侧栏 / 面板 client | `dsh.client` web 插件 | ✅ | WebView 承载官方前端 + host.js 渲染壳 | 🟡 需 WebView 兼容层（`dshGo` 无清单者走网页版） |
| 桌宠 | `dsh-pet` | ✅ | host 半边 standalone.js 由 `DshPetHostRuntime` 已在 proot 跑通 | 🟡 已有兼容实现，需切到真引擎通道 |
| 桌宠宿主端 / 原生 UI 型 | 带 `dshGo` 清单的 dsh-Go 插件 | ✅ | `dsh-go-bridge` 协议（Lab 需实现 JSON 视图解析器） | 🟡 可用但需新造 L4 协议层 |
| **凭据型** | `dsh-connect-workbuddy` | ⚠️ 装载✅/凭据❌ | 依赖桌面 App auth 文件 + Electron 原生 binding 派生密钥 | 🔴 手机上无凭据来源；须走 §5.4 |
| **桌面 OS 型** | 系统媒体会话、窗口拖动、菜单栏、真 PTY | ✅ 装载 | 依赖桌面 OS API，Android 无对应语义 | 🔴 物理不可用；dsh-Go 亦如此 |

**统计口径**：市场索引 `https://cdn.dsh.so/market/index.json` 在线（format:1，8MB，16 个分类：ai/appearance/client/connect/creator/desktop/dev/files/finance/interface/knowledge/life/office/runtime/security/web）。
绝大多数条目落在前 7 类（🟢/🟡）；🔴 两类是平台边界，与引擎无关。

### 5.4 凭据型的唯一出路（需用户决策）

`dsh-connect-workbuddy` 等拿不到桌面 auth 文件。三条路：

1. **PC 代理（项目既有结论，推荐）**：PC 跑 `workbuddy2api`（127.0.0.1:8787）或桌面 dsh + 该插件，
   Lab custom provider 填 `http://<PC-IP>:8787/v1`。合规风险最低；release 包 NSC 明文白名单可能需放行 LAN IP。
2. **手机侧重建凭据**：逆向 WorkBuddy auth 格式 + 在手机登录态下取 token。成本高、协议易失效、合规风险高。
3. **接受不支持**：标注"凭据型插件需 PC 代理"，不算引擎不兼容。

用户选了"字面全部"，但 1/2 是凭据供应链问题不是引擎问题；建议先按路线 1 落地，把"全部"定义为"引擎层 100% + 凭据型经代理可达"。

---

## 6. 分阶段路线（go 之后）

1. **P0 真引擎起航**：proot 装 Node 24.21（已在位）+ `npm install @deepseek-ai/dsh@0.2.2-rc.5` +
   pnpm；建 `profiles/lab` 骨架；`dsh --profile lab --dump-config` 验证装载树；
   `dsh headless "say hi"` 验证 agent 可跑（配 custom provider）。← **本阶段完成即 go/no-go 坐实**
2. **P1 web 形态**：`dsh web --profile lab` 起服务，WebView 打开前端；验证 token→cookie 认证（参考 dsh-Go 的 host:port 绑定）。
3. **P2 L3 桥**：把 `DshCtxServiceBridge` 三座位挂 loopback，加 `/v1/models` + `/v1/chat/completions` SSE；
   `ToolBridge.callBlocking` 平移成 HTTP handler；只绑 127.0.0.1 + 一次性 token。
4. **P3 插件中心对接**：`dsh plugin add` 走 `DshPackageSource` tarball 通道；`DshPluginCenterSupport` 复用展示。
5. **P4 L4 原生 UI**：先 WebView 承载；再引入 dsh-Go 式 JSON 视图解析器（Compose 原生渲染，不执行第三方 JS）。
6. **P5 共存隔离**：真引擎与 `AiConversationService` 并存；capability 白名单 + ApprovalGate 约束插件副作用。

## 7. 风险与边界

- **版本漂移**：上游明示破坏兼容；`0.2.2-rc.5` 与源码 HEAD `0.2.3-alpha.2` API 有差异。锁定 published 版本，跟版走 `DshVersionCompat`。
- **sandbox/proot Landlock**：`@deepseek-ai/node-addon-system` 的 Landlock 需内核支持；proot 内可能探测为不可用从而降级（其设计即不可用则不静默放行），必要时用 `DSH_PERMISSION_MODE` 放宽——需在审批链上意识到这一点。
- **loopback 安全**：容器内所有进程可达宿主端口；shim 必须只绑 127.0.0.1 + 一次性 token/按 serverId 隔离，否则插件可越权调工具/读凭据。
- **审批同线程约束**：`ApprovalGate.authorizationSink` 是 ThreadLocal；HTTP handler 线程即 worker 线程天然满足，但改池/协程必须改显式下发。
- **本机动态验证缺口**：未在本机真正跑起引擎（Node 版本 + 安装超时）；P0 的第一件事就是补这个缺口，在 proot 真机完成。
